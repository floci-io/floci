package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ReservedTags;
import io.floci.aws.core.common.TagHandler;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.amplifygen3.model.Gen3App;
import io.floci.aws.services.amplifygen3.model.Gen3Deployment;
import io.floci.aws.services.amplifygen3.model.Gen3Domain;
import io.floci.aws.services.amplifygen3.model.Gen3Environment;
import io.floci.aws.services.amplifygen3.model.Gen3Environment.Variable;
import io.floci.aws.services.amplifygen3.model.Gen3Integration;
import io.floci.aws.services.amplifygen3.model.Gen3NetworkConnector;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.UnaryOperator;

/**
 * Amplify Gen 3's apps, their environments and environment variables. An app starts with a production and a preview
 * environment. Floci has no plan to choose, so no request is refused for a plan's quota;
 * {@link #listPlanViolations} compares with the plan it names.
 *
 * <p>The refusals and answers follow what AWS answered in the checks of aws/aws-emulator-evaluation-suite.
 */
@ApplicationScoped
public class AmplifyGen3Service implements Resettable, TagHandler {

    static final String SERVICE = "amplifygen3";

    private static final int MAX_PER_PAGE = 50;
    private static final int LOG_RETENTION_DAYS = 7;
    private static final int MAX_VARIABLES_BYTES = 4096;
    /** The names the User Guide gives of those the runtime reserves. */
    private static final Set<String> RUNTIME_VARIABLES =
            Set.of("AWS_REGION", "AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY");
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final AccountAwareStorageBackend<Gen3App> apps;
    private final Gen3DeploymentStore deployments;
    private final Gen3DomainStore domains;
    private final Gen3AccessStore access;
    private final Gen3ConnectStore connect;
    private final Gen3GitConnections git;
    private final CloudWatchLogsService logs;
    private final RegionResolver regionResolver;
    private final Clock clock;
    private final Object lock = new Object();

    @Inject
    public AmplifyGen3Service(StorageFactory storageFactory, Gen3DeploymentStore deployments, Gen3DomainStore domains,
                              Gen3AccessStore access, Gen3ConnectStore connect, Gen3GitConnections git,
                              CloudWatchLogsService logs, RegionResolver regionResolver, Clock clock) {
        this(storageFactory.create(SERVICE, "amplifygen3-apps.json", new TypeReference<Map<String, Gen3App>>() {}),
                deployments, domains, access, connect, git, logs, regionResolver, clock);
    }

    AmplifyGen3Service(AccountAwareStorageBackend<Gen3App> apps, Gen3DeploymentStore deployments,
                       Gen3DomainStore domains, Gen3AccessStore access, Gen3ConnectStore connect,
                       Gen3GitConnections git, CloudWatchLogsService logs, RegionResolver regionResolver, Clock clock) {
        this.apps = apps;
        this.deployments = deployments;
        this.domains = domains;
        this.access = access;
        this.connect = connect;
        this.git = git;
        this.logs = logs;
        this.regionResolver = regionResolver;
        this.clock = clock;
    }

    // ------------------------------------------------------------------ apps

    public Gen3App createApp(JsonNode request, String region) {
        AmplifyGen3RequestShapes.check("CreateApp", request);
        String name = request.get("AppName").stringValue();
        Gen3Settings.checkName("app", name);
        Map<String, JsonNode> defaults = new HashMap<>();
        request.get("DefaultEnvironmentsConfiguration").forEach(environment ->
                defaults.put(environment.get("EnvironmentType").stringValue(), environment));
        if (defaults.size() != 2) {
            throw Gen3Settings.invalid("DefaultEnvironmentsConfiguration needs one PRODUCTION and one PREVIEW entry.");
        }
        Map<String, String> tags = tags(request);
        git.checkSource(request.path("SourceConfig"), region);
        synchronized (lock) {
            if (apps.get(key(region, name)).isPresent()) {
                throw new AwsException("ConflictException", "App with name '" + name + "' already exists", 409);
            }
            double now = now();
            ObjectNode settings = Gen3Settings.ofNewApp(request);
            Gen3App app = new Gen3App(name, regionResolver.buildArn(SERVICE, region, "app/" + name), now, now,
                    settings, tags, Map.of());
            for (String type : List.of(Gen3Settings.PRODUCTION, Gen3Settings.PREVIEW)) {
                app = app.withEnvironment(defaultEnvironment(app, type, defaults.get(type),
                        request.path("SourceConfig"), region));
            }
            app.environments().values().forEach(environment ->
                    deliverAccessLogs(name, environment.name(), environment.settings(), region));
            apps.put(key(region, name), app);
            return app;
        }
    }

    private Gen3Environment defaultEnvironment(Gen3App app, String type, JsonNode given, JsonNode source,
                                               String region) {
        JsonNode permissions = given.get("EnvironmentPermissionsConfig");
        ObjectNode settings = Gen3Settings.ofNewEnvironment(type, permissions.get("ExecutionRoleArn").stringValue(),
                permissions.path("PermissionMode").stringValue(null));
        ObjectNode members = MAPPER.createObjectNode();
        members.set("NetworkConfig", given.path("EnvironmentNetworkConfig").deepCopy());
        checkConnectors(members, region);
        members.set("Backend", given.path("Backend").deepCopy());
        Gen3Settings.updateEnvironment(settings, members, app.settings());
        source.forEach(repository -> Gen3Settings.trackRepository(settings, type,
                repository.get("ProductionBranch").stringValue(), app.settings().has("Backend")));
        return environment(app, type.toLowerCase(), type, settings, Map.of(), region);
    }

    public Gen3App getApp(String name, String region) {
        AmplifyGen3RequestShapes.check("GetApp", named(name));
        return requireApp(name, region);
    }

    public PaginatedResult<Gen3App> listApps(Integer maxResults, String nextToken, String region) {
        AmplifyGen3RequestShapes.check("ListApps", paged(MAPPER.createObjectNode(), maxResults, nextToken));
        return page(inRegion(region), Gen3App::name, maxResults, nextToken);
    }

    public void updateApp(String name, JsonNode request, String region) {
        AmplifyGen3RequestShapes.check("UpdateApp", with(request, "AppName", name));
        requireApp(name, region);
        git.checkSource(request.path("SourceConfig"), region);
        synchronized (lock) {
            Gen3App app = requireApp(name, region);
            ObjectNode settings = app.settings().deepCopy();
            Gen3Settings.updateApp(settings, request);
            if (settings.has("Backend") && !app.settings().has("Backend")) {
                app.environments().values().forEach(environment ->
                        Gen3Settings.refuseForks(environment.name(), environment.settings()));
            }
            double now = now();
            Gen3App changed = app.withSettings(settings, now);
            if (!settings.has("SourceConfig")) {
                for (Gen3Environment environment : app.environments().values()) {
                    if (environment.settings().has("SourceConfig")) {
                        ObjectNode untracked = environment.settings().deepCopy();
                        untracked.remove("SourceConfig");
                        changed = changed.withEnvironment(environment.withSettings(untracked, now));
                    }
                }
            }
            apps.put(key(region, name), changed);
        }
    }

    /** Removes the backend of an app, if it has one. */
    public void deleteBackend(String name, String region) {
        AmplifyGen3RequestShapes.check("DeleteBackendFromApp", named(name));
        if (requireApp(name, region).settings().has("Backend")) {
            removeBackend(name, region);
            deleteBranches(name, region);
        }
    }

    /** Deletes the branches of an app, with the data of each. */
    public void deleteBranches(String name, String region) {
        synchronized (lock) {
            deployments.deleteBranches(region, name);
        }
    }

    /** Refuses to resume the backend of an app. Floci never pauses one, and AWS resumes no other. */
    public void resumeBackend(String name, String region) {
        AmplifyGen3RequestShapes.check("ResumeBackend", named(name));
        if (!requireApp(name, region).settings().has("Backend")) {
            throw notFound("App '" + name + "' has no backend");
        }
        throw new AwsException("ConflictException", "The backend of app '" + name + "' is not paused.", 409);
    }

    /**
     * Removes the backend of an app, with the backend settings of its environments. Its data stays until
     * {@link #deleteBranches}.
     */
    public void removeBackend(String name, String region) {
        synchronized (lock) {
            Gen3App app = requireApp(name, region);
            double now = now();
            for (Gen3Environment environment : app.environments().values()) {
                if (environment.settings().has("Backend")) {
                    app = app.withEnvironment(environment.withSettings(
                            environment.settings().deepCopy().without("Backend"), now));
                }
            }
            apps.put(key(region, name), app.withSettings(app.settings().deepCopy().without("Backend"), now));
        }
    }

    /**
     * Puts an app back as {@code before} has it. Its custom environments stay as they are, but for the backend settings
     * they lost with the app's backend.
     */
    public void restore(Gen3App before, String region) {
        synchronized (lock) {
            Gen3App restored = before;
            for (Gen3Environment environment : before.environments().values()) {
                if (Gen3Settings.CUSTOM.equals(environment.type())) {
                    restored = restored.withoutEnvironment(environment.name());
                }
            }
            for (Gen3Environment environment : requireApp(before.name(), region).environments().values()) {
                if (Gen3Settings.CUSTOM.equals(environment.type())) {
                    restored = restored.withEnvironment(withBackendOf(before, environment));
                }
            }
            apps.put(key(region, before.name()), restored);
        }
    }

    private static Gen3Environment withBackendOf(Gen3App before, Gen3Environment environment) {
        Gen3Environment prior = before.environments().get(environment.name());
        if (prior == null || !prior.settings().has("Backend") || environment.settings().has("Backend")) {
            return environment;
        }
        ObjectNode settings = environment.settings().deepCopy();
        settings.set("Backend", prior.settings().get("Backend").deepCopy());
        return environment.withSettings(settings, prior.updatedAt());
    }

    /** Puts an environment of an app back as {@code before} has it. */
    public void restore(String appName, Gen3Environment before, String region) {
        synchronized (lock) {
            apps.put(key(region, appName), requireApp(appName, region).withEnvironment(before));
        }
    }

    /**
     * Deletes the app with its environments, deployments, domains and access control, and disconnects it from its
     * integrations. Their log groups stay, as on AWS.
     */
    public void deleteApp(String name, String region) {
        AmplifyGen3RequestShapes.check("DeleteApp", named(name));
        synchronized (lock) {
            requireApp(name, region).environments().values()
                    .forEach(environment -> connect.disconnect(region, environment.arn()));
            apps.delete(key(region, name));
            deployments.deleteOfApp(region, name);
            domains.deleteOfApp(region, name);
            access.deleteOfApp(region, name);
        }
    }

    // ---------------------------------------------------------- environments

    public Gen3Environment createEnvironment(String appName, JsonNode request, String region) {
        AmplifyGen3RequestShapes.check("CreateEnvironment", with(request, "AppName", appName));
        String name = request.get("EnvironmentName").stringValue();
        Gen3Settings.checkName("environment", name);
        Map<String, String> tags = tags(request);
        synchronized (lock) {
            Gen3App app = requireApp(appName, region);
            if (app.environments().containsKey(name)) {
                throw new AwsException("ConflictException",
                        "Environment with name '" + name + "' already exists in app '" + appName + "'", 409);
            }
            ObjectNode settings = Gen3Settings.ofNewEnvironment(Gen3Settings.CUSTOM,
                    request.get("EnvironmentRoleArn").stringValue(), null);
            checkConnectors(request, region);
            Gen3Settings.updateEnvironment(settings, request, app.settings());
            deliverAccessLogs(appName, name, settings, region);
            Gen3Environment environment = environment(app, name, Gen3Settings.CUSTOM, settings, tags, region);
            apps.put(key(region, appName), app.withEnvironment(environment));
            return environment;
        }
    }

    public Gen3Environment getEnvironment(String appName, String name, String region) {
        AmplifyGen3RequestShapes.check("GetEnvironment", named(appName, name));
        return requireEnvironment(requireApp(appName, region), name);
    }

    public PaginatedResult<Gen3Environment> listEnvironments(String appName, Integer maxResults, String nextToken,
                                                             String region) {
        AmplifyGen3RequestShapes.check("ListEnvironments", paged(named(appName), maxResults, nextToken));
        return page(new ArrayList<>(requireApp(appName, region).environments().values()), Gen3Environment::name,
                maxResults, nextToken);
    }

    public Gen3Environment updateEnvironment(String appName, String name, JsonNode request, String region) {
        AmplifyGen3RequestShapes.check("UpdateEnvironment",
                with(with(request, "AppName", appName), "EnvironmentName", name));
        synchronized (lock) {
            Gen3App app = requireApp(appName, region);
            Gen3Environment environment = requireEnvironment(app, name);
            ObjectNode settings = environment.settings().deepCopy();
            checkConnectors(request, region);
            Gen3Settings.updateEnvironment(settings, request, app.settings());
            Gen3Settings.checkRollout(environment.type(), Gen3Settings.preset(settings));
            deliverAccessLogs(appName, name, settings, region);
            Gen3Environment changed = environment.withSettings(settings, now());
            apps.put(key(region, appName), app.withEnvironment(changed));
            return changed;
        }
    }

    public void deleteEnvironment(String appName, String name, String region) {
        AmplifyGen3RequestShapes.check("DeleteEnvironment", named(appName, name));
        synchronized (lock) {
            Gen3App app = requireApp(appName, region);
            Gen3Environment environment = requireEnvironment(app, name);
            if (!Gen3Settings.CUSTOM.equals(environment.type())) {
                throw Gen3Settings.invalid("Environment '" + name + "' cannot be deleted: every app has it.");
            }
            apps.put(key(region, appName), app.withoutEnvironment(name));
            deployments.deleteOfEnvironment(region, appName, name);
            access.deleteControl(region, appName, name);
            connect.disconnect(region, environment.arn());
        }
    }

    private Gen3Environment environment(Gen3App app, String name, String type, ObjectNode settings,
                                        Map<String, String> tags, String region) {
        double now = now();
        return new Gen3Environment(name,
                regionResolver.buildArn(SERVICE, region, "app/" + app.name() + "/environment/" + name), type, now, now,
                settings, tags, Map.of());
    }

    /** Creates the log group of an environment that delivers its access logs, and names it in the settings. */
    private void deliverAccessLogs(String appName, String name, ObjectNode settings, String region) {
        if (!Gen3Settings.deliversToCloudWatch(settings)) {
            return;
        }
        Gen3Settings.putAccessLogGroup(settings, logGroupArn(appName, name, region));
        String group = logGroup(appName, name);
        if (!logs.logGroupExists(group, region)) {
            logs.createLogGroup(group, LOG_RETENTION_DAYS, null, region);
        }
    }

    static String logGroup(String appName, String environmentName) {
        return "/aws/amplifygen3/" + appName + "/" + environmentName + "/access-logs";
    }

    private String logGroupArn(String appName, String environmentName, String region) {
        return regionResolver.buildArn("logs", region, "log-group:" + logGroup(appName, environmentName));
    }

    // ------------------------------------------------------------- variables

    public void putVariables(String appName, String name, JsonNode request, String region) {
        AmplifyGen3RequestShapes.check("PutEnvironmentVariables",
                with(with(request, "AppName", appName), "EnvironmentName", name));
        changeVariables(appName, name, region, variables -> {
            for (JsonNode variable : request.get("EnvironmentVariables")) {
                String key = variable.get("Key").stringValue();
                checkVariableName(key);
                variables.put(key, new Variable(variable.get("Value").stringValue(),
                        variable.get("Type").stringValue(), variable.path("Scope").stringValue("ALL"),
                        variable.path("Comment").stringValue(null)));
            }
            int size = variables.entrySet().stream()
                    .mapToInt(entry -> bytes(entry.getKey()) + bytes(entry.getValue().value())).sum();
            if (size > MAX_VARIABLES_BYTES) {
                throw Gen3Settings.invalid("The environment variables of an environment can be up to 4 KB together.");
            }
        });
    }

    /** The variables a deployment made now gets, with those of the integrations the environment is connected to. */
    Map<String, Variable> deployedVariables(Gen3Environment environment, String region) {
        return connect.variables(region, environment);
    }

    static void checkVariableName(String name) {
        if (RUNTIME_VARIABLES.contains(name)) {
            throw Gen3Settings.invalid("Environment variable name '" + name + "' is reserved by the runtime.");
        }
    }

    public void deleteVariables(String appName, String name, List<String> keys, String region) {
        ObjectNode request = named(appName, name);
        if (keys != null && !keys.isEmpty()) {
            keys.forEach(request.putArray("Keys")::add);
        }
        AmplifyGen3RequestShapes.check("DeleteEnvironmentVariables", request);
        changeVariables(appName, name, region, variables -> keys.forEach(variables::remove));
    }

    public PaginatedResult<Map.Entry<String, Variable>> listVariables(String appName, String name, Integer maxResults,
                                                                      String nextToken, String region) {
        AmplifyGen3RequestShapes.check("ListEnvironmentVariables",
                paged(named(appName, name), maxResults, nextToken));
        Gen3Environment environment = requireEnvironment(requireApp(appName, region), name);
        return page(new ArrayList<>(environment.variables().entrySet()), Map.Entry::getKey, maxResults, nextToken);
    }

    private void changeVariables(String appName, String name, String region,
                                 Consumer<Map<String, Variable>> change) {
        synchronized (lock) {
            Gen3App app = requireApp(appName, region);
            Gen3Environment environment = requireEnvironment(app, name);
            Map<String, Variable> variables = new TreeMap<>(environment.variables());
            change.accept(variables);
            apps.put(key(region, appName), app.withEnvironment(environment.withVariables(variables)));
        }
    }

    private static int bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8).length;
    }

    // ----------------------------------------------------------------- plans

    /** What of the account's apps, in every Region, does not fit {@code targetPlan}. */
    public PaginatedResult<Gen3PlanViolations.Violation> listPlanViolations(String targetPlan, Integer maxResults,
                                                                           String nextToken) {
        ObjectNode request = MAPPER.createObjectNode();
        if (targetPlan != null) {
            request.put("TargetPlan", targetPlan);
        }
        AmplifyGen3RequestShapes.check("ListPlanViolations", paged(request, maxResults, nextToken));
        return page(Gen3PlanViolations.of(targetPlan, apps.scan(key -> true)), Gen3PlanViolations.Violation::code,
                maxResults, nextToken);
    }

    // ------------------------------------------------------------------ tags

    @Override
    public String serviceKey() {
        return SERVICE;
    }

    @Override
    public String tagsBodyKey() {
        return "Tags";
    }

    @Override
    public int tagResourceSuccessStatus() {
        return 200;
    }

    @Override
    public int untagResourceSuccessStatus() {
        return 200;
    }

    @Override
    public boolean emptyObjectOnSuccess() {
        return true;
    }

    @Override
    public void checkTagRequest(String arn, JsonNode request) {
        AmplifyGen3RequestShapes.check("TagResource", with(request, "resourceArn", arn));
    }

    @Override
    public Map<String, String> listTags(String region, String arn) {
        Optional<Gen3Deployment> deployment = deployment(region, arn);
        if (deployment.isPresent()) {
            return deployment.get().tags();
        }
        Optional<Gen3Domain> domain = domain(region, arn);
        if (domain.isPresent()) {
            return domain.get().tags();
        }
        Optional<Gen3NetworkConnector> connector = connect.connectorOfArn(region, arn);
        if (connector.isPresent()) {
            return connector.get().tags();
        }
        Optional<Gen3Integration> integration = connect.integrationOfArn(region, arn);
        if (integration.isPresent()) {
            return integration.get().tags();
        }
        Tagged tagged = tagged(region, arn);
        return tagged.environment() == null ? tagged.app().tags() : tagged.environment().tags();
    }

    /** The tags of what {@code arn} names, in the account and Region it names, empty when there is none. */
    Map<String, String> storedTags(String arn) {
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        return RequestScopes.callAs(parsed.accountId(), parsed.region(), () -> {
            try {
                return listTags(parsed.region(), arn);
            } catch (AwsException e) {
                if (e.getHttpStatus() != 404) {
                    throw e;
                }
                return Map.of();
            }
        });
    }

    @Override
    public void tagResource(String region, String arn, Map<String, String> tags) {
        ReservedTags.rejectReservedTagsOnUpdate(tags);
        retag(region, arn, current -> {
            current.putAll(tags);
            return current;
        });
    }

    @Override
    public void untagResource(String region, String arn, List<String> tagKeys) {
        retag(region, arn, current -> {
            tagKeys.forEach(current::remove);
            return current;
        });
    }

    private void retag(String region, String arn, UnaryOperator<Map<String, String>> change) {
        synchronized (lock) {
            Optional<Gen3Deployment> deployment = deployment(region, arn);
            if (deployment.isPresent()) {
                deployments.put(deployment.get().withTags(change.apply(new TreeMap<>(deployment.get().tags()))));
                return;
            }
            Optional<Gen3Domain> domain = domain(region, arn);
            if (domain.isPresent()) {
                domains.put(domain.get().withTags(change.apply(new TreeMap<>(domain.get().tags()))));
                return;
            }
            Optional<Gen3NetworkConnector> connector = connect.connectorOfArn(region, arn);
            if (connector.isPresent()) {
                connect.put(connector.get().withTags(change.apply(new TreeMap<>(connector.get().tags()))));
                return;
            }
            Optional<Gen3Integration> integration = connect.integrationOfArn(region, arn);
            if (integration.isPresent()) {
                connect.put(integration.get().withTags(change.apply(new TreeMap<>(integration.get().tags()))));
                return;
            }
            Tagged tagged = tagged(region, arn);
            Gen3App app = tagged.app();
            Gen3Environment environment = tagged.environment();
            apps.put(key(region, app.name()), environment == null
                    ? app.withTags(change.apply(new TreeMap<>(app.tags())))
                    : app.withEnvironment(environment.withTags(change.apply(new TreeMap<>(environment.tags())))));
        }
    }

    private Optional<Gen3Deployment> deployment(String region, String arn) {
        String[] path = AwsArnUtils.parse(arn).resource().split("/");
        return path.length != 6 ? Optional.empty()
                : deployments.find(region, path[1], path[3], path[5]).filter(found -> found.arn().equals(arn));
    }

    private Optional<Gen3Domain> domain(String region, String arn) {
        return Gen3Domain.Named.find(arn).flatMap(named -> domains.find(region, named.app(), named.domain()))
                .filter(found -> found.arn().equals(arn));
    }

    private record Tagged(Gen3App app, Gen3Environment environment) {
    }

    private Tagged tagged(String region, String arn) {
        String[] path = AwsArnUtils.parse(arn).resource().split("/");
        if (path.length == 2 || path.length == 4) {
            Optional<Gen3App> app = apps.get(key(region, path[1]));
            Gen3Environment environment = path.length == 2 ? null
                    : app.map(found -> found.environments().get(path[3])).orElse(null);
            String named = environment != null ? environment.arn() : app.map(Gen3App::arn).orElse(null);
            if (arn.equals(named)) {
                return new Tagged(app.orElseThrow(), environment);
            }
        }
        throw notFound("Resource was not found");
    }

    static Map<String, String> tags(JsonNode request) {
        Map<String, String> tags = new TreeMap<>();
        request.path("Tags").properties().forEach(tag -> tags.put(tag.getKey(), tag.getValue().stringValue()));
        return ReservedTags.stripReservedTags(tags);
    }

    // --------------------------------------------------------------- helpers

    /** Held while an app, or what belongs to one, is changed. */
    Object lock() {
        return lock;
    }

    Gen3Environment requireEnvironment(String appName, String name, String region) {
        return requireEnvironment(requireApp(appName, region), name);
    }

    Gen3App requireApp(String name, String region) {
        return findApp(name, region).orElseThrow(() -> notFound("App with name '" + name + "' not found"));
    }

    Optional<Gen3App> findApp(String name, String region) {
        return apps.get(key(region, name));
    }

    /** Refuses a network connector that does not exist. An empty ARN takes one away. */
    private void checkConnectors(JsonNode request, String region) {
        for (Map.Entry<String, JsonNode> given : request.path("NetworkConfig").properties()) {
            String arn = given.getValue().stringValue("");
            if (!arn.isEmpty() && connect.connectorOfArn(region, arn).isEmpty()) {
                throw Gen3Settings.invalid("Network connector '" + arn + "' not found");
            }
        }
    }

    private static Gen3Environment requireEnvironment(Gen3App app, String name) {
        Gen3Environment environment = app.environments().get(name);
        if (environment == null) {
            throw notFound("Environment with name '" + name + "' not found in app '" + app.name() + "'");
        }
        return environment;
    }

    static AwsException notFound(String message) {
        return new AwsException("ResourceNotFoundException", message, 404);
    }

    List<Gen3App> inRegion(String region) {
        return apps.scan(key -> key.startsWith(region + "/"));
    }

    static <T> PaginatedResult<T> page(List<T> all, Function<T, String> name, Integer maxResults, String nextToken) {
        List<T> sorted = new ArrayList<>(all);
        sorted.sort(Comparator.comparing(name));
        return Pagination.paginate(sorted, name, maxResults, nextToken, MAX_PER_PAGE, AmplifyGen3RequestShapes.INVALID);
    }

    static ObjectNode object() {
        return MAPPER.createObjectNode();
    }

    static ObjectNode named(String appName) {
        return object().put("AppName", appName);
    }

    static ObjectNode named(String appName, String environmentName) {
        return named(appName).put("EnvironmentName", environmentName);
    }

    static ObjectNode paged(ObjectNode request, Integer maxResults, String nextToken) {
        if (maxResults != null) {
            request.put("MaxResults", maxResults);
        }
        if (nextToken != null) {
            request.put("NextToken", nextToken);
        }
        return request;
    }

    /** Puts a member that the request has, so that one it lacks is reported as missing. */
    static void putGiven(ObjectNode request, String member, String value) {
        if (value != null) {
            request.put(member, value);
        }
    }

    static ObjectNode with(JsonNode request, String member, String value) {
        return request.deepCopy().asObject().put(member, value);
    }

    private static String key(String region, String name) {
        return region + "/" + name;
    }

    private double now() {
        return EpochSeconds.fromInstant(clock.instant());
    }

    @Override
    public void clear() {
        apps.clear();
        domains.clear();
        access.clear();
        connect.clear();
        git.clear();
    }
}
