package io.floci.aws.services.codedeploy;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.codedeploy.model.Application;
import io.floci.aws.services.codedeploy.model.ApplicationRevision;
import io.floci.aws.services.codedeploy.model.Deployment;
import io.floci.aws.services.codedeploy.model.DeploymentConfig;
import io.floci.aws.services.codedeploy.model.DeploymentGroup;
import io.floci.aws.services.codedeploy.model.OnPremisesInstance;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ecs.EcsService;
import io.floci.aws.services.ecs.model.CreateTaskSetRequest;
import io.floci.aws.services.ecs.model.EcsLoadBalancer;
import io.floci.aws.services.ecs.model.TaskSet;
import io.floci.aws.services.elbv2.ElbV2Service;
import io.floci.aws.services.elbv2.model.TargetGroup;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.ssm.SsmCommandService;
import io.floci.core.storage.StorageBackedMap;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@ApplicationScoped
public class CodeDeployService {

    private static final Logger LOG = Logger.getLogger(CodeDeployService.class);

    // Lambda/ECS validation hooks must call PutLifecycleEventHookExecutionStatus within one hour.
    private static final Duration DEFAULT_HOOK_CALLBACK_TIMEOUT = Duration.ofHours(1);
    private static final Duration STOP_POLL_INTERVAL = Duration.ofMillis(200);

    private final LambdaService lambdaService;
    private final EcsService ecsService;
    private final ElbV2Service elbV2Service;
    private final SsmCommandService ssmCommandService;
    private final Ec2Service ec2Service;
    private final ObjectMapper mapper;
    private final ObjectMapper yamlMapper;
    private final RegionResolver regionResolver;
    private final StorageFactory storageFactory;
    private final Duration hookCallbackTimeout;
    private final Clock clock;

    @Inject
    public CodeDeployService(LambdaService lambdaService, EcsService ecsService,
                             ElbV2Service elbV2Service, SsmCommandService ssmCommandService,
                             Ec2Service ec2Service, ObjectMapper mapper, RegionResolver regionResolver,
                             StorageFactory storageFactory) {
        this(lambdaService, ecsService, elbV2Service, ssmCommandService, ec2Service, mapper,
                regionResolver, storageFactory, DEFAULT_HOOK_CALLBACK_TIMEOUT, Clock.systemUTC());
    }

    CodeDeployService(LambdaService lambdaService, EcsService ecsService,
                      ElbV2Service elbV2Service, SsmCommandService ssmCommandService,
                      Ec2Service ec2Service, ObjectMapper mapper, RegionResolver regionResolver,
                      StorageFactory storageFactory, Duration hookCallbackTimeout, Clock clock) {
        this.lambdaService = lambdaService;
        this.ecsService = ecsService;
        this.elbV2Service = elbV2Service;
        this.ssmCommandService = ssmCommandService;
        this.ec2Service = ec2Service;
        this.mapper = mapper;
        this.yamlMapper = JacksonConfig.yamlMapper();
        this.regionResolver = regionResolver;
        this.storageFactory = storageFactory;
        this.hookCallbackTimeout = hookCallbackTimeout;
        this.clock = clock;
    }

    // ---- Durable (persisted) ----
    /** CreateApplication's constraints from the CodeDeploy API reference. */
    private static final Pattern APPLICATION_NAME = Pattern.compile("[A-Za-z0-9+=,.@_-]{1,100}");
    private static final int MAX_BATCH_REVISIONS = 25;
    private static final Set<String> COMPUTE_PLATFORMS = Set.of("Server", "Lambda", "ECS", "Kubernetes");

    // key: region -> name -> application
    private Map<String, Map<String, Application>> applications = new ConcurrentHashMap<>();
    // key: region -> appName -> groupName -> group
    private Map<String, Map<String, Map<String, DeploymentGroup>>> deploymentGroups = new ConcurrentHashMap<>();
    // key: region -> configName -> config (pre-seeded with built-ins)
    private Map<String, Map<String, DeploymentConfig>> deploymentConfigs = new ConcurrentHashMap<>();
    // key: resourceArn -> tags
    private Map<String, Map<String, String>> tags = new ConcurrentHashMap<>();
    // key: region -> instanceName -> OnPremisesInstance
    private Map<String, Map<String, OnPremisesInstance>> onPremisesInstances = new ConcurrentHashMap<>();

    // key: region -> appName -> revision key -> revision; a write replaces the maps it changes
    private Map<String, Map<String, Map<String, ApplicationRevision>>> revisions = new ConcurrentHashMap<>();

    // ---- Transient runtime state (in memory only) ----
    // key: account:region -> deploymentId -> Deployment
    private final ConcurrentHashMap<String, ConcurrentHashMap<String, Deployment>> deployments = new ConcurrentHashMap<>();
    // key: account:region -> deploymentId -> targetId -> DeploymentTarget wrapper
    private final ConcurrentHashMap<String, ConcurrentHashMap<String, ConcurrentHashMap<String, Map<String, Object>>>> deploymentTargets = new ConcurrentHashMap<>();
    // key: lifecycleEventHookExecutionId -> CompletableFuture<status>
    private final ConcurrentHashMap<String, CompletableFuture<String>> hookFutures = new ConcurrentHashMap<>();
    // key: deploymentId -> stop flag
    private final ConcurrentHashMap<String, AtomicBoolean> stopFlags = new ConcurrentHashMap<>();

    @PostConstruct
    void initializeStorage() {
        if (storageFactory == null) {
            return; // keeps non-CDI unit tests working
        }
        this.applications = storageBacked("codedeploy-applications.json",
                new TypeReference<Map<String, Map<String, Application>>>() {});
        this.deploymentGroups = storageBacked("codedeploy-deployment-groups.json",
                new TypeReference<Map<String, Map<String, Map<String, DeploymentGroup>>>>() {});
        this.deploymentConfigs = storageBacked("codedeploy-deployment-configs.json",
                new TypeReference<Map<String, Map<String, DeploymentConfig>>>() {});
        this.tags = storageBacked("codedeploy-tags.json",
                new TypeReference<Map<String, Map<String, String>>>() {});
        this.onPremisesInstances = storageBacked("codedeploy-on-premises-instances.json",
                new TypeReference<Map<String, Map<String, OnPremisesInstance>>>() {});
        this.revisions = storageBacked("codedeploy-revisions.json",
                new TypeReference<Map<String, Map<String, Map<String, ApplicationRevision>>>>() {});
        normalizeRegionMaps(applications);
        normalizeDeploymentGroups();
        normalizeRegionMaps(deploymentConfigs);
        normalizeRegionMaps(tags);
        normalizeRegionMaps(onPremisesInstances);
        purgeDeregisteredOnPremisesInstances();
        reconcileBuiltInConfigs();
    }

    private <V> Map<String, V> storageBacked(String fileName, TypeReference<Map<String, V>> typeReference) {
        return new StorageBackedMap<>(storageFactory.create("codedeploy", fileName, typeReference));
    }

    /** After load, re-wrap persisted inner maps as {@link ConcurrentHashMap} (Jackson reads them as
     *  plain maps) so per-key mutation stays thread-safe. For two-level region maps. */
    private <V> void normalizeRegionMaps(Map<String, Map<String, V>> resources) {
        for (Map.Entry<String, Map<String, V>> entry : new ArrayList<>(resources.entrySet())) {
            if (!(entry.getValue() instanceof ConcurrentHashMap)) {
                resources.put(entry.getKey(), new ConcurrentHashMap<>(entry.getValue()));
            }
        }
    }

    /** Older versions kept a Deregistered record; AWS purges it, and it would now block re-registration. */
    private void purgeDeregisteredOnPremisesInstances() {
        for (String region : new ArrayList<>(onPremisesInstances.keySet())) {
            if (onPremisesInstances.get(region).values()
                    .removeIf(i -> "Deregistered".equals(i.getRegistrationStatus()))) {
                persistRegion(onPremisesInstances, region);
            }
        }
    }

    /** Three-level normalization for deploymentGroups (region -> app -> group). */
    private void normalizeDeploymentGroups() {
        for (Map.Entry<String, Map<String, Map<String, DeploymentGroup>>> regionEntry
                : new ArrayList<>(deploymentGroups.entrySet())) {
            Map<String, Map<String, DeploymentGroup>> appMap = new ConcurrentHashMap<>();
            for (Map.Entry<String, Map<String, DeploymentGroup>> appEntry : regionEntry.getValue().entrySet()) {
                appMap.put(appEntry.getKey(), new ConcurrentHashMap<>(appEntry.getValue()));
            }
            deploymentGroups.put(regionEntry.getKey(), appMap);
        }
    }

    /** Top up any built-in deployment configs missing from already-loaded regions (forward-compat
     *  if the built-in list grows between Floci versions). Built-ins themselves are persisted. */
    private void reconcileBuiltInConfigs() {
        for (String region : new ArrayList<>(deploymentConfigs.keySet())) {
            Map<String, DeploymentConfig> store = deploymentConfigs.get(region);
            if (store == null) {
                continue;
            }
            double now = EpochSeconds.fromInstant(clock.instant());
            boolean changed = false;
            for (String name : BUILT_IN_CONFIG_NAMES) {
                if (!store.containsKey(name)) {
                    store.put(name, buildBuiltInConfig(name, now));
                    changed = true;
                }
            }
            if (changed) {
                deploymentConfigs.put(region, store);
            }
        }
    }

    /** {@link StorageBackedMap} only flushes on a top-level put, so an in-place mutation of an
     *  inner map must be written back by re-putting the region entry. */
    private <V> void persistRegion(Map<String, Map<String, V>> resources, String region) {
        Map<String, V> regionResources = resources.get(region);
        if (regionResources != null) {
            resources.put(region, regionResources);
        }
    }

    private static final class AppSpecInfo {
        String functionName;
        String aliasName;
        String currentVersion;
        String targetVersion;
        String beforeAllowTraffic;
        String afterAllowTraffic;
    }

    private static final class ServerAppSpecInfo {
        String os;
        Map<String, List<Map<String, Object>>> hooks; // hookName → [{location, timeout, runas}]
    }

    private static final class EcsAppSpecInfo {
        String taskDefinition;
        String containerName;
        int containerPort;
        String beforeInstall;
        String afterInstall;
        String beforeAllowTraffic;
        String afterAllowTraffic;
    }

    private static final class TrafficRoutingInfo {
        final String type;
        final int percentage;
        final int intervalSeconds;

        TrafficRoutingInfo(String type, int percentage, int intervalSeconds) {
            this.type = type;
            this.percentage = percentage;
            this.intervalSeconds = intervalSeconds;
        }
    }

    private static final List<String> BUILT_IN_CONFIG_NAMES = List.of(
            "CodeDeployDefault.OneAtATime",
            "CodeDeployDefault.HalfAtATime",
            "CodeDeployDefault.AllAtOnce",
            "CodeDeployDefault.LambdaAllAtOnce",
            "CodeDeployDefault.LambdaCanary10Percent5Minutes",
            "CodeDeployDefault.LambdaCanary10Percent10Minutes",
            "CodeDeployDefault.LambdaCanary10Percent15Minutes",
            "CodeDeployDefault.LambdaCanary10Percent30Minutes",
            "CodeDeployDefault.LambdaLinear10PercentEvery1Minute",
            "CodeDeployDefault.LambdaLinear10PercentEvery2Minutes",
            "CodeDeployDefault.LambdaLinear10PercentEvery3Minutes",
            "CodeDeployDefault.LambdaLinear10PercentEvery10Minutes",
            "CodeDeployDefault.ECSAllAtOnce",
            "CodeDeployDefault.ECSCanary10Percent5Minutes",
            "CodeDeployDefault.ECSCanary10Percent15Minutes",
            "CodeDeployDefault.ECSLinear10PercentEvery1Minutes",
            "CodeDeployDefault.ECSLinear10PercentEvery3Minutes"
    );

    private Map<String, Application> applicationsFor(String region) {
        return applications.computeIfAbsent(region, r -> new ConcurrentHashMap<>());
    }

    private Map<String, Map<String, DeploymentGroup>> deploymentGroupsFor(String region) {
        return deploymentGroups.computeIfAbsent(region, r -> new ConcurrentHashMap<>());
    }

    private Map<String, DeploymentConfig> deploymentConfigsFor(String region) {
        return deploymentConfigs.computeIfAbsent(region, r -> {
            ConcurrentHashMap<String, DeploymentConfig> store = new ConcurrentHashMap<>();
            double now = EpochSeconds.fromInstant(clock.instant());
            for (String name : BUILT_IN_CONFIG_NAMES) {
                store.put(name, buildBuiltInConfig(name, now));
            }
            return store;
        });
    }

    private DeploymentConfig buildBuiltInConfig(String name, double now) {
        DeploymentConfig cfg = new DeploymentConfig();
        cfg.setDeploymentConfigId("d-" + UUID.randomUUID().toString().replace("-", "").substring(0, 10).toUpperCase());
        cfg.setDeploymentConfigName(name);
        cfg.setCreateTime(now);

        if (name.startsWith("CodeDeployDefault.Lambda")) {
            cfg.setComputePlatform("Lambda");
            if (name.equals("CodeDeployDefault.LambdaAllAtOnce")) {
                cfg.setTrafficRoutingConfig(Map.of("type", "AllAtOnce"));
            } else if (name.contains("Canary")) {
                int pct = 10;
                int minutes = extractMinutes(name);
                cfg.setTrafficRoutingConfig(Map.of("type", "TimeBasedCanary",
                        "timeBasedCanary", Map.of("canaryPercentage", pct, "canaryInterval", minutes)));
            } else if (name.contains("Linear")) {
                int pct = 10;
                int minutes = extractMinutes(name);
                cfg.setTrafficRoutingConfig(Map.of("type", "TimeBasedLinear",
                        "timeBasedLinear", Map.of("linearPercentage", pct, "linearInterval", minutes)));
            }
        } else if (name.startsWith("CodeDeployDefault.ECS")) {
            cfg.setComputePlatform("ECS");
            if (name.equals("CodeDeployDefault.ECSAllAtOnce")) {
                cfg.setTrafficRoutingConfig(Map.of("type", "AllAtOnce"));
            } else if (name.contains("Canary")) {
                int pct = 10;
                int minutes = extractMinutes(name);
                cfg.setTrafficRoutingConfig(Map.of("type", "TimeBasedCanary",
                        "timeBasedCanary", Map.of("canaryPercentage", pct, "canaryInterval", minutes)));
            } else if (name.contains("Linear")) {
                int pct = 10;
                int minutes = extractMinutes(name);
                cfg.setTrafficRoutingConfig(Map.of("type", "TimeBasedLinear",
                        "timeBasedLinear", Map.of("linearPercentage", pct, "linearInterval", minutes)));
            }
        } else {
            cfg.setComputePlatform("Server");
            if (name.equals("CodeDeployDefault.AllAtOnce")) {
                cfg.setMinimumHealthyHosts(Map.of("type", "FLEET_PERCENT", "value", 0));
            } else if (name.equals("CodeDeployDefault.HalfAtATime")) {
                cfg.setMinimumHealthyHosts(Map.of("type", "FLEET_PERCENT", "value", 50));
            } else {
                cfg.setMinimumHealthyHosts(Map.of("type", "HOST_COUNT", "value", 1));
            }
        }
        return cfg;
    }

    private int extractMinutes(String name) {
        // e.g. "…Every1Minute" -> 1, "…5Minutes" -> 5
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d+)Minute").matcher(name);
        return m.find() ? Integer.parseInt(m.group(1)) : 1;
    }

    // ---- Applications ----

    public Application createApplication(String region, String name, String computePlatform,
                                          List<Map<String, String>> tags) {
        if (name == null || name.isEmpty()) {
            throw new AwsException("ApplicationNameRequiredException",
                    "The minimum number of required characters for applicationName is 1.", 400);
        }
        if (!APPLICATION_NAME.matcher(name).matches()) {
            throw new AwsException("InvalidApplicationNameException",
                    "The application name was specified in an invalid format.", 400);
        }
        if (computePlatform != null && !COMPUTE_PLATFORMS.contains(computePlatform)) {
            throw new AwsException("InvalidComputePlatformException",
                    "The computePlatform is invalid. The computePlatform should be Lambda, Server, or ECS.", 400);
        }
        Map<String, Application> store = applicationsFor(region);
        if (store.containsKey(name)) {
            throw new AwsException("ApplicationAlreadyExistsException",
                    name + " already exists.", 400);
        }
        Application app = new Application();
        app.setApplicationId(UUID.randomUUID().toString());
        app.setApplicationName(name);
        app.setCreateTime(EpochSeconds.fromInstant(clock.instant()));
        app.setLinkedToGitHub(false);
        app.setComputePlatform(computePlatform != null ? computePlatform : "Server");
        store.put(name, app);
        persistRegion(applications, region);

        if (tags != null && !tags.isEmpty()) {
            String arn = applicationArn(region, name);
            tagResource(arn, tags);
        }
        return app;
    }

    public Application getApplication(String region, String name) {
        if (name == null || name.isEmpty()) {
            throw new AwsException("ApplicationNameRequiredException",
                    "The minimum number of required characters for applicationName is 1.", 400);
        }
        if (name.isBlank()) {
            throw new AwsException("InvalidApplicationNameException",
                    "The application name was specified in an invalid format.", 400);
        }
        Application app = applicationsFor(region).get(name);
        if (app == null) {
            throw applicationNotFound(name);
        }
        return app;
    }

    public synchronized void updateApplication(String region, String currentName, String newName) {
        Map<String, Application> store = applicationsFor(region);
        Application app = store.get(currentName);
        if (app == null) {
            throw applicationNotFound(currentName);
        }
        if (newName != null && !newName.equals(currentName)) {
            if (store.containsKey(newName)) {
                throw new AwsException("ApplicationAlreadyExistsException",
                        "The application name: " + newName + " you want to update to already exist", 400);
            }
            store.remove(currentName);
            app.setApplicationName(newName);
            store.put(newName, app);
            persistRegion(applications, region);
            moveApplicationResources(region, currentName, newName);
        }
    }

    /** What an application holds stays with it under its new name. */
    private void moveApplicationResources(String region, String currentName, String newName) {
        moveTags(applicationArn(region, currentName), applicationArn(region, newName));
        Map<String, Map<String, DeploymentGroup>> appGroups = deploymentGroupsFor(region);
        Map<String, DeploymentGroup> groups = appGroups.remove(currentName);
        if (groups != null) {
            groups.forEach((name, group) -> {
                group.setApplicationName(newName);
                moveTags(deploymentGroupArn(region, currentName, name), deploymentGroupArn(region, newName, name));
            });
            appGroups.put(newName, groups);
            persistRegion(deploymentGroups, region);
        }
        Map<String, ApplicationRevision> registered = revisionsOf(region, currentName);
        if (!registered.isEmpty()) {
            putRevisions(region, currentName, Map.of());
            putRevisions(region, newName, registered);
        }
    }

    private void moveTags(String fromArn, String toArn) {
        Map<String, String> moved = tags.remove(fromArn);
        if (moved != null) {
            tags.put(toArn, moved);
        }
    }

    public synchronized void deleteApplication(String region, String name) {
        // AWS: DeleteApplication on an unknown name succeeds (no not-found error in its model).
        applicationsFor(region).remove(name);
        persistRegion(applications, region);
        tags.remove(applicationArn(region, name));
        if (!revisionsOf(region, name).isEmpty()) {
            putRevisions(region, name, Map.of());
        }
        // As on AWS, the application's deployment groups go with it.
        Map<String, DeploymentGroup> groups = deploymentGroupsFor(region).remove(name);
        if (groups != null) {
            groups.keySet().forEach(group -> tags.remove(deploymentGroupArn(region, name, group)));
            persistRegion(deploymentGroups, region);
        }
    }

    public List<String> listApplications(String region) {
        return new ArrayList<>(applicationsFor(region).keySet());
    }

    public PaginatedResult<String> listApplications(String region, String nextToken) {
        return page("ListApplications", region, "", listApplications(region), nextToken);
    }

    /** {@code filter} names the request inputs that select the list, so a token is refused for another selection. */
    public PaginatedResult<String> page(String operation, String region, String filter, List<String> all,
                                        String nextToken) {
        return Pagination.paginate(all, name -> name, 100, nextToken,
                "codedeploy:" + operation + ":" + regionResolver.getAccountId() + ":" + region + ":" + filter,
                token -> new AwsException("InvalidNextTokenException", "Invalid nextToken.", 400));
    }

    public List<Application> batchGetApplications(String region, List<String> names) {
        Map<String, Application> store = applicationsFor(region);
        return names.stream()
                .map(n -> {
                    Application a = store.get(n);
                    if (a == null) {
                        throw applicationNotFound(n);
                    }
                    return a;
                })
                .collect(Collectors.toList());
    }

    // ---- Deployment Groups ----

    public synchronized DeploymentGroup createDeploymentGroup(String region, String appName, String groupName,
                                                              String deploymentConfigName, String serviceRoleArn,
                                                              Map<String, Object> fields,
                                                              List<Map<String, String>> tags) {
        getApplication(region, appName);
        Map<String, Map<String, DeploymentGroup>> appGroups = deploymentGroupsFor(region);
        Map<String, DeploymentGroup> groupStore = appGroups.computeIfAbsent(appName, a -> new ConcurrentHashMap<>());
        if (groupStore.containsKey(groupName)) {
            throw deploymentGroupAlreadyExists(groupName);
        }

        if (deploymentConfigName != null) {
            getDeploymentConfig(region, deploymentConfigName);
        }

        DeploymentGroup group = new DeploymentGroup();
        group.setApplicationName(appName);
        group.setDeploymentGroupId(UUID.randomUUID().toString());
        group.setDeploymentGroupName(groupName);
        group.setDeploymentConfigName(deploymentConfigName != null ? deploymentConfigName : "CodeDeployDefault.OneAtATime");
        group.setServiceRoleArn(serviceRoleArn);
        applyGroupFields(group, fields);
        groupStore.put(groupName, group);
        persistRegion(deploymentGroups, region);
        if (tags != null && !tags.isEmpty()) {
            tagResource(deploymentGroupArn(region, appName, groupName), tags);
        }
        return group;
    }

    public DeploymentGroup getDeploymentGroup(String region, String appName, String groupName) {
        getApplication(region, appName);
        Map<String, Map<String, DeploymentGroup>> appGroups = deploymentGroupsFor(region);
        Map<String, DeploymentGroup> groupStore = appGroups.get(appName);
        DeploymentGroup group = groupStore != null ? groupStore.get(groupName) : null;
        if (group == null) {
            throw deploymentGroupNotFound(groupName);
        }
        return group;
    }

    public synchronized DeploymentGroup updateDeploymentGroup(String region, String appName,
                                                              String currentGroupName, String newGroupName,
                                                              String deploymentConfigName, String serviceRoleArn,
                                                              Map<String, Object> fields) {
        DeploymentGroup group = getDeploymentGroup(region, appName, currentGroupName);
        Map<String, DeploymentGroup> groupStore = deploymentGroupsFor(region)
                .computeIfAbsent(appName, a -> new ConcurrentHashMap<>());

        if (newGroupName != null && !newGroupName.equals(currentGroupName)
                && groupStore.containsKey(newGroupName)) {
            throw deploymentGroupAlreadyExists(newGroupName);
        }

        if (deploymentConfigName != null) {
            getDeploymentConfig(region, deploymentConfigName);
            group.setDeploymentConfigName(deploymentConfigName);
        }
        if (serviceRoleArn != null) { group.setServiceRoleArn(serviceRoleArn); }
        applyGroupFields(group, fields);

        if (newGroupName != null && !newGroupName.equals(currentGroupName)) {
            String oldArn = deploymentGroupArn(region, appName, currentGroupName);
            groupStore.remove(currentGroupName);
            group.setDeploymentGroupName(newGroupName);
            groupStore.put(newGroupName, group);
            Map<String, String> groupTags = tags.remove(oldArn);
            if (groupTags != null) {
                tags.put(deploymentGroupArn(region, appName, newGroupName), groupTags);
            }
        }
        persistRegion(deploymentGroups, region);
        return group;
    }

    /**
     * Sets a deployment group's whole configuration, the way CloudFormation's update handler writes
     * it: every optional setting {@code fields} leaves out is cleared, and an omitted deployment
     * configuration goes back to the default. The group keeps its id, name and compute platform. The
     * new configuration is built apart and swapped in, so a concurrent read never sees it half written.
     */
    public synchronized DeploymentGroup replaceDeploymentGroupSettings(String region, String appName,
                                                                       String groupName, String deploymentConfigName,
                                                                       String serviceRoleArn,
                                                                       Map<String, Object> fields) {
        DeploymentGroup existing = getDeploymentGroup(region, appName, groupName);
        DeploymentGroup group = new DeploymentGroup();
        group.setApplicationName(existing.getApplicationName());
        group.setDeploymentGroupId(existing.getDeploymentGroupId());
        group.setDeploymentGroupName(existing.getDeploymentGroupName());
        group.setComputePlatform(existing.getComputePlatform());
        group.setTargetRevision(existing.getTargetRevision());
        group.setDeploymentConfigName(deploymentConfigName != null ? deploymentConfigName : "CodeDeployDefault.OneAtATime");
        group.setServiceRoleArn(serviceRoleArn);
        applyGroupFields(group, fields);
        Map<String, DeploymentGroup> groupStore = deploymentGroupsFor(region).get(appName);
        if (groupStore == null || !groupStore.replace(groupName, existing, group)) {
            throw deploymentGroupNotFound(groupName);
        }
        persistRegion(deploymentGroups, region);
        return group;
    }

    public synchronized void deleteDeploymentGroup(String region, String appName, String groupName) {
        // AWS: succeeds when the application is already gone too (delete is idempotent end to end).
        if (appName != null && !appName.isBlank() && !applicationsFor(region).containsKey(appName)) {
            return;
        }
        getApplication(region, appName);
        Map<String, Map<String, DeploymentGroup>> appGroups = deploymentGroupsFor(region);
        Map<String, DeploymentGroup> groupStore = appGroups.get(appName);
        // AWS: DeleteDeploymentGroup on an unknown group succeeds (no not-found error in its model).
        if (groupStore == null || groupStore.remove(groupName) == null) {
            return;
        }
        tags.remove(deploymentGroupArn(region, appName, groupName));
        persistRegion(deploymentGroups, region);
    }

    public List<String> listDeploymentGroups(String region, String appName) {
        getApplication(region, appName);
        Map<String, Map<String, DeploymentGroup>> appGroups = deploymentGroupsFor(region);
        Map<String, DeploymentGroup> groupStore = appGroups.get(appName);
        return groupStore != null ? new ArrayList<>(groupStore.keySet()) : List.of();
    }

    public List<DeploymentGroup> batchGetDeploymentGroups(String region, String appName, List<String> names) {
        getApplication(region, appName);
        Map<String, Map<String, DeploymentGroup>> appGroups = deploymentGroupsFor(region);
        Map<String, DeploymentGroup> groupStore = appGroups.get(appName);
        if (groupStore == null) {
            return List.of();
        }
        return names.stream()
                .map(groupStore::get)
                .filter(g -> g != null)
                .collect(Collectors.toList());
    }

    // ---- Deployment Configs ----

    public synchronized DeploymentConfig createDeploymentConfig(String region, String name,
                                                                Map<String, Object> minimumHealthyHosts,
                                                                String computePlatform,
                                                                Map<String, Object> trafficRoutingConfig,
                                                                Map<String, Object> zonalConfig) {
        Map<String, DeploymentConfig> store = deploymentConfigsFor(region);
        if (store.containsKey(name)) {
            throw new AwsException("DeploymentConfigAlreadyExistsException",
                    name + " already exists.", 400);
        }
        if (name.startsWith("CodeDeployDefault.")) {
            throw new AwsException("InvalidDeploymentConfigNameException",
                    "Cannot create a deployment configuration starting with 'CodeDeployDefault.'", 400);
        }
        if (trafficRoutingConfig != null) {
            validateTrafficStep(trafficRoutingConfig.get("timeBasedCanary"), "canaryPercentage", "canaryInterval");
            validateTrafficStep(trafficRoutingConfig.get("timeBasedLinear"), "linearPercentage", "linearInterval");
        }
        DeploymentConfig cfg = new DeploymentConfig();
        cfg.setDeploymentConfigId(UUID.randomUUID().toString());
        cfg.setDeploymentConfigName(name);
        cfg.setMinimumHealthyHosts(minimumHealthyHosts);
        cfg.setCreateTime(EpochSeconds.fromInstant(clock.instant()));
        cfg.setComputePlatform(computePlatform != null ? computePlatform : "Server");
        cfg.setTrafficRoutingConfig(trafficRoutingConfig);
        cfg.setZonalConfig(zonalConfig);
        store.put(name, cfg);
        persistRegion(deploymentConfigs, region);
        return cfg;
    }

    private static void validateTrafficStep(Object step, String percentageField, String intervalField) {
        if (step == null) {
            return;
        }
        if (!(step instanceof Map<?, ?> fields)) {
            throw invalidTrafficRouting("A traffic shift must be an object");
        }
        Object percentage = fields.get(percentageField);
        if (percentage != null && (!(percentage instanceof Integer value) || value < 1 || value > 99)) {
            throw invalidTrafficRouting(percentageField + " must be between 1 and 99");
        }
        Object interval = fields.get(intervalField);
        if (interval != null && (!(interval instanceof Integer value) || value < 0)) {
            throw invalidTrafficRouting(intervalField + " must be a nonnegative integer");
        }
    }

    private static AwsException applicationNotFound(String name) {
        return new AwsException("ApplicationDoesNotExistException",
                "No application found for name: " + name, 400);
    }

    private static AwsException deploymentGroupNotFound(String name) {
        return new AwsException("DeploymentGroupDoesNotExistException",
                "No Deployment Group found for name: " + name, 400);
    }

    private static AwsException deploymentGroupAlreadyExists(String name) {
        return new AwsException("DeploymentGroupAlreadyExistsException",
                "An Deployment Group with the name " + name + " already exists for this application.", 400);
    }

    private static AwsException deploymentNotFound(String id) {
        return new AwsException("DeploymentDoesNotExistException",
                "The deployment " + id + " could not be found", 400);
    }

    private static AwsException instanceNameMissing() {
        return new AwsException("InstanceNameRequiredException", "Instance name is missing", 400);
    }

    private static AwsException invalidTrafficRouting(String message) {
        return new AwsException("InvalidTrafficRoutingConfigurationException", message, 400);
    }

    public DeploymentConfig getDeploymentConfig(String region, String name) {
        DeploymentConfig cfg = deploymentConfigsFor(region).get(name);
        if (cfg == null) {
            throw new AwsException("DeploymentConfigDoesNotExistException",
                    "No deployment configuration found for name: " + name, 400);
        }
        return cfg;
    }

    public synchronized void deleteDeploymentConfig(String region, String name) {
        if (name.startsWith("CodeDeployDefault.")) {
            throw new AwsException("InvalidOperationException",
                    "Can not delete a predefined deployment configuration", 400);
        }
        // AWS: DeleteDeploymentConfig on an unknown name succeeds (no not-found error in its model).
        if (deploymentConfigsFor(region).remove(name) != null) {
            persistRegion(deploymentConfigs, region);
        }
    }

    public List<String> listDeploymentConfigs(String region) {
        return new ArrayList<>(deploymentConfigsFor(region).keySet());
    }

    // ---- Application revisions ----

    private Map<String, ApplicationRevision> revisionsOf(String region, String appName) {
        return appName == null ? Map.of() : revisions.getOrDefault(region, Map.of()).getOrDefault(appName, Map.of());
    }

    private void putRevisions(String region, String appName, Map<String, ApplicationRevision> registered) {
        Map<String, Map<String, ApplicationRevision>> updated = new HashMap<>(revisions.getOrDefault(region, Map.of()));
        if (registered.isEmpty()) {
            updated.remove(appName);
        } else {
            updated.put(appName, registered);
        }
        revisions.put(region, updated);
    }

    private void putRevision(String region, String appName, String key, ApplicationRevision revision) {
        Map<String, ApplicationRevision> updated = new LinkedHashMap<>(revisionsOf(region, appName));
        updated.put(key, revision);
        putRevisions(region, appName, updated);
    }

    private static AwsException revisionRequired() {
        return new AwsException("RevisionRequiredException", "The revision ID was not specified.", 400);
    }

    private static String requireRevisionKey(Map<String, Object> location) {
        if (location == null) {
            throw revisionRequired();
        }
        return RevisionLocations.key(location).orElseThrow(() -> new AwsException("InvalidRevisionException",
                "The revision was specified in an invalid format.", 400));
    }

    /** Registering a revision again replaces its description and keeps the times it was registered and used at. */
    public synchronized void registerApplicationRevision(String region, String appName, String description,
                                                         Map<String, Object> location) {
        getApplication(region, appName);
        String key = requireRevisionKey(location);
        ApplicationRevision known = revisionsOf(region, appName).get(key);
        putRevision(region, appName, key, known == null
                ? new ApplicationRevision(RevisionLocations.withHash(location), description,
                        EpochSeconds.fromInstant(clock.instant()), null, null)
                : new ApplicationRevision(known.location(), description, known.registerTime(),
                        known.firstUsedTime(), known.lastUsedTime()));
    }

    /**
     * A deployment registers the revision it uses, and makes it the target revision of its deployment group. Both go
     * by the application and the group themselves, which can have been renamed or deleted since the deployment started.
     */
    private synchronized void recordDeployedRevision(String region, Application app, String groupId,
                                                     Map<String, Object> location, String deploymentId) {
        Optional<String> key = RevisionLocations.key(location);
        String appName = app.getApplicationName();
        if (key.isEmpty() || applicationsFor(region).get(appName) != app) {
            return;
        }
        double now = EpochSeconds.fromInstant(clock.instant());
        ApplicationRevision known = revisionsOf(region, appName).get(key.get());
        ApplicationRevision used = (known != null ? known : new ApplicationRevision(
                RevisionLocations.withHash(location),
                "Application revision registered by Deployment ID: " + deploymentId, now, null, null)).usedAt(now);
        putRevision(region, appName, key.get(), used);
        deploymentGroupsFor(region).getOrDefault(appName, Map.of()).values().stream()
                .filter(group -> groupId.equals(group.getDeploymentGroupId()))
                .findFirst()
                .ifPresent(group -> {
                    group.setTargetRevision(used.location());
                    persistRegion(deploymentGroups, region);
                });
    }

    public ApplicationRevision getApplicationRevision(String region, String appName, Map<String, Object> location) {
        getApplication(region, appName);
        ApplicationRevision revision = revisionsOf(region, appName).get(requireRevisionKey(location));
        if (revision == null) {
            throw new AwsException("RevisionDoesNotExistException",
                    "The named revision does not exist with the user or AWS account.", 400);
        }
        return revision;
    }

    /** The registered revisions among the locations; one that is not registered is left out. */
    public List<ApplicationRevision> batchGetApplicationRevisions(String region, String appName,
                                                                  List<Map<String, Object>> locations) {
        getApplication(region, appName);
        if (locations.isEmpty()) {
            throw revisionRequired();
        }
        if (locations.size() > MAX_BATCH_REVISIONS) {
            throw new AwsException("BatchLimitExceededException",
                    "The maximum number of revisions allowed for this request (" + MAX_BATCH_REVISIONS
                            + ") was exceeded.", 400);
        }
        Map<String, ApplicationRevision> registered = revisionsOf(region, appName);
        List<ApplicationRevision> found = new ArrayList<>();
        for (Map<String, Object> location : locations) {
            ApplicationRevision revision = registered.get(requireRevisionKey(location));
            if (revision != null) {
                found.add(revision);
            }
        }
        return found;
    }

    /** The deployment groups of the application whose target revision is the revision. */
    public List<String> groupsTargeting(String region, String appName, ApplicationRevision revision) {
        String key = RevisionLocations.key(revision.location()).orElseThrow();
        return deploymentGroupsFor(region).getOrDefault(appName, Map.of()).values().stream()
                .filter(group -> RevisionLocations.key(group.getTargetRevision()).filter(key::equals).isPresent())
                .map(DeploymentGroup::getDeploymentGroupName)
                .sorted()
                .toList();
    }

    /** Which revisions a listing returns, and in which order; a null member is one the request leaves out. */
    public record RevisionQuery(String sortBy, String sortOrder, String s3Bucket, String s3KeyPrefix,
                                String deployed) {
    }

    public PaginatedResult<ApplicationRevision> listApplicationRevisions(String region, String appName,
                                                                         RevisionQuery query, String nextToken) {
        getApplication(region, appName);
        requireOneOf(query.sortBy(), Set.of("registerTime", "firstUsedTime", "lastUsedTime"),
                "InvalidSortByException", "The column name to sort by is either not present or was specified in an "
                        + "invalid format.");
        requireOneOf(query.sortOrder(), Set.of("ascending", "descending"), "InvalidSortOrderException",
                "The sort order was specified in an invalid format.");
        requireOneOf(query.deployed(), Set.of("include", "exclude", "ignore"), "InvalidDeployedStateFilterException",
                "The deployed state filter was specified in an invalid format.");
        if (query.s3KeyPrefix() != null && query.s3Bucket() == null) {
            throw new AwsException("BucketNameFilterRequiredException",
                    "A bucket name is required, but was not provided.", 400);
        }
        List<ApplicationRevision> selected = revisionsOf(region, appName).values().stream()
                .filter(revision -> inBucket(revision, query))
                .filter(revision -> hasDeployedState(region, appName, revision, query.deployed()))
                .toList();
        Comparator<String> order = Comparator.naturalOrder();
        return Pagination.paginate(selected, revision -> sortKey(revision, query.sortBy()), 100, nextToken,
                "codedeploy:ListApplicationRevisions:" + regionResolver.getAccountId() + ":" + region + ":" + appName
                        + ":" + query,
                token -> new AwsException("InvalidNextTokenException", "Invalid nextToken.", 400),
                "descending".equals(query.sortOrder()) ? order.reversed() : order);
    }

    private static void requireOneOf(String value, Set<String> allowed, String errorCode, String message) {
        if (value != null && !allowed.contains(value)) {
            throw new AwsException(errorCode, message, 400);
        }
    }

    private static boolean inBucket(ApplicationRevision revision, RevisionQuery query) {
        if (query.s3Bucket() == null) {
            return true;
        }
        Map<String, Object> s3 = RevisionLocations.s3Location(revision.location());
        return query.s3Bucket().equals(s3.get("bucket"))
                && (query.s3KeyPrefix() == null || String.valueOf(s3.get("key")).startsWith(query.s3KeyPrefix()));
    }

    private boolean hasDeployedState(String region, String appName, ApplicationRevision revision, String deployed) {
        if (deployed == null || "ignore".equals(deployed)) {
            return true;
        }
        return "include".equals(deployed) != groupsTargeting(region, appName, revision).isEmpty();
    }

    /** A revision never used sorts before every used one. */
    private static String sortKey(ApplicationRevision revision, String sortBy) {
        Double time = switch (sortBy == null ? "registerTime" : sortBy) {
            case "firstUsedTime" -> revision.firstUsedTime();
            case "lastUsedTime" -> revision.lastUsedTime();
            default -> revision.registerTime();
        };
        return String.format(Locale.ROOT, "%017.3f:%s", time == null ? 0 : time,
                RevisionLocations.key(revision.location()).orElseThrow());
    }

    // ---- GitHub connections ----

    /** Connections to GitHub accounts are made in the CodeDeploy console only, so an account never holds one here. */
    public PaginatedResult<String> listGitHubAccountTokenNames(String region, String nextToken) {
        return page("ListGitHubAccountTokenNames", region, "", List.of(), nextToken);
    }

    public void deleteGitHubAccountToken(String tokenName) {
        if (tokenName == null || tokenName.isEmpty()) {
            throw new AwsException("GitHubAccountTokenNameRequiredException",
                    "The call is missing a required GitHub account connection name.", 400);
        }
        throw new AwsException("GitHubAccountTokenDoesNotExistException",
                "No GitHub account connection exists with the named specified in the call.", 400);
    }

    // ---- Deployments ----

    private Map<String, Deployment> deploymentsFor(String region) {
        return deployments.computeIfAbsent(deploymentScope(region), r -> new ConcurrentHashMap<>());
    }

    private Map<String, ConcurrentHashMap<String, Map<String, Object>>> deploymentTargetsFor(String region) {
        return deploymentTargets.computeIfAbsent(deploymentScope(region), r -> new ConcurrentHashMap<>());
    }

    /** Deployments live in memory, so they are keyed by the caller's account as well as the region. */
    private String deploymentScope(String region) {
        return regionResolver.getAccountId() + ":" + region;
    }

    /**
     * Runs a deployment's state machine on its own virtual thread as the account that created it,
     * in its region, so the Lambda, ECS, EC2 and SSM calls it makes act on that account's resources.
     */
    private void startDeploymentThread(String name, String region, Runnable stateMachine) {
        String accountId = regionResolver.getAccountId();
        Thread.ofVirtual().name(name).start(() -> RequestScopes.runAs(accountId, region, stateMachine));
    }

    private Map<String, OnPremisesInstance> onPremisesFor(String region) {
        return onPremisesInstances.computeIfAbsent(region, r -> new ConcurrentHashMap<>());
    }

    public String createDeployment(String region, String appName, String groupName,
                                   String configName, Map<String, Object> revision, String description) {
        Application app = getApplication(region, appName);
        String groupId = getDeploymentGroup(region, appName, groupName).getDeploymentGroupId();
        String deploymentId = startDeployment(region, appName, groupName, configName, revision, description);
        recordDeployedRevision(region, app, groupId, revision, deploymentId);
        return deploymentId;
    }

    private String startDeployment(String region, String appName, String groupName,
                                   String configName, Map<String, Object> revision, String description) {
        Application app = getApplication(region, appName);
        DeploymentGroup group = getDeploymentGroup(region, appName, groupName);
        // Compute platform is authoritative on the Application; the deployment group may also carry it
        String computePlatform = group.getComputePlatform();
        if (computePlatform == null) {
            computePlatform = app.getComputePlatform();
        }

        if ("ECS".equals(computePlatform)) {
            return createEcsDeployment(region, appName, groupName, group, configName, revision, description);
        }

        if ("Server".equals(computePlatform)) {
            return createServerDeployment(region, appName, groupName, group, configName, revision, description);
        }

        AppSpecInfo appSpec = parseAppSpec(revision);
        String effectiveConfig = configName != null ? configName : group.getDeploymentConfigName();

        String deploymentId = generateDeploymentId();
        double now = EpochSeconds.fromInstant(clock.instant());

        Deployment deployment = new Deployment();
        deployment.setDeploymentId(deploymentId);
        deployment.setApplicationName(appName);
        deployment.setDeploymentGroupName(groupName);
        deployment.setDeploymentConfigName(effectiveConfig);
        deployment.setStatus("Queued");
        deployment.setRevision(revision);
        deployment.setCreateTime(now);
        deployment.setDescription(description);
        deployment.setCreator("user");
        deployment.setComputePlatform("Lambda");
        deploymentsFor(region).put(deploymentId, deployment);

        // Build initial target map
        String targetId = appSpec.functionName + ":" + appSpec.aliasName;
        String targetArn = AwsArnUtils.Arn.of("lambda", region, regionResolver.getAccountId(), "function:" + appSpec.functionName + ":" + appSpec.aliasName).toString();
        Map<String, Object> lambdaTargetMap = new ConcurrentHashMap<>();
        lambdaTargetMap.put("deploymentId", deploymentId);
        lambdaTargetMap.put("targetId", targetId);
        lambdaTargetMap.put("targetArn", targetArn);
        lambdaTargetMap.put("status", "Pending");
        lambdaTargetMap.put("lastUpdatedAt", now);
        lambdaTargetMap.put("lifecycleEvents", new CopyOnWriteArrayList<>());

        Map<String, Object> targetMap = new ConcurrentHashMap<>();
        targetMap.put("deploymentTargetType", "LambdaTarget");
        targetMap.put("lambdaTarget", lambdaTargetMap);
        ConcurrentHashMap<String, Map<String, Object>> targets = new ConcurrentHashMap<>();
        targets.put(targetId, targetMap);
        deploymentTargetsFor(region).put(deploymentId, targets);

        AtomicBoolean stopFlag = new AtomicBoolean(false);
        stopFlags.put(deploymentId, stopFlag);

        String finalEffectiveConfig = effectiveConfig;
        startDeploymentThread("codedeploy-" + deploymentId, region,
                () -> runStateMachine(region, deployment, appSpec, lambdaTargetMap, stopFlag, finalEffectiveConfig));

        return deploymentId;
    }

    public Deployment getDeployment(String region, String deploymentId) {
        Deployment d = deploymentsFor(region).get(deploymentId);
        if (d == null) {
            throw deploymentNotFound(deploymentId);
        }
        return d;
    }

    /** A null {@code createdFrom} or {@code createdTo} leaves that end of the creation time range open. */
    public List<String> listDeployments(String region, String appName, String groupName, List<String> statuses,
                                        Instant createdFrom, Instant createdTo) {
        return deploymentsFor(region).values().stream()
                .filter(d -> appName == null || appName.equals(d.getApplicationName()))
                .filter(d -> groupName == null || groupName.equals(d.getDeploymentGroupName()))
                .filter(d -> statuses == null || statuses.isEmpty() || statuses.contains(d.getStatus()))
                .filter(d -> createdWithin(d, createdFrom, createdTo))
                .map(Deployment::getDeploymentId)
                .collect(Collectors.toList());
    }

    private static boolean createdWithin(Deployment deployment, Instant from, Instant to) {
        if (from == null && to == null) {
            return true;
        }
        if (deployment.getCreateTime() == null) {
            return false;
        }
        double created = deployment.getCreateTime();
        return (from == null || created >= EpochSeconds.fromInstant(from))
                && (to == null || created <= EpochSeconds.fromInstant(to));
    }

    public Map<String, String> stopDeployment(String region, String deploymentId) {
        Deployment d = getDeployment(region, deploymentId);
        String status = d.getStatus();
        if ("Succeeded".equals(status) || "Failed".equals(status) || "Stopped".equals(status)) {
            return Map.of("status", "Succeeded", "statusMessage", "Deployment is already in a terminal state.");
        }
        AtomicBoolean flag = stopFlags.get(deploymentId);
        if (flag != null) {
            flag.set(true);
        }
        return Map.of("status", "Pending", "statusMessage", "Stop request submitted.");
    }

    public List<Deployment> batchGetDeployments(String region, List<String> ids) {
        Map<String, Deployment> store = deploymentsFor(region);
        return ids.stream()
                .map(id -> {
                    Deployment d = store.get(id);
                    if (d == null) {
                        throw deploymentNotFound(id);
                    }
                    return d;
                })
                .collect(Collectors.toList());
    }

    public List<String> listDeploymentTargets(String region, String deploymentId) {
        return listDeploymentTargets(region, requireTargetDeployment(region, deploymentId), Map.of());
    }

    Deployment requireTargetDeployment(String region, String deploymentId) {
        if (deploymentId == null || deploymentId.isEmpty()) {
            throw new AwsException("DeploymentIdRequiredException", "At least one deployment ID must be specified.", 400);
        }
        return getDeployment(region, deploymentId);
    }

    List<String> listDeploymentTargets(String region, Deployment deployment, Map<String, Set<String>> filters) {
        if (!Set.of("TargetStatus", "ServerInstanceLabel").containsAll(filters.keySet())) {
            throw new AwsException("InvalidTargetFilterNameException", "The target filter name is invalid.", 400);
        }
        Set<String> statuses = filters.getOrDefault("TargetStatus", Set.of());
        if (!Set.of("Pending", "InProgress", "Succeeded", "Failed", "Skipped", "Unknown", "Ready")
                .containsAll(statuses)) {
            throw new AwsException("InvalidInstanceStatusException", "The specified instance status does not exist.", 400);
        }
        Set<String> labels = filters.getOrDefault("ServerInstanceLabel", Set.of());
        if (!Set.of("Blue", "Green").containsAll(labels)) {
            throw new AwsException("InvalidInstanceTypeException",
                    "An invalid instance type was specified for instances in a blue/green deployment. "
                            + "Valid values include \"Blue\" for an original environment and \"Green\" for a replacement environment.", 400);
        }
        String member = switch (deployment.getComputePlatform()) {
            case "Lambda" -> "lambdaTarget";
            case "ECS" -> "ecsTarget";
            default -> "instanceTarget";
        };
        Map<String, Map<String, Object>> targets = deploymentTargetsFor(region).get(deployment.getDeploymentId());
        if (!labels.isEmpty() && (targets == null || targets.values().stream().noneMatch(target ->
                target.get("instanceTarget") instanceof Map<?, ?> instance && instance.containsKey("instanceLabel")))) {
            throw new AwsException("InvalidDeploymentInstanceTypeException",
                    "An instance type was specified for an in-place deployment. "
                            + "Instance types are supported for blue/green deployments only.", 400);
        }
        return targets == null ? List.of() : targets.entrySet().stream()
                .filter(entry -> entry.getValue().get(member) instanceof Map<?, ?> target
                        && (statuses.isEmpty() || statuses.contains(target.get("status")))
                        && (labels.isEmpty() || target.get("instanceLabel") instanceof String label && labels.contains(label)))
                .map(Map.Entry::getKey)
                .toList();
    }

    public List<Map<String, Object>> batchGetDeploymentTargets(String region, String deploymentId, List<String> targetIds) {
        getDeployment(region, deploymentId);
        Map<String, Map<String, Object>> targets = deploymentTargetsFor(region).get(deploymentId);
        if (targets == null) {
            return List.of();
        }
        if (targetIds.isEmpty()) {
            return new ArrayList<>(targets.values());
        }
        return targetIds.stream()
                .map(targets::get)
                .filter(t -> t != null)
                .collect(Collectors.toList());
    }

    public Map<String, Object> getDeploymentTarget(String region, String deploymentId, String targetId) {
        requireTargetDeployment(region, deploymentId);
        if (targetId == null || targetId.isEmpty()) {
            throw new AwsException("DeploymentTargetIdRequiredException", "A deployment target ID was not provided.", 400);
        }
        Map<String, Map<String, Object>> targets = deploymentTargetsFor(region).get(deploymentId);
        Map<String, Object> target = targets == null ? null : targets.get(targetId);
        if (target == null) {
            throw new AwsException("DeploymentTargetDoesNotExistException",
                    "The provided target ID does not belong to the attempted deployment.", 400);
        }
        return target;
    }

    public String putLifecycleEventHookExecutionStatus(String deploymentId, String executionId, String status) {
        CompletableFuture<String> future = hookFutures.get(executionId);
        if (future != null && !future.isDone()) {
            future.complete(status);
        }
        return executionId;
    }

    // ---- Deployment state machine ----

    // ---- On-Premises Instances ----

    public OnPremisesInstance registerOnPremisesInstance(String region, String instanceName,
                                                          String iamSessionArn, String iamUserArn) {
        requireValidOnPremisesName(instanceName);
        Map<String, OnPremisesInstance> store = onPremisesFor(region);
        OnPremisesInstance inst = new OnPremisesInstance();
        inst.setInstanceName(instanceName);
        inst.setInstanceArn(AwsArnUtils.Arn.of("codedeploy", region, regionResolver.getAccountId(),
                "instance/" + instanceName + "_" + UUID.randomUUID()).toString());
        inst.setIamSessionArn(iamSessionArn);
        inst.setIamUserArn(iamUserArn);
        inst.setRegisterTime(EpochSeconds.fromInstant(clock.instant()));
        inst.setRegistrationStatus("Registered");
        // AWS refuses a second registration of a live name, so the first record keeps its ARN and tags.
        if (store.putIfAbsent(instanceName, inst) != null) {
            throw new AwsException("InstanceNameAlreadyRegisteredException",
                    "The on-premises instance name is already registered: " + instanceName, 400);
        }
        persistRegion(onPremisesInstances, region);
        return inst;
    }

    private static void requireValidOnPremisesName(String instanceName) {
        if (instanceName == null || instanceName.isBlank()) {
            throw instanceNameMissing();
        }
        if (!APPLICATION_NAME.matcher(instanceName).matches()) {
            throw new AwsException("InvalidInstanceNameException", "Instance name contains invalid characters.", 400);
        }
        if (instanceName.regionMatches(true, 0, "i-", 0, 2)) {
            throw new AwsException("InvalidInstanceNameException", "Host name cannot start with \"i-\"", 400);
        }
    }

    public void deregisterOnPremisesInstance(String region, String instanceName) {
        requireValidOnPremisesName(instanceName);
        // AWS purges the record on deregister: Get raises InstanceNotRegisteredException, neither status
        // filter lists it, and re-registering mints a new instanceArn with no tags; repeating the call
        // on a gone instance succeeds. Evidence:
        // https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/codedeploy/check_on_premises_instance_deregister_reflects_in_status_filters.py and
        // https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/codedeploy/check_deregister_onprem_instance_missing_name_rejected.py.
        if (onPremisesFor(region).remove(instanceName) != null) {
            persistRegion(onPremisesInstances, region);
        }
    }

    public OnPremisesInstance getOnPremisesInstance(String region, String instanceName) {
        requireValidOnPremisesName(instanceName);
        return requireOnPremisesInstance(region, instanceName);
    }

    public List<OnPremisesInstance> batchGetOnPremisesInstances(String region, List<String> names) {
        // AWS omits unknown names: BatchGetOnPremisesInstances models no not-found error.
        if (names.isEmpty()) {
            throw instanceNameMissing();
        }
        if (names.size() > 100) {
            throw new AwsException("BatchLimitExceededException", "BatchGet size limit is 100", 400);
        }
        names.forEach(CodeDeployService::requireValidOnPremisesName);
        Map<String, OnPremisesInstance> store = onPremisesFor(region);
        return names.stream().map(store::get).filter(i -> i != null).collect(Collectors.toList());
    }

    public List<String> listOnPremisesInstances(String region, String registrationStatus,
                                                 List<Map<String, String>> tagFilters) {
        return onPremisesFor(region).values().stream()
                .filter(i -> registrationStatus == null || registrationStatus.equals(i.getRegistrationStatus()))
                .filter(i -> tagFilters == null || tagFilters.isEmpty()
                        || matchesTagFilters(i.getTags(), tagFilters, TagFilterMatchMode.ALL))
                .map(OnPremisesInstance::getInstanceName)
                .collect(Collectors.toList());
    }

    public void addTagsToOnPremisesInstances(String region, List<String> instanceNames, List<Map<String, String>> newTags) {
        for (OnPremisesInstance inst : requireRegistered(region, instanceNames)) {
            for (Map<String, String> t : newTags) {
                inst.getTags().removeIf(e -> e.get("Key").equals(t.get("Key")));
                inst.getTags().add(t);
            }
        }
        persistRegion(onPremisesInstances, region);
    }

    public void removeTagsFromOnPremisesInstances(String region, List<String> instanceNames, List<Map<String, String>> tagsToRemove) {
        for (OnPremisesInstance inst : requireRegistered(region, instanceNames)) {
            for (Map<String, String> t : tagsToRemove) {
                inst.getTags().removeIf(e -> e.get("Key").equals(t.get("Key")));
            }
        }
        persistRegion(onPremisesInstances, region);
    }

    /** AddTags/RemoveTags check every name before touching any, and word the refusal "Host X is not registered". */
    private List<OnPremisesInstance> requireRegistered(String region, List<String> instanceNames) {
        if (instanceNames.isEmpty()) {
            throw instanceNameMissing();
        }
        instanceNames.forEach(CodeDeployService::requireValidOnPremisesName);
        // One lookup per name, so a concurrent deregister cannot remove a record between check and use.
        List<OnPremisesInstance> found = new ArrayList<>();
        for (String name : instanceNames) {
            OnPremisesInstance inst = onPremisesFor(region).get(name);
            if (inst == null) {
                throw new AwsException("InstanceNotRegisteredException", "Host " + name + " is not registered", 400);
            }
            found.add(inst);
        }
        return found;
    }

    private OnPremisesInstance requireOnPremisesInstance(String region, String instanceName) {
        OnPremisesInstance inst = onPremisesFor(region).get(instanceName);
        if (inst == null) {
            throw new AwsException("InstanceNotRegisteredException",
                    "The requested host does not exist. Host: " + instanceName, 400);
        }
        return inst;
    }

    // ---- Server Platform Deployment ----

    private String createServerDeployment(String region, String appName, String groupName,
                                          DeploymentGroup group, String configName,
                                          Map<String, Object> revision, String description) {
        ServerAppSpecInfo appSpec = parseServerAppSpec(revision);
        String effectiveConfig = configName != null ? configName : group.getDeploymentConfigName();

        String deploymentId = generateDeploymentId();
        double now = EpochSeconds.fromInstant(clock.instant());

        Deployment deployment = new Deployment();
        deployment.setDeploymentId(deploymentId);
        deployment.setApplicationName(appName);
        deployment.setDeploymentGroupName(groupName);
        deployment.setDeploymentConfigName(effectiveConfig);
        deployment.setStatus("Queued");
        deployment.setRevision(revision);
        deployment.setCreateTime(now);
        deployment.setDescription(description);
        deployment.setCreator("user");
        deployment.setComputePlatform("Server");
        deploymentsFor(region).put(deploymentId, deployment);

        // Resolve target instances
        List<String> instanceIds = resolveServerTargets(region, group);
        if (instanceIds.isEmpty()) {
            deployment.setStatus("Failed");
            deployment.setCompleteTime(now);
            deployment.setErrorInformation(Map.of("code", "NoInstancesReachable",
                    "message", "No instances found for deployment group"));
            return deploymentId;
        }

        ConcurrentHashMap<String, Map<String, Object>> allTargets = new ConcurrentHashMap<>();
        List<Map<String, Object>> instanceTargetMaps = new ArrayList<>();
        for (String instanceId : instanceIds) {
            Map<String, Object> instanceTargetMap = new ConcurrentHashMap<>();
            instanceTargetMap.put("deploymentId", deploymentId);
            instanceTargetMap.put("targetId", instanceId);
            instanceTargetMap.put("targetArn", instanceId);
            instanceTargetMap.put("status", "Pending");
            instanceTargetMap.put("lastUpdatedAt", now);
            instanceTargetMap.put("lifecycleEvents", new CopyOnWriteArrayList<>());

            Map<String, Object> targetWrapper = new ConcurrentHashMap<>();
            targetWrapper.put("deploymentTargetType", "InstanceTarget");
            targetWrapper.put("instanceTarget", instanceTargetMap);
            allTargets.put(instanceId, targetWrapper);
            instanceTargetMaps.add(instanceTargetMap);
        }
        deploymentTargetsFor(region).put(deploymentId, allTargets);

        AtomicBoolean stopFlag = new AtomicBoolean(false);
        stopFlags.put(deploymentId, stopFlag);

        startDeploymentThread("codedeploy-server-" + deploymentId, region,
                () -> runServerStateMachine(region, deployment, appSpec, instanceIds,
                        instanceTargetMaps, stopFlag));
        return deploymentId;
    }

    private void runServerStateMachine(String region, Deployment deployment,
                                       ServerAppSpecInfo appSpec, List<String> instanceIds,
                                       List<Map<String, Object>> instanceTargetMaps,
                                       AtomicBoolean stopFlag) {
        String deploymentId = deployment.getDeploymentId();
        try {
            deployment.setStatus("InProgress");
            deployment.setStartTime(EpochSeconds.fromInstant(clock.instant()));
            instanceTargetMaps.forEach(m -> updateTargetStatus(m, "InProgress"));

            boolean anyFailed = false;
            for (int i = 0; i < instanceIds.size(); i++) {
                if (stopFlag.get()) {
                    instanceTargetMaps.forEach(m -> updateTargetStatus(m, "Skipped"));
                    deployment.setStatus("Stopped");
                    deployment.setCompleteTime(EpochSeconds.fromInstant(clock.instant()));
                    return;
                }
                String instanceId = instanceIds.get(i);
                Map<String, Object> targetMap = instanceTargetMaps.get(i);
                boolean ok = runInstanceDeployment(region, deployment, appSpec, instanceId, targetMap, stopFlag);
                if (!ok) {
                    anyFailed = true;
                }
            }

            if (anyFailed) {
                deployment.setStatus("Failed");
                deployment.setErrorInformation(Map.of("code", "HEALTH_CONSTRAINTS",
                        "message", "The overall deployment failed because too many individual instances failed "
                                + "deployment, too few healthy instances are available for deployment, or some "
                                + "instances in your deployment group are experiencing problems."));
            } else {
                deployment.setStatus("Succeeded");
            }
            deployment.setCompleteTime(EpochSeconds.fromInstant(clock.instant()));

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            instanceTargetMaps.forEach(m -> updateTargetStatus(m, "Skipped"));
            deployment.setStatus("Stopped");
            deployment.setCompleteTime(EpochSeconds.fromInstant(clock.instant()));
        } catch (Exception e) {
            LOG.warnv("Server deployment {0} failed: {1}", deploymentId, e.getMessage());
            instanceTargetMaps.forEach(m -> updateTargetStatus(m, "Failed"));
            deployment.setStatus("Failed");
            deployment.setCompleteTime(EpochSeconds.fromInstant(clock.instant()));
            deployment.setErrorInformation(Map.of("code", "DeploymentFailed",
                    "message", e.getMessage() != null ? e.getMessage() : "Unknown error"));
        } finally {
            stopFlags.remove(deploymentId);
        }
    }

    private boolean runInstanceDeployment(String region, Deployment deployment,
                                           ServerAppSpecInfo appSpec, String instanceId,
                                           Map<String, Object> targetMap,
                                           AtomicBoolean stopFlag) throws InterruptedException {
        List<String> lifecycleOrder = List.of(
                "ApplicationStop", "DownloadBundle", "BeforeInstall",
                "Install", "AfterInstall", "ApplicationStart", "ValidateService");

        for (String eventName : lifecycleOrder) {
            if (stopFlag.get()) {
                updateTargetStatus(targetMap, "Skipped");
                return false;
            }

            List<Map<String, Object>> hookSteps = appSpec.hooks != null
                    ? appSpec.hooks.get(eventName) : null;

            Map<String, Object> event = addLifecycleEvent(targetMap, eventName);

            // DownloadBundle and Install are infrastructure steps — always succeed
            if ("DownloadBundle".equals(eventName) || "Install".equals(eventName)) {
                finishLifecycleEvent(event, "Succeeded");
                continue;
            }

            if (hookSteps == null || hookSteps.isEmpty()) {
                finishLifecycleEvent(event, "Skipped");
                continue;
            }

            boolean stepOk = executeHookStepsOnInstance(region, instanceId, hookSteps, event);
            if (!stepOk) {
                updateTargetStatus(targetMap, "Failed");
                return false;
            }
        }

        updateTargetStatus(targetMap, "Succeeded");
        return true;
    }

    private boolean executeHookStepsOnInstance(String region, String instanceId,
                                               List<Map<String, Object>> hookSteps,
                                               Map<String, Object> event) throws InterruptedException {
        for (Map<String, Object> step : hookSteps) {
            String location = (String) step.get("location");
            int timeout = toInt(step.get("timeout"), 3600);
            String runas = (String) step.getOrDefault("runas", "root");

            if (location == null) {
                continue;
            }

            // Check if instance is registered with SSM
            boolean hasSsm = ssmCommandService.isInstanceRegistered(instanceId, region);
            if (!hasSsm) {
                LOG.warnv("Instance {0} is not registered with SSM; cannot run hook script {1}",
                        instanceId, location);
                finishLifecycleEvent(event, "Failed", "UnknownError",
                        "CodeDeploy agent was not able to receive the lifecycle event. Check the CodeDeploy agent "
                                + "logs on your host and make sure the agent is running and can connect to the CodeDeploy server.");
                return false;
            }

            try {
                String script = "sh " + location;
                if (!"root".equals(runas)) {
                    script = "sudo -u " + runas + " sh " + location;
                }
                String commandId = ssmCommandService.sendCommandToInstance(
                        instanceId, "AWS-RunShellScript", Map.of("commands", List.of(script)),
                        timeout, region);

                long deadline = clock.millis() + timeout * 1000L;
                String invocationStatus = "InProgress";
                while (clock.millis() < deadline && "InProgress".equals(invocationStatus)) {
                    Thread.sleep(500);
                    invocationStatus = ssmCommandService.getCommandInvocationStatus(commandId, instanceId, region);
                }

                if ("InProgress".equals(invocationStatus)) {
                    LOG.warnv("Hook script {0} on instance {1} did not finish within {2}s",
                            location, instanceId, timeout);
                    finishLifecycleEvent(event, "Failed", "ScriptTimedOut",
                            "Script at specified location: " + location + " failed to complete in " + timeout + " seconds");
                    return false;
                }
                if (!"Success".equals(invocationStatus)) {
                    finishLifecycleEvent(event, "Failed", "ScriptFailed",
                            "Script at specified location: " + location + " failed with SSM command status "
                                    + invocationStatus);
                    return false;
                }
            } catch (Exception e) {
                LOG.warnv(e, "SSM execution failed for {0} on {1}: {2}", location, instanceId, e.getMessage());
                finishLifecycleEvent(event, "Failed", "UnknownError",
                        "Failed to execute script " + location + ": " + e.getMessage());
                return false;
            }
        }
        finishLifecycleEvent(event, "Succeeded");
        return true;
    }

    @SuppressWarnings("unchecked")
    private ServerAppSpecInfo parseServerAppSpec(Map<String, Object> revision) {
        if (revision == null) {
            throw new AwsException("InvalidRevisionException", "Revision is required", 400);
        }

        String content = null;
        Object appSpecContent = revision.get("appSpecContent");
        if (appSpecContent instanceof Map<?, ?> asc) {
            content = (String) ((Map<String, Object>) asc).get("content");
        }

        ServerAppSpecInfo info = new ServerAppSpecInfo();
        info.os = "linux";
        info.hooks = new java.util.LinkedHashMap<>();

        if (content == null || content.isBlank()) {
            return info;
        }

        try {
            JsonNode root = yamlMapper.readTree(content);
            if (root.has("os")) {
                info.os = JsonNodes.asText(root.get("os"), "linux");
            }
            JsonNode hooksNode = root.get("hooks");
            if (hooksNode != null && hooksNode.isObject()) {
                hooksNode.properties().iterator().forEachRemaining(entry -> {
                    String hookName = entry.getKey();
                    JsonNode steps = entry.getValue();
                    List<Map<String, Object>> stepList = new ArrayList<>();
                    if (steps.isArray()) {
                        steps.forEach(s -> {
                            Map<String, Object> step = new java.util.LinkedHashMap<>();
                            if (s.has("location")) { step.put("location", JsonNodes.asText(s.get("location"))); }
                            if (s.hasNonNull("timeout")) {
                                JsonNode value = s.get("timeout");
                                int timeout = JsonNodes.asInt(value, 0);
                                if ((!value.isNumber() && !value.isString()) || timeout <= 0) {
                                    throw new IllegalArgumentException("Invalid script timeout");
                                }
                                step.put("timeout", timeout);
                            }
                            if (s.has("runas")) { step.put("runas", JsonNodes.asText(s.get("runas"), "root")); }
                            stepList.add(step);
                        });
                    }
                    info.hooks.put(hookName, stepList);
                });
            }
        } catch (Exception e) {
            throw new AwsException("InvalidRevisionException",
                    "Failed to parse Server AppSpec: " + e.getMessage(), 400);
        }
        return info;
    }

    private List<String> resolveServerTargets(String region, DeploymentGroup group) {
        List<String> instanceIds = new ArrayList<>();

        // EC2 instances by tag filters
        List<Map<String, String>> ec2TagFilters = group.getEc2TagFilters();
        if (ec2TagFilters != null && !ec2TagFilters.isEmpty()) {
            try {
                ec2Service.describeInstances(region, List.of(), Map.of()).stream()
                        .flatMap(r -> r.getInstances().stream())
                        .filter(inst -> matchesTagFilters(ec2TagMaps(inst.getTags()),
                                ec2TagFilters, TagFilterMatchMode.ANY))
                        .map(inst -> inst.getInstanceId())
                        .filter(id -> id != null)
                        .forEach(instanceIds::add);
            } catch (Exception e) {
                LOG.debugv("EC2 tag filter lookup failed: {0}", e.getMessage());
            }
        }

        // On-premises instances by tag filters
        List<Map<String, String>> onPremFilters = group.getOnPremisesInstanceTagFilters();
        if (onPremFilters != null && !onPremFilters.isEmpty()) {
            onPremisesFor(region).values().stream()
                    .filter(inst -> "Registered".equals(inst.getRegistrationStatus()))
                    .filter(inst -> matchesTagFilters(inst.getTags(), onPremFilters, TagFilterMatchMode.ANY))
                    .map(OnPremisesInstance::getInstanceName)
                    .forEach(instanceIds::add);
        }

        // If no filters specified, include all registered on-premises instances
        if ((ec2TagFilters == null || ec2TagFilters.isEmpty())
                && (onPremFilters == null || onPremFilters.isEmpty())) {
            onPremisesFor(region).values().stream()
                    .filter(inst -> "Registered".equals(inst.getRegistrationStatus()))
                    .map(OnPremisesInstance::getInstanceName)
                    .forEach(instanceIds::add);
        }

        return instanceIds;
    }

    private List<Map<String, String>> ec2TagMaps(List<Tag> tags) {
        if (tags == null) { return List.of(); }
        List<Map<String, String>> result = new ArrayList<>();
        for (Tag tag : tags) {
            Map<String, String> fields = new HashMap<>();
            fields.put("Key", tag.getKey());
            fields.put("Value", tag.getValue());
            result.add(fields);
        }
        return result;
    }

    private enum TagFilterMatchMode { ALL, ANY }

    private boolean matchesTagFilters(List<Map<String, String>> instanceTags,
                                       List<Map<String, String>> filters, TagFilterMatchMode mode) {
        boolean hasApplicableFilter = false;
        for (Map<String, String> filter : filters) {
            String key = filter.get("Key");
            String value = filter.get("Value");
            String type = filter.get("Type");
            if (key == null && type == null) { continue; }
            hasApplicableFilter = true;
            boolean found = instanceTags.stream().anyMatch(tag -> {
                if ("VALUE_ONLY".equals(type)) {
                    return value != null && value.equals(tag.get("Value"));
                }
                if ("KEY_ONLY".equals(type)) {
                    return key != null && key.equals(tag.get("Key"));
                }
                if ("KEY_AND_VALUE".equals(type) && value == null) {
                    return false;
                }
                return key != null && key.equals(tag.get("Key"))
                        && (value == null || value.equals(tag.get("Value")));
            });
            if (mode == TagFilterMatchMode.ANY && found) { return true; }
            if (mode == TagFilterMatchMode.ALL && !found) { return false; }
        }
        return mode == TagFilterMatchMode.ALL || !hasApplicableFilter;
    }

    private AppSpecInfo parseAppSpec(Map<String, Object> revision) {
        if (revision == null) {
            throw new AwsException("InvalidRevisionException", "Revision is required", 400);
        }
        Object appSpecContent = revision.get("appSpecContent");
        if (!(appSpecContent instanceof Map)) {
            throw new AwsException("InvalidRevisionException", "Missing appSpecContent in revision", 400);
        }
        String content = (String) ((Map<String, Object>) appSpecContent).get("content");
        if (content == null || content.isBlank()) {
            throw new AwsException("InvalidRevisionException", "Missing content in appSpecContent", 400);
        }

        AppSpecInfo info = new AppSpecInfo();
        try {
            JsonNode root = mapper.readTree(content);
            JsonNode resources = root.get("Resources");
            if (resources != null && resources.isArray() && !resources.isEmpty()) {
                JsonNode firstResource = resources.get(0);
                if (firstResource.isObject()) {
                    JsonNode resourceNode = firstResource.properties().iterator().next().getValue();
                    JsonNode props = resourceNode.path("Properties");
                    info.functionName = JsonNodes.asText(props.path("Name"), null);
                    info.aliasName = JsonNodes.asText(props.path("Alias"), null);
                    info.currentVersion = JsonNodes.asText(props.path("CurrentVersion"), null);
                    info.targetVersion = JsonNodes.asText(props.path("TargetVersion"), null);
                }
            }
            JsonNode hooks = root.get("Hooks");
            if (hooks != null && hooks.isArray()) {
                for (JsonNode hook : hooks) {
                    if (hook.has("BeforeAllowTraffic")) {
                        info.beforeAllowTraffic = JsonNodes.asText(hook.get("BeforeAllowTraffic"), null);
                    }
                    if (hook.has("AfterAllowTraffic")) {
                        info.afterAllowTraffic = JsonNodes.asText(hook.get("AfterAllowTraffic"), null);
                    }
                }
            }
        } catch (Exception e) {
            throw new AwsException("InvalidRevisionException", "Failed to parse AppSpec content: " + e.getMessage(), 400);
        }

        if (info.functionName == null || info.aliasName == null || info.targetVersion == null) {
            throw new AwsException("InvalidRevisionException",
                    "AppSpec must specify Name, Alias, and TargetVersion", 400);
        }
        return info;
    }

    @SuppressWarnings("unchecked")
    private EcsAppSpecInfo parseEcsAppSpec(Map<String, Object> revision) {
        if (revision == null) {
            throw new AwsException("InvalidRevisionException", "Revision is required", 400);
        }
        Object appSpecContent = revision.get("appSpecContent");
        if (!(appSpecContent instanceof Map)) {
            throw new AwsException("InvalidRevisionException", "Missing appSpecContent in revision", 400);
        }
        String content = (String) ((Map<String, Object>) appSpecContent).get("content");
        if (content == null || content.isBlank()) {
            throw new AwsException("InvalidRevisionException", "Missing content in appSpecContent", 400);
        }

        EcsAppSpecInfo info = new EcsAppSpecInfo();
        try {
            JsonNode root = mapper.readTree(content);
            JsonNode resources = root.get("Resources");
            if (resources != null && resources.isArray() && !resources.isEmpty()) {
                JsonNode firstResource = resources.get(0);
                if (firstResource.isObject()) {
                    JsonNode resourceNode = firstResource.properties().iterator().next().getValue();
                    JsonNode props = resourceNode.path("Properties");
                    info.taskDefinition = JsonNodes.asText(props.path("TaskDefinition"), null);
                    JsonNode lbInfo = props.path("LoadBalancerInfo");
                    if (!lbInfo.isMissingNode()) {
                        info.containerName = JsonNodes.asText(lbInfo.path("ContainerName"), null);
                        info.containerPort = JsonNodes.asInt(lbInfo.path("ContainerPort"), 80);
                    }
                }
            }
            JsonNode hooks = root.get("Hooks");
            if (hooks != null && hooks.isArray()) {
                for (JsonNode hook : hooks) {
                    if (hook.has("BeforeInstall")) {
                        info.beforeInstall = JsonNodes.asText(hook.get("BeforeInstall"), null);
                    }
                    if (hook.has("AfterInstall")) {
                        info.afterInstall = JsonNodes.asText(hook.get("AfterInstall"), null);
                    }
                    if (hook.has("BeforeAllowTraffic")) {
                        info.beforeAllowTraffic = JsonNodes.asText(hook.get("BeforeAllowTraffic"), null);
                    }
                    if (hook.has("AfterAllowTraffic")) {
                        info.afterAllowTraffic = JsonNodes.asText(hook.get("AfterAllowTraffic"), null);
                    }
                }
            }
        } catch (Exception e) {
            throw new AwsException("InvalidRevisionException", "Failed to parse ECS AppSpec: " + e.getMessage(), 400);
        }

        if (info.taskDefinition == null) {
            throw new AwsException("InvalidRevisionException", "ECS AppSpec must specify TaskDefinition", 400);
        }
        return info;
    }

    @SuppressWarnings("unchecked")
    private String createEcsDeployment(String region, String appName, String groupName,
                                       DeploymentGroup group, String configName,
                                       Map<String, Object> revision, String description) {
        EcsAppSpecInfo appSpec = parseEcsAppSpec(revision);
        String effectiveConfig = configName != null ? configName : group.getDeploymentConfigName();

        String deploymentId = generateDeploymentId();
        double now = EpochSeconds.fromInstant(clock.instant());

        Deployment deployment = new Deployment();
        deployment.setDeploymentId(deploymentId);
        deployment.setApplicationName(appName);
        deployment.setDeploymentGroupName(groupName);
        deployment.setDeploymentConfigName(effectiveConfig);
        deployment.setStatus("Queued");
        deployment.setRevision(revision);
        deployment.setCreateTime(now);
        deployment.setDescription(description);
        deployment.setCreator("user");
        deployment.setComputePlatform("ECS");
        deploymentsFor(region).put(deploymentId, deployment);

        // Determine ECS cluster/service from deployment group
        String clusterName = "default";
        String serviceName = null;
        List<Map<String, Object>> ecsSvcs = group.getEcsServices();
        if (ecsSvcs != null && !ecsSvcs.isEmpty()) {
            Map<String, Object> svc = ecsSvcs.get(0);
            clusterName = (String) svc.getOrDefault("clusterName", "default");
            serviceName = (String) svc.get("serviceName");
        }
        if (serviceName == null) {
            throw new AwsException("InvalidDeploymentConfigException",
                    "ECS deployment group must specify ecsServices", 400);
        }

        // Determine blue/green TG ARNs from loadBalancerInfo
        String blueTgArn = null;
        String greenTgArn = null;
        List<String> listenerArns = new ArrayList<>();
        Map<String, Object> lbInfo = group.getLoadBalancerInfo();
        if (lbInfo != null) {
            List<Map<String, Object>> pairList = (List<Map<String, Object>>) lbInfo.get("targetGroupPairInfoList");
            if (pairList != null && !pairList.isEmpty()) {
                Map<String, Object> pair = pairList.get(0);
                List<Map<String, Object>> tgList = (List<Map<String, Object>>) pair.get("targetGroups");
                if (tgList != null && tgList.size() >= 2) {
                    String blueName = (String) tgList.get(0).get("name");
                    String greenName = (String) tgList.get(1).get("name");
                    TargetGroup blueTg = elbV2Service.getTargetGroupByName(region, blueName);
                    TargetGroup greenTg = elbV2Service.getTargetGroupByName(region, greenName);
                    if (blueTg != null) { blueTgArn = blueTg.getTargetGroupArn(); }
                    if (greenTg != null) { greenTgArn = greenTg.getTargetGroupArn(); }
                }
                Map<String, Object> prodRoute = (Map<String, Object>) pair.get("prodTrafficRoute");
                if (prodRoute != null) {
                    List<String> arns = (List<String>) prodRoute.get("listenerArns");
                    if (arns != null) { listenerArns.addAll(arns); }
                }
            }
        }

        String targetId = clusterName + ":" + serviceName;
        String targetArn = AwsArnUtils.Arn.of("ecs", region, regionResolver.getAccountId(), "service/" + clusterName + "/" + serviceName).toString();

        Map<String, Object> ecsTargetMap = new ConcurrentHashMap<>();
        ecsTargetMap.put("deploymentId", deploymentId);
        ecsTargetMap.put("targetId", targetId);
        ecsTargetMap.put("targetArn", targetArn);
        ecsTargetMap.put("status", "Pending");
        ecsTargetMap.put("lastUpdatedAt", now);
        ecsTargetMap.put("lifecycleEvents", new CopyOnWriteArrayList<>());
        ecsTargetMap.put("taskSetsInfo", new CopyOnWriteArrayList<>());

        Map<String, Object> targetMap = new ConcurrentHashMap<>();
        targetMap.put("deploymentTargetType", "ECSTarget");
        targetMap.put("ecsTarget", ecsTargetMap);
        ConcurrentHashMap<String, Map<String, Object>> ecsTargets = new ConcurrentHashMap<>();
        ecsTargets.put(targetId, targetMap);
        deploymentTargetsFor(region).put(deploymentId, ecsTargets);

        AtomicBoolean stopFlag = new AtomicBoolean(false);
        stopFlags.put(deploymentId, stopFlag);

        final String finalCluster = clusterName;
        final String finalService = serviceName;
        final String finalBlueTgArn = blueTgArn;
        final String finalGreenTgArn = greenTgArn;
        final List<String> finalListenerArns = listenerArns;
        startDeploymentThread("codedeploy-ecs-" + deploymentId, region,
                () -> runEcsStateMachine(region, deployment, appSpec, ecsTargetMap, stopFlag,
                        effectiveConfig, finalCluster, finalService,
                        finalBlueTgArn, finalGreenTgArn, finalListenerArns));

        return deploymentId;
    }

    private void runEcsStateMachine(String region, Deployment deployment, EcsAppSpecInfo appSpec,
                                    Map<String, Object> ecsTargetMap, AtomicBoolean stopFlag,
                                    String configName, String clusterName, String serviceName,
                                    String blueTgArn, String greenTgArn,
                                    List<String> listenerArns) {
        String deploymentId = deployment.getDeploymentId();
        TaskSet greenTaskSet = null;
        TaskSet blueTaskSet = null;
        boolean promoted = false;
        boolean trafficShifted = false;
        String productionTgArn = blueTgArn;
        String replacementTgArn = greenTgArn;
        try {
            deployment.setStatus("InProgress");
            deployment.setStartTime(EpochSeconds.fromInstant(clock.instant()));
            updateEcsTargetStatus(ecsTargetMap, "InProgress");

            if (stopFlag.get()) { finishEcsStopped(deployment, ecsTargetMap); return; }

            EcsLoadBalancer serving = servingLoadBalancer(clusterName, serviceName, blueTgArn, greenTgArn, region);
            if (serving != null && serving.getTargetGroupArn().equals(greenTgArn)) {
                productionTgArn = greenTgArn;
                replacementTgArn = blueTgArn;
            }

            // Find existing primary (blue) task set
            List<TaskSet> existing = ecsService.describeTaskSets(clusterName, serviceName, null, region);
            blueTaskSet = existing.stream()
                    .filter(ts -> "PRIMARY".equals(ts.getStatus()))
                    .findFirst()
                    .orElse(existing.isEmpty() ? null : existing.get(0));

            if (appSpec.beforeInstall != null) {
                boolean ok = invokeHook(region, deployment, appSpec.beforeInstall,
                        "BeforeInstall", ecsTargetMap, stopFlag);
                if (stopFlag.get()) { finishEcsStopped(deployment, ecsTargetMap); return; }
                if (!ok) {
                    finishEcsFailed(deployment, ecsTargetMap, "HOOK_EXECUTION_FAILURE",
                            "Hook function reported failure: BeforeInstall");
                    return;
                }
            }

            if (stopFlag.get()) { finishEcsStopped(deployment, ecsTargetMap); return; }

            // Install: create green task set
            Map<String, Object> installEvent = addLifecycleEvent(ecsTargetMap, "Install");
            try {
                CreateTaskSetRequest createTaskSet = new CreateTaskSetRequest();
                createTaskSet.setCluster(clusterName);
                createTaskSet.setService(serviceName);
                createTaskSet.setTaskDefinition(appSpec.taskDefinition);
                createTaskSet.setScaleValue(100.0);
                // ECS reports the deployment id as the task set's externalId, and CODE_DEPLOY as
                // its startedBy, which is how a client tells a CodeDeploy set from an external one.
                createTaskSet.setExternalId(deploymentId);
                createTaskSet.setStartedBy("CODE_DEPLOY");
                String containerName = appSpec.containerName != null || serving == null
                        ? appSpec.containerName : serving.getContainerName();
                Integer containerPort = appSpec.containerName != null || serving == null
                        ? Integer.valueOf(appSpec.containerPort) : serving.getContainerPort();
                if (replacementTgArn != null && containerName != null) {
                    EcsLoadBalancer greenTarget = new EcsLoadBalancer();
                    greenTarget.setTargetGroupArn(replacementTgArn);
                    greenTarget.setContainerName(containerName);
                    greenTarget.setContainerPort(containerPort);
                    createTaskSet.setLoadBalancers(List.of(greenTarget));
                }
                greenTaskSet = ecsService.createTaskSet(createTaskSet, region);
                ecsService.startTaskSetTasks(clusterName, serviceName, greenTaskSet.getTaskSetArn(), region);
                appendTaskSetInfo(ecsTargetMap, greenTaskSet, replacementTgArn, 0.0);
                finishLifecycleEvent(installEvent, "Succeeded");
            } catch (Exception e) {
                finishLifecycleEvent(installEvent, "Failed");
                finishEcsFailed(deployment, ecsTargetMap, "InstallFailed", e.getMessage());
                return;
            }

            if (stopFlag.get()) { finishEcsStopped(deployment, ecsTargetMap); return; }

            if (appSpec.afterInstall != null) {
                boolean ok = invokeHook(region, deployment, appSpec.afterInstall,
                        "AfterInstall", ecsTargetMap, stopFlag);
                if (stopFlag.get()) { finishEcsStopped(deployment, ecsTargetMap); return; }
                if (!ok) {
                    finishEcsFailed(deployment, ecsTargetMap, "HOOK_EXECUTION_FAILURE",
                            "Hook function reported failure: AfterInstall");
                    return;
                }
            }

            if (stopFlag.get()) { finishEcsStopped(deployment, ecsTargetMap); return; }

            if (appSpec.beforeAllowTraffic != null) {
                boolean ok = invokeHook(region, deployment, appSpec.beforeAllowTraffic,
                        "BeforeAllowTraffic", ecsTargetMap, stopFlag);
                if (stopFlag.get()) { finishEcsStopped(deployment, ecsTargetMap); return; }
                if (!ok) {
                    finishEcsFailed(deployment, ecsTargetMap, "HOOK_EXECUTION_FAILURE",
                            "Hook function reported failure: BeforeAllowTraffic");
                    return;
                }
            }

            if (stopFlag.get()) { finishEcsStopped(deployment, ecsTargetMap); return; }

            if (greenTaskSet != null && !ecsService.taskSetRunsItsTasks(clusterName, serviceName,
                    greenTaskSet.getTaskSetArn(), region)) {
                finishEcsFailed(deployment, ecsTargetMap, "DeploymentFailed",
                        "Replacement task set " + greenTaskSet.getId() + " no longer runs all of its tasks");
                return;
            }

            // AllowTraffic: shift ELB traffic blue → green
            if (!listenerArns.isEmpty() && productionTgArn != null && replacementTgArn != null) {
                trafficShifted = true;
                executeEcsAllowTraffic(region, deployment, configName, ecsTargetMap,
                        listenerArns, productionTgArn, replacementTgArn, stopFlag);
            } else {
                Map<String, Object> allowEvent = addLifecycleEvent(ecsTargetMap, "AllowTraffic");
                finishLifecycleEvent(allowEvent, "Succeeded");
            }

            if (stopFlag.get()) { finishEcsStopped(deployment, ecsTargetMap); return; }

            if (appSpec.afterAllowTraffic != null) {
                boolean ok = invokeHook(region, deployment, appSpec.afterAllowTraffic,
                        "AfterAllowTraffic", ecsTargetMap, stopFlag);
                if (stopFlag.get()) { finishEcsStopped(deployment, ecsTargetMap); return; }
                if (!ok) {
                    finishEcsFailed(deployment, ecsTargetMap, "HOOK_EXECUTION_FAILURE",
                            "Hook function reported failure: AfterAllowTraffic");
                    return;
                }
            }

            // Promote green as primary
            if (greenTaskSet != null) {
                ecsService.updateServicePrimaryTaskSet(clusterName, serviceName,
                        greenTaskSet.getTaskSetArn(), region);
                promoted = true;
            }

            // Terminate blue task set
            if (blueTaskSet != null) {
                Map<String, Object> terminateEvent = addLifecycleEvent(ecsTargetMap, "TerminateBlueInstances");
                try {
                    ecsService.deleteTaskSet(clusterName, serviceName,
                            blueTaskSet.getTaskSetArn(), true, region);
                    finishLifecycleEvent(terminateEvent, "Succeeded");
                } catch (Exception e) {
                    LOG.debugv("Could not delete blue task set: {0}", e.getMessage());
                    finishLifecycleEvent(terminateEvent, "Succeeded");
                }
            }

            updateEcsTargetStatus(ecsTargetMap, "Succeeded");
            deployment.setStatus("Succeeded");
            deployment.setCompleteTime(EpochSeconds.fromInstant(clock.instant()));

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            finishEcsStopped(deployment, ecsTargetMap);
        } catch (Exception e) {
            LOG.warnv("ECS deployment {0} failed: {1}", deploymentId, e.getMessage());
            finishEcsFailed(deployment, ecsTargetMap, "DeploymentFailed", e.getMessage());
        } finally {
            if (trafficShifted && !promoted) {
                restoreTraffic(region, listenerArns, replacementTgArn, productionTgArn);
            }
            if (greenTaskSet != null && !promoted) {
                discardTaskSet(clusterName, serviceName, greenTaskSet, region);
            }
            stopFlags.remove(deploymentId);
        }
    }

    private void discardTaskSet(String clusterName, String serviceName, TaskSet taskSet, String region) {
        try {
            ecsService.deleteTaskSet(clusterName, serviceName, taskSet.getTaskSetArn(), true, region);
        } catch (Exception e) {
            LOG.warnv(e, "Could not delete the replacement task set {0}, its tasks keep running", taskSet.getId());
        }
    }

    /** Moves each listener back to the production target group, before the replacement tasks are stopped. */
    private void restoreTraffic(String region, List<String> listenerArns, String replacementTgArn,
                                String productionTgArn) {
        for (String listenerArn : listenerArns) {
            try {
                elbV2Service.shiftListenerForward(region, listenerArn, replacementTgArn, productionTgArn, 100);
            } catch (Exception e) {
                LOG.warnv(e, "Could not move listener {0} back to target group {1}", listenerArn, productionTgArn);
            }
        }
    }

    /**
     * The service's load balancer entry for one of the deployment group's target group pair, which names the
     * group in production: the two swap roles with every deployment, so the pair's order says only which one
     * served before the first.
     */
    private EcsLoadBalancer servingLoadBalancer(String clusterName, String serviceName, String firstTgArn,
                                                String secondTgArn, String region) {
        return ecsService.describeServices(clusterName, List.of(serviceName), region).stream()
                .filter(service -> service.getLoadBalancers() != null)
                .flatMap(service -> service.getLoadBalancers().stream())
                .filter(loadBalancer -> loadBalancer.getTargetGroupArn() != null
                        && (loadBalancer.getTargetGroupArn().equals(firstTgArn)
                        || loadBalancer.getTargetGroupArn().equals(secondTgArn)))
                .findFirst()
                .orElse(null);
    }

    private void executeEcsAllowTraffic(String region, Deployment deployment, String configName,
                                        Map<String, Object> ecsTargetMap, List<String> listenerArns,
                                        String blueTgArn, String greenTgArn,
                                        AtomicBoolean stopFlag) throws InterruptedException {
        TrafficRoutingInfo trc = getTrafficRoutingInfo(region, configName);
        Map<String, Object> event = addLifecycleEvent(ecsTargetMap, "AllowTraffic");
        try {
            switch (trc.type) {
                case "TimeBasedCanary" -> {
                    for (String listenerArn : listenerArns) {
                        elbV2Service.shiftListenerForward(region, listenerArn,
                                blueTgArn, greenTgArn, trc.percentage);
                    }
                    long waitMs = Math.min(trc.intervalSeconds * 1000L, 5000L);
                    if (waitMs > 0 && !stopFlag.get()) {
                        Thread.sleep(waitMs);
                    }
                    if (!stopFlag.get()) {
                        for (String listenerArn : listenerArns) {
                            elbV2Service.shiftListenerForward(region, listenerArn,
                                    blueTgArn, greenTgArn, 100);
                        }
                    }
                }
                case "TimeBasedLinear" -> {
                    int steps = (int) Math.ceil(100.0 / trc.percentage);
                    for (int step = 1; step <= steps && !stopFlag.get(); step++) {
                        int pct = Math.min(step * trc.percentage, 100);
                        for (String listenerArn : listenerArns) {
                            elbV2Service.shiftListenerForward(region, listenerArn,
                                    blueTgArn, greenTgArn, pct);
                        }
                        if (pct < 100) {
                            long waitMs = Math.min(trc.intervalSeconds * 1000L, 2000L);
                            if (waitMs > 0) {
                                Thread.sleep(waitMs);
                            }
                        }
                    }
                }
                default -> {
                    for (String listenerArn : listenerArns) {
                        elbV2Service.shiftListenerForward(region, listenerArn,
                                blueTgArn, greenTgArn, 100);
                    }
                }
            }
            finishLifecycleEvent(event, "Succeeded");
        } catch (InterruptedException e) {
            finishLifecycleEvent(event, "Failed");
            throw e;
        } catch (Exception e) {
            finishLifecycleEvent(event, "Failed");
            throw e;
        }
    }

    @SuppressWarnings("unchecked")
    private void appendTaskSetInfo(Map<String, Object> ecsTargetMap, TaskSet ts,
                                   String tgArn, double trafficWeight) {
        Map<String, Object> tsInfo = new ConcurrentHashMap<>();
        tsInfo.put("identifer", ts.getId());
        tsInfo.put("desiredCount", ts.getComputedDesiredCount());
        tsInfo.put("pendingCount", ts.getPendingCount());
        tsInfo.put("runningCount", ts.getRunningCount());
        tsInfo.put("status", ts.getStatus());
        tsInfo.put("trafficWeight", trafficWeight);
        if (tgArn != null) {
            tsInfo.put("targetGroup", Map.of("arn", tgArn));
        }
        List<Map<String, Object>> taskSetsInfo = (List<Map<String, Object>>) ecsTargetMap.get("taskSetsInfo");
        if (taskSetsInfo != null) {
            taskSetsInfo.add(tsInfo);
        }
    }

    private void updateEcsTargetStatus(Map<String, Object> ecsTargetMap, String status) {
        ecsTargetMap.put("status", status);
        ecsTargetMap.put("lastUpdatedAt", EpochSeconds.fromInstant(clock.instant()));
    }

    private void finishEcsStopped(Deployment deployment, Map<String, Object> ecsTargetMap) {
        updateEcsTargetStatus(ecsTargetMap, "Skipped");
        deployment.setStatus("Stopped");
        deployment.setCompleteTime(EpochSeconds.fromInstant(clock.instant()));
    }

    private void finishEcsFailed(Deployment deployment, Map<String, Object> ecsTargetMap,
                                  String errorCode, String message) {
        updateEcsTargetStatus(ecsTargetMap, "Failed");
        deployment.setStatus("Failed");
        deployment.setCompleteTime(EpochSeconds.fromInstant(clock.instant()));
        deployment.setErrorInformation(Map.of("code", errorCode, "message", message != null ? message : ""));
    }

    @SuppressWarnings("unchecked")
    private TrafficRoutingInfo getTrafficRoutingInfo(String region, String configName) {
        if (configName == null) {
            return new TrafficRoutingInfo("AllAtOnce", 100, 0);
        }
        DeploymentConfig cfg = deploymentConfigsFor(region).get(configName);
        if (cfg == null || cfg.getTrafficRoutingConfig() == null) {
            return new TrafficRoutingInfo("AllAtOnce", 100, 0);
        }
        Map<String, Object> trc = (Map<String, Object>) cfg.getTrafficRoutingConfig();
        String type = (String) trc.getOrDefault("type", "AllAtOnce");

        if ("TimeBasedCanary".equals(type)) {
            Map<String, Object> canary = (Map<String, Object>) trc.get("timeBasedCanary");
            if (canary != null) {
                int pct = toInt(canary.get("canaryPercentage"), 10);
                int minutes = toInt(canary.get("canaryInterval"), 5);
                return new TrafficRoutingInfo(type, pct, minutes * 60);
            }
        } else if ("TimeBasedLinear".equals(type)) {
            Map<String, Object> linear = (Map<String, Object>) trc.get("timeBasedLinear");
            if (linear != null) {
                int pct = toInt(linear.get("linearPercentage"), 10);
                int minutes = toInt(linear.get("linearInterval"), 1);
                return new TrafficRoutingInfo(type, pct, minutes * 60);
            }
        }
        return new TrafficRoutingInfo("AllAtOnce", 100, 0);
    }

    private void runStateMachine(String region, Deployment deployment, AppSpecInfo appSpec,
                                  Map<String, Object> lambdaTargetMap, AtomicBoolean stopFlag, String configName) {
        String deploymentId = deployment.getDeploymentId();
        try {
            deployment.setStatus("InProgress");
            deployment.setStartTime(EpochSeconds.fromInstant(clock.instant()));
            updateTargetStatus(lambdaTargetMap, "InProgress");

            if (stopFlag.get()) { finishStopped(deployment, lambdaTargetMap); return; }

            if (appSpec.beforeAllowTraffic != null) {
                boolean ok = invokeHook(region, deployment, appSpec.beforeAllowTraffic,
                        "BeforeAllowTraffic", lambdaTargetMap, stopFlag);
                if (stopFlag.get()) { finishStopped(deployment, lambdaTargetMap); return; }
                if (!ok) { finishFailed(deployment, lambdaTargetMap, "HOOK_EXECUTION_FAILURE",
                        "Hook function reported failure: BeforeAllowTraffic"); return; }
            }

            if (stopFlag.get()) { finishStopped(deployment, lambdaTargetMap); return; }

            executeAllowTraffic(region, deployment, appSpec, configName, lambdaTargetMap, stopFlag);

            if (stopFlag.get()) { finishStopped(deployment, lambdaTargetMap); return; }

            if (appSpec.afterAllowTraffic != null) {
                boolean ok = invokeHook(region, deployment, appSpec.afterAllowTraffic,
                        "AfterAllowTraffic", lambdaTargetMap, stopFlag);
                if (stopFlag.get()) { finishStopped(deployment, lambdaTargetMap); return; }
                if (!ok) { finishFailed(deployment, lambdaTargetMap, "HOOK_EXECUTION_FAILURE",
                        "Hook function reported failure: AfterAllowTraffic"); return; }
            }

            updateTargetStatus(lambdaTargetMap, "Succeeded");
            deployment.setStatus("Succeeded");
            deployment.setCompleteTime(EpochSeconds.fromInstant(clock.instant()));

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            finishStopped(deployment, lambdaTargetMap);
        } catch (Exception e) {
            LOG.warnv("Deployment {0} failed: {1}", deploymentId, e.getMessage());
            finishFailed(deployment, lambdaTargetMap, "DeploymentFailed", e.getMessage());
        } finally {
            stopFlags.remove(deploymentId);
        }
    }

    private void executeAllowTraffic(String region, Deployment deployment, AppSpecInfo appSpec,
                                      String configName, Map<String, Object> lambdaTargetMap,
                                      AtomicBoolean stopFlag) throws InterruptedException {
        TrafficRoutingInfo trc = getTrafficRoutingInfo(region, configName);
        Map<String, Object> event = addLifecycleEvent(lambdaTargetMap, "AllowTraffic");

        try {
            switch (trc.type) {
                case "TimeBasedCanary" -> {
                    // Step 1: shift canaryPercentage to targetVersion
                    double canaryWeight = trc.percentage / 100.0;
                    Map<String, Double> routing = Map.of(appSpec.targetVersion, canaryWeight);
                    lambdaService.updateAlias(region, appSpec.functionName, appSpec.aliasName,
                            appSpec.currentVersion, null, routing);

                    // Wait the canary interval (capped at 5s for emulator speed)
                    long waitMs = Math.min(trc.intervalSeconds * 1000L, 5000L);
                    if (waitMs > 0 && !stopFlag.get()) {
                        Thread.sleep(waitMs);
                    }
                    if (stopFlag.get()) { return; }

                    // Step 2: flip 100% to targetVersion
                    lambdaService.updateAlias(region, appSpec.functionName, appSpec.aliasName,
                            appSpec.targetVersion, null, Map.of());
                }
                case "TimeBasedLinear" -> {
                    int steps = (int) Math.ceil(100.0 / trc.percentage);
                    for (int step = 1; step <= steps && !stopFlag.get(); step++) {
                        int pct = Math.min(step * trc.percentage, 100);
                        if (pct >= 100) {
                            lambdaService.updateAlias(region, appSpec.functionName, appSpec.aliasName,
                                    appSpec.targetVersion, null, Map.of());
                        } else {
                            double weight = pct / 100.0;
                            lambdaService.updateAlias(region, appSpec.functionName, appSpec.aliasName,
                                    appSpec.currentVersion, null, Map.of(appSpec.targetVersion, weight));
                            long waitMs = Math.min(trc.intervalSeconds * 1000L, 2000L);
                            if (waitMs > 0) {
                                Thread.sleep(waitMs);
                            }
                        }
                    }
                }
                default -> {
                    // AllAtOnce: flip immediately
                    lambdaService.updateAlias(region, appSpec.functionName, appSpec.aliasName,
                            appSpec.targetVersion, null, Map.of());
                }
            }
            finishLifecycleEvent(event, "Succeeded");
        } catch (Exception e) {
            finishLifecycleEvent(event, "Failed");
            throw e;
        }
    }

    private boolean invokeHook(String region, Deployment deployment, String hookFunctionName,
                                String lifecycleEventName, Map<String, Object> lambdaTargetMap,
                                AtomicBoolean stopFlag) throws InterruptedException {
        String executionId = UUID.randomUUID().toString();
        CompletableFuture<String> future = new CompletableFuture<>();
        hookFutures.put(executionId, future);

        Map<String, Object> event = addLifecycleEvent(lambdaTargetMap, lifecycleEventName);

        try {
            String payload = "{\"DeploymentId\":\"" + deployment.getDeploymentId()
                    + "\",\"LifecycleEventHookExecutionId\":\"" + executionId + "\"}";

            String failureMessage = null;
            try {
                InvokeResult result = lambdaService.invoke(region, hookFunctionName,
                        payload.getBytes(), InvocationType.RequestResponse);
                if (result.getFunctionError() != null && !future.isDone()) {
                    failureMessage = "Lambda function " + hookFunctionName
                            + " returned a function error: " + result.getFunctionError();
                    future.complete("Failed");
                }
            } catch (Exception e) {
                LOG.warnv(e, "Hook Lambda {0} for lifecycle event {1} could not be invoked: {2}",
                        hookFunctionName, lifecycleEventName, e.getMessage());
                failureMessage = "Lambda function " + hookFunctionName + " could not be invoked: " + e.getMessage();
                if (!future.isDone()) {
                    future.complete("Failed");
                }
            }

            String status = null;
            long deadlineNanos = System.nanoTime() + hookCallbackTimeout.toNanos();
            while (status == null) {
                if (stopFlag.get()) {
                    finishLifecycleEvent(event, "Skipped");
                    return false;
                }
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0) {
                    LOG.warnv("Hook {0} for lifecycle event {1} did not call PutLifecycleEventHookExecutionStatus within {2}",
                            hookFunctionName, lifecycleEventName, hookCallbackTimeout);
                    status = "Failed";
                    failureMessage = "Lambda function " + hookFunctionName
                            + " did not call PutLifecycleEventHookExecutionStatus within "
                            + hookCallbackTimeout.toSeconds() + " seconds";
                    break;
                }
                long sliceNanos = Math.min(remainingNanos, STOP_POLL_INTERVAL.toNanos());
                try {
                    status = future.get(sliceNanos, TimeUnit.NANOSECONDS);
                } catch (TimeoutException e) {
                    continue;
                } catch (ExecutionException e) {
                    throw new IllegalStateException(e);
                }
            }

            if ("Failed".equals(status)) {
                finishLifecycleEvent(event, "Failed", "UnknownError",
                        failureMessage != null ? failureMessage
                                : "Lambda function " + hookFunctionName + " reported that lifecycle event "
                                        + lifecycleEventName + " failed");
            } else {
                finishLifecycleEvent(event, status);
            }
            return "Succeeded".equals(status);
        } finally {
            hookFutures.remove(executionId);
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> addLifecycleEvent(Map<String, Object> lambdaTargetMap, String name) {
        Map<String, Object> event = new ConcurrentHashMap<>();
        event.put("lifecycleEventName", name);
        event.put("startTime", EpochSeconds.fromInstant(clock.instant()));
        event.put("status", "InProgress");
        List<Map<String, Object>> events = (List<Map<String, Object>>) lambdaTargetMap.get("lifecycleEvents");
        if (events != null) {
            events.add(event);
        }
        lambdaTargetMap.put("lastUpdatedAt", EpochSeconds.fromInstant(clock.instant()));
        return event;
    }

    private void finishLifecycleEvent(Map<String, Object> event, String status) {
        event.put("endTime", EpochSeconds.fromInstant(clock.instant()));
        event.put("status", status);
    }

    private void finishLifecycleEvent(Map<String, Object> event, String status,
                                       String diagnosticsErrorCode, String diagnosticsMessage) {
        finishLifecycleEvent(event, status);
        event.put("diagnostics", Map.of("errorCode", diagnosticsErrorCode, "message", diagnosticsMessage));
    }

    private void updateTargetStatus(Map<String, Object> lambdaTargetMap, String status) {
        lambdaTargetMap.put("status", status);
        lambdaTargetMap.put("lastUpdatedAt", EpochSeconds.fromInstant(clock.instant()));
    }

    private void finishStopped(Deployment deployment, Map<String, Object> lambdaTargetMap) {
        updateTargetStatus(lambdaTargetMap, "Skipped");
        deployment.setStatus("Stopped");
        deployment.setCompleteTime(EpochSeconds.fromInstant(clock.instant()));
    }

    private void finishFailed(Deployment deployment, Map<String, Object> lambdaTargetMap,
                               String errorCode, String message) {
        updateTargetStatus(lambdaTargetMap, "Failed");
        deployment.setStatus("Failed");
        deployment.setCompleteTime(EpochSeconds.fromInstant(clock.instant()));
        deployment.setErrorInformation(Map.of("code", errorCode, "message", message != null ? message : ""));
    }

    private String generateDeploymentId() {
        String hex = UUID.randomUUID().toString().replace("-", "").substring(0, 9).toUpperCase();
        return "d-" + hex;
    }

    private int toInt(Object val, int def) {
        if (val instanceof Number n) { return n.intValue(); }
        if (val instanceof String s) { try { return Integer.parseInt(s); } catch (NumberFormatException ignored) {} }
        return def;
    }

    // ---- Tags ----

    public void tagResource(String arn, List<Map<String, String>> tagList) {
        Map<String, String> tagMap = tags.computeIfAbsent(arn, k -> new ConcurrentHashMap<>());
        for (Map<String, String> t : tagList) {
            tagMap.put(t.get("Key"), t.get("Value"));
        }
        tags.put(arn, tagMap); // write back the in-place inner-map mutation
    }

    public void untagResource(String arn, List<String> tagKeys) {
        Map<String, String> tagMap = tags.get(arn);
        if (tagMap != null) {
            tagKeys.forEach(tagMap::remove);
            tags.put(arn, tagMap); // write back the in-place inner-map mutation
        }
    }

    public List<Map<String, String>> listTagsForResource(String arn) {
        Map<String, String> tagMap = tags.getOrDefault(arn, Map.of());
        return tagMap.entrySet().stream()
                .map(e -> Map.of("Key", e.getKey(), "Value", e.getValue()))
                .collect(Collectors.toList());
    }

    public String applicationArn(String region, String name) {
        return AwsArnUtils.Arn.of("codedeploy", region, regionResolver.getAccountId(), "application:" + name).toString();
    }

    public String deploymentGroupArn(String region, String appName, String groupName) {
        return AwsArnUtils.Arn.of("codedeploy", region, regionResolver.getAccountId(), "deploymentgroup:" + appName + "/" + groupName).toString();
    }

    @SuppressWarnings("unchecked")
    private void applyGroupFields(DeploymentGroup group, Map<String, Object> fields) {
        if (fields == null) { return; }
        Object ec2TagFilters = fields.get("ec2TagFilters");
        if (ec2TagFilters instanceof List<?> list) {
            group.setEc2TagFilters((List<Map<String, String>>) list);
        }
        Object onPremTagFilters = fields.get("onPremisesInstanceTagFilters");
        if (onPremTagFilters instanceof List<?> list) {
            group.setOnPremisesInstanceTagFilters((List<Map<String, String>>) list);
        }
        Object asg = fields.get("autoScalingGroups");
        if (asg instanceof List<?> list) {
            // A request names the groups; a read answers each as an AutoScalingGroup object.
            group.setAutoScalingGroups(list.stream()
                    .map(entry -> entry instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.<String, Object>of("name", String.valueOf(entry)))
                    .toList());
        }
        setMapField(group, fields, "deploymentStyle", DeploymentGroup::setDeploymentStyle);
        setMapField(group, fields, "blueGreenDeploymentConfiguration", DeploymentGroup::setBlueGreenDeploymentConfiguration);
        setMapField(group, fields, "loadBalancerInfo", DeploymentGroup::setLoadBalancerInfo);
        setMapField(group, fields, "ec2TagSet", DeploymentGroup::setEc2TagSet);
        setMapField(group, fields, "onPremisesTagSet", DeploymentGroup::setOnPremisesTagSet);
        setMapField(group, fields, "alarmConfiguration", DeploymentGroup::setAlarmConfiguration);
        setMapField(group, fields, "autoRollbackConfiguration", DeploymentGroup::setAutoRollbackConfiguration);
        Object triggerConfigs = fields.get("triggerConfigurations");
        if (triggerConfigs instanceof List<?> list) {
            group.setTriggerConfigurations((List<Map<String, Object>>) list);
        }
        Object ecsServices = fields.get("ecsServices");
        if (ecsServices instanceof List<?> list) {
            group.setEcsServices((List<Map<String, Object>>) list);
        }
        if (fields.containsKey("computePlatform")) {
            group.setComputePlatform((String) fields.get("computePlatform"));
        }
        if (fields.containsKey("outdatedInstancesStrategy")) {
            group.setOutdatedInstancesStrategy((String) fields.get("outdatedInstancesStrategy"));
        }
        if (fields.containsKey("terminationHookEnabled")) {
            group.setTerminationHookEnabled((Boolean) fields.get("terminationHookEnabled"));
        }
    }

    @SuppressWarnings("unchecked")
    private void setMapField(DeploymentGroup group, Map<String, Object> fields, String key,
                              java.util.function.BiConsumer<DeploymentGroup, Map<String, Object>> setter) {
        Object val = fields.get(key);
        if (val instanceof Map<?, ?> m) {
            setter.accept(group, (Map<String, Object>) m);
        }
    }
}
