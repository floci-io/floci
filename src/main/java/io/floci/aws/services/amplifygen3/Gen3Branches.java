package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.services.amplifygen3.model.Gen3Branch;
import io.floci.aws.services.amplifygen3.model.Gen3Deployment;
import io.floci.aws.services.amplifygen3.model.Gen3Deployment.Backend;
import io.floci.aws.services.amplifygen3.model.Gen3Environment;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.sql.SQLException;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * The branches of an app with a backend. The first deployment that needs one creates it, with an empty database
 * (Amplify User Guide, "Backend data in environments").
 */
@ApplicationScoped
public class Gen3Branches {

    private static final Logger LOG = Logger.getLogger(Gen3Branches.class);
    static final String PRODUCTION = "production";
    private static final String SOURCE_UPLOAD = "source-upload";
    private static final int MAX_NAME = 128;

    private final AmplifyGen3Service gen3;
    private final Gen3BranchStore store;
    private final Gen3Databases databases;
    private final Gen3BackendHost host;
    private final Clock clock;

    @Inject
    public Gen3Branches(AmplifyGen3Service gen3, Gen3BranchStore store, Gen3Databases databases, Gen3BackendHost host,
                        Clock clock) {
        this.gen3 = gen3;
        this.store = store;
        this.databases = databases;
        this.host = host;
        this.clock = clock;
    }

    /**
     * @param url      that of the backend, or null like {@code endpoint}
     * @param endpoint where the database answers, or null when the branch has none yet
     */
    public record Described(Gen3Branch branch, String url, EndpointInfo endpoint) {
    }

    /** The hosts of the backends, for the certificate of Floci. */
    List<String> certificateHosts() {
        return host.certificateHosts();
    }

    /** A branch with its database, which is started when it does not run, as AWS wakes one that sleeps. */
    public Described get(String appName, String environmentName, String name, String region) {
        AmplifyGen3RequestShapes.check("GetBranch", named(appName, environmentName, name));
        Gen3Branch branch = require(appName, environmentName, name, region);
        if (!Gen3Branch.READY.equals(branch.status())) {
            return new Described(branch, null, null);
        }
        host.ensureCertified();
        try {
            return new Described(branch, host.url(branch), wake(branch));
        } catch (SQLException | RuntimeException e) {
            if (store.current(branch).isEmpty()) {
                throw notFound(name);
            }
            LOG.warnv(e, "The database of {0} did not start", branch.arn());
            throw new AwsException("InternalServerException", "The database of branch '" + name
                    + "' did not start: " + e.getMessage(), 500);
        }
    }

    public PaginatedResult<Gen3Branch> list(String appName, String environmentName, Integer maxResults,
                                            String nextToken, String region) {
        AmplifyGen3RequestShapes.check("ListBranches", AmplifyGen3Service.paged(
                AmplifyGen3Service.named(appName, environmentName), maxResults, nextToken));
        gen3.requireEnvironment(appName, environmentName, region);
        return AmplifyGen3Service.page(store.ofEnvironment(region, appName, environmentName), Gen3Branch::name,
                maxResults, nextToken);
    }

    /** Deletes a branch with its data, whether or not deployments use it. That of production is refused. */
    public void delete(String appName, String environmentName, String name, String region) {
        AmplifyGen3RequestShapes.check("DeleteBranch", named(appName, environmentName, name));
        synchronized (gen3.lock()) {
            Gen3Branch branch = require(appName, environmentName, name, region);
            Gen3Environment environment = gen3.requireEnvironment(appName, environmentName, region);
            if (isProduction(environment) && PRODUCTION.equals(name)) {
                throw Gen3Settings.invalid("The production branch cannot be deleted.");
            }
            store.delete(branch);
        }
    }

    /**
     * What a new deployment keeps of the backend, or null for an app without one.
     *
     * @param branchArn the branch the request names, or null
     * @param newKey    whether the request asks for a new publishable key
     */
    Backend backendOf(String appName, Gen3Environment environment, String branchArn, boolean newKey, String region) {
        JsonNode settings = gen3.requireApp(appName, region).settings().path("Backend");
        if (!settings.isObject()) {
            if (branchArn != null) {
                throw Gen3Settings.invalid("BranchArn applies only to an app with a backend.");
            }
            return null;
        }
        String name = null;
        if (branchArn != null) {
            name = store.ofEnvironment(region, appName, environment.name()).stream()
                    .filter(branch -> branch.arn().equals(branchArn)).findFirst().map(Gen3Branch::name)
                    .orElseThrow(() -> AmplifyGen3Service.notFound("Branch '" + branchArn + "' not found"));
            if (isProduction(environment) && !PRODUCTION.equals(name)) {
                throw Gen3Settings.invalid("A deployment to production uses the production branch.");
            }
        }
        JsonNode own = environment.settings().path("Backend");
        return new Backend(name, settings.path("MigrationsDirectory").stringValue(null), member(own, "Auth"),
                member(own, "Database"), null, newKey, null, null);
    }

    private static JsonNode member(JsonNode settings, String name) {
        return settings.hasNonNull(name) ? settings.get(name).deepCopy() : null;
    }

    /**
     * The branch a deployment runs against, with its database started. {@code chosen} hears its name before that.
     *
     * @throws SQLException when the database does not start
     */
    Gen3Branch use(Gen3Deployment deployment, Consumer<String> chosen) throws SQLException {
        Gen3Branch branch;
        synchronized (gen3.lock()) {
            branch = choose(deployment);
            store.put(branch);
            chosen.accept(branch.name());
        }
        try {
            wake(branch);
        } catch (SQLException | RuntimeException e) {
            settle(branch, Gen3Branch.FAILED_TO_CREATE);
            throw e;
        }
        settle(branch, Gen3Branch.READY);
        apply(branch, deployment.backend().database());
        return branch;
    }

    private Gen3Branch choose(Gen3Deployment deployment) {
        String appName = deployment.appName();
        String region = deployment.region();
        Gen3Environment environment = gen3.requireEnvironment(appName, deployment.environmentName(), region);
        if (!gen3.requireApp(appName, region).settings().has("Backend")) {
            throw new IllegalStateException("The backend of the app was removed.");
        }
        String named = deployment.backend().branchName();
        if (named != null) {
            return store.find(region, appName, environment.name(), named).map(Gen3Branches::again)
                    .orElseThrow(() -> new IllegalStateException("The branch " + named + " was deleted."));
        }
        if (isProduction(environment)) {
            return named(deployment, environment, PRODUCTION, null);
        }
        if (deployment.git() == null) {
            return named(deployment, environment, SOURCE_UPLOAD, null);
        }
        String gitBranch = deployment.git().ref();
        return store.ofEnvironment(region, appName, environment.name()).stream()
                .filter(branch -> gitBranch.equals(branch.gitBranch())).findFirst().map(Gen3Branches::again)
                .orElseGet(() -> named(deployment, environment, free(deployment, gitBranch), gitBranch));
    }

    private Gen3Branch named(Gen3Deployment deployment, Gen3Environment environment, String name, String gitBranch) {
        return store.find(deployment.region(), deployment.appName(), environment.name(), name)
                .map(Gen3Branches::again).orElseGet(() -> new Gen3Branch(deployment.accountId(), deployment.region(),
                        deployment.appName(), environment.name(), name, arn(deployment, name),
                        UUID.randomUUID().toString(), gitBranch, EpochSeconds.fromInstant(clock.instant()),
                        Gen3Branch.CREATING, null, List.of(), null, null, null, null));
    }

    static String arn(Gen3Deployment deployment, String name) {
        return deployment.arn().substring(0, deployment.arn().lastIndexOf("/deployment/")) + "/branch/" + name;
    }

    /** One that failed is created again. */
    private static Gen3Branch again(Gen3Branch branch) {
        return Gen3Branch.FAILED_TO_CREATE.equals(branch.status()) ? branch.as(Gen3Branch.CREATING) : branch;
    }

    /** The name of a Git branch as that of a branch, with a number when another one or Amplify's own has it. */
    private String free(Gen3Deployment deployment, String gitBranch) {
        String label = Gen3Aliases.label(gitBranch);
        String base = Gen3Aliases.shortened(label.isEmpty() ? "branch" : label, MAX_NAME - 6);
        String name = base;
        for (int number = 2; PRODUCTION.equals(name) || SOURCE_UPLOAD.equals(name) || store.find(deployment.region(),
                deployment.appName(), deployment.environmentName(), name).isPresent(); number++) {
            name = base + "-" + number;
        }
        return name;
    }

    /**
     * Records how the start of a database ended. One that served before stays READY when it does not start again, and
     * one that started is READY whatever another deployment to the branch met.
     */
    private void settle(Gen3Branch branch, String status) {
        synchronized (gen3.lock()) {
            store.current(branch).filter(current -> Gen3Branch.READY.equals(status)
                            || Gen3Branch.CREATING.equals(current.status()))
                    .ifPresent(current -> store.put(current.as(status)));
        }
    }

    /**
     * Records the database settings of a deployment. What it does not set stays as it is, and a new database has a
     * maximum of 1 capacity unit (Amplify User Guide, "Capacity").
     */
    private void apply(Gen3Branch branch, JsonNode settings) {
        synchronized (gen3.lock()) {
            store.current(branch).ifPresent(current -> {
                ObjectNode applied = AmplifyGen3Service.object().put("MaxBackendCapacityUnits", 1);
                for (JsonNode known : new JsonNode[] {current.database(), settings}) {
                    if (known instanceof ObjectNode values) {
                        applied.setAll(values);
                    }
                }
                store.put(current.withDatabase(applied));
            });
        }
    }

    /**
     * Has the branch of a deployment that went live use its sign-in settings, and notes when the first one did. Called
     * with the service's lock.
     */
    void live(Gen3Deployment deployment) {
        if (deployment.backend() == null) {
            return;
        }
        JsonNode auth = deployment.backend().auth();
        Map<String, String> emails = deployment.backend().emailTemplates();
        store.find(deployment.region(), deployment.appName(), deployment.environmentName(),
                deployment.backend().branchName()).ifPresent(branch -> {
                    Gen3Branch noted = branch.deployedAt() == null ? branch.deployed(deployment.endedAt()) : branch;
                    Gen3Branch changed = auth == null ? noted : noted.withAuth(auth.stringValue(null),
                            Gen3AuthSettings.secrets(auth.stringValue(null), deployment.variables()));
                    store.put(emails == null ? changed : changed.withEmailTemplates(emails));
                });
    }

    /** Starts the database. A branch that was deleted meanwhile leaves none behind. */
    private EndpointInfo wake(Gen3Branch branch) throws SQLException {
        EndpointInfo endpoint = databases.wake(branch);
        Optional<Gen3Branch> current = store.current(branch);
        if (current.isEmpty()) {
            databases.remove(branch);
            throw new SQLException("The branch " + branch.name() + " was deleted.");
        }
        return endpoint;
    }

    private Gen3Branch require(String appName, String environmentName, String name, String region) {
        gen3.requireEnvironment(appName, environmentName, region);
        return store.find(region, appName, environmentName, name).orElseThrow(() -> notFound(name));
    }

    private static AwsException notFound(String name) {
        return AmplifyGen3Service.notFound("Branch with name '" + name + "' not found");
    }

    static boolean isProduction(Gen3Environment environment) {
        return Gen3Settings.PRODUCTION.equals(environment.type());
    }

    private static ObjectNode named(String appName, String environmentName, String name) {
        return AmplifyGen3Service.named(appName, environmentName).put("BranchName", name);
    }
}
