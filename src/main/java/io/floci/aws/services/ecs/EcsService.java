package io.floci.aws.services.ecs;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Base64Url;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.core.common.dns.DnsClientVpcSource.ClientVpc;
import io.floci.aws.core.resource.ExplorerResource;
import io.floci.aws.core.resource.ResourceProvider;
import io.floci.aws.core.resource.SupportedResourceType;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.cloudwatch.metrics.model.MetricAlarm;
import io.floci.aws.services.cloudwatch.metrics.model.MetricDatum;
import io.floci.aws.services.ecs.container.EcsContainerManager;
import io.floci.aws.services.ecs.container.EcsLinuxParameters;
import io.floci.aws.services.ecs.container.EcsTaskHandle;
import io.floci.aws.services.ecs.container.EcsTaskLaunchException;
import io.floci.aws.services.ecs.exec.EcsExecSessionRegistry;
import io.floci.aws.services.ecs.exec.ExecSession;
import io.floci.aws.services.ecs.model.Attribute;
import io.floci.aws.services.ecs.model.AwsVpcConfiguration;
import io.floci.aws.services.ecs.model.CapacityProvider;
import io.floci.aws.services.ecs.model.CapacityProviderStrategyItem;
import io.floci.aws.services.ecs.model.ClusterSetting;
import io.floci.aws.services.ecs.model.Container;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.ContainerDependency;
import io.floci.aws.services.ecs.model.ContainerImage;
import io.floci.aws.services.ecs.model.ContainerInstance;
import io.floci.aws.services.ecs.model.ContainerOverride;
import io.floci.aws.services.ecs.model.CreateClusterRequest;
import io.floci.aws.services.ecs.model.CreateServiceRequest;
import io.floci.aws.services.ecs.model.CreateTaskSetRequest;
import io.floci.aws.services.ecs.model.Deployment;
import io.floci.aws.services.ecs.model.EcsCluster;
import io.floci.aws.services.ecs.model.EcsLoadBalancer;
import io.floci.aws.services.ecs.model.EcsServiceModel;
import io.floci.aws.services.ecs.model.EcsTask;
import io.floci.aws.services.ecs.model.EcsTaskAddress;
import io.floci.aws.services.ecs.model.EphemeralStorage;
import io.floci.aws.services.ecs.model.Failure;
import io.floci.aws.services.ecs.model.FirelensConfiguration;
import io.floci.aws.services.ecs.model.HealthCheck;
import io.floci.aws.services.ecs.model.KeyValuePair;
import io.floci.aws.services.ecs.model.LaunchType;
import io.floci.aws.services.ecs.model.ListTasksRequest;
import io.floci.aws.services.ecs.model.ManagedAgent;
import io.floci.aws.services.ecs.model.NetworkBinding;
import io.floci.aws.services.ecs.model.NetworkConfiguration;
import io.floci.aws.services.ecs.model.NetworkMode;
import io.floci.aws.services.ecs.model.ProtectedTask;
import io.floci.aws.services.ecs.model.RegisterContainerInstanceRequest;
import io.floci.aws.services.ecs.model.RegisterTaskDefinitionRequest;
import io.floci.aws.services.ecs.model.RunTaskRequest;
import io.floci.aws.services.ecs.model.RuntimePlatform;
import io.floci.aws.services.ecs.model.ServiceConnectAlias;
import io.floci.aws.services.ecs.model.ServiceConnectServiceResource;
import io.floci.aws.services.ecs.model.ServiceDeployment;
import io.floci.aws.services.ecs.model.ServiceEvent;
import io.floci.aws.services.ecs.model.ServiceRevision;
import io.floci.aws.services.ecs.model.TaskDefinition;
import io.floci.aws.services.ecs.model.TaskNetworkInterface;
import io.floci.aws.services.ecs.model.TaskOverride;
import io.floci.aws.services.ecs.model.TaskSet;
import io.floci.aws.services.ecs.model.TaskStatus;
import io.floci.aws.services.ecs.model.UpdateServiceRequest;
import io.floci.aws.services.ecs.model.Volume;
import io.floci.aws.services.iam.PassedRoleLookup;
import io.floci.aws.services.ssmmessages.DataChannelRouter;
import io.floci.core.docker.ContainerTeardown;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.StorageBackedMap;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.UriBuilder;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.LongPredicate;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.core.storage.AccountAwareStorageBackend.readInAccount;
import static io.floci.aws.services.ecs.EcsServiceDiscoveryRegistrar.serviceConnectResourcesOf;

@ApplicationScoped
public class EcsService implements ContainerTeardown, ResourceProvider, Resettable, PassedRoleLookup,
        StoredResourceArns {

    private static final Logger LOG = Logger.getLogger(EcsService.class);
    private static final ObjectMapper IDENTITY_DOCUMENT_JSON = JacksonConfig.jsonMapper();
    private static final String DEFAULT_CLUSTER = "default";

    private final RegionResolver regionResolver;
    private final EcsContainerManager containerManager;
    private final EcsLoadBalancerRegistrar lbRegistrar;
    private final StorageFactory storageFactory;
    private final EcsEventPublisher eventPublisher;
    private final EcsExecSessionRegistry execSessions;
    // Null for a service assembled without CDI, which then registers nothing in Cloud Map:
    // what every such caller already expects.
    private final EcsServiceDiscoveryRegistrar discoveryRegistrar;
    private final CloudWatchMetricsService cloudWatchMetricsService;
    private final Clock clock;
    private final boolean dockerMode;
    private final boolean publishAwsvpcPortsToHost;
    private final boolean dynamicAwsvpcHostPorts;
    private final boolean sweepLeftoverContainers;
    private final String baseUrl;
    // Replaced by afterReset() after a state reset, whose container teardown shuts this scheduler down.
    private volatile ScheduledExecutorService reconciler = newReconciler();
    /**
     * Docker stops the task stopper runs at once. Each holds its thread for the containers' whole
     * {@code stopTimeout}, up to two minutes a container, so this bounds that work without making
     * unrelated services take turns behind one slow task.
     */
    private static final int TASK_STOP_CONCURRENCY = 8;
    /** How long a container teardown waits for the launches it interrupted to land their tasks. */
    private static final long LAUNCHER_SHUTDOWN_SECONDS = 30;
    private static final long RECONCILER_SHUTDOWN_SECONDS = 2;
    // Runs the service scheduler's Docker stops (see stopInBackground). A container teardown drains
    // and shuts it down, and afterReset() replaces it, as with the reconciler.
    private volatile ExecutorService taskStopper;
    // Runs RunTask's and StartTask's launches after the call has answered. A container teardown
    // interrupts and shuts it down, and afterReset() replaces it, as with the task stopper.
    private volatile ExecutorService taskLauncher;
    private final Object reconcilerLock = new Object();
    private final ReentrantLock reconciliationPassLock = new ReentrantLock();
    // False until a previous run's task containers are confirmed gone; no task starts before.
    private volatile boolean leftoverContainersRemoved = true;
    private volatile boolean leftoverTaskVolumesRemoved;
    private volatile boolean leftoverContainersBlockReported;

    // region::clusterName → EcsCluster
    private Map<String, EcsCluster> clusters = new ConcurrentHashMap<>();
    private AccountAwareStorageBackend<EcsCluster> clustersStore;
    // region::family:revision → TaskDefinition (entries persisted before regions were keyed: family:revision)
    private Map<String, TaskDefinition> taskDefinitions = new ConcurrentHashMap<>();
    private AccountAwareStorageBackend<TaskDefinition> taskDefinitionsStore;
    // region::family → latest revision number
    private Map<String, Integer> latestRevisions = new ConcurrentHashMap<>();
    // taskArn → EcsTask
    private final Map<String, EcsTask> tasks = new ConcurrentHashMap<>();
    // Serializes placing a task and taking its instance's capacity for it.
    private final Object placementLock = new Object();
    // Instances whose capacity an in-flight launch has taken before its task is in tasks.
    private final List<TaskReservation> taskReservations = new ArrayList<>();
    // taskArn → EcsTaskHandle (running containers or pending resource cleanup)
    private final Map<String, EcsTaskHandle> taskHandles = new ConcurrentHashMap<>();
    // taskArn → the Docker stop the task stopper is running for that task, until the stop has landed.
    private final Map<String, CompletableFuture<Void>> taskStops = new ConcurrentHashMap<>();
    private final Set<String> shutdownCleanupTasks = ConcurrentHashMap.newKeySet();
    // region::clusterName/serviceName → EcsServiceModel
    private Map<String, EcsServiceModel> services = new ConcurrentHashMap<>();
    private AccountAwareStorageBackend<EcsServiceModel> servicesStore;

    public static final String DEFAULT_SCHEDULING_STRATEGY = "REPLICA";
    public static final String SCHEDULING_DAEMON = "DAEMON";
    public static final String DEFAULT_DEPLOYMENT_CONTROLLER = "ECS";
    /** CreateService defaults availabilityZoneRebalancing to ENABLED when omitted. */
    public static final String DEFAULT_AZ_REBALANCING_ON_CREATE = "ENABLED";
    /** A service that never had a value (persisted before the field existed) reads as DISABLED. */
    public static final String DEFAULT_AZ_REBALANCING_UNSET = "DISABLED";
    /** The Fargate platform version {@code LATEST} resolves to. */
    public static final String DEFAULT_PLATFORM_VERSION = "1.4.0";
    public static final String PLATFORM_VERSION_LATEST = "LATEST";
    /** The platform family a Linux task reports, as DescribeTasks answers it. */
    public static final String DEFAULT_PLATFORM_FAMILY = "Linux";
    public static final String CONNECTIVITY_CONNECTED = "CONNECTED";
    public static final String HEALTH_STATUS_UNKNOWN = "UNKNOWN";
    public static final String HEALTH_STATUS_HEALTHY = "HEALTHY";
    public static final String HEALTH_STATUS_UNHEALTHY = "UNHEALTHY";
    public static final String STOP_CODE_TASK_FAILED_TO_START = "TaskFailedToStart";
    public static final String STOP_CODE_ESSENTIAL_CONTAINER_EXITED = "EssentialContainerExited";
    public static final String STOP_CODE_USER_INITIATED = "UserInitiated";
    public static final String STOP_CODE_SERVICE_SCHEDULER_INITIATED = "ServiceSchedulerInitiated";
    public static final String PROPAGATE_TAGS_SERVICE = "SERVICE";
    public static final String PROPAGATE_TAGS_TASK_DEFINITION = "TASK_DEFINITION";
    public static final String PROPAGATE_TAGS_NONE = "NONE";
    /** The most tags ECS lets a resource carry, the limit a request's own tag list is held to as well. */
    static final int MAX_TAGS_PER_RESOURCE = 50;
    /** A service deployment whose target revision's tasks are not all up yet. */
    public static final String DEPLOYMENT_STATUS_IN_PROGRESS = "IN_PROGRESS";
    /** A service deployment whose target revision is running at its requested task count. */
    public static final String DEPLOYMENT_STATUS_SUCCESSFUL = "SUCCESSFUL";
    public static final String DEPLOYMENT_STATUS_STOP_REQUESTED = "STOP_REQUESTED";
    /** A service deployment that ended without completing. */
    public static final String DEPLOYMENT_STATUS_STOPPED = "STOPPED";
    public static final String DEPLOYMENT_STATUS_ROLLBACK_IN_PROGRESS = "ROLLBACK_IN_PROGRESS";
    public static final String DEPLOYMENT_STATUS_ROLLBACK_SUCCESSFUL = "ROLLBACK_SUCCESSFUL";
    public static final String DEPLOYMENT_STATUS_ROLLBACK_FAILED = "ROLLBACK_FAILED";
    /** Why a deployment the circuit breaker ended stopped, and why its rollout FAILED. */
    public static final String CIRCUIT_BREAKER_REASON = "The deployment circuit breaker detected a failure.";
    public static final String ALARM_FAILURE_REASON = "A deployment alarm entered the ALARM state.";
    /** RunTask places at most ten tasks in one call, and StartTask at most ten instances. */
    public static final int MAX_TASKS_PER_RUN = 10;
    /** A listing returns at most a hundred ARNs per page. */
    private static final int MAX_LIST_RESULTS = 100;
    /** How long a CloudFormation-provisioned service may take to reach a steady state. */
    private static final Duration SERVICE_STABLE_TIMEOUT = Duration.ofMinutes(5);
    private static final long SERVICE_STABLE_POLL_MILLIS = 50;
    /**
     * Reconcile passes a steady-state wait runs at once instead of waiting for ticks. A pass
     * reports the running count it found before it acted, so a deployment that both starts tasks
     * and drains the previous deployment's reads as settled after the third.
     */
    private static final int SERVICE_STABLE_PASSES = 3;
    /** ListServices answers with ten ARNs per page when the request names no maxResults. */
    private static final int DEFAULT_SERVICE_PAGE_SIZE = 10;
    public static final String STATUS_ACTIVE = "ACTIVE";
    public static final String STATUS_INACTIVE = "INACTIVE";
    public static final String STATUS_DELETE_IN_PROGRESS = "DELETE_IN_PROGRESS";
    private static final String ATTACHMENT_STATUS_PRECREATED = "PRECREATED";
    private static final String ATTACHMENT_STATUS_ATTACHED = "ATTACHED";
    /** The attribute every task carries, naming the architecture it actually runs on. */
    private static final String CPU_ARCHITECTURE_ATTRIBUTE = "ecs.cpu-architecture";
    /** The Docker remote API version every task definition needs, per the RegisterTaskDefinition sample. */
    private static final String BASE_AGENT_CAPABILITY = "com.amazonaws.ecs.capability.docker-remote-api.1.18";
    private static final String TASK_ENI_CAPABILITY = "ecs.capability.task-eni";
    private static final String TASK_IAM_ROLE_CAPABILITY = "com.amazonaws.ecs.capability.task-iam-role";
    private static final String TASK_IAM_ROLE_NETWORK_HOST_CAPABILITY =
            "com.amazonaws.ecs.capability.task-iam-role-network-host";
    private static final String ECR_AUTH_CAPABILITY = "com.amazonaws.ecs.capability.ecr-auth";
    private static final String PRIVILEGED_CONTAINER_CAPABILITY =
            "com.amazonaws.ecs.capability.privileged-container";
    private static final String LOGGING_DRIVER_CAPABILITY_PREFIX = "com.amazonaws.ecs.capability.logging-driver.";
    /** The capabilities an agent reports at registration, so a registered stand-in can host any task Floci derives. */
    private static final List<String> AGENT_CAPABILITIES = List.of(
            BASE_AGENT_CAPABILITY,
            TASK_ENI_CAPABILITY,
            TASK_IAM_ROLE_CAPABILITY,
            TASK_IAM_ROLE_NETWORK_HOST_CAPABILITY,
            ECR_AUTH_CAPABILITY,
            PRIVILEGED_CONTAINER_CAPABILITY,
            LOGGING_DRIVER_CAPABILITY_PREFIX + "json-file",
            LOGGING_DRIVER_CAPABILITY_PREFIX + "syslog",
            LOGGING_DRIVER_CAPABILITY_PREFIX + "journald",
            LOGGING_DRIVER_CAPABILITY_PREFIX + "none",
            LOGGING_DRIVER_CAPABILITY_PREFIX + "fluentd",
            LOGGING_DRIVER_CAPABILITY_PREFIX + "gelf",
            LOGGING_DRIVER_CAPABILITY_PREFIX + "awslogs",
            LOGGING_DRIVER_CAPABILITY_PREFIX + "awsfirelens");
    private static final String FAILURE_REASON_CPU = "RESOURCE:CPU";
    private static final String FAILURE_REASON_MEMORY = "RESOURCE:MEMORY";
    private static final String FAILURE_REASON_ATTRIBUTE = "ATTRIBUTE";
    private static final String FAILURE_REASON_AGENT = "AGENT";
    private static final String FAILURE_REASON_INACTIVE = "INACTIVE";
    private static final String FAILURE_REASON_MISSING = "MISSING";
    /** The two built-in capacity providers, which place Fargate tasks rather than EC2 ones. */
    private static final Set<String> FARGATE_CAPACITY_PROVIDERS = Set.of("FARGATE", "FARGATE_SPOT");
    private static final Set<String> RUNNING_TASK_STATUSES = Set.of("RUNNING");
    /** ECS counts a task as pending from RunTask until it runs, through PROVISIONING and PENDING. */
    private static final Set<String> PENDING_TASK_STATUSES = Set.of("PROVISIONING", "PENDING");
    /** The bounds the ECS model puts on a capacity provider strategy and on its entries. */
    private static final int MAX_CAPACITY_PROVIDERS_PER_STRATEGY = 20;
    private static final int MAX_CAPACITY_PROVIDER_WEIGHT = 1000;
    private static final int MAX_CAPACITY_PROVIDER_BASE = 100_000;
    // region::clusterArn/instanceArn → ContainerInstance
    private final Map<String, ContainerInstance> containerInstances = new ConcurrentHashMap<>();
    private EcsCapacityProviderStore capacityProviders;
    // taskSetArn → TaskSet
    private final Map<String, TaskSet> taskSets = new ConcurrentHashMap<>();
    // Serializes create/update/delete of one service key (region, cluster, name). A fixed set of
    // stripes, never cleared, so unknown or failed names retain nothing and a state reset cannot
    // hand a same-key call a different lock than one still held by an in-flight call.
    // ponytail: distinct services sharing a stripe serialize too; widen if contention shows.
    private static final int SERVICE_LOCK_STRIPES = 64;
    private final Object[] serviceLocks = newServiceLocks();
    // serviceDeploymentArn → ServiceDeployment
    private final Map<String, ServiceDeployment> serviceDeployments = new ConcurrentHashMap<>();
    // serviceRevisionArn → ServiceRevision
    private final Map<String, ServiceRevision> serviceRevisions = new ConcurrentHashMap<>();
    // accountId::serviceKey → the Container Insights sample last written for that service
    private final Map<String, InsightsSample> publishedInsights = new ConcurrentHashMap<>();
    // targetArn → List<Attribute>
    private Map<String, List<Attribute>> attributes = new ConcurrentHashMap<>();
    // region::principalArn::name → value. The root principal's row doubles as the account default,
    // which is how AWS describes it: "the account settings for the root user or the default setting".
    // A row stored before the key carried the region (principalArn::name) is the default region's.
    private Map<String, String> accountSettings = new ConcurrentHashMap<>();
    // deploymentIds for which SERVICE_DEPLOYMENT_IN_PROGRESS has already been emitted this process.
    private final Set<String> inProgressEmitted = ConcurrentHashMap.newKeySet();
    // serviceArn → why the reconciler's last attempt to launch one of its tasks failed, and for which
    // deployment. Memory-only.
    private final Map<String, LaunchFailure> launchFailures = new ConcurrentHashMap<>();

    @Inject
    public EcsService(RegionResolver regionResolver, EcsContainerManager containerManager,
                      EmulatorConfig config, EcsLoadBalancerRegistrar lbRegistrar,
                      StorageFactory storageFactory, EcsEventPublisher eventPublisher,
                      EcsExecSessionRegistry execSessions,
                      EcsServiceDiscoveryRegistrar discoveryRegistrar,
                      CloudWatchMetricsService cloudWatchMetricsService) {
        this(regionResolver, containerManager, config, lbRegistrar, storageFactory, eventPublisher,
                execSessions, discoveryRegistrar, cloudWatchMetricsService, Clock.systemUTC());
    }

    /** With the clock for Container Insights samples, task protection deadlines and target drains. */
    EcsService(RegionResolver regionResolver, EcsContainerManager containerManager,
               EmulatorConfig config, EcsLoadBalancerRegistrar lbRegistrar,
               StorageFactory storageFactory, EcsEventPublisher eventPublisher,
               EcsExecSessionRegistry execSessions,
               EcsServiceDiscoveryRegistrar discoveryRegistrar,
               CloudWatchMetricsService cloudWatchMetricsService, Clock clock) {
        this(regionResolver, containerManager, config, lbRegistrar, storageFactory, eventPublisher,
                execSessions, discoveryRegistrar, cloudWatchMetricsService, clock, newTaskLauncher(), newTaskStopper());
    }

    /** With explicit task executors for deterministic lifecycle tests. */
    EcsService(RegionResolver regionResolver, EcsContainerManager containerManager,
               EmulatorConfig config, EcsLoadBalancerRegistrar lbRegistrar,
               StorageFactory storageFactory, EcsEventPublisher eventPublisher,
               EcsExecSessionRegistry execSessions,
               EcsServiceDiscoveryRegistrar discoveryRegistrar,
               CloudWatchMetricsService cloudWatchMetricsService, Clock clock,
               ExecutorService taskLauncher, ExecutorService taskStopper) {
        this.regionResolver = regionResolver;
        this.capacityProviders = new EcsCapacityProviderStore(regionResolver, null);
        this.containerManager = containerManager;
        this.dockerMode = !config.services().ecs().mock();
        this.publishAwsvpcPortsToHost = config.services().ecs().publishAwsvpcPortsToHost();
        this.dynamicAwsvpcHostPorts = config.services().ecs().dynamicAwsvpcHostPorts();
        this.sweepLeftoverContainers = dockerMode && config.services().ecs().reconcileContainersOnStartup();
        this.leftoverTaskVolumesRemoved = !sweepLeftoverContainers;
        this.baseUrl = config.effectiveBaseUrl();
        this.lbRegistrar = lbRegistrar;
        this.storageFactory = storageFactory;
        this.eventPublisher = eventPublisher;
        this.execSessions = execSessions;
        this.discoveryRegistrar = discoveryRegistrar;
        this.cloudWatchMetricsService = cloudWatchMetricsService;
        this.clock = clock;
        this.taskLauncher = taskLauncher;
        this.taskStopper = taskStopper;
    }

    public EcsService(RegionResolver regionResolver, EcsContainerManager containerManager,
                      EmulatorConfig config, EcsLoadBalancerRegistrar lbRegistrar,
                      StorageFactory storageFactory, EcsEventPublisher eventPublisher,
                      EcsExecSessionRegistry execSessions,
                      EcsServiceDiscoveryRegistrar discoveryRegistrar) {
        this(regionResolver, containerManager, config, lbRegistrar, storageFactory, eventPublisher,
                execSessions, discoveryRegistrar, null);
    }

    /** With an exec session registry of its own, for callers that assemble the service without CDI. */
    public EcsService(RegionResolver regionResolver, EcsContainerManager containerManager,
                      EmulatorConfig config, EcsLoadBalancerRegistrar lbRegistrar,
                      StorageFactory storageFactory, EcsEventPublisher eventPublisher) {
        this(regionResolver, containerManager, config, lbRegistrar, storageFactory, eventPublisher,
                new EcsExecSessionRegistry(), null, null);
    }

    @PostConstruct
    void init() {
        initializeStorage();
        releasePreviousRunLeftovers();
        scheduleReconciliation(reconciler);
    }

    /**
     * Clears what the tasks of a previous run left behind, before the scheduler starts their
     * replacements. Task state is memory-only, so a restarted Floci knows no task, yet a run that
     * ended without a graceful shutdown leaves its task containers serving, and even a graceful one
     * leaves their load balancer targets and Cloud Map instances registered. Left alone, each
     * service would serve from its replacements and a task nothing manages, and a dead task's
     * target would follow its address to whichever container Docker hands it to next. Only what
     * the registrars recorded registering is released, never a target or instance registered by
     * hand. A container Docker would not remove is retried by {@link #leftoverContainersCleared()}
     * before each task launch, and no task starts until it is gone. With
     * {@code reconcile-containers-on-startup} off, containers are left alone and tasks start at once.
     */
    void releasePreviousRunLeftovers() {
        if (sweepLeftoverContainers) {
            leftoverContainersRemoved = containerManager.removeLeftoverContainers();
            retryPreviousRunTaskVolumes();
        }
        if (lbRegistrar != null) {
            lbRegistrar.releaseRecordedTargets();
        }
        if (discoveryRegistrar != null) {
            discoveryRegistrar.releaseRecordedInstances();
        }
    }

    private void scheduleReconciliation(ScheduledExecutorService scheduler) {
        scheduler.scheduleAtFixedRate(this::reconcile, 5, 5, TimeUnit.SECONDS);
    }

    private static ScheduledExecutorService newReconciler() {
        return Executors.newSingleThreadScheduledExecutor(
                r -> { Thread t = new Thread(r, "ecs-reconciler"); t.setDaemon(true); return t; });
    }

    /**
     * Its threads exist only while there is something to stop. The queue is unbounded, but
     * {@link #taskStops} admits one stop per task, so it never holds more stops than there are tasks.
     */
    private static ExecutorService newTaskStopper() {
        AtomicInteger threads = new AtomicInteger();
        ThreadPoolExecutor stopper = new ThreadPoolExecutor(TASK_STOP_CONCURRENCY, TASK_STOP_CONCURRENCY,
                30, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), r -> {
                    Thread t = new Thread(r, "ecs-task-stopper-" + threads.incrementAndGet());
                    t.setDaemon(true);
                    return t;
                });
        stopper.allowCoreThreadTimeOut(true);
        return stopper;
    }

    private static ExecutorService newTaskLauncher() {
        return Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("ecs-task-launcher-", 0).factory());
    }

    void initializeStorage() {
        if (storageFactory == null) {
            return; // keeps non-CDI unit tests working
        }
        this.clustersStore = storageFactory.create("ecs", "ecs-clusters.json",
                new TypeReference<Map<String, EcsCluster>>() {});
        this.clusters = new StorageBackedMap<>(this.clustersStore);
        this.taskDefinitionsStore = storageFactory.create("ecs", "ecs-task-definitions.json",
                new TypeReference<Map<String, TaskDefinition>>() {});
        this.taskDefinitions = new StorageBackedMap<>(this.taskDefinitionsStore);
        this.latestRevisions = storageBacked("ecs-latest-revisions.json",
                new TypeReference<Map<String, Integer>>() {});
        this.servicesStore = storageFactory.create("ecs", "ecs-services.json",
                new TypeReference<Map<String, EcsServiceModel>>() {});
        this.services = new StorageBackedMap<>(this.servicesStore);
        this.capacityProviders = new EcsCapacityProviderStore(regionResolver, storageFactory.create(
                "ecs", "ecs-capacity-providers.json", new TypeReference<Map<String, CapacityProvider>>() {}));
        this.attributes = storageBacked("ecs-attributes.json",
                new TypeReference<Map<String, List<Attribute>>>() {});
        this.accountSettings = storageBacked("ecs-account-settings.json",
                new TypeReference<Map<String, String>>() {});
    }

    private <V> Map<String, V> storageBacked(String fileName, TypeReference<Map<String, V>> typeReference) {
        return new StorageBackedMap<>(storageFactory.create("ecs", fileName, typeReference));
    }

    /**
     * Re-persists a durable entity whose fields were mutated in place. {@link StorageBackedMap}
     * only flags the backend dirty on {@code put}/{@code remove}, so an in-place mutation of a
     * value obtained via {@code get}/{@code values()} must be written back to be captured by the
     * periodic flush. The entry is located by ARN so callers don't need to recompute its key.
     */
    private static <V> void persistByArn(Map<String, V> map, V value, Function<V, String> arnFn) {
        String arn = arnFn.apply(value);
        if (arn == null) {
            return;
        }
        for (Map.Entry<String, V> entry : map.entrySet()) {
            if (arn.equals(arnFn.apply(entry.getValue()))) {
                map.put(entry.getKey(), value);
                return;
            }
        }
    }

    private void persistCluster(String region, EcsCluster cluster) {
        if (cluster != null) {
            clusters.put(clusterKey(region, cluster.getClusterName()), cluster);
        }
    }

    @PreDestroy
    void shutdown() {
        stopManagedContainers();
    }

    /** Stops task producers before any owner retires shared credentials or networking. */
    @Override
    public void beginTeardown() {
        reconciler.shutdownNow();
        try {
            if (reconciliationPassLock.tryLock(RECONCILER_SHUTDOWN_SECONDS, TimeUnit.SECONDS)) {
                reconciliationPassLock.unlock();
            } else {
                LOG.warnv("ECS reconciliation still running after {0} seconds of teardown; "
                        + "shared resources will retire before the pass finishes", RECONCILER_SHUTDOWN_SECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        // An interrupted launch fails into its own catch block, which lands the task STOPPED and
        // keeps a partial launch's handle, so the sweep below claims what it started.
        ExecutorService launcher = taskLauncher;
        launcher.shutdownNow();
        try {
            if (!launcher.awaitTermination(LAUNCHER_SHUTDOWN_SECONDS, TimeUnit.SECONDS)) {
                LOG.warnv("ECS task launches still running after {0} seconds of teardown", LAUNCHER_SHUTDOWN_SECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Stops the Docker containers of all still-running tasks on emulator shutdown and on a
     * state reset. Task state is transient (memory-only), so without this the containers
     * outlive the process as orphans. The reconciler is shut down first, and any in-flight
     * tick given a bounded wait, so cooperative passes land before this teardown and the final
     * storage flush. A reset brings it back in {@link #afterReset()}. The task launcher is then
     * interrupted and its launches awaited, so each lands its task before the sweep below. The
     * stops the task stopper already has are let finish, since each owns its task's handle until
     * it lands. The remaining handles are claimed atomically to avoid racing an explicit StopTask.
     */
    @Override
    public void stopManagedContainers() {
        beginTeardown();
        drainTaskStopper();
        for (String taskArn : new ArrayList<>(taskHandles.keySet())) {
            if (taskStops.containsKey(taskArn)) {
                // Only after an interrupted drain: stopping its containers beside that stop would race it.
                LOG.warnv("Leaving ECS task {0} to the stop still running for it", taskArn);
                continue;
            }
            EcsTaskHandle claimed = taskHandles.remove(taskArn);
            if (claimed == null) {
                continue;
            }
            try {
                containerManager.stopTask(claimed);
                for (int attempt = 0; attempt < 2 && claimed.hasTaskVolumes(); attempt++) {
                    containerManager.cleanupStoppedTask(claimed);
                }
            } catch (Exception e) {
                LOG.warnv("Failed to stop ECS task {0} on shutdown: {1}", taskArn, e.getMessage());
            } finally {
                if (claimed.hasTaskVolumes()) {
                    taskHandles.put(taskArn, claimed);
                    shutdownCleanupTasks.add(taskArn);
                }
            }
        }
        // Task state is memory-only, so an ENI left behind here would outlive every task that
        // could claim it and reload from EC2's store as an orphan on the next start.
        for (EcsTask task : tasks.values()) {
            try {
                containerManager.releaseTaskNetwork(task, taskRegion(task));
            } catch (Exception e) {
                LOG.warnv("Failed to release the ENI of ECS task {0} on shutdown: {1}",
                        task.getTaskArn(), e.getMessage());
            }
        }
    }

    /**
     * Lets every stop handed to the task stopper finish, queued ones included, and land its task
     * as usual, rather than stopping the same containers again beside it. The stopper takes no new
     * stop until {@link #afterReset()} replaces it. The wait is no longer than stopping those tasks
     * here would have taken: each stop is bounded by its containers' stop timeouts and Docker's API
     * timeout, and they run side by side.
     */
    private void drainTaskStopper() {
        ExecutorService current = taskStopper;
        current.shutdown();
        try {
            current.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void clear() {
        // The stores hold the ECS state and afterReset() restarts the reconciler. The reset also
        // wipes CloudWatch, so the Container Insights samples it held must be written again.
        launchFailures.clear();
        taskReservations.clear();
        publishedInsights.clear();
        taskSets.clear();
        serviceDeployments.clear();
        serviceRevisions.clear();
    }

    /**
     * Runs at the end of every state reset, never on shutdown. The reset's teardown stopped the
     * reconciler, the task launcher and the task stopper, so without new ones no service would be
     * reconciled again, nor any task launched or stopped, until the emulator restarted. This hook
     * rather than {@code clear()} because the controller runs it even when the storage wipe or
     * another service's {@code clear()} threw, and a failed reset must not leave ECS without a
     * reconciler for good. The stopper comes back first, so the new reconciler's first tick has one.
     */
    @Override
    public void afterReset() {
        capacityProviders.clearIndex();
        synchronized (reconcilerLock) {
            if (taskLauncher.isShutdown()) {
                taskLauncher = newTaskLauncher();
            }
            if (taskStopper.isShutdown()) {
                taskStopper = newTaskStopper();
            }
            if (reconciler.isShutdown()) {
                ScheduledExecutorService replacement = newReconciler();
                scheduleReconciliation(replacement);
                reconciler = replacement;
            }
        }
    }

    /**
     * Brings persisted services back to their desired count after a restart. Invoked from
     * {@link EcsStartupHook} once storage is loaded. The bean is created lazily, so without this
     * call neither the ECS stores nor the reconciler start until the first ECS request, and every
     * persisted service stays without tasks until then. Creating the bean loads the stores and
     * schedules the reconciler; this reports what that reconciler picks up.
     */
    public void restorePersistedRuntime() {
        int persistedServices = servicesStore == null
                ? services.size()
                : servicesStore.scanAllAccountEntries(key -> true).size();
        if (persistedServices > 0) {
            LOG.infov("Reconciling {0} persisted ECS service(s)", persistedServices);
        }
    }

    boolean isReconcilerShutdown() {
        return reconciler.isShutdown();
    }

    // ── Steady state ─────────────────────────────────────────────────────────

    /**
     * Waits until a service reaches a steady state, which is what CloudFormation waits for before
     * it reports an {@code AWS::ECS::Service} CREATE_COMPLETE or UPDATE_COMPLETE. CloudFormation
     * reads it off {@code DescribeServices}, so the service must report {@code runningCount}
     * equal to {@code desiredCount}, its current deployment must run that many tasks, and no task
     * of an earlier deployment may still be running. A {@code desiredCount} of 0 with nothing
     * running is stable at once.
     *
     * <p>Rather than sit idle until the next tick, the wait runs reconcile passes at once on the
     * reconciler's own single thread, so a pass never overlaps a scheduled tick.
     *
     * @throws AwsException when the reconciler could not launch a task for the service, when a task
     *         launched for it during the wait failed to start, or when the service does not stabilize
     *         within the timeout
     */
    public void awaitServiceStable(EcsServiceModel svc) {
        awaitServiceStable(svc, SERVICE_STABLE_TIMEOUT);
    }

    void awaitServiceStable(EcsServiceModel svc, Duration timeout) {
        String serviceArn = svc.getServiceArn();
        recordLaunchFailure(svc, null, null);
        Instant waitStarted = Instant.now();
        long deadline = System.nanoTime() + timeout.toNanos();
        Future<?> pass = null;
        int passes = 0;
        while (true) {
            // Checked before the service is read, so a finished pass's writes are visible to the read.
            boolean passRunning = pass != null && !pass.isDone();
            EcsServiceModel current = serviceByArn(serviceArn);
            if (current == null || !STATUS_ACTIVE.equals(current.getStatus())) {
                throw notStabilized(serviceArn, " The service is no longer ACTIVE.");
            }
            if (!passRunning) {
                failIfTasksCannotStart(current, waitStarted);
            }
            if (isSteady(current)) {
                return;
            }
            if (!passRunning && passes < SERVICE_STABLE_PASSES) {
                pass = reconcileNow();
                passes++;
            }
            if (System.nanoTime() - deadline >= 0) {
                throw notStabilized(serviceArn, "");
            }
            try {
                Thread.sleep(SERVICE_STABLE_POLL_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AwsException("InternalError", "Interrupted while waiting for ECS service "
                        + serviceArn + " to stabilize", 500);
            }
        }
    }

    /**
     * Runs one reconcile pass now on the reconciler's single thread. Null when the reconciler is
     * shut down, which only happens on shutdown and for the length of a state reset.
     */
    private Future<?> reconcileNow() {
        try {
            return reconciler.submit(this::reconcile);
        } catch (RejectedExecutionException e) {
            LOG.debugv("ECS reconciler is shut down, waiting for the next scheduled tick: {0}", e.getMessage());
            return null;
        }
    }

    private boolean isSteady(EcsServiceModel svc) {
        if (svc.getRunningCount() != svc.getDesiredCount()) {
            return false;
        }
        EcsCluster cluster = resolveClusterByArn(svc.getClusterArn());
        if (cluster == null) {
            return svc.getDesiredCount() == 0;
        }
        String currentDeploymentId = deploymentId(svc);
        String taskDefinitionArn = resolvedTaskDefinitionArn(svc, serviceRegion(svc));
        long current = 0;
        for (EcsTask task : tasks.values()) {
            if (!ownedBy(task, svc, cluster) || !TaskStatus.RUNNING.name().equals(task.getLastStatus())) {
                continue;
            }
            if (isStaleForDeployment(task, currentDeploymentId, taskDefinitionArn)) {
                return false;
            }
            current++;
        }
        return current == svc.getDesiredCount();
    }

    /**
     * Ends a wait that cannot succeed: the reconciler could not launch a task for the service's
     * current deployment, or a task launched for it since {@code since} stopped before it ever ran.
     */
    private void failIfTasksCannotStart(EcsServiceModel svc, Instant since) {
        String currentDeploymentId = deploymentId(svc);
        LaunchFailure launchFailure = launchFailures.get(svc.getServiceArn());
        if (launchFailure != null && currentDeploymentId.equals(launchFailure.deploymentId())) {
            throw notStabilized(svc.getServiceArn(), " Task launch failed: " + launchFailure.message());
        }
        EcsCluster cluster = resolveClusterByArn(svc.getClusterArn());
        if (cluster == null) {
            return;
        }
        String taskDefinitionArn = resolvedTaskDefinitionArn(svc, serviceRegion(svc));
        for (EcsTask task : tasks.values()) {
            if (ownedBy(task, svc, cluster)
                    && TaskStatus.STOPPED.name().equals(task.getLastStatus())
                    && STOP_CODE_TASK_FAILED_TO_START.equals(task.getStopCode())
                    && task.getCreatedAt() != null && !task.getCreatedAt().isBefore(since)
                    && !isStaleForDeployment(task, currentDeploymentId, taskDefinitionArn)) {
                throw notStabilized(svc.getServiceArn(),
                        " Task " + task.getTaskArn() + " stopped: " + task.getStoppedReason());
            }
        }
    }

    /** AWS's wording when a service does not reach a steady state, followed by any detail. */
    private static AwsException notStabilized(String serviceArn, String detail) {
        return new AwsException("NotStabilized", "Service " + serviceArn + " did not stabilize." + detail, 500);
    }

    private record LaunchFailure(String deploymentId, String message) {}

    /** Records why the reconciler could not launch a task for {@code svc}'s {@code deploymentId}; null clears it. */
    private void recordLaunchFailure(EcsServiceModel svc, String deploymentId, String failure) {
        if (svc.getServiceArn() == null) {
            return;
        }
        if (failure == null) {
            launchFailures.remove(svc.getServiceArn());
        } else {
            launchFailures.put(svc.getServiceArn(), new LaunchFailure(deploymentId, failure));
        }
    }

    boolean hasLaunchFailure(String serviceArn) {
        return launchFailures.containsKey(serviceArn);
    }

    // ── Clusters ─────────────────────────────────────────────────────────────

    public EcsCluster createCluster(String clusterName, String region) {
        return createCluster(clusterName, null, region);
    }

    public EcsCluster createCluster(String clusterName, Map<String, String> tags, String region) {
        return createCluster(clusterName, tags, null, region);
    }

    /**
     * Creates a cluster, applying any {@code settings} the request carried.
     *
     * <p>Real AWS accepts {@code settings} (containerInsights and friends) on CreateCluster itself,
     * not only through UpdateClusterSettings. Dropping them here meant a client that configured the
     * cluster at creation, such as terraform-provider-aws's {@code setting} block, saw
     * DescribeClusters come back without them and proposed the same change on every subsequent
     * plan, forever (issue #2806).
     */
    public EcsCluster createCluster(String clusterName, Map<String, String> tags,
                                    List<ClusterSetting> settings, String region) {
        CreateClusterRequest request = new CreateClusterRequest();
        request.setClusterName(clusterName);
        request.setTags(tags);
        request.setSettings(settings);
        return createCluster(request, region);
    }

    public EcsCluster createCluster(CreateClusterRequest request, String region) {
        String name = (request.getClusterName() == null || request.getClusterName().isBlank())
                ? DEFAULT_CLUSTER : request.getClusterName();
        String key = clusterKey(region, name);
        if (clusters.containsKey(key)) {
            return clusters.get(key);
        }
        EcsCluster cluster = new EcsCluster();
        cluster.setClusterName(name);
        cluster.setClusterArn(regionResolver.buildArn("ecs", region, "cluster/" + name));
        cluster.setStatus(STATUS_ACTIVE);
        if (request.getTags() != null && !request.getTags().isEmpty()) {
            cluster.setTags(new LinkedHashMap<>(request.getTags()));
        }
        if (request.getSettings() != null && !request.getSettings().isEmpty()) {
            cluster.setSettings(new ArrayList<>(request.getSettings()));
        }
        cluster.setConfiguration(request.getConfiguration());
        cluster.setServiceConnectDefaults(request.getServiceConnectDefaults());
        cluster.setCapacityProviders(request.getCapacityProviders());
        cluster.setDefaultCapacityProviderStrategy(request.getDefaultCapacityProviderStrategy());
        clusters.put(key, cluster);
        LOG.infov("Created ECS cluster: {0} in {1}", name, region);
        return cluster;
    }

    public List<EcsCluster> describeClusters(List<String> clusterIds, String region) {
        return describeClustersDetailed(clusterIds, region).clusters();
    }

    public record DescribeClustersResult(List<EcsCluster> clusters, List<Failure> failures) {}

    /**
     * Resolves each reference, reporting the ones that do not exist as {@code MISSING} failures.
     * As with DescribeServices, ECS answers a describe for an unknown cluster with a failure entry
     * rather than an error, and a client that sees neither a cluster nor a failure cannot tell the
     * difference between "does not exist" and "the call did not happen".
     */
    public DescribeClustersResult describeClustersDetailed(List<String> clusterIds, String region) {
        if (clusterIds == null || clusterIds.isEmpty()) {
            return new DescribeClustersResult(List.of(getOrCreateDefaultCluster(region)), List.of());
        }
        List<EcsCluster> result = new ArrayList<>();
        List<Failure> failures = new ArrayList<>();
        for (String id : clusterIds) {
            EcsCluster cluster = resolveCluster(id, region);
            if (cluster != null) {
                result.add(cluster);
            } else {
                failures.add(Failure.missing(AwsArnUtils.looksLikeArn(id)
                        ? id : regionResolver.buildArn("ecs", region, "cluster/" + id)));
            }
        }
        return new DescribeClustersResult(result, failures);
    }

    /**
     * The task and service counts DescribeClusters reports under {@code STATISTICS}, separated by
     * launch type.
     *
     * <p>The API reference spells one of the eight names {@code RunningFargateTasksCount}; every
     * other name in that list, and the value real ECS returns, is lower camel case, so Floci
     * follows the wire and not the typo. Values are strings, as ECS returns them.
     */
    public List<KeyValuePair> clusterStatistics(EcsCluster cluster) {
        String clusterArn = cluster.getClusterArn();
        List<EcsTask> clusterTasks = tasks.values().stream()
                .filter(t -> clusterArn.equals(t.getClusterArn()))
                .toList();
        List<EcsServiceModel> clusterServices = services.values().stream()
                .filter(s -> clusterArn.equals(s.getClusterArn()))
                .toList();
        return List.of(
                statistic("runningEC2TasksCount", countTasks(clusterTasks, RUNNING_TASK_STATUSES, LaunchType.EC2)),
                statistic("runningFargateTasksCount", countTasks(clusterTasks, RUNNING_TASK_STATUSES, LaunchType.FARGATE)),
                statistic("pendingEC2TasksCount", countTasks(clusterTasks, PENDING_TASK_STATUSES, LaunchType.EC2)),
                statistic("pendingFargateTasksCount", countTasks(clusterTasks, PENDING_TASK_STATUSES, LaunchType.FARGATE)),
                statistic("activeEC2ServiceCount", countServices(clusterServices, STATUS_ACTIVE, LaunchType.EC2)),
                statistic("activeFargateServiceCount", countServices(clusterServices, STATUS_ACTIVE, LaunchType.FARGATE)),
                statistic("drainingEC2ServiceCount", countServices(clusterServices, "DRAINING", LaunchType.EC2)),
                statistic("drainingFargateServiceCount", countServices(clusterServices, "DRAINING", LaunchType.FARGATE)));
    }

    private static KeyValuePair statistic(String name, long value) {
        return new KeyValuePair(name, String.valueOf(value));
    }

    /** DescribeClusters' pendingTasksCount: like ECS, a task still launching counts as pending. */
    public long pendingTasksCount(EcsCluster cluster) {
        String clusterArn = cluster.getClusterArn();
        return tasks.values().stream()
                .filter(t -> clusterArn.equals(t.getClusterArn()))
                .filter(t -> PENDING_TASK_STATUSES.contains(t.getLastStatus()))
                .count();
    }

    private static long countTasks(List<EcsTask> clusterTasks, Set<String> statuses, LaunchType launchType) {
        return clusterTasks.stream()
                .filter(t -> statuses.contains(t.getLastStatus()))
                .filter(t -> launchType == effectiveLaunchType(t.getLaunchType()))
                .count();
    }

    private static long countServices(List<EcsServiceModel> clusterServices, String status,
                                       LaunchType launchType) {
        return clusterServices.stream()
                .filter(s -> status.equals(s.getStatus()))
                .filter(s -> launchType == effectiveLaunchType(s.getLaunchType()))
                .count();
    }

    /** A task or service that named no launch type placed on EC2, which is the ECS default. */
    private static LaunchType effectiveLaunchType(LaunchType launchType) {
        return launchType == null ? LaunchType.EC2 : launchType;
    }

    public List<String> listClusters(String region) {
        return listClusters(null, null, region).arns();
    }

    public ListPage listClusters(Integer maxResults, String nextToken, String region) {
        String prefix = region + "::";
        List<String> arns = clusters.entrySet().stream()
                .filter(e -> e.getKey().startsWith(prefix))
                .map(e -> e.getValue().getClusterArn())
                .toList();
        return paginate(arns, maxResults, nextToken);
    }

    /**
     * Deletes a cluster, refusing while anything is still registered against it: "You must
     * deregister all container instances from this cluster before you may delete it", and a
     * cluster that still has services or running tasks reports its own exception for each.
     */
    public EcsCluster deleteCluster(String clusterId, String region) {
        synchronized (placementLock) {
            EcsCluster cluster = resolveClusterOrThrow(clusterId, region);
            long activeServices = services.values().stream()
                    .filter(s -> cluster.getClusterArn().equals(s.getClusterArn()))
                    .filter(s -> !"INACTIVE".equals(s.getStatus()))
                    .count();
            if (activeServices > 0) {
                throw new AwsException("ClusterContainsServicesException",
                        "The Cluster cannot be deleted while Services are active.", 400);
            }
            String instancePrefix = containerInstanceKey(cluster.getClusterArn(), "");
            long registeredInstances = containerInstances.entrySet().stream()
                    .filter(e -> e.getKey().startsWith(instancePrefix))
                    .map(Map.Entry::getValue)
                    .filter(ci -> !STATUS_INACTIVE.equals(ci.getStatus()))
                    .count();
            if (registeredInstances > 0) {
                throw new AwsException("ClusterContainsContainerInstancesException",
                        "The cluster cannot be deleted while container instances are active.", 400);
            }
            long runningTasks = tasks.values().stream()
                    .filter(t -> t.getClusterArn().equals(cluster.getClusterArn()))
                    .filter(t -> !TaskStatus.STOPPED.name().equals(t.getLastStatus()))
                    .count();
            if (runningTasks > 0) {
                throw new AwsException("ClusterContainsTasksException",
                        "The cluster cannot be deleted because it contains running tasks.", 400);
            }
            clusters.remove(clusterKey(region, cluster.getClusterName()));
            cluster.setStatus("INACTIVE");
            return cluster;
        }
    }

    public EcsCluster updateCluster(String clusterRef, List<ClusterSetting> settings, String region) {
        return updateCluster(clusterRef, settings, null, null, region);
    }

    /**
     * UpdateCluster replaces only the members the request named: unlike UpdateClusterSettings, it
     * leaves the ones it omits alone.
     */
    public EcsCluster updateCluster(String clusterRef, List<ClusterSetting> settings,
                                     Map<String, Object> configuration,
                                     Map<String, Object> serviceConnectDefaults, String region) {
        EcsCluster cluster = resolveClusterOrThrow(clusterRef, region);
        if (settings != null) {
            cluster.setSettings(settings);
        }
        if (configuration != null) {
            cluster.setConfiguration(configuration);
        }
        if (serviceConnectDefaults != null) {
            cluster.setServiceConnectDefaults(serviceConnectDefaults);
        }
        persistCluster(region, cluster);
        return cluster;
    }

    public EcsCluster updateClusterSettings(String clusterRef, List<ClusterSetting> settings, String region) {
        EcsCluster cluster = resolveClusterOrThrow(clusterRef, region);
        cluster.setSettings(settings);
        persistCluster(region, cluster);
        return cluster;
    }

    public EcsCluster putClusterCapacityProviders(String clusterRef, List<String> providers,
                                                   List<Map<String, Object>> defaultStrategy, String region) {
        EcsCluster cluster = resolveClusterOrThrow(clusterRef, region);
        cluster.setCapacityProviders(providers);
        cluster.setDefaultCapacityProviderStrategy(defaultStrategy);
        persistCluster(region, cluster);
        return cluster;
    }

    // ── Task Definitions ──────────────────────────────────────────────────────

    public TaskDefinition registerTaskDefinition(String family, List<ContainerDefinition> containerDefs,
                                                  NetworkMode networkMode, String cpu, String memory,
                                                  String taskRoleArn, String executionRoleArn,
                                                  List<String> requiresCompatibilities,
                                                  String region) {
        return registerTaskDefinition(family, containerDefs, networkMode, cpu, memory,
                taskRoleArn, executionRoleArn, requiresCompatibilities, null, region);
    }

    public TaskDefinition registerTaskDefinition(String family, List<ContainerDefinition> containerDefs,
                                                  NetworkMode networkMode, String cpu, String memory,
                                                  String taskRoleArn, String executionRoleArn,
                                                  List<String> requiresCompatibilities,
                                                  Map<String, String> tags, String region) {
        RegisterTaskDefinitionRequest request = new RegisterTaskDefinitionRequest();
        request.setFamily(family);
        request.setContainerDefinitions(containerDefs);
        request.setNetworkMode(networkMode);
        request.setCpu(cpu);
        request.setMemory(memory);
        request.setTaskRoleArn(taskRoleArn);
        request.setExecutionRoleArn(executionRoleArn);
        request.setRequiresCompatibilities(requiresCompatibilities);
        request.setTags(tags);
        return registerTaskDefinition(request, region);
    }

    public TaskDefinition registerTaskDefinition(RegisterTaskDefinitionRequest request, String region) {
        List<ContainerDefinition> containerDefs = request.getContainerDefinitions();
        boolean fargate = request.isFargate();
        validateHealthChecks(containerDefs);
        validateTaskSize(request, fargate);
        validateEphemeralStorage(request.getEphemeralStorage());
        validateContainerDependencies(containerDefs);
        validateFirelensS3Config(containerDefs, fargate);
        EcsLinuxParameters.validate(containerDefs);
        if (fargate) {
            validateFargateUnsupportedParameters(request);
        }
        if (containerDefs != null) {
            containerDefs.forEach(containerManager::checkDeviceHostPaths);
        }
        EcsLinuxParameters.normalize(containerDefs);
        String family = request.getFamily();
        int revision = latestRevisions.compute(familyKey(region, family),
                (key, latest) -> (latest != null ? latest : latestRevision(region, family)) + 1);

        TaskDefinition td = new TaskDefinition();
        td.setFamily(family);
        td.setRevision(revision);
        td.setStatus("ACTIVE");
        td.setNetworkMode(request.getNetworkMode() != null ? request.getNetworkMode() : NetworkMode.bridge);
        td.setCpu(request.getCpu());
        td.setMemory(request.getMemory());
        td.setTaskRoleArn(request.getTaskRoleArn());
        td.setExecutionRoleArn(request.getExecutionRoleArn());
        td.setContainerDefinitions(containerDefs != null ? containerDefs : List.of());
        td.setRequiresCompatibilities(request.getRequiresCompatibilities());
        td.setVolumes(request.getVolumes());
        td.setRuntimePlatform(request.getRuntimePlatform());
        td.setEphemeralStorage(request.getEphemeralStorage());
        td.setPidMode(request.getPidMode());
        td.setIpcMode(request.getIpcMode());
        td.setUnparsed(request.getUnparsed());
        td.setRegisteredAt(Instant.now());
        td.setRegisteredBy(regionResolver.buildGlobalArn("iam", "root"));

        td.setCompatibilities(deriveCompatibilities(request, fargate));
        td.setRequiresAttributes(deriveRequiresAttributes(request));

        td.setTaskDefinitionArn(regionResolver.buildArn("ecs", region,
                "task-definition/" + family + ":" + revision));
        if (request.getTags() != null && !request.getTags().isEmpty()) {
            td.setTags(new LinkedHashMap<>(request.getTags()));
        }

        storeTaskDefinition(td);
        LOG.infov("Registered task definition: {0}:{1}", family, revision);
        return td;
    }

    /**
     * The launch types a registered definition is actually compatible with, which is not the same
     * as the {@code requiresCompatibilities} it was validated against: "Amazon ECS validates the
     * task definition parameters with those supported by the launch type", so a definition that
     * satisfies Fargate's rules reports FARGATE even when it never asked for it.
     *
     * <p>EXTERNAL covers the same ground as EC2 minus {@code awsvpc}, which ECS Anywhere instances
     * do not support.
     */
    private List<String> deriveCompatibilities(RegisterTaskDefinitionRequest request, boolean fargate) {
        List<String> compatibilities = new ArrayList<>();
        compatibilities.add("EC2");
        if (fargate || isFargateCompatible(request)) {
            compatibilities.add("FARGATE");
        }
        if (request.getNetworkMode() != NetworkMode.awsvpc) {
            compatibilities.add("EXTERNAL");
        }
        return compatibilities;
    }

    /** Runs Fargate's own rules over a definition that did not ask for them, to see if it passes. */
    private boolean isFargateCompatible(RegisterTaskDefinitionRequest request) {
        if (request.getNetworkMode() != NetworkMode.awsvpc) {
            return false;
        }
        try {
            validateTaskSize(request, true);
            validateEphemeralStorage(request.getEphemeralStorage());
            validateFirelensS3Config(request.getContainerDefinitions(), true);
            validateFargateUnsupportedParameters(request);
            return true;
        } catch (AwsException notFargateCompatible) {
            LOG.debugv("Task definition {0} is not Fargate compatible: {1}",
                    request.getFamily(), notFargateCompatible.getMessage());
            return false;
        }
    }

    /**
     * The container instance capabilities a definition needs to be placed on EC2.
     *
     * <p>ECS derives these from the agent's capability model, which AWS does not publish in full.
     * Floci derives the subset whose names appear verbatim in the AWS documentation: the base
     * Docker remote API version, the log driver, ECR authentication, the task IAM role (which has
     * a separate name under {@code host} networking), privileged containers, and the task ENI
     * capability that {@code awsvpc} placement requires.
     */
    private List<Attribute> deriveRequiresAttributes(RegisterTaskDefinitionRequest request) {
        Set<String> names = new LinkedHashSet<>();
        names.add(BASE_AGENT_CAPABILITY);
        NetworkMode networkMode = request.getNetworkMode() != null
                ? request.getNetworkMode() : NetworkMode.bridge;
        if (networkMode == NetworkMode.awsvpc) {
            names.add(TASK_ENI_CAPABILITY);
        }
        if (request.getTaskRoleArn() != null) {
            names.add(networkMode == NetworkMode.host
                    ? TASK_IAM_ROLE_NETWORK_HOST_CAPABILITY : TASK_IAM_ROLE_CAPABILITY);
        }
        if (request.getContainerDefinitions() != null) {
            for (ContainerDefinition def : request.getContainerDefinitions()) {
                if (def.getLogConfiguration() != null && def.getLogConfiguration().logDriver() != null) {
                    names.add(LOGGING_DRIVER_CAPABILITY_PREFIX + def.getLogConfiguration().logDriver());
                }
                if (def.getImage() != null && def.getImage().contains(".dkr.ecr.")) {
                    names.add(ECR_AUTH_CAPABILITY);
                }
                if (Boolean.TRUE.equals(def.getPrivileged())) {
                    names.add(PRIVILEGED_CONTAINER_CAPABILITY);
                }
            }
        }
        return names.stream().map(name -> new Attribute(name, null, null, null)).toList();
    }

    /**
     * The task-level size rules. Fargate requires both values and accepts only the documented
     * pairs; Windows on Fargate additionally has no sub-vCPU size.
     */
    private void validateTaskSize(RegisterTaskDefinitionRequest request, boolean fargate) {
        if (!fargate) {
            return;
        }
        if (request.getNetworkMode() != NetworkMode.awsvpc) {
            throw new AwsException("ClientException", "Fargate only supports network mode 'awsvpc'.", 400);
        }
        if (request.getCpu() == null) {
            throw new AwsException("ClientException",
                    "Fargate requires that 'cpu' be defined at the task level.", 400);
        }
        if (request.getMemory() == null) {
            throw new AwsException("ClientException",
                    "Fargate requires that 'memory' be defined at the task level.", 400);
        }
        if (!isValidFargateCpuMemory(request.getCpu(), request.getMemory())) {
            throw new AwsException("ClientException", "No Fargate configuration exists for given values.", 400);
        }
        RuntimePlatform platform = request.getRuntimePlatform();
        boolean windows = platform != null && platform.operatingSystemFamily() != null
                && platform.operatingSystemFamily().startsWith("WINDOWS");
        if (windows && parseCpu(request.getCpu()) < 1024) {
            throw new AwsException("ClientException", "No Fargate configuration exists for given values.", 400);
        }
    }

    /**
     * Fargate's ephemeral storage is 20 GiB by default and can be expanded up to 200 GiB, so an
     * explicit request below the default or above the ceiling is rejected the way AWS rejects it.
     */
    private static void validateEphemeralStorage(EphemeralStorage storage) {
        if (storage == null) {
            return;
        }
        if (storage.sizeInGiB() <= EphemeralStorage.DEFAULT_SIZE_IN_GIB
                || storage.sizeInGiB() > EphemeralStorage.MAX_SIZE_IN_GIB) {
            throw new AwsException("ClientException",
                    "Invalid setting for ephemeral storage. Size must be between "
                            + (EphemeralStorage.DEFAULT_SIZE_IN_GIB + 1) + " GiB and "
                            + EphemeralStorage.MAX_SIZE_IN_GIB + " GiB.", 400);
        }
    }

    private static void validateHealthChecks(List<ContainerDefinition> containerDefs) {
        if (containerDefs == null) {
            return;
        }
        for (ContainerDefinition def : containerDefs) {
            HealthCheck healthCheck = def.getHealthCheck();
            if (healthCheck != null && (healthCheck.command() == null || healthCheck.command().isEmpty())) {
                throw new AwsException("ClientException", "HealthCheck command is required.", 400);
            }
        }
    }

    /**
     * A {@code dependsOn} entry may only name another container of the same task definition, and
     * the graph they form has to be acyclic: a cycle would leave every container in it waiting for
     * another, so ECS rejects it at registration rather than at launch.
     */
    private static void validateContainerDependencies(List<ContainerDefinition> containerDefs) {
        if (containerDefs == null) {
            return;
        }
        Map<String, ContainerDefinition> byName = new LinkedHashMap<>();
        containerDefs.forEach(def -> byName.put(def.getName(), def));
        for (ContainerDefinition def : containerDefs) {
            if (def.getDependsOn() == null) {
                continue;
            }
            for (ContainerDependency dependency : def.getDependsOn()) {
                if (dependency.containerName().equals(def.getName())) {
                    throw new AwsException("ClientException",
                            "Container '" + def.getName() + "' cannot depend on itself.", 400);
                }
                if (!byName.containsKey(dependency.containerName())) {
                    throw new AwsException("ClientException",
                            "Container '" + def.getName() + "' depends on container '"
                                    + dependency.containerName() + "' which does not exist.", 400);
                }
            }
        }
        Set<String> resolved = new HashSet<>();
        Set<String> visiting = new LinkedHashSet<>();
        for (ContainerDefinition def : containerDefs) {
            rejectDependencyCycle(def, byName, visiting, resolved);
        }
    }

    private static void rejectDependencyCycle(ContainerDefinition def,
                                              Map<String, ContainerDefinition> byName,
                                              Set<String> visiting, Set<String> resolved) {
        if (resolved.contains(def.getName())) {
            return;
        }
        if (!visiting.add(def.getName())) {
            throw new AwsException("ClientException",
                    "The container dependencies form a cycle: "
                            + String.join(" -> ", visiting) + " -> " + def.getName() + ".", 400);
        }
        if (def.getDependsOn() != null) {
            for (ContainerDependency dependency : def.getDependsOn()) {
                rejectDependencyCycle(byName.get(dependency.containerName()), byName, visiting, resolved);
            }
        }
        visiting.remove(def.getName());
        resolved.add(def.getName());
    }

    /**
     * The task definition parameters that are not valid in a Fargate task, as the Fargate task
     * definition differences document lists them: {@code disableNetworking},
     * {@code dnsSearchDomains}, {@code dnsServers}, {@code dockerSecurityOptions},
     * {@code extraHosts}, {@code gpu}, {@code ipcMode}, {@code links},
     * {@code placementConstraints}, {@code privileged}, {@code maxSwap} and {@code swappiness},
     * plus the {@code pidMode} values other than {@code task} and the host bind mounts Fargate
     * cannot provide. ECS rejects each of them at registration rather than failing the task later.
     */
    private static void validateFargateUnsupportedParameters(RegisterTaskDefinitionRequest request) {
        if (request.getIpcMode() != null) {
            throw new AwsException("ClientException",
                    "Fargate compatible task definitions do not support ipcMode.", 400);
        }
        if (request.getPidMode() != null && !"task".equals(request.getPidMode())) {
            throw new AwsException("ClientException",
                    "Fargate compatible task definitions only support the 'task' pidMode.", 400);
        }
        if (notEmpty(request.getUnparsed(), "placementConstraints")) {
            throw new AwsException("ClientException",
                    "Fargate compatible task definitions do not support placementConstraints.", 400);
        }
        if (request.getVolumes() != null) {
            for (Volume volume : request.getVolumes()) {
                if (volume.hostSourcePath() != null && !volume.hostSourcePath().isBlank()) {
                    throw new AwsException("ClientException",
                            "Fargate compatible task definitions do not support host volume sourcePath.", 400);
                }
            }
        }
        if (request.getContainerDefinitions() == null) {
            return;
        }
        for (ContainerDefinition def : request.getContainerDefinitions()) {
            rejectOnFargate(Boolean.TRUE.equals(def.getPrivileged()), "privileged");
            rejectOnFargate(Boolean.TRUE.equals(def.getDisableNetworking()), "disableNetworking");
            rejectOnFargate(def.getLinks() != null && !def.getLinks().isEmpty(), "links");
            rejectOnFargate(def.getDnsServers() != null && !def.getDnsServers().isEmpty(), "dnsServers");
            rejectOnFargate(def.getDnsSearchDomains() != null && !def.getDnsSearchDomains().isEmpty(),
                    "dnsSearchDomains");
            rejectOnFargate(def.getDockerSecurityOptions() != null && !def.getDockerSecurityOptions().isEmpty(),
                    "dockerSecurityOptions");
            rejectOnFargate(notEmpty(def.getUnparsed(), "extraHosts"), "extraHosts");
            EcsLinuxParameters.validateFargate(def);
            validateFargateResourceRequirements(def);
        }
    }

    private static void rejectOnFargate(boolean present, String parameter) {
        if (present) {
            throw new AwsException("ClientException",
                    "Fargate compatible task definitions do not support " + parameter + ".", 400);
        }
    }

    /** A Fargate task cannot ask for a GPU; only {@code InferenceAccelerator} requirements remain. */
    private static void validateFargateResourceRequirements(ContainerDefinition def) {
        Object requirements = def.getUnparsed() == null ? null : def.getUnparsed().get("resourceRequirements");
        if (!(requirements instanceof List<?> entries)) {
            return;
        }
        for (Object entry : entries) {
            if (entry instanceof Map<?, ?> requirement && "GPU".equals(requirement.get("type"))) {
                throw new AwsException("ClientException",
                        "Fargate compatible task definitions do not support gpu.", 400);
            }
        }
    }

    private static boolean notEmpty(Map<String, Object> members, String key) {
        Object value = members == null ? null : members.get(key);
        if (value instanceof Collection<?> collection) {
            return !collection.isEmpty();
        }
        return value != null;
    }

    /**
     * RegisterTaskDefinition-time validation of a FireLens config that comes from S3, in the
     * order ECS applies it.
     *
     * <p>The Fargate platform cannot pull the object itself, so ECS rejects the combination
     * outright with this exact wording. A Fargate task can still take its config from S3 the way
     * AWS documents, by giving the aws-for-fluent-bit init process its
     * {@code aws_fluent_bit_init_s3_*} environment variables, which ECS never inspects. An
     * EC2-compatible task definition keeps {@code s3}: the agent pulls it, and Floci reads the
     * object from its own S3 at launch.
     *
     * <p>A {@code config-file-value} that does not name an S3 object is rejected as an ARN syntax
     * error, which is what the RegisterTaskDefinition API returns for this field.
     */
    private static void validateFirelensS3Config(List<ContainerDefinition> containerDefs, boolean fargate) {
        if (containerDefs == null) {
            return;
        }
        for (ContainerDefinition def : containerDefs) {
            FirelensConfiguration firelens = def.getFirelensConfiguration();
            if (firelens == null || firelens.options() == null
                    || !"s3".equals(firelens.options().get("config-file-type"))) {
                continue;
            }
            if (fargate) {
                throw new AwsException("ClientException",
                        "Fargate launch type does not support FirelensConfiguration config file from 's3'", 400);
            }
            if (AwsArnUtils.parseS3ObjectArn(firelens.options().get("config-file-value")) == null) {
                throw new AwsException("ClientException", "Invalid arn syntax", 400);
            }
        }
    }

    private boolean isValidFargateCpuMemory(String cpuStr, String memStr) {
        if (cpuStr == null || memStr == null) return false;
        int cpu = parseCpu(cpuStr);
        int memory = parseMemory(memStr);
        if (cpu <= 0 || memory <= 0) return false;

        if (cpu == 256) return memory == 512 || memory == 1024 || memory == 2048;
        if (cpu == 512) return memory >= 1024 && memory <= 4096 && memory % 1024 == 0;
        if (cpu == 1024) return memory >= 2048 && memory <= 8192 && memory % 1024 == 0;
        if (cpu == 2048) return memory >= 4096 && memory <= 16384 && memory % 1024 == 0;
        if (cpu == 4096) return memory >= 8192 && memory <= 30720 && memory % 1024 == 0;
        if (cpu == 8192) return memory >= 16384 && memory <= 61440 && memory % 4096 == 0;
        if (cpu == 16384) return memory >= 32768 && memory <= 122880 && memory % 8192 == 0;
        // 32 vCPU offers three fixed sizes rather than a range: 60 GB, 120 GB and 244 GB.
        if (cpu == 32768) return memory == 61440 || memory == 122880 || memory == 249856;

        return false;
    }

    private static int parseCpu(String cpu) {
        if (cpu.toUpperCase().endsWith("VCPU")) {
            try {
                double v = Double.parseDouble(cpu.substring(0, cpu.length() - 4).trim());
                return (int) Math.round(v * 1024);
            } catch (NumberFormatException e) {
                return -1;
            }
        }
        try {
            return Integer.parseInt(cpu.trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static int parseMemory(String mem) {
        if (mem.toUpperCase().endsWith("GB")) {
            try {
                double v = Double.parseDouble(mem.substring(0, mem.length() - 2).trim());
                return (int) Math.round(v * 1024);
            } catch (NumberFormatException e) {
                return -1;
            }
        }
        if (mem.toUpperCase().endsWith("MB") || mem.toUpperCase().endsWith("MIB")) {
            try {
                double v = Double.parseDouble(mem.replaceAll("(?i)mib|mb", "").trim());
                return (int) Math.round(v);
            } catch (NumberFormatException e) {
                return -1;
            }
        }
        try {
            return Integer.parseInt(mem.trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /**
     * Writes back a task definition mutated after {@link #registerTaskDefinition} returned it.
     * A backend that serializes on {@code put} (persistent, hybrid, WAL) stored the value as it was
     * at registration, so fields set on the returned instance need this to survive a restart.
     */
    public void persistTaskDefinition(TaskDefinition td) {
        storeTaskDefinition(td);
    }

    public TaskDefinition describeTaskDefinition(String taskDefinitionRef, String region) {
        return resolveTaskDefinitionOrThrow(taskDefinitionRef, region);
    }

    /**
     * Lists task definition ARNs.
     *
     * <p>Only {@code ACTIVE} revisions are listed unless another status is asked for, and the
     * order is lexicographic by family then numeric by revision, so the newest revision of a
     * family comes last (or first under {@code DESC}). Listing by ARN string alone would put
     * revision 10 before revision 2.
     */
    public ListPage listTaskDefinitions(String region, String familyPrefix, String status, String sort,
                                                Integer maxResults, String nextToken) {
        String effectiveStatus = status != null ? status : STATUS_ACTIVE;
        Comparator<TaskDefinition> order = Comparator
                .comparing(TaskDefinition::getFamily)
                .thenComparingInt(TaskDefinition::getRevision);
        if ("DESC".equals(sort)) {
            order = order.reversed();
        }
        List<String> arns = taskDefinitionsIn(region)
                .filter(td -> td.getTaskDefinitionArn() != null)
                .filter(td -> familyPrefix == null || td.getFamily().startsWith(familyPrefix))
                .filter(td -> effectiveStatus.equals(td.getStatus()))
                .sorted(order)
                .map(TaskDefinition::getTaskDefinitionArn)
                .toList();
        return paginate(arns, maxResults, nextToken);
    }

    /**
     * Lists task definition family names.
     *
     * <p>Both active and inactive families are listed unless a status narrows it: {@code ACTIVE}
     * keeps only the families that still have an ACTIVE revision, {@code INACTIVE} keeps only
     * those that have none. A family survives the deregistration of all its revisions, which is
     * why the unfiltered listing still names it.
     */
    public ListPage listTaskDefinitionFamilies(String region, String familyPrefix, String status,
                                                Integer maxResults, String nextToken) {
        List<String> families = taskDefinitionsIn(region)
                .map(TaskDefinition::getFamily)
                .distinct()
                .filter(f -> familyPrefix == null || f.startsWith(familyPrefix))
                .filter(f -> matchesFamilyStatus(region, f, status))
                .sorted()
                .toList();
        return paginate(families, maxResults, nextToken);
    }

    private boolean matchesFamilyStatus(String region, String family, String status) {
        if (status == null || "ALL".equals(status)) {
            return true;
        }
        boolean hasActiveRevision = taskDefinitionsIn(region)
                .anyMatch(td -> family.equals(td.getFamily()) && STATUS_ACTIVE.equals(td.getStatus()));
        return STATUS_ACTIVE.equals(status) == hasActiveRevision;
    }

    public TaskDefinition deregisterTaskDefinition(String taskDefinitionRef, String region) {
        TaskDefinition td = resolveTaskDefinitionOrThrow(taskDefinitionRef, region);
        td.setStatus(STATUS_INACTIVE);
        td.setDeregisteredAt(Instant.now());
        storeTaskDefinition(td);
        return td;
    }

    /**
     * Moves task definition revisions to {@code DELETE_IN_PROGRESS}.
     *
     * <p>A revision has to be deregistered first, and has to be named with its revision rather
     * than by family. The revision is not dropped from the store: AWS keeps describing a
     * {@code DELETE_IN_PROGRESS} revision, and tasks and services already on it keep running,
     * which is also why it can no longer be used to start anything new.
     */
    public List<TaskDefinition> deleteTaskDefinitions(List<String> taskDefinitionRefs, String region) {
        if (taskDefinitionRefs.size() > MAX_TASKS_PER_RUN) {
            throw new AwsException("InvalidParameterException",
                    "You can specify up to " + MAX_TASKS_PER_RUN + " task definitions.", 400);
        }
        List<TaskDefinition> deleted = new ArrayList<>();
        for (String ref : taskDefinitionRefs) {
            if (!namesARevision(ref)) {
                throw new AwsException("InvalidParameterException",
                        "You must specify a revision to delete a task definition: " + ref, 400);
            }
            TaskDefinition td = resolveTaskDefinitionOrThrow(ref, region);
            if (!STATUS_INACTIVE.equals(td.getStatus())) {
                throw new AwsException("InvalidParameterException",
                        "Task definition " + ref + " must be INACTIVE before deletion.", 400);
            }
            td.setStatus(STATUS_DELETE_IN_PROGRESS);
            td.setDeleteRequestedAt(Instant.now());
            storeTaskDefinition(td);
            deleted.add(td);
        }
        return deleted;
    }

    /** A reference names a revision when it carries one, as {@code family:1} or an ARN does. */
    private static boolean namesARevision(String ref) {
        if (ref == null) {
            return false;
        }
        String tail = AwsArnUtils.looksLikeArn(ref) ? ref.substring(ref.lastIndexOf('/') + 1) : ref;
        int colon = tail.lastIndexOf(':');
        if (colon < 0) {
            return false;
        }
        try {
            Integer.parseInt(tail.substring(colon + 1));
            return true;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    // ── Tasks ─────────────────────────────────────────────────────────────────

    public List<EcsTask> runTask(String clusterRef, String taskDefinitionRef, int count,
                                  LaunchType launchType, String group, String startedBy,
                                  List<ContainerOverride> containerOverrides,
                                  NetworkConfiguration networkConfiguration, String region) {
        return runTask(runTaskRequest(clusterRef, taskDefinitionRef, count, launchType, group, startedBy,
                containerOverrides, networkConfiguration), region);
    }

    /**
     * The RunTask request a caller other than the ECS API builds from its members (an EventBridge or Scheduler
     * target, a Step Functions task), container overrides set only when there are any; a caller adds what else it
     * sends, such as its tags.
     */
    public static RunTaskRequest runTaskRequest(String clusterRef, String taskDefinitionRef, int count,
                                                LaunchType launchType, String group, String startedBy,
                                                List<ContainerOverride> containerOverrides,
                                                NetworkConfiguration networkConfiguration) {
        RunTaskRequest request = new RunTaskRequest();
        request.setCluster(clusterRef);
        request.setTaskDefinition(taskDefinitionRef);
        request.setCount(count);
        request.setLaunchType(launchType);
        request.setGroup(group);
        request.setStartedBy(startedBy);
        request.setNetworkConfiguration(networkConfiguration);
        if (containerOverrides != null && !containerOverrides.isEmpty()) {
            TaskOverride overrides = new TaskOverride();
            overrides.setContainerOverrides(containerOverrides);
            request.setOverrides(overrides);
        }
        return request;
    }

    /**
     * The tags a launched task gets: the task definition's when the request propagates them, and the request's own
     * on top. Propagating adds tags and drops none the request names, as the RunTask reference describes it, and a key
     * in both keeps the request's value, the one authorized as the request's tags ({@code aws:RequestTag}), so the
     * tags checked are the tags the task carries.
     */
    private static Map<String, String> taskTags(TaskDefinition taskDef, RunTaskRequest request) {
        Map<String, String> tags = new LinkedHashMap<>();
        if (PROPAGATE_TAGS_TASK_DEFINITION.equals(request.getPropagateTags()) && taskDef.getTags() != null) {
            tags.putAll(taskDef.getTags());
        }
        if (request.getTags() != null) {
            tags.putAll(request.getTags());
        }
        return tags;
    }

    /**
     * Refuses a request whose tasks would carry more tags than a resource takes, before any is launched: the tags it
     * names and the task definition's it propagates, a key in both counted once, as {@link #taskTags} merges them.
     * Every key counts, as the handler counts a request's own list, with the same refusal.
     */
    private static void checkTaskTagCount(TaskDefinition taskDef, RunTaskRequest request) {
        if (taskTags(taskDef, request).size() > MAX_TAGS_PER_RESOURCE) {
            throw new AwsException("InvalidParameterException",
                    "Too many tags specified. A resource takes at most " + MAX_TAGS_PER_RESOURCE + " tags.", 400);
        }
    }

    /** The tasks a RunTask or StartTask launched, and one failure for each requested task that found no host. */
    public record LaunchResult(List<EcsTask> tasks, List<Failure> failures) {
    }

    public List<EcsTask> runTask(RunTaskRequest request, String region) {
        return runTaskWithFailures(request, region).tasks();
    }

    public LaunchResult runTaskWithFailures(RunTaskRequest request, String region) {
        // RunTask places at most 10 tasks per call, and propagating a service's tags is a service
        // concept: both are rejected rather than quietly ignored.
        if (request.getCount() < 1 || request.getCount() > MAX_TASKS_PER_RUN) {
            throw new AwsException("InvalidParameterException",
                    "count must be between 1 and " + MAX_TASKS_PER_RUN + ".", 400);
        }
        if (PROPAGATE_TAGS_SERVICE.equals(request.getPropagateTags())) {
            throw new AwsException("InvalidParameterException",
                    "The SERVICE option is not supported when running a task.", 400);
        }
        EcsCluster cluster = resolveClusterOrDefault(request.getCluster(), region);
        TaskDefinition taskDef = resolveLaunchableTaskDefinition(request.getTaskDefinition(), region);
        checkTaskTagCount(taskDef, request);
        return launchTasks(cluster, taskDef, request, null, null, region);
    }

    public List<EcsTask> startTask(String clusterRef, List<String> containerInstanceRefs,
                                    String taskDefinitionRef, String group, String startedBy, String region) {
        RunTaskRequest request = new RunTaskRequest();
        request.setCluster(clusterRef);
        request.setTaskDefinition(taskDefinitionRef);
        request.setGroup(group);
        request.setStartedBy(startedBy);
        request.setContainerInstances(containerInstanceRefs);
        return startTask(request, region);
    }

    public List<EcsTask> startTask(RunTaskRequest request, String region) {
        return startTaskWithFailures(request, region).tasks();
    }

    public LaunchResult startTaskWithFailures(RunTaskRequest request, String region) {
        List<String> instanceRefs = request.getContainerInstances() != null
                ? request.getContainerInstances() : List.of();
        // StartTask places onto instances the caller names, so naming none is a malformed request,
        // and ECS takes at most ten of them per call.
        if (instanceRefs.isEmpty()) {
            throw new AwsException("InvalidParameterException",
                    "containerInstances is required and cannot be empty.", 400);
        }
        if (instanceRefs.size() > MAX_TASKS_PER_RUN) {
            throw new AwsException("InvalidParameterException",
                    "You can specify up to " + MAX_TASKS_PER_RUN + " container instances.", 400);
        }
        EcsCluster cluster = resolveClusterOrDefault(request.getCluster(), region);
        TaskDefinition taskDef = resolveLaunchableTaskDefinition(request.getTaskDefinition(), region);
        checkTaskTagCount(taskDef, request);
        List<EcsTask> launched = new ArrayList<>();
        List<Failure> failures = new ArrayList<>();
        // StartTask places one task onto each named container instance, which is EC2 by definition.
        request.setCount(1);
        request.setLaunchType(LaunchType.EC2);
        request.setCapacityProviderStrategy(null);
        for (String instanceRef : instanceRefs) {
            ContainerInstance instance = resolveContainerInstance(cluster.getClusterArn(), instanceRef);
            if (instance == null) {
                failures.add(Failure.missing(AwsArnUtils.looksLikeArn(instanceRef) ? instanceRef
                        : containerInstanceArnFor(cluster, instanceRef, region)));
                continue;
            }
            LaunchResult result = launchTasks(cluster, taskDef, request,
                    instance.getContainerInstanceArn(), null, region);
            launched.addAll(result.tasks());
            failures.addAll(result.failures());
        }
        return new LaunchResult(launched, failures);
    }

    /**
     * @param owningServiceArn ARN of the service this task is being launched for, or {@code null}
     *                         for a caller-driven {@code RunTask}/{@code StartTask}. Only the
     *                         service reconciler supplies it; it is what later identifies the
     *                         task as service-owned, since the caller-supplied {@code group}
     *                         cannot be trusted for that.
     */
    private LaunchResult launchTasks(EcsCluster cluster, TaskDefinition taskDef, RunTaskRequest request,
                                      String containerInstanceArn,
                                      String owningServiceArn, String region) {
        // Fail loudly instead of silently launching zero containers and leaving
        // a task that looks RUNNING with nothing behind it.
        if (taskDef.getContainerDefinitions() == null || taskDef.getContainerDefinitions().isEmpty()) {
            LOG.warnv("Task definition {0} has no container definitions; refusing to launch tasks",
                    taskDef.getTaskDefinitionArn());
            throw new AwsException("ClientException",
                    "Task definition " + taskDef.getTaskDefinitionArn() + " has no container definitions.", 400);
        }
        if (dockerMode) {
            containerManager.refusePrivilegedUnlessAllowed(taskDef);
        }
        int count = Math.max(1, request.getCount());
        NetworkConfiguration networkConfiguration = request.getNetworkConfiguration();
        validateLaunchNetworking(taskDef, networkConfiguration);
        List<Placement> placements = resolvePlacements(cluster, request, count);
        boolean hasRegistered = hasRegisteredContainerInstances(cluster);
        boolean ec2Placement = placements.stream().anyMatch(item -> item.launchType() == LaunchType.EC2);
        PlacementRules rules = owningServiceArn == null && ec2Placement && hasRegistered
                ? placementRules(taskDef, request) : PlacementRules.NONE;
        List<ContainerOverride> containerOverrides = request.getContainerOverrides();
        List<EcsTask> launched = new ArrayList<>();
        List<Failure> failures = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            String taskId = UUID.randomUUID().toString().replace("-", "");
            String taskArn = regionResolver.buildArn("ecs", region,
                    "task/" + cluster.getClusterName() + "/" + taskId);
            Placement placement = placements.get(i);

            EcsTask task = new EcsTask();
            task.setTaskArn(taskArn);
            task.setClusterArn(cluster.getClusterArn());
            task.setTaskDefinitionArn(taskDef.getTaskDefinitionArn());
            task.setLaunchType(placement.launchType());
            task.setCapacityProviderName(placement.capacityProviderName());
            task.setGroup(request.getGroup() != null ? request.getGroup() : "family:" + taskDef.getFamily());
            task.setStartedBy(request.getStartedBy());
            task.setOwningServiceArn(owningServiceArn);
            if (owningServiceArn != null) {
                // A service's task is started by its deployment, and registers in Cloud Map under it before returning.
                task.setDeploymentId(request.getStartedBy());
                if (taskDef.getNetworkMode() != NetworkMode.host && taskDef.getNetworkMode() != NetworkMode.none) {
                    // An awsvpc task's proxy runs in its one namespace, a bridge task's in a helper of its own, as
                    // ECS runs Service Connect in both; a host or none task has neither.
                    task.setServiceConnectAliases(serviceConnectAliases(owningServiceArn, region));
                }
            }
            // AWS answers an awsvpc task PROVISIONING, its ENI PRECREATED, until the ENI is attached.
            boolean awsvpc = taskDef.getNetworkMode() == NetworkMode.awsvpc;
            task.setLastStatus(awsvpc ? TaskStatus.PROVISIONING.name() : TaskStatus.PENDING.name());
            if (awsvpc) {
                task.setAttachmentStatus(ATTACHMENT_STATUS_PRECREATED);
            }
            task.setDesiredStatus(TaskStatus.RUNNING.name());
            task.setCpu(effectiveCpu(taskDef, request));
            task.setMemory(effectiveMemory(taskDef, request));
            task.setCreatedAt(Instant.now());
            reserveResources(task, taskDef, request);
            boolean needsHost = containerInstanceArn != null
                    || (placement.launchType() == LaunchType.EC2 && hasRegistered);
            TaskReservation reservation = null;
            if (needsHost) {
                PlacementOutcome outcome;
                synchronized (placementLock) {
                    outcome = placeTaskLocked(cluster, placement, rules, taskDef, task, containerInstanceArn);
                    if (outcome.containerInstanceArn() != null) {
                        reservation = new TaskReservation(cluster.getClusterArn(), outcome.containerInstanceArn(),
                                task.getGroup(), task.getDesiredStatus(), task.getReservedCpu(),
                                task.getReservedMemory());
                        taskReservations.add(reservation);
                    }
                }
                if (outcome.containerInstanceArn() == null) {
                    failures.add(new Failure(outcome.failureArn(), outcome.reason(), outcome.detail()));
                    continue;
                }
                task.setContainerInstanceArn(outcome.containerInstanceArn());
            } else {
                task.setContainerInstanceArn(containerInstanceArn);
            }
            try {
                task.setNetworkConfiguration(networkConfiguration);
                task.setOverrides(request.getOverrides());
                task.setEnableExecuteCommand(request.isEnableExecuteCommand());
                task.setAttributes(List.of(new Attribute(CPU_ARCHITECTURE_ATTRIBUTE,
                        taskCpuArchitecture(cluster, task.getContainerInstanceArn()), null, null)));
                applyPlatform(task, taskDef, request);
                Map<String, String> taskTags = taskTags(taskDef, request);
                if (!taskTags.isEmpty()) {
                    task.setTags(taskTags);
                }
                // Before the task is visible: an awsvpc task that cannot get its ENI (an unknown
                // subnet, say) never existed, the way AWS rejects the request rather than placing it.
                containerManager.attachTaskNetwork(task, taskDef, region);
                task.setContainers(mockContainers(task, taskDef, region, TaskStatus.PENDING));
            } catch (RuntimeException e) {
                releaseReservation(reservation);
                throw e;
            }
            // Taken before the task is visible, with containers of its own, so the response shows
            // the task as the call left it whatever the launch does meanwhile.
            EcsTask response = null;
            if (owningServiceArn == null) {
                response = new EcsTask(task);
                response.setContainers(mockContainers(task, taskDef, region, TaskStatus.PENDING));
            }
            Failure publicationFailure;
            synchronized (placementLock) {
                publicationFailure = publicationFailureLocked(cluster, reservation, containerInstanceArn != null);
                releaseReservationLocked(reservation);
                if (publicationFailure == null) {
                    tasks.put(taskArn, task);
                }
            }
            if (publicationFailure != null) {
                containerManager.releaseTaskNetwork(task, region);
                failures.add(publicationFailure);
                continue;
            }
            if (owningServiceArn != null) {
                // The service scheduler counts only RUNNING tasks, so its launch stays inline.
                launchTask(cluster, task, taskDef, containerOverrides, region);
                launched.add(task);
                continue;
            }
            submitLaunch(cluster, task, taskDef, containerOverrides, region);
            launched.add(response);
        }
        return new LaunchResult(launched, failures);
    }

    /**
     * Pulls and starts a task's containers, or in mock mode just marks it RUNNING. RunTask and
     * StartTask run this on the task launcher once they have answered; the service scheduler runs
     * it inline. A StopTask that came first lands the task STOPPED without starting anything.
     */
    private EcsTaskHandle startTaskContainers(EcsTask task, TaskDefinition definition,
                                              List<ContainerOverride> overrides, String region) {
        if (definition.getNetworkMode() != NetworkMode.awsvpc && definition.getNetworkMode() != NetworkMode.none
                && task.getContainerInstanceArn() != null) {
            ContainerInstance host = resolveContainerInstance(task.getClusterArn(), task.getContainerInstanceArn());
            if (host != null) {
                Optional<ClientVpc> origin = containerManager.vpcForInstance(
                        taskAccountId(task.getTaskArn()), region, host.getEc2InstanceId());
                if (origin.isPresent()) {
                    return containerManager.startTask(task, definition, overrides, region, origin.orElseThrow());
                }
            }
        }
        return containerManager.startTask(task, definition, overrides, region);
    }

    private void launchTask(EcsCluster cluster, EcsTask task, TaskDefinition taskDef,
                            List<ContainerOverride> containerOverrides, String region) {
        String taskArn = task.getTaskArn();
        synchronized (task) {
            if (TaskStatus.STOPPED.name().equals(task.getDesiredStatus())) {
                landUnstartedTask(task, region);
                return;
            }
            if (TaskStatus.PROVISIONING.name().equals(task.getLastStatus())) {
                task.setLastStatus(TaskStatus.PENDING.name());
                task.setAttachmentStatus(ATTACHMENT_STATUS_ATTACHED);
                task.bumpVersion();
            }
            if (!dockerMode) {
                task.setContainers(mockContainers(task, taskDef, region, TaskStatus.RUNNING));
                markTaskRunning(task);
                adjustRunningTasksCount(cluster, 1);
                LOG.infov("Started ECS task (mock): {0}", taskArn);
                if (eventPublisher != null) {
                    eventPublisher.emitTaskLadder(task, TaskStatus.PENDING, TaskStatus.RUNNING, region);
                }
            }
        }
        if (dockerMode) {
            try {
                if (!leftoverContainersCleared()) {
                    throw new IllegalStateException(
                            "the containers a previous run of Floci left on the Docker daemon could not be removed yet");
                }
                task.setPullStartedAt(Instant.now());
                EcsTaskHandle handle = startTaskContainers(task, taskDef, containerOverrides, region);
                task.setPullStoppedAt(Instant.now());
                boolean stopRequested;
                synchronized (task) {
                    taskHandles.put(taskArn, handle);
                    markTaskRunning(task);
                    adjustRunningTasksCount(cluster, 1);
                    LOG.infov("Started ECS task (docker): {0}", taskArn);
                    stopRequested = TaskStatus.STOPPED.name().equals(task.getDesiredStatus());
                    if (!stopRequested) {
                        registerTaskWithLoadBalancers(task, cluster, region);
                        registerTaskForServiceDiscovery(task, cluster, region);
                        evictStaleRegistrationsAt(task, region);
                    }
                    if (eventPublisher != null) {
                        eventPublisher.emitTaskLadder(task, TaskStatus.PENDING, TaskStatus.RUNNING, region);
                    }
                }
                if (stopRequested) {
                    stopTask(cluster.getClusterName(), taskArn, task.getStoppedReason(), task.getStopCode(), region);
                }
            } catch (Exception e) {
                if (e instanceof EcsTaskLaunchException failedLaunch) {
                    retainPendingCleanupHandle(taskArn, failedLaunch.getHandle());
                }
                LOG.errorv("Failed to start ECS task {0}: {1}", taskArn, e.getMessage());
                // A ResourceInitializationError is already AWS's exact stopped-reason wording
                // (e.g. a secret that could not be resolved), so pass it through verbatim.
                // Other start failures keep the generic prefix.
                boolean resourceInitError = e instanceof AwsException ae
                        && "ResourceInitializationError".equals(ae.getErrorCode());
                failLaunch(task, resourceInitError ? e.getMessage() : "Failed to start: " + e.getMessage(), region);
                // It never counted as running, so the cluster has nothing new to persist.
                return;
            }
        }
        persistCluster(region, cluster);
    }

    private void failLaunch(EcsTask task, String reason, String region) {
        synchronized (task) {
            // A StopTask that came first keeps its own reason and UserInitiated code.
            if (!TaskStatus.STOPPED.name().equals(task.getDesiredStatus())) {
                task.setStoppedReason(reason);
                task.setStopCode(STOP_CODE_TASK_FAILED_TO_START);
            }
            landUnstartedTask(task, region);
        }
    }

    /**
     * Lands a task that never started: STOPPED with its containers, its ENI released. It never
     * counted as running, so the cluster's count stays as it is. Called holding the task's monitor.
     */
    private void landUnstartedTask(EcsTask task, String region) {
        Instant now = Instant.now();
        task.setLastStatus(TaskStatus.STOPPED.name());
        task.setDesiredStatus(TaskStatus.STOPPED.name());
        if (task.getStoppingAt() == null) {
            task.setStoppingAt(now);
        }
        task.setStoppedAt(now);
        task.setExecutionStoppedAt(now);
        if (task.getContainers() != null) {
            task.getContainers().forEach(container -> container.setLastStatus(TaskStatus.STOPPED.name()));
        }
        task.bumpVersion();
        containerManager.releaseTaskNetwork(task, region);
        if (eventPublisher != null) {
            eventPublisher.emitTaskLadder(task, TaskStatus.PENDING, TaskStatus.STOPPED, region);
        }
    }

    /**
     * Hands a RunTask or StartTask launch to the task launcher, so the call answers before the
     * images are pulled, as AWS does. A launcher thread has no request context, and account-aware
     * storage reads the account from it.
     */
    private void submitLaunch(EcsCluster cluster, EcsTask task, TaskDefinition taskDef,
                              List<ContainerOverride> containerOverrides, String region) {
        String accountId = taskAccountId(task.getTaskArn());
        try {
            taskLauncher.execute(() -> {
                try {
                    RequestScopes.runAs(accountId, () -> launchTask(cluster, task, taskDef, containerOverrides, region));
                } catch (RuntimeException e) {
                    LOG.warnv(e, "Could not launch ECS task {0}: {1}", task.getTaskArn(), e.getMessage());
                }
            });
        } catch (RejectedExecutionException e) {
            // Only while a container teardown has the launcher shut down: fail the launch rather
            // than leave the task waiting for a launch that never comes.
            failLaunch(task, "Failed to start: the ECS task launcher is shut down", region);
        }
    }

    /**
     * The container models a task reports before Docker has started any, and a mock-mode task's
     * for its whole life. Nothing is running behind them, so they carry no runtime id, but a task
     * with an empty {@code containers} list is unlike anything AWS returns and breaks every client
     * that reads the list.
     */
    private List<Container> mockContainers(EcsTask task, TaskDefinition taskDef, String region,
                                           TaskStatus status) {
        String taskId = task.getTaskArn().substring(task.getTaskArn().lastIndexOf('/') + 1);
        List<Container> containers = new ArrayList<>();
        for (ContainerDefinition def : taskDef.getContainerDefinitions()) {
            Container container = new Container();
            container.setTaskArn(task.getTaskArn());
            container.setName(def.getName());
            container.setImage(def.getImage());
            container.setLastStatus(status.name());
            container.setContainerArn(regionResolver.buildArn("ecs", region,
                    "container/" + taskId + "/" + def.getName()));
            container.setNetworkBindings(List.of());
            if (def.getCpu() != null) {
                container.setCpu(String.valueOf(def.getCpu()));
            }
            if (def.getMemory() != null) {
                container.setMemory(String.valueOf(def.getMemory()));
            }
            if (def.getMemoryReservation() != null) {
                container.setMemoryReservation(String.valueOf(def.getMemoryReservation()));
            }
            if (task.getNetworkInterfaceId() != null) {
                container.setNetworkInterfaces(List.of(new TaskNetworkInterface(
                        task.getAttachmentId(), task.getPrivateIpAddress(), null)));
            }
            if (task.isEnableExecuteCommand()) {
                container.setManagedAgents(List.of(status == TaskStatus.RUNNING
                        ? ManagedAgent.executeCommandAgent(Instant.now())
                        : new ManagedAgent(ManagedAgent.EXECUTE_COMMAND_AGENT, ManagedAgent.PENDING, null, null)));
            }
            containers.add(container);
        }
        return containers;
    }

    /**
     * The state a task reaches once its containers are up: RUNNING, connected, and healthy as far
     * as ECS can tell. {@code healthStatus} stays UNKNOWN unless a container declares a health
     * check, which is what AWS reports for a task nothing is probing.
     */
    private static void markTaskRunning(EcsTask task) {
        task.setLastStatus(TaskStatus.RUNNING.name());
        task.setStartedAt(Instant.now());
        task.setConnectivity(CONNECTIVITY_CONNECTED);
        task.setConnectivityAt(Instant.now());
        task.setHealthStatus(HEALTH_STATUS_UNKNOWN);
        task.bumpVersion();
    }

    /**
     * Moves a cluster's running task count by {@code delta}, never below zero, and says whether it
     * moved. Launches, the reconciler and the task stopper's threads all change it, so it is read
     * and written under the cluster's monitor rather than one update overwriting another.
     */
    private static boolean adjustRunningTasksCount(EcsCluster cluster, int delta) {
        synchronized (cluster) {
            int count = Math.max(0, cluster.getRunningTasksCount() + delta);
            boolean moved = count != cluster.getRunningTasksCount();
            cluster.setRunningTasksCount(count);
            return moved;
        }
    }

    /**
     * Launches one task on behalf of a service, stamping it with the service's ARN so later
     * reconciliation can recognize it as service-owned without trusting the caller-settable
     * {@code group}. This is the only path that sets {@code owningServiceArn}.
     */
    private EcsTask launchServiceTask(EcsCluster cluster, EcsServiceModel svc, Placement placement,
                                       String containerInstanceArn, String region) {
        // Read before the task definition: UpdateService sets it first, so a launch it overtakes is stamped stale.
        String deploymentId = deploymentId(svc);
        TaskDefinition taskDef = resolveTaskDefinitionOrThrow(svc.getTaskDefinition(), region);
        RunTaskRequest request = new RunTaskRequest();
        request.setCount(1);
        // AWS labels a service's tasks "service:<name>" and attributes them to the deployment.
        request.setGroup("service:" + svc.getServiceName());
        request.setStartedBy(deploymentId);
        request.setNetworkConfiguration(svc.getNetworkConfiguration());
        request.setPlatformVersion(svc.getPlatformVersion());
        request.setEnableExecuteCommand(svc.isEnableExecuteCommand());
        if (placement.capacityProviderName() != null) {
            request.setCapacityProviderStrategy(List.of(
                    new CapacityProviderStrategyItem(placement.capacityProviderName(), 1, 0)));
        } else {
            request.setLaunchType(placement.launchType());
        }
        if (EcsService.PROPAGATE_TAGS_SERVICE.equals(svc.getPropagateTags())) {
            request.setTags(svc.getTags());
        }
        if (PROPAGATE_TAGS_TASK_DEFINITION.equals(svc.getPropagateTags())) {
            request.setPropagateTags(PROPAGATE_TAGS_TASK_DEFINITION);
        }
        LaunchResult result = launchTasks(cluster, taskDef, request, containerInstanceArn,
                svc.getServiceArn(), region);
        if (result.tasks().isEmpty()) {
            String reason = result.failures().isEmpty()
                    ? FAILURE_REASON_ATTRIBUTE : result.failures().getFirst().reason();
            throw new AwsException("ClientException",
                    "No container instance could place the task: " + reason, 400);
        }
        EcsTask task = result.tasks().getFirst();
        task.setDeploymentId(deploymentId);
        return task;
    }

    /**
     * Whether a cluster has container instances registered to it; with none, EC2 placement keeps the
     * hostless launch it answered before container instances were considered.
     */
    private boolean hasRegisteredContainerInstances(EcsCluster cluster) {
        return clusterContainerInstances(cluster).stream()
                .anyMatch(ci -> STATUS_ACTIVE.equals(ci.getStatus()) || "DRAINING".equals(ci.getStatus()));
    }

    private List<ContainerInstance> clusterContainerInstances(EcsCluster cluster) {
        String prefix = containerInstanceKey(cluster.getClusterArn(), "");
        return containerInstances.entrySet().stream()
                .filter(e -> e.getKey().startsWith(prefix))
                .map(Map.Entry::getValue)
                .toList();
    }

    private static List<ContainerInstance> candidateInstances(List<ContainerInstance> active, String provider) {
        if (provider == null) {
            return active;
        }
        List<ContainerInstance> ofProvider = active.stream()
                .filter(ci -> provider.equals(ci.getCapacityProviderName()))
                .toList();
        if (!ofProvider.isEmpty()) {
            return ofProvider;
        }
        return active.stream()
                .filter(ci -> ci.getCapacityProviderName() == null || ci.getCapacityProviderName().isBlank())
                .toList();
    }

    /**
     * Places a task and takes its instance's capacity atomically under {@link #placementLock}: either the
     * chosen instance's ARN, or the failure reason and the instance that produced it.
     */
    private PlacementOutcome placeTaskLocked(EcsCluster cluster, Placement placement, PlacementRules rules,
                                             TaskDefinition taskDef, EcsTask task, String explicitInstanceArn) {
        List<PlacedWork> placed = placedWorkLocked(cluster.getClusterArn());
        if (explicitInstanceArn != null) {
            ContainerInstance instance = resolveContainerInstance(cluster.getClusterArn(), explicitInstanceArn);
            if (instance == null) {
                return PlacementOutcome.failed(explicitInstanceArn, FAILURE_REASON_MISSING);
            }
            return evaluateInstanceLocked(instance, rules, taskDef, task, placed, true);
        }
        List<ContainerInstance> instances = clusterContainerInstances(cluster);
        List<ContainerInstance> active = instances.stream()
                .filter(ci -> STATUS_ACTIVE.equals(ci.getStatus()))
                .toList();
        List<ContainerInstance> candidates = candidateInstances(active, placement.capacityProviderName());
        PlacementOutcome chosen = null;
        long lowestLoad = Long.MAX_VALUE;
        for (ContainerInstance instance : candidates) {
            PlacementOutcome outcome = evaluateInstanceLocked(instance, rules, taskDef, task, placed, false);
            if (outcome.containerInstanceArn() == null) {
                continue;
            }
            long load = loadOn(placed, instance.getContainerInstanceArn());
            if (chosen == null || load < lowestLoad) {
                chosen = outcome;
                lowestLoad = load;
            }
        }
        if (chosen != null) {
            return chosen;
        }
        List<ContainerInstance> diagnostic = candidates.isEmpty() ? instances : candidates;
        PlacementOutcome closest = null;
        int priority = -1;
        for (ContainerInstance instance : diagnostic) {
            PlacementOutcome outcome = evaluateInstanceLocked(instance, rules, taskDef, task, placed, false);
            if (outcome.containerInstanceArn() != null) {
                continue;
            }
            int rank = failurePriority(outcome.reason());
            if (rank > priority) {
                closest = outcome;
                priority = rank;
            }
        }
        return closest != null ? closest : PlacementOutcome.failed(null, FAILURE_REASON_ATTRIBUTE);
    }

    private PlacementOutcome evaluateInstanceLocked(ContainerInstance instance, PlacementRules rules,
                                                    TaskDefinition taskDef, EcsTask task, List<PlacedWork> placed,
                                                    boolean namedInstance) {
        String arn = instance.getContainerInstanceArn();
        if (!STATUS_ACTIVE.equals(instance.getStatus())
                && !(namedInstance && "DRAINING".equals(instance.getStatus()))) {
            String reason = namedInstance && STATUS_INACTIVE.equals(instance.getStatus())
                    ? FAILURE_REASON_INACTIVE : FAILURE_REASON_AGENT;
            return PlacementOutcome.failed(arn, reason);
        }
        if (!instance.isAgentConnected()) {
            return PlacementOutcome.failed(arn, FAILURE_REASON_AGENT);
        }
        if (!satisfiesTaskDefinition(instance, taskDef)) {
            return PlacementOutcome.failed(arn, FAILURE_REASON_ATTRIBUTE);
        }
        long running = runningWorkOn(placed, arn);
        List<String> groups = groupsOn(placed, arn);
        if (rules.memberOf().stream().anyMatch(query -> !query.matches(instance, running, groups))) {
            return PlacementOutcome.failed(arn, FAILURE_REASON_ATTRIBUTE, "memberOf constraint unsatisfied");
        }
        if (rules.distinctInstance() && groupHosted(placed, task.getGroup(), arn)) {
            return PlacementOutcome.failed(arn, FAILURE_REASON_ATTRIBUTE,
                    "distinctInstance constraint unsatisfied");
        }
        if (!cpuFits(instance, placed, task)) {
            return PlacementOutcome.failed(arn, FAILURE_REASON_CPU);
        }
        if (!memoryFits(instance, placed, task)) {
            return PlacementOutcome.failed(arn, FAILURE_REASON_MEMORY);
        }
        return PlacementOutcome.placed(arn);
    }

    private Failure publicationFailureLocked(EcsCluster cluster, TaskReservation reservation, boolean namedInstance) {
        if (reservation == null) {
            return null;
        }
        if (resolveClusterByArn(cluster.getClusterArn()) == null || !STATUS_ACTIVE.equals(cluster.getStatus())) {
            return new Failure(reservation.containerInstanceArn(),
                    namedInstance ? FAILURE_REASON_MISSING : FAILURE_REASON_AGENT, null);
        }
        ContainerInstance instance = resolveContainerInstance(cluster.getClusterArn(),
                reservation.containerInstanceArn());
        if (instance == null) {
            return new Failure(reservation.containerInstanceArn(),
                    namedInstance ? FAILURE_REASON_MISSING : FAILURE_REASON_AGENT, null);
        }
        boolean statusAllowed = STATUS_ACTIVE.equals(instance.getStatus())
                || (namedInstance && "DRAINING".equals(instance.getStatus()));
        if (!statusAllowed) {
            String reason = namedInstance && STATUS_INACTIVE.equals(instance.getStatus())
                    ? FAILURE_REASON_INACTIVE : FAILURE_REASON_AGENT;
            return new Failure(reservation.containerInstanceArn(), reason, null);
        }
        if (!instance.isAgentConnected()) {
            return new Failure(reservation.containerInstanceArn(), FAILURE_REASON_AGENT, null);
        }
        return null;
    }

    private static boolean satisfiesTaskDefinition(ContainerInstance instance, TaskDefinition taskDef) {
        if (taskDef.getRequiresAttributes() != null) {
            for (Attribute required : taskDef.getRequiresAttributes()) {
                Attribute found = attributeOf(instance, required.name());
                if (found == null) {
                    return false;
                }
                if (required.value() != null
                        && (found.value() == null || !required.value().equalsIgnoreCase(found.value()))) {
                    return false;
                }
            }
        }
        RuntimePlatform platform = taskDef.getRuntimePlatform();
        if (platform != null && platform.cpuArchitecture() != null && !platform.cpuArchitecture().isBlank()) {
            Attribute architecture = attributeOf(instance, CPU_ARCHITECTURE_ATTRIBUTE);
            if (architecture == null || architecture.value() == null
                    || !platform.cpuArchitecture().equalsIgnoreCase(architecture.value())) {
                return false;
            }
        }
        return true;
    }

    private static int failurePriority(String reason) {
        if (FAILURE_REASON_MEMORY.equals(reason)) {
            return 5;
        }
        if (FAILURE_REASON_CPU.equals(reason)) {
            return 4;
        }
        if (FAILURE_REASON_ATTRIBUTE.equals(reason)) {
            return 3;
        }
        if (FAILURE_REASON_AGENT.equals(reason)) {
            return 2;
        }
        return 1;
    }

    private List<PlacedWork> placedWorkLocked(String clusterArn) {
        List<PlacedWork> work = new ArrayList<>();
        for (EcsTask placed : tasks.values()) {
            if (!clusterArn.equals(placed.getClusterArn()) || placed.getContainerInstanceArn() == null) {
                continue;
            }
            if (TaskStatus.STOPPED.name().equals(placed.getLastStatus())) {
                continue;
            }
            work.add(new PlacedWork(placed.getContainerInstanceArn(), placed.getGroup(),
                    placed.getDesiredStatus(), placed.getReservedCpu(), placed.getReservedMemory()));
        }
        for (TaskReservation reservation : taskReservations) {
            if (clusterArn.equals(reservation.clusterArn())) {
                work.add(new PlacedWork(reservation.containerInstanceArn(), reservation.group(),
                        reservation.desiredStatus(), reservation.reservedCpu(), reservation.reservedMemory()));
            }
        }
        return work;
    }

    private static long runningWorkOn(List<PlacedWork> placed, String instanceArn) {
        return placed.stream()
                .filter(work -> instanceArn.equals(work.containerInstanceArn()))
                .filter(work -> TaskStatus.RUNNING.name().equals(work.desiredStatus()))
                .count();
    }

    private static List<String> groupsOn(List<PlacedWork> placed, String instanceArn) {
        return placed.stream()
                .filter(work -> instanceArn.equals(work.containerInstanceArn()))
                .map(PlacedWork::group)
                .toList();
    }

    private static boolean groupHosted(List<PlacedWork> placed, String group, String instanceArn) {
        return placed.stream().anyMatch(work -> instanceArn.equals(work.containerInstanceArn())
                && Objects.equals(group, work.group())
                && !TaskStatus.STOPPED.name().equals(work.desiredStatus()));
    }

    private static long loadOn(List<PlacedWork> placed, String instanceArn) {
        return placed.stream().filter(work -> instanceArn.equals(work.containerInstanceArn())).count();
    }

    private static boolean cpuFits(ContainerInstance instance, List<PlacedWork> placed, EcsTask task) {
        return remaining(instance, placed, "CPU").map(left -> left >= task.getReservedCpu()).orElse(true);
    }

    private static boolean memoryFits(ContainerInstance instance, List<PlacedWork> placed, EcsTask task) {
        return remaining(instance, placed, "MEMORY").map(left -> left >= task.getReservedMemory()).orElse(true);
    }

    private static Attribute attributeOf(ContainerInstance instance, String name) {
        if (instance.getAttributes() == null) {
            return null;
        }
        for (Attribute attribute : instance.getAttributes()) {
            if (name.equals(attribute.name())) {
                return attribute;
            }
        }
        return null;
    }

    private static String attributeValue(ContainerInstance instance, String name) {
        Attribute attribute = attributeOf(instance, name);
        return attribute == null || attribute.value() == null ? "" : attribute.value();
    }

    /** What is left of one of an instance's registered integer resources once its placed tasks' reservations are taken. */
    private static Optional<Long> remaining(ContainerInstance instance, List<PlacedWork> placed, String resource) {
        Optional<Long> registered = integerResource(instance.getRegisteredResources(), resource);
        if (registered.isEmpty()) {
            return registered;
        }
        long reserved = placed.stream()
                .filter(work -> instance.getContainerInstanceArn().equals(work.containerInstanceArn()))
                .mapToLong(work -> "CPU".equals(resource) ? work.reservedCpu() : work.reservedMemory())
                .sum();
        return Optional.of(registered.get() - reserved);
    }

    private void releaseReservation(TaskReservation reservation) {
        synchronized (placementLock) {
            releaseReservationLocked(reservation);
        }
    }

    private void releaseReservationLocked(TaskReservation reservation) {
        if (reservation == null) {
            return;
        }
        for (int index = 0; index < taskReservations.size(); index++) {
            if (taskReservations.get(index) == reservation) {
                taskReservations.remove(index);
                return;
            }
        }
    }

    private static Optional<Long> integerResource(List<Map<String, Object>> resources, String name) {
        if (resources == null) {
            return Optional.empty();
        }
        for (Map<String, Object> resource : resources) {
            if (name.equals(resource.get("name")) && resource.get("integerValue") instanceof Number value) {
                return Optional.of(value.longValue());
            }
        }
        return Optional.empty();
    }

    /**
     * An instance's {@code remainingResources}: its registered resources, with the CPU and memory its running and
     * pending tasks reserve taken off, as ECS reports them.
     */
    List<Map<String, Object>> remainingResources(ContainerInstance instance) {
        List<Map<String, Object>> registered = instance.getRegisteredResources();
        if (registered == null) {
            return instance.getRemainingResources();
        }
        List<PlacedWork> placed = tasks.values().stream()
                .filter(t -> instance.getContainerInstanceArn().equals(t.getContainerInstanceArn()))
                .filter(t -> !TaskStatus.STOPPED.name().equals(t.getLastStatus()))
                .map(t -> new PlacedWork(t.getContainerInstanceArn(), t.getGroup(), t.getDesiredStatus(),
                        t.getReservedCpu(), t.getReservedMemory()))
                .toList();
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> resource : registered) {
            Object name = resource.get("name");
            if (("CPU".equals(name) || "MEMORY".equals(name)) && resource.get("integerValue") instanceof Number) {
                Map<String, Object> left = new LinkedHashMap<>(resource);
                left.put("integerValue", remaining(instance, placed, (String) name).orElseThrow());
                result.add(left);
            } else {
                result.add(resource);
            }
        }
        return result;
    }

    /**
     * Records the CPU units and MiB a task holds on its instance: the task-level size when it has one, otherwise
     * the sum over its containers of {@code cpu} and of {@code memoryReservation}, or {@code memory} without one,
     * each as the request's container overrides leave it.
     */
    private void reserveResources(EcsTask task, TaskDefinition taskDef, RunTaskRequest request) {
        int cpu = 0;
        int memory = 0;
        Map<String, ContainerOverride> overrides = new HashMap<>();
        if (request.getContainerOverrides() != null) {
            request.getContainerOverrides().forEach(o -> overrides.put(o.getName(), o));
        }
        for (ContainerDefinition def : taskDef.getContainerDefinitions()) {
            ContainerOverride o = overrides.get(def.getName());
            cpu += firstNonNull(o == null ? null : o.getCpu(), def.getCpu());
            memory += firstNonNull(o == null ? null : o.getMemoryReservation(), def.getMemoryReservation(),
                    o == null ? null : o.getMemory(), def.getMemory());
        }
        int taskCpu = task.getCpu() == null ? -1 : parseCpu(task.getCpu());
        int taskMemory = task.getMemory() == null ? -1 : parseMemory(task.getMemory());
        task.setReservedCpu(taskCpu > 0 ? taskCpu : cpu);
        task.setReservedMemory(taskMemory > 0 ? taskMemory : memory);
    }

    private static int firstNonNull(Integer... values) {
        for (Integer value : values) {
            if (value != null) {
                return value;
            }
        }
        return 0;
    }

    /** The architecture a task reports: its container instance's, or the host's when it runs on none. */
    private String taskCpuArchitecture(EcsCluster cluster, String containerInstanceArn) {
        if (containerInstanceArn != null) {
            ContainerInstance instance = resolveContainerInstance(cluster.getClusterArn(), containerInstanceArn);
            if (instance != null) {
                String architecture = attributeValue(instance, CPU_ARCHITECTURE_ATTRIBUTE);
                if (!architecture.isEmpty()) {
                    return architecture;
                }
            }
        }
        return hostCpuArchitecture();
    }

    /**
     * The placement rules a launch applies: the {@code memberOf} constraints of the task definition and the
     * request, and whether the request asks for {@code distinctInstance}. A constraint ECS does not define is
     * refused, as is an expression outside what {@link EcsClusterQuery} reads.
     */
    private static PlacementRules placementRules(TaskDefinition taskDef, RunTaskRequest request) {
        List<Object> constraints = new ArrayList<>(rawPlacementConstraints(taskDef.getUnparsed()));
        if (request.getPlacementConstraints() != null) {
            constraints.addAll(request.getPlacementConstraints());
        }
        List<EcsClusterQuery> memberOf = new ArrayList<>();
        boolean distinctInstance = false;
        for (Object item : constraints) {
            if (!(item instanceof Map<?, ?> constraint)) {
                throw new AwsException("InvalidParameterException",
                        "Invalid placement constraint: " + item, 400);
            }
            Object type = constraint.get("type");
            if ("memberOf".equals(type)) {
                Object expression = constraint.get("expression");
                memberOf.add(EcsClusterQuery.parse(expression instanceof String text ? text : null));
            } else if ("distinctInstance".equals(type)) {
                distinctInstance = true;
            } else {
                throw new AwsException("InvalidParameterException",
                        "Invalid placement constraint type: " + type, 400);
            }
        }
        return new PlacementRules(memberOf, distinctInstance);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> rawPlacementConstraints(Map<String, Object> unparsed) {
        Object raw = unparsed == null ? null : unparsed.get("placementConstraints");
        if (raw == null) {
            return List.of();
        }
        if (!(raw instanceof List<?> list)) {
            throw new AwsException("InvalidParameterException", "Invalid placement constraints: " + raw, 400);
        }
        List<Map<String, Object>> constraints = new ArrayList<>();
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> map)) {
                throw new AwsException("InvalidParameterException", "Invalid placement constraint: " + item, 400);
            }
            constraints.add((Map<String, Object>) map);
        }
        return constraints;
    }

    private record PlacementRules(List<EcsClusterQuery> memberOf, boolean distinctInstance) {
        static final PlacementRules NONE = new PlacementRules(List.of(), false);
    }

    private record PlacementOutcome(String containerInstanceArn, String failureArn, String reason, String detail) {
        static PlacementOutcome placed(String arn) {
            return new PlacementOutcome(arn, null, null, null);
        }

        static PlacementOutcome failed(String arn, String reason) {
            return new PlacementOutcome(null, arn, reason, null);
        }

        static PlacementOutcome failed(String arn, String reason, String detail) {
            return new PlacementOutcome(null, arn, reason, detail);
        }
    }

    private record TaskReservation(String clusterArn, String containerInstanceArn, String group,
                                   String desiredStatus, int reservedCpu, int reservedMemory) {
    }

    private record PlacedWork(String containerInstanceArn, String group, String desiredStatus,
                              int reservedCpu, int reservedMemory) {
    }

    /** Where a task runs: a launch type, or the capacity provider that chose one for it. */
    private record Placement(LaunchType launchType, String capacityProviderName) {}

    /** Fill provider deficits for the current deployment, without counting tasks it is replacing. */
    private List<Placement> serviceTaskPlacements(EcsServiceModel svc, List<EcsTask> currentTasks, int count) {
        List<CapacityProviderStrategyItem> strategy = svc.getCapacityProviderStrategy();
        if (strategy == null || strategy.isEmpty()) {
            return Collections.nCopies(count, new Placement(svc.getLaunchType(), null));
        }
        Map<String, Integer> existing = new HashMap<>();
        for (EcsTask task : currentTasks) {
            existing.merge(task.getCapacityProviderName(), 1, Integer::sum);
        }
        List<Placement> missing = new ArrayList<>();
        for (Placement placement : distribute(strategy, svc.getDesiredCount(),
                regionResolver.regionOf(svc.getServiceArn()))) {
            int running = existing.getOrDefault(placement.capacityProviderName(), 0);
            if (running > 0) {
                existing.put(placement.capacityProviderName(), running - 1);
            } else {
                missing.add(placement);
                if (missing.size() == count) {
                    break;
                }
            }
        }
        return missing;
    }

    /**
     * Decides where each of {@code count} tasks runs, in request order.
     *
     * <p>A capacity provider strategy wins over a launch type (the two are mutually exclusive on
     * the wire), and an absent strategy falls back to the cluster's default one. With neither,
     * the task keeps Floci's FARGATE default: a local cluster has no container instances, so EC2
     * would have nowhere to place it.
     */
    private List<Placement> resolvePlacements(EcsCluster cluster, RunTaskRequest request, int count) {
        List<CapacityProviderStrategyItem> strategy = request.getCapacityProviderStrategy();
        if (strategy != null && !strategy.isEmpty() && request.getLaunchType() != null) {
            throw new AwsException("InvalidParameterException",
                    "You cannot specify both a launch type and a capacity provider strategy in the "
                            + "same request. Specify only one.", 400);
        }
        if ((strategy == null || strategy.isEmpty()) && request.getLaunchType() == null) {
            strategy = clusterDefaultStrategy(cluster);
        }
        if (strategy == null || strategy.isEmpty()) {
            LaunchType launchType = request.getLaunchType() != null ? request.getLaunchType() : LaunchType.FARGATE;
            return Collections.nCopies(count, new Placement(launchType, null));
        }
        return distribute(strategy, count, regionResolver.regionOf(cluster.getClusterArn()));
    }

    /** The cluster's {@code defaultCapacityProviderStrategy}, which is stored as raw JSON. */
    private List<CapacityProviderStrategyItem> clusterDefaultStrategy(EcsCluster cluster) {
        List<Map<String, Object>> raw = cluster.getDefaultCapacityProviderStrategy();
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<CapacityProviderStrategyItem> result = new ArrayList<>();
        for (Map<String, Object> entry : raw) {
            Object provider = entry.get("capacityProvider");
            if (provider == null) {
                continue;
            }
            result.add(new CapacityProviderStrategyItem(provider.toString(),
                    intValue(entry.get("weight")), intValue(entry.get("base"))));
        }
        return result;
    }

    private static int intValue(Object value) {
        return value instanceof Number number ? number.intValue() : 0;
    }

    /**
     * Checks a strategy against the bounds the ECS model puts on it: at most twenty providers,
     * each entry's {@code weight} between 0 and 1,000 and its {@code base} between 0 and 100,000,
     * and only one entry carrying a base.
     *
     * <p>A provider weighing 0 places nothing beyond its base, so a strategy of several providers
     * that all weigh 0 has nowhere to put the tasks no base covers and the model has RunTask and
     * CreateService fail on it. A lone entry weighing 0 is left alone: the model scopes that rule
     * to a strategy naming more than one provider.
     */
    private void validateCapacityProviderStrategy(List<CapacityProviderStrategyItem> strategy, String region) {
        if (strategy.size() > MAX_CAPACITY_PROVIDERS_PER_STRATEGY) {
            throw new AwsException("InvalidParameterException",
                    "A capacity provider strategy can contain a maximum of "
                            + MAX_CAPACITY_PROVIDERS_PER_STRATEGY + " capacity providers.", 400);
        }
        for (CapacityProviderStrategyItem item : strategy) {
            if (item.weight() < 0 || item.weight() > MAX_CAPACITY_PROVIDER_WEIGHT) {
                throw new AwsException("InvalidParameterException",
                        "The weight of a capacity provider strategy entry must be between 0 and "
                                + MAX_CAPACITY_PROVIDER_WEIGHT + ".", 400);
            }
            if (item.base() < 0 || item.base() > MAX_CAPACITY_PROVIDER_BASE) {
                throw new AwsException("InvalidParameterException",
                        "The base of a capacity provider strategy entry must be between 0 and "
                                + MAX_CAPACITY_PROVIDER_BASE + ".", 400);
            }
        }
        if (strategy.stream().filter(item -> item.base() > 0).count() > 1) {
            throw new AwsException("InvalidParameterException",
                    "Only one capacity provider in a capacity provider strategy can have a base defined.", 400);
        }
        if (strategy.size() > 1 && strategy.stream().allMatch(item -> item.weight() == 0)) {
            throw new AwsException("InvalidParameterException",
                    "At least one capacity provider in a capacity provider strategy must have a "
                            + "weight greater than zero.", 400);
        }
        strategy.forEach(item -> requireCapacityProvider(item.capacityProvider(), region));
    }

    /**
     * Spreads {@code count} tasks over a strategy the way ECS does: the single entry that declares
     * a {@code base} is filled first, then whatever is left is split by weight. Leftovers from the
     * integer split go to the heaviest entries, so a 1:1 strategy with an odd count still places
     * every task.
     */
    private List<Placement> distribute(List<CapacityProviderStrategyItem> strategy, int count, String region) {
        validateCapacityProviderStrategy(strategy, region);

        List<Placement> placements = new ArrayList<>();
        for (CapacityProviderStrategyItem item : strategy) {
            for (int i = 0; i < item.base() && placements.size() < count; i++) {
                placements.add(placementFor(item.capacityProvider()));
            }
        }
        int remaining = count - placements.size();
        if (remaining <= 0) {
            return placements;
        }
        int totalWeight = strategy.stream().mapToInt(CapacityProviderStrategyItem::weight).sum();
        if (totalWeight <= 0) {
            // Validation already rejected a multi-entry strategy whose weights are all 0, so the
            // only way to get here is a lone entry that carries no weight: it is the one provider
            // the request named, and the tasks its base did not cover go on it.
            for (int i = 0; i < remaining; i++) {
                placements.add(placementFor(strategy.getFirst().capacityProvider()));
            }
            return placements;
        }
        int[] shares = new int[strategy.size()];
        int assigned = 0;
        for (int i = 0; i < strategy.size(); i++) {
            shares[i] = remaining * strategy.get(i).weight() / totalWeight;
            assigned += shares[i];
        }
        List<Integer> byWeightDescending = new ArrayList<>();
        for (int i = 0; i < strategy.size(); i++) {
            byWeightDescending.add(i);
        }
        byWeightDescending.sort(Comparator.comparingInt((Integer i) -> strategy.get(i).weight()).reversed());
        for (int i = 0; assigned < remaining; i++) {
            shares[byWeightDescending.get(i % byWeightDescending.size())]++;
            assigned++;
        }
        for (int i = 0; i < strategy.size(); i++) {
            for (int placed = 0; placed < shares[i]; placed++) {
                placements.add(placementFor(strategy.get(i).capacityProvider()));
            }
        }
        return placements;
    }

    /** FARGATE and FARGATE_SPOT place Fargate tasks; any other provider is backed by an ASG. */
    private static Placement placementFor(String capacityProvider) {
        LaunchType launchType = FARGATE_CAPACITY_PROVIDERS.contains(capacityProvider)
                ? LaunchType.FARGATE : LaunchType.EC2;
        return new Placement(launchType, capacityProvider);
    }

    /** Accepts the two built-in Fargate providers, in every region, and any the region's own CreateCapacityProvider made. */
    private void requireCapacityProvider(String name, String region) {
        if (name == null || name.isBlank()) {
            throw new AwsException("InvalidParameterException",
                    "A capacity provider strategy entry must name a capacity provider.", 400);
        }
        if (!FARGATE_CAPACITY_PROVIDERS.contains(name) && findActiveCapacityProvider(name, region) == null) {
            throw new AwsException("ClientException",
                    "The specified capacity provider '" + name + "' was not found. "
                            + "Specify a valid capacity provider and try again.", 400);
        }
    }

    /** An awsvpc task cannot be placed without the subnets its ENI goes into. */
    private static void validateLaunchNetworking(TaskDefinition taskDef, NetworkConfiguration networkConfiguration) {
        if (taskDef.getNetworkMode() != NetworkMode.awsvpc) {
            return;
        }
        boolean hasSubnets = networkConfiguration != null
                && networkConfiguration.getAwsvpcConfiguration() != null
                && networkConfiguration.getAwsvpcConfiguration().getSubnets() != null
                && !networkConfiguration.getAwsvpcConfiguration().getSubnets().isEmpty();
        if (!hasSubnets) {
            throw new AwsException("InvalidParameterException",
                    "Network Configuration must be provided when networkMode 'awsvpc' is specified.", 400);
        }
    }

    private static String effectiveCpu(TaskDefinition taskDef, RunTaskRequest request) {
        TaskOverride overrides = request.getOverrides();
        if (overrides != null && overrides.getCpu() != null) {
            return overrides.getCpu();
        }
        return taskDef.getCpu();
    }

    private static String effectiveMemory(TaskDefinition taskDef, RunTaskRequest request) {
        TaskOverride overrides = request.getOverrides();
        if (overrides != null && overrides.getMemory() != null) {
            return overrides.getMemory();
        }
        return taskDef.getMemory();
    }

    /**
     * The architecture a task reports running on. A task definition's {@code runtimePlatform} does
     * not move it anywhere: every local task runs on the host, so the host's architecture is what
     * the attribute says.
     */
    private static String hostCpuArchitecture() {
        String architecture = System.getProperty("os.arch", "");
        return switch (architecture) {
            case "aarch64", "arm64" -> "arm64";
            default -> "x86_64";
        };
    }

    /**
     * Stamps the Fargate platform members. {@code LATEST} resolves to a concrete version the way
     * AWS resolves it, since a client that asked for LATEST still reads back the version it got.
     * An EC2 task has neither member.
     */
    private static void applyPlatform(EcsTask task, TaskDefinition taskDef, RunTaskRequest request) {
        if (task.getLaunchType() != LaunchType.FARGATE) {
            return;
        }
        String requested = request.getPlatformVersion();
        task.setPlatformVersion(requested == null || requested.isBlank() || PLATFORM_VERSION_LATEST.equals(requested)
                ? DEFAULT_PLATFORM_VERSION : requested);
        task.setPlatformFamily(platformFamilyOf(taskDef));
        TaskOverride overrides = request.getOverrides();
        EphemeralStorage ephemeralStorage = overrides != null && overrides.getEphemeralStorage() != null
                ? overrides.getEphemeralStorage() : taskDef.getEphemeralStorage();
        task.setEphemeralStorage(ephemeralStorage != null
                ? ephemeralStorage : new EphemeralStorage(EphemeralStorage.DEFAULT_SIZE_IN_GIB));
    }

    public EcsTask stopTask(String clusterRef, String taskRef, String reason, String region) {
        return stopTask(clusterRef, taskRef, reason, STOP_CODE_USER_INITIATED, region);
    }

    /**
     * @param stopCode why the task is going away, as the {@code stopCode} AWS reports: a caller's
     *                 StopTask is {@code UserInitiated}, anything the reconciler decides is
     *                 {@code ServiceSchedulerInitiated}.
     */
    private EcsTask stopTask(String clusterRef, String taskRef, String reason, String stopCode, String region) {
        EcsTask task = resolveTaskOrThrow(taskRef, region);
        while (true) {
            CompletableFuture<Void> running;
            synchronized (task) {
                running = taskStops.get(task.getTaskArn());
                if (running == null) {
                    return stopTaskLocked(task, reason, stopCode, region, false);
                }
            }
            // The service scheduler is already stopping it. Waiting for that stop, outside the
            // monitor it lands under, answers as a stop queued behind another always has: with the
            // task STOPPED, or by retrying a stop that failed. A stop that failed can be retried by
            // a tick before this thread takes the monitor back, so that retry is waited for too.
            running.join();
        }
    }

    /** A stop the service scheduler decides on, whose Docker side runs in the background. */
    private void stopServiceTask(EcsTask task, String reason, String region) {
        synchronized (task) {
            stopTaskLocked(task, reason, STOP_CODE_SERVICE_SCHEDULER_INITIATED, region, true);
        }
    }

    private void stopServiceTaskIfUnprotected(EcsTask task, String reason, String region) {
        synchronized (task) {
            if (!isTaskProtected(task, clock.instant())) {
                stopTaskLocked(task, reason, STOP_CODE_SERVICE_SCHEDULER_INITIATED, region, true);
            }
        }
    }

    /**
     * @param inBackground run the Docker stop on the task stopper and return with the task still
     *                     STOPPING, as the reconciler must (see {@link #stopInBackground}); otherwise
     *                     run it on this thread and return once it has landed, as StopTask does
     */
    private EcsTask stopTaskLocked(EcsTask task, String reason, String stopCode, String region,
                                   boolean inBackground) {
        if (TaskStatus.STOPPED.name().equals(task.getLastStatus())) {
            return task;
        }
        if (TaskStatus.PROVISIONING.name().equals(task.getLastStatus())
                || TaskStatus.PENDING.name().equals(task.getLastStatus())) {
            // Still launching. AWS answers with the stop recorded and the task where it was; the
            // launch lands it, before starting anything or, once Docker has started it, by stopping it.
            task.setDesiredStatus(TaskStatus.STOPPED.name());
            task.setStoppingAt(Instant.now());
            task.setStoppedReason(reason != null ? reason : "Stopped by user");
            task.setStopCode(stopCode);
            task.bumpVersion();
            return task;
        }
        boolean deactivating = TaskStatus.DEACTIVATING.name().equals(task.getLastStatus());
        if (!deactivating && !TaskStatus.STOPPING.name().equals(task.getLastStatus())) {
            task.setDesiredStatus(TaskStatus.STOPPED.name());
            task.setStoppedReason(reason != null ? reason : "Stopped by user");
            task.setStopCode(stopCode);
            Duration drain = deregisterTaskFromLoadBalancers(task, region);
            deregisterTaskFromServiceDiscovery(task, region);
            if (inBackground && !drain.isZero() && !STOP_CODE_ESSENTIAL_CONTAINER_EXITED.equals(stopCode)) {
                // As on AWS, the task stays DEACTIVATING, serving its in-flight requests, until its
                // targets have drained; the first reconciliation tick after that stops it.
                task.setLastStatus(TaskStatus.DEACTIVATING.name());
                task.setTargetsDrainedAt(clock.instant().plus(drain));
                task.bumpVersion();
                return task;
            }
        } else if (deactivating && inBackground && task.getTargetsDrainedAt() != null
                && clock.instant().isBefore(task.getTargetsDrainedAt())) {
            return task; // StopTask does not wait for the drain
        }
        if (!TaskStatus.STOPPING.name().equals(task.getLastStatus())) {
            task.setLastStatus(TaskStatus.STOPPING.name());
            task.setStoppingAt(Instant.now());
            task.bumpVersion();
        }

        if (!dockerMode) {
            markTaskStopped(task, Map.of(), Map.of(), region);
            return task;
        }
        if (taskStops.containsKey(task.getTaskArn())) {
            return task; // the stop already running for it lands it
        }
        EcsTaskHandle handle = taskHandles.get(task.getTaskArn());
        if (handle == null) {
            handle = recoverTaskHandle(task, region);
            if (handle == null) {
                LOG.warnv("Cannot stop ECS task {0}: no Docker container IDs are available", task.getTaskArn());
                return task;
            }
        }
        if (inBackground) {
            stopInBackground(task, handle, region);
            return task;
        }
        Map<String, Integer> exitCodes;
        try {
            exitCodes = containerManager.stopTaskAndCollectExitCodes(handle);
        } catch (Exception e) {
            LOG.warnv(e, "Could not stop ECS task {0}; retrying on the next reconciliation tick",
                    task.getTaskArn());
            return task;
        }
        landDockerStop(task, handle, exitCodes, region);
        return task;
    }

    /**
     * Hands a task's Docker stop to the task stopper. The stop waits out each container's
     * {@code stopTimeout}, up to two minutes a container; run on the reconciler thread, it held up
     * every other task and service for that long, one slow task after another. The task is
     * already STOPPING and deregistered; the stop lands it STOPPED once Docker is done, or leaves
     * it STOPPING for a later tick to retry, as a failed stop always has. {@link #taskStops} keeps
     * the ticks in between from starting it again. Called holding the task's monitor, which the
     * stop takes only to land: nothing holds it while Docker works.
     */
    private void stopInBackground(EcsTask task, EcsTaskHandle handle, String region) {
        String taskArn = task.getTaskArn();
        String accountId = taskAccountId(taskArn);
        CompletableFuture<Void> stop = new CompletableFuture<>();
        // Recorded before it can run, so its own removal below always comes after this.
        taskStops.put(taskArn, stop);
        try {
            taskStopper.execute(() -> {
                try {
                    // A stopper thread has no request context, and account-aware storage reads the
                    // account from it.
                    RequestScopes.runAs(accountId, () -> runBackgroundStop(task, handle, region));
                } catch (RuntimeException e) {
                    LOG.warnv(e, "Could not finish stopping ECS task {0}: {1}", taskArn, e.getMessage());
                } finally {
                    taskStops.remove(taskArn, stop);
                    stop.complete(null);
                }
            });
        } catch (RejectedExecutionException e) {
            // Only while a container teardown has the stopper shut down. The task keeps its handle,
            // so that teardown, or the first tick after a reset, stops it instead.
            taskStops.remove(taskArn, stop);
            stop.complete(null);
            LOG.debugv("ECS task stopper is shut down, leaving task {0} STOPPING: {1}", taskArn, e.getMessage());
        }
    }

    /** The task stopper's half of {@link #stopInBackground}: the Docker stop, then its landing. */
    private void runBackgroundStop(EcsTask task, EcsTaskHandle handle, String region) {
        Map<String, Integer> exitCodes;
        try {
            exitCodes = containerManager.stopTaskAndCollectExitCodes(handle);
        } catch (Exception e) {
            LOG.warnv(e, "Could not stop ECS task {0}; retrying on the next reconciliation tick",
                    task.getTaskArn());
            return;
        }
        synchronized (task) {
            // Nothing else takes a task out of STOPPING while its stop runs here; checked all the
            // same, so a stop can never land a task twice.
            if (TaskStatus.STOPPING.name().equals(task.getLastStatus())) {
                landDockerStop(task, handle, exitCodes, region);
            }
        }
    }

    /**
     * Lands a Docker stop that came back: STOPPED once every container is gone, still STOPPING
     * otherwise, for a later reconciliation tick to retry. Called holding the task's monitor.
     */
    private void landDockerStop(EcsTask task, EcsTaskHandle handle, Map<String, Integer> exitCodes,
                                String region) {
        if (exitCodes.size() != handle.getContainerIds().size()
                || !handle.allContainersRemoved()) {
            LOG.warnv("ECS task {0} still has containers pending removal; retrying on the next reconciliation tick",
                    task.getTaskArn());
            return;
        }
        taskHandles.remove(task.getTaskArn(), handle);
        retainPendingCleanupHandle(task.getTaskArn(), handle);
        markTaskStopped(task, exitCodes, handle.getFinishedAt(), region);
    }

    /** The STOPPED half of a stop, with what Docker reported about each container. */
    private void markTaskStopped(EcsTask task, Map<String, Integer> exitCodes, Map<String, Instant> finishedAt,
                                 String region) {
        task.setLastStatus(TaskStatus.STOPPED.name());
        task.setStoppedAt(Instant.now());
        task.setExecutionStoppedAt(Instant.now());
        task.bumpVersion();
        containerManager.releaseTaskNetwork(task, region);
        lbRegistrar.releaseInstancePorts(task.getTaskArn());
        if (task.getContainers() != null) {
            task.getContainers().forEach(c -> {
                c.setLastStatus("STOPPED");
                Integer code = exitCodes.get(c.getName());
                if (code != null) {
                    c.setExitCode(code);
                }
                Instant finished = finishedAt.get(c.getName());
                if (finished != null) {
                    c.setFinishedAt(finished);
                }
            });
        }

        EcsCluster cluster = resolveClusterByArn(task.getClusterArn());
        if (cluster != null && adjustRunningTasksCount(cluster, -1)) {
            persistCluster(region, cluster);
        }

        LOG.infov("Stopped ECS task: {0}", task.getTaskArn());
        if (eventPublisher != null) {
            eventPublisher.emitTaskLadder(task, TaskStatus.RUNNING, TaskStatus.STOPPED, region);
        }
    }

    /** Registers a freshly-started task's containers as ELBv2 targets if its service is load-balanced. */
    private void registerTaskWithLoadBalancers(EcsTask task, EcsCluster cluster, String region) {
        EcsServiceModel svc = owningService(task, cluster);
        if (svc != null && !svc.getLoadBalancers().isEmpty()) {
            ContainerInstance instance = task.getContainerInstanceArn() == null ? null
                    : resolveContainerInstance(cluster.getClusterArn(), task.getContainerInstanceArn());
            lbRegistrar.registerTask(task, svc, instance != null ? instance.getEc2InstanceId() : null, region);
        }
    }

    /**
     * Registers a freshly-started task in Cloud Map if its service declared service registries or offers Service
     * Connect endpoints.
     */
    private void registerTaskForServiceDiscovery(EcsTask task, EcsCluster cluster, String region) {
        if (discoveryRegistrar == null) {
            return;
        }
        EcsServiceModel svc = owningService(task, cluster);
        if (svc == null) {
            return;
        }
        TaskDefinition taskDefinition = findTaskDefinition(task.getTaskDefinitionArn(), region);
        if (discoveryRegistrar.registersTasks(svc, taskDefinition)) {
            discoveryRegistrar.registerTask(task, svc, taskDefinition, region);
            refreshServiceConnectTargets(task.getServiceDiscoveryServiceIds());
        }
    }

    /**
     * The Service Connect client aliases a task of the service {@code serviceArn} resolves, those of every endpoint in
     * the namespace it joined; null for a service without Service Connect.
     */
    private List<ServiceConnectAlias> serviceConnectAliases(String serviceArn, String region) {
        EcsServiceModel svc = serviceByArn(serviceArn);
        if (discoveryRegistrar == null || svc == null || svc.getServiceConnectNamespaceArn() == null) {
            return null;
        }
        return discoveryRegistrar.clientAliases(svc.getServiceConnectNamespaceArn(), servicesInRegion(region), region);
    }

    /** The services of every cluster in {@code region}, INACTIVE ones included. */
    private List<EcsServiceModel> servicesInRegion(String region) {
        return services.entrySet().stream()
                .filter(e -> e.getKey().startsWith(region + "::"))
                .map(Map.Entry::getValue)
                .toList();
    }

    /**
     * Points the Service Connect proxies of the running tasks at the instances the Cloud Map services {@code
     * cloudMapServiceIds} have now, after ECS registered or deregistered some of them.
     */
    private void refreshServiceConnectTargets(Collection<String> cloudMapServiceIds) {
        if (!dockerMode || cloudMapServiceIds.isEmpty()) {
            return;
        }
        Set<String> changed = Set.copyOf(cloudMapServiceIds);
        for (EcsTask task : tasks.values()) {
            if (task.getServiceConnectAliases() != null && !TaskStatus.STOPPED.name().equals(task.getLastStatus())) {
                containerManager.refreshServiceConnectTargets(task, changed);
            }
        }
    }

    /**
     * Removes the load balancer targets and Cloud Map instances that point at a freshly-started
     * task's addresses but that no ECS task recorded, from every target group and Cloud Map service
     * an ECS service in the region names. Docker hands a dead container's address to the next
     * container it starts, so a registration its task never released, as one made by a Floci
     * version that kept no record, would otherwise route another service's traffic to this task.
     * Runs for every task, not only a service's: any container can take the address.
     */
    private void evictStaleRegistrationsAt(EcsTask task, String region) {
        Set<String> targetGroupArns = new LinkedHashSet<>();
        Set<String> cloudMapServiceIds = new LinkedHashSet<>();
        for (Map.Entry<String, EcsServiceModel> entry : services.entrySet()) {
            EcsServiceModel svc = entry.getValue();
            if (!region.equals(extractRegionFromServiceKey(entry.getKey())) || "INACTIVE".equals(svc.getStatus())) {
                continue;
            }
            for (EcsLoadBalancer lb : svc.getLoadBalancers()) {
                if (lb.getTargetGroupArn() != null && !lb.getTargetGroupArn().isBlank()) {
                    targetGroupArns.add(lb.getTargetGroupArn());
                }
            }
            if (discoveryRegistrar != null) {
                cloudMapServiceIds.addAll(discoveryRegistrar.cloudMapServiceIds(svc));
            }
        }
        if (targetGroupArns.isEmpty() && cloudMapServiceIds.isEmpty()) {
            return;
        }
        if (lbRegistrar != null && !targetGroupArns.isEmpty()) {
            lbRegistrar.evictUnrecordedTargets(task, targetGroupArns, targetAddresses(task), region);
        }
        if (discoveryRegistrar != null && !cloudMapServiceIds.isEmpty()) {
            refreshServiceConnectTargets(discoveryRegistrar.evictUnrecordedInstances(task, cloudMapServiceIds,
                    instanceAddresses(task, region), region));
        }
    }

    /**
     * The address and port pairs at which a load balancer target reaches a running task: each
     * container's address, on the ports its bindings declare. The ENI address is not among them,
     * since ECS registers no target at it and it is unique only within its VPC, and a target on a
     * port the task does not serve sends it nothing.
     */
    private Set<EcsTaskAddress> targetAddresses(EcsTask task) {
        Set<EcsTaskAddress> addresses = new LinkedHashSet<>();
        if (task.getContainers() == null) {
            return addresses;
        }
        for (Container container : task.getContainers()) {
            String host = containerManager.resolveContainerHost(container);
            if (host == null || host.isBlank() || container.getNetworkBindings() == null) {
                continue;
            }
            for (NetworkBinding binding : container.getNetworkBindings()) {
                int port = EcsTaskAddress.isLoopback(host) ? binding.hostPort() : binding.containerPort();
                addresses.add(new EcsTaskAddress(host, port));
            }
        }
        return addresses;
    }

    /**
     * The addresses at which a Cloud Map instance resolves to a running task: its ENI address,
     * within the task's VPC only, and each container's address on Docker, on any port since a
     * DNS answer carries none. A loopback address counts only on the task's host ports. An
     * awsvpc task's containers count at the address each holds on its Docker network, which is
     * where {@link EcsServiceDiscoveryRegistrar} registers them, even when Floci runs natively.
     */
    private Set<EcsTaskAddress> instanceAddresses(EcsTask task, String region) {
        Set<EcsTaskAddress> addresses = new LinkedHashSet<>();
        String eniAddress = task.getPrivateIpAddress();
        boolean awsvpc = eniAddress != null && !eniAddress.isBlank();
        if (awsvpc && !EcsTaskAddress.isLoopback(eniAddress)) {
            String vpcId = containerManager.taskVpcId(task, region);
            if (vpcId != null) {
                addresses.add(new EcsTaskAddress(eniAddress, null, vpcId));
            }
        }
        if (task.getContainers() == null) {
            return addresses;
        }
        for (Container container : task.getContainers()) {
            String host = awsvpc
                    ? containerManager.resolvePeerAddress(container).orElse(null)
                    : containerManager.resolveContainerHost(container);
            if (host == null || host.isBlank()) {
                continue;
            }
            if (!EcsTaskAddress.isLoopback(host)) {
                addresses.add(new EcsTaskAddress(host, null));
            } else if (container.getNetworkBindings() != null) {
                for (NetworkBinding binding : container.getNetworkBindings()) {
                    addresses.add(EcsTaskAddress.of(host, binding.hostPort()));
                }
            }
        }
        return addresses;
    }

    /**
     * Resolves the service that actually launched {@code task}, or {@code null} for a
     * caller-driven task. Keyed off the reconciler-stamped {@code owningServiceArn} rather than
     * the caller-supplied {@code group}, so a {@code RunTask} cannot name an unrelated service
     * and have its containers registered into that service's target groups.
     */
    private EcsServiceModel owningService(EcsTask task, EcsCluster cluster) {
        if (task.getOwningServiceArn() == null) {
            return null;
        }
        return services.values().stream()
                .filter(svc -> ownedBy(task, svc, cluster))
                .findFirst()
                .orElse(null);
    }

    /**
     * Deregisters a stopping task's containers from any ELBv2 target groups its service declared.
     *
     * @return how long those targets drain, as {@link EcsLoadBalancerRegistrar#deregisterTask} reports
     */
    private Duration deregisterTaskFromLoadBalancers(EcsTask task, String region) {
        // Gated on dockerMode for symmetry with the register hook (inside launchTasks'
        // dockerMode branch): mock-mode tasks have no containers and never registered.
        if (!dockerMode || task.getOwningServiceArn() == null) {
            return Duration.ZERO;
        }
        EcsCluster cluster = resolveClusterByArn(task.getClusterArn());
        if (cluster == null) {
            return Duration.ZERO;
        }
        EcsServiceModel svc = owningService(task, cluster);
        if (svc != null && !svc.getLoadBalancers().isEmpty()) {
            return lbRegistrar.deregisterTask(task, svc, region);
        }
        return Duration.ZERO;
    }

    /** Deregisters a stopping task from the Cloud Map services it actually joined. */
    private void deregisterTaskFromServiceDiscovery(EcsTask task, String region) {
        if (discoveryRegistrar == null || !dockerMode || task.getServiceDiscoveryServiceIds().isEmpty()) {
            return;
        }
        List<String> registered = List.copyOf(task.getServiceDiscoveryServiceIds());
        discoveryRegistrar.deregisterTask(task, region);
        refreshServiceConnectTargets(registered);
    }

    // ── ECS Exec ──────────────────────────────────────────────────────────────

    /** The resolved target of an {@code ExecuteCommand}, with the session the client connects to. */
    public record ExecuteCommandResult(EcsTask task, Container container, ExecSession session) {}

    /**
     * Opens an ECS Exec session against one of a task's containers.
     *
     * <p>The gate is the same as AWS's: the task must be running with execute-command enabled, and
     * the container must actually be there to exec into. The returned session carries a stream URL
     * and a single-use token, which {@code session-manager-plugin} then uses to open the data
     * channel.
     */
    public ExecuteCommandResult executeCommand(String clusterRef, String taskRef, String containerName,
                                                String command, boolean interactive, String region) {
        if (command == null || command.isBlank()) {
            throw new AwsException("InvalidParameterException",
                    "The command cannot be empty.", 400);
        }
        // ECS only ever opens interactive sessions, so a request that asks for anything else is
        // asking for something the API cannot do.
        if (!interactive) {
            throw new AwsException("InvalidParameterException",
                    "Amazon ECS only supports initiating interactive sessions, so you must specify "
                            + "true for the interactive parameter.", 400);
        }
        EcsCluster cluster = resolveClusterOrDefault(clusterRef, region);
        EcsTask task = resolveTaskOrThrow(taskRef, region);
        if (!cluster.getClusterArn().equals(task.getClusterArn())) {
            throw new AwsException("InvalidParameterException",
                    "The task " + task.getTaskArn() + " is not part of the cluster "
                            + cluster.getClusterArn() + ".", 400);
        }
        if (!TaskStatus.RUNNING.name().equals(task.getLastStatus())) {
            throw new AwsException("TargetNotConnectedException",
                    "The execute command failed because the task is not running.", 400);
        }
        if (!task.isEnableExecuteCommand()) {
            throw new AwsException("InvalidParameterException",
                    "The execute command failed because execute command was not enabled when the task "
                            + "was run or the execute command agent isn't running. Wait and try again "
                            + "or run a new task with execute command enabled and try again.", 400);
        }
        Container container = resolveExecContainer(task, containerName);
        if (container.getRuntimeId() == null || container.getRuntimeId().isBlank()) {
            throw new AwsException("TargetNotConnectedException",
                    "The execute command failed because the execute command agent is not running in "
                            + "container " + container.getName() + ".", 400);
        }
        ExecSession session = execSessions.create(task.getTaskArn(), task.getClusterArn(),
                container.getName(), container.getContainerArn(), container.getRuntimeId(),
                List.of("/bin/sh", "-c", command), interactive);
        LOG.infov("Opened an ECS Exec session on {0} container {1}", task.getTaskArn(), container.getName());
        return new ExecuteCommandResult(task, container, session);
    }

    private static Container resolveExecContainer(EcsTask task, String containerName) {
        List<Container> containers = task.getContainers() != null ? task.getContainers() : List.of();
        if (containers.isEmpty()) {
            throw new AwsException("TargetNotConnectedException",
                    "The execute command failed because the task has no running containers.", 400);
        }
        if (containerName == null || containerName.isBlank()) {
            if (containers.size() > 1) {
                throw new AwsException("InvalidParameterException",
                        "The task has more than one container, so the container to run the command "
                                + "in must be named.", 400);
            }
            return containers.getFirst();
        }
        return containers.stream()
                .filter(container -> containerName.equals(container.getName()))
                .findFirst()
                .orElseThrow(() -> new AwsException("InvalidParameterException",
                        "The container " + containerName + " is not part of the task.", 400));
    }

    /** The data channel URL for a caller without an HTTP request endpoint. */
    public String execStreamUrl(ExecSession session) {
        return execStreamUrl(session, null);
    }

    /** Uses the request's reachable endpoint, or configured base URL for non-HTTP callers. */
    public String execStreamUrl(ExecSession session, URI requestBaseUri) {
        URI endpoint = requestBaseUri != null ? requestBaseUri : URI.create(baseUrl);
        return UriBuilder.fromUri(endpoint)
                .scheme("https".equalsIgnoreCase(endpoint.getScheme()) ? "wss" : "ws")
                .path(DataChannelRouter.CHANNEL_PATH_PREFIX)
                .path(session.sessionId())
                .build().toString();
    }

    /** A container reached through the task metadata endpoint, with the task it belongs to. */
    public record MetadataTarget(EcsTask task, Container container, TaskDefinition taskDefinition) {}

    /**
     * Resolves the {@code ECS_CONTAINER_METADATA_URI_V4} id a container was given at launch. The id
     * is minted per container and never reused, so it identifies both the container and its task.
     */
    public Optional<MetadataTarget> findByMetadataId(String metadataId) {
        if (metadataId == null || metadataId.isBlank()) {
            return Optional.empty();
        }
        for (EcsTask task : tasks.values()) {
            if (task.getContainers() == null) {
                continue;
            }
            for (Container container : task.getContainers()) {
                if (metadataId.equals(container.getMetadataId())) {
                    return Optional.of(new MetadataTarget(task, container,
                            taskDefinitionOf(task)));
                }
            }
        }
        return Optional.empty();
    }

    /** The task's definition, or null when it has since been deleted. */
    private TaskDefinition taskDefinitionOf(EcsTask task) {
        try {
            return resolveTaskDefinitionOrThrow(task.getTaskDefinitionArn(), taskRegion(task));
        } catch (AwsException e) {
            LOG.debugv("Task {0} references a task definition that is gone: {1}",
                    task.getTaskArn(), e.getMessage());
            return null;
        }
    }

    public List<EcsTask> describeTasks(String clusterRef, List<String> taskRefs, String region) {
        return describeTasksDetailed(clusterRef, taskRefs, region).tasks();
    }

    public record DescribeTasksResult(List<EcsTask> tasks, List<Failure> failures) {}

    /**
     * Resolves each reference, reporting the ones that do not exist as {@code MISSING} failures.
     * ECS answers a describe for an unknown task with a failure entry rather than an error, and the
     * {@code TasksRunning} and {@code TasksStopped} waiters treat a MISSING failure as terminal: a
     * describe that returns neither the task nor a failure leaves them polling until they time out.
     */
    public DescribeTasksResult describeTasksDetailed(String clusterRef, List<String> taskRefs,
                                                      String region) {
        EcsCluster cluster = resolveClusterOrDefault(clusterRef, region);
        List<EcsTask> result = new ArrayList<>();
        List<Failure> failures = new ArrayList<>();
        for (String ref : taskRefs) {
            EcsTask task = resolveTask(ref, region);
            if (task != null) {
                result.add(task);
            } else {
                failures.add(Failure.missing(AwsArnUtils.looksLikeArn(ref)
                        ? ref
                        : regionResolver.buildArn("ecs", region,
                                "task/" + cluster.getClusterName() + "/" + ref)));
            }
        }
        return new DescribeTasksResult(result, failures);
    }

    public List<String> listTasks(String clusterRef, String family, String desiredStatus,
                                   String serviceName, String region) {
        ListTasksRequest request = new ListTasksRequest();
        request.setCluster(clusterRef);
        request.setFamily(family);
        request.setDesiredStatus(desiredStatus);
        request.setServiceName(serviceName);
        return listTasks(request, region).arns();
    }

    /** A page of ARNs, with the token that continues the listing. */
    public record ListPage(List<String> arns, String nextToken) {}

    /**
     * Lists task ARNs under the request's filters.
     *
     * <p>The default filter is a desired status of {@code RUNNING}, as on AWS: a listing that has
     * not asked for stopped tasks does not get them. {@code PENDING} matches nothing, because ECS
     * only ever sets a task's desired status to RUNNING or STOPPED.
     */
    public ListPage listTasks(ListTasksRequest request, String region) {
        String startedBy = request.getStartedBy();
        if (startedBy != null && !startedBy.isBlank() && request.hasOtherFilters()) {
            throw new AwsException("InvalidParameterException",
                    "When you specify startedBy as a filter, it must be the only filter used.", 400);
        }
        String desiredStatus = request.getDesiredStatus() != null
                ? request.getDesiredStatus() : TaskStatus.RUNNING.name();

        String clusterRef = request.getCluster();
        String serviceName = request.getServiceName();
        // Resolving the default cluster also creates and persists it, and ListTasks is a read:
        // when no cluster is named, look the default up without materializing it. A service
        // filter then simply matches nothing if that cluster does not exist yet.
        EcsCluster cluster = clusterRef != null
                ? resolveClusterOrDefault(clusterRef, region)
                : (serviceName != null ? clusters.get(clusterKey(region, DEFAULT_CLUSTER)) : null);
        String clusterArn = clusterRef != null ? cluster.getClusterArn() : null;
        // A serviceName filter selects the service's own tasks, so it resolves through the
        // reconciler-stamped ownership rather than the caller-supplied group. It may be the
        // service's name or its ARN; as on AWS, only the last path segment names the service.
        EcsServiceModel svc = serviceName != null && cluster != null
                ? services.get(serviceKey(region, cluster.getClusterName(), extractServiceName(serviceName)))
                : null;
        String family = request.getFamily();
        LaunchType launchType = request.getLaunchType();
        String containerInstance = request.getContainerInstance();

        List<String> matching = tasks.values().stream()
                .filter(t -> clusterArn == null || t.getClusterArn().equals(clusterArn))
                .filter(t -> family == null || t.getTaskDefinitionArn().contains("/" + family + ":"))
                .filter(t -> desiredStatus.equals(t.getDesiredStatus()))
                .filter(t -> launchType == null || launchType == t.getLaunchType())
                .filter(t -> startedBy == null || startedBy.isBlank() || startedBy.equals(t.getStartedBy()))
                .filter(t -> containerInstance == null
                        || matchesContainerInstance(t, containerInstance, clusterArn))
                .filter(t -> serviceName == null || (svc != null && ownedBy(t, svc, cluster)))
                .map(EcsTask::getTaskArn)
                .toList();

        return paginate(matching, request.getMaxResults(), request.getNextToken());
    }

    /** A container instance filter takes the instance's id or its full ARN. */
    private boolean matchesContainerInstance(EcsTask task, String containerInstance, String clusterArn) {
        String taskInstanceArn = task.getContainerInstanceArn();
        if (taskInstanceArn == null) {
            return false;
        }
        return taskInstanceArn.equals(containerInstance)
                || taskInstanceArn.endsWith("/" + containerInstance);
    }

    /**
     * Cuts a listing into the page the caller asked for. The token is the opaque offset AWS's
     * tokens are, and the page size is capped the way ListTasks caps it.
     */
    private static ListPage paginate(List<String> arns, Integer maxResults, String nextToken) {
        return paginate(arns, maxResults, nextToken, MAX_LIST_RESULTS);
    }

    /**
     * @param defaultPageSize the page size when the request names none, which is not the same for
     *                        every listing: ListServices and ListServicesByNamespace answer with ten,
     *                        the rest with a hundred.
     */
    private static ListPage paginate(List<String> arns, Integer maxResults, String nextToken,
                                      int defaultPageSize) {
        int offset = decodeListToken(nextToken);
        int pageSize = maxResults != null && maxResults > 0
                ? Math.min(maxResults, MAX_LIST_RESULTS) : defaultPageSize;
        if (offset >= arns.size()) {
            return new ListPage(List.of(), null);
        }
        int end = Math.min(offset + pageSize, arns.size());
        String token = end < arns.size()
                ? Base64Url.encode(String.valueOf(end))
                : null;
        return new ListPage(List.copyOf(arns.subList(offset, end)), token);
    }

    private static int decodeListToken(String nextToken) {
        if (nextToken == null || nextToken.isBlank()) {
            return 0;
        }
        int offset;
        try {
            offset = Integer.parseInt(Base64Url.decode(nextToken));
        } catch (IllegalArgumentException e) {
            throw new AwsException("InvalidParameterException", "The nextToken is not valid.", 400);
        }
        if (offset < 0) {
            throw new AwsException("InvalidParameterException", "The nextToken is not valid.", 400);
        }
        return offset;
    }

    // ── Task Protection ───────────────────────────────────────────────────────

    public List<ProtectedTask> updateTaskProtection(String clusterRef, List<String> taskRefs,
                                                     boolean protectionEnabled, Integer expiresInMinutes,
                                                     String region) {
        List<ProtectedTask> result = new ArrayList<>();
        for (String ref : taskRefs) {
            EcsTask task = resolveTaskOrThrow(ref, region);
            synchronized (task) {
                task.setProtectionEnabled(protectionEnabled);
                Instant expiration = protectionEnabled
                        ? clock.instant().plusSeconds((expiresInMinutes == null ? 120L : expiresInMinutes) * 60L)
                        : null;
                task.setProtectedUntil(expiration);
                result.add(new ProtectedTask(task.getTaskArn(), protectionEnabled, expiration));
            }
        }
        return result;
    }

    public List<ProtectedTask> getTaskProtection(String clusterRef, List<String> taskRefs, String region) {
        List<ProtectedTask> result = new ArrayList<>();
        for (String ref : taskRefs) {
            EcsTask task = resolveTaskOrThrow(ref, region);
            synchronized (task) {
                result.add(new ProtectedTask(task.getTaskArn(), isTaskProtected(task, clock.instant()),
                        task.getProtectedUntil()));
            }
        }
        return result;
    }

    private static boolean isTaskProtected(EcsTask task, Instant now) {
        if (!task.isProtectionEnabled()) {
            return false;
        }
        Instant until = task.getProtectedUntil();
        if (until == null || now.isBefore(until)) {
            return true;
        }
        task.setProtectionEnabled(false);
        task.setProtectedUntil(null);
        task.bumpVersion();
        return false;
    }

    private boolean isProtectedTask(EcsTask task) {
        synchronized (task) {
            return isTaskProtected(task, clock.instant());
        }
    }

    /**
     * Whether a task's load balancer targets pass their health checks, as ECS waits for before it
     * stops the task a rolling deployment replaces. As on AWS, a replacement that never turns
     * healthy holds the deployment.
     */
    private boolean loadBalancerTargetsHealthy(EcsTask task, EcsServiceModel svc) {
        if (!dockerMode || lbRegistrar == null || svc.getLoadBalancers().isEmpty()) {
            return true;
        }
        return lbRegistrar.targetsHealthy(task);
    }

    private boolean eligibleForServiceStop(EcsTask task) {
        return !isProtectedTask(task);
    }

    // ── Services ──────────────────────────────────────────────────────────────

    public EcsServiceModel createService(String clusterRef, String serviceName, String taskDefinition,
                                          int desiredCount, LaunchType launchType,
                                          List<EcsLoadBalancer> loadBalancers,
                                          NetworkConfiguration networkConfiguration, String region) {
        return createService(clusterRef, serviceName, taskDefinition, desiredCount, launchType,
                loadBalancers, networkConfiguration, null, region);
    }

    public EcsServiceModel createService(String clusterRef, String serviceName, String taskDefinition,
                                          int desiredCount, LaunchType launchType,
                                          List<EcsLoadBalancer> loadBalancers,
                                          NetworkConfiguration networkConfiguration,
                                          Map<String, String> tags, String region) {
        return createService(clusterRef, serviceName, taskDefinition, desiredCount, launchType,
                loadBalancers, networkConfiguration, tags, null, null, null, region);
    }

    /**
     * @param schedulingStrategy          {@code REPLICA} (default) or {@code DAEMON}
     * @param deploymentControllerType    {@code ECS} (default), {@code CODE_DEPLOY} or {@code EXTERNAL}
     * @param availabilityZoneRebalancing {@code ENABLED} or {@code DISABLED} (default)
     */
    public EcsServiceModel createService(String clusterRef, String serviceName, String taskDefinition,
                                          int desiredCount, LaunchType launchType,
                                          List<EcsLoadBalancer> loadBalancers,
                                          NetworkConfiguration networkConfiguration,
                                          Map<String, String> tags, String schedulingStrategy,
                                          String deploymentControllerType, String availabilityZoneRebalancing,
                                          String region) {
        return createService(clusterRef, serviceName, taskDefinition, desiredCount, launchType,
                loadBalancers, networkConfiguration, tags, schedulingStrategy, deploymentControllerType,
                availabilityZoneRebalancing, null, region);
    }

    /**
     * @param schedulingStrategy            {@code REPLICA} (default) or {@code DAEMON}
     * @param deploymentControllerType      {@code ECS} (default), {@code CODE_DEPLOY} or {@code EXTERNAL}
     * @param availabilityZoneRebalancing   {@code ENABLED} or {@code DISABLED} (default)
     * @param serviceConnectConfiguration   reported back on each {@code deployments[]} entry
     */
    public EcsServiceModel createService(String clusterRef, String serviceName, String taskDefinition,
                                          int desiredCount, LaunchType launchType,
                                          List<EcsLoadBalancer> loadBalancers,
                                          NetworkConfiguration networkConfiguration,
                                          Map<String, String> tags, String schedulingStrategy,
                                          String deploymentControllerType, String availabilityZoneRebalancing,
                                          Map<String, Object> serviceConnectConfiguration,
                                          String region) {
        CreateServiceRequest request = new CreateServiceRequest();
        request.setCluster(clusterRef);
        request.setServiceName(serviceName);
        request.setTaskDefinition(taskDefinition);
        request.setDesiredCount(desiredCount);
        request.setLaunchType(launchType);
        request.setLoadBalancers(loadBalancers);
        request.setNetworkConfiguration(networkConfiguration);
        request.setTags(tags);
        request.setSchedulingStrategy(schedulingStrategy);
        request.setDeploymentControllerType(deploymentControllerType);
        request.setAvailabilityZoneRebalancing(availabilityZoneRebalancing);
        request.setServiceConnectConfiguration(serviceConnectConfiguration);
        return createService(request, region);
    }

    public EcsServiceModel createService(CreateServiceRequest request, String region) {
        EcsCluster cluster = resolveClusterOrDefault(request.getCluster(), region);
        // AWS resolves family / family:revision at create time and stores the ARN; the
        // reconciler compares it with each task's taskDefinitionArn, so pin it here.
        TaskDefinition taskDef = resolveLaunchableTaskDefinition(request.getTaskDefinition(), region);
        String taskDefinition = taskDef.getTaskDefinitionArn();
        String serviceName = request.getServiceName();

        String key = serviceKey(region, cluster.getClusterName(), serviceName);
        synchronized (serviceLock(key)) {
            if (services.containsKey(key)) {
                EcsServiceModel existingSvc = services.get(key);

                if ("ACTIVE".equals(existingSvc.getStatus())) {
                    throw new AwsException("InvalidParameterException",
                            "Creation of service was not idempotent.", 400);
                }
            }
            if (request.getLaunchType() != null && request.getCapacityProviderStrategy() != null
                    && !request.getCapacityProviderStrategy().isEmpty()) {
                throw new AwsException("InvalidParameterException",
                        "You cannot specify both a launch type and a capacity provider strategy in the "
                                + "same request. Specify only one.", 400);
            }
            validateLaunchNetworking(taskDef, request.getNetworkConfiguration());

            EcsServiceModel svc = new EcsServiceModel();
            svc.setServiceArn(regionResolver.buildArn("ecs", region,
                    "service/" + cluster.getClusterName() + "/" + serviceName));
            svc.setServiceName(serviceName);
            svc.setClusterArn(cluster.getClusterArn());
            svc.setTaskDefinition(taskDefinition);
            svc.setCapacityProviderStrategy(request.getCapacityProviderStrategy());
            svc.setLaunchType(serviceLaunchType(cluster, request));
            int desiredCount = request.getDesiredCount();
            if (desiredCount < 0) {
                throw new AwsException("InvalidParameterException", "desiredCount cannot be a negative number.", 400);
            }
            svc.setDesiredCount(desiredCount);
            svc.setLoadBalancers(request.getLoadBalancers());
            svc.setServiceRegistries(request.getServiceRegistries());
            svc.setNetworkConfiguration(request.getNetworkConfiguration());
            // AWS echoes these on every DescribeServices; clients that persist them (Terraform's
            // aws_ecs_service reads all three, and schedulingStrategy is ForceNew) treat a missing
            // value as drift and replace the service on every apply.
            String strategy = request.getSchedulingStrategy() != null
                    ? request.getSchedulingStrategy() : DEFAULT_SCHEDULING_STRATEGY;
            String controller = request.getDeploymentControllerType() != null
                    ? request.getDeploymentControllerType() : DEFAULT_DEPLOYMENT_CONTROLLER;
            if (SCHEDULING_DAEMON.equals(strategy)
                    && (svc.getLaunchType() == LaunchType.FARGATE || !DEFAULT_DEPLOYMENT_CONTROLLER.equals(controller))) {
                throw new AwsException("InvalidParameterException",
                        "Tasks using the Fargate launch type or the CODE_DEPLOY or EXTERNAL deployment "
                                + "controller types don't support the DAEMON scheduling strategy.", 400);
            }
            svc.setSchedulingStrategy(strategy);
            svc.setDeploymentController(controller);
            svc.setAvailabilityZoneRebalancing(request.getAvailabilityZoneRebalancing() != null
                    ? request.getAvailabilityZoneRebalancing() : DEFAULT_AZ_REBALANCING_ON_CREATE);
            svc.setServiceConnectConfiguration(request.getServiceConnectConfiguration());
            svc.setServiceConnectNamespaceArn(serviceConnectNamespaceArn(svc.getServiceConnectConfiguration(), cluster,
                    region));
            svc.setDeploymentConfiguration(request.getDeploymentConfiguration());
            svc.setEnableExecuteCommand(request.isEnableExecuteCommand());
            svc.setEnableECSManagedTags(request.isEnableECSManagedTags());
            // Both have documented defaults a created service reports back.
            svc.setPropagateTags(request.getPropagateTags() != null
                    ? request.getPropagateTags() : PROPAGATE_TAGS_NONE);
            svc.setHealthCheckGracePeriodSeconds(request.getHealthCheckGracePeriodSeconds() != null
                    ? request.getHealthCheckGracePeriodSeconds() : 0);
            validateServiceRole(request, taskDef);
            svc.setRoleArn(request.getRoleArn());
            svc.setUnparsed(request.getUnparsed());
            applyServicePlatform(svc, taskDef, request.getPlatformVersion());
            svc.setStatus("ACTIVE");
            svc.setCreatedAt(Instant.now());
            svc.setLastDeploymentAt(svc.getCreatedAt());
            svc.setDeploymentId(newDeploymentId());
            if (request.getTags() != null && !request.getTags().isEmpty()) {
                svc.setTags(new LinkedHashMap<>(request.getTags()));
            }

            // Last before the service is stored: a discovery name or a client alias the namespace cannot
            // take refuses the request with nothing created.
            svc.setServiceConnectResources(syncServiceConnectResources(svc.getServiceArn(),
                    svc.getServiceConnectConfiguration(), svc.getServiceConnectNamespaceArn(), List.of(), region,
                    "ClientException"));
            // The client aliases checked above are held until the service is stored, or the request fails.
            try {
                if ("CODE_DEPLOY".equals(controller)) {
                    try {
                        createInitialTaskSet(svc, cluster, region);
                    } catch (RuntimeException e) {
                        // The service isn't stored, so neither are the endpoints just made for it.
                        if (discoveryRegistrar != null) {
                            discoveryRegistrar.deleteServiceConnectServices(svc.getServiceConnectResources());
                        }
                        throw e;
                    }
                }
                services.put(key, svc);
            } finally {
                releaseClientAliases(svc.getServiceArn());
            }
            cluster.setActiveServicesCount(cluster.getActiveServicesCount() + 1);
            persistCluster(region, cluster);
            recordServiceDeployment(svc, taskDefinition, region);
            if (eventPublisher != null) {
                eventPublisher.emitDeploymentStateChange(svc, "SERVICE_DEPLOYMENT_STARTED",
                        "ECS deployment " + svc.getDeploymentId() + " started.", region);
            }
            LOG.infov("Created ECS service: {0} in cluster {1}", serviceName, cluster.getClusterName());
            return svc;
        }
    }

    public EcsServiceModel updateService(String clusterRef, String serviceName, String taskDefinition,
                                          Integer desiredCount, NetworkConfiguration networkConfiguration,
                                          String region) {
        return updateService(clusterRef, serviceName, taskDefinition, desiredCount, networkConfiguration,
                null, region);
    }

    public EcsServiceModel updateService(String clusterRef, String serviceName, String taskDefinition,
                                          Integer desiredCount, NetworkConfiguration networkConfiguration,
                                          String availabilityZoneRebalancing, String region) {
        return updateService(clusterRef, serviceName, taskDefinition, desiredCount, networkConfiguration,
                availabilityZoneRebalancing, false, region);
    }

    public EcsServiceModel updateService(String clusterRef, String serviceName, String taskDefinition,
                                          Integer desiredCount, NetworkConfiguration networkConfiguration,
                                          String availabilityZoneRebalancing, boolean forceNewDeployment,
                                          String region) {
        return updateService(clusterRef, serviceName, taskDefinition, desiredCount, networkConfiguration,
                availabilityZoneRebalancing, forceNewDeployment, null, region);
    }

    public EcsServiceModel updateService(String clusterRef, String serviceName, String taskDefinition,
                                          Integer desiredCount, NetworkConfiguration networkConfiguration,
                                          String availabilityZoneRebalancing, boolean forceNewDeployment,
                                          Map<String, Object> serviceConnectConfiguration,
                                          String region) {
        UpdateServiceRequest request = new UpdateServiceRequest();
        request.setCluster(clusterRef);
        request.setService(serviceName);
        request.setTaskDefinition(taskDefinition);
        request.setDesiredCount(desiredCount);
        request.setNetworkConfiguration(networkConfiguration);
        request.setAvailabilityZoneRebalancing(availabilityZoneRebalancing);
        request.setForceNewDeployment(forceNewDeployment);
        request.setServiceConnectConfiguration(serviceConnectConfiguration);
        return updateService(request, region);
    }

    /**
     * Sets the deployment configuration exactly as given, null included, and starts no deployment.
     * UpdateService keeps a configuration the request leaves out, so it cannot remove one that
     * CloudFormation dropped.
     */
    public EcsServiceModel replaceServiceDeploymentConfiguration(String clusterRef, String serviceName,
                                                                 Map<String, Object> deploymentConfiguration,
                                                                 String region) {
        EcsCluster cluster = resolveClusterOrDefault(clusterRef, region);
        String name = extractServiceName(serviceName);
        String key = serviceKey(region, cluster.getClusterName(), name);
        synchronized (serviceLock(key)) {
            EcsServiceModel svc = services.get(key);
            if (svc == null) {
                throw serviceNotFound();
            }
            synchronized (svc) {
                if ("INACTIVE".equals(svc.getStatus())) {
                    throw new AwsException("ServiceNotActiveException",
                            "Service " + name + " is not active.", 400);
                }
                svc.setDeploymentConfiguration(deploymentConfiguration);
                services.put(key, svc);
                return svc;
            }
        }
    }

    public EcsServiceModel updateService(UpdateServiceRequest request, String region) {
        EcsCluster cluster = resolveClusterOrDefault(request.getCluster(), region);

        String serviceName = extractServiceName(request.getService());
        boolean forceNewDeployment = request.isForceNewDeployment();

        String key = serviceKey(region, cluster.getClusterName(), serviceName);
        synchronized (serviceLock(key)) {
            EcsServiceModel svc = services.get(key);
            if (svc == null) {
                throw serviceNotFound();
            }
            synchronized (svc) {
                if ("INACTIVE".equals(svc.getStatus())) {
                    throw new AwsException("ServiceNotActiveException",
                            "Service " + serviceName + " is not active.", 400);
                }
                // Resolved before anything is applied: a request naming a task definition that cannot
                // launch fails without changing the service.
                TaskDefinition resolved = request.getTaskDefinition() == null ? null
                        : resolveLaunchableTaskDefinition(request.getTaskDefinition(), region);
                if (request.getDesiredCount() != null && request.getDesiredCount() < 0) {
                    throw new AwsException("InvalidParameterException",
                            "desiredCount cannot be a negative number.", 400);
                }
                // A Service Connect configuration's endpoints are taken last of the checks and before
                // anything is applied, as nothing after them can refuse the request: one whose discovery
                // names its namespace cannot take refuses it with the service unchanged.
                Map<String, Object> serviceConnectConfiguration = request.getServiceConnectConfiguration();
                String namespaceArn = serviceConnectConfiguration == null ? null
                        : serviceConnectNamespaceArn(serviceConnectConfiguration, cluster, region);
                List<ServiceConnectServiceResource> serviceConnectResources = serviceConnectConfiguration == null
                        ? null
                        : syncServiceConnectResources(svc.getServiceArn(), serviceConnectConfiguration, namespaceArn,
                                serviceConnectResourcesOf(svc), region, "InvalidParameterException");
                // The client aliases checked above are held until the service is stored, or the request fails.
                try {
                    // Settle the outgoing deployment against the service as it stands, before this request
                    // changes its desired count or task definition: one whose tasks are up has finished,
                    // whether or not anything read it. recordServiceDeployment stops it if it has not.
                    currentServiceDeployment(svc);
                    if (request.getDesiredCount() != null) {
                        svc.setDesiredCount(request.getDesiredCount());
                    }
                    // The members whose change starts new tasks, as UpdateService documents them: the network
                    // configuration, the load balancers, the service registries, the Service Connect
                    // configuration, the task definition and the platform version. The rest (desired count,
                    // deployment configuration, the exec and managed-tag switches, placement, propagateTags,
                    // the capacity provider strategy) are applied without rolling anything.
                    boolean rollingChange = false;
                    if (request.getNetworkConfiguration() != null) {
                        rollingChange |= networkConfigurationChanged(svc.getNetworkConfiguration(),
                                request.getNetworkConfiguration());
                        svc.setNetworkConfiguration(request.getNetworkConfiguration());
                    }
                    if (request.getAvailabilityZoneRebalancing() != null) {
                        svc.setAvailabilityZoneRebalancing(request.getAvailabilityZoneRebalancing());
                    }
                    if (request.getCapacityProviderStrategy() != null) {
                        svc.setCapacityProviderStrategy(request.getCapacityProviderStrategy());
                        svc.setLaunchType(request.getCapacityProviderStrategy().isEmpty()
                                ? svc.getLaunchType()
                                : placementFor(request.getCapacityProviderStrategy().getFirst().capacityProvider()).launchType());
                    }
                    if (request.getEnableExecuteCommand() != null) {
                        svc.setEnableExecuteCommand(request.getEnableExecuteCommand());
                    }
                    if (request.getEnableECSManagedTags() != null) {
                        svc.setEnableECSManagedTags(request.getEnableECSManagedTags());
                    }
                    if (request.getPropagateTags() != null) {
                        svc.setPropagateTags(request.getPropagateTags());
                    }
                    if (request.getHealthCheckGracePeriodSeconds() != null) {
                        svc.setHealthCheckGracePeriodSeconds(request.getHealthCheckGracePeriodSeconds());
                    }
                    if (request.getDeploymentConfiguration() != null) {
                        Map<String, Object> configuration = new LinkedHashMap<>();
                        if (svc.getDeploymentConfiguration() != null) {
                            configuration.putAll(svc.getDeploymentConfiguration());
                        }
                        for (Map.Entry<String, Object> entry : request.getDeploymentConfiguration().entrySet()) {
                            if ("deploymentCircuitBreaker".equals(entry.getKey())
                                    && entry.getValue() instanceof Map<?, ?> breaker && breaker.isEmpty()) {
                                configuration.remove(entry.getKey());
                            } else {
                                configuration.put(entry.getKey(), entry.getValue());
                            }
                        }
                        svc.setDeploymentConfiguration(configuration);
                    }
                    if (request.getLoadBalancers() != null) {
                        rollingChange |= loadBalancersChanged(svc.getLoadBalancers(), request.getLoadBalancers());
                        svc.setLoadBalancers(request.getLoadBalancers());
                    }
                    boolean registriesChanged = request.getServiceRegistries() != null
                            && !request.getServiceRegistries().equals(svc.getServiceRegistries());
                    List<ServiceConnectServiceResource> endpointsBefore = serviceConnectResourcesOf(svc);
                    Map<String, Object> serviceConnectBefore = svc.getServiceConnectConfiguration();
                    if (request.getServiceRegistries() != null) {
                        rollingChange |= registriesChanged;
                        svc.setServiceRegistries(request.getServiceRegistries());
                    }
                    if (request.getUnparsed() != null) {
                        svc.setUnparsed(mergedUnparsed(svc.getUnparsed(), request.getUnparsed()));
                    }
                    // UpdateServiceRequest.serviceConnectConfiguration is documented as "This parameter
                    // triggers a new service deployment", so a real change rolls the deployment the way a
                    // task-definition change does. An omitted parameter is not a change and rolls nothing.
                    boolean serviceConnectChanged = serviceConnectConfiguration != null
                            && !serviceConnectConfiguration.equals(svc.getServiceConnectConfiguration());
                    if (serviceConnectConfiguration != null) {
                        EcsServiceDiscoveryRegistrar.storeServiceConnect(svc, serviceConnectConfiguration,
                                namespaceArn, serviceConnectResources);
                    }
                    // After the Service Connect endpoints are in place, so the running tasks register in them too.
                    if (registriesChanged || !Objects.equals(endpointsBefore, serviceConnectResourcesOf(svc))
                            || !Objects.equals(serviceConnectBefore, svc.getServiceConnectConfiguration())) {
                        reconcileServiceDiscoveryRegistries(svc, cluster, region, task -> true);
                    }
                    boolean taskDefChanged = false;
                    String platformVersionBefore = resolvePlatformVersion(svc.getPlatformVersion());
                    if (resolved != null) {
                        taskDefChanged = !resolved.getTaskDefinitionArn().equals(svc.getTaskDefinition());
                        svc.setTaskDefinition(resolved.getTaskDefinitionArn());
                        applyServicePlatform(svc, resolved, request.getPlatformVersion() != null
                                ? request.getPlatformVersion() : svc.getPlatformVersion());
                    } else if (request.getPlatformVersion() != null) {
                        svc.setPlatformVersion(request.getPlatformVersion());
                    }
                    // UpdateServiceRequest.platformVersion is documented as "This parameter triggers a new
                    // service deployment". Compared after resolution, so a request that asks for LATEST on a
                    // service already running the version LATEST resolves to is not a change.
                    rollingChange |= !Objects.equals(platformVersionBefore,
                            resolvePlatformVersion(svc.getPlatformVersion()));
                    if (taskDefChanged || forceNewDeployment || serviceConnectChanged || rollingChange) {
                        svc.setDeploymentId(newDeploymentId());
                        svc.setLastDeploymentAt(Instant.now());
                        recordServiceDeployment(svc, svc.getTaskDefinition(), region);
                        if (eventPublisher != null) {
                            eventPublisher.emitDeploymentStateChange(svc, "SERVICE_DEPLOYMENT_STARTED",
                                    "ECS deployment " + svc.getDeploymentId() + " started.", region);
                        }
                    }
                    services.put(key, svc);
                    return svc;
                } finally {
                    releaseClientAliases(svc.getServiceArn());
                }
            }
        }
    }

    /** Registers the service's running tasks that {@code which} selects again, for its current registries and endpoints. */
    private void reconcileServiceDiscoveryRegistries(EcsServiceModel svc, EcsCluster cluster, String region,
                                                     Predicate<EcsTask> which) {
        if (!dockerMode || discoveryRegistrar == null || cluster == null) {
            return;
        }
        // Collected over every task and applied once, so each proxy is rewritten once, not once per task, and
        // even when a task's registration fails, for the tasks registered before it.
        Set<String> changed = new LinkedHashSet<>();
        try {
            for (EcsTask task : tasks.values()) {
                if (!ownedBy(task, svc, cluster) || !which.test(task)) {
                    continue;
                }
                synchronized (task) {
                    if (!TaskStatus.RUNNING.name().equals(task.getLastStatus())) {
                        continue;
                    }
                    changed.addAll(task.getServiceDiscoveryServiceIds());
                    discoveryRegistrar.reregisterTask(task, svc,
                            findTaskDefinition(task.getTaskDefinitionArn(), region), region);
                    changed.addAll(task.getServiceDiscoveryServiceIds());
                }
            }
        } finally {
            refreshServiceConnectTargets(changed);
        }
    }

    /**
     * Folds an update's passthrough members into the ones the service already carries. UpdateService
     * replaces only the members a request names, so a service created with {@code
     * placementConstraints} and updated with only {@code placementStrategy} keeps its constraints.
     * A member the update does name is replaced outright, which is how an empty array clears one.
     */
    private static Map<String, Object> mergedUnparsed(Map<String, Object> current,
                                                       Map<String, Object> update) {
        if (current == null || current.isEmpty()) {
            return update;
        }
        Map<String, Object> merged = new LinkedHashMap<>(current);
        merged.putAll(update);
        return merged;
    }

    /** Whether an update's awsvpc configuration differs from the one the service already had. */
    private static boolean networkConfigurationChanged(NetworkConfiguration current,
                                                       NetworkConfiguration updated) {
        AwsVpcConfiguration before = current == null ? null : current.getAwsvpcConfiguration();
        AwsVpcConfiguration after = updated == null ? null : updated.getAwsvpcConfiguration();
        if (before == null || after == null) {
            return before != after;
        }
        return !Objects.equals(before.getSubnets(), after.getSubnets())
                || !Objects.equals(before.getSecurityGroups(), after.getSecurityGroups())
                || !Objects.equals(before.getAssignPublicIp(), after.getAssignPublicIp());
    }

    /** Whether an update's load balancers differ from the ones the service already had. */
    private static boolean loadBalancersChanged(List<EcsLoadBalancer> current,
                                                 List<EcsLoadBalancer> updated) {
        return !loadBalancerKeys(current).equals(loadBalancerKeys(updated));
    }

    private static List<String> loadBalancerKeys(List<EcsLoadBalancer> loadBalancers) {
        if (loadBalancers == null) {
            return List.of();
        }
        return loadBalancers.stream()
                .map(lb -> lb.getTargetGroupArn() + "|" + lb.getLoadBalancerName() + "|"
                        + lb.getContainerName() + "|" + lb.getContainerPort())
                .toList();
    }

    /**
     * A {@code role} is only permitted on a load-balanced service whose task definition does not
     * use {@code awsvpc}: with awsvpc, or without a load balancer, ECS uses the service-linked
     * role instead and rejects one given here.
     */
    private static void validateServiceRole(CreateServiceRequest request, TaskDefinition taskDef) {
        if (request.getRoleArn() == null || request.getRoleArn().isBlank()) {
            return;
        }
        if (request.getLoadBalancers() == null || request.getLoadBalancers().isEmpty()) {
            throw new AwsException("InvalidParameterException",
                    "The role parameter is only permitted when the service uses a load balancer.", 400);
        }
        if (taskDef.getNetworkMode() == NetworkMode.awsvpc) {
            throw new AwsException("InvalidParameterException",
                    "The role parameter is not permitted for a task definition that uses the "
                            + "awsvpc network mode.", 400);
        }
    }

    /**
     * The launch type a service's tasks get. An explicit one wins; otherwise the first entry of
     * the service's own capacity provider strategy, then the cluster's default strategy, decides
     * it, and with neither the service keeps Floci's FARGATE default.
     */
    private LaunchType serviceLaunchType(EcsCluster cluster, CreateServiceRequest request) {
        if (request.getLaunchType() != null) {
            return request.getLaunchType();
        }
        List<CapacityProviderStrategyItem> strategy = request.getCapacityProviderStrategy();
        if (strategy == null || strategy.isEmpty()) {
            strategy = clusterDefaultStrategy(cluster);
        }
        if (strategy == null || strategy.isEmpty()) {
            return LaunchType.FARGATE;
        }
        validateCapacityProviderStrategy(strategy, regionResolver.regionOf(cluster.getClusterArn()));
        return placementFor(strategy.getFirst().capacityProvider()).launchType();
    }

    /** A Fargate service retains its requested platform version; an EC2 service reports neither member. */
    private static void applyServicePlatform(EcsServiceModel svc, TaskDefinition taskDef, String platformVersion) {
        if (svc.getLaunchType() != LaunchType.FARGATE) {
            svc.setPlatformVersion(null);
            svc.setPlatformFamily(null);
            return;
        }
        svc.setPlatformVersion(platformVersion == null || platformVersion.isBlank()
                ? PLATFORM_VERSION_LATEST : platformVersion);
        svc.setPlatformFamily(platformFamilyOf(taskDef));
    }

    private static String resolvePlatformVersion(String platformVersion) {
        return PLATFORM_VERSION_LATEST.equals(platformVersion) ? DEFAULT_PLATFORM_VERSION : platformVersion;
    }

    /**
     * The platform family a Fargate task or service reports.
     *
     * <p>A Linux task reports {@code Linux}, which is what DescribeTasks answers with. A Windows
     * task reports the Windows Server family from the task definition's
     * {@code runtimePlatform.operatingSystemFamily}, because that is the value a Windows task has
     * to match against its container image.
     */
    private static String platformFamilyOf(TaskDefinition taskDef) {
        String operatingSystemFamily = taskDef != null && taskDef.getRuntimePlatform() != null
                ? taskDef.getRuntimePlatform().operatingSystemFamily() : null;
        if (operatingSystemFamily == null || operatingSystemFamily.isBlank()
                || operatingSystemFamily.startsWith("LINUX")) {
            return DEFAULT_PLATFORM_FAMILY;
        }
        return operatingSystemFamily;
    }

    private static Object[] newServiceLocks() {
        Object[] locks = new Object[SERVICE_LOCK_STRIPES];
        for (int i = 0; i < locks.length; i++) {
            locks[i] = new Object();
        }
        return locks;
    }

    private Object serviceLock(String key) {
        return serviceLocks[Math.floorMod(key.hashCode(), SERVICE_LOCK_STRIPES)];
    }

    public EcsServiceModel deleteService(String clusterRef, String serviceName, boolean force, String region) {
        EcsCluster cluster = resolveClusterOrDefault(clusterRef, region);

        serviceName = extractServiceName(serviceName);

        String key = serviceKey(region, cluster.getClusterName(), serviceName);
        synchronized (serviceLock(key)) {
            EcsServiceModel svc = services.get(key);
            if (svc == null) {
                // AWS answers DeleteService on a missing service with an empty message
                throw new AwsException("ServiceNotFoundException", "", 400);
            }
            if ("INACTIVE".equals(svc.getStatus())) {
                return svc;
            }
            if (!force && svc.getDesiredCount() > 0) {
                throw new AwsException("InvalidParameterException",
                        "The service cannot be stopped while it is scaled above 0.", 400);
            }
            svc.setStatus("INACTIVE");
            svc.setDesiredCount(0);
            List<String> deletedEndpoints;
            // Under the service's monitor, which a rollback holds while it brings the endpoints back.
            synchronized (svc) {
                deletedEndpoints = serviceConnectResourcesOf(svc).stream()
                        .map(resource -> EcsServiceDiscoveryRegistrar.serviceIdOf(resource.discoveryArn()))
                        .filter(Objects::nonNull)
                        .toList();
                if (discoveryRegistrar != null) {
                    discoveryRegistrar.deleteServiceConnectServices(serviceConnectResourcesOf(svc));
                }
                svc.setServiceConnectResources(new ArrayList<>());
            }
            // Outside the monitor: the proxies' execs need not hold up a rollback.
            if (discoveryRegistrar != null) {
                refreshServiceConnectTargets(deletedEndpoints);
            }
            cluster.setActiveServicesCount(Math.max(0, cluster.getActiveServicesCount() - 1));
            services.put(key, svc);
            persistCluster(region, cluster);
            // Stop tasks before removing the service from the map, so the per-task
            // ELBv2 deregistration hook can still resolve the service's loadBalancers.
            tasks.values().stream()
                    .filter(t -> ownedBy(t, svc, cluster))
                    .filter(t -> !TaskStatus.STOPPED.name().equals(t.getLastStatus()))
                    .forEach(t -> {
                        try {
                            stopTask(cluster.getClusterName(), t.getTaskArn(), "Service deleted",
                                    STOP_CODE_SERVICE_SCHEDULER_INITIATED, region);
                        } catch (Exception e) {
                            LOG.warnv("Failed to stop task {0} on service delete: {1}",
                                    t.getTaskArn(), e.getMessage());
                        }
                    });
            // AWS deletes the service's deployments and revisions with the service. A service model
            // restored from the store may have no ARN, and then owns none.
            String serviceArn = svc.getServiceArn();
            if (serviceArn != null) {
                serviceDeployments.values().removeIf(d -> serviceArn.equals(d.getServiceArn()));
                serviceRevisions.values().removeIf(r -> serviceArn.equals(r.getServiceArn()));
                taskSets.values().removeIf(ts -> serviceArn.equals(ts.getServiceArn()));
                launchFailures.remove(serviceArn);
            }
            return svc;
        }
    }

    /** The services that resolved, plus a {@code MISSING} failure for each reference that did not. */
    public record DescribeServicesResult(List<EcsServiceModel> services, List<Failure> failures) {}

    public List<EcsServiceModel> describeServices(String clusterRef, List<String> serviceIds, String region) {
        return describeServicesDetailed(clusterRef, serviceIds, region).services();
    }

    /**
     * Resolves each reference, reporting the ones that do not exist as {@code MISSING} failures
     * rather than dropping them. ECS answers a describe for an unknown service with a failure
     * entry, not an error, and its {@code ServicesStable} waiter fails fast on
     * {@code failures[].reason == "MISSING"} — so silently returning an empty list leaves the
     * waiter polling for its full timeout instead of reporting the service does not exist.
     */
    public DescribeServicesResult describeServicesDetailed(String clusterRef, List<String> serviceIds,
                                                           String region) {
        EcsCluster cluster = resolveClusterOrDefault(clusterRef, region);
        List<EcsServiceModel> result = new ArrayList<>();
        List<Failure> failures = new ArrayList<>();
        for (String id : serviceIds) {
            EcsServiceModel svc = resolveService(cluster.getClusterName(), id, region);
            if (svc != null) {
                result.add(svc);
            } else {
                failures.add(Failure.missing(missingServiceArn(cluster, id, region)));
            }
        }
        return new DescribeServicesResult(result, failures);
    }

    /** Echoes an ARN the caller supplied, otherwise builds the ARN the service would have had. */
    private String missingServiceArn(EcsCluster cluster, String serviceRef, String region) {
        if (AwsArnUtils.looksLikeArn(serviceRef)) {
            return serviceRef;
        }
        return regionResolver.buildArn("ecs", region,
                "service/" + cluster.getClusterName() + "/" + serviceRef);
    }

    public List<String> listServices(String clusterRef, String region) {
        return listServices(clusterRef, null, null, null, null, region).arns();
    }

    /**
     * Lists service ARNs in a cluster, filtered by launch type and scheduling strategy.
     *
     * <p>ListServices pages ten at a time when the request names no {@code maxResults}, unlike the
     * other listings, which page a hundred at a time.
     */
    public ListPage listServices(String clusterRef, LaunchType launchType, String schedulingStrategy,
                                  Integer maxResults, String nextToken, String region) {
        EcsCluster cluster = resolveClusterOrDefault(clusterRef, region);
        String prefix = serviceKeyPrefix(region, cluster.getClusterName());
        List<String> arns = services.entrySet().stream()
                .filter(e -> e.getKey().startsWith(prefix))
                .map(Map.Entry::getValue)
                .filter(svc -> !"INACTIVE".equals(svc.getStatus()))
                .filter(svc -> launchType == null || launchType == svc.getLaunchType())
                .filter(svc -> schedulingStrategy == null
                        || schedulingStrategy.equals(svc.getSchedulingStrategy() != null
                                ? svc.getSchedulingStrategy() : DEFAULT_SCHEDULING_STRATEGY))
                .map(EcsServiceModel::getServiceArn)
                .toList();
        return paginate(arns, maxResults, nextToken, DEFAULT_SERVICE_PAGE_SIZE);
    }

    /**
     * Lists the Region's services whose Service Connect configuration joined the namespace a name or ARN gives, its
     * own or, when it names none, its cluster's default. Pages ten at a time when the request names no
     * {@code maxResults}, as ListServices does.
     */
    public ListPage listServicesByNamespace(String namespace, Integer maxResults, String nextToken, String region) {
        if (namespace == null || namespace.isBlank()) {
            throw new AwsException("InvalidParameterException", "namespace can not be blank.", 400);
        }
        if (AwsArnUtils.looksLikeArn(namespace) && !isNamespaceArn(namespace)) {
            throw new AwsException("InvalidParameterException", "Namespace is not a valid namespace ARN.", 400);
        }
        String namespaceArn = discoveryRegistrar == null ? null : discoveryRegistrar.namespaceArn(namespace, region);
        if (namespaceArn == null) {
            throw new AwsException("NamespaceNotFoundException", "Failed to retrieve namespace for " + namespace, 400);
        }
        List<String> arns = servicesInRegion(region).stream()
                .filter(svc -> !"INACTIVE".equals(svc.getStatus()))
                .filter(svc -> namespaceArn.equals(svc.getServiceConnectNamespaceArn()))
                .map(EcsServiceModel::getServiceArn)
                .toList();
        return paginate(arns, maxResults, nextToken, DEFAULT_SERVICE_PAGE_SIZE);
    }

    private static boolean isNamespaceArn(String value) {
        try {
            AwsArnUtils.Arn arn = AwsArnUtils.parse(value);
            return "servicediscovery".equals(arn.service()) && arn.resource().startsWith("namespace/");
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /**
     * The ARN of the namespace an enabled Service Connect configuration joins, its own or its cluster's default; null
     * when it joins none.
     */
    private String serviceConnectNamespaceArn(Map<String, Object> config, EcsCluster cluster, String region) {
        if (discoveryRegistrar == null || config == null || !Boolean.TRUE.equals(config.get("enabled"))) {
            return null;
        }
        Object namespace = config.get("namespace");
        if (namespace == null || namespace.toString().isBlank()) {
            Map<String, Object> defaults = cluster == null ? null : cluster.getServiceConnectDefaults();
            namespace = defaults == null ? null : defaults.get("namespace");
        }
        return namespace == null || namespace.toString().isBlank()
                ? null : discoveryRegistrar.namespaceArn(namespace.toString(), region);
    }

    /**
     * Creates and deletes the Cloud Map services behind the Service Connect endpoints of the service
     * {@code serviceArn}, which {@code current} holds, to match {@code configuration} in the namespace it joined,
     * and returns them. A configuration ECS refuses is refused with {@code errorCode}: CreateService answers
     * {@code ClientException} and UpdateService {@code InvalidParameterException} (measured on AWS). The
     * configuration's client aliases are held for the service from then on, until {@link #releaseClientAliases}.
     */
    private List<ServiceConnectServiceResource> syncServiceConnectResources(String serviceArn,
                                                                            Map<String, Object> configuration,
                                                                            String namespaceArn,
                                                                            List<ServiceConnectServiceResource> current,
                                                                            String region, String errorCode) {
        EcsServiceDiscoveryRegistrar.validateDiscoveryNames(configuration, errorCode);
        if (discoveryRegistrar == null) {
            return new ArrayList<>();
        }
        // Held until the caller stores the configuration, or gives it up: releaseClientAliases.
        discoveryRegistrar.claimClientAliases(serviceArn, configuration, namespaceArn, current,
                () -> servicesInRegion(region), region, errorCode);
        try {
            return discoveryRegistrar.syncServiceConnectServices(current,
                    EcsServiceDiscoveryRegistrar.discoveryNames(configuration, serviceArn), namespaceArn, region,
                    serviceArn, errorCode);
        } catch (RuntimeException e) {
            discoveryRegistrar.releaseClientAliases(serviceArn);
            throw e;
        }
    }

    /**
     * Lets go of the client aliases {@link #syncServiceConnectResources} held for the service, once its configuration
     * is stored, or the request that checked it failed: the stored configuration holds them from then on.
     */
    private void releaseClientAliases(String serviceArn) {
        if (discoveryRegistrar != null) {
            discoveryRegistrar.releaseClientAliases(serviceArn);
        }
    }

    // ── Tags ──────────────────────────────────────────────────────────────────

    public synchronized void tagResource(String resourceArn, Map<String, String> tags) {
        Object resource = findByArn(resourceArn);
        if (resource == null) {
            throw taggedResourceNotFound(resourceArn);
        }
        mergeTagsOnResource(resource, tags);
    }

    public synchronized void untagResource(String resourceArn, List<String> tagKeys) {
        Object resource = findByArn(resourceArn);
        if (resource == null) {
            throw taggedResourceNotFound(resourceArn);
        }
        removeTagsFromResource(resource, tagKeys);
    }

    public Map<String, String> listTagsForResource(String resourceArn) {
        Object resource = findByArn(resourceArn);
        if (resource == null) {
            throw taggedResourceNotFound(resourceArn);
        }
        return getTagsFromResource(resource);
    }

    /**
     * The refusal a tagging call earns for an ARN naming nothing: another account's ARN is an invalid
     * ARN, a missing cluster is {@code ClusterNotFoundException}, a missing task definition is a
     * {@code ClientException}, and any other resource kind stays an {@code InvalidParameterException}.
     */
    private AwsException taggedResourceNotFound(String resourceArn) {
        try {
            AwsArnUtils.Arn arn = AwsArnUtils.parse(resourceArn);
            if (!"ecs".equals(arn.service())) {
                return new AwsException("InvalidParameterException", "Resource not found: " + resourceArn, 400);
            }
            if (!arn.accountId().isEmpty() && !arn.accountId().equals(regionResolver.getAccountId())) {
                return new AwsException("InvalidParameterException", "The ARN provided is invalid.", 400);
            }
            if (arn.resource().startsWith("cluster/")) {
                return clusterNotFound();
            }
            if (arn.resource().startsWith("task-definition/")) {
                return taskDefinitionNotFound();
            }
        } catch (IllegalArgumentException expected) {
            // a malformed ARN safely gets the generic refusal below
        }
        return new AwsException("InvalidParameterException", "Resource not found: " + resourceArn, 400);
    }

    /**
     * The tags of the cluster, task definition, service, capacity provider, task set, task or container instance
     * whose ARN is {@code arn}, among the resources of the request's account, where every ECS handler reads: an ARN
     * of another account names none of them. Each is read under the key its ARN gives: a stored one in place, one
     * saved before storage was account-aware or before a definition's key named its Region included, and matched on
     * the whole ARN. Reads only.
     */
    @Override
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "ecs")) {
            return Map.of();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        String account = parsed.accountId();
        String resource = parsed.resource();
        int slash = resource.indexOf('/');
        if (!account.equals(regionResolver.getAccountId()) || slash < 0) {
            return Map.of();
        }
        String region = parsed.region();
        String id = resource.substring(slash + 1);
        int idSlash = id.indexOf('/');
        Optional<Map<String, String>> tags = switch (resource.substring(0, slash)) {
            case "cluster" -> readInAccount(clustersStore, clusters, account, clusterKey(region, id))
                    .filter(c -> arn.equals(c.getClusterArn())).map(EcsCluster::getTags);
            // The key taskDefinitionKey builds from the family and revision the ARN ends in, then the one without the
            // Region a definition was saved under before.
            case "task-definition" -> readInAccount(taskDefinitionsStore, taskDefinitions, account, region + "::" + id)
                    .or(() -> readInAccount(taskDefinitionsStore, taskDefinitions, account, id))
                    .filter(td -> arn.equals(td.getTaskDefinitionArn())).map(TaskDefinition::getTags);
            case "service" -> idSlash < 0 ? Optional.empty()
                    : readInAccount(servicesStore, services, account,
                            serviceKey(region, id.substring(0, idSlash), id.substring(idSlash + 1)))
                    .filter(s -> arn.equals(s.getServiceArn())).map(EcsServiceModel::getTags);
            case "capacity-provider" -> Optional.ofNullable(capacityProviders.find(arn, region))
                    .map(CapacityProvider::getTags);
            case "task" -> Optional.ofNullable(tasks.get(arn)).map(EcsTask::getTags);
            case "task-set" -> Optional.ofNullable(taskSets.get(arn))
                    .filter(ts -> arn.equals(ts.getTaskSetArn())).map(TaskSet::getTags);
            // Kept under its cluster's ARN, which the instance's names: the cluster's name, in the same coordinates.
            case "container-instance" -> idSlash < 0 ? Optional.empty()
                    : Optional.ofNullable(containerInstances.get(containerInstanceKey(new AwsArnUtils.Arn(
                            parsed.partition(), "ecs", region, account, "cluster/" + id.substring(0, idSlash))
                            .toString(), arn))).map(ContainerInstance::getTags);
            default -> Optional.empty();
        };
        return new LinkedHashMap<>(tags.orElse(Map.of()));
    }

    private Object findByArn(String arn) {
        if (AwsArnUtils.resourceIfArnFor(arn, "ecs").orElse("").startsWith("capacity-provider/")) {
            return findActiveCapacityProvider(arn, regionResolver.regionOf(arn));
        }
        for (EcsCluster c : clusters.values()) {
            if (arn.equals(c.getClusterArn())) { return c; }
        }
        for (TaskDefinition td : taskDefinitions.values()) {
            if (arn.equals(td.getTaskDefinitionArn())) { return td; }
        }
        for (EcsTask t : tasks.values()) {
            if (arn.equals(t.getTaskArn())) { return t; }
        }
        for (EcsServiceModel s : services.values()) {
            if (arn.equals(s.getServiceArn())) { return s; }
        }
        for (ContainerInstance ci : containerInstances.values()) {
            if (arn.equals(ci.getContainerInstanceArn())) { return ci; }
        }
        return null;
    }

    /** Gives the resource a new map, its tags with {@code tags} added, so a reader holds one whole set of tags. */
    private void mergeTagsOnResource(Object resource, Map<String, String> tags) {
        Map<String, String> merged = new LinkedHashMap<>(tagsOf(resource));
        merged.putAll(tags);
        setTagsOnResource(resource, merged);
        persistTaggedResource(resource);
    }

    /** Gives the resource a new map, its tags without {@code tagKeys}, so a reader holds one whole set of tags. */
    private void removeTagsFromResource(Object resource, List<String> tagKeys) {
        Map<String, String> kept = new LinkedHashMap<>(tagsOf(resource));
        tagKeys.forEach(kept::remove);
        setTagsOnResource(resource, kept);
        persistTaggedResource(resource);
    }

    private static void setTagsOnResource(Object resource, Map<String, String> tags) {
        switch (resource) {
            case EcsCluster c -> c.setTags(tags);
            case TaskDefinition td -> td.setTags(tags);
            case EcsTask t -> t.setTags(tags);
            case EcsServiceModel s -> s.setTags(tags);
            case ContainerInstance ci -> ci.setTags(tags);
            case CapacityProvider cp -> cp.setTags(tags);
            default -> throw new IllegalArgumentException("Not a taggable ECS resource: " + resource);
        }
    }

    /** The resource's tags, none when a stored record holds no map. */
    private Map<String, String> tagsOf(Object resource) {
        Map<String, String> tags = getTagsFromResource(resource);
        return tags == null ? Map.of() : tags;
    }

    /** Writes back a tag mutation to the owning durable map. Tasks and container instances are
     *  transient (not persisted), so they need no write-back. */
    private void persistTaggedResource(Object resource) {
        switch (resource) {
            case EcsCluster c -> persistByArn(clusters, c, EcsCluster::getClusterArn);
            case TaskDefinition td -> persistByArn(taskDefinitions, td, TaskDefinition::getTaskDefinitionArn);
            case EcsServiceModel s -> persistByArn(services, s, EcsServiceModel::getServiceArn);
            case CapacityProvider cp -> capacityProviders.save(cp);
            default -> { /* EcsTask / ContainerInstance are transient */ }
        }
    }

    private Map<String, String> getTagsFromResource(Object resource) {
        return switch (resource) {
            case EcsCluster c -> c.getTags();
            case TaskDefinition td -> td.getTags();
            case EcsTask t -> t.getTags();
            case EcsServiceModel s -> s.getTags();
            case ContainerInstance ci -> ci.getTags();
            case CapacityProvider cp -> cp.getTags();
            default -> Map.of();
        };
    }

    // ── Account Settings ──────────────────────────────────────────────────────

    /** The account setting names ECS accepts, in the order ListAccountSettings reports them. */
    private static final List<String> ACCOUNT_SETTING_NAMES = List.of(
            "serviceLongArnFormat", "taskLongArnFormat", "containerInstanceLongArnFormat",
            "awsvpcTrunking", "containerInsights", "fargateFIPSMode", "tagResourceAuthorization",
            "fargateTaskRetirementWaitPeriod", "guardDutyActivate", "defaultLogDriverMode",
            "fargateEventWindows");

    /**
     * What each setting reads as when neither the principal nor the account default set it.
     * {@code defaultLogDriverMode} is {@code non-blocking} because ECS changed that default on
     * June 25 2025, which the API reference records in its own note.
     */
    private static final Map<String, String> ACCOUNT_SETTING_DEFAULTS = Map.ofEntries(
            Map.entry("serviceLongArnFormat", "enabled"),
            Map.entry("taskLongArnFormat", "enabled"),
            Map.entry("containerInstanceLongArnFormat", "enabled"),
            Map.entry("awsvpcTrunking", "disabled"),
            Map.entry("containerInsights", "disabled"),
            Map.entry("fargateFIPSMode", "disabled"),
            Map.entry("tagResourceAuthorization", "disabled"),
            Map.entry("fargateTaskRetirementWaitPeriod", "7"),
            Map.entry("guardDutyActivate", "disabled"),
            Map.entry("defaultLogDriverMode", "non-blocking"),
            Map.entry("fargateEventWindows", "disabled"));

    /** GuardDuty owns this one on the account's behalf, so its setting reports as aws_managed. */
    private static final String AWS_MANAGED_SETTING = "guardDutyActivate";
    /** ListAccountSettings pages ten at a time, and never accepts more than ten. */
    private static final int MAX_ACCOUNT_SETTING_RESULTS = 10;

    /** One row of the account-setting table, which is what the {@code Setting} shape carries. */
    public record AccountSetting(String name, String value, String principalArn, String type) {}

    /**
     * Sets one principal's account setting. A request that names no principal sets it for the
     * caller, which here is the account root, because Floci does not authenticate a separate user.
     */
    public AccountSetting putAccountSetting(String name, String value, String principalArn, String region) {
        validateAccountSetting(name, value);
        String principal = principalArn != null ? principalArn : rootPrincipalArn();
        removeLegacyAccountSetting(principal, name, region);
        accountSettings.put(accountSettingKey(region, principal, name), value);
        return new AccountSetting(name, value, principal, settingType(name));
    }

    /**
     * Sets the account-wide default, which every principal without an explicit setting reads. AWS
     * stores that on the root user, so setting the default and setting the root user's own value
     * are the same write.
     */
    public AccountSetting putAccountSettingDefault(String name, String value, String region) {
        return putAccountSetting(name, value, rootPrincipalArn(), region);
    }

    public AccountSetting deleteAccountSetting(String name, String principalArn, String region) {
        requireAccountSettingName(name);
        String principal = principalArn != null ? principalArn : rootPrincipalArn();
        String legacy = removeLegacyAccountSetting(principal, name, region);
        String current = accountSettings.remove(accountSettingKey(region, principal, name));
        String removed = current != null ? current : legacy;
        return new AccountSetting(name,
                removed != null ? removed : effectiveAccountSetting(principal, name, region),
                principal, settingType(name));
    }

    /** A page of account settings, with the token that continues the listing. */
    public record AccountSettingPage(List<AccountSetting> settings, String nextToken) {}

    /**
     * Lists a principal's account settings. With {@code effectiveSettings}, every name is reported
     * at the value that principal actually reads: its own setting, else the account default, else
     * the setting's built-in default. Without it, only the settings that principal explicitly set
     * are returned, which is why an untouched account lists nothing.
     */
    public AccountSettingPage listAccountSettings(String filterName, String filterValue,
                                                   String principalArn, boolean effectiveSettings,
                                                   Integer maxResults, String nextToken, String region) {
        if (filterName != null) {
            requireAccountSettingName(filterName);
        }
        if (filterValue != null && filterName == null) {
            throw new AwsException("InvalidParameterException",
                    "You must also specify an account setting name to filter by value.", 400);
        }
        String principal = principalArn != null ? principalArn : rootPrincipalArn();
        List<AccountSetting> settings = new ArrayList<>();
        for (String name : ACCOUNT_SETTING_NAMES) {
            String explicit = explicitAccountSetting(principal, name, region);
            if (explicit != null) {
                settings.add(new AccountSetting(name, explicit, principal, settingType(name)));
            } else if (effectiveSettings) {
                settings.add(new AccountSetting(name, effectiveAccountSetting(principal, name, region),
                        principal, settingType(name)));
            }
        }
        List<AccountSetting> filtered = settings.stream()
                .filter(s -> filterName == null || filterName.equals(s.name()))
                .filter(s -> filterValue == null || filterValue.equals(s.value()))
                .toList();

        int offset = decodeListToken(nextToken);
        int pageSize = maxResults != null && maxResults > 0
                ? Math.min(maxResults, MAX_ACCOUNT_SETTING_RESULTS) : MAX_ACCOUNT_SETTING_RESULTS;
        if (offset >= filtered.size()) {
            return new AccountSettingPage(List.of(), null);
        }
        int end = Math.min(offset + pageSize, filtered.size());
        String token = end < filtered.size()
                ? Base64Url.encode(String.valueOf(end))
                : null;
        return new AccountSettingPage(List.copyOf(filtered.subList(offset, end)), token);
    }

    private String effectiveAccountSetting(String principal, String name, String region) {
        String explicit = explicitAccountSetting(principal, name, region);
        if (explicit != null) {
            return explicit;
        }
        String accountDefault = explicitAccountSetting(rootPrincipalArn(), name, region);
        return accountDefault != null ? accountDefault : ACCOUNT_SETTING_DEFAULTS.get(name);
    }

    /**
     * The value a principal set in a region. A row saved before the key carried the region is the
     * default region's, so only that region reads it.
     */
    private String explicitAccountSetting(String principal, String name, String region) {
        String value = accountSettings.get(accountSettingKey(region, principal, name));
        if (value == null && region.equals(regionResolver.getDefaultRegion())) {
            value = accountSettings.get(legacyAccountSettingKey(principal, name));
        }
        return value;
    }

    /** Drops the region-less row a write in the default region supersedes, returning its value. */
    private String removeLegacyAccountSetting(String principal, String name, String region) {
        return region.equals(regionResolver.getDefaultRegion())
                ? accountSettings.remove(legacyAccountSettingKey(principal, name)) : null;
    }

    private static String settingType(String name) {
        return AWS_MANAGED_SETTING.equals(name) ? "aws_managed" : "user";
    }

    private static String accountSettingKey(String region, String principalArn, String name) {
        return region + "::" + principalArn + "::" + name;
    }

    private static String legacyAccountSettingKey(String principalArn, String name) {
        return principalArn + "::" + name;
    }

    private String rootPrincipalArn() {
        return regionResolver.buildGlobalArn("iam", "root");
    }

    private static void requireAccountSettingName(String name) {
        if (!ACCOUNT_SETTING_NAMES.contains(name)) {
            throw new AwsException("InvalidParameterException",
                    "Invalid account setting name: " + name, 400);
        }
    }

    /**
     * Most settings are an opt-in flag, but two are not: the Fargate retirement wait is a number of
     * calendar days, and the default log driver mode names a delivery mode.
     */
    private static void validateAccountSetting(String name, String value) {
        requireAccountSettingName(name);
        Set<String> allowed = switch (name) {
            case "fargateTaskRetirementWaitPeriod" -> Set.of("0", "7", "14");
            case "defaultLogDriverMode" -> Set.of("blocking", "non-blocking");
            case "containerInsights" -> Set.of("enabled", "disabled", "enhanced", "on", "off");
            default -> Set.of("enabled", "disabled", "on", "off");
        };
        if (!allowed.contains(value)) {
            throw new AwsException("InvalidParameterException",
                    "Invalid value for account setting " + name + ": " + value, 400);
        }
    }

    // ── Attributes ────────────────────────────────────────────────────────────

    /** The only target an attribute can be applied to. */
    private static final String ATTRIBUTE_TARGET_TYPE = "container-instance";
    /** "You can specify up to 10 custom attributes for each resource." */
    private static final int MAX_ATTRIBUTES_PER_TARGET = 10;

    /**
     * Applies attributes to container instances of one cluster. Attributes are stored per cluster,
     * not per target id alone: the same instance id in two clusters is two different targets, and
     * ListAttributes is documented as listing "the attributes for Amazon ECS resources within a
     * specified target type and cluster".
     */
    public List<Attribute> putAttributes(String clusterRef, List<Attribute> attrs, String region) {
        EcsCluster cluster = resolveClusterOrDefault(clusterRef, region);
        if (attrs.size() > MAX_ATTRIBUTES_PER_TARGET) {
            throw new AwsException("AttributeLimitExceededException",
                    "You can specify up to " + MAX_ATTRIBUTES_PER_TARGET
                            + " attributes in a single call.", 400);
        }
        List<Attribute> stored = new ArrayList<>();
        for (Attribute attr : attrs) {
            requireAttributeTarget(cluster, attr);
            String key = attributeKey(cluster, attr.targetId());
            List<Attribute> existing = attributes.computeIfAbsent(key, k -> new ArrayList<>());
            existing.removeIf(a -> a.name().equals(attr.name()));
            if (existing.size() >= MAX_ATTRIBUTES_PER_TARGET) {
                throw new AwsException("AttributeLimitExceededException",
                        "You can apply up to " + MAX_ATTRIBUTES_PER_TARGET
                                + " custom attributes for each resource.", 400);
            }
            existing.add(attr);
            attributes.put(key, existing);
            stored.add(attr);
        }
        return stored;
    }

    public List<Attribute> deleteAttributes(String clusterRef, List<Attribute> attrs, String region) {
        EcsCluster cluster = resolveClusterOrDefault(clusterRef, region);
        List<Attribute> deleted = new ArrayList<>();
        for (Attribute attr : attrs) {
            requireAttributeTarget(cluster, attr);
            String key = attributeKey(cluster, attr.targetId());
            List<Attribute> existing = attributes.get(key);
            if (existing != null) {
                existing.removeIf(a -> {
                    if (a.name().equals(attr.name())) {
                        deleted.add(a);
                        return true;
                    }
                    return false;
                });
                if (existing.isEmpty()) {
                    attributes.remove(key);
                } else {
                    attributes.put(key, existing);
                }
            }
        }
        return deleted;
    }

    /**
     * An attribute names a container instance of this cluster, and ECS answers one that does not
     * exist with a {@code TargetNotFoundException} rather than storing an orphan.
     */
    private void requireAttributeTarget(EcsCluster cluster, Attribute attr) {
        if (attr.targetType() != null && !ATTRIBUTE_TARGET_TYPE.equals(attr.targetType())) {
            throw new AwsException("InvalidParameterException",
                    "Invalid target type: " + attr.targetType(), 400);
        }
        if (resolveContainerInstance(cluster.getClusterArn(), attr.targetId()) == null) {
            throw new AwsException("TargetNotFoundException",
                    "The specified target was not found: " + attr.targetId(), 400);
        }
    }

    private static String attributeKey(EcsCluster cluster, String targetId) {
        return cluster.getClusterArn() + "/" + targetId;
    }

    /** {@code targetType} is required, and {@code container-instance} is its only valid value. */
    public ListAttributesPage listAttributes(String clusterRef, String targetType,
                                              String attributeName, String attributeValue,
                                              Integer maxResults, String nextToken, String region) {
        EcsCluster cluster = resolveClusterOrDefault(clusterRef, region);
        if (!ATTRIBUTE_TARGET_TYPE.equals(targetType)) {
            throw new AwsException("InvalidParameterException",
                    "targetType is required and must be " + ATTRIBUTE_TARGET_TYPE + ".", 400);
        }
        if (attributeValue != null && attributeName == null) {
            throw new AwsException("InvalidParameterException",
                    "You must also specify an attribute name to filter by value.", 400);
        }
        String prefix = cluster.getClusterArn() + "/";
        List<Attribute> matches = attributes.entrySet().stream()
                .filter(e -> e.getKey().startsWith(prefix))
                .flatMap(e -> e.getValue().stream())
                .filter(a -> attributeName == null || attributeName.equals(a.name()))
                .filter(a -> attributeValue == null || attributeValue.equals(a.value()))
                .toList();

        int offset = decodeListToken(nextToken);
        int pageSize = maxResults != null && maxResults > 0
                ? Math.min(maxResults, MAX_LIST_RESULTS) : MAX_LIST_RESULTS;
        if (offset >= matches.size()) {
            return new ListAttributesPage(List.of(), null);
        }
        int end = Math.min(offset + pageSize, matches.size());
        String token = end < matches.size()
                ? Base64Url.encode(String.valueOf(end))
                : null;
        return new ListAttributesPage(List.copyOf(matches.subList(offset, end)), token);
    }

    /** A page of attributes, with the token that continues the listing. */
    public record ListAttributesPage(List<Attribute> attributes, String nextToken) {}

    // ── Container Instances ───────────────────────────────────────────────────

    /** The statuses a container instance can report. */
    private static final Set<String> CONTAINER_INSTANCE_STATUSES = Set.of(
            "ACTIVE", "DRAINING", "REGISTERING", "DEREGISTERING", "REGISTRATION_FAILED", "INACTIVE");
    /** "The only valid values for this action are ACTIVE and DRAINING." */
    private static final Set<String> UPDATABLE_CONTAINER_INSTANCE_STATUSES = Set.of("ACTIVE", "DRAINING");
    private static final Pattern RUNNING_TASKS_COUNT_FILTER = Pattern.compile(
            "^\\s*runningTasksCount\\s*(==|!=|>=|<=|>|<|equals|not_equals|greater_than_equal|"
                    + "greater_than|less_than_equal|less_than)\\s*(-?\\d+)\\s*$");
    /** "A list of up to 10 container instance IDs or full ARN entries." */
    private static final int MAX_CONTAINER_INSTANCES_PER_UPDATE = 10;
    /** What the agent reports when a registration carried no versionInfo of its own. */
    private static final Map<String, Object> DEFAULT_VERSION_INFO =
            Map.of("agentVersion", "1.0.0", "agentHash", "floci", "dockerVersion", "DockerVersion: 24.0.0");

    public ContainerInstance registerContainerInstance(String clusterRef, String instanceIdentityDocument,
                                                        List<Attribute> instanceAttributes, String region) {
        RegisterContainerInstanceRequest request = new RegisterContainerInstanceRequest();
        request.setCluster(clusterRef);
        request.setInstanceIdentityDocument(instanceIdentityDocument);
        request.setAttributes(instanceAttributes);
        return registerContainerInstance(request, region);
    }

    /**
     * Registers a container instance, keeping the resources, version info and tags the agent sent:
     * {@code totalResources} is what the instance reports it has, and ECS echoes it back as both
     * {@code registeredResources} and, until tasks are placed, {@code remainingResources}.
     */
    public ContainerInstance registerContainerInstance(RegisterContainerInstanceRequest request,
                                                        String region) {
        String instanceId = identityDocumentInstanceId(request.getInstanceIdentityDocument())
                .orElseGet(() -> "i-floci-" + UUID.randomUUID().toString().substring(0, 8));
        EcsCluster cluster = resolveClusterOrDefault(request.getCluster(), region);
        String instanceArn = request.getContainerInstanceArn() != null
                ? request.getContainerInstanceArn()
                : regionResolver.buildArn("ecs", region,
                        "container-instance/" + cluster.getClusterName() + "/" + UUID.randomUUID());

        ContainerInstance instance = new ContainerInstance();
        instance.setContainerInstanceArn(instanceArn);
        instance.setEc2InstanceId(instanceId);
        instance.setStatus(STATUS_ACTIVE);
        instance.setAgentConnected(true);
        instance.setVersion(1);
        instance.setRegisteredAt(Instant.now());
        instance.setVersionInfo(request.getVersionInfo() != null
                ? request.getVersionInfo() : DEFAULT_VERSION_INFO);
        instance.setRegisteredResources(request.getTotalResources());
        instance.setRemainingResources(request.getTotalResources());
        instance.setAttributes(agentAttributes(request.getAttributes()));
        if (request.getTags() != null && !request.getTags().isEmpty()) {
            instance.setTags(new LinkedHashMap<>(request.getTags()));
        }

        String key = containerInstanceKey(cluster.getClusterArn(), instanceArn);
        containerInstances.put(key, instance);
        refreshRegisteredInstanceCount(cluster, region);
        LOG.infov("Registered container instance: {0} in cluster {1}", instanceArn, cluster.getClusterName());
        return instance;
    }

    /** The caller's attributes with the capabilities an ECS agent reports by default added where they are absent. */
    private static List<Attribute> agentAttributes(List<Attribute> supplied) {
        if (advertisesCapabilities(supplied)) {
            return new ArrayList<>(supplied);
        }
        Map<String, Attribute> byName = new LinkedHashMap<>();
        for (String capability : AGENT_CAPABILITIES) {
            byName.put(capability, new Attribute(capability, null, null, null));
        }
        if (supplied != null) {
            for (Attribute attribute : supplied) {
                byName.put(attribute.name(), attribute);
            }
        }
        return new ArrayList<>(byName.values());
    }

    private static boolean advertisesCapabilities(List<Attribute> supplied) {
        if (supplied == null) {
            return false;
        }
        for (Attribute attribute : supplied) {
            String name = attribute.name();
            if (name != null && (name.startsWith("com.amazonaws.ecs.capability.")
                    || name.startsWith("ecs.capability."))) {
                return true;
            }
        }
        return false;
    }

    /**
     * The {@code instanceId} of the EC2 instance identity document the ECS agent registers with, which
     * is the EC2 instance AWS records the container instance as. Empty when the caller sent no
     * document. A document that is not JSON, or names no instance, is rejected rather than replaced
     * by a generated id, so a registration never silently stands for some other instance.
     */
    static Optional<String> identityDocumentInstanceId(String identityDocument) {
        if (identityDocument == null || identityDocument.isBlank()) {
            return Optional.empty();
        }
        String instanceId;
        try {
            instanceId = JsonNodes.asText(IDENTITY_DOCUMENT_JSON.readTree(identityDocument).path("instanceId"), "");
        } catch (JacksonException e) {
            throw new AwsException("InvalidParameterException",
                    "instanceIdentityDocument is not a valid instance identity document.", 400);
        }
        if (instanceId.isBlank()) {
            throw new AwsException("InvalidParameterException",
                    "instanceIdentityDocument does not name an instanceId.", 400);
        }
        return Optional.of(instanceId);
    }

    /**
     * Deregisters an instance, leaving it in the cluster as {@code INACTIVE} rather than dropping
     * it: AWS keeps answering DescribeContainerInstances for a deregistered instance, and only
     * ACTIVE and DRAINING instances count towards the cluster's registered count.
     */
    public ContainerInstance deregisterContainerInstance(String clusterRef, String instanceRef,
                                                          boolean force, String region) {
        synchronized (placementLock) {
            EcsCluster cluster = resolveClusterOrDefault(clusterRef, region);
            ContainerInstance instance = resolveContainerInstanceOrThrow(cluster.getClusterArn(), instanceRef);

            if (!force) {
                long running = tasks.values().stream()
                        .filter(t -> instance.getContainerInstanceArn().equals(t.getContainerInstanceArn()))
                        .filter(t -> TaskStatus.RUNNING.name().equals(t.getLastStatus()))
                        .count();
                if (running > 0) {
                    throw new AwsException("InvalidParameterException",
                            "Container instance has running tasks. Use force=true to deregister.", 400);
                }
            }

            instance.setStatus(STATUS_INACTIVE);
            instance.setAgentConnected(false);
            instance.setVersion(instance.getVersion() + 1);
            refreshRegisteredInstanceCount(cluster, region);
            return instance;
        }
    }

    /** "This includes container instances in both ACTIVE and DRAINING status." */
    private void refreshRegisteredInstanceCount(EcsCluster cluster, String region) {
        String prefix = containerInstanceKey(cluster.getClusterArn(), "");
        long registered = containerInstances.entrySet().stream()
                .filter(e -> e.getKey().startsWith(prefix))
                .map(Map.Entry::getValue)
                .filter(ci -> STATUS_ACTIVE.equals(ci.getStatus()) || "DRAINING".equals(ci.getStatus()))
                .count();
        cluster.setRegisteredContainerInstancesCount((int) registered);
        persistCluster(region, cluster);
    }

    public List<ContainerInstance> describeContainerInstances(String clusterRef,
                                                               List<String> instanceRefs, String region) {
        return describeContainerInstancesDetailed(clusterRef, instanceRefs, region).instances();
    }

    public record DescribeContainerInstancesResult(List<ContainerInstance> instances,
                                                    List<Failure> failures) {}

    public DescribeContainerInstancesResult describeContainerInstancesDetailed(
            String clusterRef, List<String> instanceRefs, String region) {
        EcsCluster cluster = resolveClusterOrDefault(clusterRef, region);
        List<ContainerInstance> result = new ArrayList<>();
        List<Failure> failures = new ArrayList<>();
        for (String ref : instanceRefs) {
            ContainerInstance instance = resolveContainerInstance(cluster.getClusterArn(), ref);
            if (instance != null) {
                result.add(instance);
            } else {
                failures.add(Failure.missing(AwsArnUtils.looksLikeArn(ref) ? ref
                        : containerInstanceArnFor(cluster, ref, region)));
            }
        }
        return new DescribeContainerInstancesResult(result, failures);
    }

    private String containerInstanceArnFor(EcsCluster cluster, String ref, String region) {
        return regionResolver.buildArn("ecs", region,
                "container-instance/" + cluster.getClusterName() + "/" + ref);
    }

    public List<String> listContainerInstances(String clusterRef, String status, String region) {
        return listContainerInstances(clusterRef, status, null, null, null, region).arns();
    }

    /**
     * Lists container instance ARNs. A request that names no status gets every instance other than
     * the {@code INACTIVE} ones, which is AWS's documented default rather than everything.
     */
    public ListPage listContainerInstances(String clusterRef, String status, String filter,
                                            Integer maxResults, String nextToken, String region) {
        EcsCluster cluster = resolveClusterOrDefault(clusterRef, region);
        if (status != null && !CONTAINER_INSTANCE_STATUSES.contains(status)) {
            throw new AwsException("InvalidParameterException",
                    "Invalid container instance status: " + status, 400);
        }
        LongPredicate query = containerInstanceCountFilter(filter);
        Map<String, Long> runningCounts = filter == null ? Map.of()
                : runningTaskCountsForClusterArn(cluster.getClusterArn());
        String prefix = containerInstanceKey(cluster.getClusterArn(), "");
        List<String> arns = containerInstances.entrySet().stream()
                .filter(e -> e.getKey().startsWith(prefix))
                .map(Map.Entry::getValue)
                .filter(ci -> status != null
                        ? status.equals(ci.getStatus())
                        : !STATUS_INACTIVE.equals(ci.getStatus()))
                .filter(ci -> query.test(runningCounts.getOrDefault(ci.getContainerInstanceArn(), 0L)))
                .map(ContainerInstance::getContainerInstanceArn)
                .toList();
        return paginate(arns, maxResults, nextToken);
    }

    long runningTaskCountForInstance(String clusterRef, String instanceArn, String region) {
        if (instanceArn == null) {
            return 0;
        }
        String clusterArn = resolveClusterOrDefault(clusterRef, region).getClusterArn();
        return tasks.values().stream()
                .filter(EcsService::countsTowardRunningTasks)
                .filter(task -> clusterArn.equals(task.getClusterArn()))
                .filter(task -> instanceArn.equals(task.getContainerInstanceArn()))
                .count();
    }

    long pendingTaskCountForInstance(String clusterRef, String instanceArn, String region) {
        if (instanceArn == null) {
            return 0;
        }
        String clusterArn = resolveClusterOrDefault(clusterRef, region).getClusterArn();
        return tasks.values().stream()
                .filter(EcsService::countsTowardPendingTasks)
                .filter(task -> clusterArn.equals(task.getClusterArn()))
                .filter(task -> instanceArn.equals(task.getContainerInstanceArn()))
                .count();
    }

    Map<String, Long> runningTaskCountsForCluster(String clusterRef, String region) {
        return runningTaskCountsForClusterArn(resolveClusterOrDefault(clusterRef, region).getClusterArn());
    }

    private Map<String, Long> runningTaskCountsForClusterArn(String clusterArn) {
        return tasks.values().stream()
                .filter(task -> clusterArn.equals(task.getClusterArn()))
                .filter(EcsService::countsTowardRunningTasks)
                .collect(Collectors.groupingBy(EcsTask::getContainerInstanceArn, Collectors.counting()));
    }

    Map<String, Long> pendingTaskCountsForCluster(String clusterRef, String region) {
        String clusterArn = resolveClusterOrDefault(clusterRef, region).getClusterArn();
        return tasks.values().stream()
                .filter(task -> clusterArn.equals(task.getClusterArn()))
                .filter(EcsService::countsTowardPendingTasks)
                .collect(Collectors.groupingBy(EcsTask::getContainerInstanceArn, Collectors.counting()));
    }

    private static boolean countsTowardRunningTasks(EcsTask task) {
        return task.getContainerInstanceArn() != null
                && TaskStatus.RUNNING.name().equals(task.getDesiredStatus());
    }

    private static boolean countsTowardPendingTasks(EcsTask task) {
        return task.getContainerInstanceArn() != null
                && TaskStatus.PENDING.name().equals(task.getLastStatus());
    }

    private static LongPredicate containerInstanceCountFilter(String filter) {
        if (filter == null) {
            return count -> true;
        }
        Matcher matcher = RUNNING_TASKS_COUNT_FILTER.matcher(filter);
        if (!matcher.matches()) {
            throw new AwsException("InvalidParameterException",
                    "Unsupported or invalid container instance filter: " + filter, 400);
        }
        long count;
        try {
            count = Long.parseLong(matcher.group(2));
        } catch (NumberFormatException e) {
            throw new AwsException("InvalidParameterException",
                    "Invalid runningTasksCount in container instance filter: " + filter, 400);
        }
        return switch (matcher.group(1)) {
            case "==", "equals" -> running -> running == count;
            case "!=", "not_equals" -> running -> running != count;
            case ">", "greater_than" -> running -> running > count;
            case ">=", "greater_than_equal" -> running -> running >= count;
            case "<", "less_than" -> running -> running < count;
            case "<=", "less_than_equal" -> running -> running <= count;
            default -> throw new IllegalStateException("Unmatched container instance filter operator");
        };
    }

    public ContainerInstance updateContainerAgent(String clusterRef, String instanceRef, String region) {
        EcsCluster cluster = resolveClusterOrDefault(clusterRef, region);
        ContainerInstance instance = resolveContainerInstanceOrThrow(cluster.getClusterArn(), instanceRef);
        instance.setAgentUpdateStatus("UPDATED");
        instance.setVersion(instance.getVersion() + 1);
        return instance;
    }

    public record UpdateContainerInstancesStateResult(List<ContainerInstance> instances,
                                                       List<Failure> failures) {}

    /**
     * Moves instances between {@code ACTIVE} and {@code DRAINING}, the only two states this action
     * sets. "A container instance can't be changed to DRAINING until it has reached an ACTIVE
     * status", and an instance the cluster does not have comes back as a failure, not an error.
     */
    public UpdateContainerInstancesStateResult updateContainerInstancesState(
            String clusterRef, List<String> instanceRefs, String status, String region) {
        synchronized (placementLock) {
            EcsCluster cluster = resolveClusterOrDefault(clusterRef, region);
            if (!UPDATABLE_CONTAINER_INSTANCE_STATUSES.contains(status)) {
                throw new AwsException("InvalidParameterException",
                        "The only valid container instance states for this action are "
                                + "ACTIVE and DRAINING.", 400);
            }
            if (instanceRefs.size() > MAX_CONTAINER_INSTANCES_PER_UPDATE) {
                throw new AwsException("InvalidParameterException",
                        "You can update at most " + MAX_CONTAINER_INSTANCES_PER_UPDATE
                                + " container instances in a single call.", 400);
            }
            List<ContainerInstance> updated = new ArrayList<>();
            List<Failure> failures = new ArrayList<>();
            for (String ref : instanceRefs) {
                ContainerInstance instance = resolveContainerInstance(cluster.getClusterArn(), ref);
                if (instance == null) {
                    failures.add(Failure.missing(AwsArnUtils.looksLikeArn(ref) ? ref
                            : containerInstanceArnFor(cluster, ref, region)));
                    continue;
                }
                if ("DRAINING".equals(status) && !STATUS_ACTIVE.equals(instance.getStatus())) {
                    throw new AwsException("InvalidParameterException",
                            "Container instance " + instance.getContainerInstanceArn()
                                    + " must be ACTIVE before it can be set to DRAINING.", 400);
                }
                instance.setStatus(status);
                instance.setVersion(instance.getVersion() + 1);
                updated.add(instance);
            }
            refreshRegisteredInstanceCount(cluster, region);
            return new UpdateContainerInstancesStateResult(updated, failures);
        }
    }

    // ── Capacity Providers ────────────────────────────────────────────────────

    /** The two providers Fargate predefines, which exist in every account and cannot be deleted. */
    private static final Set<String> RESERVED_CAPACITY_PROVIDERS = Set.of("FARGATE", "FARGATE_SPOT");
    private static final List<String> RESERVED_CAPACITY_PROVIDER_PREFIXES =
            List.of("aws", "ecs", "fargate");
    private static final int MAX_CAPACITY_PROVIDER_NAME_LENGTH = 255;
    private static final Pattern CAPACITY_PROVIDER_NAME_PATTERN = Pattern.compile("[A-Za-z0-9_-]+");
    /** The only provider type Floci mints: a created provider always wraps an Auto Scaling group. */
    private static final String CAPACITY_PROVIDER_TYPE_EC2 = "EC2_AUTOSCALING";

    public synchronized CapacityProvider createCapacityProvider(String name, Map<String, Object> asgProvider,
                                                                Map<String, String> tags, String region) {
        validateCapacityProviderName(name);
        if (findActiveCapacityProvider(name, region) != null) {
            throw new AwsException("InvalidParameterException",
                    "A capacity provider with name " + name + " already exists.", 400);
        }
        CapacityProvider cp = new CapacityProvider();
        cp.setName(name);
        cp.setCapacityProviderArn(regionResolver.buildArn("ecs", region, "capacity-provider/" + name));
        cp.setStatus("ACTIVE");
        cp.setUpdateStatus("CREATE_COMPLETE");
        cp.setType(CAPACITY_PROVIDER_TYPE_EC2);
        cp.setAutoScalingGroupProvider(asgProvider);
        if (tags != null) {
            cp.setTags(tags);
        }
        capacityProviders.save(cp);
        return cp;
    }

    public synchronized CapacityProvider updateCapacityProvider(String name, Map<String, Object> asgProvider,
                                                                String region) {
        CapacityProvider cp = capacityProviders.find(name, region);
        if (cp == null) {
            throw capacityProviderNotFound();
        }
        if (cp.deleted()) {
            throw new AwsException("ClientException",
                    "The capacity provider could not be updated because it has been deleted.", 400);
        }
        cp.setAutoScalingGroupProvider(asgProvider);
        cp.setUpdateStatus("UPDATE_COMPLETE");
        capacityProviders.save(cp);
        return cp;
    }

    /**
     * Deletes a capacity provider. "The FARGATE and FARGATE_SPOT capacity providers are reserved
     * and can't be deleted", and "only capacity providers that aren't associated with a cluster
     * can be deleted": both come back as InvalidParameterException rather than removing anything.
     *
     * <p>The delete response reports DEPROVISIONING with DELETE_IN_PROGRESS. The stored provider
     * is INACTIVE with DELETE_COMPLETE when it is next described by name or ARN.
     */
    public synchronized CapacityProvider deleteCapacityProvider(String nameOrArn, String region) {
        if (RESERVED_CAPACITY_PROVIDERS.contains(nameOrArn)) {
            throw new AwsException("InvalidParameterException",
                    "The " + nameOrArn + " capacity provider is reserved and can't be deleted.", 400);
        }
        CapacityProvider cp = capacityProviders.find(nameOrArn, region);
        if (cp == null) {
            throw new AwsException("ClientException", "Failed to get info for provided CapacityProvider", 400);
        }
        if (cp.deleted()) {
            throw capacityProviderNotFound();
        }
        String attachedTo = clusterUsingCapacityProvider(cp.getName(), region);
        if (attachedTo != null) {
            throw new AwsException("InvalidParameterException",
                    "The capacity provider " + cp.getName() + " is associated with cluster "
                            + attachedTo + " and can't be deleted. Remove it with "
                            + "PutClusterCapacityProviders or delete the cluster first.", 400);
        }
        String usedBy = serviceUsingCapacityProvider(cp, region);
        if (usedBy != null) {
            throw new AwsException("InvalidParameterException",
                    "The capacity provider " + cp.getName() + " is in the capacity provider "
                            + "strategy of service " + usedBy + " and can't be deleted. Remove it "
                            + "from the service's capacity provider strategy with UpdateService "
                            + "first.", 400);
        }
        capacityProviders.save(cp.withStatus(STATUS_INACTIVE, "DELETE_COMPLETE"));
        return cp.withStatus("DEPROVISIONING", STATUS_DELETE_IN_PROGRESS);
    }

    public record DescribeCapacityProvidersResult(List<CapacityProvider> capacityProviders,
                                                   List<Failure> failures) {}

    public List<CapacityProvider> describeCapacityProviders(List<String> providers, String region) {
        return describeCapacityProvidersDetailed(providers, region).capacityProviders();
    }

    /**
     * Describes capacity providers, reporting a name that matches none as a {@code MISSING}
     * failure rather than dropping it from the answer.
     */
    public DescribeCapacityProvidersResult describeCapacityProvidersDetailed(List<String> providers,
                                                                              String region) {
        if (providers == null || providers.isEmpty()) {
            List<CapacityProvider> result =
                    new ArrayList<>(List.of(builtInFargate(region), builtInFargateSpot(region)));
            result.addAll(capacityProviders.listActive(region));
            return new DescribeCapacityProvidersResult(result, List.of());
        }
        List<CapacityProvider> found = new ArrayList<>();
        List<Failure> failures = new ArrayList<>();
        for (String ref : providers) {
            CapacityProvider cp = switch (ref) {
                case "FARGATE" -> builtInFargate(region);
                case "FARGATE_SPOT" -> builtInFargateSpot(region);
                default -> capacityProviders.find(ref, region);
            };
            if (cp == null) {
                failures.add(Failure.missing(AwsArnUtils.looksLikeArn(ref) ? ref
                        : regionResolver.buildArn("ecs", region, "capacity-provider/" + ref)));
                continue;
            }
            found.add(cp);
        }
        return new DescribeCapacityProvidersResult(found, failures);
    }

    /** The cluster of the region a capacity provider is attached to, or {@code null} when none is. */
    private String clusterUsingCapacityProvider(String name, String region) {
        return clusters.values().stream()
                .filter(c -> region.equals(regionResolver.regionOf(c.getClusterArn())))
                .filter(c -> c.getCapacityProviders() != null && c.getCapacityProviders().contains(name))
                .map(EcsCluster::getClusterName)
                .findFirst().orElse(null);
    }

    /**
     * The first active service whose capacity provider strategy still names {@code cp}, by name or
     * by ARN, or {@code null}. DeleteCapacityProvider requires the provider to be out of every
     * service's strategy, not only out of every cluster. A deleted service is INACTIVE and holds
     * nothing back.
     */
    private String serviceUsingCapacityProvider(CapacityProvider cp, String region) {
        return services.values().stream()
                .filter(svc -> !"INACTIVE".equals(svc.getStatus()))
                .filter(svc -> region.equals(regionResolver.regionOf(svc.getServiceArn())))
                .filter(svc -> svc.getCapacityProviderStrategy() != null
                        && svc.getCapacityProviderStrategy().stream()
                                .anyMatch(item -> cp.getName().equals(item.capacityProvider())
                                        || cp.getCapacityProviderArn().equals(item.capacityProvider())))
                .map(EcsServiceModel::getServiceName)
                .findFirst().orElse(null);
    }

    /**
     * "Up to 255 characters are allowed. They include letters (both upper and lowercase letters),
     * numbers, underscores (_), and hyphens (-). The name can't be prefixed with aws, ecs, or
     * fargate."
     */
    private static void validateCapacityProviderName(String name) {
        if (name == null || name.isBlank()) {
            throw new AwsException("InvalidParameterException",
                    "Capacity provider name is required.", 400);
        }
        if (name.length() > MAX_CAPACITY_PROVIDER_NAME_LENGTH
                || !CAPACITY_PROVIDER_NAME_PATTERN.matcher(name).matches()) {
            throw new AwsException("InvalidParameterException",
                    "Capacity provider names can be up to " + MAX_CAPACITY_PROVIDER_NAME_LENGTH
                            + " characters long and contain letters, numbers, underscores and "
                            + "hyphens only.", 400);
        }
        String lower = name.toLowerCase(Locale.ROOT);
        for (String reserved : RESERVED_CAPACITY_PROVIDER_PREFIXES) {
            if (lower.startsWith(reserved)) {
                throw new AwsException("InvalidParameterException",
                        "Capacity provider names can't be prefixed with \"aws\", \"ecs\" or "
                                + "\"fargate\".", 400);
            }
        }
    }

    private CapacityProvider builtInFargate(String region) {
        return builtInCapacityProvider("FARGATE", region);
    }

    private CapacityProvider builtInFargateSpot(String region) {
        return builtInCapacityProvider("FARGATE_SPOT", region);
    }

    private CapacityProvider builtInCapacityProvider(String name, String region) {
        CapacityProvider cp = new CapacityProvider();
        cp.setName(name);
        cp.setStatus("ACTIVE");
        cp.setType(name);
        cp.setCapacityProviderArn(regionResolver.buildArn("ecs", region, "capacity-provider/" + name));
        return cp;
    }

    // ── Task Sets ─────────────────────────────────────────────────────────────

    /** The deployment controllers a task set can live under; a ROLLING service manages its own. */
    private static final Set<String> TASK_SET_CONTROLLERS = Set.of("EXTERNAL", "CODE_DEPLOY");
    /** The only unit {@code Scale} accepts, so the computed count is always a percentage. */
    private static final String SCALE_UNIT_PERCENT = "PERCENT";
    /** The stability a task set reports while Floci places no tasks of its own for one. */
    private static final String STABILITY_STATUS_STEADY_STATE = "STEADY_STATE";

    public TaskSet createTaskSet(String clusterRef, String serviceRef, String taskDefinitionRef,
                                  LaunchType launchType, double scaleValue, String scaleUnit,
                                  String externalId, String region) {
        CreateTaskSetRequest request = new CreateTaskSetRequest();
        request.setCluster(clusterRef);
        request.setService(serviceRef);
        request.setTaskDefinition(taskDefinitionRef);
        request.setLaunchType(launchType);
        request.setScaleValue(scaleValue);
        request.setScaleUnit(scaleUnit);
        request.setExternalId(externalId);
        return createTaskSet(request, region);
    }

    /**
     * Creates a task set, which only a service using the {@code EXTERNAL} or {@code CODE_DEPLOY}
     * deployment controller can have: a ROLLING service runs its own deployments, and AWS refuses
     * the call rather than creating a task set nothing will ever place.
     */
    public TaskSet createTaskSet(CreateTaskSetRequest request, String region) {
        EcsCluster cluster = resolveClusterOrDefault(request.getCluster(), region);
        EcsServiceModel svc = resolveServiceOrThrow(cluster.getClusterName(), request.getService(), region);
        TaskDefinition taskDef = resolveTaskDefinitionOrThrow(request.getTaskDefinition(), region);

        String controller = svc.getDeploymentController() != null
                ? svc.getDeploymentController() : "ECS";
        if (!TASK_SET_CONTROLLERS.contains(controller)) {
            throw new AwsException("InvalidParameterException",
                    "Task sets can only be created for services using the EXTERNAL or CODE_DEPLOY "
                            + "deployment controller type.", 400);
        }
        if (request.getLaunchType() != null && request.getCapacityProviderStrategy() != null
                && !request.getCapacityProviderStrategy().isEmpty()) {
            throw new AwsException("InvalidParameterException",
                    "You cannot specify both a launch type and a capacity provider strategy.", 400);
        }
        if (request.getScaleUnit() != null && !SCALE_UNIT_PERCENT.equals(request.getScaleUnit())) {
            throw new AwsException("InvalidParameterException",
                    "Invalid scale unit: " + request.getScaleUnit(), 400);
        }

        TaskSet ts = newTaskSet(newDeploymentId(), svc, cluster, taskDef.getTaskDefinitionArn(), region);
        ts.setStatus(STATUS_ACTIVE);
        ts.setScaleValue(request.getScaleValue() != null ? request.getScaleValue() : 100.0);
        ts.setScaleUnit(SCALE_UNIT_PERCENT);
        ts.setCapacityProviderStrategy(request.getCapacityProviderStrategy());
        ts.setLaunchType(taskSetLaunchType(request, cluster));
        ts.setExternalId(request.getExternalId());
        ts.setStartedBy(request.getStartedBy());
        ts.setNetworkConfiguration(request.getNetworkConfiguration() != null
                ? request.getNetworkConfiguration() : svc.getNetworkConfiguration());
        ts.setLoadBalancers(request.getLoadBalancers());
        ts.setServiceRegistries(request.getServiceRegistries());
        if (request.getTags() != null && !request.getTags().isEmpty()) {
            ts.setTags(new LinkedHashMap<>(request.getTags()));
        }
        if (ts.getLaunchType() == LaunchType.FARGATE) {
            String requested = request.getPlatformVersion();
            ts.setPlatformVersion(requested == null || requested.isBlank()
                    || PLATFORM_VERSION_LATEST.equals(requested) ? DEFAULT_PLATFORM_VERSION : requested);
            ts.setPlatformFamily(platformFamilyOf(taskDef));
        }
        ts.setCreatedAt(Instant.now());
        ts.setUpdatedAt(Instant.now());
        applyTaskSetScale(ts, svc);

        taskSets.put(ts.getTaskSetArn(), ts);
        return ts;
    }

    /**
     * {@code arn:<partition>:ecs:<region>:<account>:task-set/<cluster>/<service>/<id>}, as AWS mints a task set's ARN,
     * from its service's ARN, {@code service/<cluster>/<service>}. The service's ARN is minted in the Region it was
     * created in, which a cluster ARN need not be: a request may name its cluster by another Region's ARN.
     */
    static String taskSetArn(String serviceArn, String taskSetId) {
        AwsArnUtils.Arn service = AwsArnUtils.parse(serviceArn);
        return new AwsArnUtils.Arn(service.partition(), "ecs", service.region(), service.accountId(),
                "task-set/" + service.resourceAfterType() + "/" + taskSetId).toString();
    }

    private TaskSet newTaskSet(String id, EcsServiceModel svc, EcsCluster cluster,
                               String taskDefinition, String region) {
        TaskSet ts = new TaskSet();
        ts.setId(id);
        ts.setTaskSetArn(taskSetArn(svc.getServiceArn(), id));
        ts.setServiceArn(svc.getServiceArn());
        ts.setClusterArn(cluster.getClusterArn());
        ts.setTaskDefinition(taskDefinition);
        return ts;
    }

    private void createInitialTaskSet(EcsServiceModel svc, EcsCluster cluster, String region) {
        // The service scheduler already starts these tasks under this deployment ID.
        TaskSet ts = newTaskSet(svc.getDeploymentId(), svc, cluster, svc.getTaskDefinition(), region);
        ts.setStatus("PRIMARY");
        ts.setScaleUnit(SCALE_UNIT_PERCENT);
        ts.setScaleValue(100.0);
        ts.setCapacityProviderStrategy(svc.getCapacityProviderStrategy());
        ts.setLaunchType(svc.getLaunchType());
        ts.setNetworkConfiguration(svc.getNetworkConfiguration());
        ts.setLoadBalancers(svc.getLoadBalancers());
        ts.setServiceRegistries(svc.getServiceRegistries());
        if (svc.getLaunchType() == LaunchType.FARGATE) {
            ts.setPlatformVersion(resolvePlatformVersion(svc.getPlatformVersion()));
            ts.setPlatformFamily(svc.getPlatformFamily());
        }
        ts.setCreatedAt(svc.getCreatedAt());
        ts.setUpdatedAt(svc.getCreatedAt());
        refreshScheduledTaskSet(ts, svc);
        taskSets.put(ts.getTaskSetArn(), ts);
    }

    private void refreshScheduledTaskSet(TaskSet ts, EcsServiceModel svc) {
        if (!"CODE_DEPLOY".equals(svc.getDeploymentController()) || !ts.getId().equals(deploymentId(svc))) {
            return;
        }
        int running = 0;
        int pending = 0;
        for (EcsTask task : tasks.values()) {
            if (!ts.getId().equals(task.getStartedBy())
                    || !ts.getServiceArn().equals(task.getOwningServiceArn())) {
                continue;
            }
            if (TaskStatus.RUNNING.name().equals(task.getLastStatus())) {
                running++;
            } else if (PENDING_TASK_STATUSES.contains(task.getLastStatus())) {
                pending++;
            }
        }
        int desired = (int) Math.ceil(svc.getDesiredCount() * ts.getScaleValue() / 100.0);
        ts.setComputedDesiredCount(desired);
        ts.setRunningCount(running);
        ts.setPendingCount(pending);
        String stability = running == desired && pending == 0 ? STABILITY_STATUS_STEADY_STATE : "STABILIZING";
        if (!stability.equals(ts.getStabilityStatus())) {
            ts.setStabilityStatus(stability);
            ts.setStabilityStatusAt(Instant.now());
        }
    }

    /**
     * A task set that names neither a launch type nor a capacity provider strategy takes the
     * cluster's default strategy, and falls back to EC2 when the cluster has none, as AWS does.
     */
    private LaunchType taskSetLaunchType(CreateTaskSetRequest request, EcsCluster cluster) {
        if (request.getLaunchType() != null) {
            return request.getLaunchType();
        }
        List<CapacityProviderStrategyItem> strategy = request.getCapacityProviderStrategy();
        if (strategy == null || strategy.isEmpty()) {
            strategy = clusterDefaultStrategy(cluster);
        }
        if (strategy == null || strategy.isEmpty()) {
            return LaunchType.EC2;
        }
        return strategy.stream()
                .map(CapacityProviderStrategyItem::capacityProvider)
                .anyMatch(FARGATE_CAPACITY_PROVIDERS::contains) ? LaunchType.FARGATE : LaunchType.EC2;
    }

    /**
     * Stamps {@code computedDesiredCount}, which AWS derives from the service's desired count and
     * the task set's scale percentage, always rounding up: a computed 1.2 becomes 2 tasks.
     *
     * <p>Explicitly created task sets simulate scheduling and report {@code STEADY_STATE}.
     * The initial CodeDeploy task set uses the service scheduler's real task counts.
     */
    private void applyTaskSetScale(TaskSet ts, EcsServiceModel svc) {
        ts.setComputedDesiredCount(
                (int) Math.ceil(svc.getDesiredCount() * ts.getScaleValue() / 100.0));
        ts.setStabilityStatus(STABILITY_STATUS_STEADY_STATE);
        ts.setStabilityStatusAt(Instant.now());
    }

    public TaskSet updateTaskSet(String clusterRef, String serviceRef, String taskSetRef,
                                  double scaleValue, String scaleUnit, String region) {
        EcsCluster cluster = resolveClusterOrDefault(clusterRef, region);
        EcsServiceModel svc = resolveServiceOrThrow(cluster.getClusterName(), serviceRef, region);
        TaskSet ts = resolveTaskSetOrThrow(svc, taskSetRef);
        if (scaleUnit != null && !SCALE_UNIT_PERCENT.equals(scaleUnit)) {
            throw new AwsException("InvalidParameterException",
                    "Invalid scale unit: " + scaleUnit, 400);
        }
        ts.setScaleValue(scaleValue);
        ts.setScaleUnit(SCALE_UNIT_PERCENT);
        ts.setUpdatedAt(Instant.now());
        applyTaskSetScale(ts, svc);
        refreshScheduledTaskSet(ts, svc);
        return ts;
    }

    /**
     * Deletes a task set. Without {@code force}, AWS refuses one that has not been scaled down to
     * zero, so a deploy tool that forgot to drain the set is told rather than silently losing it.
     */
    public TaskSet deleteTaskSet(String clusterRef, String serviceRef, String taskSetRef,
                                  boolean force, String region) {
        EcsCluster cluster = resolveClusterOrDefault(clusterRef, region);
        EcsServiceModel svc = resolveServiceOrThrow(cluster.getClusterName(), serviceRef, region);
        TaskSet ts = resolveTaskSetOrThrow(svc, taskSetRef);
        if (!force && (ts.getComputedDesiredCount() > 0 || ts.getRunningCount() > 0
                || ts.getPendingCount() > 0)) {
            throw new AwsException("InvalidParameterException",
                    "The task set cannot be deleted because it has not been scaled down to zero. "
                            + "Use the force flag to delete it anyway.", 400);
        }
        ts.setStatus("DRAINING");
        ts.setUpdatedAt(Instant.now());
        taskSets.remove(ts.getTaskSetArn());
        return ts;
    }

    public List<TaskSet> describeTaskSets(String clusterRef, String serviceRef,
                                           List<String> taskSetRefs, String region) {
        return describeTaskSetsDetailed(clusterRef, serviceRef, taskSetRefs, region).taskSets();
    }

    /**
     * The task sets of a service, which {@code DescribeServices} reports on the service itself:
     * a client driving a blue/green deploy reads them from there rather than making a second
     * DescribeTaskSets call.
     */
    public List<TaskSet> taskSetsFor(EcsServiceModel svc) {
        if (svc == null) {
            return List.of();
        }
        List<TaskSet> result = taskSets.values().stream()
                .filter(ts -> svc.getServiceArn().equals(ts.getServiceArn()))
                .sorted(Comparator.comparing(TaskSet::getCreatedAt,
                        Comparator.nullsLast(Comparator.naturalOrder())))
                .toList();
        result.forEach(ts -> refreshScheduledTaskSet(ts, svc));
        return result;
    }

    public record DescribeTaskSetsResult(List<TaskSet> taskSets, List<Failure> failures) {}

    /** Reports a reference that names no task set of this service as a {@code MISSING} failure. */
    public DescribeTaskSetsResult describeTaskSetsDetailed(String clusterRef, String serviceRef,
                                                           List<String> taskSetRefs, String region) {
        EcsCluster cluster = resolveClusterOrDefault(clusterRef, region);
        EcsServiceModel svc = resolveServiceOrThrow(cluster.getClusterName(), serviceRef, region);
        List<TaskSet> ofService = taskSetsFor(svc);
        if (taskSetRefs == null || taskSetRefs.isEmpty()) {
            return new DescribeTaskSetsResult(ofService, List.of());
        }
        List<TaskSet> found = new ArrayList<>();
        List<Failure> failures = new ArrayList<>();
        for (String ref : taskSetRefs) {
            TaskSet match = ofService.stream()
                    .filter(ts -> ref.equals(ts.getTaskSetArn()) || ref.equals(ts.getId()))
                    .findFirst().orElse(null);
            if (match != null) {
                found.add(match);
            } else {
                failures.add(Failure.missing(AwsArnUtils.looksLikeArn(ref) ? ref
                        : taskSetArn(svc.getServiceArn(), ref)));
            }
        }
        return new DescribeTaskSetsResult(found, failures);
    }

    public TaskSet updateServicePrimaryTaskSet(String clusterRef, String serviceRef,
                                                String primaryTaskSetRef, String region) {
        EcsCluster cluster = resolveClusterOrDefault(clusterRef, region);
        EcsServiceModel svc = resolveServiceOrThrow(cluster.getClusterName(), serviceRef, region);
        TaskSet primary = resolveTaskSetOrThrow(svc, primaryTaskSetRef);

        taskSets.values().stream()
                .filter(ts -> ts.getServiceArn().equals(svc.getServiceArn()))
                .forEach(ts -> ts.setStatus(ts.getTaskSetArn().equals(primary.getTaskSetArn())
                        ? "PRIMARY" : STATUS_ACTIVE));

        primary.setUpdatedAt(Instant.now());
        return primary;
    }

    // ── Service Deployments & Revisions ───────────────────────────────────────

    public List<ServiceDeployment> describeServiceDeployments(List<String> deploymentArns) {
        return deploymentArns.stream()
                .map(arn -> serviceDeployments.get(arn))
                .filter(d -> d != null)
                .map(this::settleStatus)
                .toList();
    }

    public List<String> listServiceDeployments(String serviceRef, String clusterRef,
                                                List<String> statusFilter, String region) {
        return listServiceDeploymentsDetailed(serviceRef, clusterRef, statusFilter, region)
                .stream().map(ServiceDeployment::getServiceDeploymentArn).toList();
    }

    public List<ServiceDeployment> listServiceDeploymentsDetailed(String serviceRef, String clusterRef,
                                                                   List<String> statusFilter, String region) {
        EcsCluster cluster = resolveClusterOrDefault(clusterRef, region);
        EcsServiceModel svc = resolveServiceOrThrow(cluster.getClusterName(), serviceRef, region);

        return serviceDeployments.values().stream()
                .filter(d -> d.getServiceArn().equals(svc.getServiceArn()))
                .map(this::settleStatus)
                .filter(d -> statusFilter == null || statusFilter.isEmpty()
                        || statusFilter.contains(d.getStatus()))
                .sorted((a, b) -> b.getCreatedAt().compareTo(a.getCreatedAt()))
                .toList();
    }

    public List<ServiceRevision> describeServiceRevisions(List<String> revisionArns) {
        return revisionArns.stream()
                .map(arn -> serviceRevisions.get(arn))
                .filter(r -> r != null)
                .toList();
    }

    /**
     * The deployments of a service, derived from its current state rather than tracked as a
     * rollout. An ACTIVE service always has exactly one PRIMARY deployment: AWS's own
     * {@code ServicesStable} waiter accepts on
     * {@code length(services[?!(length(deployments) == `1` && runningCount == desiredCount)]) == `0`},
     * so reporting none leaves every SDK waiter polling until it times out.
     *
     * <p>A task-definition change is applied in place rather than draining a previous
     * deployment, so there is never a second ACTIVE entry beside the PRIMARY one. An INACTIVE
     * service has no deployments. CodeDeploy services report their rollout in taskSets.
     */
    public List<Deployment> deploymentsFor(EcsServiceModel svc) {
        if (svc == null || !"ACTIVE".equals(svc.getStatus())
                || "CODE_DEPLOY".equals(svc.getDeploymentController())) {
            return List.of();
        }

        String deploymentId = deploymentId(svc);
        // This deployment's own tasks: counting the ones still draining from the previous
        // deployment would report a task-definition change COMPLETED as soon as it was made.
        long running = runningOnCurrentDeployment(svc);
        boolean converged = running >= svc.getDesiredCount() && !hasProtectedStaleTask(svc);
        boolean rollbackPending = latestServiceDeployment(svc.getServiceArn(), candidate ->
                DEPLOYMENT_STATUS_ROLLBACK_IN_PROGRESS.equals(candidate.getStatus())) != null;
        ServiceDeployment record = lockedCopyOf(deploymentRecordOf(svc));
        boolean failed = deploymentId.equals(svc.getFailedDeploymentId());
        ServiceDeployment failedRecord = failed ? failedDeploymentOf(svc) : null;

        Deployment d = new Deployment();
        d.setId(deploymentId);
        d.setStatus("PRIMARY");
        d.setTaskDefinition(svc.getTaskDefinition());
        d.setDesiredCount(svc.getDesiredCount());
        d.setPendingCount(svc.getPendingCount());
        d.setRunningCount((int) running);
        d.setFailedTasks(record != null ? record.getFailedTasks() : 0);
        if (failed) {
            d.setRolloutState("FAILED");
            d.setRolloutStateReason(failedRecord != null && failedRecord.getStatusReason() != null
                    ? failedRecord.getStatusReason() : CIRCUIT_BREAKER_REASON);
        } else {
            d.setRolloutState(converged && !rollbackPending ? "COMPLETED" : "IN_PROGRESS");
            d.setRolloutStateReason("ECS deployment " + deploymentId
                    + (converged && !rollbackPending ? " completed." : " in progress."));
        }
        // A deployment reports the placement it runs under the same way the service does: a
        // capacity provider strategy when there is one, a launch type otherwise, never both.
        if (svc.getCapacityProviderStrategy() != null && !svc.getCapacityProviderStrategy().isEmpty()) {
            d.setCapacityProviderStrategy(svc.getCapacityProviderStrategy());
        } else {
            d.setLaunchType(svc.getLaunchType());
        }
        d.setPlatformVersion(resolvePlatformVersion(svc.getPlatformVersion()));
        d.setPlatformFamily(svc.getPlatformFamily());
        d.setNetworkConfiguration(svc.getNetworkConfiguration());
        d.setServiceConnectConfiguration(svc.getServiceConnectConfiguration());
        d.setServiceConnectResources(serviceConnectResourcesOf(svc));
        // The deployment's own start time, not the service's: a task-definition change mints a
        // new deployment id, so reporting service creation here would contradict it. Older
        // persisted services predate the field and fall back to the service creation time.
        Instant startedAt = svc.getLastDeploymentAt() != null
                ? svc.getLastDeploymentAt()
                : svc.getCreatedAt();
        d.setCreatedAt(startedAt);
        d.setUpdatedAt(startedAt);
        return List.of(d);
    }

    private ServiceDeployment failedDeploymentOf(EcsServiceModel svc) {
        String failedId = svc.getFailedDeploymentId();
        if (failedId == null) {
            return null;
        }
        String failedTaskSetId = failedId.substring(failedId.lastIndexOf('/') + 1);
        String suffix = "/" + failedTaskSetId;
        return serviceDeployments.values().stream()
                .filter(deployment -> svc.getServiceArn().equals(deployment.getServiceArn()))
                .filter(deployment -> deployment.getTargetServiceRevisionArn() != null
                        && deployment.getTargetServiceRevisionArn().endsWith(suffix))
                .findFirst()
                .map(EcsService::lockedCopyOf)
                .orElse(null);
    }

    /**
     * The service's event log, derived from its current state for the same reason
     * {@link #deploymentsFor} derives its deployments: Floci applies a change in place instead of
     * running a rollout, so there is no history to replay. A converged service reports the one
     * event tools actually poll for, "has reached a steady state"; one still converging reports
     * none.
     *
     * <p>The event id is derived from the deployment it belongs to rather than minted per call,
     * so a client that persists it does not see a new event on every describe.
     */
    public List<ServiceEvent> eventsFor(EcsServiceModel svc) {
        if (svc == null || !"ACTIVE".equals(svc.getStatus())
                || runningOnCurrentDeployment(svc) < svc.getDesiredCount()
                || hasProtectedStaleTask(svc)) {
            return List.of();
        }
        String deploymentId = deploymentId(svc);
        Instant at = svc.getLastDeploymentAt() != null ? svc.getLastDeploymentAt() : svc.getCreatedAt();
        return List.of(new ServiceEvent(
                UUID.nameUUIDFromBytes((deploymentId + ":steady-state").getBytes(StandardCharsets.UTF_8))
                        .toString(),
                at,
                "(service " + svc.getServiceName() + ") has reached a steady state."));
    }

    private static String newDeploymentId() {
        return "ecs-svc/" + UUID.randomUUID().toString().replace("-", "");
    }

    /**
     * A stable {@code ecs-svc/<id>} identifier derived from the service ARN and its task
     * definition. Deployments are derived per request, so a random id would differ on every
     * {@code DescribeServices} call and read as perpetual drift in clients that persist it.
     * Deriving it from persisted state keeps it identical across calls and across restarts,
     * while still rolling over when the task definition changes.
     */
    private String deploymentId(EcsServiceModel svc) {
        if (svc.getDeploymentId() != null) {
            return svc.getDeploymentId();
        }
        // Legacy fallback: services persisted before deploymentId was stored derive a stable
        // id from the service ARN and task definition, so it still rolls over on a task-def change.
        String seed = svc.getServiceArn() + ":" + svc.getTaskDefinition();
        long hash = 0xcbf29ce484222325L;
        for (int i = 0; i < seed.length(); i++) {
            hash = (hash ^ seed.charAt(i)) * 0x100000001b3L;
        }
        return "ecs-svc/" + Long.toUnsignedString(hash);
    }

    /**
     * How many of the service's RUNNING tasks belong to the deployment it is currently on.
     * Not {@code svc.getRunningCount()}, which also counts tasks still draining from the
     * previous deployment.
     */
    private long runningOnCurrentDeployment(EcsServiceModel svc) {
        EcsCluster cluster = resolveClusterByArn(svc.getClusterArn());
        if (cluster == null) {
            return 0;
        }
        String currentDeploymentId = deploymentId(svc);
        String taskDefinitionArn = resolvedTaskDefinitionArn(svc, serviceRegion(svc));
        return tasks.values().stream()
                .filter(t -> ownedBy(t, svc, cluster))
                .filter(t -> TaskStatus.RUNNING.name().equals(t.getLastStatus()))
                .filter(t -> !isStaleForDeployment(t, currentDeploymentId, taskDefinitionArn))
                .count();
    }

    private boolean hasProtectedStaleTask(EcsServiceModel svc) {
        EcsCluster cluster = resolveClusterByArn(svc.getClusterArn());
        if (cluster == null) {
            return false;
        }
        String currentDeploymentId = deploymentId(svc);
        String taskDefinitionArn = resolvedTaskDefinitionArn(svc, serviceRegion(svc));
        return tasks.values().stream()
                .filter(t -> ownedBy(t, svc, cluster))
                .filter(t -> TaskStatus.RUNNING.name().equals(t.getLastStatus()))
                .filter(t -> isStaleForDeployment(t, currentDeploymentId, taskDefinitionArn))
                .anyMatch(this::isProtectedTask);
    }

    /**
     * The bare identifier inside the service's {@code ecs-svc/<id>} deployment id: what AWS
     * calls the task set id, and what names the service revision that deployment targets.
     */
    private String taskSetId(EcsServiceModel svc) {
        return taskSetId(deploymentId(svc));
    }

    private static String taskSetId(String id) {
        int slash = id.indexOf('/');
        return slash < 0 ? id : id.substring(slash + 1);
    }

    /**
     * The task set id a service revision's ARN ends in, its last segment, whether it is under its service
     * ({@code service-revision/<cluster>/<service>/<id>}) or was minted before it was ({@code service-revision/<id>}).
     */
    private static String revisionTaskSetId(String revisionArn) {
        return revisionArn.substring(revisionArn.lastIndexOf('/') + 1);
    }

    /**
     * Records the deployment and the revision it targets. The revision is the snapshot of the
     * service's configuration, so it is copied out of the service rather than read back from it
     * later; the deployment links to it, which is how a caller gets from
     * {@code DescribeServiceDeployments} to what was actually deployed.
     *
     * <p>The revision ARN ends in the deployment's task set id, the {@code <id>} of
     * {@code ecs-svc/<id>}, as AWS's does. The Terraform AWS provider's
     * {@code wait_for_steady_state} finds the deployment to poll by looking for that id in each
     * deployment's {@code targetServiceRevisionArn}. Both ARNs are under the service's cluster and name, as AWS's
     * are and as IAM checks them: {@code service-revision/<cluster>/<service>/<id>}.
     */
    /**
     * The ARN of a deployment or a revision of the service, {@code <type>/<cluster>/<service>/<id>}, as AWS mints them
     * and as the Service Authorization Reference gives their formats.
     */
    private String underService(EcsServiceModel svc, String type, String id, String region) {
        String cluster = svc.getClusterArn().substring(svc.getClusterArn().lastIndexOf('/') + 1);
        return regionResolver.buildArn("ecs", region, type + "/" + cluster + "/" + svc.getServiceName() + "/" + id);
    }

    private void recordServiceDeployment(EcsServiceModel svc, String taskDefinition, String region) {
        svc.setFailedDeploymentId(null);
        String deploymentId = UUID.randomUUID().toString().replace("-", "");
        String deploymentArn = underService(svc, "service-deployment", deploymentId, region);
        String revisionArn = underService(svc, "service-revision", taskSetId(svc), region);
        Instant now = Instant.now();

        List<String> priorRevisions = serviceRevisions.values().stream()
                .filter(r -> svc.getServiceArn().equals(r.getServiceArn()))
                .sorted(Comparator.comparing(ServiceRevision::getCreatedAt,
                        Comparator.nullsLast(Comparator.naturalOrder())).reversed())
                .limit(1)
                .map(ServiceRevision::getServiceRevisionArn)
                .toList();

        ServiceDeployment deployment = newServiceDeployment(svc, taskDefinition, deploymentArn, revisionArn, now);
        deployment.setSourceServiceRevisionArns(priorRevisions);
        stopNonTerminalDeployments(svc.getServiceArn(), now,
                "Superseded by service deployment " + deploymentArn + ".");
        serviceDeployments.put(deploymentArn, deployment);

        ServiceRevision revision = newServiceRevision(svc, taskDefinition, revisionArn, now, region);
        serviceRevisions.put(revisionArn, revision);
    }

    private ServiceRevision newServiceRevision(EcsServiceModel svc, String taskDefinition,
                                               String revisionArn, Instant now, String region) {
        ServiceRevision revision = new ServiceRevision();
        revision.setServiceRevisionArn(revisionArn);
        revision.setServiceArn(svc.getServiceArn());
        revision.setClusterArn(svc.getClusterArn());
        revision.setTaskDefinition(taskDefinition);
        revision.setLaunchType(svc.getLaunchType());
        revision.setCapacityProviderStrategy(svc.getCapacityProviderStrategy());
        revision.setPlatformVersion(resolvePlatformVersion(svc.getPlatformVersion()));
        revision.setRequestedPlatformVersion(svc.getPlatformVersion());
        revision.setPlatformFamily(svc.getPlatformFamily());
        revision.setLoadBalancers(svc.getLoadBalancers());
        revision.setServiceRegistries(svc.getServiceRegistries());
        revision.setNetworkConfiguration(svc.getNetworkConfiguration());
        revision.setServiceConnectConfiguration(svc.getServiceConnectConfiguration());
        revision.setContainerImages(containerImagesOf(taskDefinition, region));
        revision.setCreatedAt(now);
        return revision;
    }

    private ServiceDeployment newServiceDeployment(EcsServiceModel svc, String taskDefinition,
                                                   String deploymentArn, String revisionArn, Instant now) {
        ServiceDeployment deployment = new ServiceDeployment();
        deployment.setServiceDeploymentArn(deploymentArn);
        deployment.setServiceArn(svc.getServiceArn());
        deployment.setClusterArn(svc.getClusterArn());
        deployment.setTaskDefinition(taskDefinition);
        deployment.setStatus(DEPLOYMENT_STATUS_IN_PROGRESS);
        deployment.setCreatedAt(now);
        deployment.setStartedAt(now);
        deployment.setUpdatedAt(now);
        deployment.setTargetServiceRevisionArn(revisionArn);
        refreshDeploymentAlarms(deployment, svc);
        return deployment;
    }

    /**
     * Marks the service's IN_PROGRESS deployments STOPPED, because a new deployment has
     * superseded them and they can no longer finish. Runs before the new deployment is added to
     * the map, so it never stops the current one.
     */
    private void stopNonTerminalDeployments(String serviceArn, Instant now, String reason) {
        // A service model restored from the store may have no ARN.
        if (serviceArn == null) {
            return;
        }
        for (ServiceDeployment prior : serviceDeployments.values()) {
            if (!serviceArn.equals(prior.getServiceArn())) {
                continue;
            }
            synchronized (prior) {
                if (DEPLOYMENT_STATUS_IN_PROGRESS.equals(prior.getStatus())
                        || DEPLOYMENT_STATUS_STOP_REQUESTED.equals(prior.getStatus())
                        || DEPLOYMENT_STATUS_ROLLBACK_IN_PROGRESS.equals(prior.getStatus())) {
                    prior.setStatus(DEPLOYMENT_STATUS_STOPPED);
                    prior.setStatusReason(reason);
                    prior.setFinishedAt(now);
                    prior.setStoppedAt(now);
                    prior.setUpdatedAt(now);
                }
            }
        }
    }

    /**
     * Marks the service's current deployment SUCCESSFUL once its own tasks are all running.
     * Only an IN_PROGRESS deployment moves, so a finished one never changes again.
     */
    private ServiceDeployment settleStatus(ServiceDeployment deployment) {
        EcsServiceModel svc = serviceByArn(deployment.getServiceArn());
        ServiceDeployment copy;
        boolean completedNow = false;
        synchronized (deployment) {
            if (svc != null && deployment.getTargetServiceRevisionArn() != null
                    && deployment.getTargetServiceRevisionArn().endsWith("/" + taskSetId(svc))
                    && DEPLOYMENT_STATUS_IN_PROGRESS.equals(deployment.getStatus())
                    && STATUS_ACTIVE.equals(svc.getStatus())
                    && runningOnCurrentDeployment(svc) >= svc.getDesiredCount()
                    && !hasProtectedStaleTask(svc)) {
                Instant now = Instant.now();
                deployment.setStatus(DEPLOYMENT_STATUS_SUCCESSFUL);
                if (deployment.getAlarmNames() != null) {
                    deployment.setAlarmStatus("MONITORING_COMPLETE");
                }
                deployment.setFinishedAt(now);
                deployment.setUpdatedAt(now);
                svc.setLastSettledDeploymentId(deploymentId(svc));
                ServiceRevision revision = serviceRevisions.get(deployment.getTargetServiceRevisionArn());
                if (revision != null) {
                    svc.setLastSuccessfulServiceRevision(revision);
                }
                completedNow = true;
            }
            copy = copyOf(deployment);
        }
        if (completedNow) {
            persistServiceModel(svc);
        }
        return copy;
    }

    private void persistServiceModel(EcsServiceModel svc) {
        EcsCluster cluster = resolveClusterByArn(svc.getClusterArn());
        if (cluster != null) {
            services.put(serviceKey(serviceRegion(svc), cluster.getClusterName(), svc.getServiceName()), svc);
        }
    }

    /** The live record of the deployment the service is on, or null if none was recorded. */
    private ServiceDeployment deploymentRecordOf(EcsServiceModel svc) {
        if (svc.getServiceArn() == null) {
            return null;
        }
        String suffix = "/" + taskSetId(svc);
        return serviceDeployments.values().stream()
                .filter(d -> svc.getServiceArn().equals(d.getServiceArn()))
                .filter(d -> d.getTargetServiceRevisionArn() != null
                        && d.getTargetServiceRevisionArn().endsWith(suffix))
                .findFirst().orElse(null);
    }

    /**
     * Counts a service task launch against the deployment's circuit breaker, and ends the
     * deployment once the failures reach the threshold. Returns whether it ended.
     */
    private boolean countLaunch(EcsServiceModel svc, ServiceDeployment deployment, EcsTask task) {
        if (deployment == null) {
            return false;
        }
        Map<String, Object> breaker = circuitBreakerOf(svc);
        synchronized (deployment) {
            if (TaskStatus.RUNNING.name().equals(task.getLastStatus())) {
                if (DEPLOYMENT_STATUS_ROLLBACK_IN_PROGRESS.equals(deployment.getStatus())) {
                    return false;
                }
                if (!DEPLOYMENT_STATUS_IN_PROGRESS.equals(deployment.getStatus())) {
                    return false;
                }
                if (flag(breaker.get("resetOnHealthyTask"), true)) {
                    deployment.setFailedTasks(0);
                }
                return false;
            }
            if (DEPLOYMENT_STATUS_ROLLBACK_IN_PROGRESS.equals(deployment.getStatus())) {
                if (TaskStatus.STOPPED.name().equals(task.getLastStatus())
                        && STOP_CODE_TASK_FAILED_TO_START.equals(task.getStopCode())) {
                    finishRollback(deployment, false,
                            "The previous service revision could not be started during rollback.");
                    return true;
                }
                return false;
            }
            if (!DEPLOYMENT_STATUS_IN_PROGRESS.equals(deployment.getStatus())) {
                return false;
            }
            // Only a task that failed to start counts, not one a user stopped during its pull.
            if (!TaskStatus.STOPPED.name().equals(task.getLastStatus())
                    || !STOP_CODE_TASK_FAILED_TO_START.equals(task.getStopCode())) {
                return false;
            }
            deployment.setFailedTasks(deployment.getFailedTasks() + 1);
            if (!flag(breaker.get("enable"), false)
                    || deployment.getFailedTasks() < circuitBreakerThreshold(breaker, svc.getDesiredCount())) {
                return false;
            }
        }
        return requestDeploymentFailure(svc, deployment, CIRCUIT_BREAKER_REASON,
                flag(breaker.get("rollback"), false));
    }

    private boolean requestDeploymentFailure(EcsServiceModel svc, ServiceDeployment deployment,
                                             String reason, boolean rollback) {
        synchronized (svc) {
            synchronized (deployment) {
                if (!DEPLOYMENT_STATUS_IN_PROGRESS.equals(deployment.getStatus())
                        || !deployment.getTargetServiceRevisionArn().endsWith("/" + taskSetId(svc))) {
                    return false;
                }
                String failedId = deploymentId(svc);
                Instant now = Instant.now();
                deployment.setStatus(rollback ? DEPLOYMENT_STATUS_ROLLBACK_IN_PROGRESS
                        : DEPLOYMENT_STATUS_STOP_REQUESTED);
                deployment.setStatusReason(reason);
                deployment.setUpdatedAt(now);
                svc.setFailedDeploymentId(failedId);
                if (eventPublisher != null) {
                    eventPublisher.emitDeploymentStateChange(svc, "SERVICE_DEPLOYMENT_FAILED", reason,
                            serviceRegion(svc));
                }
                if (rollback) {
                    ServiceRevision target = previousSuccessfulRevision(svc, deployment);
                    if (target != null) {
                        deployment.setRollbackTargetServiceRevisionArn(target.getServiceRevisionArn());
                        deployment.setRollbackStartedAt(now);
                        deployment.setRollbackReason(reason);
                        restoreServiceRevision(svc, target);
                        String targetId = deploymentId(svc);
                        inProgressEmitted.add(targetId);
                        if (eventPublisher != null) {
                            eventPublisher.emitDeploymentStateChange(svc, "SERVICE_DEPLOYMENT_IN_PROGRESS",
                                    "ECS deployment " + failedId + " is rolling back to deployment "
                                            + targetId + ".", serviceRegion(svc));
                        }
                    }
                }
            }
            persistServiceModel(svc);
            return true;
        }
    }

    private ServiceRevision previousSuccessfulRevision(EcsServiceModel svc, ServiceDeployment failedDeployment) {
        ServiceDeployment successful = latestServiceDeployment(svc.getServiceArn(), candidate ->
                candidate != failedDeployment && DEPLOYMENT_STATUS_SUCCESSFUL.equals(candidate.getStatus()));
        ServiceRevision previous = successful == null ? null
                : serviceRevisions.get(successful.getTargetServiceRevisionArn());
        if (previous != null) {
            return previous;
        }
        ServiceRevision retained = svc.getLastSuccessfulServiceRevision();
        return retained != null && svc.getServiceArn().equals(retained.getServiceArn())
                && !Objects.equals(failedDeployment.getTargetServiceRevisionArn(),
                retained.getServiceRevisionArn()) ? retained : null;
    }

    private void restoreServiceRevision(EcsServiceModel svc, ServiceRevision revision) {
        List<Map<String, Object>> registriesBefore = svc.getServiceRegistries();
        List<ServiceConnectServiceResource> endpointsBefore = serviceConnectResourcesOf(svc);
        Map<String, Object> serviceConnectBefore = svc.getServiceConnectConfiguration();
        String revisionArn = revision.getServiceRevisionArn();
        String taskSetId = revisionTaskSetId(revisionArn);
        svc.setTaskDefinition(revision.getTaskDefinition());
        svc.setLaunchType(revision.getLaunchType());
        svc.setCapacityProviderStrategy(revision.getCapacityProviderStrategy());
        svc.setPlatformVersion(revision.getRequestedPlatformVersion() != null
                ? revision.getRequestedPlatformVersion() : revision.getPlatformVersion());
        svc.setPlatformFamily(revision.getPlatformFamily());
        svc.setLoadBalancers(revision.getLoadBalancers());
        svc.setServiceRegistries(revision.getServiceRegistries());
        svc.setNetworkConfiguration(revision.getNetworkConfiguration());
        String region = serviceRegion(svc);
        Map<String, Object> serviceConnectConfiguration = revision.getServiceConnectConfiguration();
        String namespaceArn = serviceConnectNamespaceArn(serviceConnectConfiguration,
                resolveClusterByArn(svc.getClusterArn()), region);
        // The restored configuration is checked against the service as it stands, with the failed deployment's
        // client aliases, and only then stored: a pair another service took meanwhile isn't the service's own.
        // Stored together once checked, so a request checking its own aliases meanwhile reads the service either as
        // it was or as restored.
        List<ServiceConnectServiceResource> serviceConnectResources = serviceConnectResourcesOf(svc);
        if (!STATUS_INACTIVE.equals(svc.getStatus())) {
            try {
                serviceConnectResources = syncServiceConnectResources(svc.getServiceArn(),
                        serviceConnectConfiguration, namespaceArn, serviceConnectResourcesOf(svc), region,
                        "InvalidParameterException");
            } catch (AwsException e) {
                // A rollback cannot be refused: when a discovery name or a client alias was taken meanwhile, the
                // service goes back without endpoints rather than keep the failed deployment's.
                LOG.warnv("Service {0} rolled back without its Service Connect endpoints: {1}",
                        svc.getServiceArn(), e.getMessage());
                serviceConnectResources = syncServiceConnectResources(svc.getServiceArn(), null, null,
                        serviceConnectResourcesOf(svc), region, "InvalidParameterException");
            }
        }
        EcsServiceDiscoveryRegistrar.storeServiceConnect(svc, serviceConnectConfiguration, namespaceArn,
                serviceConnectResources);
        releaseClientAliases(svc.getServiceArn());
        if (!STATUS_INACTIVE.equals(svc.getStatus())) {
            // The restored deployment's tasks keep running: changed registries or endpoints get their instances back.
            // The failed deployment's are on their way out and are not registered in what the rollback restores.
            if (!Objects.equals(registriesBefore, svc.getServiceRegistries())
                    || !Objects.equals(endpointsBefore, serviceConnectResourcesOf(svc))
                    || !Objects.equals(serviceConnectBefore, svc.getServiceConnectConfiguration())) {
                String restoredDeploymentId = "ecs-svc/" + taskSetId;
                reconcileServiceDiscoveryRegistries(svc, resolveClusterByArn(svc.getClusterArn()), region,
                        task -> restoredDeploymentId.equals(task.getDeploymentId()));
            }
        }
        svc.setDeploymentId("ecs-svc/" + taskSetId);
        svc.setLastDeploymentAt(revision.getCreatedAt());
        svc.setLastCompletedDeploymentId(null);
    }

    private boolean progressPendingDeploymentFailure(String key, EcsServiceModel svc) {
        ServiceDeployment pending = latestServiceDeployment(svc.getServiceArn(), deployment ->
                DEPLOYMENT_STATUS_STOP_REQUESTED.equals(deployment.getStatus())
                        || DEPLOYMENT_STATUS_ROLLBACK_IN_PROGRESS.equals(deployment.getStatus()));
        if (pending == null) {
            return false;
        }
        if (DEPLOYMENT_STATUS_STOP_REQUESTED.equals(pending.getStatus())) {
            Instant now = Instant.now();
            synchronized (pending) {
                if (DEPLOYMENT_STATUS_STOP_REQUESTED.equals(pending.getStatus())) {
                    pending.setStatus(DEPLOYMENT_STATUS_STOPPED);
                    pending.setFinishedAt(now);
                    pending.setStoppedAt(now);
                    pending.setUpdatedAt(now);
                }
            }
            services.put(key, svc);
            return true;
        }
        if (pending.getRollbackTargetServiceRevisionArn() == null) {
            finishRollback(pending, false,
                    "Rollback failed because no successful service revision is available to restore.");
            services.put(key, svc);
            return true;
        }
        if (runningOnCurrentDeployment(svc) >= svc.getDesiredCount()
                && !hasRunningTasksFromFailedDeployment(svc, pending)) {
            finishRollback(pending, true, null);
            services.put(key, svc);
        }
        return false;
    }

    private boolean hasRunningTasksFromFailedDeployment(EcsServiceModel svc, ServiceDeployment deployment) {
        String targetRevisionArn = deployment.getTargetServiceRevisionArn();
        if (targetRevisionArn == null) {
            return false;
        }
        String failedTaskSetId = revisionTaskSetId(targetRevisionArn);
        String failedDeploymentId = "ecs-svc/" + failedTaskSetId;
        EcsCluster cluster = resolveClusterByArn(svc.getClusterArn());
        if (cluster == null) {
            return false;
        }
        return tasks.values().stream()
                .filter(task -> ownedBy(task, svc, cluster))
                .filter(task -> !TaskStatus.STOPPED.name().equals(task.getLastStatus()))
                .anyMatch(task -> failedDeploymentId.equals(task.getDeploymentId())
                        || (task.getDeploymentId() == null
                        && Objects.equals(deployment.getTaskDefinition(), task.getTaskDefinitionArn())));
    }

    private void finishRollback(ServiceDeployment deployment, boolean successful, String detail) {
        synchronized (deployment) {
            if (!DEPLOYMENT_STATUS_ROLLBACK_IN_PROGRESS.equals(deployment.getStatus())) {
                return;
            }
            Instant now = Instant.now();
            deployment.setStatus(successful ? DEPLOYMENT_STATUS_ROLLBACK_SUCCESSFUL
                    : DEPLOYMENT_STATUS_ROLLBACK_FAILED);
            if (detail != null) {
                deployment.setStatusReason(deployment.getStatusReason() + " " + detail);
            }
            deployment.setFinishedAt(now);
            deployment.setUpdatedAt(now);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> circuitBreakerOf(EcsServiceModel svc) {
        Map<String, Object> config = svc.getDeploymentConfiguration();
        Object breaker = config == null ? null : config.get("deploymentCircuitBreaker");
        return breaker instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    /**
     * The failure count that trips the circuit breaker. BOUNDED_PERCENT (the default, at 50) is
     * the percentage of the desired count rounded up and clamped to 3..200, UNBOUNDED_PERCENT the
     * same without the clamp, and COUNT the value itself.
     */
    private static int circuitBreakerThreshold(Map<String, Object> breaker, int desiredCount) {
        Object raw = breaker.get("thresholdConfiguration");
        Map<?, ?> threshold = raw instanceof Map<?, ?> map ? map : Map.of();
        String type = threshold.get("type") != null ? threshold.get("type").toString() : "BOUNDED_PERCENT";
        int value = threshold.get("value") instanceof Number n ? n.intValue() : 50;
        if ("COUNT".equals(type)) {
            return value;
        }
        int percent = (value * desiredCount + 99) / 100;
        return "UNBOUNDED_PERCENT".equals(type) ? percent : Math.min(200, Math.max(3, percent));
    }

    private static boolean flag(Object value, boolean fallback) {
        return value == null ? fallback : Boolean.parseBoolean(value.toString());
    }

    /** {@link #copyOf} under the deployment's lock, or null for no deployment. */
    private static ServiceDeployment lockedCopyOf(ServiceDeployment deployment) {
        if (deployment == null) {
            return null;
        }
        synchronized (deployment) {
            return copyOf(deployment);
        }
    }

    /**
     * A copy taken under the deployment's lock, so a response never sees a half-applied
     * transition.
     */
    private static ServiceDeployment copyOf(ServiceDeployment source) {
        ServiceDeployment copy = new ServiceDeployment();
        copy.setServiceDeploymentArn(source.getServiceDeploymentArn());
        copy.setServiceArn(source.getServiceArn());
        copy.setClusterArn(source.getClusterArn());
        copy.setTaskDefinition(source.getTaskDefinition());
        copy.setStatus(source.getStatus());
        copy.setCreatedAt(source.getCreatedAt());
        copy.setStartedAt(source.getStartedAt());
        copy.setFinishedAt(source.getFinishedAt());
        copy.setStoppedAt(source.getStoppedAt());
        copy.setStatusReason(source.getStatusReason());
        copy.setUpdatedAt(source.getUpdatedAt());
        copy.setTargetServiceRevisionArn(source.getTargetServiceRevisionArn());
        copy.setSourceServiceRevisionArns(source.getSourceServiceRevisionArns());
        copy.setRollbackTargetServiceRevisionArn(source.getRollbackTargetServiceRevisionArn());
        copy.setRollbackStartedAt(source.getRollbackStartedAt());
        copy.setRollbackReason(source.getRollbackReason());
        copy.setAlarmNames(source.getAlarmNames());
        copy.setTriggeredAlarmNames(source.getTriggeredAlarmNames());
        copy.setAlarmStatus(source.getAlarmStatus());
        copy.setFailedTasks(source.getFailedTasks());
        return copy;
    }

    /** The images the revision's task definition pins, one entry per container definition. */
    private List<ContainerImage> containerImagesOf(String taskDefinitionRef, String region) {
        TaskDefinition taskDef;
        try {
            taskDef = resolveTaskDefinitionOrThrow(taskDefinitionRef, region);
        } catch (AwsException expected) {
            // The revision records what it can. A service can outlive the revision it was created
            // on, and a snapshot with no images is better than failing the whole call.
            LOG.debugv("No task definition for service revision images: {0}", taskDefinitionRef);
            return List.of();
        }
        if (taskDef.getContainerDefinitions() == null) {
            return List.of();
        }
        return taskDef.getContainerDefinitions().stream()
                .map(def -> new ContainerImage(def.getName(), def.getImage(), null))
                .toList();
    }

    /** The counts a service revision summary reports, which track the service they belong to. */
    public EcsServiceModel serviceByArn(String serviceArn) {
        if (serviceArn == null) {
            return null;
        }
        return services.values().stream()
                .filter(s -> serviceArn.equals(s.getServiceArn()))
                .findFirst().orElse(null);
    }

    public ServiceRevision serviceRevisionByArn(String revisionArn) {
        return revisionArn == null ? null : serviceRevisions.get(revisionArn);
    }

    /** The service's most recent deployment, which is the one {@code Service} points at. */
    public ServiceDeployment currentServiceDeployment(EcsServiceModel svc) {
        if (svc == null) {
            return null;
        }
        return serviceDeployments.values().stream()
                .filter(d -> svc.getServiceArn().equals(d.getServiceArn()))
                .max(Comparator.comparing(ServiceDeployment::getCreatedAt,
                        Comparator.nullsFirst(Comparator.naturalOrder())))
                .map(this::settleStatus)
                .orElse(null);
    }

    // ── Stub operations ────────────────────────────────────────────────────────

    public String submitTaskStateChange() {
        return "ACK_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }

    public String submitContainerStateChange() {
        return "ACK_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }

    public String submitAttachmentStateChanges() {
        return "ACK_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    // ── Service Reconciliation ────────────────────────────────────────────────

    void reconcile() {
        reconciliationPassLock.lock();
        try {
            if (reconciler.isShutdown()) {
                return;
            }
            try {
                if (dockerMode) {
                    containerManager.retryTrustSeedCleanup();
                }
                retryPreviousRunTaskVolumes();
            } catch (Exception e) {
                LOG.warnv(e, "ECS previous-run task volume cleanup failed: {0}", e.getMessage());
            }
            try {
                reconcileTasks();
            } catch (Exception e) {
                LOG.warnv(e, "ECS task reconciliation tick failed: {0}", e.getMessage());
            }
            for (String accountId : reconcilableAccountIds()) {
                RequestScopes.runAs(accountId, () -> {
                    try {
                        reconcileServices();
                    } catch (Exception e) {
                        LOG.warnv(e, "ECS service reconciliation tick failed for account {0}: {1}",
                                accountId, e.getMessage());
                    }
                });
            }
        } finally {
            reconciliationPassLock.unlock();
        }
    }

    private void retryPreviousRunTaskVolumes() {
        if (sweepLeftoverContainers && leftoverContainersRemoved && !leftoverTaskVolumesRemoved) {
            leftoverTaskVolumesRemoved = containerManager.removeLeftoverTaskVolumes();
        }
    }

    /**
     * Whether a task may start: true once the containers a previous run left behind are gone,
     * retrying the sweep otherwise. It runs before every task launch, RunTask and StartTask
     * included, and the service scheduler asks it before planning one, so a service it blocks
     * creates no failed task on every tick. Nothing retries it while no task is due, so an
     * unreachable Docker daemon costs nothing then, and a blocked launch is reported once.
     */
    private boolean leftoverContainersCleared() {
        if (leftoverContainersRemoved) {
            return true;
        }
        leftoverContainersRemoved = containerManager.removeLeftoverContainers();
        if (leftoverContainersRemoved) {
            LOG.info("The containers a previous ECS run left behind are gone; starting service tasks");
        } else {
            LOG.log(leftoverContainersBlockReported ? Logger.Level.DEBUG : Logger.Level.WARN,
                    "Not starting ECS tasks while a previous run's containers remain;"
                            + " retrying before each task launch");
            leftoverContainersBlockReported = true;
        }
        return leftoverContainersRemoved;
    }

    private Set<String> reconcilableAccountIds() {
        Set<String> accountIds = new LinkedHashSet<>();
        accountIds.add(regionResolver.getAccountId());
        if (servicesStore != null) {
            try {
                for (AccountAwareStorageBackend.AccountEntry<EcsServiceModel> entry
                        : servicesStore.scanAllAccountEntries(key -> true)) {
                    accountIds.add(entry.accountId());
                }
            } catch (Exception e) {
                LOG.warnv(e, "Could not enumerate ECS service accounts: {0}", e.getMessage());
            }
        }
        return accountIds;
    }

    private void reconcileTasks() {
        for (String taskArn : taskHandles.keySet()) {
            RequestScopes.runAs(taskAccountId(taskArn), () -> {
                try {
                    reconcileTask(taskArn);
                } catch (Exception e) {
                    LOG.debugv("Error reconciling ECS task {0}: {1}", taskArn, e.getMessage());
                }
            });
        }
    }

    private String taskAccountId(String taskArn) {
        try {
            String accountId = AwsArnUtils.parse(taskArn).accountId();
            if (accountId != null && !accountId.isBlank()) {
                return accountId;
            }
        } catch (IllegalArgumentException e) {
            LOG.warnv("Could not parse an account from ECS task ARN {0}, reconciling it in the default account: {1}",
                    taskArn, e.getMessage());
        }
        return regionResolver.getAccountId();
    }

    private void reconcileTask(String taskArn) {
        if (shutdownCleanupTasks.contains(taskArn)) {
            reconcileStoppedTask(taskArn);
            return;
        }
        EcsTask task = tasks.get(taskArn);
        if (task == null) {
            reconcileStoppedTask(taskArn);
            return;
        }
        synchronized (task) {
            reconcileTaskLocked(taskArn, task);
        }
    }

    private void reconcileTaskLocked(String taskArn, EcsTask task) {
        if (TaskStatus.STOPPING.name().equals(task.getLastStatus())
                || TaskStatus.DEACTIVATING.name().equals(task.getLastStatus())) {
            // Never stopTask(...), which waits for a stop already running: that stop lands under
            // this task's monitor, held here.
            stopTaskLocked(task, task.getStoppedReason(), task.getStopCode(), taskRegion(task), true);
            return;
        }

        if (TaskStatus.STOPPED.name().equals(task.getLastStatus())) {
            reconcileStoppedTask(taskArn);
            return;
        }

        if (!TaskStatus.RUNNING.name().equals(task.getLastStatus())) {
            return;
        }

        EcsTaskHandle handle = taskHandles.get(taskArn);
        if (handle == null) {
            return;
        }

        updateHealth(task, handle);

        // Keep inspecting after a live container: an exited essential sibling stops the task.
        Map<String, Integer> exitCodes = new LinkedHashMap<>();
        Map<String, Instant> finishedAt = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : handle.getContainerIds().entrySet()) {
            String name = entry.getKey();
            Integer code = handle.getRecordedExitCode(name);
            if (code == null) {
                code = containerManager.getExitCodeIfStopped(entry.getValue());
            }
            if (code == null) {
                continue;
            }
            handle.recordExitCode(name, code);
            exitCodes.put(name, code);
            Instant finished = handle.getFinishedAt().get(name);
            if (finished == null) {
                finished = containerManager.getFinishedAtIfStopped(entry.getValue());
                handle.recordFinishedAt(name, finished);
            }
            if (finished != null) {
                finishedAt.put(name, finished);
            }
        }

        boolean containersChanged = updateStoppedContainers(task, exitCodes, finishedAt);
        if (exitCodes.size() != handle.getContainerIds().size()) {
            if (exitCodes.isEmpty()) {
                return;
            }
            String region = taskRegion(task);
            TaskDefinition definition = findTaskDefinition(task.getTaskDefinitionArn(), region);
            boolean essentialExited = definition != null && definition.getContainerDefinitions().stream()
                    .anyMatch(container -> container.isEssential() && exitCodes.containsKey(container.getName()));
            if (essentialExited) {
                stopTaskLocked(task, "Essential container in task exited", STOP_CODE_ESSENTIAL_CONTAINER_EXITED,
                        region, true);
            } else if (containersChanged) {
                task.bumpVersion();
                if (eventPublisher != null) {
                    eventPublisher.emitTaskStateChange(task, region);
                }
            }
            return;
        }

        // All containers have exited. Atomically claim the handle to avoid
        // racing with an explicit stopTask() call.
        EcsTaskHandle claimed = taskHandles.remove(taskArn);
        if (claimed == null) {
            return;
        }

        // Close log streams and remove the stopped Docker containers without re-inspecting.
        containerManager.cleanupStoppedTask(claimed);
        retainPendingCleanupHandle(taskArn, claimed);

        task.setLastStatus(TaskStatus.STOPPED.name());
        task.setDesiredStatus(TaskStatus.STOPPED.name());
        task.setStoppingAt(Instant.now());
        task.setStoppedAt(Instant.now());
        task.setExecutionStoppedAt(Instant.now());
        task.setStoppedReason("Essential container in task exited");
        task.setStopCode(STOP_CODE_ESSENTIAL_CONTAINER_EXITED);
        task.bumpVersion();

        EcsCluster cluster = resolveClusterByArn(task.getClusterArn());
        if (cluster != null) {
            adjustRunningTasksCount(cluster, -1);
        }

        LOG.infov("ECS task {0} reconciled to STOPPED (all containers exited)", taskArn);
        String region = taskRegion(task);
        deregisterTaskFromServiceDiscovery(task, region);
        // The containers are gone, so the task does not wait for its targets to drain: they are deregistered now.
        deregisterTaskFromLoadBalancers(task, region);
        containerManager.releaseTaskNetwork(task, region);
        lbRegistrar.releaseInstancePorts(taskArn);
        if (eventPublisher != null) {
            eventPublisher.emitTaskLadder(task, TaskStatus.RUNNING, TaskStatus.STOPPED, region);
        }
    }

    /** Updates observed container exits even when another container keeps the task running. */
    private boolean updateStoppedContainers(EcsTask task, Map<String, Integer> exitCodes,
                                            Map<String, Instant> finishedAt) {
        boolean changed = false;
        if (task.getContainers() == null) {
            return false;
        }
        for (Container container : task.getContainers()) {
            Integer code = exitCodes.get(container.getName());
            if (code == null) {
                continue;
            }
            Instant finished = finishedAt.get(container.getName());
            changed |= !TaskStatus.STOPPED.name().equals(container.getLastStatus())
                    || !Objects.equals(code, container.getExitCode())
                    || (finished != null && !finished.equals(container.getFinishedAt()));
            container.setLastStatus(TaskStatus.STOPPED.name());
            container.setExitCode(code);
            if (finished != null) {
                container.setFinishedAt(finished);
            }
        }
        return changed;
    }

    /**
     * Refreshes a running task's health from its containers' health checks. The task is HEALTHY
     * only when every container that has a health check reports healthy, UNHEALTHY as soon as one
     * does not, and UNKNOWN when nothing is being probed, which is how ECS aggregates it.
     */
    private void updateHealth(EcsTask task, EcsTaskHandle handle) {
        if (task.getContainers() == null || task.getContainers().isEmpty()) {
            return;
        }
        boolean anyUnhealthy = false;
        boolean anyHealthy = false;
        for (Container container : task.getContainers()) {
            String dockerId = handle.getContainerIds().get(container.getName());
            if (dockerId == null) {
                continue;
            }
            String health = containerManager.ecsHealthStatus(dockerId);
            container.setHealthStatus(health);
            anyUnhealthy |= HEALTH_STATUS_UNHEALTHY.equals(health);
            anyHealthy |= HEALTH_STATUS_HEALTHY.equals(health);
        }
        String aggregate = anyUnhealthy ? HEALTH_STATUS_UNHEALTHY
                : anyHealthy ? HEALTH_STATUS_HEALTHY : HEALTH_STATUS_UNKNOWN;
        if (!aggregate.equals(task.getHealthStatus())) {
            task.setHealthStatus(aggregate);
            task.bumpVersion();
        }
    }

    /** The region a service lives in, read off its ARN, falling back to the default region. */
    private String serviceRegion(EcsServiceModel svc) {
        if (svc.getServiceArn() != null) {
            try {
                String region = AwsArnUtils.parse(svc.getServiceArn()).region();
                if (region != null && !region.isBlank()) {
                    return region;
                }
            } catch (Exception e) {
                LOG.debugv("Could not parse region from service ARN {0}", svc.getServiceArn());
            }
        }
        return regionResolver.getDefaultRegion();
    }

    /** The region a task lives in, read off its ARN, falling back to the default region. */
    private String taskRegion(EcsTask task) {
        if (task.getTaskArn() != null) {
            try {
                String region = AwsArnUtils.parse(task.getTaskArn()).region();
                if (region != null && !region.isBlank()) {
                    return region;
                }
            } catch (Exception e) {
                LOG.warnv(e, "Could not parse region from task ARN {0}, falling back to default region",
                        task.getTaskArn());
            }
        }
        return regionResolver != null ? regionResolver.getDefaultRegion() : "us-east-1"; // partition-literal: reached only when constructed without a resolver (test constructors)
    }

    private void reconcileStoppedTask(String taskArn) {
        EcsTaskHandle claimed = taskHandles.remove(taskArn);
        if (claimed == null) {
            return;
        }

        try {
            containerManager.stopTaskAndCollectExitCodes(claimed);
            EcsTask task = tasks.get(taskArn);
            if (task != null) {
                containerManager.releaseTaskNetwork(task, taskRegion(task));
            }
        } finally {
            // A task can be reported STOPPED even if Docker rejected both teardown attempts.
            // Keep pending log readers and task volumes for later cleanup attempts.
            retainPendingCleanupHandle(taskArn, claimed);
        }
    }

    private void retainPendingCleanupHandle(String taskArn, EcsTaskHandle handle) {
        if (handle != null && (handle.hasOpenLogStreams() || handle.hasTaskVolumes()
                || !handle.allContainersRemoved() || handle.isNamespaceHelperPending())) {
            taskHandles.put(taskArn, handle);
        } else {
            shutdownCleanupTasks.remove(taskArn);
        }
    }

    private EcsTaskHandle recoverTaskHandle(EcsTask task, String region) {
        if (task.getContainers() == null || task.getContainers().isEmpty()) {
            return null;
        }
        Map<String, String> containerIds = new LinkedHashMap<>();
        for (Container container : task.getContainers()) {
            String dockerId = container.getDockerId() != null
                    ? container.getDockerId() : container.getRuntimeId();
            if (dockerId == null) {
                return null;
            }
            containerIds.put(container.getName(), dockerId);
        }
        Map<String, Integer> stopTimeouts = new LinkedHashMap<>();
        Set<String> taskVolumeNames = Set.of();
        try {
            TaskDefinition definition = resolveTaskDefinitionOrThrow(task.getTaskDefinitionArn(), region);
            taskVolumeNames = containerManager.taskVolumeNames(task, definition);
            for (ContainerDefinition container : definition.getContainerDefinitions()) {
                if (container.getStopTimeout() != null) {
                    stopTimeouts.put(container.getName(), container.getStopTimeout());
                }
            }
        } catch (AwsException e) {
            LOG.warnv(e, "Could not load task definition for {0}; using the default container stop timeout",
                    task.getTaskArn());
        }
        EcsTaskHandle recovered = new EcsTaskHandle(task.getTaskArn(), containerIds, Map.of(),
                null, task.getNetworkInterfaceId(), region, stopTimeouts, taskVolumeNames);
        // A bridge task with aliases ran its Service Connect proxy in a helper of its own, which goes with it.
        recovered.recordServiceConnectHelper(task.getNetworkInterfaceId() == null
                && task.getServiceConnectAliases() != null && !task.getServiceConnectAliases().isEmpty());
        EcsTaskHandle existing = taskHandles.putIfAbsent(task.getTaskArn(), recovered);
        return existing != null ? existing : recovered;
    }

    /**
     * DAEMON scheduling: exactly one task on each ACTIVE container instance of the cluster,
     * none anywhere else. {@code desiredCount} is derived from the instance count, as AWS
     * reports it; {@code runningCount} counts only tasks that are actually RUNNING.
     * Placement constraints are not evaluated.
     */
    private void reconcileDaemonService(String key, EcsServiceModel svc, String clusterName, String region) {
        EcsCluster cluster = resolveClusterOrDefault(clusterName, region);
        String prefix = containerInstanceKey(cluster.getClusterArn(), "");
        List<ContainerInstance> activeInstances = containerInstances.entrySet().stream()
                .filter(e -> e.getKey().startsWith(prefix))
                .map(Map.Entry::getValue)
                .filter(ci -> "ACTIVE".equals(ci.getStatus()))
                .toList();
        Set<String> activeArns = activeInstances.stream()
                .map(ContainerInstance::getContainerInstanceArn)
                .collect(Collectors.toSet());

        String currentDeploymentId = deploymentId(svc);
        String currentTaskDefinitionArn = pinnedTaskDefinitionArn(svc, key, region);

        // Every task that still occupies its instance: RUNNING, PENDING (Docker start in
        // flight) and STOPPING (teardown in flight, possibly stranded). Only STOPPED frees the
        // slot — otherwise a stranded STOPPING task would get a duplicate next to it.
        // RUNNING tasks are preferred as the instance's daemon when there are several, and
        // among those the ones on the current deployment.
        List<EcsTask> liveTasks = tasks.values().stream()
                .filter(t -> ownedBy(t, svc, cluster))
                .filter(t -> !TaskStatus.STOPPED.name().equals(t.getLastStatus()))
                .sorted(Comparator.<EcsTask>comparingInt(t -> daemonTaskRank(t.getLastStatus()))
                        .thenComparing(t -> isStaleForDeployment(t, currentDeploymentId,
                                currentTaskDefinitionArn) ? 1 : 0))
                .toList();

        Set<String> covered = new HashSet<>();
        int running = 0;
        for (EcsTask t : liveTasks) {
            String instanceArn = t.getContainerInstanceArn();
            boolean keep = instanceArn != null && activeArns.contains(instanceArn) && covered.add(instanceArn);
            if (keep && isStaleForDeployment(t, currentDeploymentId, currentTaskDefinitionArn)) {
                // maximumPercent is 100 for DAEMON: the replacement starts once this is STOPPED.
                if (!TaskStatus.STOPPING.name().equals(t.getLastStatus())) {
                    try {
                        stopServiceTaskIfUnprotected(t, "Service deployment replaced task definition "
                                + t.getTaskDefinitionArn(), region);
                    } catch (Exception e) {
                        LOG.warnv("Service reconciler failed to stop daemon task {0}: {1}",
                                t.getTaskArn(), e.getMessage());
                    }
                }
                if (TaskStatus.STOPPED.name().equals(t.getLastStatus())) {
                    covered.remove(instanceArn);
                } else if (TaskStatus.RUNNING.name().equals(t.getLastStatus())) {
                    running++;
                }
                continue;
            }
            if (keep) {
                if (TaskStatus.RUNNING.name().equals(t.getLastStatus())) {
                    running++;
                }
                continue;
            }
            if (TaskStatus.STOPPING.name().equals(t.getLastStatus())) {
                continue; // teardown already in flight
            }
            try {
                stopServiceTask(t, instanceArn == null || !activeArns.contains(instanceArn)
                        ? "Daemon task's container instance is no longer active"
                        : "Daemon service already has a task on this container instance", region);
            } catch (Exception e) {
                LOG.warnv("Service reconciler failed to stop daemon task {0}: {1}", t.getTaskArn(), e.getMessage());
            }
        }
        for (ContainerInstance ci : activeInstances) {
            if (covered.contains(ci.getContainerInstanceArn())) {
                continue;
            }
            if (!leftoverContainersCleared()) {
                break;
            }
            try {
                EcsTask launched = launchServiceTask(cluster, svc, new Placement(LaunchType.EC2, null),
                        ci.getContainerInstanceArn(), region);
                // A Docker start failure comes back already STOPPED: the slot stays uncovered and
                // the next tick retries, and it must not count towards runningCount.
                if (!TaskStatus.STOPPED.name().equals(launched.getLastStatus())) {
                    covered.add(ci.getContainerInstanceArn());
                    if (TaskStatus.RUNNING.name().equals(launched.getLastStatus())) {
                        running++;
                    }
                    LOG.infov("Service reconciler started daemon task {0} for service {1} on {2}",
                            launched.getTaskArn(), svc.getServiceName(), ci.getContainerInstanceArn());
                }
            } catch (Exception e) {
                LOG.warnv("Service reconciler failed to start daemon task for {0}: {1}",
                        svc.getServiceName(), e.getMessage());
            }
        }
        svc.setDesiredCount(activeInstances.size());
        svc.setRunningCount(running);
        services.put(key, svc);
    }

    private static int daemonTaskRank(String lastStatus) {
        if (TaskStatus.RUNNING.name().equals(lastStatus)) {
            return 0;
        }
        if (TaskStatus.PENDING.name().equals(lastStatus)) {
            return 1;
        }
        return 2;
    }

    /**
     * The service's task definition as an ARN. Services created before the ARN was pinned at
     * create/update time may still hold a raw {@code family} / {@code family:revision}
     * reference; resolve it once and store the ARN so the comparison with
     * {@link EcsTask#getTaskDefinitionArn()} is exact. A dangling reference is left as-is and
     * simply matches nothing, which is the pre-existing behaviour for an unresolvable service.
     */
    private String pinnedTaskDefinitionArn(EcsServiceModel svc, String key, String region) {
        String ref = svc.getTaskDefinition();
        String arn = resolvedTaskDefinitionArn(svc, region);
        if (arn != null && !arn.equals(ref)) {
            svc.setTaskDefinition(arn);
            services.put(key, svc);
        }
        return arn;
    }

    /**
     * The service's task definition as an ARN, resolving a {@code family} or
     * {@code family:revision} reference without storing the result.
     *
     * <p>Shared with {@link #pinnedTaskDefinitionArn} so that the read path and the reconciler
     * decide staleness the same way.
     */
    private String resolvedTaskDefinitionArn(EcsServiceModel svc, String region) {
        String ref = svc.getTaskDefinition();
        if (ref == null || AwsArnUtils.looksLikeArn(ref)) {
            return ref;
        }
        try {
            return resolveTaskDefinitionOrThrow(ref, region).getTaskDefinitionArn();
        } catch (AwsException e) {
            return ref;
        }
    }

    void reconcileServices() {
        reconciliationPassLock.lock();
        try {
            if (reconciler.isShutdown()) {
                return;
            }
            for (Map.Entry<String, EcsServiceModel> entry : services.entrySet()) {
                try {
                    reconcileService(entry.getKey(), entry.getValue());
                } catch (Exception e) {
                    LOG.debugv("Error reconciling ECS service {0}: {1}", entry.getKey(), e.getMessage());
                }
                try {
                    publishContainerInsights(entry.getKey(), entry.getValue());
                } catch (Exception e) {
                    LOG.warnv(e, "Could not publish Container Insights task counts for ECS service {0}", entry.getKey());
                }
            }
        } finally {
            reconciliationPassLock.unlock();
        }
    }

    /**
     * Container Insights task counts for a service on a cluster whose own {@code containerInsights}
     * setting is enabled or enhanced, one sample per minute, counted from the service's tasks once
     * the tick has started and stopped them. As in AWS, nothing is published while the service has
     * no RUNNING task, so an alarm sees missing data rather than a zero.
     */
    private void publishContainerInsights(String key, EcsServiceModel svc) {
        if (cloudWatchMetricsService == null || !STATUS_ACTIVE.equals(svc.getStatus())) {
            return;
        }
        String region = extractRegionFromServiceKey(key);
        String clusterName = extractClusterNameFromServiceKey(key);
        EcsCluster cluster = clusters.get(clusterKey(region, clusterName));
        if (cluster == null || cluster.getSettings() == null || cluster.getSettings().stream().noneMatch(s ->
                "containerInsights".equals(s.name())
                        && ("enabled".equals(s.value()) || "enhanced".equals(s.value())))) {
            return;
        }
        List<String> statuses = tasks.values().stream()
                .filter(t -> ownedBy(t, svc, cluster))
                .map(EcsTask::getLastStatus)
                .toList();
        int running = Collections.frequency(statuses, TaskStatus.RUNNING.name());
        if (running < 1) {
            return;
        }
        long minute = clock.instant().truncatedTo(ChronoUnit.MINUTES).getEpochSecond();
        Map<String, Integer> counts = Map.of("RunningTaskCount", running,
                "PendingTaskCount", Collections.frequency(statuses, TaskStatus.PENDING.name()),
                "DesiredTaskCount", svc.getDesiredCount());
        String accountId = regionResolver.getAccountId();
        String sampleKey = accountId + "::" + key;
        InsightsSample sample = new InsightsSample(minute, counts);
        // A persistent metric store rewrites its file on every put, and the reconciler ticks every
        // five seconds, so the minute's sample is written again only when a count changes.
        if (sample.equals(publishedInsights.get(sampleKey))) {
            return;
        }
        // Forgotten before writing, so a write that fails partway is repeated on the next tick
        // even when the counts are back to the ones last written in full.
        publishedInsights.remove(sampleKey);
        for (Map.Entry<String, Integer> count : counts.entrySet()) {
            MetricDatum datum = new MetricDatum();
            datum.setMetricName(count.getKey());
            datum.setUnit("Count");
            datum.setDimensions(List.of(new Dimension("ClusterName", clusterName),
                    new Dimension("ServiceName", svc.getServiceName())));
            datum.setTimestamp(minute);
            datum.setValue(count.getValue());
            cloudWatchMetricsService.publishMetricForAccount(accountId, "ECS/ContainerInsights",
                    datum, region, "ecs-container-insights");
        }
        publishedInsights.put(sampleKey, sample);
    }

    private record InsightsSample(long minute, Map<String, Integer> counts) {
    }

    /**
     * Whether a task is genuinely owned by {@code svc}. Both halves matter: {@code
     * owningServiceArn} is stamped only by {@link #launchServiceTask} and so cannot be forged
     * through a {@code RunTask} {@code group}, and the cluster is compared by full ARN rather
     * than by a name suffix, which would otherwise conflate same-named clusters across regions
     * or accounts.
     */
    /**
     * A task belongs to a superseded deployment. New tasks carry the service's deploymentId and
     * are compared on that; tasks launched before the id was stamped (legacy state) fall back to
     * the task-definition-ARN comparison, preserving the pre-existing rollout on a task-def change.
     */
    private static boolean isStaleForDeployment(EcsTask t, String currentDeploymentId,
                                                String currentTaskDefinitionArn) {
        if (t.getDeploymentId() != null) {
            return !currentDeploymentId.equals(t.getDeploymentId());
        }
        return currentTaskDefinitionArn != null
                && !currentTaskDefinitionArn.equals(t.getTaskDefinitionArn());
    }

    private static boolean ownedBy(EcsTask task, EcsServiceModel svc, EcsCluster cluster) {
        return svc.getServiceArn() != null
                && svc.getServiceArn().equals(task.getOwningServiceArn())
                && cluster.getClusterArn().equals(task.getClusterArn());
    }

    private void reconcileService(String key, EcsServiceModel svc) {
        if (!"ACTIVE".equals(svc.getStatus())) {
            return;
        }

        String region = extractRegionFromServiceKey(key);
        if (progressPendingDeploymentFailure(key, svc)) {
            return;
        }
        ServiceDeployment deployment = deploymentRecordForReconciliation(svc, key, region);
        if (deployment != null && DEPLOYMENT_STATUS_IN_PROGRESS.equals(deployment.getStatus())) {
            synchronized (svc) {
                refreshDeploymentAlarms(deployment, svc);
                List<String> triggeredAlarms = triggeredDeploymentAlarms(svc, region);
                if (!triggeredAlarms.isEmpty()) {
                    Map<String, Object> alarms = deploymentAlarmsOf(svc);
                    synchronized (deployment) {
                        deployment.setTriggeredAlarmNames(triggeredAlarms);
                        deployment.setAlarmStatus("TRIGGERED");
                    }
                    requestDeploymentFailure(svc, deployment,
                            ALARM_FAILURE_REASON + " Alarms: " + String.join(", ", triggeredAlarms),
                            flag(alarms.get("rollback"), false));
                    return;
                }
            }
        }
        String clusterName = extractClusterNameFromServiceKey(key);

        if (SCHEDULING_DAEMON.equals(svc.getSchedulingStrategy())) {
            reconcileDaemonService(key, svc, clusterName, region);
            return;
        }

        EcsCluster cluster = resolveClusterOrDefault(clusterName, region);
        List<EcsTask> runningTasks = tasks.values().stream()
                .filter(t -> ownedBy(t, svc, cluster))
                .filter(t -> TaskStatus.RUNNING.name().equals(t.getLastStatus()))
                .toList();
        long running = runningTasks.size();
        String currentDeploymentId = deploymentId(svc);
        String currentTaskDefinitionArn = pinnedTaskDefinitionArn(svc, key, region);
        List<EcsTask> staleTasks = runningTasks.stream()
                .filter(t -> isStaleForDeployment(t, currentDeploymentId, currentTaskDefinitionArn))
                .toList();
        long current = running - staleTasks.size();

        svc.setRunningCount((int) running);

        if (eventPublisher != null) {
            String deploymentId = currentDeploymentId;
            boolean converged = current >= svc.getDesiredCount() && !hasProtectedStaleTask(svc);
            ServiceDeployment pendingFailure = latestServiceDeployment(svc.getServiceArn(), candidate ->
                    DEPLOYMENT_STATUS_ROLLBACK_IN_PROGRESS.equals(candidate.getStatus()));
            if (converged && pendingFailure == null) {
                if (!deploymentId.equals(svc.getLastCompletedDeploymentId())) {
                    svc.setLastCompletedDeploymentId(deploymentId);
                    services.put(key, svc);
                    eventPublisher.emitDeploymentStateChange(svc, "SERVICE_DEPLOYMENT_COMPLETED",
                            "ECS deployment " + deploymentId + " completed.", region);
                }
            } else if (inProgressEmitted.add(deploymentId)) {
                eventPublisher.emitDeploymentStateChange(svc, "SERVICE_DEPLOYMENT_IN_PROGRESS",
                        "ECS deployment " + deploymentId + " in progress.", region);
            }
        }

        if (current < svc.getDesiredCount()) {
            if (!leftoverContainersCleared()) {
                return;
            }
            // A deployment the circuit breaker failed launches no new tasks. That is read off the
            // persisted service, not the in-memory deployment record, so it survives a restart.
            if (currentDeploymentId.equals(svc.getFailedDeploymentId())) {
                return;
            }
            Map<String, Object> deploymentConfiguration = svc.getDeploymentConfiguration();
            if (dockerMode && deploymentConfiguration != null
                    && deploymentConfiguration.get("minimumHealthyPercent") instanceof Number minimum
                    && minimum.doubleValue() == 0) {
                Set<Integer> replacementPorts = fixedPublishedPorts(
                        resolveTaskDefinitionOrThrow(currentTaskDefinitionArn, region));
                List<EcsTask> draining = tasks.values().stream()
                        .filter(task -> ownedBy(task, svc, cluster))
                        .filter(task -> isStaleForDeployment(task, currentDeploymentId, currentTaskDefinitionArn))
                        .filter(task -> !TaskStatus.STOPPED.name().equals(task.getLastStatus()))
                        .filter(task -> !Collections.disjoint(replacementPorts,
                                fixedPublishedPorts(resolveTaskDefinitionOrThrow(task.getTaskDefinitionArn(), region))))
                        .toList();
                if (!draining.isEmpty()) {
                    for (EcsTask task : draining) {
                        try {
                            stopServiceTaskIfUnprotected(task,
                                    "Service deployment replaced task definition " + task.getTaskDefinitionArn(), region);
                        } catch (Exception e) {
                            LOG.warnv(e, "Service reconciler failed to drain task {0}: {1}",
                                    task.getTaskArn(), e.getMessage());
                        }
                    }
                    svc.setRunningCount((int) runningTasks.stream()
                            .filter(task -> TaskStatus.RUNNING.name().equals(task.getLastStatus())).count());
                    return;
                }
            }
            deployment = deploymentRecordForCurrentWorkload(svc);
            int toStart = svc.getDesiredCount() - (int) current;
            List<EcsTask> currentTasks = runningTasks.stream()
                    .filter(task -> !isStaleForDeployment(task, currentDeploymentId, currentTaskDefinitionArn))
                    .toList();
            for (Placement placement : serviceTaskPlacements(svc, currentTasks, toStart)) {
                try {
                    EcsTask launched = launchServiceTask(cluster, svc, placement,
                            null, region);
                    recordLaunchFailure(svc, null, null);
                    LOG.infov("Service reconciler started task {0} for service {1}",
                            launched.getTaskArn(), svc.getServiceName());
                    if (countLaunch(svc, deployment, launched)) {
                        break;
                    }
                } catch (Exception e) {
                    recordLaunchFailure(svc, currentDeploymentId, String.valueOf(e.getMessage()));
                    LOG.warnv("Service reconciler failed to start task for {0}: {1}",
                            svc.getServiceName(), e.getMessage());
                }
            }
        } else if (running > svc.getDesiredCount()) {
            // Drain stale tasks first: once their replacements are RUNNING, and healthy behind
            // the service's load balancers, this is the second half of the rolling deployment.
            // Protected stale tasks cannot displace the desired number of current-revision tasks.
            int currentToStop = Math.max(0, (int) current - svc.getDesiredCount());
            boolean replacementsHealthy = runningTasks.stream()
                    .filter(t -> !staleTasks.contains(t))
                    .allMatch(t -> loadBalancerTargetsHealthy(t, svc));
            Stream.concat(staleTasks.stream()
                                    .filter(t -> replacementsHealthy)
                                    .filter(this::eligibleForServiceStop),
                            runningTasks.stream()
                                    .filter(t -> !staleTasks.contains(t))
                                    .filter(this::eligibleForServiceStop)
                                    .limit(currentToStop))
                    .forEach(t -> {
                        boolean stale = staleTasks.contains(t);
                        try {
                            stopServiceTaskIfUnprotected(t,
                                    stale ? "Service deployment replaced task definition "
                                            + t.getTaskDefinitionArn() : "Service scale-in", region);
                        } catch (Exception e) {
                            LOG.warnv("Service reconciler failed to stop task {0}: {1}",
                                    t.getTaskArn(), e.getMessage());
                        }
                    });
        }
        // Settle on every tick, not only on a read: a deployment that has converged is finished,
        // so a task dying afterwards cannot count against it.
        ServiceDeployment settled = deploymentRecordOf(svc);
        if (settled != null) {
            settleStatus(settled);
        }
    }

    private Set<Integer> fixedPublishedPorts(TaskDefinition definition) {
        return definition.getContainerDefinitions().stream()
                .filter(container -> container.getPortMappings() != null)
                .flatMap(container -> container.getPortMappings().stream())
                // ContainerLifecycleManager currently publishes every mapping as TCP.
                .map(port -> EcsContainerManager.publishedHostPort(port, definition.getNetworkMode(),
                        publishAwsvpcPortsToHost, dynamicAwsvpcHostPorts))
                .filter(hostPort -> hostPort > 0)
                .collect(Collectors.toSet());
    }

    private ServiceDeployment deploymentRecordForCurrentWorkload(EcsServiceModel svc) {
        String currentTaskSetId = taskSetId(svc);
        ServiceDeployment rollingBack = latestServiceDeployment(svc.getServiceArn(), deployment ->
                DEPLOYMENT_STATUS_ROLLBACK_IN_PROGRESS.equals(deployment.getStatus())
                        && deployment.getRollbackTargetServiceRevisionArn() != null
                        && deployment.getRollbackTargetServiceRevisionArn().endsWith("/" + currentTaskSetId));
        return rollingBack != null ? rollingBack : deploymentRecordOf(svc);
    }

    private ServiceDeployment latestServiceDeployment(String serviceArn,
                                                      Predicate<ServiceDeployment> filter) {
        return serviceDeployments.values().stream()
                .filter(deployment -> Objects.equals(serviceArn, deployment.getServiceArn()))
                .filter(filter)
                .max(Comparator.comparing(ServiceDeployment::getCreatedAt,
                        Comparator.nullsFirst(Comparator.naturalOrder())))
                .orElse(null);
    }

    private ServiceDeployment deploymentRecordForReconciliation(EcsServiceModel svc, String key, String region) {
        ServiceDeployment deployment = deploymentRecordOf(svc);
        String currentDeploymentId = deploymentId(svc);
        if (deployment != null || currentDeploymentId.equals(svc.getLastSettledDeploymentId())
                || currentDeploymentId.equals(svc.getLastCompletedDeploymentId())
                || currentDeploymentId.equals(svc.getFailedDeploymentId())) {
            return deployment;
        }

        Instant createdAt = svc.getLastDeploymentAt() != null ? svc.getLastDeploymentAt() : svc.getCreatedAt();
        String revisionArn = underService(svc, "service-revision", taskSetId(svc), region);
        ServiceRevision revision = newServiceRevision(svc, pinnedTaskDefinitionArn(svc, key, region),
                revisionArn, createdAt, region);
        serviceRevisions.putIfAbsent(revisionArn, revision);

        ServiceDeployment recovered = newServiceDeployment(svc, revision.getTaskDefinition(),
                underService(svc, "service-deployment", UUID.randomUUID().toString().replace("-", ""), region),
                revisionArn, createdAt);
        recovered.setSourceServiceRevisionArns(List.of());
        ServiceDeployment existing = serviceDeployments.putIfAbsent(
                recovered.getServiceDeploymentArn(), recovered);
        return existing == null ? recovered : existing;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> deploymentAlarmsOf(EcsServiceModel svc) {
        Map<String, Object> config = svc.getDeploymentConfiguration();
        Object alarms = config == null ? null : config.get("alarms");
        return alarms instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    private void refreshDeploymentAlarms(ServiceDeployment deployment, EcsServiceModel svc) {
        Map<String, Object> alarms = deploymentAlarmsOf(svc);
        synchronized (deployment) {
            if (!flag(alarms.get("enable"), false)
                    || !(alarms.get("alarmNames") instanceof List<?> names)) {
                deployment.setAlarmNames(null);
                deployment.setTriggeredAlarmNames(null);
                deployment.setAlarmStatus(null);
                return;
            }
            List<String> currentNames = names.stream().filter(String.class::isInstance)
                    .map(String.class::cast).toList();
            if (!currentNames.equals(deployment.getAlarmNames())) {
                deployment.setAlarmNames(currentNames);
                deployment.setTriggeredAlarmNames(List.of());
                deployment.setAlarmStatus("MONITORING");
            }
        }
    }

    private List<String> triggeredDeploymentAlarms(EcsServiceModel svc, String region) {
        Map<String, Object> alarms = deploymentAlarmsOf(svc);
        if (cloudWatchMetricsService == null || !flag(alarms.get("enable"), false)
                || !(alarms.get("alarmNames") instanceof List<?> rawNames)) {
            return List.of();
        }
        List<String> alarmNames = rawNames.stream()
                .filter(String.class::isInstance)
                .map(String.class::cast)
                .toList();
        if (alarmNames.isEmpty()) {
            return List.of();
        }
        List<String> alarmsInAlarm = cloudWatchMetricsService.describeAlarms(alarmNames, null, region).stream()
                .filter(alarm -> "ALARM".equals(alarm.getStateValue()))
                .map(MetricAlarm::getAlarmName)
                .toList();
        return alarmsInAlarm;
    }

    // ── Resolution helpers ────────────────────────────────────────────────────

    private EcsCluster getOrCreateDefaultCluster(String region) {
        String key = clusterKey(region, DEFAULT_CLUSTER);
        return clusters.computeIfAbsent(key, k -> {
            EcsCluster c = new EcsCluster();
            c.setClusterName(DEFAULT_CLUSTER);
            c.setClusterArn(regionResolver.buildArn("ecs", region, "cluster/" + DEFAULT_CLUSTER));
            c.setStatus("ACTIVE");
            return c;
        });
    }

    private static AwsException clusterNotFound() {
        return new AwsException("ClusterNotFoundException", "Cluster not found.", 400);
    }

    private static AwsException serviceNotFound() {
        return new AwsException("ServiceNotFoundException", "Service not found.", 400);
    }

    private static AwsException taskDefinitionNotFound() {
        return taskDefinitionMiss("Unable to describe task definition.");
    }

    private static AwsException taskDefinitionMiss(String message) {
        return new AwsException("ClientException", message, 400);
    }

    private EcsCluster resolveClusterOrDefault(String clusterRef, String region) {
        if (clusterRef == null || clusterRef.isBlank() || DEFAULT_CLUSTER.equals(clusterRef)) {
            return getOrCreateDefaultCluster(region);
        }
        EcsCluster cluster = resolveCluster(clusterRef, region);
        if (cluster == null) {
            throw clusterNotFound();
        }
        return cluster;
    }

    private EcsCluster resolveCluster(String clusterRef, String region) {
        EcsCluster byName = clusters.get(clusterKey(region, clusterRef));
        if (byName != null) {
            return byName;
        }
        return clusters.values().stream()
                .filter(c -> c.getClusterArn().equals(clusterRef))
                .findFirst().orElse(null);
    }

    private EcsCluster resolveClusterOrThrow(String clusterRef, String region) {
        EcsCluster cluster = resolveCluster(clusterRef, region);
        if (cluster == null) {
            throw clusterNotFound();
        }
        return cluster;
    }

    private EcsCluster resolveClusterByArn(String clusterArn) {
        return clusters.values().stream()
                .filter(c -> c.getClusterArn().equals(clusterArn))
                .findFirst().orElse(null);
    }

    private TaskDefinition resolveTaskDefinitionOrThrow(String ref, String region) {
        TaskDefinition td = findTaskDefinition(ref, region);
        if (td == null) {
            throw taskDefinitionNotFound();
        }
        return td;
    }

    /**
     * The task definition {@code ref} names, null when there is none. A {@code family:revision} or an ARN with its
     * revision names that revision; a family alone or an ARN without its revision names the family's latest
     * {@code ACTIVE} revision.
     */
    private TaskDefinition findTaskDefinition(String ref, String region) {
        if (ref == null || ref.isBlank()) {
            return null;
        }
        TaskDefinition td = taskDefinitions.get(familyKey(region, ref));
        if (td != null) { return td; }
        td = taskDefinitionsIn(region)
                .filter(d -> ref.equals(d.getTaskDefinitionArn())
                        || (d.getFamily() + ":" + d.getRevision()).equals(ref))
                .findFirst().orElse(null);
        if (td != null) { return td; }
        return taskDefinitionsIn(region)
                .filter(d -> STATUS_ACTIVE.equals(d.getStatus()) && namesFamilyOf(ref, d))
                .max(Comparator.comparingInt(TaskDefinition::getRevision))
                .orElse(null);
    }

    /** True when {@code ref} is the family of {@code td}, by name or as its ARN without the revision. */
    private static boolean namesFamilyOf(String ref, TaskDefinition td) {
        return ref.equals(td.getFamily()) || (ref + ":" + td.getRevision()).equals(td.getTaskDefinitionArn());
    }

    /** The ARN of the definition {@code ref} names, the revision a task started from it runs. Reads only. */
    public Optional<String> taskDefinitionArn(String ref, String region) {
        return Optional.ofNullable(findTaskDefinition(ref, region)).map(TaskDefinition::getTaskDefinitionArn);
    }

    @Override
    public String namespace() {
        return "ecs";
    }

    /** ECS stores no resource under a name a request fills an ARN with: a family a create names is a new revision. */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    /**
     * The revision a task definition reference a request names resolves to, as {@code RunTask} resolves it (a family
     * alone is its latest revision), for a request the table finds its task definition for ({@code find}). Reads only.
     */
    @Override
    public Optional<String> findByMembers(String type, List<String> names, String region) {
        return "task-definition".equals(type) && names.size() == 1
                ? taskDefinitionArn(names.getFirst(), region) : Optional.empty();
    }

    /** The cluster ECS acts on for a request naming none, {@code default}, which every account has. */
    @Override
    public Optional<String> findDefault(String type, String region) {
        return "cluster".equals(type)
                ? Optional.of(regionResolver.buildArn("ecs", region, "cluster/" + DEFAULT_CLUSTER)) : Optional.empty();
    }

    /**
     * The roles a task started from the definition runs with, for the {@code iam:PassRole} check of RunTask and the rest.
     * Floci keeps task definitions only: a daemon's {@code daemon-task-definition} names none of them.
     */
    @Override
    public List<String> taskDefinitionRoles(String kind, String reference, String region) {
        if (!"task-definition".equals(kind)) {
            return List.of();
        }
        TaskDefinition td = findTaskDefinition(reference, region);
        if (td == null) {
            return List.of();
        }
        return Stream.of(td.getTaskRoleArn(), td.getExecutionRoleArn())
                .filter(Objects::nonNull)
                .toList();
    }

    /**
     * Stores a task definition under its region's key. A definition persisted before the key
     * carried the region is re-filed on its next write, so it never appears twice. The old key
     * named no region, so it is dropped only when it holds this same definition: the same
     * family and revision in another region is a different definition.
     */
    private void storeTaskDefinition(TaskDefinition td) {
        String legacyKey = td.getFamily() + ":" + td.getRevision();
        TaskDefinition legacy = taskDefinitions.get(legacyKey);
        if (legacy != null && Objects.equals(td.getTaskDefinitionArn(), legacy.getTaskDefinitionArn())) {
            taskDefinitions.remove(legacyKey);
        }
        taskDefinitions.put(taskDefinitionKey(regionOf(td), td.getFamily(), td.getRevision()), td);
    }

    /** Finds a live custom provider by name or full ARN in the request account and region. */
    public CapacityProvider findActiveCapacityProvider(String nameOrArn, String region) {
        CapacityProvider provider = capacityProviders.find(nameOrArn, region);
        return provider == null || provider.deleted() ? null : provider;
    }

    /** Task definitions are regional; the region is read from each one's ARN, whatever its storage key. */
    private Stream<TaskDefinition> taskDefinitionsIn(String region) {
        return taskDefinitions.values().stream().filter(td -> region.equals(regionOf(td)));
    }

    private int latestRevision(String region, String family) {
        return taskDefinitionsIn(region)
                .filter(td -> family.equals(td.getFamily()))
                .mapToInt(TaskDefinition::getRevision)
                .max().orElse(0);
    }

    /**
     * The region in a definition's ARN. One whose ARN cannot be read belongs to the default region, as a
     * task does ({@link #taskRegion}): it breaks no lookup, and it is seen in one region rather than all.
     */
    private String regionOf(TaskDefinition td) {
        return regionResolver.regionOf(td.getTaskDefinitionArn());
    }

    /**
     * Resolves a task definition for something that is about to run on it. A revision on its way
     * out cannot start new work: AWS refuses to run a task or create a service on a
     * {@code DELETE_IN_PROGRESS} revision, while the tasks already on it keep running.
     */
    private TaskDefinition resolveLaunchableTaskDefinition(String ref, String region) {
        TaskDefinition td = findTaskDefinition(ref, region);
        if (td == null) {
            // a call that puts the revision to work words the miss differently from a read of it
            throw taskDefinitionMiss("TaskDefinition not found.");
        }
        if (STATUS_DELETE_IN_PROGRESS.equals(td.getStatus())) {
            throw new AwsException("ClientException",
                    "The task definition " + td.getTaskDefinitionArn() + " is being deleted and "
                            + "cannot be used to start new tasks.", 400);
        }
        return td;
    }

    private EcsTask resolveTask(String ref, String region) {
        EcsTask task = tasks.get(ref);
        if (task != null) { return task; }
        return tasks.values().stream()
                .filter(t -> t.getTaskArn().endsWith("/" + ref))
                .findFirst().orElse(null);
    }

    private EcsTask resolveTaskOrThrow(String ref, String region) {
        EcsTask task = resolveTask(ref, region);
        if (task == null) {
            throw new AwsException("InvalidParameterException", "Task not found: " + ref, 400);
        }
        return task;
    }

    /**
     * ECS services are cluster and Region specific: a name resolves only in the request's cluster
     * and Region, and an ARN only when it is that service's own ARN, so an ARN naming another
     * cluster or Region resolves to nothing rather than to a service elsewhere.
     */
    private EcsServiceModel resolveService(String clusterName, String serviceId, String region) {
        if (serviceId == null) {
            return null;
        }
        if (AwsArnUtils.looksLikeArn(serviceId)) {
            EcsServiceModel svc = services.get(serviceKey(region, clusterName, extractServiceName(serviceId)));
            return svc != null && serviceId.equals(svc.getServiceArn()) ? svc : null;
        }
        return services.get(serviceKey(region, clusterName, serviceId));
    }

    private EcsServiceModel resolveServiceOrThrow(String clusterName, String serviceId, String region) {
        EcsServiceModel svc = resolveService(clusterName, serviceId, region);
        if (svc == null) {
            throw serviceNotFound();
        }
        return svc;
    }

    private ContainerInstance resolveContainerInstance(String clusterArn, String ref) {
        String prefix = containerInstanceKey(clusterArn, "");
        return containerInstances.entrySet().stream()
                .filter(e -> e.getKey().startsWith(prefix))
                .map(Map.Entry::getValue)
                .filter(ci -> ci.getContainerInstanceArn().equals(ref)
                        || ci.getContainerInstanceArn().endsWith("/" + ref))
                .findFirst().orElse(null);
    }

    private ContainerInstance resolveContainerInstanceOrThrow(String clusterArn, String ref) {
        ContainerInstance instance = resolveContainerInstance(clusterArn, ref);
        if (instance == null) {
            throw new AwsException("InvalidParameterException",
                    "Container instance not found: " + ref, 400);
        }
        return instance;
    }

    private static AwsException capacityProviderNotFound() {
        return new AwsException("ClientException",
                "The specified capacity provider does not exist. Specify a valid name or ARN and try again.", 400);
    }

    /**
     * Resolves a task set of this service by ARN or id. A reference that names none is a
     * {@code TaskSetNotFoundException}, which is the error the SDKs model for it; the task sets of
     * another service do not count, because task sets are scoped to a cluster and a service.
     */
    private TaskSet resolveTaskSetOrThrow(EcsServiceModel svc, String ref) {
        TaskSet ts = taskSets.values().stream()
                .filter(t -> t.getServiceArn().equals(svc.getServiceArn()))
                .filter(t -> t.getTaskSetArn().equals(ref) || t.getId().equals(ref))
                .findFirst().orElse(null);
        if (ts == null) {
            throw new AwsException("TaskSetNotFoundException", "Task set not found: " + ref, 400);
        }
        refreshScheduledTaskSet(ts, svc);
        return ts;
    }

    // ── Key helpers ───────────────────────────────────────────────────────────

    private static String clusterKey(String region, String clusterName) {
        return region + "::" + clusterName;
    }

    private static String familyKey(String region, String family) {
        return region + "::" + family;
    }

    private static String taskDefinitionKey(String region, String family, int revision) {
        return familyKey(region, family) + ":" + revision;
    }

    private static String serviceKey(String region, String clusterName, String serviceName) {
        return region + "::" + clusterName + "/" + serviceName;
    }

    private static String serviceKeyPrefix(String region, String clusterName) {
        return region + "::" + clusterName + "/";
    }

    private static String containerInstanceKey(String clusterArn, String instanceArn) {
        return clusterArn + "/" + instanceArn;
    }

    private static String extractRegionFromServiceKey(String key) {
        return key.substring(0, key.indexOf("::"));
    }

    private static String extractServiceName(String serviceName) {
        if (serviceName != null && serviceName.contains("/")) {
            return serviceName.substring(serviceName.lastIndexOf("/") + 1);
        }
        return serviceName;
    }

    private static String extractClusterNameFromServiceKey(String key) {
        String after = key.substring(key.indexOf("::") + 2);
        int slash = after.indexOf('/');
        return slash >= 0 ? after.substring(0, slash) : after;
    }

    // ─── Resource Explorer 2 ───────────────────────────────────────────────────

    @Override
    public List<ExplorerResource> getResources() {
        List<ExplorerResource> resources = new ArrayList<>();
        for (EcsCluster cluster : clusters.values()) {
            addExplorerResource(resources, cluster.getClusterArn(), "ecs:cluster", null, cluster.getTags());
        }
        for (EcsServiceModel service : services.values()) {
            addExplorerResource(resources, service.getServiceArn(), "ecs:service",
                    service.getCreatedAt(), service.getTags());
        }
        return resources;
    }

    @Override
    public Set<SupportedResourceType> getSupportedResourceTypes() {
        return Set.of(
                new SupportedResourceType("ecs:cluster", "ecs", true),
                new SupportedResourceType("ecs:service", "ecs", true));
    }

    private static void addExplorerResource(List<ExplorerResource> out, String arn, String resourceType,
                                            Instant createdAt, Map<String, String> tags) {
        if (arn == null) {
            return;
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        out.add(new ExplorerResource(arn, resourceType, "ecs",
                parsed.region(), parsed.accountId(),
                createdAt != null ? createdAt : Instant.now(),
                tags != null ? tags : Map.of()));
    }
}
