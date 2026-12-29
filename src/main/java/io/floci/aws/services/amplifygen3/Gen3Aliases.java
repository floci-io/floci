package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.services.amplifygen3.model.Gen3Alias;
import io.floci.aws.services.amplifygen3.model.Gen3Alias.Preview;
import io.floci.aws.services.amplifygen3.model.Gen3Alias.Rollout;
import io.floci.aws.services.amplifygen3.model.Gen3Deployment;
import io.floci.aws.services.amplifygen3.model.Gen3Deployment.GitSource;
import io.floci.aws.services.amplifygen3.model.Gen3Environment;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.security.SecureRandom;
import java.time.Clock;
import java.util.Locale;
import java.util.Optional;

/**
 * The alias of each environment, which routes its URL to a deployment, at once or gradually.
 *
 * <p>Nothing runs while a rollout goes on. Its stages have the times they take effect, so whoever reads the alias first
 * brings it up to date, with the times things happened at.
 */
@ApplicationScoped
public class Gen3Aliases {

    static final String DOMAIN = ".amplify.app";
    /** Of a host name, and what is left of an alias name with a prefix and a suffix. */
    private static final int MAX_LABEL = 63;
    private static final int MAX_NAME = 100;
    private static final String LABEL_ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789";

    private final AmplifyGen3Service gen3;
    private final Gen3DeploymentStore store;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();

    @Inject
    public Gen3Aliases(AmplifyGen3Service gen3, Gen3DeploymentStore store, Clock clock) {
        this.gen3 = gen3;
        this.store = store;
        this.clock = clock;
    }

    public Gen3Alias get(String appName, String environmentName, String name, String region) {
        AmplifyGen3RequestShapes.check("GetAlias", identified(appName, environmentName, name));
        synchronized (gen3.lock()) {
            return require(appName, environmentName, name, region);
        }
    }

    public PaginatedResult<Gen3Alias> list(String appName, String environmentName, Integer maxResults,
                                           String nextToken, String region) {
        AmplifyGen3RequestShapes.check("ListAliases", AmplifyGen3Service.paged(
                AmplifyGen3Service.named(appName, environmentName), maxResults, nextToken));
        synchronized (gen3.lock()) {
            gen3.requireEnvironment(appName, environmentName, region);
            current(region, appName, environmentName);
            return AmplifyGen3Service.page(store.aliasesOf(region, appName, environmentName),
                    Gen3Alias::name, maxResults, nextToken);
        }
    }

    /** Deletes an alias. What it routed to stays, and the next deployment of its kind that succeeds gets a new one. */
    public void delete(String appName, String environmentName, String name, String region) {
        AmplifyGen3RequestShapes.check("DeleteAlias", identified(appName, environmentName, name));
        synchronized (gen3.lock()) {
            store.deleteAlias(require(appName, environmentName, name, region));
        }
    }

    /** Routes the alias to another deployment, at once unless the request has a gradual schedule. */
    public Gen3Alias route(String appName, String environmentName, String name, JsonNode request, String region) {
        AmplifyGen3RequestShapes.check("UpdateAliasRouting", AmplifyGen3Service.with(AmplifyGen3Service.with(
                AmplifyGen3Service.with(request, "AppName", appName), "EnvironmentName", environmentName),
                "AliasName", name));
        JsonNode routing = request.get("RoutingConfig").get(0);
        String id = routing.get("DeploymentId").stringValue();
        String preset = Gen3Settings.preset(request);
        synchronized (gen3.lock()) {
            Gen3Alias alias = require(appName, environmentName, name, region);
            if (alias.rolling()) {
                throw Gen3Settings.invalid("A gradual rollout is in progress for alias '" + name
                        + "'. Cancel it with CancelGradualRollout, or wait for it to end.");
            }
            if (routing.get("Weight").intValue() != 100) {
                throw Gen3Settings.invalid("The Weight of a RoutingConfig with one deployment must be 100.");
            }
            Gen3Settings.checkRollout(gen3.requireEnvironment(appName, environmentName, region).type(), preset);
            if (alias.preview() != null && !Gen3Rollouts.ALL_AT_ONCE.equals(preset)) {
                throw Gen3Settings.invalid("The alias of a branch or a pull request has no gradual rollout.");
            }
            Gen3Deployment target = store.find(region, appName, environmentName, id).orElseThrow(() ->
                    AmplifyGen3Service.notFound("Deployment with id '" + id + "' not found"));
            if (!Gen3Deployment.SUCCEEDED.equals(target.status())) {
                throw Gen3Settings.invalid("Deployment '" + id + "' cannot serve traffic: it is " + target.status()
                        + ".");
            }
            Gen3Alias routed = moved(alias, id, preset, now());
            store.putAlias(routed);
            return routed;
        }
    }

    /** Ends a rollout with all traffic on the deployment before it. */
    public void cancelRollout(String appName, String environmentName, String name, String region) {
        AmplifyGen3RequestShapes.check("CancelGradualRollout", identified(appName, environmentName, name));
        synchronized (gen3.lock()) {
            Gen3Alias alias = require(appName, environmentName, name, region);
            if (!alias.rolling()) {
                throw Gen3Settings.invalid("No gradual rollout is in progress for alias '" + name + "'.");
            }
            double now = now();
            store.putAlias(alias.withRollout(alias.preset(), alias.rollout().ended(Rollout.CANCELLED, now), now));
            // What succeeded during the rollout was waiting for it to end.
            current(region, appName, environmentName);
        }
    }

    /**
     * Routes the environment to a deployment that has just succeeded, if it follows the latest one. One that a newer
     * deployment of another source overtook is not the latest. The first one gets the alias in any case, since a
     * promotion needs an alias to change.
     */
    void deployed(Gen3Deployment deployment) {
        String region = deployment.region();
        Gen3Environment environment = gen3.requireEnvironment(deployment.appName(), deployment.environmentName(),
                region);
        Optional<Gen3Alias> alias = current(region, deployment.appName(), deployment.environmentName());
        if (alias.isEmpty()) {
            store.putAlias(created(deployment, environment));
        } else if (followsLatest(environment) && !alias.get().rolling() && !alias.get().serves(deployment.id())
                && newest(deployment)) {
            store.putAlias(moved(alias.get(), deployment.id(), Gen3Settings.preset(environment.settings()),
                    deployment.endedAt()));
        }
        if (deployment.git() != null) {
            preview(deployment, environment);
        }
    }

    /** Routes the URL of the branch or pull request to the deployment. The first push or pull request makes it. */
    private void preview(Gen3Deployment deployment, Gen3Environment environment) {
        GitSource git = deployment.git();
        Preview preview = git.pullRequest() == null ? new Preview(Preview.BRANCH, git.ref())
                : new Preview(Preview.PULL_REQUEST, git.pullRequest());
        Optional<Gen3Alias> alias = ofPreview(deployment.region(), deployment.appName(),
                deployment.environmentName(), preview);
        if (alias.isPresent()) {
            store.putAlias(alias.get().routedTo(deployment.id(), deployment.endedAt()));
        } else if (git.preview()) {
            store.putAlias(created(deployment, environment, preview));
        }
    }

    private Optional<Gen3Alias> ofPreview(String region, String appName, String environmentName, Preview preview) {
        return store.aliasesOf(region, appName, environmentName).stream()
                .filter(alias -> preview.equals(alias.preview())).findFirst();
    }

    /** Takes the URL of a pull request that is closed. Called with the service's lock. */
    void closed(String region, String appName, String environmentName, String pullRequest) {
        ofPreview(region, appName, environmentName, new Preview(Preview.PULL_REQUEST, pullRequest))
                .ifPresent(store::deleteAlias);
    }

    private boolean newest(Gen3Deployment succeeded) {
        return store.ofEnvironment(succeeded.region(), succeeded.appName(), succeeded.environmentName()).stream()
                .filter(deployment -> Gen3Deployment.SUCCEEDED.equals(deployment.status())).findFirst()
                .filter(deployment -> deployment.id().equals(succeeded.id())).isPresent();
    }

    /**
     * The alias of an environment, once what was due has happened: a rollout whose last stage has come is completed,
     * and the newest deployment that succeeded meanwhile starts its own.
     */
    Optional<Gen3Alias> current(String region, String appName, String environmentName) {
        Optional<Gen3Alias> stored = store.alias(region, appName, environmentName);
        if (stored.isEmpty() || stored.get().rollout() == null) {
            return stored;
        }
        Gen3Environment environment = gen3.requireEnvironment(appName, environmentName, region);
        Gen3Alias alias = stored.get();
        while (true) {
            if (alias.rolling()) {
                Rollout rollout = alias.rollout();
                double end = rollout.stages().getLast().effectiveAt();
                if (end > now()) {
                    break;
                }
                alias = alias.routedTo(rollout.targetId(), end)
                        .withRollout(alias.preset(), rollout.ended(Rollout.COMPLETED, end), end);
            }
            Optional<Gen3Deployment> waiting = waitingFor(alias);
            if (waiting.isEmpty() || !followsLatest(environment)) {
                break;
            }
            alias = moved(alias, waiting.get().id(), Gen3Settings.preset(environment.settings()),
                    alias.rollout().endedAt());
            if (!alias.rolling()) {
                break;
            }
        }
        if (!alias.equals(stored.get())) {
            store.putAlias(alias);
        }
        return Optional.of(alias);
    }

    /** {@code stored} as it is now, or empty when it was deleted meanwhile. */
    Optional<Gen3Alias> current(Gen3Alias stored) {
        return stored.preview() == null ? current(stored.region(), stored.appName(), stored.environmentName())
                : named(stored.region(), stored.appName(), stored.environmentName(), stored.name());
    }

    private Optional<Gen3Alias> named(String region, String appName, String environmentName, String name) {
        return store.aliasesOf(region, appName, environmentName).stream()
                .filter(alias -> alias.name().equals(name)).findFirst();
    }

    /** The newest deployment that succeeded during the alias's last rollout, and is newer than what that rolled out. */
    private Optional<Gen3Deployment> waitingFor(Gen3Alias alias) {
        Rollout rollout = alias.rollout();
        return store.ofEnvironment(alias.region(), alias.appName(), alias.environmentName()).stream()
                .takeWhile(deployment -> !deployment.id().equals(rollout.targetId()))
                .filter(deployment -> Gen3Deployment.SUCCEEDED.equals(deployment.status())
                        && !deployment.id().equals(rollout.sourceId())
                        && deployment.endedAt() >= rollout.startedAt() && deployment.endedAt() <= rollout.endedAt())
                .findFirst();
    }

    private static Gen3Alias moved(Gen3Alias alias, String id, String preset, double now) {
        return Gen3Rollouts.ALL_AT_ONCE.equals(preset) || id.equals(alias.deploymentId())
                ? alias.withRollout(preset, null, now).routedTo(id, now)
                : alias.withRollout(preset, Gen3Rollouts.start(preset, alias.deploymentId(), id, now), now);
    }

    private Gen3Alias created(Gen3Deployment deployment, Gen3Environment environment) {
        String name = Gen3Settings.CUSTOM.equals(environment.type()) ? "env-" + environment.name()
                : environment.name();
        return new Gen3Alias(deployment.accountId(), deployment.region(), deployment.appName(), environment.name(),
                name, environment.arn() + "/alias/" + name,
                promised(deployment, environment).orElseGet(() -> host(deployment, environment)),
                deployment.id(), Gen3Settings.preset(environment.settings()), null, deployment.endedAt(),
                deployment.endedAt(), null);
    }

    /** AWS documents neither name. Floci's have the branch or the number in them, as far as a host name has room. */
    private Gen3Alias created(Gen3Deployment deployment, Gen3Environment environment, Preview preview) {
        boolean branch = Preview.BRANCH.equals(preview.type());
        String label = label(branch ? preview.source() : "pr-" + preview.source());
        String name = branch ? "branch-" + shortened(label, MAX_NAME) : label;
        while (name.endsWith("-") || named(deployment.region(), deployment.appName(), environment.name(), name)
                .isPresent()) {
            name = name.replaceAll("-$", "") + "-" + suffix();
        }
        String host;
        do {
            String own = "-" + suffix() + "--" + deployment.appName();
            host = hostOf(shortened(label.isEmpty() ? "branch" : label, MAX_LABEL - own.length()) + own);
        } while (store.aliasOfHost(host).isPresent());
        return new Gen3Alias(deployment.accountId(), deployment.region(), deployment.appName(), environment.name(),
                name, environment.arn() + "/alias/" + name, host, deployment.id(), Gen3Rollouts.ALL_AT_ONCE, null,
                deployment.endedAt(), deployment.endedAt(), preview);
    }

    /** What of the name of a Git branch can be part of a host name or of an ARN. */
    static String label(String source) {
        return source.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("^-|-$", "");
    }

    static String shortened(String text, int length) {
        return text.length() <= length ? text : text.substring(0, length).replaceAll("-$", "");
    }

    /** The host of the environment's alias, which the first deployment is built with before there is one. */
    String hostOf(Gen3Deployment deployment, Gen3Environment environment) {
        return current(deployment.region(), deployment.appName(), environment.name()).map(Gen3Alias::host)
                .orElseGet(() -> host(deployment, environment));
    }

    /** The host that the first deployment was built with, unless another alias got it meanwhile. */
    private Optional<String> promised(Gen3Deployment deployment, Gen3Environment environment) {
        return deployment.backend() == null || Gen3Settings.PREVIEW.equals(environment.type()) ? Optional.empty()
                : Optional.ofNullable(deployment.variables().get(Gen3ApiKeys.APP_VARIABLE))
                        .map(variable -> variable.value().substring("https://".length()))
                        .filter(host -> store.aliasOfHost(host).isEmpty());
    }

    /** Production has the app's own name, unless an app of another Region or account has it already. */
    private String host(Gen3Deployment deployment, Gen3Environment environment) {
        String appName = deployment.appName();
        boolean production = Gen3Settings.PRODUCTION.equals(environment.type());
        String host = production ? hostOf(appName) : null;
        while (host == null || store.aliasOfHost(host).isPresent() || store.isPromised(host, deployment)) {
            host = hostOf(production ? appName + "-" + suffix() : environment.name() + "-" + suffix() + "--" + appName);
        }
        return host;
    }

    /** In lower case, as visitors are looked up: a host name has no case, and the name of an app does. */
    static String hostOf(String label) {
        return label.toLowerCase(Locale.ROOT) + DOMAIN;
    }

    private String suffix() {
        return random.ints(4, 0, LABEL_ALPHABET.length()).mapToObj(LABEL_ALPHABET::charAt)
                .collect(StringBuilder::new, StringBuilder::append, StringBuilder::append).toString();
    }

    private Gen3Alias require(String appName, String environmentName, String name, String region) {
        gen3.requireEnvironment(appName, environmentName, region);
        current(region, appName, environmentName);
        return named(region, appName, environmentName, name).orElseThrow(() ->
                AmplifyGen3Service.notFound("Alias with name '" + name + "' not found"));
    }

    private static boolean followsLatest(Gen3Environment environment) {
        return !"MANUAL".equals(environment.settings().path("Web").path("EnvironmentAliasConfig").path("RoutingMode")
                .stringValue(null));
    }

    private static ObjectNode identified(String appName, String environmentName, String name) {
        return AmplifyGen3Service.named(appName, environmentName).put("AliasName", name);
    }

    double now() {
        return EpochSeconds.fromInstant(clock.instant());
    }
}
