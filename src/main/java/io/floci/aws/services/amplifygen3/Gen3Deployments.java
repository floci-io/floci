package io.floci.aws.services.amplifygen3;

import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.FileTrees;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.concurrent.WorkerResetFence;
import io.floci.aws.services.amplify.AmplifyJobStore;
import io.floci.aws.services.amplify.AmplifySiteFiles;
import io.floci.aws.services.amplify.BuildContainers;
import io.floci.aws.services.amplify.RepositoryClone.Commit;
import io.floci.aws.services.amplify.RoleCredentials;
import io.floci.aws.services.amplifygen3.model.Gen3Branch;
import io.floci.aws.services.amplifygen3.model.Gen3Deployment;
import io.floci.aws.services.amplifygen3.model.Gen3Deployment.Backend;
import io.floci.aws.services.amplifygen3.model.Gen3Deployment.GitSource;
import io.floci.aws.services.amplifygen3.model.Gen3Deployment.Migration;
import io.floci.aws.services.amplifygen3.model.Gen3Environment;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.SQLException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;

/**
 * The deployments of uploaded apps. The zip is really unpacked and its site stored, in the background.
 *
 * <p>As in the Amplify User Guide, the uploads to one environment are deployed one at a time. Of those that wait only
 * the newest runs, and the older ones end as {@code CANCELLED}. The last 50 that succeeded are kept.
 */
@ApplicationScoped
public class Gen3Deployments implements Resettable {

    private static final Logger LOG = Logger.getLogger(Gen3Deployments.class);
    private static final String ID_ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789";
    private static final int ID_LENGTH = 10;
    // Amplify User Guide, "Deployment retention" and "Service quotas".
    private static final int RETAINED = 50;
    private static final int MAX_FILES = 10_000;
    private static final long MAX_FILE_BYTES = 100L * 1024 * 1024;

    private final AmplifyGen3Service gen3;
    private final Gen3DeploymentStore deployments;
    private final Gen3Aliases aliases;
    private final Gen3Branches branches;
    private final Gen3ApiKeys keys;
    private final Gen3Migrations migrations;
    private final Gen3Site site;
    private final TlsCertificateManager certificates;
    private final Gen3SourceUploads uploads;
    private final Gen3Builder builder;
    private final BuildContainers containers;
    private final Gen3Servers servers;
    private final Gen3SessionPolicies policies;
    private final RoleCredentials credentials;
    private final AmplifyJobStore buckets;
    private final AmplifySiteFiles siteFiles;
    private final RegionResolver regionResolver;
    private final Clock clock;
    private final Executor workers;
    private final SecureRandom random = new SecureRandom();
    // Taken before the service's lock, never inside it: a start waits here for a reset, which waits for the workers.
    private final Object startLock = new Object();
    private final WorkerResetFence resetFence = new WorkerResetFence(startLock, "Amplify Gen 3 deployment",
            () -> new AwsException("ThrottlingException",
                    "Deployments are not accepted while the emulator is resetting.", 429));

    @Inject
    public Gen3Deployments(AmplifyGen3Service gen3, Gen3DeploymentStore deployments, Gen3Aliases aliases,
                           Gen3Branches branches, Gen3ApiKeys keys, Gen3Migrations migrations, Gen3Site site,
                           TlsCertificateManager certificates, Gen3SourceUploads uploads, Gen3Builder builder,
                           BuildContainers containers, Gen3Servers servers, Gen3SessionPolicies policies,
                           RoleCredentials credentials, AmplifyJobStore buckets, AmplifySiteFiles siteFiles,
                           RegionResolver regionResolver, Clock clock) {
        this(gen3, deployments, aliases, branches, keys, migrations, site, certificates, uploads, builder, containers,
                servers, policies, credentials, buckets, siteFiles, regionResolver, clock,
                task -> Thread.ofVirtual().start(task));
    }

    Gen3Deployments(AmplifyGen3Service gen3, Gen3DeploymentStore deployments, Gen3Aliases aliases,
                    Gen3Branches branches, Gen3ApiKeys keys, Gen3Migrations migrations, Gen3Site site,
                    TlsCertificateManager certificates, Gen3SourceUploads uploads, Gen3Builder builder,
                    BuildContainers containers, Gen3Servers servers, Gen3SessionPolicies policies,
                    RoleCredentials credentials, AmplifyJobStore buckets, AmplifySiteFiles siteFiles,
                    RegionResolver regionResolver, Clock clock, Executor workers) {
        this.gen3 = gen3;
        this.deployments = deployments;
        this.aliases = aliases;
        this.branches = branches;
        this.keys = keys;
        this.migrations = migrations;
        this.site = site;
        this.certificates = certificates;
        this.uploads = uploads;
        this.builder = builder;
        this.containers = containers;
        this.servers = servers;
        this.policies = policies;
        this.credentials = credentials;
        this.buckets = buckets;
        this.siteFiles = siteFiles;
        this.regionResolver = regionResolver;
        this.clock = clock;
        this.workers = workers;
        deployments.failInterrupted(now());
    }

    public Gen3Deployment create(String appName, String environmentName, JsonNode request, String region) {
        AmplifyGen3RequestShapes.check("CreateDeployment", AmplifyGen3Service.with(AmplifyGen3Service.with(request,
                "AppName", appName), "EnvironmentName", environmentName));
        gen3.requireEnvironment(appName, environmentName, region);
        JsonNode source = request.path("SourceConfig").path("ManualUploadSource");
        JsonNode git = request.path("SourceConfig").path("GitSource");
        if (!source.isObject() && !git.isObject()) {
            throw Gen3Settings.invalid("SourceConfig must have a ManualUploadSource or a GitSource.");
        }
        String uploadId = source.isObject()
                ? uploads.require(source.get("SourceUploadId").stringValue(), region).id() : null;
        GitSource repository = git.isObject() ? repository(appName, git.get("GitRef").stringValue(), region) : null;
        return create(appName, environmentName, uploadId,
                source.isObject() ? source.get("SourceType").stringValue() : Gen3Deployment.SOURCE_CODE,
                request.path("Description").stringValue(null), AmplifyGen3Service.tags(request), repository,
                request.path("BranchArn").stringValue(null),
                "CREATE_NEW".equals(request.path("PublishableKeyAction").stringValue(null)), true, region);
    }

    /** Deploys a commit that a Git provider told of. */
    Gen3Deployment create(String appName, String environmentName, GitSource commit, String region) {
        return create(appName, environmentName, null, Gen3Deployment.SOURCE_CODE, null, Map.of(), commit, null,
                false, false, region);
    }

    /** What is not deployed yet of a pull request gets no URL any more. Called with the service's lock. */
    void closed(String region, String appName, String environmentName, String pullRequest) {
        deployments.ofEnvironment(region, appName, environmentName).stream().filter(Gen3Deployment::unfinished)
                .filter(deployment -> deployment.git() != null
                        && pullRequest.equals(deployment.git().pullRequest()))
                .forEach(deployment -> deployments.put(deployment.withGit(deployment.git().withoutPreview())));
        aliases.closed(region, appName, environmentName, pullRequest);
    }

    /**
     * @param refused whether a role that Amplify cannot assume refuses the deployment. One that no caller waits for
     *                fails with it.
     */
    private Gen3Deployment create(String appName, String environmentName, String uploadId, String sourceType,
                                  String description, Map<String, String> tags, GitSource repository,
                                  String branchArn, boolean newKey, boolean refused, String region) {
        Gen3Environment environment = gen3.requireEnvironment(appName, environmentName, region);
        Backend backend = branches.backendOf(appName, environment, branchArn, newKey, region);
        String id = newId(region, appName, environmentName);
        Gen3Deployment created = new Gen3Deployment(regionResolver.getAccountId(), region, appName, environmentName, id,
                environment.arn() + "/deployment/" + id, uploadId,
                sourceType, description, tags, gen3.deployedVariables(environment, region),
                Gen3Deployment.QUEUED, null, null, now(), null, null, null, null, repository,
                backend, policies.roleOf(environment, backend != null, region));
        if (refused) {
            credentials.refusal(Gen3Servers.roleOf(created, null)).ifPresent(reason -> {
                throw new AwsException("RoleNotAssumableException", reason, 409);
            });
        }
        List<String> hosts = new ArrayList<>(Gen3Site.LOCAL_HOSTS);
        if (backend != null) {
            hosts.addAll(branches.certificateHosts());
        }
        certificates.ensureHosts(hosts);
        // Before the locks, since a large zip takes a while.
        if (uploadId != null) {
            deployments.copyZip(Gen3SourceUploads.objectKey(uploadId), created);
        }
        try {
            return start(created);
        } catch (RuntimeException e) {
            deployments.deleteZip(created);
            throw e;
        }
    }

    /** The {@code ref} of the repository the app is connected to. */
    private GitSource repository(String appName, String ref, String region) {
        for (JsonNode connected : gen3.requireApp(appName, region).settings().path("SourceConfig")) {
            return new GitSource(ref, connected.get("RepositoryUrl").stringValue(),
                    connected.path("Owner").stringValue(null));
        }
        throw Gen3Settings.invalid("App '" + appName + "' is not connected to a Git repository.");
    }

    /** Puts a deployment in the place of those of its source that wait, and runs it if none of them is in progress. */
    private Gen3Deployment start(Gen3Deployment created) {
        synchronized (startLock) {
            int generation = resetFence.admit();
            boolean idle;
            synchronized (gen3.lock()) {
                gen3.requireEnvironment(created.appName(), created.environmentName(), created.region());
                List<Gen3Deployment> unfinished = deployments
                        .ofEnvironment(created.region(), created.appName(), created.environmentName()).stream()
                        .filter(Gen3Deployment::unfinished).filter(created::sameSource).toList();
                double now = now();
                for (Gen3Deployment waiting : unfinished) {
                    if (Gen3Deployment.QUEUED.equals(waiting.status())) {
                        deployments.put(waiting.ended(Gen3Deployment.CANCELLED,
                                "A newer deployment of the environment replaced it.", "COLLAPSED", now));
                        deployments.deleteZip(waiting);
                    }
                }
                idle = unfinished.stream().noneMatch(running -> Gen3Deployment.IN_PROGRESS.equals(running.status()));
                deployments.put(idle ? created.started(now) : created);
            }
            if (idle) {
                dispatch(created, generation);
            }
            return created;
        }
    }

    public Gen3Deployment get(String appName, String environmentName, String id, String region) {
        AmplifyGen3RequestShapes.check("GetDeployment", identified(appName, environmentName, id));
        return require(appName, environmentName, id, region);
    }

    public PaginatedResult<Gen3Deployment> list(String appName, String environmentName, Integer maxResults,
                                                String nextToken, String region) {
        AmplifyGen3RequestShapes.check("ListDeploymentsForEnvironment", AmplifyGen3Service.paged(
                AmplifyGen3Service.named(appName, environmentName), maxResults, nextToken));
        gen3.requireEnvironment(appName, environmentName, region);
        return page(deployments.ofEnvironment(region, appName, environmentName), maxResults, nextToken);
    }

    public PaginatedResult<Gen3Deployment> list(String appName, Integer maxResults, String nextToken, String region) {
        AmplifyGen3RequestShapes.check("ListDeploymentsForApp",
                AmplifyGen3Service.paged(AmplifyGen3Service.named(appName), maxResults, nextToken));
        gen3.requireApp(appName, region);
        return page(deployments.ofApp(region, appName), maxResults, nextToken);
    }

    /** Pages from the newest on, which the name a deployment is sorted by counts down to. */
    private static PaginatedResult<Gen3Deployment> page(List<Gen3Deployment> found, Integer maxResults,
                                                        String nextToken) {
        return AmplifyGen3Service.page(found, deployment -> "%019d-%s".formatted(
                Long.MAX_VALUE - EpochSeconds.toMillis(deployment.createdAt()), deployment.id()), maxResults,
                nextToken);
    }

    /** Deletes a deployment with its site. One that is being deployed or serves traffic is refused. */
    public void delete(String appName, String environmentName, String id, String region) {
        AmplifyGen3RequestShapes.check("DeleteDeployment", identified(appName, environmentName, id));
        synchronized (gen3.lock()) {
            Gen3Deployment deployment = require(appName, environmentName, id, region);
            if (Gen3Deployment.IN_PROGRESS.equals(deployment.status())) {
                throw new AwsException("ConflictException", "Deployment '" + id + "' is in progress.", 409);
            }
            aliases.current(region, appName, environmentName);
            if (deployments.isServed(deployment)) {
                throw new AwsException("ConflictException",
                        "Deployment '" + id + "' serves traffic. Route its alias to another deployment first.", 409);
            }
            deployments.delete(deployment);
        }
    }

    /** Checks a request to reset or revalidate a cache. Floci caches no site, so there is nothing left to do. */
    public void checkCacheRequest(String operation, JsonNode request, String region) {
        AmplifyGen3RequestShapes.check(operation, request);
        require(request.get("AppName").stringValue(), request.get("EnvironmentName").stringValue(),
                request.get("DeploymentId").stringValue(), region);
    }

    // ------------------------------------------------------------- deploying

    private void dispatch(Gen3Deployment deployment, int generation) {
        try {
            workers.execute(() -> RequestScopes.runAs(deployment.accountId(), deployment.region(),
                    () -> resetFence.run(() -> work(deployment, generation))));
        } catch (RuntimeException e) {
            end(deployment, generation, Gen3Deployment.FAILED, e.getMessage(), "INTERNAL_SERVICE_ERROR");
            throw e;
        }
    }

    /** Deploys {@code first}, and then what came to wait for it meanwhile. */
    private void work(Gen3Deployment first, int generation) {
        Optional<Gen3Deployment> next = Optional.of(first);
        while (next.isPresent()) {
            next = deploy(next.get(), generation);
        }
    }

    private void checkRole(Gen3Deployment deployment) throws Gen3Builder.BuildException {
        if (deployment.role() == null) {
            return;
        }
        Optional<String> refusal = credentials.refusal(Gen3Servers.roleOf(deployment, null));
        if (refusal.isPresent()) {
            throw new Gen3Builder.BuildException("ROLE_NOT_ASSUMABLE", refusal.get(), null);
        }
        // AWS documents that the deployment fails, but not with what code.
        if (Gen3SessionPolicies.tooLarge(deployment.role())) {
            throw new Gen3Builder.BuildException("BINDING_RESOLUTION_FAILED", "The session policy of the deployment is "
                    + "larger than " + Gen3SessionPolicies.MAX_BYTES + " bytes. Disconnect an integration.", null);
        }
    }

    /** Answers the deployment to go on with. */
    private Optional<Gen3Deployment> deploy(Gen3Deployment deployment, int generation) {
        String status = Gen3Deployment.FAILED;
        String reason;
        String code;
        try {
            checkRole(deployment);
            Gen3Branch branch = deployment.backend() == null ? null
                    : branches.use(deployment, name -> onBranch(deployment, name));
            Gen3Deployment running = branch == null ? deployment : bind(deployment, branch);
            Gen3Builder.BeforeBuild migrating = (folder, config, emails) -> {
                if (branch != null) {
                    authenticate(running, config, emails);
                    migrate(deployment, branch, folder);
                }
            };
            String bucket = buckets.ensureBucket(deployment.accountId(), deployment.region());
            String zip = Gen3DeploymentStore.zipKey(deployment);
            boolean fromGit = deployment.git() != null;
            if (fromGit || siteFiles.exists(bucket, zip)) {
                String folder = Gen3DeploymentStore.siteFolder(deployment);
                BooleanSupplier wanted = () -> resetFence.isCurrent(generation);
                if (fromGit) {
                    siteFiles.deployMade(bucket, folder, wanted, work -> {
                        Path made = build(deployment, generation, settings -> builder.buildRepository(running,
                                settings, work, commit -> cloned(deployment, commit), migrating));
                        Gen3Manifest.check(made);
                        return made;
                    });
                } else {
                    siteFiles.deployZip(bucket, zip, folder, MAX_FILES, MAX_FILE_BYTES, wanted, (source, work) -> {
                        Path made = deployment.fromSource() ? build(deployment, generation,
                                settings -> builder.build(running, settings, source, work, migrating))
                                : prebuilt(deployment, source, migrating);
                        Gen3Manifest.check(made);
                        return made;
                    });
                }
                site.rules(bucket, Gen3DeploymentStore.siteFolder(deployment), deployment.environmentName());
                status = Gen3Deployment.SUCCEEDED;
                reason = null;
                code = null;
            } else {
                reason = "No zip was uploaded to the source upload " + deployment.sourceUploadId() + ".";
                code = "SOURCE_DOWNLOAD_FAILED";
            }
        } catch (IOException | SQLException | RuntimeException e) {
            LOG.warnv(e, "Amplify Gen 3 deployment {0} failed", deployment.arn());
            reason = e.getMessage();
            code = switch (e) {
                case Gen3Builder.BuildException failed -> failed.code();
                case IOException unreadable -> "SOURCE_DOWNLOAD_FAILED";
                case IllegalArgumentException invalid -> "CONFIG_RETRIEVAL_FAILED";
                default -> "INTERNAL_SERVICE_ERROR";
            };
        }
        End end = end(deployment, generation, status, reason, code);
        deployments.deleteZip(deployment);
        if (!end.recorded() || !Gen3Deployment.SUCCEEDED.equals(status)) {
            // Failed, or gone with its app or a reset while its files were being stored.
            deployments.deleteSite(deployment);
        }
        return end.next();
    }

    /**
     * Applies the migrations of an app that is built already, and takes them and the templates of its emails out of the
     * files to serve.
     */
    private static Path prebuilt(Gen3Deployment deployment, Path source, Gen3Builder.BeforeBuild migrating)
            throws IOException {
        Path migrations = Gen3Builder.migrationsIn(deployment, source);
        Path emails = Gen3Builder.emailsIn(deployment, source);
        migrating.run(migrations, Gen3Builder.text(source.resolve(Gen3SiteRules.FILE)), emails);
        if (emails != null && Files.isDirectory(emails)) {
            FileTrees.delete(emails);
        }
        if (migrations == null || !Files.isDirectory(migrations)) {
            return source;
        }
        if (Files.isSameFile(migrations, source)) {
            // The site is there too.
            for (Path file : Gen3Migrations.filesIn(source)) {
                Files.delete(file);
            }
        } else {
            FileTrees.delete(migrations);
        }
        return source;
    }

    /**
     * Records the sign-in settings and the templates of its emails that the deployment sends to its branch.
     *
     * @throws IllegalArgumentException for settings or templates Amplify cannot use, with the reason
     */
    private void authenticate(Gen3Deployment deployment, Optional<String> config, Path emails) throws IOException {
        String sent = Gen3AuthSettings.sent(config, deployment.environmentName(), deployment.backend().auth(),
                deployment.variables());
        Map<String, String> templates = Gen3EmailTemplates.read(emails);
        if (sent == null && templates == null) {
            return;
        }
        synchronized (gen3.lock()) {
            find(deployment).ifPresent(current -> deployments.put(
                    current.withAuth(sent == null ? null : StringNode.valueOf(sent), templates)));
        }
    }

    /** Applies the migrations in {@code folder} to the branch. The build starts only when all are applied. */
    private void migrate(Gen3Deployment deployment, Gen3Branch branch, Path folder) throws IOException {
        double started = now();
        migrated(deployment, new Migration(Gen3Deployment.IN_PROGRESS, started, null, List.of(), List.of()));
        Gen3Migrations.Outcome outcome;
        try {
            outcome = migrations.apply(branch, folder);
        } catch (IOException e) {
            notMigrated(deployment, started);
            throw new Gen3Builder.BuildException("MIGRATION_FAILED",
                    "The migrations could not be read: " + e.getMessage(), e);
        } catch (SQLException e) {
            notMigrated(deployment, started);
            throw new IllegalStateException("The database of the branch did not answer: " + e.getMessage(), e);
        } catch (RuntimeException e) {
            notMigrated(deployment, started);
            throw e;
        }
        String failure = outcome.failure();
        migrated(deployment, new Migration(failure == null ? Gen3Deployment.SUCCEEDED : Gen3Deployment.FAILED, started,
                now(), outcome.applied(), outcome.skipped()));
        List<String> lines = new ArrayList<>(outcome.applied().stream().map(id -> "Applied " + id).toList());
        if (failure != null) {
            lines.add(failure);
        }
        if (!lines.isEmpty()) {
            builder.logMigration(deployment, lines);
        }
        if (failure != null) {
            throw new Gen3Builder.BuildException("MIGRATION_FAILED", failure, null);
        }
    }

    private void notMigrated(Gen3Deployment deployment, double started) {
        migrated(deployment, new Migration(Gen3Deployment.FAILED, started, now(), List.of(), List.of()));
    }

    private void migrated(Gen3Deployment deployment, Migration step) {
        synchronized (gen3.lock()) {
            find(deployment).ifPresent(current -> deployments.put(current.withMigration(step)));
        }
    }

    /**
     * Builds the source of a deployment, unless it was deleted or wiped by a reset before its build could be
     * stopped.
     */
    private Path build(Gen3Deployment deployment, int generation, SiteBuild build) throws IOException {
        builder.accept(deployment);
        try {
            if (find(deployment).isEmpty() || !resetFence.isCurrent(generation)) {
                throw new IOException("The deployment was deleted.");
            }
            JsonNode settings = gen3.getApp(deployment.appName(), deployment.region()).settings();
            Path site = build.run(settings.path("Web").path("BuildConfig"));
            synchronized (gen3.lock()) {
                find(deployment).ifPresent(current -> deployments.put(current.built(now())));
            }
            return site;
        } finally {
            builder.forget(deployment);
        }
    }

    /** Builds a site with the {@code BuildConfig} of its app. */
    @FunctionalInterface
    private interface SiteBuild {
        Path run(JsonNode settings) throws IOException;
    }

    private void cloned(Gen3Deployment deployment, Commit commit) {
        synchronized (gen3.lock()) {
            find(deployment).ifPresent(current -> deployments.put(current.withGit(
                    current.git().at(commit.id(), commit.message(), commit.author()))));
        }
    }

    private void onBranch(Gen3Deployment deployment, String name) {
        synchronized (gen3.lock()) {
            find(deployment).ifPresent(current -> deployments.put(current.onBranch(name)));
        }
    }

    /** Gives the deployment the publishable key of its branch and the variables of the backend. */
    private Gen3Deployment bind(Gen3Deployment deployment, Gen3Branch branch) throws IOException {
        synchronized (gen3.lock()) {
            Gen3Deployment current = find(deployment).orElseThrow(() ->
                    new IllegalStateException("The deployment was deleted."));
            Gen3Deployment bound = keys.bound(current, branch);
            deployments.put(bound);
            return bound;
        }
    }

    private Optional<Gen3Deployment> find(Gen3Deployment deployment) {
        return deployments.find(deployment.region(), deployment.appName(), deployment.environmentName(),
                deployment.id());
    }

    /**
     * How a deployment ended. It is not {@code recorded} when it was deleted or wiped by a reset meanwhile, and then
     * nothing is {@code next}: an environment that was made anew under its name has a worker of its own.
     */
    private record End(boolean recorded, Optional<Gen3Deployment> next) {
    }

    /** Whether no later deployment to the same branch has succeeded, as one of another source can before this one. */
    private boolean isLatestOnBranch(Gen3Deployment ended) {
        return ended.backend() != null && deployments
                .ofEnvironment(ended.region(), ended.appName(), ended.environmentName()).stream()
                .filter(other -> Gen3Deployment.SUCCEEDED.equals(other.status()) && other.backend() != null
                        && ended.backend().branchName().equals(other.backend().branchName()))
                .findFirst().filter(latest -> latest.id().equals(ended.id())).isPresent();
    }

    /** Records the end, and in the same step starts the deployment that waits, so that no other can come between. */
    private End end(Gen3Deployment deployment, int generation, String status, String reason, String code) {
        synchronized (gen3.lock()) {
            Optional<Gen3Deployment> current = find(deployment);
            if (current.isEmpty() || !resetFence.isCurrent(generation)) {
                return new End(false, Optional.empty());
            }
            Gen3Deployment ended = current.get().ended(status, reason, code, now());
            deployments.put(ended);
            if (Gen3Deployment.SUCCEEDED.equals(status)) {
                if (isLatestOnBranch(ended)) {
                    branches.live(ended);
                }
                aliases.deployed(ended);
            }
            aliases.current(deployment.region(), deployment.appName(), deployment.environmentName());
            deployments.ofEnvironment(deployment.region(), deployment.appName(), deployment.environmentName()).stream()
                    .filter(kept -> Gen3Deployment.SUCCEEDED.equals(kept.status())).skip(RETAINED)
                    .filter(old -> !deployments.isServed(old)).forEach(old -> {
                        deployments.put(old.expired(now()));
                        deployments.deleteSite(old);
                    });
            deployments.stopUnrouted(deployment.region(), deployment.appName(), deployment.environmentName());
            Optional<Gen3Deployment> next = deployments
                    .ofEnvironment(deployment.region(), deployment.appName(), deployment.environmentName()).stream()
                    .filter(waiting -> Gen3Deployment.QUEUED.equals(waiting.status())).filter(ended::sameSource)
                    .findFirst();
            next.ifPresent(waiting -> deployments.put(waiting.started(now())));
            return new End(true, next);
        }
    }

    // --------------------------------------------------------------- helpers

    private Gen3Deployment require(String appName, String environmentName, String id, String region) {
        gen3.requireEnvironment(appName, environmentName, region);
        return deployments.find(region, appName, environmentName, id).orElseThrow(() ->
                AmplifyGen3Service.notFound("Deployment with id '" + id + "' not found"));
    }

    private String newId(String region, String appName, String environmentName) {
        String id;
        do {
            id = random.ints(ID_LENGTH, 0, ID_ALPHABET.length()).mapToObj(ID_ALPHABET::charAt)
                    .collect(StringBuilder::new, StringBuilder::append, StringBuilder::append).toString();
        } while (deployments.find(region, appName, environmentName, id).isPresent());
        return id;
    }

    private static ObjectNode identified(String appName, String environmentName, String id) {
        return AmplifyGen3Service.named(appName, environmentName).put("DeploymentId", id);
    }

    private double now() {
        return EpochSeconds.fromInstant(clock.instant());
    }

    @Override
    public void beforeReset() {
        // The wait for the workers is far shorter than a build. One accepted between the two is stopped after it.
        containers.stopAll();
        resetFence.beforeReset();
        containers.stopAll();
        servers.stopAll();
        // Now, since the reset wipes the record of them before it calls clear().
        deployments.removeDatabases();
    }

    @Override
    public void afterReset() {
        resetFence.afterReset();
        deployments.afterReset();
    }

    @Override
    public void clear() {
        deployments.clear();
    }
}
