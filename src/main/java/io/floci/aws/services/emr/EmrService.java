package io.floci.aws.services.emr;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AvailabilityZones;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsEndpoints;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.HttpProbes;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.MemoizedSupplier;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.SignedMarkers;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.common.SparkConnectEndpoint;
import io.floci.aws.core.common.SparkConnectProxy;
import io.floci.aws.core.common.SparkConnectTargets;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import io.floci.aws.services.ec2.model.Placement;
import io.floci.aws.services.emr.model.EmrBlockPublicAccess;
import io.floci.aws.services.emr.model.EmrCluster;
import io.floci.aws.services.emr.model.EmrErrorDetail;
import io.floci.aws.services.emr.model.EmrInstanceFleet;
import io.floci.aws.services.emr.model.EmrInstanceGroup;
import io.floci.aws.services.emr.model.EmrSession;
import io.floci.aws.services.emr.model.EmrStep;
import io.floci.aws.services.emr.model.SecurityConfiguration;
import io.floci.aws.services.emrserverless.EmrServerlessSparkRunner;
import io.floci.aws.services.emrserverless.SessionServers;
import io.floci.aws.services.emrserverless.SparkConnectSession;
import io.floci.aws.services.emrserverless.SparkConnectSessionOwner;
import io.floci.aws.services.emrserverless.SparkJobRunner;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.core.docker.ContainerTeardown;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageJson;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.inject.Provider;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.PrimitiveIterator;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.ToIntFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * EMR management-plane business logic. Clusters and steps go through the states of
 * {@link EmrClusterLifecycle}, timed by {@code cluster-startup-delay-seconds},
 * {@code step-duration-seconds} and {@code cluster-termination-delay-seconds}, all 0 by default, which
 * makes a cluster ready, and a step complete, before the call that started it returns. A call brings
 * each cluster it reads up to the time it is made, and the service wakes at each cluster's next
 * change, so the change's event goes out without anyone asking. Events are published once the call
 * that made the change no longer holds the service.
 *
 * <p>In the default {@code immediate} runner mode nothing runs. In the {@code docker} one each step
 * runs, in a container of its own, from when it goes RUNNING until its Spark driver exits, on a thread
 * of its own that ends the step under the service's lock: COMPLETED on exit code 0, FAILED otherwise,
 * with its ActionOnFailure taken. A cluster's bootstrap actions run there too, while it is
 * BOOTSTRAPPING, and leave the image its steps then run in.
 */
@ApplicationScoped
public class EmrService implements Resettable, StoredResourceArns, ContainerTeardown, SparkConnectTargets {

    private static final Logger LOG = Logger.getLogger(EmrService.class);
    private static final String UPPER_ALNUM = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int SESSION_PASSWORD_BYTES = 24;
    // No source gives how long GetClusterSessionCredentials' credentials last; Floci's expire in an hour.
    private static final Duration SESSION_CREDENTIALS_VALIDITY = Duration.ofHours(1);
    /**
     * How long a cluster's history is kept after it ends: "The logs are available for 30 days after the application
     * ends".
     */
    static final Duration HISTORY_KEPT = Duration.ofDays(30);
    // How long after its 30 days a cluster's kept history is looked at again, to remove it.
    private static final Duration HISTORY_SWEEP_MARGIN = Duration.ofMinutes(1);
    // How long the command that starts a cluster's primary node for its application UIs or its Trino may run: it runs
    // nothing.
    private static final Duration PRIMARY_NODE_START = Duration.ofMinutes(5);
    // How long Floci waits for a cluster's Livy, Zeppelin or Oozie server to answer it, as a client outside the cluster
    // reaches it; a server that does not is starting, and the client is told to try again.
    private static final Duration SERVER_PROBE_TIMEOUT = Duration.ofSeconds(2);
    // How long after Docker refused to bring a cluster's nodes to a resize Floci tries again, as EMR goes on trying a
    // resize it cannot yet complete: "Your clusters will start or finish resizing as soon as Amazon EC2 capacity
    // becomes available." The interval is Floci's own.
    private static final Duration RESIZE_RETRY = Duration.ofSeconds(30);
    // AWS's answer to a change on a terminated cluster, for AddJobFlowSteps and ModifyInstanceFleet; Floci
    // gives it to AddInstanceGroups and AddInstanceFleet too, for one shutting down.
    private static final String JOB_FLOW_SHUT_DOWN =
            "A job flow that is shutting down, terminated, or finished may not be modified.";
    // Copies a stored resource for a call to answer from; the Studios' service copies its own with it too.
    static final ObjectMapper SNAPSHOT_MAPPER = JacksonConfig.jsonMapper();
    private static final String RUNNER_DOCKER = "docker";
    // The service a step's driver belongs to, which names it and labels it.
    private static final String SERVICE = "emr";
    // The resource of a cluster's ARN, before its id.
    static final String CLUSTER_RESOURCE = "cluster/";
    /** What follows a cluster's ARN in the ARN of one of its sessions, the session's id following. */
    static final String SESSION_SEGMENT = "/session/";
    // The reason of a cluster a failed bootstrap action ended, as Terraform reported a real one's
    // (hashicorp/terraform-provider-aws#4378) and the Management Guide's VPC errors page quotes it.
    private static final String BOOTSTRAP_ACTION_FAILED =
            "On the master instance (%s), bootstrap action %d returned a non-zero return code";
    // No source gives AWS's wording for these, nor for a core or task node's action that failed, which ends a cluster
    // once "too many instances fail their bootstrap actions"; they are Floci's, the last after the primary node's.
    private static final String BOOTSTRAP_ACTION_NOT_READ =
            "On the %s instance (%s), bootstrap action %d could not be read from %s: %s";
    private static final String NODE_ACTION_FAILED =
            "On the %s instance (%s), bootstrap action %d returned a non-zero return code";
    private static final String BOOTSTRAP_NOT_RUN = "Floci could not run the bootstrap actions: %s";
    static final String BOOTSTRAP_INTERRUPTED = "Floci stopped while the cluster's bootstrap actions were running.";
    // The ErrorDetail codes of an action that failed on the primary node and of one whose script it could not download,
    // each with a Management Guide page of its own name.
    static final String BOOTSTRAP_FAILURE_PRIMARY_WITH_NON_ZERO_CODE = "BOOTSTRAP_FAILURE_PRIMARY_WITH_NON_ZERO_CODE";
    static final String BOOTSTRAP_FAILURE_BA_DOWNLOAD_FAILED_PRIMARY = "BOOTSTRAP_FAILURE_BA_DOWNLOAD_FAILED_PRIMARY";
    private static final String ERROR_CODE_PAGE = "https://docs.aws.amazon.com/emr/latest/ManagementGuide/%s.html";
    // The release whose EMR Serverless Hive image runs the HDFS of a cluster of the AWS runtime for Apache Spark,
    // which publishes none. Hadoop keeps its wire protocols compatible across a major version's minor releases, so
    // a newer client, such as the runtime's, reaches its NameNode.
    static final String SPARK_RUNTIME_HDFS_RELEASE = "emr-7.5.0";
    // Separates a security configuration key's Region from its name.
    private static final String KEY_SEPARATOR = "::";

    private final AccountAwareStorageBackend<EmrCluster> clusterStore;
    // Clusters' Spark Connect sessions, by session id.
    private final AccountAwareStorageBackend<EmrSession> sessionStore;
    // A security configuration is Regional: keyed by Region and name (securityConfigurationKey).
    private final AccountAwareStorageBackend<SecurityConfiguration> secConfigStore;
    // Held while a security configuration is created or deleted, so two calls for one name do not both find it free.
    private final Object securityConfigurationLock = new Object();
    // The Markers ListSecurityConfigurations gives, signed, so one no call gave is refused.
    private final SignedMarkers securityConfigurationMarkers = new SignedMarkers();
    // Block public access is an account setting per Region, so this store is keyed by Region.
    private final StorageBackend<String, EmrBlockPublicAccess> blockPublicAccessStore;
    private final RegionResolver regionResolver;
    private final EmrEventPublisher eventPublisher;
    private final EmrClusterLifecycle lifecycle;
    private final Clock clock;
    private final Wakeups wakeups;
    // Each cluster's next wakeup, by account and id, so a call that reads a cluster does not add another.
    private final Map<String, Instant> wakeupsDue = new ConcurrentHashMap<>();
    // The docker runner mode's; null in the immediate one.
    private final SparkJobRunner sparkRunner;
    private final BootstrapRunner bootstrapRunner;
    private final ClusterStorage clusterStorage;
    private final ReleaseImages releaseImages;
    private final Executor stepExecutor;
    // The commands other EMR services run on a cluster ({@link #runOnCluster}), by run id, with their cluster's id.
    private final Map<String, String> clusterRuns = new HashMap<>();
    // The clusters whose primary node an application UI link is starting, by account and id, and how many it has.
    private final Set<String> primaryNodeStarts = ConcurrentHashMap.newKeySet();
    private final AtomicLong primaryNodeStartCount = new AtomicLong();
    // The Spark Connect servers of the sessions, in the docker runner mode, and the tokens given for every session.
    private final SessionServers sessionServers;
    private final SessionOwner sessionOwner = new SessionOwner();
    private final IamService iamService;
    // Attaches the instance groups' automatic scaling policies through Application Auto Scaling and CloudWatch, and
    // whose to put in line. Attaching one takes Application Auto Scaling's lock of the group's target, which its alarm
    // actions hold as they call this service, so it runs only where events are delivered: never in a call, nor
    // holding this service.
    private final EmrAutomaticScaling automaticScaling;
    private final Queue<ScalingCheck> scalingChecks = new ConcurrentLinkedQueue<>();
    private final Object[] scalingLocks = new Object[64];
    // Where a step's driver runs: image-template, with the release label for %s, and docker-network; null when
    // not set.
    private final String imageTemplate;
    private final String hiveImageTemplate;
    private final String dockerNetwork;
    // Whether a cluster whose Applications name Pig gets Apache Pig in its image (floci.services.emr.pig.enabled).
    private final boolean pigEnabled;
    // Whether a cluster whose Applications name Sqoop gets Apache Sqoop in its image
    // (floci.services.emr.sqoop.enabled).
    private final boolean sqoopEnabled;
    // Whether a cluster whose Applications name HBase runs it, with ZooKeeper (floci.services.emr.hbase.enabled).
    private final boolean hbaseEnabled;
    // Whether a cluster whose Applications name Phoenix runs it on its HBase (floci.services.emr.phoenix.enabled).
    private final boolean phoenixEnabled;
    // Whether a cluster whose Applications name Livy runs Apache Livy's server (floci.services.emr.livy.enabled).
    private final boolean livyEnabled;
    // Whether a cluster whose Applications name Zeppelin runs Apache Zeppelin's server
    // (floci.services.emr.zeppelin.enabled).
    private final boolean zeppelinEnabled;
    // Whether a cluster whose Applications name Oozie runs Apache Oozie's server (floci.services.emr.oozie.enabled).
    private final boolean oozieEnabled;
    // Whether a cluster whose Applications name Hue runs the Hue project's image beside its primary node
    // (floci.services.emr.hue.enabled), that image, %s the release's Hue version, and its container's memory.
    private final boolean hueEnabled;
    private final String hueImage;
    private final int hueMemoryMb;
    // Whether a cluster whose Applications name JupyterHub runs it beside its primary node
    // (floci.services.emr.jupyterhub.enabled), the image it runs from, %s the release's JupyterHub version, and its
    // container's memory.
    private final boolean jupyterHubEnabled;
    private final String jupyterHubImage;
    private final int jupyterHubMemoryMb;
    // Whether a cluster whose Applications name Flink gets EMR's Flink (floci.services.emr.flink.enabled), and the
    // image it comes from, %s the cluster's release label.
    private final boolean flinkEnabled;
    private final String flinkImageTemplate;
    // The Livy servers of the clusters that run Floci's Livy, the Zeppelin servers of those that run its Zeppelin, the
    // Oozie servers of those that run its Oozie, and the HiveServer2s of those that run Hive.
    private final ClusterServers livyServers;
    private final ClusterServers zeppelinServers;
    private final ClusterServers oozieServers;
    private final ClusterServers hiveServers;
    // What asks a cluster's Livy, Zeppelin or Oozie server whether it answers; null where Floci runs none.
    private final HttpClient serverProbes;
    // Whether IAM policies are enforced (floci.services.iam.enforcement-enabled), where a host of a cluster's own whose
    // application takes no credentials would let any caller of any account in.
    private final boolean iamEnforced;
    // The query engines a cluster whose Applications name one runs, by engine, each with its settings: Trino where
    // floci.services.emr.trino.enabled runs it, and PrestoDB where floci.services.emr.presto.enabled does, Trino first,
    // as "Trino and Presto can't run simultaneously on the same cluster".
    private final Map<EmrQueryEngine, EngineSettings> engineSettings;
    // What the NodeManager of a cluster that runs YARN offers its containers.
    private final ClusterStorage.Yarn nodeManager;
    private final int maxWorkerNodes;
    // The steps a thread is running, by account and id; a RUNNING container step not here was left by a restart.
    private final Set<String> executing = new HashSet<>();
    // Likewise the clusters a thread is bootstrapping.
    private final Set<String> bootstrapping = new HashSet<>();
    // The images of ended clusters a thread is removing. A cluster names its image until it is gone, so one
    // Docker refused to remove is tried again the next time the cluster is read or stored.
    private final Set<String> imagesBeingRemoved = new HashSet<>();
    // A node whose actions fail runs them again once, in a fresh container (see bootstrapNode).
    private static final int NODE_BOOTSTRAP_ATTEMPTS = 2;
    // Each core and task node's bootstrap runs on a thread of its own, beside the primary node's, as on an instance of
    // its own.
    private static final Executor NODE_BOOTSTRAPS = Executors.newCachedThreadPool(
            Thread.ofPlatform().daemon().name("emr-node-bootstrap-", 0).factory());
    // Likewise the clusters, by account and id, whose storage a thread is removing.
    private final Set<String> storageBeingRemoved = new HashSet<>();
    // What one thread at a time holds, by account and cluster, to bootstrap the nodes a resize added to the cluster,
    // and the clusters whose added nodes' bootstraps are running, which the cluster's end stops.
    private final ConcurrentHashMap<String, Object> nodeBootstrapLocks = new ConcurrentHashMap<>();
    private final Set<String> nodesBootstrapping = ConcurrentHashMap.newKeySet();
    // The last resize asked of each cluster whose nodes are following one, by account and cluster: only it ends the
    // resizes of its instance groups and fleets, as an earlier one asking for the same sizes may have brought the nodes
    // to others. Each resize takes the next number.
    private final AtomicLong resizesAsked = new AtomicLong();
    private final Map<String, Long> lastResizes = new ConcurrentHashMap<>();
    // Raised by each reset, so a step's thread from before it writes nothing back after the wipe.
    private long generation;
    // When the work on each cluster's primary node is next looked at, by account and id, while it waits with an
    // AutoTerminationPolicy (see sampleOnClusterWork); when it was last looked at, and last found idle; those whose
    // node did not answer the look since; and when each one's on-cluster application UIs were last used, which a
    // request through Floci says without holding the service.
    private final Map<String, Instant> looksDue = new HashMap<>();
    private final Map<String, Instant> lastLooks = new HashMap<>();
    private final Map<String, Instant> idleLooks = new HashMap<>();
    private final Set<String> unansweredLooks = new HashSet<>();
    private final ConcurrentHashMap<String, Instant> interfacesUsed = new ConcurrentHashMap<>();
    // The work kept on a cluster for what was last found keeping it busy on its primary node.
    private static final String ON_CLUSTER_WORK = "on-cluster";
    // How many teardowns, by a reset or a shutdown, have begun: a step handed to its thread before one starts no HDFS
    // and no driver after it.
    private final AtomicLong teardowns = new AtomicLong();
    // From a teardown until its reset is over, no step or bootstrap is handed to a thread: a cluster a wakeup moves on
    // meanwhile would start containers after the teardowns that remove them. After a shutdown's, never again.
    private volatile boolean tornDown;

    private static final Set<String> COMPUTE_LIMITS_UNIT_TYPES = Set.of("InstanceFleetUnits", "Instances", "VCPU");
    private static final Set<String> SCALING_STRATEGIES = Set.of("DEFAULT", "ADVANCED");
    private static final int MIN_PERFORMANCE_INDEX = 1;
    private static final int MAX_PERFORMANCE_INDEX = 100;
    private static final List<Integer> PERFORMANCE_INDEXES = List.of(1, 25, 50, 75, 100);
    private static final String MERGE = "MERGE";
    private static final List<String> RECONFIGURATION_TYPES = List.of("OVERWRITE", MERGE);
    private static final long MIN_IDLE_TIMEOUT_SECONDS = 60;
    private static final long MAX_IDLE_TIMEOUT_SECONDS = 604_800;
    // PutAutoTerminationPolicy's and RunJobFlow's answer to an IdleTimeout outside those bounds, as AWS gives it.
    static final String IDLE_TIMEOUT_OUT_OF_RANGE = "Auto-termination policy IdleTimeout must be within a minimum of "
            + MIN_IDLE_TIMEOUT_SECONDS + " seconds, and a maximum of " + MAX_IDLE_TIMEOUT_SECONDS + " seconds.";
    // StepConcurrencyLevel: "You can specify a minimum of 1 step and a maximum of 256 steps" (ModifyCluster), "The
    // maximum value is 256" (RunJobFlow). And "only 256 steps can be RUNNING or PENDING at any given time" (Management
    // Guide), and "With Amazon EMR releases 7.14.0 and later, the maximum number of steps you can cancel per request
    // is 100. With earlier releases, the maximum is 256 steps per request" ("Cancel steps"). No source gives AWS's
    // answer to any of them, so their words are Floci's.
    private static final int MAX_STEP_CONCURRENCY = 256;
    // What EMR answers for a security configuration it refuses, and for a name none has, and how many
    // ListSecurityConfigurations gives at a time: AWS's evaluation suite, which records each against AWS
    // (behavioral/emr: a hop limit past 64 drew "Invalid security configuration; ..." with this ErrorCode, a name
    // none has 'Security configuration with name "<name>" does not exist.' with ResourceNotFound, and "A page holds 50
    // configurations and takes no page size").
    private static final String INVALID_SECURITY_CONFIGURATION = "INVALID_SECURITY_CONFIGURATION";
    private static final int SECURITY_CONFIGURATIONS_PAGE = 50;
    // A security configuration's S3 EncryptionMode, as EMR lists them refusing another: "allowed values: [SSE-S3,
    // SSE-KMS, CSE-KMS, CSE-Custom]" (the suite).
    private static final List<String> S3_ENCRYPTION_MODES = List.of("SSE-S3", "SSE-KMS", "CSE-KMS", "CSE-Custom");
    private static final int MAX_ACTIVE_STEPS = 256;
    private static final int MAX_CANCELLED_STEPS = 256;
    private static final int MAX_CANCELLED_STEPS_FROM_7_14 = 100;
    private static final String TERMINATE_PROCESS = "TERMINATE_PROCESS";
    private static final List<String> STEP_CANCELLATION_OPTIONS = List.of("SEND_INTERRUPT", TERMINATE_PROCESS);
    // A release label's major, minor and patch versions.
    private static final Pattern RELEASE_VERSION = Pattern.compile("emr-(\\d{1,6})\\.(\\d{1,6})\\.(\\d{1,6})");
    private static final int MAX_PORT = 65_535;
    // The AWS default: block public access enabled in every Region, with port 22 as an exception.
    private static final String DEFAULT_BLOCK_PUBLIC_ACCESS =
            "{\"BlockPublicSecurityGroupRules\":true,"
                    + "\"PermittedPublicSecurityGroupRuleRanges\":[{\"MinRange\":22,\"MaxRange\":22}]}";
    private final String defaultReleaseLabel;
    // Floci's own address, which GetSessionEndpoint's endpoint is on.
    private final String baseUrl;

    /**
     * When the service next brings a cluster up to date by itself, and where it then sends the events
     * that queued; a test runs both when it chooses.
     */
    interface Wakeups {

        void at(Instant due, Runnable task);

        /** Sends a wakeup's events, by default on the wakeup's own thread. */
        default void deliver(Runnable delivery) {
            delivery.run();
        }

        /** Runs what a wakeup asks of Docker, by default on the wakeup's own thread. */
        default void probe(Runnable probe) {
            probe.run();
        }

        /** How many of what wakeups ask of Docker run at once on {@link #timer}'s threads; the rest wait their turn. */
        int PROBE_THREADS = 4;

        default void close() {
        }

        /**
         * Wakeups on a daemon thread, each at its time by {@code clock}, and their events sent on another,
         * in the order they queued: a rule's target can take seconds to answer, and no cluster's change
         * waits for it. What they ask of Docker runs on threads of its own, for the same reason.
         */
        static Wakeups timer(Clock clock) {
            ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(
                    Thread.ofPlatform().daemon().name("emr-lifecycle").factory());
            ExecutorService deliveries = Executors.newSingleThreadExecutor(
                    Thread.ofPlatform().daemon().name("emr-events").factory());
            ExecutorService probes = Executors.newFixedThreadPool(PROBE_THREADS,
                    Thread.ofPlatform().daemon().name("emr-probe-", 0).factory());
            return new Wakeups() {
                @Override
                public void at(Instant due, Runnable task) {
                    long delay = Math.max(0, Duration.between(clock.instant(), due).toMillis());
                    executor.schedule(task, delay, TimeUnit.MILLISECONDS);
                }

                @Override
                public void deliver(Runnable delivery) {
                    deliveries.execute(delivery);
                }

                @Override
                public void probe(Runnable probe) {
                    probes.execute(probe);
                }

                @Override
                public void close() {
                    executor.shutdownNow();
                    deliveries.shutdownNow();
                    probes.shutdownNow();
                }
            };
        }
    }

    // The Studios, whose ARNs and tags this service answers for too, as IAM asks one service per namespace; looked up
    // as they are needed, and absent in a test that builds this service itself.
    @Inject
    Provider<EmrStudioService> studios;

    // The notebook executions, whose tags this service answers for too; looked up as they are needed.
    @Inject
    Provider<EmrNotebookExecutionService> notebookExecutions;

    @Inject
    public EmrService(StorageFactory storageFactory, EmulatorConfig config, RegionResolver regionResolver,
                      EmrEventPublisher eventPublisher, EmrServerlessSparkRunner sparkRunner,
                      EmrBootstrapRunner bootstrapRunner, EmrClusterStorage clusterStorage,
                      EmrReleaseImages releaseImages, IamService iamService, SparkConnectProxy proxy,
                      EmrAutomaticScaling automaticScaling) {
        this(storageFactory, config, regionResolver, eventPublisher, Clock.systemUTC(),
                Wakeups.timer(Clock.systemUTC()),
                RUNNER_DOCKER.equalsIgnoreCase(config.services().emr().runnerMode()) ? sparkRunner : null,
                RUNNER_DOCKER.equalsIgnoreCase(config.services().emr().runnerMode()) ? bootstrapRunner : null,
                RUNNER_DOCKER.equalsIgnoreCase(config.services().emr().runnerMode()) ? clusterStorage : null,
                RUNNER_DOCKER.equalsIgnoreCase(config.services().emr().runnerMode()) ? releaseImages : null,
                Executors.newCachedThreadPool(Thread.ofPlatform().daemon().name("emr-step-", 0).factory()),
                iamService,
                new SessionServers(SessionServers.Kind.SPARK_CONNECT,
                        RUNNER_DOCKER.equalsIgnoreCase(config.services().emr().runnerMode()) ? sparkRunner : null,
                        Executors.newCachedThreadPool(Thread.ofPlatform().daemon().name("emr-session-", 0).factory()),
                        SessionServers.checkThread("emr-session-checks"), SessionServers.sparkConnectProbe(proxy),
                        Clock.systemUTC()), automaticScaling);
    }

    EmrService(StorageFactory storageFactory, EmulatorConfig config, RegionResolver regionResolver,
               EmrEventPublisher eventPublisher, Clock clock, Wakeups wakeups, EmrAutomaticScaling automaticScaling) {
        this(storageFactory, config, regionResolver, eventPublisher, clock, wakeups, null, null, null, null,
                Runnable::run, null, automaticScaling);
    }

    EmrService(StorageFactory storageFactory, EmulatorConfig config, RegionResolver regionResolver,
               EmrEventPublisher eventPublisher, Clock clock, Wakeups wakeups, SparkJobRunner sparkRunner,
               BootstrapRunner bootstrapRunner, ClusterStorage clusterStorage, ReleaseImages releaseImages,
               Executor stepExecutor, IamService iamService, EmrAutomaticScaling automaticScaling) {
        this(storageFactory, config, regionResolver, eventPublisher, clock, wakeups, sparkRunner, bootstrapRunner,
                clusterStorage, releaseImages, stepExecutor, iamService,
                new SessionServers(SessionServers.Kind.SPARK_CONNECT, sparkRunner, stepExecutor, null,
                        (host, port) -> "not probed", clock), automaticScaling);
    }

    EmrService(StorageFactory storageFactory, EmulatorConfig config, RegionResolver regionResolver,
               EmrEventPublisher eventPublisher, Clock clock, Wakeups wakeups, SparkJobRunner sparkRunner,
               BootstrapRunner bootstrapRunner, ClusterStorage clusterStorage, ReleaseImages releaseImages,
               Executor stepExecutor, IamService iamService, SessionServers sessionServers,
               EmrAutomaticScaling automaticScaling) {
        this.sessionServers = sessionServers;
        this.automaticScaling = Objects.requireNonNull(automaticScaling, "automaticScaling");
        for (int i = 0; i < scalingLocks.length; i++) {
            scalingLocks[i] = new Object();
        }
        this.clusterStore = storageFactory.create("emr", "emr-clusters.json",
                new TypeReference<Map<String, EmrCluster>>() {});
        this.sessionStore = storageFactory.create("emr", "emr-sessions.json",
                new TypeReference<Map<String, EmrSession>>() {});
        this.secConfigStore = storageFactory.create("emr", "emr-security-configs.json",
                new TypeReference<Map<String, SecurityConfiguration>>() {});
        this.blockPublicAccessStore = storageFactory.create("emr", "emr-block-public-access.json",
                new TypeReference<Map<String, EmrBlockPublicAccess>>() {});
        this.regionResolver = regionResolver;
        migrateLegacySecurityConfigurations();
        this.eventPublisher = eventPublisher;
        this.defaultReleaseLabel = config.services().emr().defaultReleaseLabel();
        this.baseUrl = config.effectiveBaseUrl();
        this.sparkRunner = sparkRunner;
        this.bootstrapRunner = bootstrapRunner;
        this.clusterStorage = clusterStorage;
        this.releaseImages = releaseImages;
        this.stepExecutor = stepExecutor;
        this.iamService = iamService;
        this.imageTemplate = config.services().emr().imageTemplate().orElse(null);
        this.hiveImageTemplate = config.services().emr().hiveImageTemplate().orElse(null);
        this.dockerNetwork = config.services().emr().dockerNetwork().orElse(null);
        this.pigEnabled = config.services().emr().pig().enabled();
        this.sqoopEnabled = config.services().emr().sqoop().enabled();
        this.hbaseEnabled = config.services().emr().hbase().enabled();
        this.phoenixEnabled = config.services().emr().phoenix().enabled();
        this.livyEnabled = config.services().emr().livy().enabled();
        this.zeppelinEnabled = config.services().emr().zeppelin().enabled();
        this.oozieEnabled = config.services().emr().oozie().enabled();
        this.hueEnabled = config.services().emr().hue().enabled();
        this.hueImage = config.services().emr().hue().image();
        this.hueMemoryMb = config.services().emr().hue().memoryMb();
        this.jupyterHubEnabled = config.services().emr().jupyterhub().enabled();
        this.jupyterHubImage = config.services().emr().jupyterhub().image();
        this.jupyterHubMemoryMb = config.services().emr().jupyterhub().memoryMb();
        this.flinkEnabled = config.services().emr().flink().enabled();
        this.flinkImageTemplate = config.services().emr().flink().imageTemplate();
        this.serverProbes = livyEnabled || zeppelinEnabled || oozieEnabled
                ? HttpProbes.client(SERVER_PROBE_TIMEOUT) : null;
        this.livyServers = new ClusterServers(EmrLivy.APPLICATION, "livy", "/version", this::withLivy,
                this::livyLaunch, this::livyTls);
        this.zeppelinServers = new ClusterServers(EmrZeppelin.APPLICATION, "zeppelin", EmrZeppelin.PROBE_PATH,
                this::withZeppelin, this::zeppelinLaunch, this::zeppelinHttps);
        this.oozieServers = new ClusterServers(EmrOozie.APPLICATION, "oozie", EmrOozie.PROBE_PATH, this::withOozie,
                this::oozieLaunch, this::oozieHttps);
        this.hiveServers = new ClusterServers(EmrHiveServer2.APPLICATION, "hiveserver2", null,
                this::withHiveServer2, this::hiveServerLaunch);
        this.iamEnforced = config.services().iam().enforcementEnabled();
        Map<EmrQueryEngine, EngineSettings> engines = new LinkedHashMap<>();
        EmulatorConfig.EmrTrinoConfig trino = config.services().emr().trino();
        if (trino.enabled()) {
            engines.put(EmrTrino.ENGINE, new EngineSettings(trino.image(), trino.memoryMb(), trino.maxWorkers(),
                    trino.workerMemoryMb()));
        }
        EmulatorConfig.EmrPrestoConfig presto = config.services().emr().presto();
        if (presto.enabled()) {
            engines.put(EmrPresto.ENGINE, new EngineSettings(presto.image(), presto.memoryMb(), presto.maxWorkers(),
                    presto.workerMemoryMb()));
        }
        this.engineSettings = Collections.unmodifiableMap(engines);
        this.nodeManager = new ClusterStorage.Yarn(config.services().emr().yarnNodeMemoryMb(),
                config.services().emr().yarnNodeVcores());
        this.maxWorkerNodes = config.services().emr().yarnMaxWorkerNodes();
        this.lifecycle = new EmrClusterLifecycle(config.services().emr().clusterStartupDelaySeconds(),
                config.services().emr().stepDurationSeconds(),
                config.services().emr().clusterTerminationDelaySeconds(), eventPublisher,
                sparkRunner != null ? new ContainerSteps() : null,
                bootstrapRunner != null ? new ContainerBootstrap() : null, new EmrClusterLifecycle.OtherWork() {
                    @Override
                    public Instant endsAt(EmrCluster cluster) {
                        return otherWorkEndsAt(cluster);
                    }

                    @Override
                    public Instant foundIdleAt(EmrCluster cluster) {
                        return idleFoundAt(cluster);
                    }
                });
        this.clock = clock;
        this.wakeups = wakeups;
        // Before any step of this process can start, the next step a restarted cluster's wakeup below starts
        // included: a driver an earlier process left belongs to a step read as FAILED, and the sweep removes
        // every driver of this deployment it finds.
        if (sparkRunner != null && config.services().emr().reconcileContainersOnStartup()) {
            sparkRunner.removeLeftoverDrivers(SERVICE);
        }
        // After a restart, a stored cluster with a change still to come wakes the service as before, and one
        // with a step a container ran, or bootstrap actions, which no thread runs any more, wakes it at once to
        // fail them. The images bootstrap left for clusters that are gone, or have ended, go first: a wakeup
        // runs on the timer's thread, and a cluster it moved on could keep an image the sweep never knew of. The
        // storage of the clusters that are gone, or have ended, goes then too.
        Set<String> imagesInUse = new HashSet<>();
        Set<String> clustersUp = new HashSet<>();
        List<Runnable> wakeAtStart = new ArrayList<>();
        for (AccountAwareStorageBackend.AccountEntry<EmrCluster> entry
                : clusterStore.scanAllAccountEntries(k -> true)) {
            EmrCluster cluster = entry.value();
            boolean interrupted = cluster.getSteps().stream().anyMatch(this::leftByARestart)
                    || bootstrapRunner != null && bootstrapsInContainer(cluster);
            // Work on it that a thread of the earlier process ran, a notebook's run or a session's server, ended with
            // that process; its sessions are settled at once, so one whose server it ran ends now, not when read.
            if (!cluster.getWorkRunning().isEmpty()) {
                cluster.getWorkRunning().clear();
                cluster.setWorkEndedAt(EmrClusterLifecycle.latest(cluster.getWorkEndedAt(), now()));
                AccountAwareStorageBackend.putInAccount(clusterStore, entry.accountId(), entry.key(), cluster);
            }
            if (cluster.isSessionEnabled() && !EmrClusterLifecycle.isTerminated(cluster.getState())) {
                wakeAtStart.add(() -> settleSessionsAt(entry.accountId(), cluster.getId(), regionOf(cluster)));
            }
            // A resize whose nodes a thread of the earlier process was bringing to its sizes is taken up again.
            if (EmrClusterLifecycle.resizes(cluster)) {
                wakeAtStart.add(() -> resumeResizeAt(entry.accountId(), cluster.getId(), regionOf(cluster),
                        clock.instant()));
            }
            // A waiting cluster with an AutoTerminationPolicy works out its end in its own account, as its sessions
            // are.
            boolean idleTimed = EmrClusterLifecycle.WAITING.equals(cluster.getState())
                    && cluster.getAutoTerminationPolicy() != null;
            Instant due = interrupted || idleTimed ? clock.instant() : lifecycle.nextChange(cluster, regionOf(cluster));
            if (due != null) {
                wakeAtStart.add(() -> wakeAt(entry.accountId(), cluster, due));
            }
            if (cluster.getBootstrapImage() != null && !EmrClusterLifecycle.isTerminated(cluster.getState())) {
                imagesInUse.add(cluster.getBootstrapImage());
            }
            if (!EmrClusterLifecycle.isTerminated(cluster.getState())) {
                imagesInUse.addAll(cluster.getNodeBootstrapImages().values());
            }
            if (!EmrClusterLifecycle.isTerminated(cluster.getState())) {
                clustersUp.add(cluster.getId());
            } else {
                // What its groups' policies attached may outlive it, where the process ended before taking it down.
                cluster.getInstanceGroups().stream().filter(group -> group.getAutoScalingPolicy() != null)
                        .forEach(group -> scalingChecks.add(new ScalingCheck(entry.accountId(), regionOf(cluster),
                                cluster.getId(), group.getId())));
            }
        }
        Set<String> histories = historiesKept();
        if (bootstrapRunner != null && config.services().emr().reconcileContainersOnStartup()) {
            bootstrapRunner.removeImages(imagesInUse);
        }
        if (clusterStorage != null && config.services().emr().reconcileContainersOnStartup()) {
            clusterStorage.removeAllBut(clustersUp);
            clusterStorage.removeHistoriesBut(histories);
        }
        wakeAtStart.forEach(Runnable::run);
        deliverQueuedScaling();
    }

    // A normal-scoped bean is built on first use, so without this a cluster left mid-change by a restart
    // would not move on, nor send its events, until the next EMR call.
    void onStart(@Observes StartupEvent ignored) {
        LOG.debugv("EMR service ready");
    }

    @PreDestroy
    void shutdown() {
        wakeups.close();
        if (stepExecutor instanceof ExecutorService executor) {
            executor.shutdownNow();
        }
        sessionServers.shutdown();
        if (serverProbes != null) {
            serverProbes.shutdownNow();
        }
    }

    /**
     * A reset's or a shutdown's teardown has begun: a step handed to its thread before it, whose driver the runner's
     * teardown cannot stop yet, starts no HDFS and no driver after it, as its progress reads it, but stops as a
     * stopped driver does. This runs before the teardowns that stop containers.
     */
    @Override
    public synchronized void stopManagedContainers() {
        teardowns.incrementAndGet();
        tornDown = true;
    }

    /** A reset is over: steps and bootstraps are handed to threads again. */
    @Override
    public synchronized void afterReset() {
        tornDown = false;
    }

    @Override
    public int teardownOrder() {
        return -1;
    }

    /**
     * A reset has begun: the steps' and bootstraps' threads from before it write nothing more, so the storage
     * wipe that follows leaves none of their clusters behind, and the images bootstrap left, and the clusters'
     * own storage, go with them. Its teardown has already stopped their containers.
     */
    @Override
    public synchronized void beforeReset() {
        generation++;
        looksDue.clear();
        lastLooks.clear();
        idleLooks.clear();
        unansweredLooks.clear();
        interfacesUsed.clear();
        executing.clear();
        bootstrapping.clear();
        clusterRuns.clear();
        livyServers.clear();
        zeppelinServers.clear();
        oozieServers.clear();
        hiveServers.clear();
        lastResizes.clear();
        sessionServers.reset();
        if (bootstrapRunner != null) {
            bootstrapRunner.removeImages(Set.of());
        }
        if (clusterStorage != null) {
            clusterStorage.removeAllBut(Set.of());
            clusterStorage.removeHistoriesBut(Set.of());
        }
    }

    @Override
    public void clear() {
        // The clusters live in storage, which the reset has already wiped.
    }

    // ──────────────────────────── Cluster lifecycle ────────────────────────────

    public EmrCluster runJobFlow(EmrCluster cluster, String region) {
        return call(() -> {
            // Only a missing Name fails AWS's framework validation: the member is REQUIRED but its
            // constraint is len=[0..256], so an explicit empty string is accepted by real EMR.
            if (cluster.getName() == null) {
                throw SmithyValidationErrors.validationException(SmithyValidationErrors.notNull("name"));
            }
            // "The RunJobFlow request can contain InstanceFleets parameters or InstanceGroups parameters, but not
            // both", as "instance fleets and instance groups cannot coexist in a cluster".
            if (!cluster.getInstanceGroups().isEmpty() && !cluster.getInstanceFleets().isEmpty()) {
                throw new AwsException("ValidationException", "The RunJobFlow request can contain InstanceFleets"
                        + " parameters or InstanceGroups parameters, but not both.", 400);
            }
            checkGivenPolicies(cluster, cluster.getInstanceGroups());
            if (outOfStepConcurrencyRange(cluster.getStepConcurrencyLevel())) {
                throw new AwsException("ValidationException",
                        stepConcurrencyOutOfRange(cluster.getStepConcurrencyLevel()), 400);
            }
            // Each of its steps is PENDING as it starts.
            if (cluster.getSteps().size() > MAX_ACTIVE_STEPS) {
                throw new AwsException("ValidationException", tooManyActiveSteps(cluster.getSteps().size()), 400);
            }
            // A security configuration of the cluster's Region is created first and named here; no source gives
            // AWS's answer for one that is not there, so the code is RunJobFlow's own for its input and the wording
            // that of the other calls.
            if (cluster.getSecurityConfiguration() != null
                    && secConfigStore.get(securityConfigurationKey(region, cluster.getSecurityConfiguration()))
                    .isEmpty()) {
                throw new AwsException("ValidationException",
                        noSecurityConfiguration(cluster.getSecurityConfiguration()).getMessage(), 400);
            }
            Optional<JsonNode> security = securityConfigurationJson(region, cluster.getSecurityConfiguration());
            checkKerberos(security.orElseGet(SNAPSHOT_MAPPER::createObjectNode), cluster);
            // A security configuration applies to the cluster as it is created: deleting or reusing its name later
            // changes nothing about the cluster.
            cluster.setRuntimeRoleEnabled(runtimeRoleEnabled(region, cluster.getSecurityConfiguration()));
            cluster.setImdsV2Only(imdsV2Only(region, cluster.getSecurityConfiguration()));
            String id = "j-" + randomId(13);
            cluster.setId(id);
            cluster.setRegion(region);
            cluster.setClusterArn(regionResolver.buildArn("elasticmapreduce", region, "cluster/" + id));
            if (cluster.getReleaseLabel() == null) {
                cluster.setReleaseLabel(defaultReleaseLabel);
            }
            cluster.setSecurityConfigurations(security.map(json -> encryptionConfigurations(json,
                    cluster.getReleaseLabel(), primaryHoldsCertificates(cluster)
                            && runningEngineOf(cluster) != EmrPresto.ENGINE))
                    .orElse(null));
            cluster.setTlsCertificates(security.map(EmrService::pemCertificates).orElse(null));
            // RunJobFlow "uses the latest validated Amazon Linux release" where none is asked for, and DescribeCluster
            // shows it: the latest its release lists, or none where Floci's catalog lists none for it.
            if (cluster.getOsReleaseLabel() == null) {
                cluster.setOsReleaseLabel(EmrReleaseCatalog.release(cluster.getReleaseLabel())
                        .map(EmrReleaseCatalog.Release::osReleases).filter(labels -> !labels.isEmpty())
                        .map(List::getFirst).orElse(null));
            }
            cluster.setInstanceCollectionType(cluster.getInstanceFleets().isEmpty()
                    ? "INSTANCE_GROUP" : "INSTANCE_FLEET");
            cluster.setAutoTerminate(!cluster.isKeepJobFlowAliveWhenNoSteps());
            cluster.setMasterPublicDnsName(masterDnsName(region));
            // Their states and what runs of them follow the cluster's, from its start (see EmrClusterLifecycle).
            for (EmrInstanceGroup g : cluster.getInstanceGroups()) {
                g.setId("ig-" + randomId(13));
                resolveAutoScalingPolicy(g, id);
            }
            for (EmrInstanceFleet f : cluster.getInstanceFleets()) {
                f.setId("if-" + randomId(13));
            }
            cluster.setProvisionedCoreNodes(coreNodes(cluster));
            cluster.getSteps().forEach(step -> step.setId("s-" + randomId(13)));
            lifecycle.start(cluster, now(), region);
            if (cluster.getAutoTerminationPolicy() != null) {
                cluster.setAutoTerminationSince(cluster.getCreationDateTime());
            }
            store(cluster);
            queueScalingChecks(cluster);
            return cluster;
        });
    }

    /** The master node's private DNS name, derived from the region so a stored name never goes stale. */
    static String masterDnsName(String region) {
        return AwsRegions.ec2PrivateIpDnsName("10.0.0.1", region);
    }

    public EmrCluster describeCluster(String id) {
        return call(() -> snapshotOf(requireCluster(id)));
    }

    /**
     * The cluster of that id in the request's Region, as DescribeCluster gives it, or empty when there is none: what a
     * notebook execution or an application UI asks of the cluster it names, which may have gone since.
     */
    public Optional<EmrCluster> findDescribedCluster(String id) {
        return id == null ? Optional.empty() : call(() -> findCluster(id).map(EmrService::snapshotOf));
    }

    public List<EmrCluster> listClusters(String region, List<String> states,
                                          Instant createdAfter, Instant createdBefore) {
        return call(() -> {
            List<EmrCluster> result = new ArrayList<>();
            for (EmrCluster c : clusterStore.scan(k -> true)) {
                if (!region.equals(c.getRegion())) {
                    continue;
                }
                settle(c);
                if (states != null && !states.isEmpty() && !states.contains(c.getState())) {
                    continue;
                }
                Instant createdAt = c.getCreationDateTime();
                if (createdAt != null) {
                    createdAt = createdAt.truncatedTo(ChronoUnit.MILLIS);
                }
                if (createdAfter != null && (createdAt == null || !createdAt.isAfter(createdAfter))) {
                    continue;
                }
                if (createdBefore != null && (createdAt == null || !createdAt.isBefore(createdBefore))) {
                    continue;
                }
                result.add(snapshotOf(c));
            }
            return result;
        });
    }

    public void terminateJobFlows(List<String> ids) {
        // A request naming a protected cluster still terminates the others before it fails.
        run(() -> {
            // AWS terminates the unprotected clusters in the request and then fails it with a
            // ValidationException if any were termination protected.
            boolean anyProtected = false;
            for (String id : ids) {
                EmrCluster cluster = findCluster(id).orElse(null);
                if (cluster == null || isShutDown(cluster)) {
                    continue;
                }
                if (cluster.isTerminationProtected()) {
                    anyProtected = true;
                    continue;
                }
                lifecycle.terminate(cluster, EmrClusterLifecycle.USER_REQUEST, "Terminated by user request", now(),
                        regionOf(cluster));
                store(cluster);
            }
            if (anyProtected) {
                throw new AwsException("ValidationException",
                        "Could not shut down one or more job flows since they are termination protected.", 400);
            }
        });
    }

    public void setTerminationProtection(List<String> ids, boolean value) {
        run(() -> mutateClusters(ids, c -> c.setTerminationProtected(value)));
    }

    public void setVisibleToAllUsers(List<String> ids, boolean value) {
        run(() -> mutateClusters(ids, c -> c.setVisibleToAllUsers(value)));
    }

    public void setKeepJobFlowAliveWhenNoSteps(List<String> ids, boolean value) {
        run(() -> mutateClusters(ids, c -> {
            c.setKeepJobFlowAliveWhenNoSteps(value);
            c.setAutoTerminate(!value);
        }));
    }

    public void setUnhealthyNodeReplacement(List<String> ids, boolean value) {
        run(() -> mutateClusters(ids, c -> c.setUnhealthyNodeReplacement(value)));
    }

    public int modifyCluster(String id, Integer stepConcurrencyLevel) {
        return call(() -> {
            EmrCluster cluster = requireCluster(id);
            rejectShutDownCluster(cluster, EmrService::jobFlowShutDown);
            if (stepConcurrencyLevel != null && outOfStepConcurrencyRange(stepConcurrencyLevel)) {
                throw invalid(stepConcurrencyOutOfRange(stepConcurrencyLevel));
            }
            if (stepConcurrencyLevel != null) {
                cluster.setStepConcurrencyLevel(stepConcurrencyLevel);
                lifecycle.concurrencyChanged(cluster, now(), regionOf(cluster));
                store(cluster);
            }
            return cluster.getStepConcurrencyLevel();
        });
    }

    // ──────────────────────────── Steps ────────────────────────────

    public List<String> addJobFlowSteps(String clusterId, List<EmrStep> steps) {
        return call(() -> {
            // AWS's own wording for an unknown job flow here, not DescribeCluster's: a botocore ClientError
            // (raster-foundry/raster-foundry#352) and a CloudTrail record on AWS re:Post both show it.
            EmrCluster cluster = clusterId == null ? requireCluster(null) : findCluster(clusterId).orElseThrow(
                    () -> new AwsException("ValidationException", "Specified job flow ID does not exist.", 400));
            if (isShutDown(cluster)) {
                throw jobFlowShutDownValidation();
            }
            // "If a cluster's StepConcurrencyLevel is greater than 1, do not use AddJobFlowSteps to submit a step with
            // this parameter set to CANCEL_AND_WAIT or TERMINATE_CLUSTER. The step is not submitted and the action
            // fails with a message that the ActionOnFailure setting is not valid", and the guide: "You cannot add a
            // step with an ActionOnFailure other than CONTINUE while the step concurrency level of the cluster is
            // greater than 1". A step that names none takes TERMINATE_CLUSTER, as it is submitted, so it is refused
            // too.
            if (cluster.getStepConcurrencyLevel() > 1) {
                for (EmrStep step : steps) {
                    String action = step.getActionOnFailure() != null ? step.getActionOnFailure()
                            : EmrClusterLifecycle.DEFAULT_ACTION_ON_FAILURE;
                    if (!"CONTINUE".equals(action)) {
                        throw new AwsException("ValidationException", "The ActionOnFailure setting " + action
                                + " is not valid for a step added to a cluster whose StepConcurrencyLevel is greater"
                                + " than 1: only CONTINUE is.", 400);
                    }
                }
            }
            long active = cluster.getSteps().stream().filter(EmrService::activeStep).count() + steps.size();
            if (active > MAX_ACTIVE_STEPS) {
                throw new AwsException("ValidationException", tooManyActiveSteps(active), 400);
            }
            steps.forEach(step -> step.setId("s-" + randomId(13)));
            cluster.getSteps().addAll(steps);
            lifecycle.submit(cluster, steps, now(), regionOf(cluster));
            store(cluster);
            return steps.stream().map(EmrStep::getId).toList();
        });
    }

    public EmrStep describeStep(String clusterId, String stepId) {
        return call(() -> {
            EmrCluster cluster = snapshotOf(requireCluster(clusterId));
            return stepOf(cluster, stepId).orElseThrow(() -> new AwsException("InvalidRequestException",
                    "Step " + stepId + " does not exist.", 400));
        });
    }

    public List<EmrStep> listSteps(String clusterId, List<String> states, List<String> stepIds) {
        return call(() -> {
            EmrCluster cluster = snapshotOf(requireCluster(clusterId));
            List<EmrStep> result = new ArrayList<>();
            // AWS returns steps in reverse submission order (newest first).
            List<EmrStep> steps = cluster.getSteps();
            for (int i = steps.size() - 1; i >= 0; i--) {
                EmrStep step = steps.get(i);
                if (states != null && !states.isEmpty() && !states.contains(step.getState())) {
                    continue;
                }
                if (stepIds != null && !stepIds.isEmpty() && !stepIds.contains(step.getId())) {
                    continue;
                }
                result.add(step);
            }
            return result;
        });
    }

    public record CancelStepInfo(String stepId, String status, String reason) {}

    public List<CancelStepInfo> cancelSteps(String clusterId, List<String> stepIds) {
        return cancelSteps(clusterId, stepIds, null);
    }

    /**
     * Cancels the steps with {@code option}, SEND_INTERRUPT (the default, for null) or TERMINATE_PROCESS, the model's
     * StepCancellationOption ({@link EmrClusterLifecycle#cancel}).
     */
    public List<CancelStepInfo> cancelSteps(String clusterId, List<String> stepIds, String option) {
        if (option != null && !STEP_CANCELLATION_OPTIONS.contains(option)) {
            throw SmithyValidationErrors.validationException(
                    SmithyValidationErrors.notInEnum(option, "stepCancellationOption", STEP_CANCELLATION_OPTIONS));
        }
        boolean terminateProcess = TERMINATE_PROCESS.equals(option);
        return call(() -> {
            EmrCluster cluster = requireCluster(clusterId);
            // CancelSteps is "Available only in Amazon EMR versions 4.8.0 and later, excluding version 5.0.0".
            if (!cancelsSteps(cluster.getReleaseLabel())) {
                throw invalid("CancelSteps is available only in Amazon EMR versions 4.8.0 and later, excluding"
                        + " version 5.0.0, and cluster " + clusterId + " runs " + cluster.getReleaseLabel() + ".");
            }
            int most = releaseAtLeast(cluster.getReleaseLabel(), 7, 14, 0)
                    ? MAX_CANCELLED_STEPS_FROM_7_14 : MAX_CANCELLED_STEPS;
            if (stepIds.size() > most) {
                throw invalid("A CancelSteps request can cancel at most " + most + " steps on release "
                        + cluster.getReleaseLabel() + ", and this one names " + stepIds.size() + ".");
            }
            List<CancelStepInfo> result = new ArrayList<>();
            for (String stepId : stepIds) {
                EmrStep step = stepOf(cluster, stepId).orElse(null);
                String refusal = step == null ? "Step does not exist."
                        : lifecycle.cancel(cluster, step, now(), regionOf(cluster), terminateProcess);
                result.add(refusal == null
                        ? new CancelStepInfo(stepId, "SUBMITTED", null)
                        : new CancelStepInfo(stepId, "FAILED", refusal));
            }
            store(cluster);
            return result;
        });
    }

    // ──────────────────────────── Sessions ────────────────────────────

    /**
     * Starts a Spark Connect session on the cluster ({@link EmrSessions}), or, for a retry with the same client
     * request token, returns the one it started: "If you retry a request that completed successfully using the same
     * client request token, the service returns the original response", which said SUBMITTED. A retry is the same
     * request when it asks for the same session, whatever members it leaves at their defaults; a token reused for a
     * different one is refused, in Floci's own wording, as the model declares no conflict error. The answer is a copy
     * of the session, in the state StartSession reports.
     */
    public EmrSession startSession(String clusterId, EmrSessions.Request request) {
        EmrSessions.validate(request);
        return call(() -> {
            EmrCluster cluster = requireCluster(clusterId);
            List<EmrSession> sessions = settledSessions(cluster);
            String parameters = sessionParameters(cluster.getId(), request);
            EmrSession existing = EmrSessions.startedWithToken(sessions, request.clientRequestToken());
            if (existing != null) {
                if (!sameRequest(existing.getRequest(), parameters)) {
                    throw invalid("ClientRequestToken " + request.clientRequestToken()
                            + " was used with a different request.");
                }
                EmrSession original = sessionCopy(existing);
                original.setState(EmrSessions.SUBMITTED);
                return original;
            }
            EmrSessions.checkStartable(cluster, sessions, SNAPSHOT_MAPPER);
            String id = "is-" + randomId(13);
            long sequence = sessions.stream().mapToLong(EmrSession::getSequence).max().orElse(0) + 1;
            EmrSession session = EmrSessions.start(cluster, request, id,
                    regionResolver.buildArn("elasticmapreduce", regionOf(cluster),
                            CLUSTER_RESOURCE + cluster.getId() + SESSION_SEGMENT + id),
                    regionResolver.getAccountId(), now(), sequence, parameters);
            session.setContainerSession(runsSessionServers());
            saveSession(session);
            if (session.isContainerSession()) {
                launchSessionServer(cluster, session);
            }
            return sessionCopy(session);
        });
    }

    public EmrSession getSession(String clusterId, String sessionId) {
        return call(() -> {
            EmrCluster cluster = requireCluster(clusterId);
            return sessionCopy(EmrSessions.find(cluster, settledSessions(cluster), sessionId));
        });
    }

    /**
     * The cluster's sessions, "Newer sessions are returned first", filtered by {@code states}, at most
     * {@code maxResults} (1 to 100) to a page. A {@code nextToken} resumes only the listing it came from.
     */
    public PaginatedResult<EmrSession> listSessions(String clusterId, List<String> states, Integer maxResults,
                                                    String nextToken) {
        if (maxResults != null) {
            String violation = SmithyValidationErrors.outOfRange("maxResults", maxResults, 1,
                    EmrSessions.MAX_LIST_RESULTS);
            if (violation != null) {
                throw SmithyValidationErrors.validationException(violation);
            }
        }
        EmrSessions.validateStates(states);
        return call(() -> {
            EmrCluster cluster = requireCluster(clusterId);
            List<EmrSession> matching = settledSessions(cluster).stream()
                    .filter(session -> states == null || states.isEmpty() || states.contains(session.getState()))
                    .toList();
            String namespace = String.join("|", "ListSessions", cluster.getId(),
                    String.valueOf(states != null ? states : List.of()));
            // Newest first: the later of a cluster's sessions has the higher sequence.
            PaginatedResult<EmrSession> page = Pagination.paginate(matching,
                    session -> String.format("%020d", Long.MAX_VALUE - session.getSequence()),
                    maxResults != null ? maxResults : EmrSessions.MAX_LIST_RESULTS, nextToken, namespace,
                    token -> invalid("Invalid NextToken."));
            return new PaginatedResult<>(page.items().stream().map(EmrService::sessionCopy).toList(),
                    page.nextToken());
        });
    }

    /**
     * Terminates a session that has not ended: at once where no server runs for it, else TERMINATING until its server
     * has stopped ({@link EmrSessions#terminate}).
     */
    public EmrSession terminateSession(String clusterId, String sessionId) {
        return call(() -> {
            EmrCluster cluster = requireCluster(clusterId);
            EmrSession session = EmrSessions.find(cluster, settledSessions(cluster), sessionId);
            if (sessionServers.runs(session.getId())) {
                EmrSessions.terminating(session, now());
                saveSession(session);
                sessionServers.stop(session.getId());
            } else {
                EmrSessions.terminate(session, now());
                saveSession(session);
            }
            return sessionCopy(session);
        });
    }

    /**
     * Where a client connects to a session that has not ended, with a token that expires in an hour, as
     * "Authentication tokens expire after 1 hour". The endpoint is Floci's own address, where
     * {@link SparkConnectProxy} takes a call carrying the token on to the session's server: Spark Connect's
     * {@code sc://} URL holds a host and a port but no path, so the token names the session. AWS's connection string
     * adds the session's id as its {@code authorization} parameter, which the proxy drops. A session that is
     * TERMINATING is refused as one that has ended.
     */
    public SparkConnectEndpoint sessionEndpoint(String clusterId, String sessionId) {
        return call(() -> {
            EmrCluster cluster = requireCluster(clusterId);
            EmrSession session = EmrSessions.find(cluster, settledSessions(cluster), sessionId);
            EmrSessions.requireNotEnded(session);
            if (EmrSessions.TERMINATING.equals(session.getState())) {
                throw invalid("Session " + session.getId() + " has already ended.");
            }
            SparkConnectEndpoint endpoint = SparkConnectEndpoint.issue(baseUrl, "", now(),
                    EmrSessions.TOKEN_VALIDITY);
            sessionServers.grant(endpoint.authToken(), session.getId(), session.getAccountId(), regionOf(cluster),
                    endpoint.authTokenExpiresAt());
            return endpoint;
        });
    }

    /** Where a Spark Connect call carrying {@code token} goes: a session's server, {@link SessionServers}. */
    @Override
    public Optional<Route> route(String token) {
        return sessionServers.route(token, sessionOwner);
    }

    // Whether a session runs a Spark Connect server: in the docker runner mode, where its cluster has storage.
    private boolean runsSessionServers() {
        return sparkRunner != null && clusterStorage != null;
    }

    /** Whether {@link #runOnCluster} runs anything: in the docker runner mode, as steps run. */
    public boolean runsOnClusters() {
        return runsSessionServers();
    }

    /** What a command run on a cluster ({@link #runOnCluster}) tells its caller, and asks it, as its account. */
    public interface ClusterRun {

        /** The command's container runs. */
        void started();

        /**
         * The port the command listens on ({@link #runOnCluster(String, String, String, List, Map, Duration, int,
         * ClusterRun)}) is reachable from Floci at {@code host} and {@code port}, now its container runs; what listens
         * there may not be ready yet.
         */
        default void listening(String host, int port) {
        }

        /** The command has ended, as {@code outcome} says; the cluster's end stops it, which says it was stopped. */
        void ended(SparkJobRunner.Outcome outcome);

        /** Whether the run is past starting, or going on. */
        boolean cancelled();

        /** Whether the command is work that keeps its cluster from being idle for its AutoTerminationPolicy. */
        default boolean work() {
            return true;
        }
    }

    /**
     * Runs {@code command} on the cluster as a step's command runs, its {@code spark-submit} a YARN application there
     * with the cluster's Spark settings, as {@code runId}, with {@code environment}, as {@code role} (else the
     * cluster's instance profile), for at most {@code limit}, telling {@code run}. The cluster keeps its storage while
     * it runs, and its end stops it, as a reset's or a shutdown's teardown does. A command that cannot be handed to its
     * thread, its cluster shut down or a teardown begun, has ended before this returns, as stopped, or as one that
     * could not start. A notebook execution runs its notebook so.
     */
    public void runOnCluster(String clusterId, String runId, String role, List<String> command,
                             Map<String, String> environment, Duration limit, ClusterRun run) {
        runOnCluster(clusterId, runId, role, command, environment, limit, 0, run);
    }

    /**
     * {@link #runOnCluster(String, String, String, List, Map, Duration, ClusterRun)}, for a command that listens on
     * {@code listenPort} for Floci, which {@code run} is told where it reaches once the command's container runs
     * ({@link ClusterRun#listening}); none where it is 0. Such a command is a server of the cluster's, which runs on
     * its primary node, as on EMR, in the network namespace of the node's container, so that the cluster reaches it at
     * the node's name and its port, and the node publishes that port for Floci
     * ({@link ClusterStorage.Yarn#serverPorts}). A cluster's Livy server runs so.
     */
    public void runOnCluster(String clusterId, String runId, String role, List<String> command,
                             Map<String, String> environment, Duration limit, int listenPort, ClusterRun run) {
        runOnCluster(clusterId, runId, role, SparkJobRunner.Engine.SPARK, command, List.of(), environment, limit,
                listenPort, run);
    }

    // runOnCluster, the command run as engine's: as a step's Spark command, or as a Hive step's hive, with Floci's
    // settings, then arguments. A cluster's HiveServer2 runs so.
    private void runOnCluster(String clusterId, String runId, String role, SparkJobRunner.Engine engine,
                              List<String> command, List<String> arguments, Map<String, String> environment,
                              Duration limit, int listenPort, ClusterRun run) {
        CommandLaunch launch;
        try {
            launch = call(() -> commandLaunch(clusterId, runId, role, engine, command, arguments, environment, limit,
                    listenPort, run.work()));
        } catch (RuntimeException e) {
            run.ended(SparkJobRunner.Outcome.couldNotStart(reasonOf(e)));
            return;
        }
        if (launch == null) {
            run.ended(SparkJobRunner.Outcome.halted());
            return;
        }
        try {
            stepExecutor.execute(() -> runCommand(launch, run));
        } catch (RuntimeException e) {
            run.ended(SparkJobRunner.Outcome.couldNotStart(reasonOf(e)));
            forgetCommand(runId);
        }
    }

    // A command that runs no more no longer holds what its cluster kept, and work no longer keeps it from being idle.
    private void forgetCommand(String runId) {
        run(() -> {
            String clusterId = clusterRuns.remove(runId);
            if (clusterId != null) {
                clusterStore.get(clusterId).ifPresent(cluster -> {
                    if (cluster.getWorkRunning().remove(runId)) {
                        cluster.setWorkEndedAt(now());
                        store(cluster);
                    } else {
                        releaseEnded(cluster);
                    }
                });
            }
        });
    }

    /**
     * A command handed to its thread: its job, what sets its cluster up, its cluster, and the reset and the teardowns
     * it was handed off after.
     */
    private record CommandLaunch(SparkJobRunner.Job job, ClusterPreparation preparation, String clusterId,
                                 long launchedIn, long teardownsBefore) {
    }

    // A command's launch, under the service's lock, its cluster keeping its storage from now; null where the cluster
    // has shut down or a teardown has begun, which would stop it at once.
    private CommandLaunch commandLaunch(String clusterId, String runId, String role, SparkJobRunner.Engine engine,
                                        List<String> command, List<String> arguments,
                                        Map<String, String> environment, Duration limit, int listenPort,
                                        boolean work) {
        EmrCluster cluster = requireCluster(clusterId);
        if (tornDown || shutDownAt(cluster, now()) != null) {
            return null;
        }
        String accountId = regionResolver.getAccountId();
        String region = regionOf(cluster);
        OnCluster onCluster = onCluster(cluster, accountId, region, true);
        if (work) {
            cluster.getWorkRunning().add(runId);
        }
        clusterStore.put(cluster.getId(), cluster);
        String runRole = role != null ? role : instanceProfileRole(cluster, accountId);
        String configurations = primaryConfigurations(cluster);
        SparkJobRunner.Job job = (engine == SparkJobRunner.Engine.HIVE
                ? hiveJob(cluster, runId, accountId, region, onCluster.image(), runRole, arguments, command, limit,
                null, environment, onCluster.storage())
                : new SparkJobRunner.Job(SERVICE, runId, accountId, region,
                cluster.getReleaseLabel(), SparkJobRunner.Engine.SPARK, onCluster.image(), null, dockerNetwork,
                runRole, sparkDefaults(cluster, configurations), List.of(), command,
                limit, null, null, environment, List.of(), onCluster.storage(),
                EmrSparkSteps.coreSite(configurations, SNAPSHOT_MAPPER),
                EmrSparkSteps.sparkLog4j2(configurations, SNAPSHOT_MAPPER),
                EmrSparkSteps.mapredSite(configurations, SNAPSHOT_MAPPER),
                EmrSparkSteps.hadoopLog4j(configurations, SNAPSHOT_MAPPER),
                EmrSparkSteps.hadoopEnvironment(configurations, SNAPSHOT_MAPPER), null))
                .listeningOn(listenPort);
        if (listenPort > 0) {
            job = job.onPrimaryNode();
        }
        ClusterPreparation preparation = new ClusterPreparation(cluster.getId(), accountId, region,
                onCluster.releaseImage(), onCluster.hdfs(), onCluster.primary());
        clusterRuns.put(runId, cluster.getId());
        return new CommandLaunch(job, preparation, cluster.getId(), generation, teardowns.get());
    }

    // A run of Hive on a cluster, as runId, in its image, as role: runner, what runs in place of hive, after Floci's
    // settings, then arguments, for at most timeout, its logs in logFolder where it has one, with environment, on the
    // cluster's storage. A Hive step's hive runs so, and the cluster's HiveServer2.
    private SparkJobRunner.Job hiveJob(EmrCluster cluster, String runId, String accountId, String region, String image,
                                       String role, List<String> arguments, List<String> runner, Duration timeout,
                                       String logFolder, Map<String, String> environment,
                                       SparkJobRunner.Storage storage) {
        return new SparkJobRunner.Job(SERVICE, runId, accountId, region, cluster.getReleaseLabel(),
                SparkJobRunner.Engine.HIVE, image, null, dockerNetwork, role, Map.of(), arguments, runner, timeout,
                logFolder, null, environment, List.of(), storage, Map.of(), Map.of(), Map.of(), Map.of(), Map.of(),
                null);
    }

    private static String reasonOf(RuntimeException e) {
        return e.getMessage() != null ? e.getMessage() : e.toString();
    }

    /**
     * The web interfaces of a cluster's primary node an on-cluster application UI link opens, by port, those of them
     * that serve HTTPS, {@code tlsPorts}, and the name its daemons write into the links of their pages, the node's
     * private DNS name.
     */
    public record WebInterfaces(String primaryHost, Set<Integer> ports, Set<Integer> tlsPorts) {

        /** Web interfaces that serve HTTP alone. */
        public WebInterfaces(String primaryHost, Set<Integer> ports) {
            this(primaryHost, ports, Set.of());
        }
    }

    /**
     * The web interfaces Floci serves of a cluster's primary node, where it runs YARN there, in the docker runner
     * mode: its ResourceManager, its MapReduce JobHistory server, where the node works its NodeManager, on a cluster
     * with Spark its Spark History Server, and on one with Hadoop its YARN timeline server, and with Tez its Tez UI;
     * empty elsewhere. Those of YARN serve HTTPS, on their HTTPS ports, where the node's YARN does, and the JobHistory
     * server's, the Spark History Server's and the Tez UI where they do ({@link EmrClusterStorage#yarnHttps}, {@link
     * EmrClusterStorage#jobHistoryHttps}, {@link ClusterStorage.Yarn#sparkHistoryHttps}, {@link
     * ClusterStorage.Yarn#tezUiHttps}).
     */
    public Optional<WebInterfaces> webInterfaces(EmrCluster cluster) {
        if (!runsOnClusters() || !runsYarn(cluster)) {
            return Optional.empty();
        }
        ClusterStorage.Yarn yarn = yarnOf(cluster);
        Set<Integer> ports = new LinkedHashSet<>(List.of(EmrClusterStorage.RESOURCE_MANAGER_WEB_PORT,
                EmrClusterStorage.jobHistoryWebPort(yarn)));
        Set<Integer> yarnPorts = new LinkedHashSet<>(List.of(EmrClusterStorage.RESOURCE_MANAGER_WEB_PORT));
        if (yarn.primaryWorks()) {
            ports.add(EmrClusterStorage.nodeManagerWebPort(yarn));
            yarnPorts.add(EmrClusterStorage.nodeManagerWebPort(yarn));
        }
        if (yarn.sparkHistory()) {
            ports.add(EmrClusterStorage.sparkHistoryWebPort(yarn));
        }
        if (yarn.timelineServer()) {
            ports.add(EmrClusterStorage.TIMELINE_WEB_PORT);
            yarnPorts.add(EmrClusterStorage.TIMELINE_WEB_PORT);
        }
        if (yarn.tezUi()) {
            ports.add(EmrClusterStorage.TEZ_UI_PORT);
        }
        Set<Integer> tlsPorts = new LinkedHashSet<>();
        if (EmrClusterStorage.yarnHttps(yarn)) {
            tlsPorts.addAll(yarnPorts);
        }
        if (EmrClusterStorage.jobHistoryHttps(yarn)) {
            tlsPorts.add(EmrServerlessSparkRunner.JOB_HISTORY_HTTPS_PORT);
        }
        if (yarn.sparkHistoryHttps()) {
            tlsPorts.add(EmrServerlessSparkRunner.SPARK_HISTORY_HTTPS_PORT);
        }
        if (yarn.tezUiHttps()) {
            tlsPorts.add(EmrClusterStorage.TEZ_UI_PORT);
        }
        return Optional.of(new WebInterfaces(masterPrivateDnsName(cluster), Set.copyOf(ports), Set.copyOf(tlsPorts)));
    }

    /** Where Floci reaches a web interface's port on the cluster's primary node, once the node is ready. */
    public Optional<ContainerLifecycleManager.EndpointInfo> webInterface(String clusterId, int port) {
        return clusterStorage == null ? Optional.empty() : clusterStorage.webInterface(clusterId, port);
    }

    /**
     * A cluster's query engine as clients outside the cluster reach it: the cluster's account, Region, id and state,
     * the engine, the port it listens on, whether it serves HTTPS there, and why it does not run with the cluster's
     * configuration, null where it does ({@link EmrQueryEngine#refusal}).
     */
    public record QueryEngineCluster(String accountId, String region, String clusterId, String state,
                                     EmrQueryEngine engine, int port, boolean tls, String refusal) {

        /** One whose engine runs, over HTTP. */
        public QueryEngineCluster(String accountId, String region, String clusterId, String state,
                                  EmrQueryEngine engine, int port) {
            this(accountId, region, clusterId, state, engine, port, false, null);
        }
    }

    /**
     * The cluster of that id, whichever account and Region holds it, as the host clients reach its query engine at
     * names it ({@link EmrQueryEngine#address}); empty where there is none, or it runs no engine of Floci's. Looked up
     * by its id in each account that holds clusters, not by a scan, as every request to its engine asks.
     */
    public Optional<QueryEngineCluster> queryEngineCluster(String clusterId) {
        return locatedCluster(clusterId)
                .filter(located -> runsOnClusters() && clusterStorage.ownNetwork(dockerNetwork)
                        && queryEngineOf(located.cluster()) != null)
                .map(located -> {
                    EmrCluster cluster = located.cluster();
                    EmrQueryEngine engine = queryEngineOf(cluster);
                    Map<String, String> config = EmrSparkSteps.engineConfig(engine, primaryConfigurations(cluster),
                            SNAPSHOT_MAPPER);
                    boolean tls = serverTls(cluster, engine);
                    return new QueryEngineCluster(located.accountId(), located.region(), cluster.getId(),
                            cluster.getState(), engine, EmrQueryEngine.port(config, tls), tls, engine.refusal(config));
                });
    }

    /**
     * The cluster of that id, whichever account and Region holds it, as the host of its HBase's web interface names it
     * ({@link EmrHbaseRoutes}), at the master's web port its {@code hbase-site} names, refused where HBase does not run
     * with its classifications ({@link EmrHbase#refusal}), and with IAM enforcement on ({@link EmrHbase#UI_REFUSED});
     * empty where there is none, or it installs no HBase of Floci's.
     */
    Optional<EmrClusterHostRoutes.HostedCluster> hbaseCluster(String clusterId) {
        return locatedCluster(clusterId)
                .filter(located -> runsOnClusters() && clusterStorage.ownNetwork(dockerNetwork)
                        && installsFlociHbase(located.cluster()))
                .map(located -> {
                    EmrCluster cluster = located.cluster();
                    String notRun = hbaseRefusal(cluster);
                    return new EmrClusterHostRoutes.HostedCluster(located.accountId(), located.region(),
                            cluster.getId(), cluster.getState(),
                            EmrHbase.masterUiPort(EmrSparkSteps.hbaseSite(primaryConfigurations(cluster),
                                    SNAPSHOT_MAPPER)),
                            notRun != null ? String.format(EmrClusterHostRoutes.NOT_RUN, cluster.getId(),
                                    EmrHbase.APPLICATION, notRun)
                                    : iamEnforced ? String.format(EmrHbase.UI_REFUSED, cluster.getId()) : null);
                });
    }

    /**
     * The cluster of that id, whichever account and Region holds it, as the host of its Flink history server names it
     * ({@link EmrFlinkRoutes}), at the port its {@code flink-conf} gives it ({@link EmrFlink#historyWebPort}), refused
     * with IAM enforcement on ({@link EmrFlink#UI_REFUSED}); empty where there is none, or it runs no Flink of Floci's.
     */
    Optional<EmrClusterHostRoutes.HostedCluster> flinkCluster(String clusterId) {
        return locatedCluster(clusterId)
                .filter(located -> runsOnClusters() && clusterStorage.ownNetwork(dockerNetwork)
                        && withFlink(located.cluster()))
                .map(located -> {
                    EmrCluster cluster = located.cluster();
                    return new EmrClusterHostRoutes.HostedCluster(located.accountId(), located.region(),
                            cluster.getId(), cluster.getState(), EmrFlink.historyWebPort(
                                    EmrSparkSteps.flinkConf(primaryConfigurations(cluster), SNAPSHOT_MAPPER)),
                            iamEnforced ? String.format(EmrFlink.UI_REFUSED, cluster.getId()) : null);
                });
    }

    /**
     * The cluster of that id, whichever account and Region holds it, as the host of its Hue names it ({@link
     * EmrHueRoutes}), at the port its {@code hue-ini} gives it ({@link EmrHue#port}), over HTTPS where it serves it
     * ({@link EmrHue#https}), refused with IAM enforcement on ({@link EmrHue#UI_REFUSED}); empty where there is none,
     * or it runs no Hue of Floci's.
     */
    Optional<EmrClusterHostRoutes.HostedCluster> hueCluster(String clusterId) {
        return sidecarCluster(clusterId, this::withHue,
                cluster -> EmrHue.port(hueIni(cluster)), this::hueTls, EmrHue.UI_REFUSED);
    }

    /** Where Floci reaches the Hue of the cluster of that id on {@code port}, while its container runs. */
    public Optional<ContainerLifecycleManager.EndpointInfo> hueInterface(String clusterId, int port) {
        return sidecarInterface(clusterId, EmrHue.SIDECAR, port);
    }

    /**
     * The cluster of that id, whichever account and Region holds it, as the host of its JupyterHub names it ({@link
     * EmrJupyterHubRoutes}), at JupyterHub's port, over HTTPS, as it serves, with the self-signed certificate its
     * container makes ({@link EmrJupyterHub#ENTRYPOINT}), refused with IAM enforcement on ({@link
     * EmrJupyterHub#UI_REFUSED}); empty where there is none, or it runs no JupyterHub of Floci's.
     */
    Optional<EmrClusterHostRoutes.HostedCluster> jupyterHubCluster(String clusterId) {
        return sidecarCluster(clusterId, this::withJupyterHub, cluster -> EmrJupyterHub.PORT, cluster -> true,
                EmrJupyterHub.UI_REFUSED);
    }

    /** Where Floci reaches the JupyterHub of the cluster of that id on {@code port}, while its container runs. */
    public Optional<ContainerLifecycleManager.EndpointInfo> jupyterHubInterface(String clusterId, int port) {
        return sidecarInterface(clusterId, EmrJupyterHub.SIDECAR, port);
    }

    // The cluster of that id, whichever account and Region holds it, as the host of a server beside its primary node
    // names it, where it has that server, with, at the port port gives it, over HTTPS where tls says so, refused with
    // IAM enforcement on, for the reason refusal gives with the cluster's id.
    private Optional<EmrClusterHostRoutes.HostedCluster> sidecarCluster(String clusterId, Predicate<EmrCluster> with,
                                                                        ToIntFunction<EmrCluster> port,
                                                                        Predicate<EmrCluster> tls, String refusal) {
        return locatedCluster(clusterId)
                .filter(located -> runsOnClusters() && clusterStorage.ownNetwork(dockerNetwork)
                        && with.test(located.cluster()))
                .map(located -> {
                    EmrCluster cluster = located.cluster();
                    return new EmrClusterHostRoutes.HostedCluster(located.accountId(), located.region(),
                            cluster.getId(), cluster.getState(), port.applyAsInt(cluster), tls.test(cluster),
                            iamEnforced ? String.format(refusal, cluster.getId()) : null);
                });
    }

    // Where Floci reaches the server kind beside the primary node of the cluster of that id, on port, while its
    // container runs.
    private Optional<ContainerLifecycleManager.EndpointInfo> sidecarInterface(String clusterId, EmrSidecar kind,
                                                                             int port) {
        return clusterStorage == null ? Optional.empty() : clusterStorage.sidecarInterface(clusterId, kind, port);
    }

    /**
     * The cluster of that id, whichever account and Region holds it, as the host of its Phoenix Query Server names it
     * ({@link EmrPhoenixRoutes}), at the port its {@code hbase-site} and {@code phoenix-hbase-site} name, refused
     * where HBase does not run with its classifications ({@link EmrHbase#refusal}), and with IAM enforcement on ({@link
     * EmrPhoenix#SERVER_REFUSED}); empty where there is none, or it runs no Phoenix of Floci's.
     */
    Optional<EmrClusterHostRoutes.HostedCluster> phoenixCluster(String clusterId) {
        return locatedCluster(clusterId)
                .filter(located -> runsOnClusters() && clusterStorage.ownNetwork(dockerNetwork)
                        && phoenixEnabled && installsFlociHbase(located.cluster())
                        && EmrSparkSteps.installsPhoenix(located.cluster().getReleaseLabel(),
                                located.cluster().getApplications(), SNAPSHOT_MAPPER))
                .map(located -> {
                    EmrCluster cluster = located.cluster();
                    String configurations = primaryConfigurations(cluster);
                    String notRun = hbaseRefusal(cluster);
                    Map<String, String> site = new LinkedHashMap<>(EmrSparkSteps.hbaseSite(configurations,
                            SNAPSHOT_MAPPER));
                    site.putAll(EmrSparkSteps.phoenixSite(configurations, SNAPSHOT_MAPPER));
                    return new EmrClusterHostRoutes.HostedCluster(located.accountId(), located.region(),
                            cluster.getId(), cluster.getState(), EmrPhoenix.queryServerPort(site),
                            notRun != null ? String.format(EmrClusterHostRoutes.NOT_RUN, cluster.getId(),
                                    EmrPhoenix.APPLICATION, notRun)
                                    : iamEnforced ? String.format(EmrPhoenix.SERVER_REFUSED, cluster.getId()) : null);
                });
    }

    /**
     * The cluster of that id, whichever account and Region holds it, as the host of its Livy server names it ({@link
     * EmrLivyRoutes}), at the port its {@code livy-conf} names, refused with IAM enforcement on ({@link
     * EmrLivy#SERVER_REFUSED}), and, while it runs, where its server has ended, saying how; empty where there is none,
     * or it runs no Livy of Floci's.
     */
    Optional<EmrClusterHostRoutes.HostedCluster> livyCluster(String clusterId) {
        return livyServers.hostedCluster(clusterId, EmrLivy.SERVER_REFUSED, this::livyPort);
    }

    /**
     * Where Floci reaches the Livy server of the cluster of that id, in the account of the request, once it answers;
     * empty while none runs, or it is starting.
     */
    public Optional<ContainerLifecycleManager.EndpointInfo> livyInterface(String clusterId) {
        return livyServers.endpoint(clusterId);
    }

    /**
     * Starts the Livy server of the cluster of that id, in the account of the request, unless one runs or is starting
     * already, or the cluster runs no Livy of Floci's: a command on the cluster ({@link #runOnCluster}), with no time
     * limit, which the cluster's end stops. It is no work that keeps the cluster from being idle; its sessions' and
     * batches' YARN applications are. A cluster with Livy starts it as it becomes ready, and a client of its host
     * where none has run, after Floci restarts; the primary node it runs on, which it stops with, starts it again in
     * place of one that has stopped. One that has ended while its cluster runs, a {@code livy-conf} setting that
     * stops it for one, does not start again until a reconfiguration of the cluster's master group changes its
     * settings, and its host says how it ended. With IAM enforcement on, which its host refuses, none starts.
     */
    public void startLivyServer(String clusterId) {
        livyServers.start(clusterId);
    }

    // What runs the cluster's Livy server, as its primary node's configurations say.
    private ServerLaunch livyLaunch(EmrCluster cluster) {
        String configurations = primaryConfigurations(cluster);
        Map<String, String> livyConf = EmrSparkSteps.livyConf(configurations, SNAPSHOT_MAPPER);
        return new ServerLaunch(List.of(EmrLivy.COMMAND_FOLDER + "/" + EmrLivy.COMMAND_NAME),
                EmrLivy.environment(livyConf, EmrSparkSteps.livyEnvironment(configurations, SNAPSHOT_MAPPER),
                        EmrSparkSteps.livyLog4j(configurations, SNAPSHOT_MAPPER), masterPrivateDnsName(cluster),
                        livyTls(cluster)),
                EmrLivy.port(livyConf));
    }

    // Whether a cluster's Livy server serves HTTPS alone (EmrLivy.TLS_VARIABLE): it runs Floci's Livy, on a cluster
    // with YARN (withLivy), whose primary node, which the server runs on, holds the certificate files, whose key store
    // it serves with, and its in-transit encryption has PEM certificates, from emr-7.4.0.
    private boolean livyTls(EmrCluster cluster) {
        return withLivy(cluster) && pemTlsFrom(cluster, 7, 4, 0);
    }

    /**
     * The cluster of that id, whichever account and Region holds it, as the host of its Zeppelin server names it
     * ({@link EmrZeppelinRoutes}), at the port its {@code zeppelin-env} or {@code zeppelin-site} names, over HTTPS
     * where it serves it ({@link #zeppelinHttps}), refused with IAM enforcement on ({@link
     * EmrZeppelin#SERVER_REFUSED}), and, while it runs, where its server has ended, saying how; empty where there is
     * none, or it runs no Zeppelin of Floci's.
     */
    Optional<EmrClusterHostRoutes.HostedCluster> zeppelinCluster(String clusterId) {
        return zeppelinServers.hostedCluster(clusterId, EmrZeppelin.SERVER_REFUSED, this::zeppelinPort);
    }

    /**
     * Where Floci reaches the Zeppelin server of the cluster of that id, in the account of the request, once it
     * answers; empty while none runs, or it is starting.
     */
    public Optional<ContainerLifecycleManager.EndpointInfo> zeppelinInterface(String clusterId) {
        return zeppelinServers.endpoint(clusterId);
    }

    /**
     * Starts the Zeppelin server of the cluster of that id, in the account of the request, as {@link
     * #startLivyServer} starts a Livy server: a command on the cluster with no time limit, which is no work that keeps
     * the cluster from being idle, its Spark interpreter's YARN applications being; started as the cluster becomes
     * ready, by a client of its host where none has run, or with a primary node in place of one that has stopped, and
     * not again once it has ended while its cluster runs.
     */
    public void startZeppelinServer(String clusterId) {
        zeppelinServers.start(clusterId);
    }

    // What runs the cluster's Zeppelin server, as its primary node's configurations say.
    private ServerLaunch zeppelinLaunch(EmrCluster cluster) {
        String configurations = primaryConfigurations(cluster);
        return new ServerLaunch(List.of(EmrZeppelin.COMMAND_FOLDER + "/" + EmrZeppelin.COMMAND_NAME),
                EmrZeppelin.environment(EmrSparkSteps.sparkEnvironment(configurations, SNAPSHOT_MAPPER),
                        EmrSparkSteps.zeppelinEnvironment(configurations, SNAPSHOT_MAPPER),
                        EmrSparkSteps.zeppelinSite(configurations, SNAPSHOT_MAPPER), zeppelinTls(cluster)),
                zeppelinPort(cluster));
    }

    // Whether a cluster's Zeppelin server gets Floci's HTTPS settings (EmrZeppelin.TLS_SITE): it runs Floci's Zeppelin,
    // on a cluster with YARN (withZeppelin), whose primary node, which the server runs on, holds the certificate files,
    // whose key store it serves with, and its in-transit encryption has PEM certificates, from emr-7.3.0.
    private boolean zeppelinTls(EmrCluster cluster) {
        return withZeppelin(cluster) && pemTlsFrom(cluster, 7, 3, 0);
    }

    // Whether a cluster's Zeppelin server serves HTTPS, as its host and its readiness probe reach it: Floci's settings
    // (zeppelinTls), or the cluster's zeppelin-env or zeppelin-site, say so (EmrZeppelin#https).
    private boolean zeppelinHttps(EmrCluster cluster) {
        String configurations = primaryConfigurations(cluster);
        return withZeppelin(cluster) && EmrZeppelin.https(zeppelinTls(cluster),
                EmrSparkSteps.zeppelinEnvironment(configurations, SNAPSHOT_MAPPER),
                EmrSparkSteps.zeppelinSite(configurations, SNAPSHOT_MAPPER));
    }

    /**
     * The cluster of that id, whichever account and Region holds it, as the host of its Oozie server names it
     * ({@link EmrOozieRoutes}), at the port its {@code oozie-site} names, over HTTPS where it serves it ({@link
     * #oozieHttps}), refused with IAM enforcement on ({@link EmrOozie#SERVER_REFUSED}), and, while it runs, where its
     * server has ended, saying how; empty where there is none, or it runs no Oozie of Floci's.
     */
    Optional<EmrClusterHostRoutes.HostedCluster> oozieCluster(String clusterId) {
        return oozieServers.hostedCluster(clusterId, EmrOozie.SERVER_REFUSED, this::ooziePort);
    }

    /**
     * Where Floci reaches the Oozie server of the cluster of that id, in the account of the request, once it answers;
     * empty while none runs, or it is starting.
     */
    public Optional<ContainerLifecycleManager.EndpointInfo> oozieInterface(String clusterId) {
        return oozieServers.endpoint(clusterId);
    }

    /**
     * Starts the Oozie server of the cluster of that id, in the account of the request, as {@link #startLivyServer}
     * starts a Livy server: a command on the cluster with no time limit, which is no work that keeps the cluster from
     * being idle, its workflows' YARN applications being; started as the cluster becomes ready, by a client of its
     * host where none has run, or with a primary node in place of one that has stopped, and not again once it has
     * ended while its cluster runs.
     */
    public void startOozieServer(String clusterId) {
        oozieServers.start(clusterId);
    }

    // What runs the cluster's Oozie server, as its primary node's configurations say.
    private ServerLaunch oozieLaunch(EmrCluster cluster) {
        String configurations = primaryConfigurations(cluster);
        // On a cluster whose Hue runs, Hue acts for the user signed in to it, before the cluster's oozie-site.
        Map<String, String> oozieSite = new LinkedHashMap<>(runsHue(cluster) ? EmrOozie.proxyUser(EmrHue.USER)
                : Map.of());
        oozieSite.putAll(EmrSparkSteps.oozieSite(configurations, SNAPSHOT_MAPPER));
        return new ServerLaunch(List.of(EmrOozie.COMMAND_FOLDER + "/" + EmrOozie.COMMAND_NAME),
                EmrOozie.environment(EmrSparkSteps.sparkEnvironment(configurations, SNAPSHOT_MAPPER),
                        EmrSparkSteps.oozieEnvironment(configurations, SNAPSHOT_MAPPER), oozieSite,
                        cluster.getReleaseLabel(), masterPrivateDnsName(cluster), oozieTls(cluster)),
                ooziePort(cluster));
    }

    // Whether a cluster's Oozie server gets Floci's HTTPS settings (EmrOozie.TLS_SITE): it runs Floci's Oozie, on a
    // cluster with YARN (withOozie), whose primary node, which the server runs on, holds the certificate files, whose
    // key store it serves with, and its in-transit encryption has PEM certificates, from emr-7.3.0.
    private boolean oozieTls(EmrCluster cluster) {
        return withOozie(cluster) && pemTlsFrom(cluster, 7, 3, 0);
    }

    // Whether a cluster's Oozie server serves HTTPS, as its host, its readiness probe and Hue's Oozie editor reach it:
    // Floci's settings (oozieTls), or the cluster's oozie-site, say so (EmrOozie#https).
    private boolean oozieHttps(EmrCluster cluster) {
        return withOozie(cluster) && EmrOozie.https(oozieTls(cluster),
                EmrSparkSteps.oozieSite(primaryConfigurations(cluster), SNAPSHOT_MAPPER));
    }

    /**
     * Starts the HiveServer2 of the cluster of that id, in the account of the request, as {@link #startOozieServer}
     * starts an Oozie server: {@link EmrHiveServer2#COMMAND} as a Hive step's {@code hive} runs, with Floci's settings,
     * then the properties that let the cluster's servers act for their users ({@link #proxyUsers}), as on EMR it reads
     * the primary node's {@code core-site.xml} that has them, then the cluster's Hive classifications ({@link
     * EmrSparkSteps#hiveClassifications}), and its {@code hive-env}'s variables, listening at the port its {@code
     * hive-site} names. With IAM enforcement on none starts (see {@link ClusterServers#start}).
     */
    public void startHiveServer2(String clusterId) {
        hiveServers.start(clusterId);
    }

    // What runs the cluster's HiveServer2, as its primary node's configurations say.
    private ServerLaunch hiveServerLaunch(EmrCluster cluster) {
        String configurations = primaryConfigurations(cluster);
        List<String> arguments = new ArrayList<>(EmrServerlessSparkRunner.hiveSettings(proxyUsers(cluster)));
        arguments.addAll(EmrSparkSteps.hiveClassifications(configurations, SNAPSHOT_MAPPER));
        return new ServerLaunch(SparkJobRunner.Engine.HIVE, List.of(EmrHiveServer2.COMMAND), arguments,
                EmrHiveServer2.environment(EmrSparkSteps.hiveEnvironment(configurations, SNAPSHOT_MAPPER)),
                hiveServerPort(cluster));
    }

    // How a server a cluster runs ended of itself, as the message of its host completes it
    // (EmrClusterHostRoutes.NOT_RUN).
    private static String serverEnd(SparkJobRunner.Outcome outcome) {
        if (outcome.failure() != null) {
            String failure = outcome.failure().strip();
            return failure.endsWith(".") ? failure.substring(0, failure.length() - 1) : failure;
        }
        return outcome.exitCode() != null ? "its server exited with code " + outcome.exitCode()
                : "its server ended";
    }

    // What runs a cluster's server: the engine it runs as a command of, as a step's Spark or Hive runs, its command,
    // what follows Floci's settings where it runs as Hive's, the variables it runs with, and the port it listens on.
    private record ServerLaunch(SparkJobRunner.Engine engine, List<String> command, List<String> arguments,
                                Map<String, String> environment, int port) {

        // A command run as a step's Spark command runs.
        ServerLaunch(List<String> command, Map<String, String> environment, int port) {
            this(SparkJobRunner.Engine.SPARK, command, List.of(), environment, port);
        }
    }

    // A cluster's server: the run id of its command, the port it listens on, where Floci reaches it once its
    // container runs, what it was started with, and whether a reconfiguration stopped it, to start again once it ends.
    private static final class ClusterServer {

        private final String runId;
        private volatile int port;
        private volatile boolean tls;
        private volatile ContainerLifecycleManager.EndpointInfo endpoint;
        private volatile ServerLaunch launch;
        private volatile boolean replaced;

        private ClusterServer(String runId) {
            this.runId = runId;
        }
    }

    /**
     * The servers an application runs on the clusters that run it ({@code runs}), each a command on its cluster
     * ({@link #runOnCluster}), Livy's, Zeppelin's, Oozie's and HiveServer2: by account and cluster id, each from its
     * start until its command ends, and how each ended where it ended of itself while its cluster ran, after which none
     * starts again for it, as it would end again, a container each time a client asks, until a reconfiguration changes
     * what it starts with; one stopped with its primary node has not ended of itself, and starts again with the node in
     * its place. A server answers once a request to {@code probePath} gets an answer; one with none, HiveServer2, whose
     * Thrift no HTTP route carries, Floci never asks. Each starts as {@code launch} says for its cluster. A reset drops
     * both, which stops each server that still runs.
     */
    private final class ClusterServers {

        private final String application;
        private final String runPrefix;
        private final String probePath;
        private final Predicate<EmrCluster> runs;
        private final Function<EmrCluster, ServerLaunch> launch;
        private final Predicate<EmrCluster> tls;
        private final Map<String, ClusterServer> servers = new ConcurrentHashMap<>();
        private final AtomicLong count = new AtomicLong();
        private final Map<String, Ended> ends = new ConcurrentHashMap<>();

        private ClusterServers(String application, String runPrefix, String probePath, Predicate<EmrCluster> runs,
                               Function<EmrCluster, ServerLaunch> launch) {
            this(application, runPrefix, probePath, runs, launch, cluster -> false);
        }

        // One whose server serves HTTPS on a cluster where tls says so, which Floci takes the certificate of as it is.
        private ClusterServers(String application, String runPrefix, String probePath, Predicate<EmrCluster> runs,
                               Function<EmrCluster, ServerLaunch> launch, Predicate<EmrCluster> tls) {
            this.application = application;
            this.runPrefix = runPrefix;
            this.probePath = probePath;
            this.runs = runs;
            this.launch = launch;
            this.tls = tls;
        }

        // The cluster of that id, whichever account and Region holds it, at the port its server listens on, over HTTPS
        // where it serves it, refused with IAM enforcement on, and, while it runs, where its server has ended, saying
        // how.
        Optional<EmrClusterHostRoutes.HostedCluster> hostedCluster(String clusterId, String refused,
                                                                   ToIntFunction<EmrCluster> port) {
            return locatedCluster(clusterId)
                    .filter(located -> runsOnClusters() && runs.test(located.cluster()))
                    .map(located -> {
                        EmrCluster cluster = located.cluster();
                        Ended ended = EmrClusterLifecycle.RUNNING.equals(cluster.getState())
                                || EmrClusterLifecycle.WAITING.equals(cluster.getState())
                                ? ends.get(key(located.accountId(), cluster.getId())) : null;
                        return new EmrClusterHostRoutes.HostedCluster(located.accountId(), located.region(),
                                cluster.getId(), cluster.getState(), port.applyAsInt(cluster), tls.test(cluster),
                                iamEnforced ? String.format(refused, cluster.getId())
                                        : ended != null ? String.format(EmrClusterHostRoutes.NOT_RUN,
                                                cluster.getId(), application, ended.how()) : null);
                    });
        }

        // Where Floci reaches the server of the cluster of that id, in the account of the request, once it answers: at
        // its port on the primary node, which it runs on, as Floci reaches the node's web interfaces, joining the
        // cluster's network where Floci runs in a container; else, as on a node in a namespace the cluster's steps
        // share, where its run says it listens.
        Optional<ContainerLifecycleManager.EndpointInfo> endpoint(String clusterId) {
            ClusterServer server = servers.get(key(regionResolver.getAccountId(), clusterId));
            ContainerLifecycleManager.EndpointInfo listening = server != null ? server.endpoint : null;
            if (listening == null || serverProbes == null) {
                return Optional.empty();
            }
            ContainerLifecycleManager.EndpointInfo endpoint = clusterStorage.webInterface(clusterId, server.port)
                    .orElse(listening);
            String scheme = server.tls ? "https://" : "http://";
            String unanswered = HttpProbes.unanswered(serverProbes,
                    URI.create(scheme + endpoint.host() + ":" + endpoint.port() + probePath), SERVER_PROBE_TIMEOUT);
            if (unanswered != null) {
                LOG.debugv("The {0} server of EMR cluster {1} does not answer yet: {2}", application, clusterId,
                        unanswered);
                return Optional.empty();
            }
            return Optional.of(endpoint);
        }

        // Starts the server of the cluster of that id, in the account of the request, as launch says for the cluster,
        // unless one runs or is starting already, has ended, or the cluster runs none. With IAM enforcement on none
        // starts: its host refuses the ones Floci serves, and each runs as the cluster's instance profile, which a step
        // with a runtime role would act as through HiveServer2, whose clients Hive does not authenticate, where that
        // role's jobs "can't ... use the EC2 instance profile of the cluster" (Management Guide, "Runtime roles for
        // Amazon EMR steps").
        void start(String clusterId) {
            if (iamEnforced) {
                return;
            }
            String accountId = regionResolver.getAccountId();
            String key = key(accountId, clusterId);
            // Each request a starting server answers with a 503 asks again, and takes no run id.
            if (servers.containsKey(key) || ends.containsKey(key)) {
                return;
            }
            ClusterServer server = new ClusterServer(runPrefix + "-" + clusterId + "-" + count.incrementAndGet());
            if (servers.putIfAbsent(key, server) != null) {
                return;
            }
            EmrCluster cluster = findDescribedCluster(clusterId).orElse(null);
            if (cluster == null || !runs.test(cluster)) {
                servers.remove(key, server);
                return;
            }
            ServerLaunch command = launch.apply(cluster);
            server.port = command.port();
            server.tls = tls.test(cluster);
            server.launch = command;
            String region = regionOf(cluster);
            runOnCluster(clusterId, server.runId, null, command.engine(), command.command(), command.arguments(),
                    command.environment(), Duration.ZERO, command.port(), new ClusterRun() {
                        @Override
                        public void started() {
                            // Where it listens follows.
                        }

                        @Override
                        public void listening(String host, int port) {
                            server.endpoint = new ContainerLifecycleManager.EndpointInfo(host, port);
                        }

                        // One stopped, by its cluster's end or a reset, has not ended of itself; one a reconfiguration
                        // stopped starts again, as its cluster's account's, off the thread that ran it. Gone from
                        // the servers and its end kept in one step, which a refresh reads in one too.
                        @Override
                        public void ended(SparkJobRunner.Outcome outcome) {
                            String ended = outcome.stopped() ? null : serverEnd(outcome);
                            boolean replaced;
                            synchronized (ClusterServers.this) {
                                if (!servers.remove(key, server)) {
                                    return;
                                }
                                replaced = server.replaced;
                                if (!replaced && ended != null) {
                                    ends.put(key, new Ended(ended, command));
                                }
                            }
                            if (replaced) {
                                restart(clusterId, accountId, region);
                            } else if (ended != null) {
                                LOG.warnv("The {0} server of EMR cluster {1} has ended, and does not start again until"
                                        + " its settings change: {2}", application, clusterId, ended);
                            }
                        }

                        // One a reconfiguration has replaced, which never starts where it has not started yet.
                        @Override
                        public boolean cancelled() {
                            return server.replaced;
                        }

                        @Override
                        public boolean work() {
                            return false;
                        }
                    });
        }

        // Starts the server of the cluster of that id, in the account of the request, again where what it would start
        // with now is not what it runs with, a reconfiguration of the cluster's primary node having changed it, as
        // "Amazon EMR restarts the applications to allow the new configurations to take effect" (Release Guide,
        // "Reconfigure an instance group in a running cluster"): its command is stopped, and it starts once that has
        // ended. One that has ended of itself starts again where what it would start with has changed, as a
        // reconfiguration can mend a setting that ended it; one that runs as it would start, or is starting, stays.
        void refresh(String clusterId) {
            if (iamEnforced) {
                return;
            }
            String accountId = regionResolver.getAccountId();
            String key = key(accountId, clusterId);
            EmrCluster cluster = findDescribedCluster(clusterId).orElse(null);
            if (cluster == null || !runs.test(cluster)) {
                return;
            }
            ServerLaunch now = launch.apply(cluster);
            boolean endedChanged = false;
            ClusterServer replaced = null;
            synchronized (this) {
                Ended ended = ends.get(key);
                ClusterServer server = servers.get(key);
                if (ended != null) {
                    endedChanged = !now.equals(ended.launch()) && ends.remove(key, ended);
                } else if (server != null && !now.equals(server.launch)) {
                    // One still starting, whose launch may have been read before the reconfiguration, is replaced too:
                    // it is cancelled before it runs, or stopped once it does, and starts again either way.
                    server.replaced = true;
                    replaced = server;
                }
            }
            if (endedChanged) {
                restart(clusterId, accountId, regionOf(cluster));
            } else if (replaced != null) {
                LOG.infov("EMR cluster {0} restarts its {1} server, whose configurations have changed", clusterId,
                        application);
                stopOnCluster(replaced.runId);
            }
        }

        // Starts the server of the cluster of that id in its account and Region, off the caller's thread; one the
        // executor refuses, as Floci shuts down, does not.
        private void restart(String clusterId, String accountId, String region) {
            try {
                stepExecutor.execute(() -> RequestScopes.runAs(accountId, region, () -> start(clusterId)));
            } catch (RejectedExecutionException e) {
                LOG.warnv(e, "Could not start the {0} server of EMR cluster {1} again: {2}", application, clusterId,
                        e.getMessage());
            }
        }

        // What its servers and their ends are kept by: the account and the cluster's id.
        private static String key(String accountId, String clusterId) {
            return accountId + "/" + clusterId;
        }

        void clear() {
            servers.clear();
            ends.clear();
        }
    }

    // How a server ended of itself, as its host says, and what it had been started with.
    private record Ended(String how, ServerLaunch launch) {
    }

    // A cluster with the account and Region that hold it.
    private record LocatedCluster(String accountId, String region, EmrCluster cluster) {
    }

    // The cluster of that id, whichever account and Region holds it, as the host of an application of its own names
    // it. Looked up by its id in each account that holds clusters, not by a scan, as every request to such a host asks.
    private Optional<LocatedCluster> locatedCluster(String clusterId) {
        AccountAwareStorageBackend.AccountEntry<EmrCluster> entry = call(() -> clusterStore
                .findAllAccountEntries(clusterId).stream().findFirst().orElse(null));
        if (entry == null || entry.value().getRegion() == null) {
            return Optional.empty();
        }
        String accountId = entry.accountId();
        String region = entry.value().getRegion();
        return RequestScopes.callAs(accountId, region, () -> findDescribedCluster(entry.key()))
                .map(cluster -> new LocatedCluster(accountId, region, cluster));
    }

    /** Where Floci reaches the cluster's query engine on {@code port}, once it has answered queries. */
    public Optional<ContainerLifecycleManager.EndpointInfo> queryEngineInterface(String clusterId, int port) {
        return clusterStorage == null ? Optional.empty() : clusterStorage.queryEngineInterface(clusterId, port);
    }

    /**
     * Starts the cluster's primary node, its HDFS and YARN, and its query engine and HBase where it runs Floci's, as
     * its first step would, by running nothing on it ({@link #runOnCluster}), unless such a start is under way already:
     * an application UI link, or a client of its query engine, may ask for it before any step has run, and a cluster
     * with a query engine or HBase starts it as it becomes ready.
     */
    public void startPrimaryNode(String clusterId) {
        String key = regionResolver.getAccountId() + "/" + clusterId;
        if (!primaryNodeStarts.add(key)) {
            return;
        }
        runOnCluster(clusterId, "ui-" + clusterId + "-" + primaryNodeStartCount.incrementAndGet(), null,
                List.of("true"), Map.of(), PRIMARY_NODE_START, new ClusterRun() {
                    @Override
                    public void started() {
                        // The node is ready before the command's container starts.
                    }

                    @Override
                    public void ended(SparkJobRunner.Outcome outcome) {
                        primaryNodeStarts.remove(key);
                        if (outcome.failure() != null) {
                            LOG.warnv("Could not start the primary node of EMR cluster {0}: {1}", clusterId,
                                    outcome.failure());
                        }
                    }

                    @Override
                    public boolean cancelled() {
                        return false;
                    }

                    @Override
                    public boolean work() {
                        return false;
                    }
                });
    }

    /**
     * Whether a cluster that has ended still has its kept history, which its history interfaces show for
     * {@link #HISTORY_KEPT} after its end, once its storage has gone: until then its primary node may still hold the
     * timeline server's store, and its event logs are not yet copied.
     */
    public boolean historyKept(EmrCluster cluster) {
        return clusterStorage != null && releaseImages != null && EmrClusterLifecycle.isTerminated(cluster.getState())
                && !cluster.isStorageCreated() && cluster.getEndDateTime() != null
                && now().isBefore(cluster.getEndDateTime().plus(HISTORY_KEPT))
                && clusterStorage.historyKept(cluster.getId());
    }

    /**
     * Whether a cluster that is ending, or has ended with its storage not yet gone, will have its kept history once
     * the storage has gone, as {@link #historyKept} has it then.
     */
    public boolean historyComing(EmrCluster cluster) {
        return clusterStorage != null && releaseImages != null && cluster.isStorageCreated()
                && (EmrClusterLifecycle.TERMINATING.equals(cluster.getState())
                        || EmrClusterLifecycle.isTerminated(cluster.getState()))
                && (cluster.getEndDateTime() == null || now().isBefore(cluster.getEndDateTime().plus(HISTORY_KEPT)))
                && clusterStorage.historyKept(cluster.getId());
    }

    /**
     * The history interfaces of a cluster that has ended, as its primary node ran them: its Spark History Server on a
     * cluster with Spark, its YARN timeline server on one with Hadoop, and its Tez UI on one with Tez.
     */
    public WebInterfaces historyInterfaces(EmrCluster cluster) {
        ClusterStorage.Yarn yarn = yarnOf(cluster);
        Set<Integer> ports = new LinkedHashSet<>();
        if (yarn.sparkHistory()) {
            ports.add(EmrServerlessSparkRunner.SPARK_HISTORY_WEB_PORT);
        }
        if (yarn.timelineServer()) {
            ports.add(EmrClusterStorage.TIMELINE_WEB_PORT);
        }
        if (yarn.tezUi()) {
            ports.add(EmrClusterStorage.TEZ_UI_PORT);
        }
        return new WebInterfaces(masterPrivateDnsName(cluster), Set.copyOf(ports));
    }

    /**
     * Where Floci reaches one of the history interfaces of a cluster that has ended, its kept history served by a
     * container started in the image its steps ran in when it is not running; empty until it answers.
     */
    public Optional<ContainerLifecycleManager.EndpointInfo> historyInterface(EmrCluster cluster, int port) {
        Supplier<String> image = releaseImage(cluster);
        if (clusterStorage == null || image == null) {
            return Optional.empty();
        }
        return clusterStorage.historyInterface(cluster.getId(), regionResolver.getAccountId(), regionOf(cluster),
                image, releaseImages::released, masterPrivateDnsName(cluster), yarnOf(cluster), port);
    }

    /** Stops the container serving a cluster's kept history, which a later link starts again. */
    public void stopHistory(String clusterId) {
        if (clusterStorage != null) {
            clusterStorage.stopHistory(clusterId);
        }
    }

    /** Removes the kept histories of the clusters that are gone, or ended more than {@link #HISTORY_KEPT} ago. */
    public void removeExpiredHistories() {
        if (clusterStorage != null) {
            clusterStorage.removeHistoriesBut(historiesKept());
        }
    }

    // The clusters, of every account, whose history is kept: those up, and those that ended within HISTORY_KEPT.
    private Set<String> historiesKept() {
        Instant cutoff = now().minus(HISTORY_KEPT);
        Set<String> kept = new HashSet<>();
        for (AccountAwareStorageBackend.AccountEntry<EmrCluster> entry
                : clusterStore.scanAllAccountEntries(k -> true)) {
            EmrCluster cluster = entry.value();
            if (!EmrClusterLifecycle.isTerminated(cluster.getState())
                    || cluster.getEndDateTime() == null || cluster.getEndDateTime().isAfter(cutoff)) {
                kept.add(cluster.getId());
            }
        }
        return kept;
    }

    /** Stops a command {@link #runOnCluster} runs, which then ends as stopped. */
    public void stopOnCluster(String runId) {
        if (sparkRunner != null) {
            sparkRunner.stop(runId);
        }
    }

    // A command's thread on its cluster, as a step's: its setup, its run, then its caller told, and what its cluster
    // kept released once nothing of it runs any more.
    private void runCommand(CommandLaunch launch, ClusterRun run) {
        SparkJobRunner.Job job = launch.job();
        ClusterPreparation preparation = launch.preparation();
        SparkJobRunner.Outcome outcome;
        SparkJobRunner.Progress progress = new SparkJobRunner.Progress() {
            @Override
            public void started() {
                RequestScopes.runAs(job.accountId(), job.region(), run::started);
            }

            @Override
            public void listening(String host, int port) {
                RequestScopes.runAs(job.accountId(), job.region(), () -> run.listening(host, port));
            }

            @Override
            public void timedOut() {
                // The outcome says so.
            }

            // Past starting, or going on, once a teardown has begun, a reset has removed it, its cluster has shut down,
            // or its caller has stopped it.
            @Override
            public boolean cancelled() {
                return teardowns.get() != launch.teardownsBefore()
                        || !RequestScopes.callAs(job.accountId(), job.region(), () -> commandGoing(launch))
                        || RequestScopes.callAs(job.accountId(), job.region(), run::cancelled);
            }
        };
        try {
            outcome = sparkRunner.run(preparation.prepare(job, progress::cancelled), progress);
        } catch (RuntimeException e) {
            outcome = progress.cancelled() ? SparkJobRunner.Outcome.halted()
                    : SparkJobRunner.Outcome.couldNotStart(reasonOf(e));
        } finally {
            preparation.release();
        }
        SparkJobRunner.Outcome ended = outcome;
        try {
            RequestScopes.runAs(job.accountId(), job.region(), () -> run.ended(ended));
        } finally {
            RequestScopes.runAs(job.accountId(), job.region(), () -> forgetCommand(job.runId()));
        }
    }

    /**
     * Runs a session's Spark Connect server on its cluster, as a step runs, a YARN application there: its driver in a
     * container on the cluster, in the image its steps run in, reached through Floci. Its {@code spark-defaults} are
     * its primary node's ({@link #primaryConfigurations}), then the session's engine configurations, "applied to the
     * Spark Connect Server for that session only", with the server's port; it runs as the session's runtime role, else
     * the cluster's instance profile. The server is in Spark's own jars on the AWS runtime for Apache Spark, which
     * sessions need.
     */
    private void launchSessionServer(EmrCluster cluster, EmrSession session) {
        String accountId = regionResolver.getAccountId();
        String region = regionOf(cluster);
        OnCluster onCluster = onCluster(cluster, accountId, region, true);
        // The cluster keeps its storage from now, which its end releases once its servers have gone.
        clusterStore.put(cluster.getId(), cluster);
        String configurations = primaryConfigurations(cluster);
        Map<String, String> sparkDefaults = sparkDefaults(cluster, configurations);
        if (session.getEngineConfigurations() != null) {
            sparkDefaults.putAll(EmrSparkSteps.sparkDefaults(session.getEngineConfigurations(), SNAPSHOT_MAPPER));
        }
        sparkDefaults.put("spark.connect.grpc.binding.port", String.valueOf(EmrSessions.SPARK_CONNECT_PORT));
        String role = session.getExecutionRoleArn() != null ? session.getExecutionRoleArn()
                : instanceProfileRole(cluster, accountId);
        SparkJobRunner.Job job = new SparkJobRunner.Job(SERVICE, session.getId(), accountId, region,
                cluster.getReleaseLabel(), SparkJobRunner.Engine.SPARK, onCluster.image(), null, dockerNetwork, role,
                sparkDefaults, List.of("--class", EmrSessions.SPARK_CONNECT_SERVER, "spark-internal"), null,
                Duration.ZERO, null, null, Map.of(), List.of(), onCluster.storage(),
                EmrSparkSteps.coreSite(configurations, SNAPSHOT_MAPPER),
                EmrSparkSteps.sparkLog4j2(configurations, SNAPSHOT_MAPPER),
                EmrSparkSteps.mapredSite(configurations, SNAPSHOT_MAPPER),
                EmrSparkSteps.hadoopLog4j(configurations, SNAPSHOT_MAPPER),
                EmrSparkSteps.hadoopEnvironment(configurations, SNAPSHOT_MAPPER), null)
                .listeningOn(EmrSessions.SPARK_CONNECT_PORT);
        sessionServers.launch(job, new ClusterPreparation(cluster.getId(), accountId, region,
                onCluster.releaseImage(), onCluster.hdfs(), onCluster.primary()), sessionOwner);
    }

    /**
     * Stores a session as it now stands, and keeps it as work on its cluster: while it has not ended the cluster is not
     * idle for its AutoTerminationPolicy, and an idle one ends by its own idle timeout.
     */
    private void saveSession(EmrSession session) {
        sessionStore.put(session.getId(), session);
        clusterStore.get(session.getClusterId())
                .ifPresent(cluster -> keepWork(cluster, session.getId(), EmrSessions.endsBy(session)));
    }

    /**
     * When the cluster's work besides its steps ends ({@link EmrClusterLifecycle.OtherWork}), Floci's reading of the
     * guide's "There are no active YARN applications" and "There are no active EMR notebook or EMR Studio connections":
     * its notebook executions, by the end of the last that ran and when each that ends by time does, and in hand while
     * one runs on it in a container; and its sessions, a Spark Connect server being an application on it, by when each
     * ended or its idle timeout ends it, and in hand while one starts, takes a call or stops.
     */
    private static Instant otherWorkEndsAt(EmrCluster cluster) {
        if (!cluster.getWorkRunning().isEmpty()) {
            return EmrClusterLifecycle.OtherWork.IN_HAND;
        }
        Instant ends = cluster.getWorkEndedAt();
        for (Instant until : cluster.getWorkUntil().values()) {
            ends = EmrClusterLifecycle.latest(ends, until);
        }
        return ends;
    }

    /**
     * A notebook execution that runs by time, with no notebook run, on the cluster of that id, ends at {@code until}:
     * till then the cluster is not idle for its AutoTerminationPolicy.
     */
    public void workUntil(String clusterId, String workId, Instant until) {
        run(() -> findCluster(clusterId).ifPresent(cluster -> keepWork(cluster, workId, until)));
    }

    /**
     * Keeps work of the cluster besides its steps, by id, and works out its next change again: {@code until} is when
     * the work ends, which may be past, or null while it runs until it says it is done. Work that has ended stays only
     * as its end.
     */
    private void keepWork(EmrCluster cluster, String workId, Instant until) {
        if (until == null) {
            cluster.getWorkUntil().remove(workId);
            cluster.getWorkRunning().add(workId);
        } else {
            cluster.getWorkRunning().remove(workId);
            cluster.getWorkUntil().put(workId, until);
        }
        Instant now = now();
        cluster.getWorkUntil().entrySet().removeIf(entry -> {
            boolean ended = !entry.getValue().isAfter(now);
            if (ended) {
                cluster.setWorkEndedAt(EmrClusterLifecycle.latest(cluster.getWorkEndedAt(), entry.getValue()));
            }
            return ended;
        });
        clusterStore.put(cluster.getId(), cluster);
        wakeForNextChange(cluster);
    }

    /**
     * The cluster's sessions, as stored, oldest first, once the cluster and each of them is brought up to date: kept
     * apart from the cluster, so that its sessions, ended ones included, weigh on no other read or write of it.
     */
    private List<EmrSession> settledSessions(EmrCluster cluster) {
        settle(cluster);
        Instant now = now();
        List<EmrSession> sessions = sessionStore.scan(key -> true).stream()
                .filter(session -> cluster.getId().equals(session.getClusterId()))
                .sorted(Comparator.comparingLong(EmrSession::getSequence))
                .toList();
        for (EmrSession session : sessions) {
            if (session.isContainerSession() && !EmrSessions.ended(session)
                    && !sessionServers.runs(session.getId())) {
                // Its thread ends it; without one, Floci stopped while its server ran, and nothing is left to. A
                // server container the startup's cleanup left behind goes now.
                boolean terminating = EmrSessions.TERMINATING.equals(session.getState());
                EmrSessions.end(session, terminating ? EmrSessions.TERMINATED : EmrSessions.FAILED,
                        terminating ? EmrSessions.USER_REQUEST : EmrSessions.INTERRUPTED, now);
                saveSession(session);
                if (sparkRunner != null) {
                    sparkRunner.removeLeftoverDriver(SERVICE, session.getId());
                }
            } else if (EmrSessions.settle(cluster, session, now)) {
                sessionStore.put(session.getId(), session);
                // An ended session's server goes with it, its tokens and its check.
                if (EmrSessions.ended(session)) {
                    sessionServers.stop(session.getId());
                }
            }
        }
        return sessions;
    }

    /**
     * What a retry must ask for: the cluster and the session's parameters as the session would hold them, a member
     * left out, given as null or empty, or at its default, alike.
     */
    private static String sessionParameters(String clusterId, EmrSessions.Request request) {
        ObjectNode parameters = SNAPSHOT_MAPPER.createObjectNode();
        parameters.put("ClusterId", clusterId);
        parameters.put("Name", request.name());
        parameters.put("ExecutionRoleArn", request.executionRoleArn());
        parameters.set("EngineConfigurations", rawJson(request.engineConfigurations()));
        parameters.set("MonitoringConfiguration", rawJson(request.monitoringConfiguration()));
        parameters.put("SessionIdleTimeoutInMinutes", request.idleTimeoutMinutes());
        parameters.set("Tags", SNAPSHOT_MAPPER.valueToTree(request.tags() != null ? request.tags() : Map.of()));
        return parameters.toString();
    }

    private static boolean isJsonObject(String json) {
        try {
            return SNAPSHOT_MAPPER.readTree(json).isObject();
        } catch (JacksonException notJson) {
            return false;
        }
    }

    private static JsonNode rawJson(String json) {
        if (json == null) {
            return null;
        }
        try {
            return SNAPSHOT_MAPPER.readTree(json);
        } catch (JacksonException e) {
            throw new IllegalStateException("Cannot read a session's stored configuration", e);
        }
    }

    // Whether a retry's parameters are the original's, member for member whatever their order.
    private static boolean sameRequest(String stored, String retried) {
        return Objects.equals(rawJson(stored), rawJson(retried));
    }

    /**
     * Why a session takes no Spark Connect call now, or null while it does, IDLE or BUSY. No source gives AWS's answer
     * for a session that has not started or has ended, so the wording is Floci's.
     */
    private String sessionRefusal(String sessionId) {
        return call(() -> {
            EmrSession stored = sessionStore.get(sessionId).orElse(null);
            EmrCluster cluster = stored != null ? clusterStore.get(stored.getClusterId()).orElse(null) : null;
            if (stored == null || cluster == null) {
                return String.format(EmrSessions.NOT_READY, sessionId, EmrSessions.TERMINATED);
            }
            EmrSession session = settledSessions(cluster).stream()
                    .filter(candidate -> sessionId.equals(candidate.getId())).findFirst().orElse(stored);
            if (!session.isContainerSession()) {
                return String.format(EmrSessions.NO_SERVER, sessionId);
            }
            boolean ready = EmrSessions.IDLE.equals(session.getState())
                    || EmrSessions.BUSY.equals(session.getState());
            return ready ? null : String.format(EmrSessions.NOT_READY, sessionId, session.getState());
        });
    }

    // Checks an idle session again once its idle timeout would have passed, so it ends then, its server with it; a busy
    // one has no deadline, so its check goes.
    private void checkSessionLater(EmrSession session) {
        if (session.getIdleSince() == null || session.getSessionIdleTimeoutInMinutes() <= 0) {
            sessionServers.cancelCheck(session.getId());
            return;
        }
        String clusterId = session.getClusterId();
        sessionServers.checkAt(session.getId(),
                session.getIdleSince().plus(Duration.ofMinutes(session.getSessionIdleTimeoutInMinutes())),
                () -> run(() -> clusterStore.get(clusterId).ifPresent(this::settledSessions)));
    }

    /** The service as its sessions' servers' owner ({@link SparkConnectSessionOwner}), under its lock. */
    private final class SessionOwner extends SparkConnectSessionOwner<EmrSession> {

        @Override
        protected <T> T locked(Supplier<T> body) {
            return call(body);
        }

        @Override
        protected Optional<EmrSession> find(String sessionId) {
            return sessionStore.get(sessionId);
        }

        @Override
        protected SparkConnectSession session(EmrSession stored) {
            return stored;
        }

        @Override
        protected void save(EmrSession stored) {
            saveSession(stored);
        }

        @Override
        protected Instant now() {
            return EmrService.this.now();
        }

        @Override
        protected void end(EmrSession stored, String state, String reason) {
            EmrSessions.end(stored, state, reason, now());
            saveSession(stored);
        }

        /**
         * The session's ServerUrl, "The Spark Connect server URL for the session", which a client uses "with the
         * Credentials returned by GetSessionEndpoint to connect directly to the session": Floci's own address in Spark
         * Connect's {@code sc://} form, where {@link SparkConnectProxy} takes a call carrying GetSessionEndpoint's
         * token on to the session's server, so that no client reaches the server without one. The model gives no
         * example of AWS's.
         */
        @Override
        protected void ready(EmrSession stored) {
            URI base = URI.create(baseUrl);
            int port = base.getPort() != -1 ? base.getPort() : "https".equals(base.getScheme()) ? 443 : 80;
            stored.setServerUrl("sc://" + base.getHost() + ":" + port);
        }

        // The reason it has, as TerminateSession or its cluster's end gave it.
        @Override
        protected String endReason(EmrSession stored, SparkJobRunner.Outcome outcome) {
            return stored.getStateChangeReason();
        }

        @Override
        protected void checkLater(EmrSession stored) {
            checkSessionLater(stored);
        }

        @Override
        public String refusal(String sessionId) {
            return sessionRefusal(sessionId);
        }

        @Override
        public void gone(String sessionId) {
            // What the session's cluster kept may go now that its server no longer holds it.
            run(() -> sessionStore.get(sessionId).flatMap(session -> clusterStore.get(session.getClusterId()))
                    .ifPresent(EmrService.this::releaseEnded));
        }
    }

    private static EmrSession sessionCopy(EmrSession session) {
        return SNAPSHOT_MAPPER.convertValue(session, EmrSession.class);
    }

    // ──────────────────────────── Instance groups / fleets ────────────────────────────

    public List<String> addInstanceGroups(String clusterId, List<EmrInstanceGroup> groups) {
        return call(() -> {
            EmrCluster cluster = requireCluster(clusterId);
            rejectShutDownCluster(cluster, EmrService::jobFlowShutDownValidation);
            if (!cluster.getInstanceFleets().isEmpty()) {
                throw new AwsException("ValidationException", fleetsAndGroupsApart(clusterId, "instance fleets"), 400);
            }
            checkGivenPolicies(cluster, groups);
            List<String> ids = new ArrayList<>();
            for (EmrInstanceGroup group : groups) {
                addGroup(cluster, group);
                resolveAutoScalingPolicy(group, clusterId);
                ids.add(group.getId());
                queueScalingCheck(cluster, group);
            }
            clusterStore.put(clusterId, cluster);
            resizeNodes(cluster);
            return ids;
        });
    }

    // Adds the group to the cluster with an id of its own, in the state the cluster's others are in while it is as it
    // is, as AddInstanceGroups and managed scaling add one.
    private static void addGroup(EmrCluster cluster, EmrInstanceGroup group) {
        group.setId("ig-" + randomId(13));
        EmrClusterLifecycle.groupIn(group, EmrClusterLifecycle.instancesState(cluster.getState()));
        cluster.getInstanceGroups().add(group);
    }

    /**
     * One InstanceGroupModifyConfig: a null count or configurations leaves that setting as it is, a null
     * reconfiguration type is OVERWRITE, and {@code instancesToTerminate} are EC2InstanceIdsToTerminate, none for null.
     */
    public record InstanceGroupModification(String instanceGroupId, Integer instanceCount, String configurations,
                                            String reconfigurationType, List<String> instancesToTerminate,
                                            JsonNode shrinkPolicy) {

        public InstanceGroupModification(String instanceGroupId, Integer instanceCount, String configurations) {
            this(instanceGroupId, instanceCount, configurations, null, null, null);
        }

        public InstanceGroupModification(String instanceGroupId, Integer instanceCount, String configurations,
                                         String reconfigurationType) {
            this(instanceGroupId, instanceCount, configurations, reconfigurationType, null, null);
        }

        public InstanceGroupModification(String instanceGroupId, Integer instanceCount, String configurations,
                                         String reconfigurationType, List<String> instancesToTerminate) {
            this(instanceGroupId, instanceCount, configurations, reconfigurationType, instancesToTerminate, null);
        }
    }

    /**
     * Resizes or reconfigures instance groups in place. ClusterId is optional in the request, so
     * without it each group is looked up across the account's clusters in the Region. Every modification is
     * checked before any is applied. A group's EC2InstanceIdsToTerminate end those of its instances: "After you
     * terminate the instances, the instance group will not return to its original requested size", so its requested
     * count goes down by as many, and the others keep their ids, addresses and nodes. An InstanceCount beside them is
     * the group's size after that. A master group's new Configurations reach its primary node
     * ({@link #primaryConfigurations}): each server of the cluster's whose settings they change starts again, and a
     * primary node that runs is brought to them as a step would bring it ({@link #startPrimaryNode}), so the node, and
     * the Hue or JupyterHub beside it, start again where the settings of a daemon of theirs change.
     */
    public void modifyInstanceGroups(String clusterId, String region, List<InstanceGroupModification> modifications) {
        Set<String> reconfigured = call(() -> modify(clusterId, region, modifications, null));
        reconfigured.forEach(this::primaryReconfigured);
    }

    // Brings what runs on the primary node of the cluster of that id to the configurations a reconfiguration of its
    // master group or fleet has given it: each server of the cluster's whose settings they change starts again, and a
    // primary node that runs is brought to them as a step would bring it. Not holding the service, as a server that
    // runs stops off it.
    private void primaryReconfigured(String clusterId) {
        livyServers.refresh(clusterId);
        zeppelinServers.refresh(clusterId);
        oozieServers.refresh(clusterId);
        hiveServers.refresh(clusterId);
        if (findDescribedCluster(clusterId).map(EmrCluster::isStorageCreated).orElse(false)) {
            startPrimaryNode(clusterId);
        }
    }

    /**
     * Resizes the group to {@code count} for one of its automatic scaling rules, {@code coolDown} that rule's CoolDown,
     * unless the CoolDown of the rule that last resized it holds it back: "the amount of time that must elapse between
     * a scaling activity started by a rule and the start of the next scaling activity, regardless of the rule that
     * triggers it", which the API Reference counts "after a scaling activity completes", so from when that resize
     * ends, and while it is under way. A resize asked with ModifyInstanceGroups neither waits nor holds the rules back;
     * one asked before a rule's ends takes it over, so that rule's CoolDown never starts, Floci's reading. False where
     * it is held back, or the group asks for {@code count} already: nothing changed.
     */
    public boolean resizeForRule(String clusterId, String groupId, int count, int coolDown, String region) {
        return call(() -> {
            EmrInstanceGroup group = requireInstanceGroup(requireCluster(clusterId), groupId);
            if (group.getRequestedInstanceCount() == count || ruleCoolingDown(group)) {
                return false;
            }
            modify(clusterId, region, List.of(new InstanceGroupModification(groupId, count, null)), coolDown);
            return true;
        });
    }

    // Whether the group's rules wait for the resize the last of them asked: while it is under way, the group still
    // asking for that rule's count, and until its rule's CoolDown has passed since it ended. None where no rule has
    // resized it, or another resize took the rule's over before it ended.
    private boolean ruleCoolingDown(EmrInstanceGroup group) {
        if (group.getRuleCoolDown() == null) {
            return false;
        }
        Instant ended = group.getRuleResizeEndDateTime();
        return ended == null
                ? Integer.valueOf(group.getRequestedInstanceCount()).equals(group.getRuleResizeCount())
                : now().isBefore(ended.plusSeconds(group.getRuleCoolDown()));
    }

    // ModifyInstanceGroups, holding the service: {@code ruleCoolDown} is the CoolDown of the automatic scaling rule
    // that asks it, which holds the group's rules back from then on, null for none. The ids of the clusters whose
    // master group it gave Configurations.
    private Set<String> modify(String clusterId, String region, List<InstanceGroupModification> modifications,
                               Integer ruleCoolDown) {
        if (modifications.isEmpty()) {
            throw invalid("InstanceGroups must contain at least one instance group.");
        }
        Map<String, EmrCluster> touched = new LinkedHashMap<>();
        List<EmrInstanceGroup> groups = new ArrayList<>();
        List<EmrCluster> owners = new ArrayList<>();
        List<List<Integer>> terminations = new ArrayList<>();
        Map<String, Set<Integer>> endings = new HashMap<>();
        Set<String> reconfigured = new LinkedHashSet<>();
        for (int position = 1; position <= modifications.size(); position++) {
            InstanceGroupModification mod = modifications.get(position - 1);
            EmrCluster found = clusterId != null
                    ? requireCluster(clusterId) : clusterOwning(region, mod.instanceGroupId());
            // AWS's answer here, recorded by Terraform users
            // (hashicorp/terraform-provider-aws#1355 and #9400).
            if (!runsOrWaits(found)) {
                throw new AwsException("ValidationException",
                        "An instance group may only be modified when the cluster is running or waiting.", 400);
            }
            // One copy per cluster, so two groups of the same cluster are changed and stored together.
            EmrCluster cluster = touched.computeIfAbsent(found.getId(), id -> found);
            EmrInstanceGroup group = requireInstanceGroup(cluster, mod.instanceGroupId());
            checkReconfigurationType(mod.reconfigurationType(), position, cluster.getReleaseLabel());
            if (mod.instanceCount() != null) {
                if (mod.instanceCount() < 0) {
                    throw invalid("InstanceCount must not be negative.");
                }
                if ("MASTER".equals(group.getInstanceGroupType())
                        && mod.instanceCount() != group.getRequestedInstanceCount()) {
                    throw invalid("The instance count of a master instance group cannot be modified.");
                }
            }
            List<Integer> named = ordinalsToTerminate(cluster, group, mod.instancesToTerminate());
            List<Integer> ending = new ArrayList<>(named);
            // What the request's earlier entries for the same group end, so a shrink counts from what they leave.
            Set<Integer> endingOfGroup = endings.computeIfAbsent(cluster.getId() + "/" + group.getId(),
                    key -> new LinkedHashSet<>());
            endingOfGroup.addAll(named);
            if (mod.instanceCount() != null && mod.shrinkPolicy() != null) {
                List<Integer> shrink = shrinkOrdinals(cluster, group, mod.instanceCount(), mod.shrinkPolicy(),
                        endingOfGroup);
                ending.addAll(shrink);
                endingOfGroup.addAll(shrink);
            }
            terminations.add(ending);
            groups.add(group);
            owners.add(cluster);
        }
        for (int i = 0; i < modifications.size(); i++) {
            InstanceGroupModification mod = modifications.get(i);
            EmrInstanceGroup group = groups.get(i);
            // Those another entry for the same group has not ended already.
            List<Integer> ended = terminations.get(i).stream()
                    .filter(ordinal -> !group.getTerminatedOrdinals().contains(ordinal)).toList();
            if (!ended.isEmpty()) {
                // Of a group shrinking, the instances past those it asks for are leaving already: one of them
                // ended goes at once, but the group still asks for as many.
                List<Integer> listed = List.copyOf(runningOrdinals(owners.get(i), group).values());
                Set<Integer> asked = Set.copyOf(listed.subList(0,
                        Math.min(group.getRequestedInstanceCount(), listed.size())));
                int askedEnded = (int) ended.stream().filter(asked::contains).count();
                List<Integer> ordinals = new ArrayList<>(group.getTerminatedOrdinals());
                ordinals.addAll(ended);
                Collections.sort(ordinals);
                group.setTerminatedOrdinals(ordinals);
                group.setRequestedInstanceCount(Math.max(0, group.getRequestedInstanceCount() - askedEnded));
                group.setRunningInstanceCount(Math.max(0, group.getRunningInstanceCount() - ended.size()));
            }
            // Its instances stay as they are until the resize ends (see resizeNodes).
            if (mod.instanceCount() != null) {
                group.setRequestedInstanceCount(mod.instanceCount());
                if (ruleCoolDown != null) {
                    group.setRuleCoolDown(ruleCoolDown);
                    group.setRuleResizeCount(mod.instanceCount());
                    group.setRuleResizeEndDateTime(null);
                }
            }
            if (mod.shrinkPolicy() != null) {
                group.setShrinkPolicy(mod.shrinkPolicy().toString());
            }
            if (mod.configurations() != null) {
                group.setConfigurations(MERGE.equals(mod.reconfigurationType())
                        ? mergedConfigurations(group.getConfigurations(), mod.configurations())
                        : mod.configurations());
                group.setConfigurationsVersion(group.getConfigurationsVersion() + 1);
                if (isMasterGroup(group)) {
                    reconfigured.add(owners.get(i).getId());
                }
            }
        }
        touched.forEach(clusterStore::put);
        touched.values().forEach(this::resizeNodes);
        return reconfigured;
    }

    /**
     * The ordinals of the group's instances that {@code instanceIds} name, each one of its instances now as
     * ListInstances gives it; none for no ids. A master group's are refused as its count is, and an id that is not one
     * of the group's instances with ValidationException, as ModifyInstanceGroups' other refusals are recorded; no
     * source gives AWS's wording, so it is Floci's.
     */
    private static List<Integer> ordinalsToTerminate(EmrCluster cluster, EmrInstanceGroup group,
                                                     List<String> instanceIds) {
        if (instanceIds == null || instanceIds.isEmpty()) {
            return List.of();
        }
        if ("MASTER".equals(group.getInstanceGroupType())) {
            throw invalid("The instance count of a master instance group cannot be modified.");
        }
        Map<String, Integer> current = runningOrdinals(cluster, group);
        List<Integer> ordinals = new ArrayList<>();
        for (String instanceId : new LinkedHashSet<>(instanceIds)) {
            Integer ordinal = current.get(instanceId);
            if (ordinal == null) {
                throw new AwsException("ValidationException", "Instance " + instanceId
                        + " is not a running instance of instance group " + group.getId() + ".", 400);
            }
            ordinals.add(ordinal);
        }
        return ordinals;
    }

    /** The group's instances as ListInstances gives them now: each EC2 instance id and its ordinal, in that order. */
    private static Map<String, Integer> runningOrdinals(EmrCluster cluster, EmrInstanceGroup group) {
        List<EmrHandler.ListedInstances> listed = EmrHandler.listedInstances(cluster, false);
        Map<String, Integer> current = new LinkedHashMap<>();
        for (EmrHandler.ListedInstances set : listed) {
            if (group.getId().equals(set.groupId())) {
                long first = firstIndex(listed, set);
                PrimitiveIterator.OfLong ordinals = set.ordinalsFrom(1);
                for (long k = 1; k <= set.count(); k++) {
                    long ordinal = ordinals.nextLong();
                    current.put(ec2InstanceId(first + ordinal - 1), (int) ordinal);
                }
            }
        }
        return current;
    }

    /**
     * The ordinals a shrink to {@code count} ends under a ShrinkPolicy's InstanceResizePolicy, beyond those already
     * {@code ending}, by EC2InstanceIdsToTerminate or the request's earlier entries for the group: first its "Specific
     * list of instances to be terminated when shrinking an instance group", then the group's last instances, passing
     * its "Specific list of instances to be protected when shrinking an instance group". Ended this way, as named
     * instances are, their ids are not taken again. An id to terminate that is not one of the group's running
     * instances is refused, as EC2InstanceIdsToTerminate refuses it, and so is a shrink the protected instances leave
     * short, rather than ending one of them. No source gives AWS's answer to either, so the wording is Floci's.
     */
    private static List<Integer> shrinkOrdinals(EmrCluster cluster, EmrInstanceGroup group, int count,
                                                JsonNode shrinkPolicy, Set<Integer> ending) {
        Map<String, Integer> running = runningOrdinals(cluster, group);
        int shrinkBy = running.size() - ending.size() - count;
        JsonNode resize = shrinkPolicy.path("InstanceResizePolicy");
        if (shrinkBy <= 0 || !resize.isObject()) {
            return List.of();
        }
        Set<String> protect = new HashSet<>();
        resize.path("InstancesToProtect").forEach(id -> protect.add(JsonNodes.asText(id)));
        List<Integer> chosen = new ArrayList<>();
        for (JsonNode id : resize.path("InstancesToTerminate")) {
            Integer ordinal = running.get(JsonNodes.asText(id));
            if (ordinal == null) {
                throw new AwsException("ValidationException", "Instance " + JsonNodes.asText(id)
                        + " is not a running instance of instance group " + group.getId() + ".", 400);
            }
            if (chosen.size() < shrinkBy && !ending.contains(ordinal) && !chosen.contains(ordinal)) {
                chosen.add(ordinal);
            }
        }
        List<Map.Entry<String, Integer>> fromTheEnd = new ArrayList<>(running.entrySet());
        Collections.reverse(fromTheEnd);
        for (Map.Entry<String, Integer> instance : fromTheEnd) {
            if (chosen.size() >= shrinkBy) {
                break;
            }
            Integer ordinal = instance.getValue();
            if (!protect.contains(instance.getKey()) && !ending.contains(ordinal) && !chosen.contains(ordinal)) {
                chosen.add(ordinal);
            }
        }
        if (chosen.size() < shrinkBy) {
            throw new AwsException("ValidationException", "Instance group " + group.getId() + " cannot shrink to "
                    + count + " instances without ending one its shrink policy protects.", 400);
        }
        return chosen;
    }

    /**
     * The index, in the cluster's instance numbering, of the first place {@code set} takes: 1 for the primary node's
     * group or fleet, and after the places of those before it for the others.
     */
    static long firstIndex(List<EmrHandler.ListedInstances> listed, EmrHandler.ListedInstances set) {
        EmrHandler.ListedInstances primary = listed.stream().filter(other -> other.number() == 0).findFirst()
                .orElse(null);
        if (set == primary) {
            return 1;
        }
        long next = primary == null ? 1 : 1 + primary.span();
        for (EmrHandler.ListedInstances other : listed) {
            if (other == set) {
                return next;
            }
            if (other != primary) {
                next += other.span();
            }
        }
        throw new IllegalArgumentException("The instances are not the cluster's");
    }

    /**
     * A reconfiguration type is OVERWRITE or MERGE, the model's enum. MERGE is "supported for Amazon EMR releases
     * 5.35.0 and 6.6.0 and later", and OVERWRITE is "the only one available in Amazon EMR releases earlier than 5.35.0
     * and 6.6.0" (Release Guide, "Reconfigure an instance group in a running cluster"). No source gives AWS's refusal
     * of MERGE on an earlier release, so its wording is Floci's.
     */
    private static void checkReconfigurationType(String type, int position, String releaseLabel) {
        if (type == null) {
            return;
        }
        if (!RECONFIGURATION_TYPES.contains(type)) {
            throw SmithyValidationErrors.validationException(SmithyValidationErrors.notInEnum(type,
                    "instanceGroups." + position + ".member.reconfigurationType", RECONFIGURATION_TYPES));
        }
        boolean merges = releaseAtLeast(releaseLabel, 6, 6, 0)
                || (releaseAtLeast(releaseLabel, 5, 35, 0) && !releaseAtLeast(releaseLabel, 6, 0, 0));
        if (MERGE.equals(type) && !merges) {
            throw new AwsException("ValidationException", "MERGE reconfiguration is supported for Amazon EMR releases"
                    + " 5.35.0 and 6.6.0 and later, and the cluster runs " + releaseLabel + ".", 400);
        }
    }

    /**
     * The configurations the cluster's primary node runs with, and so its steps and the servers of its applications,
     * which run there: the cluster's, with those of its master instance group over them, as a group's override the
     * cluster's: "You can only override, and not delete, cluster configurations that were specified during cluster
     * creation" (Release Guide, "Reconfigure an instance group in a running cluster"). So a property the group names
     * takes the place of the cluster's of its classification, and the rest of the cluster's stay, as a MERGE
     * reconfiguration keeps them ({@link #mergedConfigurations}); on a cluster of instance fleets, its master fleet's
     * the same way ({@link #fleetConfigurations}). The cluster's alone where the group or fleet has none. HBase's
     * master, ZooKeeper, Phoenix's Query Server and the query engine's coordinator run there too; a core or task
     * node's region server and worker read its own group's or fleet's.
     */
    static String primaryConfigurations(EmrCluster cluster) {
        for (EmrInstanceGroup group : cluster.getInstanceGroups()) {
            if (isMasterGroup(group)) {
                return groupConfigurations(cluster, group);
            }
        }
        for (EmrInstanceFleet fleet : cluster.getInstanceFleets()) {
            if (isMasterFleet(fleet)) {
                return fleetConfigurations(cluster, fleet);
            }
        }
        return clusterConfigurations(cluster);
    }

    // The value that sets an S3A setting to none for a bucket, in place of the one it would take from the rest: a
    // space, as Hadoop drops a property with an empty value from a site file, while S3A takes a blank one as none
    // (measured on the S3A of the emr-7.5.0 and emr-6.15.0 images).
    private static final String S3A_BLANK = " ";

    /**
     * The configurations every node of a cluster runs with before its group's or fleet's: its Configurations, over
     * those its security configuration gave it as it was created ({@link #encryptionConfigurations}), which EMR
     * sets on the cluster itself, so a setting the cluster's Configurations name takes their place.
     */
    static String clusterConfigurations(EmrCluster cluster) {
        String security = cluster.getSecurityConfigurations();
        if (security == null) {
            return cluster.getConfigurations();
        }
        return cluster.getConfigurations() == null ? security
                : mergedConfigurations(security, cluster.getConfigurations());
    }

    /**
     * What local disk encryption turns on in a cluster's HDFS: "Data encryption on HDFS block data transfer is set to
     * true and is configured to use AES 256 encryption" (Management Guide, "Encryption options"), Hadoop's {@code
     * dfs.encrypt.data.transfer} with its one AES cipher suite and a 256-bit key, which needs block access tokens: the
     * release image's HDFS without them has its clients skip the encrypted handshake its DataNodes ask for, and
     * refuses their writes. Its other one, "Secure Hadoop RPC is set to Privacy", "requires that Kerberos
     * authentication is enabled" ("Encryption in transit"), and Floci runs no KDC.
     */
    static final Map<String, String> HDFS_TRANSFER_ENCRYPTION = hdfsTransferEncryption();

    private static Map<String, String> hdfsTransferEncryption() {
        Map<String, String> site = new LinkedHashMap<>();
        site.put("dfs.encrypt.data.transfer", "true");
        site.put("dfs.encrypt.data.transfer.cipher.suites", "AES/CTR/NoPadding");
        site.put("dfs.encrypt.data.transfer.cipher.key.bitlength", "256");
        site.put("dfs.block.access.token.enable", "true");
        return Collections.unmodifiableMap(site);
    }

    /**
     * What in-transit encryption turns on in a cluster's Spark: "spark.authenticate is automatically set to true and
     * uses AES-based encryption for RPC connections" (Management Guide, "Understanding in-transit encryption"), which
     * is Spark's {@code spark.network.crypto.enabled}, "AES-based RPC encryption" (Spark's "Security"), on the
     * connections of its driver and executors, which need no certificate. Spark makes an application's secret itself on
     * YARN and in local mode, and its driver and executors then authenticate with its AES-based protocol rather than
     * SASL (measured on the emr-7.5.0 image's Spark, with executors in JVMs of their own).
     */
    static final Map<String, String> SPARK_RPC_ENCRYPTION = sparkRpcEncryption();

    private static Map<String, String> sparkRpcEncryption() {
        Map<String, String> defaults = new LinkedHashMap<>();
        defaults.put("spark.authenticate", "true");
        defaults.put("spark.network.crypto.enabled", "true");
        return Collections.unmodifiableMap(defaults);
    }

    /**
     * What in-transit encryption turns on in MapReduce's shuffle, which each node's NodeManager serves on port 13562,
     * "TLS" from emr-4.8.0 (Management Guide, "Understanding in-transit encryption"): the NodeManagers read it as they
     * start, and a job's reducers as they fetch its maps' output, each with the certificates the node holds
     * ({@link EmrTlsCertificates}).
     */
    static final String SHUFFLE_SSL = "mapreduce.shuffle.ssl.enabled";

    /**
     * What in-transit encryption turns on in a cluster's HDFS web servers: "The Hadoop name node, data node, and
     * journal node all support TLS by default if in-transit encryption is enabled" (Management Guide, "Understanding
     * in-transit encryption"), the NameNode's on port 9871 and each DataNode's on 9865 from emr-4.8.0, beside their
     * HTTP ones, 9870 and 9864, which its "View web interfaces hosted on Amazon EMR clusters" lists with them as
     * "available on all clusters": Hadoop's {@code HTTP_AND_HTTPS} ({@link #HDFS_HTTP_AND_HTTPS}), with the
     * certificates each node holds ({@link EmrTlsCertificates}). Its {@code HTTPS_ONLY} would close the HTTP ones
     * (measured on the emr-7.5.0 Hive image's HDFS).
     */
    static final String HDFS_HTTP_POLICY = "dfs.http.policy";
    static final String HDFS_HTTP_AND_HTTPS = "HTTP_AND_HTTPS";

    /**
     * What in-transit encryption turns on in a cluster's YARN web servers from emr-7.3.0: the ResourceManager's on port
     * 8088, each NodeManager's on 8044 and the timeline server's on 8188 serve "TLS" (Management Guide, "Understanding
     * in-transit encryption"), and "To disable HTTPS for the YARN web application endpoints, configure
     * yarn.http.policy = HTTP_ONLY": Hadoop's {@code HTTPS_ONLY} ({@link #HTTPS_ONLY}), its HTTP ones closed, with the
     * certificates each node holds ({@link EmrTlsCertificates}). The guide's ports are the ResourceManager's and the
     * timeline server's HTTP ones, which their HTTPS addresses take on Floci's nodes (measured on the emr-7.5.0
     * image's YARN).
     */
    static final String YARN_HTTP_POLICY = "yarn.http.policy";

    /**
     * What in-transit encryption turns on in a cluster's Spark History Server from emr-5.3.0: it serves "TLS" on port
     * 18480 (Management Guide, "Understanding in-transit encryption"), Spark's {@code historyServer} namespace of its
     * TLS settings, with the certificates the primary node holds ({@link EmrTlsCertificates}). Spark serves HTTPS on
     * its HTTP port plus 400, 18480, and answers its HTTP one, 18080, with a redirect there (measured on the emr-7.5.0
     * image's Spark 3.5.2).
     */
    static final String SPARK_HISTORY_SSL_PREFIX = "spark.ssl.historyServer.";
    static final String SPARK_HISTORY_SSL = SPARK_HISTORY_SSL_PREFIX + "enabled";

    /**
     * Where a cluster's Spark applications tell YARN their history is once they end, which YARN's links to them lead
     * to. On a cluster with in-transit encryption it "is currently using port 18080, which prevents access to spark
     * application UI using YARN tracking URL. Affects Version: EMR - 7.3.0 to EMR - 7.9.0" (Management Guide,
     * "Understanding in-transit encryption"), as YARN's links go over HTTPS from emr-7.3.0; from emr-7.10.0 it is the
     * guide's own fix, the History Server's HTTPS port on the primary node, whose name Spark reads from its YARN
     * configuration.
     */
    static final String SPARK_HISTORY_ADDRESS = "spark.yarn.historyServer.address";
    static final String SPARK_HISTORY_HTTPS_ADDRESS = "${hadoopconf-yarn.resourcemanager.hostname}:"
            + EmrServerlessSparkRunner.SPARK_HISTORY_HTTPS_PORT;

    /**
     * The same in its MapReduce JobHistory server's, on port 19890 from emr-7.3.0: "Hadoop MapReduce, job history
     * server, and MapReduce shuffle all support TLS by default when in-transit encryption is enabled" ("Understanding
     * in-transit encryption").
     */
    static final String JOB_HISTORY_HTTP_POLICY = "mapreduce.jobhistory.http.policy";
    static final String HTTPS_ONLY = "HTTPS_ONLY";

    /**
     * What in-transit encryption turns on in a cluster's HiveServer2 from emr-6.9.0: "HiveServer2 (HS2) is
     * TLS/SSL-enabled" (Release Guide, "In-transit encryption in HiveServer2"), its Thrift service on port 10000, and
     * on 10001 where it serves HTTP, "TLS" from "emr-6.9.0+, emr-7.0.0+" (Management Guide, "Understanding in-transit
     * encryption"), with the key store the primary node holds ({@link EmrTlsCertificates#HIVE}).
     */
    static final String HIVE_SERVER2_SSL = "hive.server2.use.SSL";

    /**
     * The same in its web interface, on port 10002 from emr-7.3.0 ("Understanding in-transit encryption").
     */
    static final String HIVE_SERVER2_WEB_SSL = "hive.server2.webui.use.ssl";

    /**
     * What in-transit encryption turns on in a cluster's Hive metastore from emr-7.3.0: "Hive metastore server ...
     * support TLS when in-transit encryption is enabled", {@code hive.metastore.port} 9083, "TLS", "emr-7.3.0+"
     * (Management Guide, "Understanding in-transit encryption"), with {@link EmrTlsCertificates#THRIFT_KEY_STORE}: the
     * setting the Release Guide's emr-7.3.0 notes have a cluster turn off for Spark under Kerberos ("setting
     * hive.metastore.use.SSL to false"). Only where the cluster's primary node holds its certificates ({@link
     * #primaryHoldsCertificates}), and not where Floci runs the cluster's Presto, whose PrestoDB has no TLS client for
     * a metastore.
     */
    static final String HIVE_METASTORE_SSL = "hive.metastore.use.SSL";

    /**
     * The Spark settings that reach that metastore over TLS, which the Release Guide has a cluster set itself on
     * emr-7.3.0 ("If you don't use Kerberos authentication, you must configure Spark to use SSL", in the known issues
     * of its 7.3.0 notes alone): Floci's Spark defaults from emr-7.4.0 where the metastore serves TLS, which the
     * cluster's own come after ({@link #sparkDefaults(EmrCluster, String)}).
     */
    static final String SPARK_METASTORE_SSL = "spark.hadoop.hive.metastore.use.SSL";
    static final String SPARK_METASTORE_TRUST_STORE = "spark.hadoop.hive.metastore.truststore.path";

    /**
     * Where a security configuration's in-transit encryption has its certificates, a zip file of PEM files in S3, as
     * an s3:// path or an S3 ARN: "If PEM is specified, S3Object must be a reference to the location in Amazon S3 of a
     * zip file containing the certificates" (Management Guide, "Create a security configuration"); empty where it
     * names none, which its nodes then fail to start with (EmrTlsCertificates#object). Null where in-transit
     * encryption is off, or its certificates are another provider's, EMR's own or a custom provider's, which Floci
     * does not make.
     */
    static String pemCertificates(JsonNode securityConfiguration) {
        JsonNode encryption = securityConfiguration.path("EncryptionConfiguration");
        JsonNode certificates = encryption.path("InTransitEncryptionConfiguration")
                .path("TLSCertificateConfiguration");
        JsonNode provider = certificates.path("CertificateProviderType");
        if (!JsonNodes.asBoolean(encryption.path("EnableInTransitEncryption"), false) || !provider.isString()
                || !"PEM".equals(provider.stringValue())) {
            return null;
        }
        JsonNode location = certificates.path("S3Object");
        return location.isString() ? location.stringValue() : "";
    }

    /**
     * The configurations a security configuration gives a cluster's nodes for its encryption, raw JSON; null where it
     * gives none. Its in-transit encryption gives {@code spark-defaults} {@link #SPARK_RPC_ENCRYPTION}, and with PEM
     * certificates ({@link #pemCertificates}) {@code mapred-site} {@link #SHUFFLE_SSL} and {@code hdfs-site} {@link
     * #HDFS_HTTP_POLICY}, from emr-5.3.0, {@code releaseLabel}'s, {@code spark-defaults} {@link #SPARK_HISTORY_SSL},
     * with {@link #SPARK_HISTORY_ADDRESS} from emr-7.10.0, from emr-6.9.0 {@code hive-site} {@link #HIVE_SERVER2_SSL},
     * from emr-7.3.0 {@code yarn-site} {@link #YARN_HTTP_POLICY}, {@code mapred-site} {@link #JOB_HISTORY_HTTP_POLICY}
     * and {@code hive-site} {@link #HIVE_SERVER2_WEB_SSL} and, where {@code metastoreTls}, {@link #HIVE_METASTORE_SSL},
     * and from emr-7.4.0 {@code hue-ini}'s {@code desktop} {@link EmrHue#SSL_CERTIFICATE} and {@link
     * EmrHue#SSL_PRIVATE_KEY}, the node's PEM files ({@link EmrTlsCertificates#PEM_FOLDER}), as "By default, Hue
     * supports TLS when in-transit encryption is enabled", {@code http_port} 8888 from emr-7.4.0 (Management Guide, the
     * in-transit table, which points to Hue's "Configure Hue with HTTPS / SSL" for its settings); the TLS of the other
     * endpoints its certificates are for is not applied. Its {@code
     * AtRestEncryptionConfiguration.LocalDiskEncryptionConfiguration} gives {@code hdfs-site} {@link
     * #HDFS_TRANSFER_ENCRYPTION}. Its {@code S3EncryptionConfiguration} applies "when EnableAtRestEncryption is true"
     * and encrypts what EMRFS writes to S3 (Management Guide, "Create a security configuration"); Floci's nodes write
     * S3 through S3A, so its {@code SSE-S3} and {@code SSE-KMS} become S3A's {@code fs.s3a.encryption.algorithm},
     * {@code AES256} or {@code SSE-KMS}, and {@code fs.s3a.encryption.key}, the {@code AwsKmsKey}, in {@code
     * core-site}, and each of its {@code Overrides} the same for its {@code BucketName}, an {@code SSE-S3} bucket with
     * a blank key ({@link #S3A_BLANK}), as S3A refuses {@code AES256} with the key it would otherwise take from the
     * rest. {@code CSE-KMS} and {@code CSE-Custom}, "in the EMRFS client on your cluster", give none, and a bucket that
     * asks for them a blank algorithm and key, so it is written without the rest's: S3A has no client-side encryption
     * in the images Floci runs.
     */
    static String encryptionConfigurations(JsonNode securityConfiguration, String releaseLabel,
                                           boolean metastoreTls) {
        JsonNode encryption = securityConfiguration.path("EncryptionConfiguration");
        ArrayNode configurations = SNAPSHOT_MAPPER.createArrayNode();
        if (JsonNodes.asBoolean(encryption.path("EnableAtRestEncryption"), false)) {
            addAtRestEncryption(configurations, encryption.path("AtRestEncryptionConfiguration"));
        }
        ObjectNode sparkDefaults = null;
        if (JsonNodes.asBoolean(encryption.path("EnableInTransitEncryption"), false)) {
            sparkDefaults = configurations.addObject().put("Classification", "spark-defaults")
                    .putObject("Properties");
            SPARK_RPC_ENCRYPTION.forEach(sparkDefaults::put);
        }
        if (pemCertificates(securityConfiguration) != null) {
            if (sparkDefaults != null && releaseAtLeast(releaseLabel, 5, 3, 0)) {
                sparkDefaults.put(SPARK_HISTORY_SSL, "true");
                if (releaseAtLeast(releaseLabel, 7, 10, 0)) {
                    sparkDefaults.put(SPARK_HISTORY_ADDRESS, SPARK_HISTORY_HTTPS_ADDRESS);
                }
            }
            boolean yarnWeb = releaseAtLeast(releaseLabel, 7, 3, 0);
            ObjectNode mapredSite = configurations.addObject().put("Classification", "mapred-site")
                    .putObject("Properties").put(SHUFFLE_SSL, "true");
            if (yarnWeb) {
                mapredSite.put(JOB_HISTORY_HTTP_POLICY, HTTPS_ONLY);
            }
            configurations.addObject().put("Classification", "hdfs-site").putObject("Properties")
                    .put(HDFS_HTTP_POLICY, HDFS_HTTP_AND_HTTPS);
            if (yarnWeb) {
                configurations.addObject().put("Classification", "yarn-site").putObject("Properties")
                        .put(YARN_HTTP_POLICY, HTTPS_ONLY);
            }
            if (releaseAtLeast(releaseLabel, 6, 9, 0)) {
                ObjectNode hiveSite = configurations.addObject().put("Classification", "hive-site")
                        .putObject("Properties").put(HIVE_SERVER2_SSL, "true");
                if (yarnWeb) {
                    hiveSite.put(HIVE_SERVER2_WEB_SSL, "true");
                }
                if (yarnWeb && metastoreTls) {
                    hiveSite.put(HIVE_METASTORE_SSL, "true");
                }
            }
            if (releaseAtLeast(releaseLabel, 7, 4, 0)) {
                configurations.addObject().put("Classification", EmrHue.CLASSIFICATION).putArray("Configurations")
                        .addObject().put("Classification", EmrHue.DESKTOP).putObject("Properties")
                        .put(EmrHue.SSL_CERTIFICATE, EmrTlsCertificates.PEM_CERTIFICATE_CHAIN)
                        .put(EmrHue.SSL_PRIVATE_KEY, EmrTlsCertificates.PEM_PRIVATE_KEY);
            }
        }
        return configurations.isEmpty() ? null : configurations.toString();
    }

    // Adds to configurations those encryption at rest, atRest, gives a cluster (encryptionConfigurations).
    private static void addAtRestEncryption(ArrayNode configurations, JsonNode atRest) {
        JsonNode s3 = atRest.path("S3EncryptionConfiguration");
        Map<String, String> site = new LinkedHashMap<>();
        putS3aEncryption(site, "fs.s3a.", s3);
        for (JsonNode override : s3.path("Overrides")) {
            String bucket = JsonNodes.asText(override.path("BucketName"), null);
            String prefix = "fs.s3a.bucket." + bucket + ".";
            if (bucket != null && !putS3aEncryption(site, prefix, override)) {
                site.put(prefix + "encryption.algorithm", S3A_BLANK);
                site.put(prefix + "encryption.key", S3A_BLANK);
            }
        }
        if (!site.isEmpty()) {
            ObjectNode properties = configurations.addObject().put("Classification", "core-site")
                    .putObject("Properties");
            site.forEach(properties::put);
        }
        if (atRest.path("LocalDiskEncryptionConfiguration").isObject()) {
            ObjectNode properties = configurations.addObject().put("Classification", "hdfs-site")
                    .putObject("Properties");
            HDFS_TRANSFER_ENCRYPTION.forEach(properties::put);
        }
    }

    // Puts the S3A settings, under prefix, of an S3 encryption's EncryptionMode and AwsKmsKey in site, and says whether
    // it had any: none for a client-side mode.
    private static boolean putS3aEncryption(Map<String, String> site, String prefix, JsonNode encryption) {
        String mode = JsonNodes.asText(encryption.path("EncryptionMode"), "");
        if ("SSE-S3".equals(mode)) {
            site.put(prefix + "encryption.algorithm", "AES256");
            site.put(prefix + "encryption.key", S3A_BLANK);
            return true;
        }
        if ("SSE-KMS".equals(mode)) {
            site.put(prefix + "encryption.algorithm", "SSE-KMS");
            String key = JsonNodes.asText(encryption.path("AwsKmsKey"), null);
            if (key != null) {
                site.put(prefix + "encryption.key", key);
            }
            return true;
        }
        return false;
    }

    /**
     * The configurations the nodes of an instance fleet run with: the cluster's, with those of the instance type
     * config of the type its instances are, its first ({@link EmrHandler#listedInstances}), over them, as a group's
     * are ({@link #groupConfigurations}), as "Reconfigurations are declared at the InstanceTypeConfig level" and EMR
     * lets "specify additional configuration classifications for each instance fleet" (Management Guide,
     * "Reconfiguring instance fleets"). The cluster's alone where that config has none.
     */
    static String fleetConfigurations(EmrCluster cluster, EmrInstanceFleet fleet) {
        return overClusters(cluster, instanceTypeConfigurations(fleet));
    }

    // The Configurations of the instance type config of the type a fleet's instances are, raw JSON; null where it has
    // none.
    private static String instanceTypeConfigurations(EmrInstanceFleet fleet) {
        if (fleet.getInstanceTypes().isEmpty() || fleet.getInstanceTypeConfigs() == null) {
            return null;
        }
        String type = fleet.getInstanceTypes().getFirst();
        try {
            for (JsonNode config : SNAPSHOT_MAPPER.readTree(fleet.getInstanceTypeConfigs())) {
                JsonNode configurations = config.path("Configurations");
                if (type.equals(JsonNodes.asText(config.path("InstanceType"), null)) && configurations.isArray()
                        && !configurations.isEmpty()) {
                    return configurations.toString();
                }
            }
        } catch (JacksonException e) {
            throw new IllegalStateException("Stored instance type configs are not JSON", e);
        }
        return null;
    }

    // The cluster's configurations (clusterConfigurations) with a group's or an instance type config's own over them;
    // the cluster's alone where it has none.
    private static String overClusters(EmrCluster cluster, String own) {
        String configurations = clusterConfigurations(cluster);
        return own == null ? configurations : mergedConfigurations(configurations, own);
    }

    /**
     * The configurations the nodes of an instance group run with, "a separate configuration for each instance group
     * (master, core, and task)" (API Reference, {@code InstanceGroup}): the cluster's, with the group's over them, as
     * {@link #primaryConfigurations} has them for its master group; the cluster's alone where the group has none.
     */
    static String groupConfigurations(EmrCluster cluster, EmrInstanceGroup group) {
        return overClusters(cluster, group.getConfigurations());
    }

    /**
     * An instance group's configurations after a MERGE reconfiguration: it "merges the newly submitted configurations
     * with configurations that already exist on the cluster. This option only adds or modifies the new configurations
     * that you submit. It preserves existing configurations." A classification it names takes its properties over the
     * existing ones of that classification, and its nested configurations merged the same way; one it does not name
     * stays, and a new one is added.
     */
    static String mergedConfigurations(String existing, String added) {
        try {
            ArrayNode merged = existing != null && SNAPSHOT_MAPPER.readTree(existing) instanceof ArrayNode held
                    ? held : SNAPSHOT_MAPPER.createArrayNode();
            return merged(merged, (ArrayNode) SNAPSHOT_MAPPER.readTree(added)).toString();
        } catch (JacksonException e) {
            throw new IllegalStateException("Stored configurations are not JSON", e);
        }
    }

    private static ArrayNode merged(ArrayNode existing, ArrayNode added) {
        ArrayNode merged = existing.deepCopy();
        for (JsonNode configuration : added) {
            String classification = JsonNodes.asText(configuration.path("Classification"), null);
            ObjectNode match = null;
            for (JsonNode held : merged) {
                if (classification != null && held instanceof ObjectNode object
                        && classification.equals(JsonNodes.asText(held.path("Classification"), null))) {
                    match = object;
                }
            }
            if (match == null || !configuration.isObject()) {
                merged.add(configuration.deepCopy());
                continue;
            }
            if (configuration.path("Properties").isObject()) {
                JsonNode properties = match.path("Properties");
                ObjectNode into = properties.isObject() ? (ObjectNode) properties : match.putObject("Properties");
                into.setAll((ObjectNode) configuration.get("Properties").deepCopy());
            }
            if (configuration.path("Configurations").isArray()) {
                JsonNode nested = match.path("Configurations");
                match.set("Configurations", merged(nested.isArray() ? (ArrayNode) nested
                        : SNAPSHOT_MAPPER.createArrayNode(), (ArrayNode) configuration.get("Configurations")));
            }
        }
        return merged;
    }

    @Override
    public String namespace() {
        return "elasticmapreduce";
    }

    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    /**
     * The cluster an instance group a {@code ModifyInstanceGroups} names by its id alone is in, the one
     * {@link #modifyInstanceGroups} finds it in and changes it there, read under the service's lock, as
     * {@code addInstanceGroups} adds to a cluster's groups; and the cluster a tag call's {@code ResourceId} names.
     */
    @Override
    public List<String> through(String member, String value, String region) {
        return switch (member) {
            case "InstanceGroups[].InstanceGroupId" ->
                    call(() -> clusterWithGroup(region, value).map(EmrCluster::getClusterArn).stream().toList());
            // A tag call's ResourceId is a cluster's id, or a Studio's: the Studio, or the cluster the tag handlers
            // find by it (findCluster), one recorded with no Region included.
            case "ResourceId" -> EmrStudioService.isStudioId(value)
                    ? studioService().map(service -> service.studioArn(value, region)).stream()
                            .flatMap(Optional::stream).toList()
                    : call(() -> clusterStore.get(value)
                            .filter(cluster -> cluster.getRegion() == null || cluster.getRegion().equals(region))
                            .map(EmrCluster::getClusterArn).stream().toList());
            default -> List.of();
        };
    }

    public List<EmrInstanceGroup> listInstanceGroups(String clusterId) {
        return call(() -> snapshotOf(requireCluster(clusterId)).getInstanceGroups());
    }

    public String addInstanceFleet(String clusterId, EmrInstanceFleet fleet) {
        return call(() -> {
            EmrCluster cluster = requireCluster(clusterId);
            rejectShutDownCluster(cluster, EmrService::jobFlowShutDown);
            if (!cluster.getInstanceGroups().isEmpty()) {
                throw invalid(fleetsAndGroupsApart(clusterId, "instance groups"));
            }
            fleet.setId("if-" + randomId(13));
            EmrClusterLifecycle.fleetIn(fleet, EmrClusterLifecycle.instancesState(cluster.getState()));
            cluster.getInstanceFleets().add(fleet);
            clusterStore.put(clusterId, cluster);
            resizeNodes(cluster);
            return fleet.getId();
        });
    }

    /**
     * What a ModifyInstanceFleet request changes, each member null when it leaves it as it is: the target capacities,
     * the ResizeSpecifications, the InstanceTypeConfigs (raw JSON) with their instance types, and the Context.
     */
    public record InstanceFleetModification(Integer targetOnDemandCapacity, Integer targetSpotCapacity,
                                            String resizeSpecifications, String instanceTypeConfigs,
                                            List<String> instanceTypes, String context) {
    }

    /**
     * The instance types of {@code types} that {@code named} leaves out, each once, in their order: those a
     * ModifyInstanceFleet request must still name, or that it adds to a fleet's own.
     */
    public static List<String> instanceTypesLeftOut(List<String> types, List<String> named) {
        return types.stream().filter(type -> !named.contains(type)).distinct().toList();
    }

    /** Resizes an instance fleet; a null target leaves that capacity as it is. */
    public void modifyInstanceFleet(String clusterId, String instanceFleetId,
                                    Integer targetOnDemandCapacity, Integer targetSpotCapacity) {
        modifyInstanceFleet(clusterId, instanceFleetId, new InstanceFleetModification(targetOnDemandCapacity,
                targetSpotCapacity, null, null, null, null));
    }

    /**
     * Changes a fleet's target capacities, and the ResizeSpecifications, InstanceTypeConfigs and Context the request
     * gives, which ListInstanceFleets gives back. The configs replace the fleet's own, as the Management Guide's
     * "Reconfiguring instance fleets" has it: "Not including fields can result in overwriting specifications you
     * declared at launch". They must name every instance type the fleet has: "You must include all instance types
     * that are part of your instance fleet in the modify request". A type they add joins the fleet's after its own.
     * Their Configurations reach the fleet's nodes ({@link #fleetConfigurations}), and replace those the fleet had:
     * "If you want to add a configuration to an instance type, you must include all previously specified
     * configurations for that instance type in your new ModifyInstanceFleet request. Otherwise, the previously
     * specified configurations are removed." A master fleet's that change reach the primary node as a master group's
     * do ({@link #modifyInstanceGroups}); a core or task fleet's, its nodes, as a resize does.
     */
    public void modifyInstanceFleet(String clusterId, String instanceFleetId, InstanceFleetModification modification) {
        Integer targetOnDemandCapacity = modification.targetOnDemandCapacity();
        Integer targetSpotCapacity = modification.targetSpotCapacity();
        boolean primaryReconfigured = call(() -> {
            EmrCluster cluster = requireCluster(clusterId);
            if (instanceFleetId == null) {
                throw invalid("InstanceFleetId is required.");
            }
            // AWS's answer for a cluster terminated a while before, ErrorCode member included
            // (hashicorp/terraform-provider-aws#31375, 2023); its wording covers one shutting down.
            if (isShutDown(cluster)) {
                throw jobFlowShutDown();
            }
            // And for one in any other state but running or waiting, a STARTING or BOOTSTRAPPING one
            // included, ErrorCode member too (hashicorp/terraform-provider-aws#15548, 2020).
            if (!runsOrWaits(cluster)) {
                throw new AwsException("InvalidRequestException",
                        "An instance fleet may only be modified when the cluster is running or waiting.", 400,
                        Map.of("ErrorCode", "MODIFY_INSTANCE_FLEET_OF_RUNNING_JOBFLOW_ONLY"));
            }
            EmrInstanceFleet fleet = cluster.getInstanceFleets().stream()
                    .filter(f -> instanceFleetId.equals(f.getId()))
                    .findFirst()
                    .orElseThrow(() -> invalid("Instance fleet " + instanceFleetId + " is not in cluster "
                            + clusterId + "."));
            int onDemand = targetOnDemandCapacity != null ? targetOnDemandCapacity : fleet.getTargetOnDemandCapacity();
            int spot = targetSpotCapacity != null ? targetSpotCapacity : fleet.getTargetSpotCapacity();
            if (onDemand < 0 || spot < 0) {
                throw invalid("Target capacities must not be negative.");
            }
            if ("MASTER".equals(fleet.getInstanceFleetType())
                    && (onDemand != fleet.getTargetOnDemandCapacity() || spot != fleet.getTargetSpotCapacity())) {
                throw invalid("The target capacity of a master instance fleet cannot be modified.");
            }
            List<String> instanceTypes = null;
            if (modification.instanceTypes() != null) {
                List<String> missing = instanceTypesLeftOut(fleet.getInstanceTypes(), modification.instanceTypes());
                if (!missing.isEmpty()) {
                    throw invalid("The instance type configs must include every instance type of instance fleet "
                            + instanceFleetId + "; missing " + String.join(", ", missing) + ".");
                }
                instanceTypes = new ArrayList<>(fleet.getInstanceTypes());
                instanceTypes.addAll(instanceTypesLeftOut(modification.instanceTypes(), fleet.getInstanceTypes()));
            }
            String primaryBefore = isMasterFleet(fleet) ? fleetConfigurations(cluster, fleet) : null;
            // Its capacity stays as it is until the resize ends (see resizeNodes).
            fleet.setTargetOnDemandCapacity(onDemand);
            fleet.setTargetSpotCapacity(spot);
            if (modification.resizeSpecifications() != null) {
                fleet.setResizeSpecifications(modification.resizeSpecifications());
            }
            if (instanceTypes != null) {
                fleet.setInstanceTypeConfigs(modification.instanceTypeConfigs());
                fleet.setInstanceTypes(instanceTypes);
            }
            if (modification.context() != null) {
                fleet.setContext(modification.context());
            }
            clusterStore.put(clusterId, cluster);
            resizeNodes(cluster);
            return isMasterFleet(fleet) && !Objects.equals(primaryBefore, fleetConfigurations(cluster, fleet));
        });
        if (primaryReconfigured) {
            primaryReconfigured(clusterId);
        }
    }

    /** The cluster's bootstrap actions as given to RunJobFlow, raw JSON; null when it had none. */
    public String listBootstrapActions(String clusterId) {
        return call(() -> requireCluster(clusterId).getBootstrapActions());
    }

    public List<EmrInstanceFleet> listInstanceFleets(String clusterId) {
        return call(() -> snapshotOf(requireCluster(clusterId)).getInstanceFleets());
    }

    public EmrCluster getClusterForInstances(String clusterId) {
        return call(() -> snapshotOf(requireCluster(clusterId)));
    }

    // ──────────────────────────── Security configurations ────────────────────────────

    public SecurityConfiguration createSecurityConfiguration(String name, String json, String region) {
        if (name == null || name.isBlank()) {
            throw new AwsException("InvalidRequestException", "Name is required.", 400);
        }
        if (json != null) {
            checkSecurityConfiguration(json);
        }
        String key = securityConfigurationKey(region, name);
        synchronized (securityConfigurationLock) {
            Optional<SecurityConfiguration> stored = secConfigStore.get(key);
            if (stored.isPresent()) {
                // The same configuration again is accepted, leaving the one created; another under its name is
                // refused (the suite). The same members in another order or spacing are the same, as for a retry.
                if (sameRequest(stored.get().getSecurityConfiguration(), json)) {
                    return stored.get();
                }
                throw new AwsException("InvalidRequestException",
                        "SecurityConfiguration with name '" + name + "' already exists.", 400);
            }
            SecurityConfiguration sc = new SecurityConfiguration();
            sc.setName(name);
            sc.setSecurityConfiguration(json);
            sc.setCreationDateTime(Instant.now());
            secConfigStore.put(key, sc);
            return sc;
        }
    }

    /**
     * A security configuration as EMR checks it, with its words, which AWS's evaluation suite records: JSON it cannot
     * read, "Malformed Json string."; an S3 EncryptionMode other than the four it lists; SSE-KMS or CSE-KMS without
     * an AwsKmsKey; CSE-Custom without its S3Object and EncryptionKeyProviderClass, which the Management Guide's
     * "Create a security configuration" also has each needing; and its instance metadata settings past the guide's
     * bounds ({@link #checkInstanceMetadataService}). JSON other than an object, which no cluster could read, has the
     * words of JSON EMR cannot read, and each Overrides entry is checked as the configuration's own S3 encryption is,
     * Floci's readings.
     */
    private static void checkSecurityConfiguration(String json) {
        if (!isJsonObject(json)) {
            throw invalidSecurityConfiguration("Malformed Json string.");
        }
        JsonNode root = rawJson(json);
        checkInstanceMetadataService(root.path("InstanceMetadataServiceConfiguration"));
        JsonNode s3 = root.path("EncryptionConfiguration").path("AtRestEncryptionConfiguration")
                .path("S3EncryptionConfiguration");
        if (s3.isObject()) {
            checkS3Encryption(s3);
            for (JsonNode override : s3.path("Overrides")) {
                checkS3Encryption(override);
            }
        }
    }

    // An S3 encryption's EncryptionMode and the settings it needs, as EMR refuses them (the suite).
    private static void checkS3Encryption(JsonNode encryption) {
        JsonNode mode = encryption.path("EncryptionMode");
        if (mode.isMissingNode()) {
            return;
        }
        if (!mode.isString() || !S3_ENCRYPTION_MODES.contains(mode.stringValue())) {
            throw invalidSecurityConfiguration("instance value (" + instanceValue(mode) + ") is not allowed; "
                    + "allowed values: " + S3_ENCRYPTION_MODES + ".");
        }
        String name = mode.stringValue();
        if (("SSE-KMS".equals(name) || "CSE-KMS".equals(name)) && absent(encryption.path("AwsKmsKey"))) {
            throw invalidSecurityConfiguration("AwsKmsKey are required for 'SSE-KMS' or 'CSE-KMS' EncryptionMode.");
        }
        if ("CSE-Custom".equals(name) && (absent(encryption.path("S3Object"))
                || absent(encryption.path("EncryptionKeyProviderClass")))) {
            throw invalidSecurityConfiguration(
                    "S3Object and EncryptionKeyProviderClass are required for 'CSE-Custom' EncryptionMode.");
        }
    }

    private static boolean absent(JsonNode node) {
        return node.isMissingNode() || node.isNull();
    }

    // A refused value as EMR's refusals name it: a string's text, any other the JSON it is.
    private static String instanceValue(JsonNode value) {
        return value.isString() ? value.stringValue() : value.toString();
    }

    private static AwsException invalidSecurityConfiguration(String detail) {
        return new AwsException("InvalidRequestException", "Invalid security configuration; " + detail, 400,
                Map.of("ErrorCode", INVALID_SECURITY_CONFIGURATION));
    }

    /**
     * A security configuration's InstanceMetadataServiceConfiguration as the Management Guide's "Create a security
     * configuration" bounds it: MinimumInstanceMetadataServiceVersion "Specify 1 or 2", HttpPutResponseHopLimit
     * "Specify an integer from 1 to 64", each an integer, as the guide's {@code integer} has them.
     */
    private static void checkInstanceMetadataService(JsonNode imds) {
        if (imds.isMissingNode() || imds.isNull()) {
            return;
        }
        checkBounded(imds.path("MinimumInstanceMetadataServiceVersion"), 1, 2);
        checkBounded(imds.path("HttpPutResponseHopLimit"), 1, 64);
    }

    // A setting that is an integer from minimum to maximum: one past the maximum is refused as EMR refuses a hop limit
    // of 65, "instance value (65) is not allowed; maximum allowed value is: 64." (the suite); one below the minimum
    // in the same words for it, and one that is no integer naming what it needs, Floci's readings.
    private static void checkBounded(JsonNode value, int minimum, int maximum) {
        if (value.isMissingNode()) {
            return;
        }
        String refused = "instance value (" + instanceValue(value) + ") is not allowed; ";
        if (!value.isIntegralNumber()) {
            throw invalidSecurityConfiguration(refused + "an integer is required.");
        }
        BigDecimal number = JsonNodes.decimalValue(value);
        if (number.compareTo(BigDecimal.valueOf(maximum)) > 0) {
            throw invalidSecurityConfiguration(refused + "maximum allowed value is: " + maximum + ".");
        }
        if (number.compareTo(BigDecimal.valueOf(minimum)) < 0) {
            throw invalidSecurityConfiguration(refused + "minimum allowed value is: " + minimum + ".");
        }
    }

    // The int a JSON integer within int's range is; null for anything else, a fraction, a string or a boolean among
    // them.
    private static Integer integerOf(JsonNode node) {
        return node.isIntegralNumber() && JsonNodes.canConvertToInt(node) ? JsonNodes.intValue(node) : null;
    }

    /**
     * Whether the cluster's security configuration allowed only IMDSv2 as the cluster was created, its
     * InstanceMetadataServiceConfiguration's MinimumInstanceMetadataServiceVersion 2: "A value of 2 allows only
     * IMDSv2", and "When you specify that IMDSv2 must be used, IMDSv1 no longer works" (Management Guide, "Create a
     * security configuration"). For a cluster stored before Floci kept that, its configuration as it now stands; false
     * for a cluster with none, as "Amazon EMR defaults to using IMDSv1 as the minimum instance metadata service
     * version" where a configuration names none.
     */
    boolean imdsV2Only(EmrCluster cluster) {
        return cluster.getImdsV2Only() != null ? cluster.getImdsV2Only()
                : imdsV2Only(regionOf(cluster), cluster.getSecurityConfiguration());
    }

    // Whether the named security configuration of the Region allows only IMDSv2; false for none, or one deleted.
    private boolean imdsV2Only(String region, String securityConfiguration) {
        return securityConfigurationJson(region, securityConfiguration)
                .map(json -> Integer.valueOf(2).equals(integerOf(json.path("InstanceMetadataServiceConfiguration")
                        .path("MinimumInstanceMetadataServiceVersion"))))
                .orElse(false);
    }

    // The JSON of the named security configuration of the Region; empty for none, one deleted, or one without any.
    /**
     * A cluster's KerberosAttributes against the Kerberos settings of its security configuration, as the Management
     * Guide has EMR refuse them: "A security configuration with Kerberos settings can only be used by a cluster that
     * is created with Kerberos attributes or an error occurs" ("Create a security configuration"), and "if you specify
     * a principal password for a cross-realm trust when you create a cluster using the CLI, and the specified security
     * configuration is not configured with cross-realm trust parameters, an error occurs" ("Use Kerberos
     * authentication"). No source gives AWS's answer, so the code is RunJobFlow's own for its input and the wording
     * Floci's. A cluster that names no security configuration has none with cross-realm trust parameters, and a
     * CrossRealmTrustConfiguration is configured with them where it names the other realm, its Realm, Floci's
     * readings.
     */
    private static void checkKerberos(JsonNode securityConfiguration, EmrCluster cluster) {
        JsonNode kerberos = securityConfiguration.path("AuthenticationConfiguration").path("KerberosConfiguration");
        if (kerberos.isObject() && cluster.getKerberosRealm() == null) {
            throw new AwsException("ValidationException", "A security configuration with Kerberos settings can only "
                    + "be used by a cluster created with KerberosAttributes.", 400);
        }
        JsonNode trustedRealm = kerberos.path("ClusterDedicatedKdcConfiguration").path("CrossRealmTrustConfiguration")
                .path("Realm");
        if (Boolean.TRUE.equals(cluster.getKerberosCrossRealmTrust())
                && (!trustedRealm.isString() || trustedRealm.stringValue().isBlank())) {
            throw new AwsException("ValidationException", "A CrossRealmTrustPrincipalPassword can only be used with "
                    + "a security configuration that has a CrossRealmTrustConfiguration.", 400);
        }
    }

    private Optional<JsonNode> securityConfigurationJson(String region, String securityConfiguration) {
        if (securityConfiguration == null) {
            return Optional.empty();
        }
        return secConfigStore.get(securityConfigurationKey(region, securityConfiguration))
                .map(SecurityConfiguration::getSecurityConfiguration)
                .map(EmrService::rawJson);
    }

    /**
     * Whether the cluster's security configuration turned on runtime roles as the cluster was created, its
     * {@code AuthorizationConfiguration.IAMConfiguration.EnableApplicationScopedIAMRole}; for a cluster stored before
     * Floci kept that, its configuration as it now stands. False for a cluster with none.
     */
    public boolean runtimeRoleEnabled(EmrCluster cluster) {
        return cluster.getRuntimeRoleEnabled() != null ? cluster.getRuntimeRoleEnabled()
                : runtimeRoleEnabled(regionOf(cluster), cluster.getSecurityConfiguration());
    }

    // Whether the named security configuration of the Region turns on runtime roles; false for none, or one deleted.
    private boolean runtimeRoleEnabled(String region, String securityConfiguration) {
        return securityConfigurationJson(region, securityConfiguration)
                .map(json -> JsonNodes.asBoolean(json.path("AuthorizationConfiguration").path("IAMConfiguration")
                        .path("EnableApplicationScopedIAMRole"), false))
                .orElse(false);
    }

    /**
     * GetClusterSessionCredentials: "temporary, HTTP basic credentials that are associated with a given runtime IAM
     * role and used by a cluster with fine-grained access control activated". The cluster must be RUNNING or WAITING,
     * a runtime role enabled one ({@link #runtimeRoleEnabled}), on "Amazon EMR release 6.11 or higher", from which a
     * Workspace attaches to a cluster with a runtime role. Each refusal is InvalidRequestException in Floci's own
     * wording. Floci runs no endpoint that checks the credentials, and keeps none; no source gives how long AWS's
     * last, and Floci's expire in an hour.
     */
    public ClusterSessionCredentials clusterSessionCredentials(String clusterId, String executionRoleArn) {
        if (executionRoleArn != null && (executionRoleArn.length() < 20 || executionRoleArn.length() > 2048)) {
            throw SmithyValidationErrors.validationException(
                    SmithyValidationErrors.lengthOutOfRange("executionRoleArn", executionRoleArn, 20, 2048));
        }
        // The model leaves ExecutionRoleArn optional, but the credentials are "associated with a given runtime IAM
        // role", and with none there is none to associate them with; AWS's answer is not recorded.
        if (executionRoleArn == null) {
            throw invalid("ExecutionRoleArn is required: the credentials are for a runtime role.");
        }
        return call(() -> {
            EmrCluster cluster = settle(requireCluster(clusterId));
            if (!runsOrWaits(cluster)) {
                throw invalid("Cluster " + clusterId + " is " + cluster.getState()
                        + ", and its endpoints are there only while it is RUNNING or WAITING.");
            }
            if (!releaseAtLeast(cluster.getReleaseLabel(), 6, 11, 0)) {
                throw invalid("Cluster session credentials need a cluster of release emr-6.11.0 or later.");
            }
            if (!runtimeRoleEnabled(cluster)) {
                throw invalid("Cluster " + clusterId + " is not a runtime role enabled cluster: its security"
                        + " configuration does not turn on EnableApplicationScopedIAMRole.");
            }
            byte[] password = new byte[SESSION_PASSWORD_BYTES];
            RANDOM.nextBytes(password);
            return new ClusterSessionCredentials("emr-" + randomId(16).toLowerCase(),
                    HexFormat.of().formatHex(password), now().plus(SESSION_CREDENTIALS_VALIDITY));
        });
    }

    /** GetClusterSessionCredentials' username and password, and when they expire. */
    public record ClusterSessionCredentials(String username, String password, Instant expiresAt) {
    }

    public SecurityConfiguration describeSecurityConfiguration(String name, String region) {
        return secConfigStore.get(securityConfigurationKey(region, name))
                .orElseThrow(() -> noSecurityConfiguration(name));
    }

    public void deleteSecurityConfiguration(String name, String region) {
        String key = securityConfigurationKey(region, name);
        synchronized (securityConfigurationLock) {
            if (secConfigStore.get(key).isEmpty()) {
                throw noSecurityConfiguration(name);
            }
            secConfigStore.delete(key);
        }
    }

    // EMR's answer for a name no security configuration has (the suite).
    private static AwsException noSecurityConfiguration(String name) {
        return new AwsException("InvalidRequestException",
                "Security configuration with name \"" + name + "\" does not exist.", 400,
                Map.of("ErrorCode", "ResourceNotFound"));
    }

    private static String securityConfigurationKey(String region, String name) {
        return region + KEY_SEPARATOR + name;
    }

    /**
     * Moves the security configurations stored before they were keyed by Region from their bare name onto the
     * default Region's key: they recorded no Region, and every Region saw them. Every other Region where one of its
     * account's clusters names one gets a copy of its own, so the cluster's configuration is still described there.
     */
    private void migrateLegacySecurityConfigurations() {
        // Built only if a configuration is still stored under its bare name.
        Supplier<Map<String, Set<String>>> regionsUsing = new MemoizedSupplier<>(this::securityConfigurationUses);
        secConfigStore.migrateLegacyEntriesToRegions(key -> !isRegionalKey(key),
                regionResolver.getDefaultRegion(),
                (accountId, sc) -> regionsUsing.get().getOrDefault(accountId + "/" + sc.getName(), Set.of()),
                (region, sc) -> sc.getName() == null ? null : securityConfigurationKey(region, sc.getName()),
                StorageJson::copy);
    }

    /**
     * Whether {@code key} is a Region's configuration's, {@code <Region>::<name>}. A name may hold "::" itself, so a
     * key stored before is told apart by what precedes the first one: a Region {@link RegionResolver#isKnownRegion}
     * admits, as {@code RegionScopedStorage} tells its keys apart.
     */
    private static boolean isRegionalKey(String key) {
        int separator = key.indexOf(KEY_SEPARATOR);
        return separator > 0 && RegionResolver.isKnownRegion(key.substring(0, separator));
    }

    /** The Regions where each account's clusters name each security configuration, by account and name. */
    private Map<String, Set<String>> securityConfigurationUses() {
        Map<String, Set<String>> uses = new HashMap<>();
        for (AccountAwareStorageBackend.AccountEntry<EmrCluster> cluster : clusterStore.scanAllAccountEntries(k -> true)) {
            String name = cluster.value().getSecurityConfiguration();
            String region = cluster.value().getRegion();
            if (name != null && region != null) {
                uses.computeIfAbsent(cluster.accountId() + "/" + name, ignored -> new LinkedHashSet<>()).add(region);
            }
        }
        return uses;
    }

    // ──────────────────────────── Release catalogue ────────────────────────────

    private static final int MAX_RESULTS = 100;
    private static final int INSTANCE_TYPE_PAGE = 50;

    /**
     * The catalogue's releases, in ListReleaseLabels' order. Floci's configured default release label is always
     * among them, with no applications when the catalogue does not describe it, so a non-default
     * setting never makes Floci's own default unknown. A blank setting names no release, so it adds none.
     */
    List<EmrReleaseCatalog.Release> releases() {
        if (defaultReleaseLabel == null || defaultReleaseLabel.isBlank()
                || EmrReleaseCatalog.release(defaultReleaseLabel).isPresent()) {
            return EmrReleaseCatalog.RELEASES;
        }
        List<EmrReleaseCatalog.Release> all = new ArrayList<>(EmrReleaseCatalog.RELEASES);
        all.add(new EmrReleaseCatalog.Release(defaultReleaseLabel, List.of(), List.of()));
        all.sort((a, b) -> EmrReleaseCatalog.LISTING_ORDER.compare(a.label(), b.label()));
        return all;
    }

    /**
     * Release labels, in the catalogue's order, narrowed by {@code prefix} (such as {@code emr-6}) and by
     * {@code application}, a name or {@code name@version} (such as {@code spark@3.5.2}) matched
     * without regard to case. A token belongs to the filters it was issued for, so one replayed
     * with other filters, or altered, is refused.
     */
    public PaginatedResult<String> listReleaseLabels(String prefix, String application, String nextToken,
                                                     Integer maxResults) {
        if (maxResults != null && (maxResults < 1 || maxResults > MAX_RESULTS)) {
            throw new AwsException("InvalidRequestException",
                    "MaxResults must be between 1 and " + MAX_RESULTS + ".", 400);
        }
        String appName = null;
        String appVersion = null;
        if (application != null && !application.isBlank()) {
            int at = application.indexOf('@');
            appName = (at < 0 ? application : application.substring(0, at)).trim();
            appVersion = at < 0 ? null : application.substring(at + 1).trim();
        }
        String name = appName;
        String version = appVersion;
        List<String> labels = releases().stream()
                .filter(r -> prefix == null || prefix.isBlank() || r.label().startsWith(prefix))
                .filter(r -> name == null || r.applications().stream().anyMatch(a -> a.name().equalsIgnoreCase(name)
                        && (version == null || version.isEmpty() || a.version().equalsIgnoreCase(version))))
                .map(EmrReleaseCatalog.Release::label)
                .toList();
        String namespace = "ListReleaseLabels|" + Objects.toString(prefix, "") + "|" + Objects.toString(application, "");
        return Pagination.paginate(labels, positionIn(labels), maxResults != null ? maxResults : MAX_RESULTS,
                nextToken, namespace, EmrService::invalidToken);
    }

    /** A release's applications and OS releases; no label means the newest numbered release, the first listed. */
    public EmrReleaseCatalog.Release describeReleaseLabel(String label) {
        if (label == null || label.isBlank()) {
            return releases().get(0);
        }
        // AWS's recorded answer: InvalidRequestException with this ErrorCode and a message naming no label.
        return findRelease(label).orElseThrow(() -> new AwsException("InvalidRequestException",
                "The release label isn't valid.", 400, Map.of("ErrorCode", "InvalidInputParameter")));
    }

    public PaginatedResult<EmrReleaseCatalog.InstanceType> listSupportedInstanceTypes(String label, String marker) {
        // AWS's recorded answer, a missing label reading "null"; its ErrorCode and wording differ from
        // DescribeReleaseLabel's.
        if (label == null || label.isBlank() || findRelease(label).isEmpty()) {
            throw new AwsException("InvalidRequestException", "The supplied release label is invalid: " + label + ".",
                    400, Map.of("ErrorCode", "INVALID_RELEASE_LABEL"));
        }
        List<EmrReleaseCatalog.InstanceType> types = EmrReleaseCatalog.INSTANCE_TYPES;
        return Pagination.paginate(types, positionIn(types), INSTANCE_TYPE_PAGE, marker,
                "ListSupportedInstanceTypes|" + label, EmrService::invalidToken);
    }

    /**
     * The version the release catalogue lists for an application a cluster names without one, or null where the
     * label is not in the catalogue or the catalogue does not list the application.
     */
    public String catalogVersion(String releaseLabel, String applicationName) {
        if (releaseLabel == null || applicationName == null) {
            return null;
        }
        return findRelease(releaseLabel)
                .flatMap(r -> r.applications().stream()
                        .filter(a -> a.name().equalsIgnoreCase(applicationName))
                        .findFirst())
                .map(EmrReleaseCatalog.Application::version)
                .orElse(null);
    }

    private Optional<EmrReleaseCatalog.Release> findRelease(String label) {
        return releases().stream().filter(r -> r.label().equals(label)).findFirst();
    }

    /**
     * A cursor that keeps the catalogue's own order: {@link Pagination} sorts by cursor, and the
     * catalogue is in ListReleaseLabels' order rather than alphabetical.
     */
    private static <T> Function<T, String> positionIn(List<T> items) {
        Map<T, String> positions = new HashMap<>();
        for (int i = 0; i < items.size(); i++) {
            positions.put(items.get(i), String.format("%06d", i));
        }
        return positions::get;
    }

    private static AwsException invalidToken(String token) {
        return new AwsException("InvalidRequestException", "Invalid pagination token: " + token, 400);
    }

    /** The security configurations of {@code region}. */
    public List<SecurityConfiguration> listSecurityConfigurations(String region) {
        String prefix = region + KEY_SEPARATOR;
        return new ArrayList<>(secConfigStore.scan(k -> k.startsWith(prefix)));
    }

    /**
     * The security configurations of {@code region} ListSecurityConfigurations gives after {@code marker}, 50 at a
     * time by name, as a page "holds 50 configurations and takes no page size"; a Marker no call gave, or one given
     * for another account's or Region's list, is refused as EMR refuses it, "Marker '<marker>' is not valid." with the
     * ErrorCode MalformedMarker (AWS's evaluation suite).
     */
    public PaginatedResult<SecurityConfiguration> listSecurityConfigurations(String region, String marker) {
        String scope = regionResolver.getAccountId() + KEY_SEPARATOR + region + KEY_SEPARATOR;
        return Pagination.paginate(listSecurityConfigurations(region), SecurityConfiguration::getName,
                SECURITY_CONFIGURATIONS_PAGE, marker, securityConfigurationMarkers, scope,
                token -> new AwsException("InvalidRequestException", "Marker '" + token + "' is not valid.", 400,
                        Map.of("ErrorCode", "MalformedMarker")));
    }

    // ──────────────────────────── Tags ────────────────────────────

    /** Puts a new map, the held tags with {@code tags} added, in place of the cluster's, so a lookup reads it whole. */
    public void addTags(String resourceId, Map<String, String> tags) {
        run(() -> {
            EmrCluster cluster = requireCluster(resourceId);
            rejectTerminatedTagging(cluster);
            Map<String, String> updated = new LinkedHashMap<>(cluster.getTags());
            updated.putAll(tags);
            cluster.setTags(updated);
            clusterStore.put(resourceId, cluster);
        });
    }

    /** Puts a new map, the held tags without {@code keys}, in place of the cluster's, so a lookup reads it whole. */
    public void removeTags(String resourceId, List<String> keys) {
        run(() -> {
            EmrCluster cluster = requireCluster(resourceId);
            rejectTerminatedTagging(cluster);
            Map<String, String> updated = new LinkedHashMap<>(cluster.getTags());
            keys.forEach(updated::remove);
            cluster.setTags(updated);
            clusterStore.put(resourceId, cluster);
        });
    }

    /**
     * The tags held on the cluster, session, Studio or notebook execution stored under {@code arn}, in the account it
     * names, read in place: the cluster of that id in the ARN's Region, or one recorded with no Region, as the tag
     * handlers find it, the session of that id recording that ARN, the tags it started with, or the Studio or execution
     * of that id in the ARN's Region; empty for an ARN naming nothing stored or naming anything else.
     */
    @Override
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "elasticmapreduce")) {
            return Map.of();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        String resource = parsed.resource();
        if (resource.startsWith(EmrStudioService.STUDIO_RESOURCE)) {
            return studioService().map(service -> service.storedTags(arn)).orElse(Map.of());
        }
        if (resource.startsWith(EmrNotebookExecutionService.EXECUTION_RESOURCE)) {
            return notebookExecutions != null ? notebookExecutions.get().storedTags(arn) : Map.of();
        }
        int session = resource.startsWith(CLUSTER_RESOURCE) ? resource.indexOf(SESSION_SEGMENT) : -1;
        if (session > 0) {
            return AccountAwareStorageBackend.readInAccount(sessionStore, parsed.accountId(),
                            resource.substring(session + SESSION_SEGMENT.length()))
                    .filter(stored -> arn.equals(stored.getArn()))
                    .map(stored -> heldTags(stored.getTags()))
                    .orElse(Map.of());
        }
        String clusterId = resourceIdOf(parsed, CLUSTER_RESOURCE);
        if (clusterId == null || !arn.equals(AwsArnUtils.Arn.of("elasticmapreduce", parsed.region(),
                parsed.accountId(), resource).toString())) {
            return Map.of();
        }
        return AccountAwareStorageBackend.readInAccount(clusterStore, parsed.accountId(), clusterId)
                .filter(cluster -> cluster.getRegion() == null || cluster.getRegion().equals(parsed.region()))
                .map(cluster -> heldTags(cluster.getTags()))
                .orElse(Map.of());
    }

    /** The id after {@code prefix} in the resource of an ARN naming one resource of that type; null for another. */
    static String resourceIdOf(AwsArnUtils.Arn arn, String prefix) {
        String resource = arn.resource();
        return resource.startsWith(prefix) && resource.indexOf('/', prefix.length()) < 0
                ? resource.substring(prefix.length()) : null;
    }

    /** A resource's tags as IAM's conditions read them: those with both a key and a value. */
    static Map<String, String> heldTags(Map<String, String> tags) {
        Map<String, String> held = new LinkedHashMap<>();
        if (tags != null) {
            tags.forEach((key, value) -> {
                if (key != null && value != null) {
                    held.put(key, value);
                }
            });
        }
        return held;
    }

    private Optional<EmrStudioService> studioService() {
        return studios != null ? Optional.of(studios.get()) : Optional.empty();
    }

    // ──────────────────────────── Helpers ────────────────────────────

    // ──────────────────────────── Scaling and termination policies ────────────────────────────

    public void putManagedScalingPolicy(String clusterId, JsonNode policy) {
        run(() -> {
            EmrCluster cluster = requireCluster(clusterId);
            rejectShutDownCluster(cluster, EmrService::jobFlowShutDownValidation);
            validateManagedScalingPolicy(policy);
            cluster.setManagedScalingPolicy(policy.toString());
            clusterStore.put(clusterId, cluster);
        });
    }

    /**
     * The cluster's managed scaling policy as raw JSON, or null when it has none. A cluster shutting down or ended
     * answers with the job flow message instead, as AWS was recorded doing (terraform-provider-aws#15541).
     */
    public String getManagedScalingPolicy(String clusterId) {
        return call(() -> {
            EmrCluster cluster = requireCluster(clusterId);
            rejectShutDownCluster(cluster, EmrService::jobFlowShutDownValidation);
            return cluster.getManagedScalingPolicy();
        });
    }

    public void removeManagedScalingPolicy(String clusterId) {
        run(() -> {
            EmrCluster cluster = requireCluster(clusterId);
            rejectShutDownCluster(cluster, EmrService::jobFlowShutDownValidation);
            cluster.setManagedScalingPolicy(null);
            clusterStore.put(clusterId, cluster);
        });
    }

    /**
     * AutoTerminationPolicy is optional in the request; an absent one is stored as an empty policy, whose idle timeout
     * is the default hour. The cluster counts its idle time from now, whether or not it had a policy before.
     */
    public void putAutoTerminationPolicy(String clusterId, JsonNode policy) {
        run(() -> {
            EmrCluster cluster = autoTerminationCluster(clusterId);
            rejectShutDownCluster(cluster, EmrService::jobFlowShutDownValidation);
            validateAutoTerminationPolicy(policy);
            cluster.setAutoTerminationSince(now());
            cluster.setAutoTerminationPolicy(
                    policy == null || policy.isMissingNode() || policy.isNull() ? "{}" : policy.toString());
            store(cluster);
        });
    }

    /** The cluster's auto termination policy as raw JSON, or null when it has none. */
    public String getAutoTerminationPolicy(String clusterId) {
        return call(() -> autoTerminationCluster(clusterId).getAutoTerminationPolicy());
    }

    public void removeAutoTerminationPolicy(String clusterId) {
        run(() -> {
            EmrCluster cluster = autoTerminationCluster(clusterId);
            rejectShutDownCluster(cluster, EmrService::jobFlowShutDownValidation);
            cluster.setAutoTerminationPolicy(null);
            cluster.setAutoTerminationSince(null);
            store(cluster);
        });
    }

    /**
     * The cluster an auto-termination policy operation names: an unknown one is refused with ValidationException, as
     * AWS answers all three, "Cluster id 'j-ZZZZZZZZZZZZZ' is not valid."
     */
    private EmrCluster autoTerminationCluster(String clusterId) {
        if (clusterId == null) {
            return requireCluster(null);
        }
        return findCluster(clusterId).orElseThrow(() -> new AwsException("ValidationException",
                "Cluster id '" + clusterId + "' is not valid.", 400));
    }

    /** Attaches an automatic scaling policy to a core or task instance group and returns the group. */
    public EmrInstanceGroup putAutoScalingPolicy(String clusterId, String instanceGroupId, JsonNode policy) {
        return call(() -> {
            EmrCluster cluster = requireCluster(clusterId);
            rejectShutDownCluster(cluster, EmrService::jobFlowShutDownValidation);
            EmrInstanceGroup group = requireInstanceGroup(cluster, instanceGroupId);
            requireAutoScalingRole(cluster);
            validateAutoScalingPolicy(policy, group.getInstanceGroupType());
            group.setAutoScalingPolicy(EmrAutomaticScaling.resolved(policy, clusterId).toString());
            clusterStore.put(clusterId, cluster);
            queueScalingCheck(cluster, group);
            return group;
        });
    }

    public void removeAutoScalingPolicy(String clusterId, String instanceGroupId) {
        run(() -> {
            EmrCluster cluster = requireCluster(clusterId);
            rejectShutDownCluster(cluster, EmrService::jobFlowShutDownValidation);
            EmrInstanceGroup group = requireInstanceGroup(cluster, instanceGroupId);
            group.setAutoScalingPolicy(null);
            clusterStore.put(clusterId, cluster);
            queueScalingCheck(cluster, group);
        });
    }

    // ──────────────────────────── Block public access ────────────────────────────

    /**
     * The account's block public access configuration in {@code region}. Until one is put, it is the
     * AWS default: enabled for every Region, with port 22 as an exception. The default is stored the
     * first time it is read, so its metadata stays the same on later reads.
     */
    public synchronized EmrBlockPublicAccess getBlockPublicAccess(String region) {
        return blockPublicAccessStore.get(region).orElseGet(() -> {
            EmrBlockPublicAccess setting = new EmrBlockPublicAccess();
            setting.setConfiguration(DEFAULT_BLOCK_PUBLIC_ACCESS);
            setting.setCreationDateTime(Instant.now());
            setting.setCreatedByArn(regionResolver.buildGlobalArn("iam", "root"));
            blockPublicAccessStore.put(region, setting);
            return setting;
        });
    }

    public synchronized void putBlockPublicAccess(String region, JsonNode configuration) {
        validateBlockPublicAccess(configuration);
        EmrBlockPublicAccess setting = new EmrBlockPublicAccess();
        setting.setConfiguration(configuration.toString());
        setting.setCreationDateTime(Instant.now());
        setting.setCreatedByArn(regionResolver.buildGlobalArn("iam", "root"));
        blockPublicAccessStore.put(region, setting);
    }

    // ──────────────────────────── Policy validation (from the API model) ────────────────────────────

    /** ComputeLimits is required, with UnitType, MinimumCapacityUnits and MaximumCapacityUnits. */
    static void validateManagedScalingPolicy(JsonNode policy) {
        if (policy == null || !policy.isObject()) {
            throw invalid("ManagedScalingPolicy is required.");
        }
        JsonNode limits = policy.path("ComputeLimits");
        if (!limits.isObject()) {
            throw invalid("ManagedScalingPolicy.ComputeLimits is required.");
        }
        if (!COMPUTE_LIMITS_UNIT_TYPES.contains(JsonNodes.asText(limits.path("UnitType"), ""))) {
            throw invalid("ComputeLimits.UnitType must be one of " + COMPUTE_LIMITS_UNIT_TYPES + ".");
        }
        if (!limits.path("MinimumCapacityUnits").isInt() || !limits.path("MaximumCapacityUnits").isInt()) {
            throw invalid("ComputeLimits.MinimumCapacityUnits and MaximumCapacityUnits are required.");
        }
        int min = JsonNodes.asInt(limits.get("MinimumCapacityUnits"), 0);
        int max = JsonNodes.asInt(limits.get("MaximumCapacityUnits"), 0);
        if (min < 0 || min > max) {
            throw invalid("ComputeLimits.MinimumCapacityUnits must be between 0 and MaximumCapacityUnits.");
        }
        for (String optional : List.of("MaximumOnDemandCapacityUnits", "MaximumCoreCapacityUnits")) {
            JsonNode value = limits.path(optional);
            if (!value.isMissingNode() && (!value.isInt() || JsonNodes.asInt(value, 0) < 0 || JsonNodes.asInt(value, 0) > max)) {
                throw invalid("ComputeLimits." + optional + " must be between 0 and MaximumCapacityUnits.");
            }
        }
        JsonNode strategy = policy.path("ScalingStrategy");
        if (!strategy.isMissingNode() && !SCALING_STRATEGIES.contains(JsonNodes.asText(strategy, ""))) {
            throw invalid("ScalingStrategy must be one of " + SCALING_STRATEGIES + ".");
        }
        checkUtilizationPerformanceIndex(policy.path("UtilizationPerformanceIndex"));
    }

    /**
     * The model bounds UtilizationPerformanceIndex to 1 to 100, and of those "Possible values are 1, 25, 50, 75 and
     * 100. If you set the index to values other than these, it results in a validation error" (Management Guide,
     * "Advanced Scaling for Amazon EMR"). The guide gives no message for the latter, so its wording is Floci's.
     */
    private static void checkUtilizationPerformanceIndex(JsonNode index) {
        if (index.isMissingNode() || index.isNull()) {
            return;
        }
        String path = "managedScalingPolicy.utilizationPerformanceIndex";
        if (!index.isIntegralNumber() || !JsonNodes.canConvertToInt(index)) {
            throw invalid("ManagedScalingPolicy.UtilizationPerformanceIndex must be an integer.");
        }
        String range = SmithyValidationErrors.outOfRange(path, JsonNodes.intValue(index), MIN_PERFORMANCE_INDEX,
                MAX_PERFORMANCE_INDEX);
        if (range != null) {
            throw SmithyValidationErrors.validationException(range);
        }
        if (!PERFORMANCE_INDEXES.contains(JsonNodes.intValue(index))) {
            throw new AwsException("ValidationException", "UtilizationPerformanceIndex must be one of "
                    + PERFORMANCE_INDEXES + ".", 400);
        }
    }

    /** IdleTimeout, when given, is 60 to 604800 seconds. */
    static void validateAutoTerminationPolicy(JsonNode policy) {
        if (policy == null || policy.isMissingNode() || policy.isNull()) {
            return;
        }
        if (!policy.isObject()) {
            throw invalid("AutoTerminationPolicy must be an object.");
        }
        JsonNode idle = policy.path("IdleTimeout");
        if (idle.isMissingNode() || idle.isNull()) {
            return;
        }
        // A Long member: another JSON type, a fraction included, is refused as the handler refuses one.
        if (!idle.isIntegralNumber() || !JsonNodes.canConvertToLong(idle)) {
            throw new AwsException("SerializationException", "IdleTimeout must be an integer", 400);
        }
        long seconds = JsonNodes.longValue(idle);
        if (seconds < MIN_IDLE_TIMEOUT_SECONDS || seconds > MAX_IDLE_TIMEOUT_SECONDS) {
            throw new AwsException("ValidationException", IDLE_TIMEOUT_OUT_OF_RANGE, 400);
        }
    }

    /**
     * A cluster takes an automatic scaling policy only with the role that attaches it: "When you create a cluster that
     * has an automatic scaling policy, you must use the --auto-scaling-role MyAutoScalingRole command to specify the
     * IAM role for automatic scaling" (Management Guide). PutAutoScalingPolicy's refusal, the same on every instance
     * group, is AWS's recorded one. No source gives RunJobFlow's or AddInstanceGroups', so theirs is Floci's reading,
     * the same refusal.
     */
    private static void requireAutoScalingRole(EmrCluster cluster) {
        if (cluster.getAutoScalingRole() == null || cluster.getAutoScalingRole().isBlank()) {
            throw new AwsException("ValidationException", "Auto Scaling Role should be specified for the cluster",
                    400);
        }
    }

    /**
     * The policies given with {@code groups}, as RunJobFlow and AddInstanceGroups give them, checked as
     * PutAutoScalingPolicy checks one: the cluster's role first, then each policy on its group.
     */
    private static void checkGivenPolicies(EmrCluster cluster, List<EmrInstanceGroup> groups) {
        if (groups.stream().noneMatch(group -> group.getAutoScalingPolicy() != null)) {
            return;
        }
        requireAutoScalingRole(cluster);
        for (EmrInstanceGroup group : groups) {
            if (group.getAutoScalingPolicy() != null) {
                validateAutoScalingPolicy(SNAPSHOT_MAPPER.readTree(group.getAutoScalingPolicy()),
                        group.getInstanceGroupType());
            }
        }
    }

    /**
     * Constraints (MinCapacity not above MaxCapacity) and at least one rule with Name, Action and
     * Trigger are required; only core and task instance groups scale automatically.
     */
    static void validateAutoScalingPolicy(JsonNode policy, String instanceGroupType) {
        if (policy == null || !policy.isObject()) {
            throw invalid("AutoScalingPolicy is required.");
        }
        if (!"CORE".equals(instanceGroupType) && !"TASK".equals(instanceGroupType)) {
            throw invalid("An automatic scaling policy can only be attached to a core or task instance group.");
        }
        JsonNode constraints = policy.path("Constraints");
        if (!constraints.path("MinCapacity").isInt() || !constraints.path("MaxCapacity").isInt()) {
            throw invalid("AutoScalingPolicy.Constraints.MinCapacity and MaxCapacity are required.");
        }
        if (JsonNodes.asInt(constraints.get("MinCapacity"), 0) < 0
                || JsonNodes.asInt(constraints.get("MinCapacity"), 0) > JsonNodes.asInt(constraints.get("MaxCapacity"), 0)) {
            throw invalid("Constraints.MinCapacity must be between 0 and MaxCapacity.");
        }
        JsonNode rules = policy.path("Rules");
        if (!rules.isArray() || rules.isEmpty()) {
            throw invalid("AutoScalingPolicy.Rules must contain at least one rule.");
        }
        Set<String> names = new HashSet<>();
        for (JsonNode rule : rules) {
            if (JsonNodes.asText(rule.path("Name"), "").isEmpty() || !rule.path("Action").isObject() || !rule.path("Trigger").isObject()) {
                throw invalid("Each scaling rule needs a Name, an Action and a Trigger.");
            }
            String name = JsonNodes.asText(rule.path("Name"), "");
            // "Rule names must be unique within a scaling policy."
            if (!names.add(name)) {
                throw invalid("Scaling rule " + name + " is named twice; rule names must be unique within a policy.");
            }
            validateScalingRule(name, rule);
        }
    }

    /**
     * What a rule needs for its alarm and its scaling to be made: the members the model requires, each enum one of its
     * values, periods of at least a second and no cooldown below none, as CloudWatch and Application Auto Scaling take
     * them, and a name its alarm's can be made of (see {@link EmrAutomaticScaling#MAX_RULE_NAME}). No source gives
     * AWS's answer to a rule without them, so the wording is Floci's.
     */
    private static void validateScalingRule(String name, JsonNode rule) {
        if (name.length() > EmrAutomaticScaling.MAX_RULE_NAME) {
            throw invalid("Scaling rule " + name + " has a name longer than " + EmrAutomaticScaling.MAX_RULE_NAME
                    + " characters.");
        }
        JsonNode action = rule.path("Action").path("SimpleScalingPolicyConfiguration");
        if (!action.path("ScalingAdjustment").isInt()) {
            throw invalid("Scaling rule " + name + " needs an Action.SimpleScalingPolicyConfiguration with a"
                    + " ScalingAdjustment.");
        }
        if (action.has("CoolDown") && !(action.path("CoolDown").isInt() && action.path("CoolDown").intValue() >= 0)) {
            throw invalid("Scaling rule " + name + " has a CoolDown that is not a whole number of seconds from 0.");
        }
        if (action.has("AdjustmentType")
                && !EmrAutomaticScaling.isAdjustmentType(JsonNodes.asText(action.path("AdjustmentType"), ""))) {
            throw invalid("Scaling rule " + name + " has an AdjustmentType that is not CHANGE_IN_CAPACITY,"
                    + " PERCENT_CHANGE_IN_CAPACITY or EXACT_CAPACITY.");
        }
        JsonNode alarm = rule.path("Trigger").path("CloudWatchAlarmDefinition");
        if (!EmrAutomaticScaling.isComparison(JsonNodes.asText(alarm.path("ComparisonOperator"), ""))
                || JsonNodes.asText(alarm.path("MetricName"), "").isEmpty() || !alarm.path("Period").isInt()
                || !alarm.path("Threshold").isNumber()) {
            throw invalid("Scaling rule " + name + " needs a Trigger.CloudWatchAlarmDefinition with a"
                    + " ComparisonOperator, a MetricName, a Period and a Threshold.");
        }
        if (alarm.path("Period").intValue() < 1
                || alarm.has("EvaluationPeriods") && !(alarm.path("EvaluationPeriods").isInt()
                        && alarm.path("EvaluationPeriods").intValue() >= 1)) {
            throw invalid("Scaling rule " + name + " has a Period or EvaluationPeriods that is not a whole number"
                    + " from 1.");
        }
        if (alarm.has("Statistic") && !EmrAutomaticScaling.isStatistic(JsonNodes.asText(alarm.path("Statistic"), ""))) {
            throw invalid("Scaling rule " + name + " has a Statistic that is not SAMPLE_COUNT, AVERAGE, SUM, MINIMUM"
                    + " or MAXIMUM.");
        }
        if (alarm.has("Unit") && !EmrAutomaticScaling.UNITS.contains(JsonNodes.asText(alarm.path("Unit"), ""))) {
            throw invalid("Scaling rule " + name + " has a Unit that is not one of the CloudWatch units.");
        }
    }

    /** BlockPublicSecurityGroupRules is required; each port range needs MinRange, within 0 to 65535. */
    static void validateBlockPublicAccess(JsonNode configuration) {
        if (configuration == null || !configuration.isObject()
                || !configuration.path("BlockPublicSecurityGroupRules").isBoolean()) {
            throw invalid("BlockPublicAccessConfiguration.BlockPublicSecurityGroupRules is required.");
        }
        JsonNode ranges = configuration.path("PermittedPublicSecurityGroupRuleRanges");
        if (ranges.isMissingNode()) {
            return;
        }
        if (!ranges.isArray()) {
            throw invalid("PermittedPublicSecurityGroupRuleRanges must be a list.");
        }
        for (JsonNode range : ranges) {
            if (!range.path("MinRange").isInt()) {
                throw invalid("Each port range needs a MinRange.");
            }
            int min = JsonNodes.asInt(range.get("MinRange"), 0);
            JsonNode maxRange = range.path("MaxRange");
            if (!maxRange.isMissingNode() && !maxRange.isInt()) {
                throw invalid("Port range MaxRange must be an integer.");
            }
            int max = maxRange.isInt() ? JsonNodes.asInt(maxRange, 0) : min;
            if (min < 0 || max > MAX_PORT || min > max) {
                throw invalid("Port range " + min + "-" + max + " must lie within 0-" + MAX_PORT + ", MinRange first.");
            }
        }
    }

    /** Each BootstrapActionConfig needs a Name and a ScriptBootstrapAction with a Path. */
    static void validateBootstrapActions(JsonNode actions) {
        if (!actions.isArray()) {
            throw invalid("BootstrapActions must be a list.");
        }
        for (JsonNode action : actions) {
            if (JsonNodes.asText(action.path("Name"), "").isEmpty()
                    || JsonNodes.asText(action.path("ScriptBootstrapAction").path("Path"), "").isEmpty()) {
                throw invalid("Each bootstrap action needs a Name and a ScriptBootstrapAction.Path.");
            }
        }
    }

    private EmrCluster clusterOwning(String region, String instanceGroupId) {
        if (instanceGroupId == null) {
            throw invalid("InstanceGroupId is required.");
        }
        return clusterWithGroup(region, instanceGroupId)
                .map(this::settle)
                .orElseThrow(() -> invalid("Instance group " + instanceGroupId + " is not valid."));
    }

    /** The caller's cluster in the Region that has the instance group, as stored. */
    private Optional<EmrCluster> clusterWithGroup(String region, String instanceGroupId) {
        return clusterStore.scan(k -> true).stream()
                .filter(c -> region.equals(c.getRegion()))
                .filter(c -> c.getInstanceGroups().stream().anyMatch(g -> instanceGroupId.equals(g.getId())))
                .findFirst();
    }

    /**
     * What a listing's marker resumes only, as a JSON list: the operation, the account, the Region and each filter, an
     * absent filter told apart from any value. A marker from another account, Region or filter is then refused, rather
     * than resuming this listing at its cursor.
     */
    static String listingNamespace(String operation, String accountId, String region, String... filters) {
        List<String> parts = new ArrayList<>(Arrays.asList(operation, accountId, region));
        parts.addAll(Arrays.asList(filters));
        try {
            return SNAPSHOT_MAPPER.writeValueAsString(parts);
        } catch (JacksonException e) {
            throw new IllegalStateException("Cannot write a listing's namespace", e);
        }
    }

    static AwsException invalid(String message) {
        return new AwsException("InvalidRequestException", message, 400);
    }

    private static boolean outOfStepConcurrencyRange(int level) {
        return level < 1 || level > MAX_STEP_CONCURRENCY;
    }

    private static String stepConcurrencyOutOfRange(int level) {
        return "The StepConcurrencyLevel " + level + " is not valid: it must be from 1 to " + MAX_STEP_CONCURRENCY
                + ".";
    }

    private static String tooManyActiveSteps(long active) {
        return "Only " + MAX_ACTIVE_STEPS + " steps can be PENDING or RUNNING at any given time, and this would make "
                + active + ".";
    }

    // A step PENDING or RUNNING, one whose cancel is pending among them, as it still runs.
    private static boolean activeStep(EmrStep step) {
        return EmrClusterLifecycle.PENDING.equals(step.getState())
                || EmrClusterLifecycle.RUNNING.equals(step.getState())
                || EmrClusterLifecycle.CANCEL_PENDING.equals(step.getState());
    }

    // Whether a cluster of releaseLabel takes CancelSteps: from 4.8.0 on but 5.0.0; a label not of the emr-x.y.z form
    // is taken as current.
    static boolean cancelsSteps(String releaseLabel) {
        return releaseAtLeast(releaseLabel, 4, 8, 0) && !"emr-5.0.0".equals(releaseLabel);
    }

    /**
     * Whether {@code releaseLabel} is {@code major.minor.patch} or later; a label not of the emr-x.y.z form, such as
     * the AWS runtime for Apache Spark's, is taken as current.
     */
    static boolean releaseAtLeast(String releaseLabel, int major, int minor, int patch) {
        Matcher version = RELEASE_VERSION.matcher(releaseLabel == null ? "" : releaseLabel);
        if (!version.matches()) {
            return true;
        }
        int[] label = {Integer.parseInt(version.group(1)), Integer.parseInt(version.group(2)),
                Integer.parseInt(version.group(3))};
        return Arrays.compare(label, new int[]{major, minor, patch}) >= 0;
    }

    // Whether a cluster's in-transit encryption has PEM certificates, which its nodes then hold, and its release is
    // major.minor.patch or later, the release from which EMR serves an application's endpoint over TLS with them.
    private static boolean pemTlsFrom(EmrCluster cluster, int major, int minor, int patch) {
        return cluster.getTlsCertificates() != null && releaseAtLeast(cluster.getReleaseLabel(), major, minor, patch);
    }

    // Why a cluster gets no instance group or fleet of the other kind: "The configuration option you choose applies to
    // all nodes, it applies for the lifetime of the cluster, and instance fleets and instance groups cannot coexist in
    // a cluster."
    private static String fleetsAndGroupsApart(String clusterId, String uses) {
        return "Cluster " + clusterId + " uses " + uses + ", and instance fleets and instance groups cannot coexist"
                + " in a cluster.";
    }

    /**
     * ModifyInstanceFleet's answer for a job flow that is shutting down or ended, ErrorCode member included.
     * AddInstanceFleet and ModifyCluster give it too, as their models also declare InvalidRequestException.
     */
    private static AwsException jobFlowShutDown() {
        return new AwsException("InvalidRequestException", JOB_FLOW_SHUT_DOWN, 400,
                Map.of("ErrorCode", "INVALID_JOB_SHUT_DOWN"));
    }

    /**
     * AddJobFlowSteps' and GetManagedScalingPolicy's answer for a job flow that is shutting down or ended. The
     * operations whose models, like theirs, declare no InvalidRequestException give it too: AddInstanceGroups, the
     * Set* setters, and Put and Remove of the managed scaling, auto-termination and automatic scaling policies.
     */
    private static AwsException jobFlowShutDownValidation() {
        return new AwsException("ValidationException", JOB_FLOW_SHUT_DOWN, 400);
    }

    /**
     * Refuses a call on a cluster that is shutting down or ended with {@code answer}, the job flow message in the
     * code the operation's model points at. AWS's answer is recorded for AddJobFlowSteps, ModifyInstanceFleet and
     * GetManagedScalingPolicy, and Terraform's provider expects it from RemoveManagedScalingPolicy; the other
     * operations calling this, documented for running clusters, take it from them.
     */
    private static void rejectShutDownCluster(EmrCluster cluster, Supplier<AwsException> answer) {
        if (isShutDown(cluster)) {
            throw answer.get();
        }
    }

    /**
     * AddTags and RemoveTags on an ended cluster: the Management Guide's "you cannot add, edit, or remove tags
     * from a terminated cluster" names no error, so the message is the one a tagging tool matches from AWS, in
     * the InvalidRequestException both models declare.
     */
    private static void rejectTerminatedTagging(EmrCluster cluster) {
        if (EmrClusterLifecycle.isTerminated(cluster.getState())) {
            throw invalid("Tags cannot be modified on terminated clusters.");
        }
    }

    private static EmrInstanceGroup requireInstanceGroup(EmrCluster cluster, String instanceGroupId) {
        if (instanceGroupId == null) {
            throw invalid("InstanceGroupId is required.");
        }
        return cluster.getInstanceGroups().stream()
                .filter(group -> instanceGroupId.equals(group.getId()))
                .findFirst()
                .orElseThrow(() -> invalid("Instance group " + instanceGroupId + " is not in cluster " + cluster.getId() + "."));
    }

    private EmrCluster requireCluster(String id) {
        if (id == null) {
            throw new AwsException("InvalidRequestException", "ClusterId is required.", 400);
        }
        return findCluster(id).orElseThrow(() -> new AwsException(
                "InvalidRequestException", "Cluster id '" + id + "' is not valid.", 400));
    }

    /**
     * Clusters are stored by id for every region; a request sees only its own region's, and one from
     * another region reads as an unknown id. A cluster recorded without a region stays reachable.
     */
    private Optional<EmrCluster> findCluster(String id) {
        String region = regionResolver.getRegion();
        return clusterStore.get(id).filter(c -> c.getRegion() == null || c.getRegion().equals(region))
                .map(this::settle);
    }

    /**
     * The Set* setters: an unknown id is passed over, and one cluster shutting down or ended refuses the
     * request before any of the clusters it names is changed.
     */
    private void mutateClusters(List<String> ids, Consumer<EmrCluster> mutation) {
        List<EmrCluster> clusters = ids.stream().map(this::findCluster).flatMap(Optional::stream).toList();
        clusters.forEach(c -> rejectShutDownCluster(c, EmrService::jobFlowShutDownValidation));
        for (EmrCluster c : clusters) {
            mutation.accept(c);
            clusterStore.put(c.getId(), c);
        }
    }

    /**
     * When the cluster began to shut down, if it has: as it began terminating, or else as it ended, or else
     * {@code now}; null while it runs. A session or notebook execution on it ends then.
     */
    static Instant shutDownAt(EmrCluster cluster, Instant now) {
        if (!isShutDown(cluster)) {
            return null;
        }
        return cluster.getTerminatingDateTime() != null ? cluster.getTerminatingDateTime()
                : cluster.getEndDateTime() != null ? cluster.getEndDateTime() : now;
    }

    /** Adds the violation of an enum member whose value is not one of {@code allowed}, as AWS's validation words it. */
    static void checkEnum(List<String> violations, String member, String value, List<String> allowed) {
        if (value != null && !allowed.contains(value)) {
            violations.add(SmithyValidationErrors.notInEnum(value, member, allowed));
        }
    }

    /** Shutting down or ended: "A job flow that is shutting down, terminated, or finished may not be modified." */
    static boolean isShutDown(EmrCluster cluster) {
        return EmrClusterLifecycle.TERMINATING.equals(cluster.getState())
                || EmrClusterLifecycle.isTerminated(cluster.getState());
    }

    /** The only states in which a cluster's instance groups and fleets may be modified. */
    private static boolean runsOrWaits(EmrCluster cluster) {
        return EmrClusterLifecycle.RUNNING.equals(cluster.getState())
                || EmrClusterLifecycle.WAITING.equals(cluster.getState());
    }

    /**
     * Runs {@code body} holding the service, then publishes the events it queued once it no longer
     * does, so a rule's target that calls EMR never waits on the call that made the change. Every
     * call that reads a cluster runs this way, since reading one brings it up to date.
     */
    private <T> T call(Supplier<T> body) {
        try {
            synchronized (this) {
                return body.get();
            }
        } finally {
            eventPublisher.publishQueued();
            deliverQueuedScaling();
        }
    }

    private void run(Runnable body) {
        call(() -> {
            body.run();
            return null;
        });
    }

    /** An instance group whose automatic scaling is to be put in line with what is stored, in its account. */
    private record ScalingCheck(String accountId, String region, String clusterId, String groupId) { }

    // A policy given with its group as the cluster or the group is created names the cluster as a put one does.
    private static void resolveAutoScalingPolicy(EmrInstanceGroup group, String clusterId) {
        if (group.getAutoScalingPolicy() != null) {
            group.setAutoScalingPolicy(EmrAutomaticScaling.resolved(
                    SNAPSHOT_MAPPER.readTree(group.getAutoScalingPolicy()), clusterId).toString());
        }
    }

    private void queueScalingCheck(EmrCluster cluster, EmrInstanceGroup group) {
        scalingChecks.add(new ScalingCheck(regionResolver.getAccountId(), regionOf(cluster), cluster.getId(),
                group.getId()));
    }

    // Each of the cluster's groups with an automatic scaling policy.
    private void queueScalingChecks(EmrCluster cluster) {
        cluster.getInstanceGroups().stream().filter(group -> group.getAutoScalingPolicy() != null)
                .forEach(group -> queueScalingCheck(cluster, group));
    }

    // The queued checks go where events are delivered, off the calling thread: an alarm action's resize calls this
    // service holding the lock of its target, which attaching takes.
    private void deliverQueuedScaling() {
        if (!scalingChecks.isEmpty()) {
            wakeups.deliver(this::checkQueuedScaling);
        }
    }

    /**
     * Puts the queued groups' automatic scaling in line with what is stored, each in its account. Two checks of one
     * group wait for each other, and each reads the group as it is then, so the last leaves what was stored last
     * whatever the order they ran in.
     */
    private void checkQueuedScaling() {
        ScalingCheck check;
        while ((check = scalingChecks.poll()) != null) {
            ScalingCheck queued = check;
            try {
                RequestScopes.runAs(queued.accountId(), queued.region(), () -> alignScaling(queued));
            } catch (RuntimeException e) {
                LOG.warnv(e, "EMR could not attach or detach the automatic scaling policy of instance group {0} of"
                        + " cluster {1} in account {2}", queued.groupId(), queued.clusterId(), queued.accountId());
            }
        }
    }

    // Reads the group's policy, none once its cluster has ended, and attaches it in place of what is attached.
    private void alignScaling(ScalingCheck check) {
        Object lock = scalingLocks[Math.floorMod(Objects.hash(check.accountId(), check.clusterId(), check.groupId()),
                scalingLocks.length)];
        synchronized (lock) {
            JsonNode policy;
            String role;
            synchronized (this) {
                EmrCluster cluster = findCluster(check.clusterId()).orElse(null);
                String stored = cluster == null || EmrClusterLifecycle.isTerminated(cluster.getState()) ? null
                        : cluster.getInstanceGroups().stream().filter(group -> check.groupId().equals(group.getId()))
                        .map(EmrInstanceGroup::getAutoScalingPolicy).filter(Objects::nonNull).findFirst()
                        .orElse(null);
                policy = stored == null ? null : SNAPSHOT_MAPPER.readTree(stored);
                role = cluster == null ? null : cluster.getAutoScalingRole();
            }
            eventPublisher.publishQueued();
            automaticScaling.align(check.clusterId(), check.groupId(), policy, role, check.region());
        }
    }

    /**
     * A copy of the cluster for a call to answer from: the timer goes on changing the stored one, and an
     * answer built from it after the service is let go could mix two of its states.
     */
    private static EmrCluster snapshotOf(EmrCluster cluster) {
        return SNAPSHOT_MAPPER.convertValue(cluster, EmrCluster.class);
    }

    /**
     * The cluster as it stands now: every change due by now made, stored if there was one. A step a
     * container ran that no thread runs any more, since Floci stopped while it ran, is FAILED.
     */
    private EmrCluster settle(EmrCluster cluster) {
        boolean interrupted = failInterruptedSteps(cluster) | failInterruptedBootstrap(cluster);
        boolean changed = advance(cluster) || interrupted;
        if (changed) {
            clusterStore.put(cluster.getId(), cluster);
        }
        releaseEnded(cluster);
        wakeForNextChange(cluster);
        return cluster;
    }

    /** A cluster whose bootstrap no thread runs any more, since Floci stopped while it ran, ends. */
    private boolean failInterruptedBootstrap(EmrCluster cluster) {
        if (bootstrapRunner == null || !bootstrapsInContainer(cluster)
                || bootstrapping.contains(clusterKey(regionResolver.getAccountId(), cluster.getId()))) {
            return false;
        }
        lifecycle.bootstrapEnded(cluster, null, EmrClusterLifecycle.INTERNAL_ERROR, BOOTSTRAP_INTERRUPTED, List.of(),
                now(), regionOf(cluster));
        return true;
    }

    private static boolean bootstrapsInContainer(EmrCluster cluster) {
        return EmrClusterLifecycle.BOOTSTRAPPING.equals(cluster.getState()) && cluster.isBootstrapInContainer();
    }

    // What an ended cluster kept goes once no step of it still runs in a container: its bootstrap's image and
    // its storage. Its sessions end as it shuts down, their servers with them, whether or not a session is read.
    private void releaseEnded(EmrCluster cluster) {
        endSessionsOf(cluster);
        releaseBootstrapImage(cluster);
        releaseStorage(cluster);
        if (EmrClusterLifecycle.isTerminated(cluster.getState())) {
            String key = regionResolver.getAccountId() + "/" + cluster.getId();
            interfacesUsed.remove(key);
            lastLooks.remove(key);
            idleLooks.remove(key);
            unansweredLooks.remove(key);
        }
    }

    // A cluster shutting down ends its sessions that have not ended, as "Terminating the cluster also ends any sessions
    // still running on it", and stops their servers.
    private void endSessionsOf(EmrCluster cluster) {
        Instant now = now();
        if (EmrService.shutDownAt(cluster, now) == null) {
            return;
        }
        // The commands run on it stop too, and end as stopped.
        clusterRuns.forEach((runId, clusterId) -> {
            if (clusterId.equals(cluster.getId())) {
                stopOnCluster(runId);
            }
        });
        if (!cluster.isSessionEnabled()) {
            return;
        }
        for (EmrSession session : sessionStore.scan(key -> true)) {
            if (cluster.getId().equals(session.getClusterId()) && EmrSessions.settle(cluster, session, now)) {
                sessionStore.put(session.getId(), session);
                if (EmrSessions.ended(session)) {
                    sessionServers.stop(session.getId());
                }
            }
        }
    }

    // Whether a server of the cluster's sessions, or a command run on it, is still there, its container perhaps still
    // on its storage.
    private boolean sessionServersRunning(EmrCluster cluster) {
        if (clusterRuns.containsValue(cluster.getId())) {
            return true;
        }
        return cluster.isSessionEnabled() && sessionStore.scan(key -> true).stream()
                .anyMatch(session -> cluster.getId().equals(session.getClusterId())
                        && sessionServers.runs(session.getId()));
    }

    private boolean stepsExecuting(EmrCluster cluster, String accountId) {
        return cluster.getSteps().stream().anyMatch(step -> executing.contains(stepKey(accountId, step.getId())));
    }

    /**
     * Once a cluster has ended and no step of it still runs in a container, the image its bootstrap left
     * goes, off the service's lock. The cluster names it until it is gone, and while a thread removes it, it
     * is not removed again.
     */
    private void releaseBootstrapImage(EmrCluster cluster) {
        List<String> images = new ArrayList<>(cluster.getNodeBootstrapImages().values());
        images.addAll(cluster.getRetiredBootstrapImages());
        if (cluster.getBootstrapImage() != null) {
            images.add(cluster.getBootstrapImage());
        }
        if (images.isEmpty() || bootstrapRunner == null || !EmrClusterLifecycle.isTerminated(cluster.getState())) {
            return;
        }
        String accountId = regionResolver.getAccountId();
        if (stepsExecuting(cluster, accountId)) {
            return;
        }
        String clusterId = cluster.getId();
        String region = regionOf(cluster);
        for (String image : images) {
            if (imagesBeingRemoved.add(image)) {
                stepExecutor.execute(() -> {
                    boolean gone = bootstrapRunner.removeImage(image);
                    RequestScopes.runAs(accountId, region,
                            () -> run(() -> bootstrapImageRemoved(clusterId, image, gone)));
                });
            }
        }
    }

    // A thread's removal of a cluster's image has ended: the cluster names it no more once it is gone.
    private void bootstrapImageRemoved(String clusterId, String image, boolean gone) {
        imagesBeingRemoved.remove(image);
        if (!gone) {
            return;
        }
        clusterStore.get(clusterId).ifPresent(cluster -> {
            boolean primary = image.equals(cluster.getBootstrapImage());
            if (primary) {
                cluster.setBootstrapImage(null);
            }
            boolean node = cluster.getNodeBootstrapImages().values().removeIf(image::equals);
            boolean retired = cluster.getRetiredBootstrapImages().remove(image);
            if (primary || node || retired) {
                clusterStore.put(clusterId, cluster);
            }
        });
    }

    /**
     * Once a cluster has ended and no step of it still runs in a container, its storage goes, off the service's
     * lock, as its bootstrap's image does: the cluster keeps it until it is gone, and while a thread removes it,
     * it is not removed again.
     */
    private void releaseStorage(EmrCluster cluster) {
        if (!cluster.isStorageCreated() || clusterStorage == null
                || !EmrClusterLifecycle.isTerminated(cluster.getState())) {
            return;
        }
        String accountId = regionResolver.getAccountId();
        String key = clusterKey(accountId, cluster.getId());
        // A session's server still there keeps it too; once the last has gone, the release is tried again.
        if (stepsExecuting(cluster, accountId) || sessionServersRunning(cluster) || !storageBeingRemoved.add(key)) {
            return;
        }
        String clusterId = cluster.getId();
        String region = regionOf(cluster);
        // Its kept history goes once its 30 days have passed, whether or not a link ever asked for it.
        Instant ended = cluster.getEndDateTime() != null ? cluster.getEndDateTime() : now();
        wakeups.at(ended.plus(HISTORY_KEPT).plus(HISTORY_SWEEP_MARGIN), this::removeExpiredHistories);
        stepExecutor.execute(() -> {
            // What its history interfaces show goes into its kept history first, which outlives the rest; a copy that
            // failed keeps the storage that holds it, which the cluster's next release, or a restart, tries again.
            boolean gone = clusterStorage.keepHistory(clusterId) && clusterStorage.remove(clusterId);
            RequestScopes.runAs(accountId, region, () -> run(() -> storageRemoved(clusterId, key, gone)));
        });
    }

    // A thread's removal of a cluster's storage has ended: the cluster keeps it no more once it is gone.
    private void storageRemoved(String clusterId, String key, boolean gone) {
        storageBeingRemoved.remove(key);
        if (!gone) {
            return;
        }
        clusterStore.get(clusterId).filter(EmrCluster::isStorageCreated).ifPresent(cluster -> {
            cluster.setStorageCreated(false);
            clusterStore.put(clusterId, cluster);
        });
    }

    private boolean failInterruptedSteps(EmrCluster cluster) {
        boolean ended = false;
        for (EmrStep step : List.copyOf(cluster.getSteps())) {
            if (leftByARestart(step)) {
                lifecycle.stepEnded(cluster, step, EmrSparkSteps.INTERRUPTED, now(), regionOf(cluster));
                ended = true;
            }
        }
        return ended;
    }

    /**
     * Whether a step a container ran is one no thread runs any more, since Floci stopped while it ran: it ends,
     * FAILED, or CANCELLED when its cancel was pending. Without the docker runner mode only one whose cancel was
     * pending is, as nothing would end it; a RUNNING one completes by time there.
     */
    private boolean leftByARestart(EmrStep step) {
        if (sparkRunner == null) {
            return EmrClusterLifecycle.CANCEL_PENDING.equals(step.getState());
        }
        return runsInContainer(step) && !executing.contains(stepKey(regionResolver.getAccountId(), step.getId()));
    }

    // A step a container runs: RUNNING, or CANCEL_PENDING until its driver is gone.
    private static boolean runsInContainer(EmrStep step) {
        return EmrClusterLifecycle.holdsAPlace(step) && step.isRunInContainer();
    }

    private static Optional<EmrStep> stepOf(EmrCluster cluster, String stepId) {
        return cluster.getSteps().stream().filter(step -> step.getId().equals(stepId)).findFirst();
    }

    private static String stepKey(String accountId, String stepId) {
        return accountId + "/" + stepId;
    }

    private static String clusterKey(String accountId, String clusterId) {
        return accountId + "/" + clusterId;
    }

    /**
     * The role a step's driver runs as: the step's runtime role, or else the role of the cluster's EC2
     * instance profile, its {@code JobFlowRole}, given by name or ARN; null when IAM knows neither, and the
     * driver then has the account's placeholder credentials. The guide's "Runtime roles for Amazon EMR
     * steps": without them, clusters "ran Amazon EMR jobs or queries with permissions based on the IAM
     * policy attached to the instance profile that you used to launch the cluster".
     */
    private String executionRole(EmrCluster cluster, EmrStep step, String accountId) {
        return step.getExecutionRoleArn() != null
                ? step.getExecutionRoleArn() : instanceProfileRole(cluster, accountId);
    }

    /**
     * The role of the cluster's EC2 instance profile, its {@code JobFlowRole}, given by name or by the profile's own
     * ARN, as IAM's passed-role check finds it ({@link IamService#instanceProfileNamed}), or null.
     */
    private String instanceProfileRole(EmrCluster cluster, String accountId) {
        String profile = cluster.getJobFlowRole();
        if (profile == null || iamService == null) {
            return null;
        }
        return IamService.instanceProfileNamed(iamService, accountId, profile)
                .filter(found -> found.getRoleNames() != null && found.getRoleNames().size() == 1)
                .flatMap(found -> iamService.findRole(accountId, found.getRoleNames().getFirst()))
                .map(IamRole::getArn)
                .orElse(null);
    }

    /**
     * Ends a step its thread ran, COMPLETED when {@code failure} is null and FAILED otherwise, or CANCELLED when a
     * cancel had made it CANCEL_PENDING, unless a reset came since it started or the step is past running:
     * cancelled, or on a cluster that ended.
     */
    private void stepEnded(StepLaunch launch, String failure) {
        if (launch.launchedIn() != generation) {
            return;
        }
        // Read while the step still counts as running, so it is not taken for one a restart left.
        Optional<EmrCluster> found = findCluster(launch.clusterId());
        executing.remove(stepKey(launch.accountId(), launch.stepId()));
        EmrStep step = found.flatMap(cluster -> stepOf(cluster, launch.stepId())).orElse(null);
        if (step == null || !EmrClusterLifecycle.holdsAPlace(step)) {
            // A step of a cluster that has ended no longer runs: what the cluster kept may go with it, its last one.
            found.ifPresent(this::releaseEnded);
            return;
        }
        EmrCluster cluster = found.get();
        lifecycle.stepEnded(cluster, step, failure, now(), regionOf(cluster));
        store(cluster);
        LOG.infov("EMR step {0} of cluster {1} ended {2}", step.getId(), cluster.getId(), step.getState());
    }

    /**
     * A step's driver was stopped. A cancel has made the step CANCEL_PENDING, which is CANCELLED now that its driver
     * is gone, and makes room for the next; its cluster's end has ended it already. One still RUNNING, or
     * CANCEL_PENDING, that Floci itself stopped, by a reset's teardown or its shutdown, is left as it is, still
     * counted as running: the reset wipes it, a restart ends it, and what its end leads to, which could start the
     * next step after the teardown has passed, does not happen now.
     */
    private void driverStopped(StepLaunch launch) {
        if (stillRunning(launch)) {
            return;
        }
        Optional<EmrCluster> found = clusterStore.get(launch.clusterId());
        Optional<EmrStep> cancelPending = found.flatMap(cluster -> stepOf(cluster, launch.stepId()))
                .filter(step -> EmrClusterLifecycle.CANCEL_PENDING.equals(step.getState()));
        if (cancelPending.isPresent() && teardowns.get() != launch.teardownsBefore()) {
            return;
        }
        executing.remove(stepKey(launch.accountId(), launch.stepId()));
        if (cancelPending.isPresent() && launch.launchedIn() == generation) {
            EmrCluster cluster = found.get();
            lifecycle.stepEnded(cluster, cancelPending.get(), null, now(), regionOf(cluster));
            store(cluster);
            return;
        }
        found.ifPresent(this::releaseEnded);
    }

    /**
     * Why a step whose driver ended this way, by itself or before it could start, failed, or null when it
     * did not. No source gives AWS's wording for these; they are Floci's.
     */
    private static String failureOf(SparkJobRunner.Job job, SparkJobRunner.Outcome outcome) {
        if (outcome.exitCode() != null) {
            String ended = job.command() != null ? "The step's command" : "The Spark driver";
            return outcome.exitCode() == 0 ? null : ended + " exited with code " + outcome.exitCode() + ".";
        }
        return "The step could not start: " + outcome.failure();
    }

    // Whether a step's driver may still start, or go on: one cancelled, on a cluster that ended, or a reset
    // removed, is past it.
    private synchronized boolean stillRunning(StepLaunch launch) {
        return launch.launchedIn() == generation && clusterStore.get(launch.clusterId())
                .flatMap(cluster -> stepOf(cluster, launch.stepId()))
                .filter(step -> EmrClusterLifecycle.RUNNING.equals(step.getState())).isPresent();
    }

    /**
     * Whether a step's driver may go on, in its reset: RUNNING, or, once its driver runs, interrupted and free to end
     * on its own. One interrupted before its driver started has no process to signal, so it does not start.
     */
    private synchronized boolean mayGoOn(StepLaunch launch, boolean driverStarted) {
        return launch.launchedIn() == generation && clusterStore.get(launch.clusterId())
                .flatMap(cluster -> stepOf(cluster, launch.stepId()))
                .filter(step -> EmrClusterLifecycle.RUNNING.equals(step.getState()) || (driverStarted
                        && EmrClusterLifecycle.CANCEL_PENDING.equals(step.getState()) && step.isInterrupted()))
                .isPresent();
    }

    // Whether a command's cluster still runs, in the reset it was handed off in.
    private synchronized boolean commandGoing(CommandLaunch launch) {
        return launch.launchedIn() == generation && clusterStore.get(launch.clusterId())
                .filter(cluster -> shutDownAt(cluster, now()) == null).isPresent();
    }

    private synchronized boolean resetSince(StepLaunch launch) {
        return launch.launchedIn() != generation;
    }

    /**
     * Where a container runs on the cluster, a step's or a session's server's: the cluster's storage, where it is made
     * (null for none); the image, the one its bootstrap left, which holds what its release's does, else the template's;
     * the release's image, resolved on the container's thread, for a cluster whose bootstrap left none; what starts
     * the cluster's HDFS on its primary node; and that node.
     */
    private record OnCluster(SparkJobRunner.Storage storage, String image, Supplier<String> releaseImage,
                             BiFunction<SparkJobRunner.Job, BooleanSupplier, SparkJobRunner.Storage> hdfs, Instance primary) {
    }

    /**
     * Where a container runs on the cluster, {@link OnCluster}, with the cluster's storage made where {@code storage}
     * says one needs it and Floci keeps clusters' storage. An EMR cluster runs HDFS on its primary node, which the
     * container's thread starts when it is not running: a NameNode and a DataNode, on a cluster with Hive or HCatalog
     * its metastore service, and on one that runs YARN a ResourceManager and a NodeManager, in a container of the
     * image its steps run in, as an EMR cluster's nodes hold every application it installs, or else of the release's
     * Hive image, the one with HDFS's daemons. A cluster with Trino alone from emr-7.14.0 runs none of HDFS and YARN
     * ({@link EmrSparkSteps#trinoAlone}): its primary node runs the metastore that EMR installs with Trino, and Trino,
     * where Floci runs its Trino, and nothing otherwise, its steps getting the cluster's volumes alone, and its
     * network, where its instance metadata relay answers them.
     */
    private OnCluster onCluster(EmrCluster cluster, String accountId, String region, boolean storage) {
        SparkJobRunner.Storage volumes = null;
        if (storage && clusterStorage != null) {
            volumes = clusterStorage.volumes(cluster.getId());
            cluster.setStorageCreated(true);
            String known = cluster.getId();
            clusterStorage.identify(known, node -> nodeIdentity(known, accountId, region, node));
            String hbaseRefusal = installsFlociHbase(cluster) ? hbaseRefusal(cluster) : null;
            if (hbaseRefusal != null) {
                // Failing closed, as for a query engine: none of it starts, and the rest of the cluster carries on.
                LOG.warnv("The HBase of EMR cluster {0} does not run: {1}", known, hbaseRefusal);
            }
            Map<String, String> hdfsSettings = securityHdfsSite(cluster, primaryConfigurations(cluster));
            if (!runsYarn(cluster) && !EmrSparkSteps.trinoAlone(cluster.getReleaseLabel(), cluster.getApplications(),
                    SNAPSHOT_MAPPER) && !hdfsSettings.isEmpty()) {
                // Its nodes take them with its YARN (ClusterStorage.Yarn#hdfsSite), as its HDFS's other settings, and
                // its certificates too (ClusterStorage.Yarn#tls).
                LOG.warnv("The HDFS of EMR cluster {0} does not take the settings its security configuration gave it,"
                        + " {1}: the cluster runs no YARN", known, hdfsSettings.keySet());
            }
        }
        String image = cluster.getBootstrapImage() != null ? cluster.getBootstrapImage() : imageTemplate;
        Supplier<String> releaseImage = cluster.getBootstrapImage() == null ? releaseImage(cluster) : null;
        String clusterId = cluster.getId();
        String hdfsHost = masterPrivateDnsName(cluster);
        String hdfsImage = hdfsImage(cluster.getReleaseLabel());
        Supplier<ClusterStorage.Yarn> nodeYarn = runsYarn(cluster) ? currentYarn(cluster, accountId, region) : null;
        ClusterStorage.QueryEngine queryEngine = queryEngine(cluster, accountId, region);
        boolean withHdfs = !EmrSparkSteps.trinoAlone(cluster.getReleaseLabel(), cluster.getApplications(),
                SNAPSHOT_MAPPER);
        // Its primary node holds the cluster's certificates with its metastore where it runs no YARN to carry them.
        ClusterStorage.HiveMetastore hiveMetastore = withHiveImage(cluster)
                ? new ClusterStorage.HiveMetastore(instanceProfileRole(cluster, accountId),
                        EmrSparkSteps.hiveMetastoreSettings(primaryConfigurations(cluster), SNAPSHOT_MAPPER),
                        queryEngine, withHdfs, nodeYarn == null && primaryHoldsCertificates(cluster)
                                ? tlsOf(cluster, primaryConfigurations(cluster)) : null)
                : null;
        SparkJobRunner.Storage onlyVolumes = volumes;
        // Flink's JobManager and TaskManagers, which a detached session keeps past its step, reach S3 with a session of
        // the instance profile's role that lasts as long as the cluster's storage, as EMR's runtime roles are for
        // "Spark and Hive jobs", other processes on its nodes having its instance profile's credentials: for a step
        // that runs as that role, so not one with a runtime role, whose jobs "can't ... use the EC2 instance profile of
        // the cluster".
        String flinkRole = withFlink(cluster) ? instanceProfileRole(cluster, accountId) : null;
        BiFunction<SparkJobRunner.Job, BooleanSupplier, SparkJobRunner.Storage> hdfs = volumes == null ? null
                : !withHdfs && hiveMetastore == null ? (job, stopped) -> onlyVolumes
                : (job, stopped) -> {
                    SparkJobRunner.Storage onNodes = clusterStorage.hdfs(clusterId, accountId, region, hdfsHost,
                            nodeYarn != null ? job.imageTemplate() : hdfsImage, dockerNetwork, hiveMetastore, nodeYarn,
                            stopped);
                    return flinkRole == null || !flinkRole.equals(job.executionRole()) ? onNodes
                            : onNodes.withInstanceSession(
                                    clusterStorage.instanceSession(clusterId, flinkRole, accountId).orElse(null));
                };
        return new OnCluster(volumes, image, releaseImage, hdfs, nodeInstance(cluster, accountId, 0, 1));
    }

    /** A step handed to a thread: whose it is, where, and under which reset. */
    private record StepLaunch(String accountId, String region, String clusterId, String stepId, long launchedIn,
                              long teardownsBefore) {}

    /** Starts each step a cluster runs on a thread of its own, which ends the step once it is done. */
    private final class ContainerSteps implements EmrClusterLifecycle.StepExecution {

        @Override
        public void start(EmrCluster cluster, EmrStep step, String region) {
            String accountId = regionResolver.getAccountId();
            if (tornDown) {
                // Left RUNNING and counted as running, as a step whose driver the teardown stopped: the reset wipes it,
                // a restart fails it.
                executing.add(stepKey(accountId, step.getId()));
                return;
            }
            String configurations = primaryConfigurations(cluster);
            EmrSparkSteps.HiveCommand hive = EmrSparkSteps.hive(step, cluster.getReleaseLabel(),
                    cluster.getApplications(), configurations, SNAPSHOT_MAPPER);
            boolean yarn = runsYarn(cluster);
            boolean pig = withPig(cluster);
            boolean pigMissing = !pig && EmrSparkSteps.installsPig(cluster.getReleaseLabel(), cluster.getApplications(),
                    SNAPSHOT_MAPPER);
            List<String> application = hive == null ? EmrSparkSteps.application(step, yarn) : null;
            List<String> command = hive == null && application == null ? EmrSparkSteps.command(step, pigMissing)
                    : null;
            // A Flink step on a cluster that installs Flink, which Floci has not added, fails as a Pig one does.
            boolean flinkMissing = command != null && !withFlink(cluster) && EmrSparkSteps.runsFlink(step)
                    && EmrSparkSteps.installsFlink(cluster.getReleaseLabel(), cluster.getApplications(),
                    SNAPSHOT_MAPPER);
            if (flinkMissing) {
                command = null;
            }
            // A Sqoop step on a cluster that installs Sqoop, which Floci has not added, fails the same way.
            boolean sqoopMissing = command != null && !withSqoop(cluster) && EmrSparkSteps.runsSqoop(step)
                    && EmrSparkSteps.installsSqoop(cluster.getReleaseLabel(), cluster.getApplications(),
                    SNAPSHOT_MAPPER);
            if (sqoopMissing) {
                command = null;
            }
            OnCluster onCluster = onCluster(cluster, accountId, region,
                    hive != null || application != null || command != null);
            SparkJobRunner.Storage storage = onCluster.storage();
            String image = onCluster.image();
            SparkJobRunner.Job job;
            if (hive != null) {
                job = hiveJob(cluster, step.getId(), accountId, region, image, executionRole(cluster, step, accountId),
                        hive.arguments(), hive.runner(), Duration.ZERO, EmrSparkSteps.logFolder(cluster, step),
                        EmrSparkSteps.hiveEnvironment(configurations, SNAPSHOT_MAPPER), storage)
                        .asInterruptible();
            } else if (application == null && command == null) {
                job = null;
            } else {
                job = new SparkJobRunner.Job(SERVICE, step.getId(), accountId, region, cluster.getReleaseLabel(),
                        SparkJobRunner.Engine.SPARK, image, null, dockerNetwork,
                        executionRole(cluster, step, accountId),
                        sparkDefaults(cluster, configurations),
                        application != null ? application : List.of(), command, Duration.ZERO,
                        EmrSparkSteps.logFolder(cluster, step), null,
                        stepEnvironment(step, cluster, command != null && pig, command != null && withFlink(cluster),
                                runsQueryEngine(cluster) ? runningEngineOf(cluster) : null,
                                serverTls(cluster, runningEngineOf(cluster)), hbaseStepEnvironment(cluster)),
                        List.of(),
                        storage, EmrSparkSteps.coreSite(configurations, SNAPSHOT_MAPPER),
                        EmrSparkSteps.sparkLog4j2(configurations, SNAPSHOT_MAPPER),
                        EmrSparkSteps.mapredSite(configurations, SNAPSHOT_MAPPER),
                        EmrSparkSteps.hadoopLog4j(configurations, SNAPSHOT_MAPPER),
                        EmrSparkSteps.hadoopEnvironment(configurations, SNAPSHOT_MAPPER), null)
                        .asInterruptible();
            }
            StepLaunch launch = new StepLaunch(accountId, region, cluster.getId(), step.getId(), generation,
                    teardowns.get());
            executing.add(stepKey(accountId, step.getId()));
            String containerLogs = yarn ? EmrSparkSteps.containerLogFolder(cluster, step) : null;
            String refusal = flinkMissing ? EmrSparkSteps.FLINK_NOT_RUN
                    : sqoopMissing ? EmrSparkSteps.SQOOP_NOT_RUN : EmrSparkSteps.NOT_RUN;
            stepExecutor.execute(() -> runStep(job, refusal, launch, onCluster.releaseImage(), onCluster.hdfs(),
                    containerLogs, onCluster.primary()));
        }

        @Override
        public void stop(EmrStep step, boolean terminateProcess) {
            if (terminateProcess) {
                sparkRunner.stop(step.getId());
            } else {
                sparkRunner.interrupt(step.getId());
            }
        }

        // A cluster with a query engine, HBase, Hue or JupyterHub starts its primary node, and what runs on it, as it
        // becomes ready, steps or none; one with Livy its Livy server, one with Zeppelin its Zeppelin server, one with
        // Oozie its Oozie server, and one with Hive its HiveServer2.
        @Override
        public void ready(EmrCluster cluster, String region) {
            if (tornDown) {
                return;
            }
            String accountId = regionResolver.getAccountId();
            String clusterId = cluster.getId();
            if (withLivy(cluster) && !iamEnforced) {
                startServerOf(clusterId, accountId, region, EmrLivy.APPLICATION + " server",
                        reachedOutside(EmrLivy.HOST_LABEL, clusterId), () -> startLivyServer(clusterId));
            }
            if (withZeppelin(cluster) && !iamEnforced) {
                startServerOf(clusterId, accountId, region, EmrZeppelin.APPLICATION + " server",
                        reachedOutside(EmrZeppelin.HOST_LABEL, clusterId), () -> startZeppelinServer(clusterId));
            }
            if (withOozie(cluster) && !iamEnforced) {
                startServerOf(clusterId, accountId, region, EmrOozie.APPLICATION + " server",
                        reachedOutside(EmrOozie.HOST_LABEL, clusterId), () -> startOozieServer(clusterId));
            }
            // No client outside the cluster reaches it through Floci.
            if (withHiveServer2(cluster)) {
                startServerOf(clusterId, accountId, region, EmrHiveServer2.APPLICATION,
                        "the cluster reaches at " + masterPrivateDnsName(cluster) + ":" + hiveServerPort(cluster),
                        () -> startHiveServer2(clusterId));
            }
            EmrQueryEngine engine = runsQueryEngine(cluster) ? runningEngineOf(cluster) : null;
            List<EmrSidecar> sidecars = new ArrayList<>();
            if (runsHue(cluster)) {
                sidecars.add(EmrHue.SIDECAR);
            }
            if (runsJupyterHub(cluster)) {
                sidecars.add(EmrJupyterHub.SIDECAR);
            }
            if (engine == null && !withHbase(cluster) && sidecars.isEmpty()) {
                return;
            }
            String application = engine != null ? engine.application()
                    : withHbase(cluster) ? EmrHbase.APPLICATION : sidecars.getFirst().application();
            if (engine != null) {
                LOG.infov("EMR cluster {0} starts its {1}, which clients outside the cluster reach at {2}", clusterId,
                        application, engine.address(baseUrl, clusterId));
            } else if (withHbase(cluster)) {
                LOG.infov("EMR cluster {0} starts its {1}", clusterId, application);
            }
            for (EmrSidecar sidecar : sidecars) {
                LOG.infov("EMR cluster {0} starts its {1}, which clients outside the cluster reach at {2}", clusterId,
                        sidecar.application(), EmrClusterHostRoutes.address(sidecar.hostLabel(), baseUrl, clusterId));
            }
            try {
                // On a thread of its own, which reads the cluster under the service's lock, so once this is stored.
                stepExecutor.execute(() -> RequestScopes.runAs(accountId, region, () -> startPrimaryNode(clusterId)));
            } catch (RuntimeException e) {
                LOG.warnv(e, "Could not start the primary node of EMR cluster {0} for its {1}: {2}", clusterId,
                        application, e.getMessage());
            }
        }
    }

    /**
     * What a step's thread, or a session's server's, does on the cluster before its driver runs: the release's image
     * resolved, where the cluster names none of its own; and, for a job on the cluster's storage, that storage made,
     * the primary node's instance metadata placed, the actions of nodes a resize added run, and its HDFS running, which
     * the job then runs on. A job a cancel, its cluster's end or a reset has passed makes none of it. Afterwards the
     * image may go once a newer one of its kind is made, and the metadata address to another.
     */
    private final class ClusterPreparation implements SessionServers.Preparation {

        private final String clusterId;
        private final String accountId;
        private final String region;
        private final Supplier<String> releaseImage;
        private final BiFunction<SparkJobRunner.Job, BooleanSupplier, SparkJobRunner.Storage> hdfs;
        private final Instance primary;
        private String image;
        private String address;

        ClusterPreparation(String clusterId, String accountId, String region, Supplier<String> releaseImage,
                           BiFunction<SparkJobRunner.Job, BooleanSupplier, SparkJobRunner.Storage> hdfs, Instance primary) {
            this.clusterId = clusterId;
            this.accountId = accountId;
            this.region = region;
            this.releaseImage = releaseImage;
            this.hdfs = hdfs;
            this.primary = primary;
        }

        @Override
        public SparkJobRunner.Job prepare(SparkJobRunner.Job job, BooleanSupplier cancelled) {
            image = releaseImage != null && !cancelled.getAsBoolean() ? releaseImage.get() : null;
            SparkJobRunner.Job running = image != null ? job.inImage(image) : job;
            // The cluster's storage is there, its HDFS running, before its first container mounts it. That container
            // reads the primary node's instance metadata, as a step on EMR's primary node does.
            if (job.storage() != null && !cancelled.getAsBoolean()) {
                clusterStorage.create(clusterId, accountId, region);
                MetadataPlace place = metadataPlace(clusterId, accountId, region, running.imageTemplate(),
                        running.releaseLabel(), primary);
                address = place != null ? place.address() : null;
                // A node a resize added since the cluster's bootstrap runs its actions before it starts.
                bootstrapAddedNodes(clusterId, accountId, region);
                SparkJobRunner.Storage storage = hdfs.apply(running, cancelled);
                // Its applications' servers run on its primary node, which they stop with, so they start with one in
                // its place, as Hue does; each that runs, is starting or has ended stays as it is.
                if (storage.primaryNode() != null) {
                    startServers(clusterId, accountId, region);
                }
                // On the network the address is on, which a cluster that runs no HDFS gives its storage alone.
                running = running.onStorage(place != null ? storage.withMetadata(place.network(), address) : storage);
            }
            return running;
        }

        @Override
        public void release() {
            if (image != null) {
                releaseImages.released(image);
            }
            if (address != null) {
                clusterStorage.releaseMetadataAddress(address);
            }
        }
    }

    // A step's thread: its driver runs to its end, or, without a job, the step fails at once with refusal, as Floci
    // does not run its kind. A cluster with Hive's or YARN's image is made first, when it is not there yet, so a
    // failure to make it fails the step.
    private void runStep(SparkJobRunner.Job job, String refusal, StepLaunch launch, Supplier<String> releaseImage,
                         BiFunction<SparkJobRunner.Job, BooleanSupplier, SparkJobRunner.Storage> hdfs, String containerLogs,
                         Instance primary) {
        String failure;
        if (job == null) {
            failure = refusal;
        } else {
            SparkJobRunner.Outcome outcome;
            StepProgress progress = new StepProgress(launch);
            ClusterPreparation preparation = new ClusterPreparation(launch.clusterId(), launch.accountId(),
                    launch.region(), releaseImage, hdfs, primary);
            try {
                outcome = sparkRunner.run(preparation.prepare(job, progress::cancelled), progress);
            } catch (ClusterStorage.Stopped e) {
                // It stopped while its HDFS started, before its driver did, as a driver stopped then would.
                outcome = SparkJobRunner.Outcome.halted();
            } catch (RuntimeException e) {
                if (progress.cancelled() || Thread.currentThread().isInterrupted()) {
                    // A teardown, a cancel or Floci's shutdown cut its start short, as it would have a driver.
                    LOG.warnv(e, "EMR step {0} stopped while it started, as this failed: {1}", launch.stepId(),
                            e.getMessage());
                    outcome = SparkJobRunner.Outcome.halted();
                } else {
                    LOG.warnv(e, "EMR step {0} could not run", launch.stepId());
                    outcome = SparkJobRunner.Outcome.couldNotStart(e.getMessage());
                }
            } finally {
                preparation.release();
            }
            // A reset since the step started has swept the storage and wiped its cluster, so nothing would remove
            // volumes made, or mounted, after its sweep: they go now, the step's container being gone.
            if (job.storage() != null && resetSince(launch)) {
                clusterStorage.remove(launch.clusterId());
            }
            if (outcome.stopped()) {
                // A cancelled step's cluster-mode driver wrote only to its application's logs, which go in S3 before
                // its cluster's storage can; one that never ran has none, and Floci's own teardown leaves them on the
                // node.
                if (containerLogs != null && progress.driverStarted && teardowns.get() == launch.teardownsBefore()) {
                    clusterStorage.archiveContainerLogs(launch.clusterId(), launch.accountId(), launch.region(),
                            containerLogs);
                }
                RequestScopes.runAs(launch.accountId(), launch.region(), () -> run(() -> driverStopped(launch)));
                return;
            }
            // Before the step ends, so its cluster-mode driver's output is there once it has: only the client's is in
            // its own stdout and stderr, as on EMR.
            if (containerLogs != null && outcome.failure() == null) {
                clusterStorage.archiveContainerLogs(launch.clusterId(), launch.accountId(), launch.region(),
                        containerLogs);
            }
            failure = failureOf(job, outcome);
        }
        // A teardown since the step was handed off ends it as it does a driver, whatever it ran to: ending it now
        // could start the next step after the teardown has passed. The service's lock orders the two.
        RequestScopes.runAs(launch.accountId(), launch.region(), () -> run(() -> {
            if (teardowns.get() != launch.teardownsBefore()) {
                driverStopped(launch);
            } else {
                stepEnded(launch, failure);
            }
        }));
    }

    /** A cluster handed to a bootstrap thread: whose it is, where, and under which reset. */
    private record BootstrapLaunch(String accountId, String region, String clusterId, long launchedIn,
                                   long teardownsBefore) {}

    /** Runs each cluster's bootstrap actions on a thread of its own, which ends its BOOTSTRAPPING. */
    private final class ContainerBootstrap implements EmrClusterLifecycle.BootstrapExecution {

        @Override
        public void start(EmrCluster cluster, String region) {
            String accountId = regionResolver.getAccountId();
            if (tornDown) {
                // Left BOOTSTRAPPING and counted as bootstrapping, as one the teardown stopped: the reset wipes it, a
                // restart ends it.
                bootstrapping.add(clusterKey(accountId, cluster.getId()));
                return;
            }
            String logFolder = bootstrapLogFolder(cluster, masterInstanceId(cluster));
            BootstrapRunner.Bootstrap bootstrap = new BootstrapRunner.Bootstrap(cluster.getId(), accountId, region,
                    cluster.getReleaseLabel(), imageTemplate, dockerNetwork, instanceProfileRole(cluster, accountId),
                    bootstrapActions(cluster), logFolder);
            BootstrapLaunch launch = new BootstrapLaunch(accountId, region, cluster.getId(), generation,
                    teardowns.get());
            Supplier<String> releaseImage = releaseImage(cluster);
            bootstrapping.add(clusterKey(accountId, cluster.getId()));
            Instance primary = nodeInstance(cluster, accountId, 0, 1);
            // Its core and task nodes run them too, each as itself, where they run in containers of their own.
            List<BootstrapNode> nodes = nodesToBootstrap(cluster, accountId);
            stepExecutor.execute(() -> runBootstrap(bootstrap, launch, releaseImage, primary, nodes));
        }

        @Override
        public void stop(EmrCluster cluster) {
            // Off the service's lock, as stopping removes the container; the bootstrap reads the end itself too. Past
            // BOOTSTRAPPING only the bootstraps of the nodes a resize added may be running.
            String id = cluster.getId();
            if (EmrClusterLifecycle.BOOTSTRAPPING.equals(cluster.getState())
                    || nodesBootstrapping.contains(clusterKey(regionResolver.getAccountId(), id))) {
                stepExecutor.execute(() -> bootstrapRunner.stop(id));
            }
        }
    }

    /**
     * What makes, on the thread that needs it, the image a cluster that installs Hive, or runs YARN, starts from, its
     * release's EMR Serverless image with its EMR Serverless Hive image's HDFS, MapReduce and YARN, and Hive for a
     * cluster with Hive, and returns the image's id: an EMR cluster's nodes hold every application it installs, so its
     * bootstrap actions, its steps and its primary node's YARN all run in it. A release of the AWS runtime for Apache
     * Spark has no EMR Serverless Hive image, so {@link #SPARK_RUNTIME_HDFS_RELEASE}'s gives its Hadoop. Null for a
     * cluster with neither, which starts from the release's EMR Serverless image.
     */
    Supplier<String> releaseImage(EmrCluster cluster) {
        if (releaseImages == null) {
            return null;
        }
        boolean withHive = withHiveImage(cluster);
        boolean withPig = withPig(cluster);
        if (!withHive && !withPig && !runsYarn(cluster)) {
            return null;
        }
        String release = cluster.getReleaseLabel();
        String spark = EmrServerlessSparkRunner.image(imageTemplate, release);
        String hive = hdfsImage(release);
        ReleaseImages.Contents contents = ReleaseImages.Contents.HADOOP.withHive(withHive).withPig(withPig)
                .withSqoop(withSqoop(cluster))
                .withHbase(withHbase(cluster)).withPhoenix(withPhoenix(cluster)).withLivy(withLivy(cluster))
                .withZeppelin(withZeppelin(cluster)).withOozie(withOozie(cluster))
                .withEngine(runningEngineOf(cluster), engineImage(cluster))
                .withFlink(withFlink(cluster) ? String.format(flinkImageTemplate, release) : null);
        return () -> releaseImages.image(release, spark, hive, contents);
    }

    // Whether a cluster's image has Hive, and its primary node Hive's metastore service: it installs Hive or HCatalog,
    // or runs Floci's query engine, with which EMR installs hive-client and hcatalog-server.
    private boolean withHiveImage(EmrCluster cluster) {
        return EmrSparkSteps.installsHive(cluster.getReleaseLabel(), cluster.getApplications(), SNAPSHOT_MAPPER)
                || queryEngineOf(cluster) != null;
    }

    // Whether a cluster runs Floci's query engine: in the docker runner mode, on a network of the cluster's own, where
    // its primary node runs the metastore, with an engine that runs with its configuration (runningEngineOf).
    private boolean runsQueryEngine(EmrCluster cluster) {
        return runsOnClusters() && clusterStorage.ownNetwork(dockerNetwork) && runningEngineOf(cluster) != null;
    }

    // The query engine a cluster runs (queryEngineOf), but none where it does not run with its coordinator's
    // <engine>-config, its primary node's (EmrQueryEngine.refusal), as nothing of it starts then, its image not even
    // pulled: the coordinator is what clients reach.
    private EmrQueryEngine runningEngineOf(EmrCluster cluster) {
        EmrQueryEngine engine = queryEngineOf(cluster);
        return engine == null || engine.refusal(EmrSparkSteps.engineConfig(engine, primaryConfigurations(cluster),
                SNAPSHOT_MAPPER)) != null ? null : engine;
    }

    // The query engine a cluster has: one its Applications name, whose setting runs it (engineSettings), where its
    // release's version of it is known (EmrQueryEngine.image); null otherwise. It may not run (runningEngineOf).
    private EmrQueryEngine queryEngineOf(EmrCluster cluster) {
        for (Map.Entry<EmrQueryEngine, EngineSettings> settings : engineSettings.entrySet()) {
            EmrQueryEngine engine = settings.getKey();
            if (EmrSparkSteps.installsEngine(engine, cluster.getReleaseLabel(), cluster.getApplications(),
                    SNAPSHOT_MAPPER)
                    && engine.image(settings.getValue().imageTemplate(), cluster.getReleaseLabel()) != null) {
                return engine;
            }
        }
        return null;
    }

    // The image a cluster's query engine runs from (runningEngineOf); null where it runs none.
    private String engineImage(EmrCluster cluster) {
        EmrQueryEngine engine = runningEngineOf(cluster);
        return engine == null ? null
                : engine.image(engineSettings.get(engine).imageTemplate(), cluster.getReleaseLabel());
    }

    // A cluster's query engine as its storage starts it, from the engine's settings and its coordinator's
    // classifications for it, its primary node's, its workers on nodes of its own where it has them (engineOwnNodes);
    // null where it runs none.
    private ClusterStorage.QueryEngine queryEngine(EmrCluster cluster, String accountId, String region) {
        return queryEngineWith(cluster, primaryConfigurations(cluster),
                engineOwnNodes(cluster) ? currentNodes(cluster, accountId, region) : null);
    }

    // A cluster's query engine as a node of it runs it, from the engine's settings and these classifications for it,
    // its workers on ownNodes, null where they run on its YARN's; null where it runs none.
    private ClusterStorage.QueryEngine queryEngineWith(EmrCluster cluster, String configurations,
                                                       Supplier<List<ClusterStorage.Node>> ownNodes) {
        EmrQueryEngine engine = runningEngineOf(cluster);
        if (engine == null) {
            return null;
        }
        EngineSettings settings = engineSettings.get(engine);
        return new ClusterStorage.QueryEngine(engine, engineImage(cluster), settings.memoryMb(),
                EmrSparkSteps.engineConnectors(engine, configurations, SNAPSHOT_MAPPER), metastoreTls(cluster),
                serverTls(cluster, engine), EmrSparkSteps.engineConfig(engine, configurations, SNAPSHOT_MAPPER),
                EmrSparkSteps.engineNode(engine, configurations, SNAPSHOT_MAPPER),
                EmrSparkSteps.engineLog(engine, configurations, SNAPSHOT_MAPPER),
                EmrSparkSteps.engineEnvironment(engine, configurations, SNAPSHOT_MAPPER),
                EmrSparkSteps.engineExchangeManager(engine, configurations, SNAPSHOT_MAPPER),
                EmrSparkSteps.enginePasswordAuthenticator(engine, configurations, SNAPSHOT_MAPPER),
                cluster.getBootstrapImage(), settings.maxWorkers(), settings.workerMemoryMb(), ownNodes);
    }

    /**
     * What Floci runs a query engine with: the image of its project its version for {@code %s} makes, the memory its
     * coordinator's container gets, and how many workers it runs with how much each.
     */
    private record EngineSettings(String imageTemplate, int memoryMb, int maxWorkers, int workerMemoryMb) {
    }

    // Whether a cluster installs Floci's HBase: it installs HBase, floci.services.emr.hbase.enabled runs it, and its
    // nodes run in containers of their own, as HBase's region servers run on its core nodes and its root folder, or its
    // write-ahead logs, are in its HDFS. It may not run (withHbase).
    private boolean installsFlociHbase(EmrCluster cluster) {
        return hbaseEnabled && EmrSparkSteps.installsHbase(cluster.getReleaseLabel(), cluster.getApplications(),
                SNAPSHOT_MAPPER) && runsYarn(cluster);
    }

    // Whether a cluster runs Floci's HBase: it installs it, and HBase runs with its classifications (hbaseRefusal), as
    // nothing of it starts otherwise, the cluster's image not even taking it.
    private boolean withHbase(EmrCluster cluster) {
        return installsFlociHbase(cluster) && hbaseRefusal(cluster) == null;
    }

    // Why HBase does not run with a cluster's hbase and hbase-site classifications, its primary node's, where its
    // master runs (EmrHbase.refusal); null where it runs.
    private static String hbaseRefusal(EmrCluster cluster) {
        String configurations = primaryConfigurations(cluster);
        return EmrHbase.refusal(cluster.getReleaseLabel(),
                EmrSparkSteps.hbaseProperties(configurations, SNAPSHOT_MAPPER),
                EmrSparkSteps.hbaseSite(configurations, SNAPSHOT_MAPPER));
    }

    // Whether a cluster runs Floci's Phoenix: it installs Phoenix, floci.services.emr.phoenix.enabled adds it, and the
    // cluster runs Floci's HBase, which Phoenix runs on.
    private boolean withPhoenix(EmrCluster cluster) {
        return phoenixEnabled && EmrSparkSteps.installsPhoenix(cluster.getReleaseLabel(), cluster.getApplications(),
                SNAPSHOT_MAPPER) && withHbase(cluster);
    }

    // Whether a cluster runs Floci's Livy: it installs Livy, floci.services.emr.livy.enabled adds it, and the cluster
    // runs YARN, which Livy's sessions and batches run on.
    private boolean withLivy(EmrCluster cluster) {
        return livyEnabled && EmrSparkSteps.installsLivy(cluster.getReleaseLabel(), cluster.getApplications(),
                SNAPSHOT_MAPPER) && runsYarn(cluster);
    }

    // Whether a cluster runs Floci's Zeppelin: it installs Zeppelin, floci.services.emr.zeppelin.enabled adds it, its
    // release's Spark is one Floci's Zeppelin takes, the cluster runs YARN, which its Spark interpreter's applications
    // run on, and the image its bootstrap actions left, where they left one, holds Zeppelin.
    private boolean withZeppelin(EmrCluster cluster) {
        return zeppelinEnabled && EmrSparkSteps.installsZeppelin(cluster.getReleaseLabel(), cluster.getApplications(),
                SNAPSHOT_MAPPER) && EmrZeppelin.takesSparkOf(cluster.getReleaseLabel()) && runsYarn(cluster)
                && (cluster.getBootstrapImage() == null || cluster.isBootstrapImageHasZeppelin());
    }

    // Whether a cluster runs Floci's Oozie: it installs Oozie, floci.services.emr.oozie.enabled adds it, its release's
    // Hadoop is one Floci's Oozie runs on, the cluster runs YARN, which its workflows' launchers run on, and the image
    // its bootstrap actions left, where they left one, holds Oozie.
    private boolean withOozie(EmrCluster cluster) {
        return oozieEnabled && EmrSparkSteps.installsOozie(cluster.getReleaseLabel(), cluster.getApplications(),
                SNAPSHOT_MAPPER) && EmrOozie.takesHadoopOf(cluster.getReleaseLabel()) && runsYarn(cluster)
                && (cluster.getBootstrapImage() == null || cluster.isBootstrapImageHasOozie());
    }

    // Whether a cluster has Floci's Hue: it installs Hue, floci.services.emr.hue.enabled adds it, the Release Guide
    // gives its release's Hue version, which names Hue's image, and the cluster runs YARN, on whose primary node Hue
    // runs.
    private boolean withHue(EmrCluster cluster) {
        return hueEnabled && EmrSparkSteps.installsHue(cluster.getReleaseLabel(), cluster.getApplications(),
                SNAPSHOT_MAPPER) && EmrReleaseCatalog.applicationVersion(cluster.getReleaseLabel(),
                EmrHue.APPLICATION).isPresent() && runsYarn(cluster);
    }

    // Whether a cluster's Hue serves HTTPS, as its container and its host route both take it: it has Floci's, and its
    // hue-ini names the certificate and key Hue serves HTTPS with (EmrHue#https).
    private boolean hueTls(EmrCluster cluster) {
        return withHue(cluster) && EmrHue.https(hueIni(cluster));
    }

    // The hue-ini of a cluster's primary node, its security configuration's (encryptionConfigurations) under its own.
    private EmrHue.Section hueIni(EmrCluster cluster) {
        return EmrSparkSteps.hueIni(primaryConfigurations(cluster), SNAPSHOT_MAPPER);
    }

    // Whether a cluster's Hue runs: it has Floci's, and IAM enforcement, which its host refuses, is off.
    private boolean runsHue(EmrCluster cluster) {
        return withHue(cluster) && !iamEnforced;
    }

    // The primary node's Hue: the release's image, its container's memory, the cluster's hue-ini, as a file and for the
    // port it gives Hue, whether Hue serves HTTPS there (hueTls), the ports of the cluster's servers it reaches, and
    // the instance profile's role, as EMR's Hue reaches S3 with "Amazon EMR IAM roles" (Release Guide, "Supported and
    // unsupported features of Hue on Amazon EMR").
    private ClusterStorage.Hue hueOf(EmrCluster cluster) {
        EmrHue.Section ini = hueIni(cluster);
        String version = EmrReleaseCatalog.applicationVersion(cluster.getReleaseLabel(), EmrHue.APPLICATION)
                .orElseThrow();
        return new ClusterStorage.Hue(EmrHue.image(hueImage, version), hueMemoryMb, EmrHue.port(ini),
                hueTls(cluster), EmrHue.clusterIni(ini), livyPort(cluster), livyTls(cluster), ooziePort(cluster),
                oozieHttps(cluster), hiveServerPort(cluster), hiveServerTls(cluster), EmrHue.hiveConf(ini),
                instanceProfileRole(cluster, regionResolver.getAccountId()));
    }

    // Whether a cluster has Floci's JupyterHub: it installs JupyterHub, floci.services.emr.jupyterhub.enabled adds it,
    // the Release Guide gives its release's JupyterHub version, which names its image, and the cluster runs YARN, on
    // whose primary node JupyterHub runs, and whose Livy its Sparkmagic kernels run Spark through.
    private boolean withJupyterHub(EmrCluster cluster) {
        return jupyterHubEnabled && EmrSparkSteps.installsJupyterHub(cluster.getReleaseLabel(),
                cluster.getApplications(), SNAPSHOT_MAPPER) && EmrReleaseCatalog.applicationVersion(
                cluster.getReleaseLabel(), EmrJupyterHub.APPLICATION).isPresent() && runsYarn(cluster);
    }

    // Whether a cluster's JupyterHub runs: it has Floci's, and IAM enforcement, which its host refuses, is off.
    private boolean runsJupyterHub(EmrCluster cluster) {
        return withJupyterHub(cluster) && !iamEnforced;
    }

    // The primary node's JupyterHub: the release's image, its container's memory, Sparkmagic's config.json, pointing
    // its kernels at the cluster's Livy on that node, at the port its livy-conf gives, over HTTPS where it serves it
    // (livyTls), then the cluster's jupyter-sparkmagic-conf, the bucket its jupyter-s3-conf saves notebooks in, the
    // instance profile's role, and Floci's install of Sparkmagic and s3contents, where the image is Floci's default,
    // which lacks them; an image of the user's own is run as it is.
    private ClusterStorage.JupyterHub jupyterHubOf(EmrCluster cluster) {
        String version = EmrReleaseCatalog.applicationVersion(cluster.getReleaseLabel(), EmrJupyterHub.APPLICATION)
                .orElseThrow();
        String configurations = primaryConfigurations(cluster);
        return new ClusterStorage.JupyterHub(EmrJupyterHub.image(jupyterHubImage, version), jupyterHubMemoryMb,
                EmrJupyterHub.sparkmagicConfig(masterPrivateDnsName(cluster),
                        EmrLivy.port(EmrSparkSteps.livyConf(configurations, SNAPSHOT_MAPPER)),
                        livyTls(cluster), EmrSparkSteps.sparkmagicConf(configurations, SNAPSHOT_MAPPER),
                        SNAPSHOT_MAPPER),
                EmrJupyterHub.s3Bucket(EmrSparkSteps.jupyterS3Conf(configurations, SNAPSHOT_MAPPER)),
                instanceProfileRole(cluster, regionResolver.getAccountId()),
                EmrJupyterHub.DEFAULT_IMAGE.equals(jupyterHubImage) ? EmrJupyterHub.INSTALL : null);
    }

    // The servers a cluster's primary node runs beside it, its Hue and its JupyterHub, each where it runs one.
    private List<ClusterStorage.Sidecar> sidecarsOf(EmrCluster cluster) {
        List<ClusterStorage.Sidecar> sidecars = new ArrayList<>();
        if (runsHue(cluster)) {
            sidecars.add(hueOf(cluster));
        }
        if (runsJupyterHub(cluster)) {
            sidecars.add(jupyterHubOf(cluster));
        }
        return sidecars;
    }

    // Starts the servers of a cluster's applications, Livy's, Zeppelin's, Oozie's and HiveServer2, that it runs and
    // that neither run, are starting nor have ended, in the cluster's account and Region, each on a thread of its own.
    private void startServers(String clusterId, String accountId, String region) {
        try {
            RequestScopes.runAs(accountId, region, () -> {
                startLivyServer(clusterId);
                startZeppelinServer(clusterId);
                startOozieServer(clusterId);
                startHiveServer2(clusterId);
            });
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not start the servers of EMR cluster {0}: {1}", clusterId, e.getMessage());
        }
    }

    // Starts a server of a cluster's application, Livy's, Zeppelin's, Oozie's or HiveServer2, off the caller's thread,
    // in the cluster's account and Region, saying who reaches it where (reach).
    private void startServerOf(String clusterId, String accountId, String region, String server, String reach,
                               Runnable start) {
        LOG.infov("EMR cluster {0} starts its {1}, which {2}", clusterId, server, reach);
        try {
            stepExecutor.execute(() -> RequestScopes.runAs(accountId, region, start));
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not start the {0} of EMR cluster {1}: {2}", server, clusterId, e.getMessage());
        }
    }

    // Where clients outside a cluster reach a server of its through Floci, at its host of hostLabel.
    private String reachedOutside(String hostLabel, String clusterId) {
        return "clients outside the cluster reach at " + EmrClusterHostRoutes.address(hostLabel, baseUrl, clusterId);
    }

    // Whether a cluster runs HiveServer2: it installs Hive, whose components have it, and runs YARN, which its
    // queries' Tez runs on, as a Hive step's does, and which runs only on a network of the cluster's own, where its
    // primary node runs the metastore service, so HiveServer2 shares the steps' metastore rather than holding an
    // embedded one's database for itself. The cluster's image has it, as it has Hive. With IAM enforcement on it does
    // not run (see ClusterServers.start).
    private boolean withHiveServer2(EmrCluster cluster) {
        return EmrSparkSteps.installsHiveServer2(cluster.getReleaseLabel(), cluster.getApplications(),
                SNAPSHOT_MAPPER) && runsYarn(cluster) && !iamEnforced;
    }

    // Whether a cluster's image has EMR's Flink: it installs Flink, floci.services.emr.flink.enabled adds it, its
    // release has AWS's Flink image, which Amazon EMR on EKS has from emr-6.13.0 on, and the cluster runs YARN, which
    // Flink's sessions and jobs run on; for one that runs the image its bootstrap actions left, that image was made
    // with it, as Floci may have had it off then.
    private boolean withFlink(EmrCluster cluster) {
        return flinkEnabled && EmrSparkSteps.installsFlink(cluster.getReleaseLabel(), cluster.getApplications(),
                SNAPSHOT_MAPPER) && releaseAtLeast(cluster.getReleaseLabel(), 6, 13, 0) && runsYarn(cluster)
                && (cluster.getBootstrapImage() == null || cluster.isBootstrapImageHasFlink());
    }

    // What a cluster's HBase runs with on its primary node, its master's, ZooKeeper's and Phoenix's Query Server's
    // (hbaseOf with its classifications); null where it runs none.
    private ClusterStorage.Hbase hbaseOf(EmrCluster cluster) {
        return hbaseOf(cluster, primaryConfigurations(cluster));
    }

    // What a cluster's HBase runs with on a node with these classifications, them and, for HBase on S3, its instance
    // profile's role, and Phoenix's where it runs Phoenix (ClusterStorage.Hbase); null where it runs none.
    private ClusterStorage.Hbase hbaseOf(EmrCluster cluster, String configurations) {
        if (!withHbase(cluster)) {
            return null;
        }
        boolean s3 = EmrHbase.onS3(EmrSparkSteps.hbaseProperties(configurations, SNAPSHOT_MAPPER));
        Map<String, String> site = EmrSparkSteps.hbaseSite(configurations, SNAPSHOT_MAPPER);
        return new ClusterStorage.Hbase(s3 ? withS3Encryption(cluster, configurations, site) : site,
                EmrSparkSteps.hbaseLog4j2(configurations, SNAPSHOT_MAPPER),
                EmrSparkSteps.hbaseEnvironment(configurations, SNAPSHOT_MAPPER),
                EmrSparkSteps.zookeeperConfig(configurations, SNAPSHOT_MAPPER), s3,
                s3 ? instanceProfileRole(cluster, regionResolver.getAccountId()) : null,
                withPhoenix(cluster) ? new ClusterStorage.Phoenix(EmrSparkSteps.phoenixSite(configurations,
                        SNAPSHOT_MAPPER), EmrSparkSteps.phoenixLog4j2(configurations, SNAPSHOT_MAPPER)) : null);
    }

    // The hbase-site of a cluster's HBase on S3 with, before it, the S3A settings its security configuration gave it
    // (encryptionConfigurations), as these classifications' core-site has them, the cluster's own in their place
    // where they name them: HBase's daemons write S3 with their hbase-site, where Floci's S3A settings are
    // (EmrHbase#site), as EMR's write it through EMRFS, whose writes the security configuration encrypts.
    private static Map<String, String> withS3Encryption(EmrCluster cluster, String configurations,
                                                        Map<String, String> hbaseSite) {
        Map<String, String> site = securitySettings(
                EmrSparkSteps.coreSite(cluster.getSecurityConfigurations(), SNAPSHOT_MAPPER),
                EmrSparkSteps.coreSite(configurations, SNAPSHOT_MAPPER));
        if (site.isEmpty()) {
            return hbaseSite;
        }
        site.putAll(hbaseSite);
        return site;
    }

    // The hdfs-site settings the HDFS daemons of a cluster's node take from its security configuration
    // (encryptionConfigurations), as configurations, the node's (primaryConfigurations, groupConfigurations,
    // fleetConfigurations), have them, their own in their place where they name them; its own hdfs-site does not reach
    // them otherwise.
    private static Map<String, String> securityHdfsSite(EmrCluster cluster, String configurations) {
        return securitySettings(EmrSparkSteps.hdfsSite(cluster.getSecurityConfigurations(), SNAPSHOT_MAPPER),
                EmrSparkSteps.hdfsSite(configurations, SNAPSHOT_MAPPER));
    }

    // The same for the mapred-site settings its NodeManagers and JobHistory server take (SHUFFLE_SSL,
    // JOB_HISTORY_HTTP_POLICY), which reach its steps with the rest of its mapred-site.
    private static Map<String, String> securityMapredSite(EmrCluster cluster, String configurations) {
        return securitySettings(EmrSparkSteps.mapredSite(cluster.getSecurityConfigurations(), SNAPSHOT_MAPPER),
                EmrSparkSteps.mapredSite(configurations, SNAPSHOT_MAPPER));
    }

    // The same for the yarn-site settings its YARN daemons take (YARN_HTTP_POLICY), which its steps' jobs get too
    // (SparkJobRunner.Storage#yarnSite).
    static Map<String, String> securityYarnSite(EmrCluster cluster, String configurations) {
        return securitySettings(EmrSparkSteps.yarnSite(cluster.getSecurityConfigurations(), SNAPSHOT_MAPPER),
                EmrSparkSteps.yarnSite(configurations, SNAPSHOT_MAPPER));
    }

    // The certificates a cluster's node holds, its security configuration's PEM ones as it was created, with the
    // hadoop-ssl-server and hadoop-ssl-client properties of configurations, the node's (primaryConfigurations,
    // groupConfigurations, fleetConfigurations); null where it has none.
    private static ClusterStorage.Tls tlsOf(EmrCluster cluster, String configurations) {
        if (cluster.getTlsCertificates() == null) {
            return null;
        }
        return new ClusterStorage.Tls(cluster.getTlsCertificates(),
                EmrSparkSteps.hadoopSslServer(configurations, SNAPSHOT_MAPPER),
                EmrSparkSteps.hadoopSslClient(configurations, SNAPSHOT_MAPPER));
    }

    // The settings a security configuration gave a cluster in one classification, security, valued as the cluster's
    // configurations, merged over them, have them in the same one, merged.
    private static Map<String, String> securitySettings(Map<String, String> security, Map<String, String> merged) {
        Map<String, String> site = new LinkedHashMap<>();
        for (String name : security.keySet()) {
            if (merged.containsKey(name)) {
                site.put(name, merged.get(name));
            }
        }
        return site;
    }

    // The variables a step on a cluster with Floci's HBase runs with, as EMR's run on its primary node, where HBase's
    // configuration is: the primary node's hbase-site.xml, its ZooKeeper there, with its log properties and
    // the variables its hbase-env exports, so its hbase shell reaches the cluster's HBase; none on another cluster. For
    // HBase on S3, Floci's S3 where the step's environment says it reaches it, which Hadoop reads as HBase starts. On a
    // cluster with Phoenix, its phoenix-hbase-site after it, which Phoenix's clients read, and the primary node's name,
    // which its sqlline-thin.py reaches the Query Server at for the loopback (EmrPhoenix.THIN_CLIENT_HOST).
    private Map<String, String> hbaseStepEnvironment(EmrCluster cluster) {
        ClusterStorage.Yarn yarn = withHbase(cluster) ? yarnOf(cluster) : null;
        if (yarn == null) {
            return Map.of();
        }
        Map<String, String> variables = new LinkedHashMap<>(yarn.hbase().environment());
        String primary = masterPrivateDnsName(cluster);
        ClusterStorage.Phoenix phoenix = yarn.hbase().phoenix();
        Map<String, String> site = EmrHbase.site(yarn.hbase().site(), primary, yarn.hbase().zookeeperPort(),
                yarn.replication(), yarn.hbase().s3()
                        ? EmrServerlessSparkRunner.s3Settings("${env.AWS_REGION}", "${env.AWS_ENDPOINT_URL}") : null,
                phoenix != null);
        if (phoenix != null) {
            site.putAll(phoenix.site());
            variables.put(EmrPhoenix.HOST_VARIABLE, primary);
        }
        variables.put(EmrHbase.SITE_VARIABLE, EmrHbase.siteLines(site));
        if (!yarn.hbase().log4j2().isEmpty()) {
            variables.put(EmrHbase.LOG4J2_VARIABLE, EmrServerlessSparkRunner.propertiesLines(yarn.hbase().log4j2()));
        }
        return variables;
    }

    // Whether a cluster's image has Floci's Pig: it installs Pig, and floci.services.emr.pig.enabled adds it.
    private boolean withPig(EmrCluster cluster) {
        return pigEnabled && EmrSparkSteps.installsPig(cluster.getReleaseLabel(), cluster.getApplications(),
                SNAPSHOT_MAPPER);
    }

    // Whether a cluster's image has Floci's Sqoop: it installs Sqoop on a release that has it, runs YARN, which Sqoop's
    // MapReduce jobs run on, and floci.services.emr.sqoop.enabled adds it; for one that runs the image its bootstrap
    // actions left, that image was made with it, as Floci may have had it off then.
    private boolean withSqoop(EmrCluster cluster) {
        return sqoopEnabled && runsYarn(cluster) && EmrSparkSteps.installsSqoop(cluster.getReleaseLabel(),
                cluster.getApplications(), SNAPSHOT_MAPPER)
                && (cluster.getBootstrapImage() == null || cluster.isBootstrapImageHasSqoop());
    }

    // The variables a step that is not a Hive step runs with: its cluster's spark-env exports and its own Properties
    // (see EmrSparkSteps.environment), for a command on a cluster with Floci's Pig, its Pig configuration, for one on a
    // cluster with EMR's Flink, its Flink classifications, on one with Floci's query engine, engine unless that is
    // null, where the engine's CLI reaches the coordinator on the primary node, at the port its <engine>-config names,
    // over HTTPS where its nodes serve it (engineTls, serverTls), and hbase, those of a cluster's HBase, before the
    // step's own.
    private static Map<String, String> stepEnvironment(EmrStep step, EmrCluster cluster, boolean pig, boolean flink,
                                                       EmrQueryEngine engine, boolean engineTls,
                                                       Map<String, String> hbase) {
        String configurations = primaryConfigurations(cluster);
        Map<String, String> variables = new LinkedHashMap<>(hbase);
        variables.putAll(EmrSparkSteps.environment(step, configurations, SNAPSHOT_MAPPER));
        if (pig) {
            variables.putAll(EmrSparkSteps.pigEnvironment(configurations, SNAPSHOT_MAPPER));
        }
        if (flink) {
            variables.putAll(EmrSparkSteps.flinkEnvironment(configurations, SNAPSHOT_MAPPER));
        }
        if (engine != null) {
            variables.put(engine.serverVariable(), EmrQueryEngine.server(masterPrivateDnsName(cluster),
                    EmrQueryEngine.port(EmrSparkSteps.engineConfig(engine, configurations, SNAPSHOT_MAPPER),
                            engineTls), engineTls));
        }
        return variables;
    }

    /**
     * The YARN a cluster runs: the service's capacity on each node, its core and task nodes, its HDFS's copies. Its
     * primary node holds a DataNode and a NodeManager unless the cluster was created with core nodes that run, so one
     * created without keeps both as core nodes are added, the blocks it holds staying in reach.
     */
    // The YARN timeline server runs on a cluster with Hadoop, and the Tez UI on one with Tez too, as their persistent
    // interfaces are there (EmrAppUiService), but for a release of the AWS runtime for Apache Spark; the Tez UI only
    // where the cluster's image has Tez, which one with Hive, Floci's Trino or Floci's Pig has (releaseImage). The
    // daemons of one with Floci's Oozie let its server act for the users whose workflows it runs (EmrOozie.PROXY_USER),
    // those of one whose Hue runs let Hue act for the users signed in to it (EmrHue.PROXY_USER), and those of one that
    // runs HiveServer2 let it act for the users its clients connect as (EmrHiveServer2.PROXY_USER). From emr-6.11.0
    // the NodeManagers of one with Hive serve Tez's own shuffle too, which its Hive's Tez shuffles through
    // (EmrClusterStorage.TEZ_SHUFFLE_SERVICE). From emr-7.3.0 the Tez UI of one with certificates serves HTTPS with
    // them: "Tez UI that's hosted on the Tomcat server is also HTTPS-enabled when in-transit encryption is enable in
    // the EMR cluster", "Tez UI | ... | 8080 | TLS | emr-7.3.0+" (Management Guide, "Understanding in-transit
    // encryption"); no classification configures that Tomcat, so a cluster has no setting that turns it off.
    private ClusterStorage.Yarn yarnOf(EmrCluster cluster) {
        List<ClusterStorage.Node> nodes = workerNodes(cluster);
        boolean timeline = EmrSparkSteps.names(cluster.getApplications(), SNAPSHOT_MAPPER, "Hadoop")
                && !(cluster.getReleaseLabel() != null
                        && EmrServerlessSparkRunner.sparkRuntime(cluster.getReleaseLabel()));
        boolean tezImage = withHiveImage(cluster) || withPig(cluster);
        boolean tezUi = timeline && tezImage && EmrSparkSteps.names(cluster.getApplications(), SNAPSHOT_MAPPER, "Tez");
        long coreNodes = nodes.stream().filter(ClusterStorage.Node::core).count();
        return nodeManager.withHadoopFolder(EmrReleaseImages.hadoopFolder(cluster.getReleaseLabel()))
                .onNodes(nodes, (int) Math.max(1, Math.min(replication(cluster), coreNodes)),
                        EmrSparkSteps.nodeLogFolder(cluster))
                .withPrimaryWorking(primaryWorks(cluster, coreNodes))
                .withSparkHistory(EmrSparkSteps.hasSpark(cluster.getApplications(), SNAPSHOT_MAPPER))
                .withHistories(timeline, tezUi)
                .withTezShuffle(EmrSparkSteps.installsHive(cluster.getReleaseLabel(), cluster.getApplications(),
                        SNAPSHOT_MAPPER) && releaseAtLeast(cluster.getReleaseLabel(), 6, 11, 0))
                .withHbase(hbaseOf(cluster))
                .withFlinkHistory(withFlink(cluster) ? flinkHistoryOf(cluster) : null)
                .withSidecars(sidecarsOf(cluster))
                .withCoreSite(proxyUsers(cluster))
                .withHdfsSite(securityHdfsSite(cluster, primaryConfigurations(cluster)))
                .withMapredSite(securityMapredSite(cluster, primaryConfigurations(cluster)))
                .withYarnSite(securityYarnSite(cluster, primaryConfigurations(cluster)))
                .withTls(tlsOf(cluster, primaryConfigurations(cluster)))
                .withServerPorts(serverPorts(cluster))
                .withSparkHistoryHttps(sparkHistoryHttps(cluster))
                .withTezUiHttps(tezUi && pemTlsFrom(cluster, 7, 3, 0));
    }

    // Whether a cluster runs a Spark History Server that serves HTTPS: it has Spark and certificates, and its primary
    // node's spark-defaults, its security configuration's under its own, turn it on (SPARK_HISTORY_SSL), as Spark reads
    // the setting.
    static boolean sparkHistoryHttps(EmrCluster cluster) {
        return EmrSparkSteps.hasSpark(cluster.getApplications(), SNAPSHOT_MAPPER)
                && cluster.getTlsCertificates() != null && Boolean.parseBoolean(EmrSparkSteps.sparkDefaults(
                        primaryConfigurations(cluster), SNAPSHOT_MAPPER).get(SPARK_HISTORY_SSL));
    }

    // The ports of the servers a cluster runs on its primary node, Livy's, Zeppelin's, Oozie's and HiveServer2's,
    // which the node publishes for Floci.
    private List<Integer> serverPorts(EmrCluster cluster) {
        List<Integer> ports = new ArrayList<>();
        for (int port : List.of(livyPort(cluster), zeppelinPort(cluster), ooziePort(cluster),
                hiveServerPort(cluster))) {
            if (port > 0) {
                ports.add(port);
            }
        }
        return ports;
    }

    // The port of a cluster's Livy server, 0 where it runs none.
    private int livyPort(EmrCluster cluster) {
        return withLivy(cluster) ? EmrLivy.port(EmrSparkSteps.livyConf(primaryConfigurations(cluster), SNAPSHOT_MAPPER))
                : 0;
    }

    // The port of a cluster's Zeppelin server, its HTTPS one where it serves HTTPS (EmrZeppelin#port), 0 where it runs
    // none.
    private int zeppelinPort(EmrCluster cluster) {
        String configurations = primaryConfigurations(cluster);
        return withZeppelin(cluster) ? EmrZeppelin.port(zeppelinTls(cluster), EmrSparkSteps.zeppelinEnvironment(
                configurations, SNAPSHOT_MAPPER), EmrSparkSteps.zeppelinSite(configurations, SNAPSHOT_MAPPER)) : 0;
    }

    // The port of a cluster's Oozie server's web services API, its HTTPS one where it serves HTTPS
    // (EmrOozie#clientPort), 0 where it runs none.
    private int ooziePort(EmrCluster cluster) {
        return withOozie(cluster) ? EmrOozie.clientPort(oozieTls(cluster), EmrSparkSteps.oozieSite(
                primaryConfigurations(cluster), SNAPSHOT_MAPPER)) : 0;
    }

    // The port of a cluster's HiveServer2, 0 where it runs none.
    private int hiveServerPort(EmrCluster cluster) {
        return withHiveServer2(cluster) ? EmrHiveServer2.port(EmrSparkSteps.hiveSite(primaryConfigurations(cluster),
                SNAPSHOT_MAPPER)) : 0;
    }

    // Whether a cluster's HiveServer2 serves TLS: it runs one, and its primary node's hive-site, its security
    // configuration's under its own, turns it on (HIVE_SERVER2_SSL), as Hue reads the setting.
    private boolean hiveServerTls(EmrCluster cluster) {
        return withHiveServer2(cluster) && Boolean.parseBoolean(EmrSparkSteps.hiveSite(primaryConfigurations(cluster),
                SNAPSHOT_MAPPER).get(HIVE_SERVER2_SSL));
    }

    // Whether a cluster's metastore serves TLS: its in-transit encryption has PEM certificates, and its primary node's
    // hive-site, its security configuration's under its own, turns it on (HIVE_METASTORE_SSL), as the metastore on that
    // node reads it, whatever a node group's own says.
    private boolean metastoreTls(EmrCluster cluster) {
        return cluster.getTlsCertificates() != null && Boolean.parseBoolean(EmrSparkSteps.hiveSite(
                primaryConfigurations(cluster), SNAPSHOT_MAPPER).get(HIVE_METASTORE_SSL));
    }

    // Whether the nodes of a cluster's query engine, engine, serve HTTPS alone and reach each other over it, on
    // http-server.https.port 8446, as the Management Guide's in-transit table has Presto's coordinator and workers do
    // from emr-5.6.0 and Trino's from emr-6.1.0, earlier than any release Floci runs either on: its in-transit
    // encryption has PEM certificates, it runs an engine, and its primary node holds the certificate files, whose
    // key stores its engine's nodes get (primaryHoldsCertificates). Nor where its primary node's <engine>-config,
    // which comes after the settings that serve HTTPS, turns http-server.https.enabled off, as the coordinator then
    // serves HTTP alone.
    private boolean serverTls(EmrCluster cluster, EmrQueryEngine engine) {
        if (cluster.getTlsCertificates() == null || engine == null || !primaryHoldsCertificates(cluster)) {
            return false;
        }
        String https = EmrSparkSteps.engineConfig(engine, primaryConfigurations(cluster), SNAPSHOT_MAPPER)
                .get("http-server.https.enabled");
        return https == null || Boolean.parseBoolean(https);
    }

    // The Spark defaults of a run on a cluster, from these classifications of its (EmrSparkSteps.sparkDefaults), after
    // those that reach its metastore over TLS where that serves it, from emr-7.4.0 (SPARK_METASTORE_SSL), so a cluster
    // that turns the metastore's TLS off in its hive-site turns Spark's off too.
    private Map<String, String> sparkDefaults(EmrCluster cluster, String configurations) {
        Map<String, String> defaults = new LinkedHashMap<>();
        if (metastoreTls(cluster) && releaseAtLeast(cluster.getReleaseLabel(), 7, 4, 0)) {
            defaults.put(SPARK_METASTORE_SSL, "true");
            defaults.put(SPARK_METASTORE_TRUST_STORE, EmrTlsCertificates.THRIFT_KEY_STORE);
        }
        defaults.putAll(EmrSparkSteps.sparkDefaults(configurations, SNAPSHOT_MAPPER));
        return defaults;
    }

    // The properties that let the servers a cluster runs act for their users, Oozie's, Hue's and HiveServer2's.
    private Map<String, String> proxyUsers(EmrCluster cluster) {
        Map<String, String> properties = new LinkedHashMap<>();
        if (withOozie(cluster)) {
            properties.putAll(EmrOozie.PROXY_USER);
        }
        if (runsHue(cluster)) {
            properties.putAll(EmrHue.PROXY_USER);
        }
        if (withHiveServer2(cluster)) {
            properties.putAll(EmrHiveServer2.PROXY_USER);
        }
        return properties;
    }

    // The primary node's Flink history server, at the port the cluster's flink-conf gives it, with the variables a
    // step's Flink takes the cluster's flink-conf and Log4j lines from, without what marks a step's image as having
    // Floci's Flink.
    private static ClusterStorage.FlinkHistory flinkHistoryOf(EmrCluster cluster) {
        String configurations = primaryConfigurations(cluster);
        Map<String, String> variables = new LinkedHashMap<>(EmrSparkSteps.flinkEnvironment(configurations,
                SNAPSHOT_MAPPER));
        variables.remove(EmrServerlessSparkRunner.FLINK_VARIABLE);
        return new ClusterStorage.FlinkHistory(EmrFlink.historyWebPort(
                EmrSparkSteps.flinkConf(configurations, SNAPSHOT_MAPPER)), Map.copyOf(variables));
    }

    // What a cluster asks of YARN when it is read, which may be later than now; what it asks now, if it has gone by
    // then.
    private Supplier<ClusterStorage.Yarn> currentYarn(EmrCluster cluster, String accountId, String region) {
        String clusterId = cluster.getId();
        ClusterStorage.Yarn asked = yarnOf(cluster);
        return () -> RequestScopes.callAs(accountId, region,
                () -> call(() -> clusterStore.get(clusterId).map(this::yarnOf).orElse(asked)));
    }

    // A cluster's core and task nodes when they are read, which may be later than now; those of now, if it has gone by
    // then.
    private Supplier<List<ClusterStorage.Node>> currentNodes(EmrCluster cluster, String accountId, String region) {
        String clusterId = cluster.getId();
        List<ClusterStorage.Node> asked = workerNodes(cluster);
        return () -> RequestScopes.callAs(accountId, region,
                () -> call(() -> clusterStore.get(clusterId).map(this::workerNodes).orElse(asked)));
    }

    // Whether a cluster's query engine has nodes of its own (ClusterStorage.QueryEngine.ownNodes): Floci runs its
    // engine, and it has Trino alone from emr-7.14.0, whose core and task nodes run Trino's workers and no YARN or
    // HDFS.
    private boolean engineOwnNodes(EmrCluster cluster) {
        return runsQueryEngine(cluster)
                && EmrSparkSteps.trinoAlone(cluster.getReleaseLabel(), cluster.getApplications(), SNAPSHOT_MAPPER);
    }

    // The core and task nodes a cluster runs in containers of their own: YARN's (see runsYarn), else, where its Trino
    // has nodes of its own, those that run its workers (trino.max-workers), each worker its node's container; none
    // elsewhere.
    private List<ClusterStorage.Node> containerNodes(EmrCluster cluster) {
        if (runsYarn(cluster)) {
            return workerNodes(cluster);
        }
        return engineOwnNodes(cluster) ? ClusterStorage.QueryEngine.workers(workerNodes(cluster),
                engineSettings.get(runningEngineOf(cluster)).maxWorkers()) : List.of();
    }

    // A resize reaches the nodes of a cluster a step has started them on, on another thread, as they take a while, and
    // the workers of a Trino with nodes of its own, which follow its nodes; on any other cluster the first step starts
    // those it asks for then. Each instance group and fleet it changes is RESIZING until its nodes have followed, or
    // at once where none follow it.
    private void resizeNodes(EmrCluster cluster) {
        String region = regionOf(cluster);
        if (lifecycle.resizing(cluster, now(), region)) {
            clusterStore.put(cluster.getId(), cluster);
        }
        Map<String, List<Integer>> sizes = EmrClusterLifecycle.sizes(cluster);
        boolean yarnNodes = runsYarn(cluster);
        if (cluster.isStorageCreated() && (yarnNodes || engineOwnNodes(cluster))) {
            String accountId = regionResolver.getAccountId();
            Supplier<ClusterStorage.Yarn> yarn = yarnNodes ? currentYarn(cluster, accountId, region) : null;
            String clusterId = cluster.getId();
            long resize = resizesAsked.incrementAndGet();
            lastResizes.put(clusterKey(accountId, clusterId), resize);
            stepExecutor.execute(() -> {
                // One whose nodes could not follow it is tried again, unless a resize asked since takes it up.
                if ((!nodesFollowed(clusterId, accountId, region, yarn)
                        || !resized(clusterId, accountId, region, sizes, resize))
                        && lastResize(accountId, clusterId, resize)) {
                    resumeResizeAt(accountId, clusterId, region, clock.instant().plus(RESIZE_RETRY));
                }
            });
        } else if (lifecycle.resized(cluster, sizes, now(), region)) {
            clusterStore.put(cluster.getId(), cluster);
        }
    }

    // Brings the cluster's nodes to a resize: whether they have followed it, the nodes it adds bootstrapped and started
    // and those it no longer wants gone, or have nothing more to follow as the cluster ends; false where Docker refused
    // part of it, to be tried again.
    private boolean nodesFollowed(String clusterId, String accountId, String region,
                                  Supplier<ClusterStorage.Yarn> yarn) {
        // A node it adds runs the cluster's bootstrap actions before it starts; one that failed them ends it.
        try {
            bootstrapAddedNodes(clusterId, accountId, region);
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not bootstrap the nodes added to EMR cluster {0}: {1}", clusterId, e.getMessage());
            return false;
        }
        if (!RequestScopes.callAs(accountId, region,
                () -> call(() -> clusterStore.get(clusterId).filter(EmrService::nodesMayStart).isPresent()))) {
            return true;
        }
        if (yarn == null) {
            return clusterStorage.resizeQueryEngine(clusterId);
        }
        if (!clusterStorage.resize(clusterId, yarn)) {
            return false;
        }
        // The instances of the nodes it no longer wants are terminated once those have gone.
        clusterStorage.awaitNodesGone(clusterId);
        return true;
    }

    // Ends the resizes of the cluster's instance groups and fleets that asked for {@code sizes}, its nodes having
    // followed them, where {@code resize} is the last one asked of it; false where that could not be stored, to be
    // tried again.
    private boolean resized(String clusterId, String accountId, String region, Map<String, List<Integer>> sizes,
                            long resize) {
        try {
            RequestScopes.runAs(accountId, region, () -> run(() -> {
                if (!lastResize(accountId, clusterId, resize)) {
                    return;
                }
                clusterStore.get(clusterId).ifPresent(cluster -> {
                    if (lifecycle.resized(cluster, sizes, now(), region)) {
                        clusterStore.put(clusterId, cluster);
                    }
                });
                lastResizes.remove(clusterKey(accountId, clusterId), resize);
            }));
            return true;
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not end the resize of EMR cluster {0}: {1}", clusterId, e.getMessage());
            return false;
        }
    }

    // A cluster's core and task nodes as containers: "Core nodes run the Data Node daemon" and "a core node runs YARN
    // NodeManager daemons", and "Task nodes don't run the Data Node daemon". No more than the setting allows, core
    // nodes first, as they hold HDFS, and no fewer core nodes than HDFS keeps copies, as "Amazon EMR will not allow
    // clusters to scale core nodes below dfs.replication". A fleet's unit of capacity is one node. Neither kind is
    // built past the setting, however many a cluster asks for. A group's or fleet's nodes run what its configurations
    // give them (nodeSettings).
    List<ClusterStorage.Node> workerNodes(EmrCluster cluster) {
        int floor = coreFloor(cluster);
        List<ClusterStorage.Node> core = new ArrayList<>();
        List<ClusterStorage.Node> task = new ArrayList<>();
        for (EmrInstanceGroup group : cluster.getInstanceGroups()) {
            boolean isCore = "CORE".equals(group.getInstanceGroupType());
            if (isCore || "TASK".equals(group.getInstanceGroupType())) {
                addNodes(cluster, groupNumber(cluster.getInstanceGroups(), group),
                        nodesOf(isCore, group.getRequestedInstanceCount(), floor), isCore, isCore ? core : task,
                        maxWorkerNodes, group.getTerminatedOrdinals(),
                        nodeSettings(cluster, groupConfigurations(cluster, group), isCore));
            }
        }
        for (EmrInstanceFleet fleet : cluster.getInstanceFleets()) {
            int number = fleetNumber(cluster.getInstanceFleets(), fleet);
            if (number > 0) {
                boolean isCore = "CORE".equals(fleet.getInstanceFleetType());
                addNodes(cluster, number, nodesOf(isCore, fleetCapacity(fleet), floor), isCore, isCore ? core : task,
                        maxWorkerNodes, List.of(), nodeSettings(cluster, fleetConfigurations(cluster, fleet), isCore));
            }
        }
        List<ClusterStorage.Node> nodes = new ArrayList<>(core);
        nodes.addAll(task);
        long asked = askedNodes(cluster, false);
        if (asked > maxWorkerNodes) {
            LOG.infov("EMR cluster {0} asks for {1} core and task nodes, and runs the first {2}, as yarn-max-worker-nodes"
                    + " says", cluster.getId(), asked, maxWorkerNodes);
            return List.copyOf(nodes.subList(0, Math.min(nodes.size(), maxWorkerNodes)));
        }
        return nodes;
    }

    // The core and task nodes a cluster asks for, or its core nodes alone, as workerNodes builds them before
    // yarn-max-worker-nodes caps them.
    private long askedNodes(EmrCluster cluster, boolean coreOnly) {
        int floor = coreFloor(cluster);
        long asked = 0;
        for (EmrInstanceGroup group : cluster.getInstanceGroups()) {
            boolean isCore = "CORE".equals(group.getInstanceGroupType());
            if (isCore || !coreOnly && "TASK".equals(group.getInstanceGroupType())) {
                asked += nodesOf(isCore, group.getRequestedInstanceCount(), floor);
            }
        }
        for (EmrInstanceFleet fleet : cluster.getInstanceFleets()) {
            boolean isCore = "CORE".equals(fleet.getInstanceFleetType());
            if ((isCore || !coreOnly) && fleetNumber(cluster.getInstanceFleets(), fleet) > 0) {
                asked += nodesOf(isCore, fleetCapacity(fleet), floor);
            }
        }
        return asked;
    }

    // Whether the primary node runs a NodeManager too: where the cluster was created without core nodes, or runs none
    // of the core nodes it has.
    private static boolean primaryWorks(EmrCluster cluster, long coreNodesRun) {
        return cluster.getProvisionedCoreNodes() == 0 || coreNodesRun == 0;
    }

    // The nodes a group or fleet asking for that many has: no fewer than the floor where it is the core's.
    private static long nodesOf(boolean core, long count, int floor) {
        return Math.max(core ? Math.max(count, floor) : count, 0);
    }

    // A fleet's target capacity, a node to a unit.
    private static long fleetCapacity(EmrInstanceFleet fleet) {
        return (long) fleet.getTargetOnDemandCapacity() + fleet.getTargetSpotCapacity();
    }

    // Up to count nodes of the group, as long as the list holds fewer than limit, none at an ordinal terminated holds,
    // each running what settings say.
    private static void addNodes(EmrCluster cluster, int group, long count, boolean core,
                                 List<ClusterStorage.Node> nodes, int limit, List<Integer> terminated,
                                 NodeSettings settings) {
        PrimitiveIterator.OfLong ordinals = ordinalsFrom(terminated, 1);
        for (long k = 1; k <= count && nodes.size() < limit; k++) {
            long ordinal = ordinals.nextLong();
            String id = group + "-" + ordinal;
            nodes.add(new ClusterStorage.Node(id,
                    AwsRegions.ec2PrivateIpDnsName(privateIpAddress(group, ordinal), cluster.getRegion()), core,
                    cluster.getNodeBootstrapImages().get(id), settings.hbase(), settings.engine(),
                    settings.hdfsSite(), settings.mapredSite(), settings.yarnSite(), settings.tls()));
        }
    }

    // What the nodes of a core or task group or fleet run with where its configurations (groupConfigurations,
    // fleetConfigurations) make it other than what the primary node runs (primaryConfigurations): a core node's region
    // server, the HBase of the cluster on a node with them, and a node's query engine worker, the engine as such a
    // node runs it.
    private NodeSettings nodeSettings(EmrCluster cluster, String configurations, boolean core) {
        String primary = primaryConfigurations(cluster);
        if (Objects.equals(configurations, primary)) {
            return NodeSettings.AS_PRIMARY;
        }
        ClusterStorage.Hbase primaryHbase = hbaseOf(cluster, primary);
        ClusterStorage.Hbase hbase = core && primaryHbase != null
                ? regionServerHbase(hbaseOf(cluster, configurations), primaryHbase) : null;
        ClusterStorage.QueryEngine engine = queryEngineWith(cluster, configurations, null);
        Map<String, String> hdfsSite = securityHdfsSite(cluster, configurations);
        Map<String, String> mapredSite = securityMapredSite(cluster, configurations);
        Map<String, String> yarnSite = securityYarnSite(cluster, configurations);
        ClusterStorage.Tls tls = tlsOf(cluster, configurations);
        return new NodeSettings(hbase == null || hbase.equals(primaryHbase) ? null : hbase,
                engine == null || engine.equals(queryEngineWith(cluster, primary, null)) ? null : engine,
                hdfsSite.equals(securityHdfsSite(cluster, primary)) ? null : hdfsSite,
                mapredSite.equals(securityMapredSite(cluster, primary)) ? null : mapredSite,
                yarnSite.equals(securityYarnSite(cluster, primary)) ? null : yarnSite,
                Objects.equals(tls, tlsOf(cluster, primary)) ? null : tls);
    }

    // What a core node's region server runs with where its group's classifications give it own: those, but where
    // HBase keeps its data, which its master and every region server share, as the primary node's say: on S3 or in the
    // cluster's HDFS, with the role it reaches S3 as, and its root folder and write-ahead logs (EmrHbase.SHARED_SITE).
    private static ClusterStorage.Hbase regionServerHbase(ClusterStorage.Hbase own, ClusterStorage.Hbase primary) {
        Map<String, String> site = new LinkedHashMap<>(own.site());
        for (String shared : EmrHbase.SHARED_SITE) {
            String value = primary.site().get(shared);
            if (value == null) {
                site.remove(shared);
            } else {
                site.put(shared, value);
            }
        }
        return new ClusterStorage.Hbase(site, own.log4j2(), own.environment(), own.zookeeperConfig(), primary.s3(),
                primary.role(), own.phoenix());
    }

    // What a core or task node runs that differs from what the primary node runs (ClusterStorage.Node): the HBase its
    // region server runs with, its query engine worker's, its daemons' hdfs-site, mapred-site and yarn-site settings,
    // and its certificates' ssl-server.xml and ssl-client.xml properties, each null where it is the primary node's.
    private record NodeSettings(ClusterStorage.Hbase hbase, ClusterStorage.QueryEngine engine,
                                Map<String, String> hdfsSite, Map<String, String> mapredSite,
                                Map<String, String> yarnSite, ClusterStorage.Tls tls) {

        // A node that runs as the primary node does.
        static final NodeSettings AS_PRIMARY = new NodeSettings(null, null, null, null, null, null);
    }

    // The core nodes a cluster keeps, however few it asks for: as many as HDFS keeps copies, or as it was provisioned
    // with where that is fewer.
    private int coreFloor(EmrCluster cluster) {
        return Math.min(cluster.getProvisionedCoreNodes(), replication(cluster));
    }

    // "Amazon EMR sets this value based on the number of core nodes the cluster is provisioned with": 1 "for clusters
    // that are provisioned with less than four core nodes", 2 "for clusters that are provisioned with less than ten
    // core nodes", 3 "for all other clusters". "To overwrite the default value, use the hdfs-site classification."
    private int replication(EmrCluster cluster) {
        String configured = EmrSparkSteps.hdfsSite(cluster.getConfigurations(), SNAPSHOT_MAPPER).get("dfs.replication");
        if (configured != null) {
            Integer copies = aboveZero(configured);
            if (copies != null) {
                return copies;
            }
            LOG.warnv("The dfs.replication of EMR cluster {0}, {1}, is not a whole number above zero, so it keeps EMR''s"
                    + " default", cluster.getId(), configured);
        }
        int core = cluster.getProvisionedCoreNodes();
        return core < 4 ? 1 : core < 10 ? 2 : 3;
    }

    // The whole number a setting gives, when it is one above zero, else null.
    private static Integer aboveZero(String setting) {
        try {
            int number = Integer.parseInt(setting.trim());
            return number > 0 ? number : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static int coreNodes(EmrCluster cluster) {
        int groups = cluster.getInstanceGroups().stream().filter(group -> "CORE".equals(group.getInstanceGroupType()))
                .mapToInt(EmrInstanceGroup::getRequestedInstanceCount).sum();
        int fleets = cluster.getInstanceFleets().stream().filter(fleet -> "CORE".equals(fleet.getInstanceFleetType()))
                .mapToInt(fleet -> fleet.getTargetOnDemandCapacity() + fleet.getTargetSpotCapacity()).sum();
        return groups + fleets;
    }

    /**
     * Whether a cluster's primary node runs YARN, which its steps' Spark runs on: "the primary node runs the YARN
     * ResourceManager service", and a core node "YARN NodeManager daemons, Hadoop MapReduce tasks, and Spark
     * executors". It does on a network of the cluster's own, as its metastore does, unless the cluster has Trino alone
     * from emr-7.14.0, which runs no YARN ({@link EmrSparkSteps#trinoAlone}). A cluster bootstrapped by an earlier
     * Floci runs from an image that may hold no YARN, so it keeps to local mode, its HDFS in the release's Hive image,
     * as it did.
     */
    private boolean runsYarn(EmrCluster cluster) {
        return releaseImages != null && clusterStorage != null && clusterStorage.ownNetwork(dockerNetwork)
                && (cluster.getBootstrapImage() == null || cluster.isBootstrapImageRunsYarn())
                && !EmrSparkSteps.trinoAlone(cluster.getReleaseLabel(), cluster.getApplications(), SNAPSHOT_MAPPER);
    }

    /**
     * Whether the certificate files of a cluster's in-transit encryption reach its primary node, as EMR's reach every
     * node of a cluster with them: on one that runs YARN, with it ({@link ClusterStorage.Yarn#tls}), and on one with
     * Trino alone from emr-7.14.0, which runs none ({@link EmrSparkSteps#trinoAlone}), with the metastore its primary
     * node runs ({@link ClusterStorage.HiveMetastore#tls}), on a network of the cluster's own, as YARN runs; on no
     * other cluster, whose HDFS takes none of its security configuration's settings either.
     */
    private boolean primaryHoldsCertificates(EmrCluster cluster) {
        return runsYarn(cluster) || releaseImages != null && clusterStorage != null
                && clusterStorage.ownNetwork(dockerNetwork)
                && EmrSparkSteps.trinoAlone(cluster.getReleaseLabel(), cluster.getApplications(), SNAPSHOT_MAPPER);
    }

    /**
     * The image a cluster runs its HDFS in: its release's EMR Serverless Hive image, which has HDFS's daemons, or, for
     * a release of the AWS runtime for Apache Spark, which has no Hive image, {@link #SPARK_RUNTIME_HDFS_RELEASE}'s.
     */
    private String hdfsImage(String releaseLabel) {
        String release = EmrServerlessSparkRunner.sparkRuntime(releaseLabel) ? SPARK_RUNTIME_HDFS_RELEASE
                : releaseLabel;
        return EmrServerlessSparkRunner.image(hiveImageTemplate, release, SparkJobRunner.Engine.HIVE);
    }

    // A cluster's BootstrapActionConfig list, as RunJobFlow stored it once it had checked it.
    private static List<BootstrapRunner.Action> bootstrapActions(EmrCluster cluster) {
        List<BootstrapRunner.Action> actions = new ArrayList<>();
        try {
            for (JsonNode action : SNAPSHOT_MAPPER.readTree(cluster.getBootstrapActions())) {
                JsonNode script = action.path("ScriptBootstrapAction");
                List<String> args = new ArrayList<>();
                script.path("Args").forEach(arg -> args.add(JsonNodes.asText(arg)));
                actions.add(new BootstrapRunner.Action(JsonNodes.asText(action.path("Name")), JsonNodes.asText(script.path("Path")),
                        args));
            }
        } catch (JacksonException ignored) {
            // RunJobFlow stored the list as it came, and checked that it is one.
        }
        return actions;
    }

    /**
     * A link-local address on the cluster's network, where its instance metadata relay, started first in the image the
     * container runs, answers a container given it as {@code instance}; null where the cluster's containers have no
     * such network. A relay that cannot start is thrown, so what would read it fails, as no EC2 instance runs without
     * its metadata.
     */
    private MetadataPlace metadataPlace(String clusterId, String accountId, String region, String imageTemplate,
                                        String releaseLabel, Instance instance) {
        if (clusterStorage == null || instance == null) {
            return null;
        }
        try {
            String network = clusterStorage.metadataNetwork(clusterId, accountId, region,
                    EmrServerlessSparkRunner.image(imageTemplate, releaseLabel), dockerNetwork);
            String address = network == null ? null : clusterStorage.metadataAddress(clusterId, instance);
            return address == null ? null : new MetadataPlace(network, address);
        } catch (RuntimeException e) {
            throw new IllegalStateException("The instance metadata of EMR cluster " + clusterId + " could not start: "
                    + e.getMessage(), e);
        }
    }

    /** Where a container reads its node's instance metadata: its link-local address on its cluster's network. */
    private record MetadataPlace(String network, String address) {}

    // A cluster's bootstrap thread: its actions run to their end, which then ends its BOOTSTRAPPING. They run in
    // a cluster with Hive's image, which is made first when it is not there yet, unless the cluster ended, or a reset
    // removed it, before the thread ran; a failure to make it ends the cluster as one to run the bootstrap does.
    private void runBootstrap(BootstrapRunner.Bootstrap bootstrap, BootstrapLaunch launch,
                              Supplier<String> releaseImage, Instance primary, List<BootstrapNode> nodes) {
        // A teardown since the bootstrap was handed off stops it as it does a step, before it runs or as it goes.
        BooleanSupplier cancelled = () -> teardowns.get() != launch.teardownsBefore()
                || !RequestScopes.callAs(launch.accountId(), launch.region(), () -> stillBootstrapping(launch));
        BootstrapRunner.Outcome outcome;
        String image = null;
        String address = null;
        boolean metadataMade = false;
        List<CompletableFuture<NodeRun>> onNodes = List.of();
        List<NodeRun> nodeRuns = List.of();
        // Set once the primary node's actions have failed, which ends the cluster, so its nodes' stop then.
        AtomicBoolean primaryFailed = new AtomicBoolean();
        BooleanSupplier nodesCancelled = () -> primaryFailed.get() || cancelled.getAsBoolean();
        try {
            try {
                image = releaseImage != null && !cancelled.getAsBoolean() ? releaseImage.get() : null;
                BootstrapRunner.Bootstrap running = image != null ? bootstrap.inImage(image) : bootstrap;
                // The actions run as on the primary node, whose instance metadata they read.
                MetadataPlace place = null;
                if (!cancelled.getAsBoolean()) {
                    metadataMade = clusterStorage != null && primary != null
                            && clusterStorage.metadataServed(dockerNetwork);
                    place = metadataPlace(running.clusterId(), running.accountId(), running.region(),
                            running.imageTemplate(), running.releaseLabel(), primary);
                }
                address = place != null ? place.address() : null;
                onNodes = startNodeBootstraps(running, nodes, place != null ? place.network() : null,
                        nodesCancelled);
                outcome = bootstrapRunner.run(place != null ? running.onMetadata(place.network(), place.address())
                        : running, cancelled);
            } catch (RuntimeException e) {
                LOG.warnv(e, "The bootstrap actions of EMR cluster {0} could not run", launch.clusterId());
                outcome = BootstrapRunner.Outcome.couldNotRun(e.getMessage());
            }
            if (outcome.image() == null && !outcome.stopped() && !onNodes.isEmpty()) {
                primaryFailed.set(true);
                bootstrapRunner.stop(launch.clusterId());
            }
        } finally {
            // The nodes' bootstraps end before the image they run in is let go.
            nodeRuns = onNodes.stream().map(CompletableFuture::join).toList();
            // An image it kept is built on this one, which Docker then keeps, so a newer one may remove it only as that
            // image goes.
            if (image != null) {
                releaseImages.released(image);
            }
            if (address != null) {
                clusterStorage.releaseMetadataAddress(address);
            }
        }
        BootstrapRunner.Outcome ended = outcome;
        boolean storageMade = metadataMade;
        List<NodeRun> runs = nodeRuns;
        // One that ended, however, after a teardown began ends as one Floci stopped, which starts no step: the
        // service's lock orders the two.
        AtomicBoolean tornDownSince = new AtomicBoolean();
        RequestScopes.runAs(launch.accountId(), launch.region(), () -> run(() -> {
            tornDownSince.set(teardowns.get() != launch.teardownsBefore());
            bootstrapEnded(bootstrap, launch, tornDownSince.get() ? BootstrapRunner.Outcome.halted() : ended,
                    storageMade, tornDownSince.get() ? List.of() : runs);
        }));
        // The images it committed as the teardown began go, as no cluster starts from them.
        if (tornDownSince.get()) {
            if (ended.image() != null) {
                bootstrapRunner.removeImage(ended.image());
            }
            runs.stream().map(run -> run.outcome().image()).filter(Objects::nonNull)
                    .forEach(bootstrapRunner::removeImage);
        }
    }

    // Under the service's lock: the images nodes' bootstraps left are the cluster's, each the one its node runs from
    // where the cluster still has the node, else kept until the cluster ends, as one a resize took away while its
    // bootstrap ran, so one added again in its place runs the actions again, as a new instance would.
    private void recordNodeImages(EmrCluster cluster, Map<String, String> images) {
        Set<String> wanted = new HashSet<>();
        workerNodes(cluster).forEach(node -> wanted.add(node.id()));
        images.forEach((node, image) -> {
            if (!wanted.contains(node)) {
                cluster.getRetiredBootstrapImages().add(image);
                return;
            }
            String replaced = cluster.getNodeBootstrapImages().put(node, image);
            if (replaced != null && !replaced.equals(image)) {
                cluster.getRetiredBootstrapImages().add(replaced);
            }
        });
    }

    /** A core or task node a cluster's bootstrap actions run on: the node, the EC2 instance it is, its log folder. */
    private record BootstrapNode(ClusterStorage.Node node, Instance instance, String logFolder) {}

    /** How a core or task node's bootstrap ended. */
    private record NodeRun(BootstrapNode node, BootstrapRunner.Outcome outcome) {}

    /** Why a cluster ends: its reason's code and message. */
    private record EndReason(String code, String message) {}

    // "logs/<cluster-id>/node/<instance-id>/bootstrap-actions/<action-number>/stdout.gz", each node's under its own
    // instance.
    private static String bootstrapLogFolder(EmrCluster cluster, String instanceId) {
        return EmrServerlessSparkRunner.logFolder(cluster.getLogUri(),
                cluster.getId() + "/node/" + instanceId + "/bootstrap-actions/");
    }

    // A cluster's core and task nodes that run its bootstrap actions and have no image of their own yet: those it runs
    // in containers of their own (see containerNodes).
    private List<BootstrapNode> nodesToBootstrap(EmrCluster cluster, String accountId) {
        List<BootstrapNode> nodes = new ArrayList<>();
        for (ClusterStorage.Node node : containerNodes(cluster)) {
            if (node.image() == null) {
                int dash = node.id().indexOf('-');
                Instance instance = nodeInstance(cluster, accountId, Integer.parseInt(node.id().substring(0, dash)),
                        Long.parseLong(node.id().substring(dash + 1)));
                nodes.add(new BootstrapNode(node, instance, bootstrapLogFolder(cluster, instance.getInstanceId())));
            }
        }
        return nodes;
    }

    // Each node's bootstrap, on a thread of its own, in running's image, as that node, on network where the cluster's
    // relay serves its metadata.
    private List<CompletableFuture<NodeRun>> startNodeBootstraps(BootstrapRunner.Bootstrap running,
                                                                List<BootstrapNode> nodes, String network,
                                                                BooleanSupplier cancelled) {
        List<CompletableFuture<NodeRun>> started = new ArrayList<>();
        for (BootstrapNode node : nodes) {
            BootstrapRunner.Bootstrap onNode = running.onNode(node.node().id(), node.node().core() ? "CORE" : "TASK",
                    node.logFolder());
            started.add(CompletableFuture.supplyAsync(
                    () -> new NodeRun(node, bootstrapNode(onNode, node.instance(), network, cancelled)),
                    NODE_BOOTSTRAPS));
        }
        return started;
    }

    // A node's bootstrap, at an address of its own on network, where the relay answers it as instance. One whose
    // actions fail runs them again in a fresh container, as EMR "attempts to reallocate the failed instances".
    private BootstrapRunner.Outcome bootstrapNode(BootstrapRunner.Bootstrap bootstrap, Instance instance,
                                                  String network, BooleanSupplier cancelled) {
        BootstrapRunner.Outcome outcome = BootstrapRunner.Outcome.halted();
        for (int attempt = 1; attempt <= NODE_BOOTSTRAP_ATTEMPTS && !cancelled.getAsBoolean(); attempt++) {
            String address = null;
            try {
                address = network != null ? clusterStorage.metadataAddress(bootstrap.clusterId(), instance) : null;
                outcome = bootstrapRunner.run(address != null ? bootstrap.onMetadata(network, address) : bootstrap,
                        cancelled);
            } catch (RuntimeException e) {
                LOG.warnv(e, "The bootstrap actions of node {0} of EMR cluster {1} could not run", bootstrap.node(),
                        bootstrap.clusterId());
                outcome = BootstrapRunner.Outcome.couldNotRun(e.getMessage());
            } finally {
                if (address != null) {
                    clusterStorage.releaseMetadataAddress(address);
                }
            }
            if (outcome.image() != null || outcome.stopped()) {
                break;
            }
            LOG.infov("The bootstrap actions of node {0} of EMR cluster {1} failed (attempt {2})", bootstrap.node(),
                    bootstrap.clusterId(), attempt);
        }
        return outcome;
    }

    // The reason a cluster ends as a node's bootstrap failed, which AWS gives no words for: an action that exited with
    // another code than 0, one whose script could not be read, or a bootstrap that could not run.
    private static EndReason nodeFailure(NodeRun failed, BootstrapRunner.Bootstrap bootstrap) {
        BootstrapRunner.Outcome outcome = failed.outcome();
        String role = failed.node().node().core() ? "core" : "task";
        String instance = failed.node().instance().getInstanceId();
        if (outcome.exitCode() != null) {
            return new EndReason(EmrClusterLifecycle.BOOTSTRAP_FAILURE,
                    NODE_ACTION_FAILED.formatted(role, instance, outcome.failedAction()));
        }
        if (outcome.failedAction() != null) {
            return new EndReason(EmrClusterLifecycle.BOOTSTRAP_FAILURE, BOOTSTRAP_ACTION_NOT_READ.formatted(role,
                    instance, outcome.failedAction(), bootstrap.actions().get(outcome.failedAction() - 1).path(),
                    outcome.failure()));
        }
        return new EndReason(EmrClusterLifecycle.INTERNAL_ERROR, BOOTSTRAP_NOT_RUN.formatted(outcome.failure()));
    }

    // Removes images no cluster names, off the service's lock.
    private void dropImages(String image, Collection<String> nodeImages) {
        List<String> images = new ArrayList<>(nodeImages);
        if (image != null) {
            images.add(image);
        }
        for (String dropped : images) {
            stepExecutor.execute(() -> bootstrapRunner.removeImage(dropped));
        }
    }

    /**
     * Runs a cluster's bootstrap actions on each of its core and task nodes that has no image of its own yet, one a
     * resize added since its bootstrap, before it starts, as "If you add nodes to a running cluster, bootstrap actions
     * also run on those nodes in the same way", each as at the cluster's start; and lets the images of the nodes it no
     * longer has go, so one added again runs them again, as a new instance would. One whose actions fail twice ends the
     * cluster, as at its start.
     */
    private void bootstrapAddedNodes(String clusterId, String accountId, String region) {
        if (bootstrapRunner == null) {
            return;
        }
        synchronized (nodeBootstrapLocks.computeIfAbsent(clusterKey(accountId, clusterId), key -> new Object())) {
            AddedNodes added = RequestScopes.callAs(accountId, region,
                    () -> call(() -> addedNodes(clusterId, accountId)));
            if (added == null) {
                return;
            }
            if (added.nodes().isEmpty()) {
                return;
            }
            long teardown = teardowns.get();
            BooleanSupplier cancelled = () -> teardowns.get() != teardown
                    || !RequestScopes.callAs(accountId, region, () -> call(() -> clusterStore.get(clusterId)
                            .filter(EmrService::nodesMayStart).isPresent()));
            String image = null;
            List<NodeRun> runs;
            String key = clusterKey(accountId, clusterId);
            nodesBootstrapping.add(key);
            try {
                image = added.releaseImage() != null ? added.releaseImage().get() : null;
                BootstrapRunner.Bootstrap running = image != null ? added.bootstrap().inImage(image)
                        : added.bootstrap();
                String network = clusterStorage.metadataNetwork(clusterId, accountId, region,
                        EmrServerlessSparkRunner.image(running.imageTemplate(), running.releaseLabel()), dockerNetwork);
                runs = startNodeBootstraps(running, added.nodes(), network, cancelled).stream()
                        .map(CompletableFuture::join).toList();
            } catch (RuntimeException e) {
                // As a bootstrap that cannot run at the cluster's start: the nodes cannot start, and the cluster ends.
                LOG.warnv(e, "The bootstrap actions of the nodes added to EMR cluster {0} could not run", clusterId);
                String why = e.getMessage();
                runs = added.nodes().stream().map(node -> new NodeRun(node, BootstrapRunner.Outcome.couldNotRun(why)))
                        .toList();
            } finally {
                nodesBootstrapping.remove(key);
                if (image != null) {
                    releaseImages.released(image);
                }
            }
            List<NodeRun> ended = runs;
            RequestScopes.runAs(accountId, region,
                    () -> run(() -> addedNodesBootstrapped(clusterId, ended, added.bootstrap())));
        }
    }

    /** The nodes a cluster's bootstrap actions run on as a resize added them. */
    private record AddedNodes(BootstrapRunner.Bootstrap bootstrap, Supplier<String> releaseImage,
                              List<BootstrapNode> nodes) {}

    // Under the service's lock: the nodes bootstrapAddedNodes runs a cluster's bootstrap actions on; null for a cluster
    // whose nodes run none of their own.
    private AddedNodes addedNodes(String clusterId, String accountId) {
        Optional<EmrCluster> found = clusterStore.get(clusterId).filter(EmrService::nodesMayStart);
        if (found.isEmpty() || found.get().getBootstrapImage() == null
                || !runsYarn(found.get()) && !engineOwnNodes(found.get())) {
            return null;
        }
        EmrCluster cluster = found.get();
        // A node it no longer has keeps its image until the cluster ends, which one being decommissioned may run from.
        Set<String> wanted = new HashSet<>();
        workerNodes(cluster).forEach(node -> wanted.add(node.id()));
        List<String> retired = cluster.getRetiredBootstrapImages();
        if (cluster.getNodeBootstrapImages().entrySet().removeIf(entry -> !wanted.contains(entry.getKey())
                && retired.add(entry.getValue()))) {
            clusterStore.put(clusterId, cluster);
        }
        BootstrapRunner.Bootstrap bootstrap = new BootstrapRunner.Bootstrap(clusterId, accountId, regionOf(cluster),
                cluster.getReleaseLabel(), imageTemplate, dockerNetwork, instanceProfileRole(cluster, accountId),
                bootstrapActions(cluster), null);
        return new AddedNodes(bootstrap, releaseImage(cluster), nodesToBootstrap(cluster, accountId));
    }

    // Whether a cluster may still start nodes: not one that is ending or has ended.
    private static boolean nodesMayStart(EmrCluster cluster) {
        return !EmrClusterLifecycle.TERMINATING.equals(cluster.getState())
                && !EmrClusterLifecycle.isTerminated(cluster.getState());
    }

    // Under the service's lock: the images the added nodes' bootstraps left are the cluster's, and one whose actions
    // failed twice ends it; a cluster that is gone keeps none.
    private void addedNodesBootstrapped(String clusterId, List<NodeRun> runs, BootstrapRunner.Bootstrap bootstrap) {
        Map<String, String> images = new LinkedHashMap<>();
        NodeRun failed = null;
        for (NodeRun run : runs) {
            if (run.outcome().image() != null) {
                images.put(run.node().node().id(), run.outcome().image());
            } else if (failed == null && !run.outcome().stopped()) {
                failed = run;
            }
        }
        Optional<EmrCluster> found = clusterStore.get(clusterId);
        if (found.isEmpty()) {
            dropImages(null, images.values());
            return;
        }
        EmrCluster cluster = found.get();
        recordNodeImages(cluster, images);
        if (failed != null && nodesMayStart(cluster)) {
            EndReason reason = nodeFailure(failed, bootstrap);
            lifecycle.terminate(cluster, reason.code(), reason.message(), now(), regionOf(cluster));
        }
        store(cluster);
    }

    // Whether a cluster's bootstrap may still start, or go on: one that ended, or a reset removed, is past it.
    private synchronized boolean stillBootstrapping(BootstrapLaunch launch) {
        return launch.launchedIn() == generation
                && clusterStore.get(launch.clusterId()).filter(EmrService::bootstrapsInContainer).isPresent();
    }

    /**
     * Ends a cluster's BOOTSTRAPPING as its bootstrap ended: RUNNING when every action succeeded, or ended,
     * with errors, when one failed or they could not run. A cluster that ended meanwhile, or that a reset
     * since removed, stays as it is, and an image its bootstrap left goes. One Floci itself stopped, by a
     * reset's teardown or its shutdown, is left BOOTSTRAPPING and still counted as bootstrapping: the reset
     * wipes it, and a restart ends it.
     */
    private void bootstrapEnded(BootstrapRunner.Bootstrap bootstrap, BootstrapLaunch launch,
                                BootstrapRunner.Outcome outcome, boolean storageMade, List<NodeRun> nodeRuns) {
        Optional<EmrCluster> current = launch.launchedIn() == generation
                ? findCluster(launch.clusterId()) : Optional.empty();
        Optional<EmrCluster> found = current.filter(EmrService::bootstrapsInContainer);
        if (storageMade && current.isPresent() && !current.get().isStorageCreated()) {
            // The network and the instance metadata relay its bootstrap had are the cluster's storage, which goes as
            // the cluster ends, though no step of it runs, and now on one that ended meanwhile.
            EmrCluster made = current.get();
            made.setStorageCreated(true);
            clusterStore.put(made.getId(), made);
            releaseStorage(made);
        }
        // The images the core and task nodes' bootstraps left, and the first of them whose actions failed.
        Map<String, String> nodeImages = new LinkedHashMap<>();
        NodeRun failedNode = null;
        boolean nodeStopped = false;
        for (NodeRun run : nodeRuns) {
            if (run.outcome().image() != null) {
                nodeImages.put(run.node().node().id(), run.outcome().image());
            } else if (run.outcome().stopped()) {
                nodeStopped = true;
            } else if (failedNode == null) {
                failedNode = run;
            }
        }
        // A node's bootstrap stopped as the primary node's failed ends the cluster with the primary node's failure.
        if ((outcome.stopped() || nodeStopped && outcome.image() != null) && found.isPresent()) {
            dropImages(outcome.image(), nodeImages.values());
            return;
        }
        bootstrapping.remove(clusterKey(launch.accountId(), launch.clusterId()));
        if (found.isEmpty()) {
            if (current.isPresent() && (outcome.image() != null || !nodeImages.isEmpty())) {
                // The cluster ended meanwhile: the images go as an ended cluster's do.
                if (outcome.image() != null) {
                    current.get().setBootstrapImage(outcome.image());
                }
                recordNodeImages(current.get(), nodeImages);
                store(current.get());
            } else if (current.isEmpty()) {
                dropImages(outcome.image(), nodeImages.values());
            }
            return;
        }
        EmrCluster cluster = found.get();
        // Each node's image is the cluster's, which it runs from, or which goes as the cluster ends.
        recordNodeImages(cluster, nodeImages);
        String master = masterInstanceId(cluster);
        String code = EmrClusterLifecycle.BOOTSTRAP_FAILURE;
        String message;
        List<EmrErrorDetail> errorDetails = List.of();
        if (outcome.image() != null && failedNode != null) {
            // A node failed where the primary node did not: the cluster ends, the primary node's image going with it.
            cluster.setBootstrapImage(outcome.image());
            EndReason reason = nodeFailure(failedNode, bootstrap);
            lifecycle.bootstrapEnded(cluster, null, reason.code(), reason.message(), List.of(), now(),
                    regionOf(cluster));
            store(cluster);
            LOG.infov("The bootstrap actions of EMR cluster {0} failed on node {1}; it is {2}", cluster.getId(),
                    failedNode.node().node().id(), cluster.getState());
            return;
        }
        if (outcome.image() != null) {
            code = null;
            message = null;
            // Asked before the image is the cluster's, while it says only that the release's image made this one.
            cluster.setBootstrapImageRunsYarn(runsYarn(cluster));
            cluster.setBootstrapImageHasFlink(withFlink(cluster));
            cluster.setBootstrapImageHasSqoop(withSqoop(cluster));
            cluster.setBootstrapImageHasZeppelin(withZeppelin(cluster));
            cluster.setBootstrapImageHasOozie(withOozie(cluster));
        } else if (outcome.exitCode() != null) {
            message = BOOTSTRAP_ACTION_FAILED.formatted(master, outcome.failedAction());
            errorDetails = List.of(bootstrapErrorDetail(BOOTSTRAP_FAILURE_PRIMARY_WITH_NON_ZERO_CODE, master,
                    outcome.failedAction(), outcome.exitCode(), bootstrap, message));
        } else if (outcome.failedAction() != null) {
            message = BOOTSTRAP_ACTION_NOT_READ.formatted("master", master, outcome.failedAction(),
                    bootstrap.actions().get(outcome.failedAction() - 1).path(), outcome.failure());
            errorDetails = List.of(bootstrapErrorDetail(BOOTSTRAP_FAILURE_BA_DOWNLOAD_FAILED_PRIMARY, master,
                    outcome.failedAction(), null, bootstrap, message));
        } else {
            code = EmrClusterLifecycle.INTERNAL_ERROR;
            message = BOOTSTRAP_NOT_RUN.formatted(outcome.failure());
        }
        lifecycle.bootstrapEnded(cluster, outcome.image(), code, message, errorDetails, now(), regionOf(cluster));
        store(cluster);
        LOG.infov("The bootstrap actions of EMR cluster {0} ended; it is {1}", cluster.getId(), cluster.getState());
    }

    /**
     * The ErrorDetail of bootstrap action {@code action}, counted from 1, that failed on the primary node
     * {@code master} for {@code code}, with the ErrorData its Management Guide page gives: the primary node, the
     * action, its return code when it ran ({@code returnCode}, null when it did not), its script and the page itself.
     * The model makes ErrorData a list of maps, and no source shows how the keys spread over them: Floci puts them all
     * in one, which a client that reads the first map and one that merges them all read alike. ErrorMessage is
     * "Description of the error with a link to more information in the Amazon EMR documentation", whose text AWS does
     * not give: Floci's is the cluster's reason, {@code message}, and the page.
     */
    private static EmrErrorDetail bootstrapErrorDetail(String code, String master, int action, Integer returnCode,
                                                       BootstrapRunner.Bootstrap bootstrap, String message) {
        String page = ERROR_CODE_PAGE.formatted(code);
        Map<String, String> data = new LinkedHashMap<>();
        data.put("primary-instance-id", master);
        data.put("bootstrap-action", String.valueOf(action));
        if (returnCode != null) {
            data.put("return-code", String.valueOf(returnCode));
        }
        data.put("amazon-s3-path", bootstrap.actions().get(action - 1).path());
        data.put("public-doc", page);
        String sentence = message.endsWith(".") ? message : message + ".";
        return new EmrErrorDetail(code, List.of(data), sentence + " For more information, see " + page);
    }

    /** The EC2 instance id ListInstances gives a cluster's instance {@code index}, counted from 1. */
    static String ec2InstanceId(long index) {
        return "i-" + String.format("%017d", index);
    }

    /** The public DNS name ListInstances gives a cluster's instance {@code index}, counted from 1, in a Region. */
    static String publicDnsName(long index, String region) {
        return AwsEndpoints.ec2PublicDns(publicIpAddress(index), region);
    }

    /**
     * The public address ListInstances gives a cluster's instance {@code index}, counted from 1, the one its public DNS
     * name names: in 203.0.113.0/24, RFC 5737's documentation range, for the first 254, and past them in
     * 100.64.0.0/10, RFC 6598's shared address space, so no instance gets an address someone else holds.
     */
    static String publicIpAddress(long index) {
        if (index <= 254) {
            return "203.0.113." + index;
        }
        long n = index - 255;
        return "100." + (64 + n / (254 * 256)) + "." + (n / 254) % 256 + "." + (n % 254 + 1);
    }

    /**
     * The id ListInstances gives the {@code device}-th EBS volume, counted from 0, of cluster {@code clusterId}'s
     * instance {@code index}: 17 hex digits, as EC2's are, the first 8 from the cluster, so two clusters' volumes
     * differ.
     */
    static String ebsVolumeId(String clusterId, long index, int device) {
        return "vol-" + String.format("%08x%09x", clusterId.hashCode(), index * 100 + device + 1);
    }

    /**
     * The ordinal, counted from 1, of a group's {@code k}-th instance, when EC2InstanceIdsToTerminate has ended its
     * instances {@code terminated} (ascending): the {@code k}-th ordinal that is not one of them, so an instance keeps
     * its ordinal, and with it its id and addresses, while another of its group is ended.
     */
    static long ordinalAt(List<Integer> terminated, long k) {
        long ordinal = k;
        for (int gone : terminated) {
            if (gone > ordinal) {
                break;
            }
            ordinal++;
        }
        return ordinal;
    }

    /**
     * A group's instance ordinals from its {@code k}-th on, in order, as {@link #ordinalAt} gives each: the terminated
     * ones before the {@code k}-th are passed once, and each later one as the walk reaches it, so a page of instances
     * costs its own length and not that times the group's terminations.
     */
    static PrimitiveIterator.OfLong ordinalsFrom(List<Integer> terminated, long k) {
        long first = ordinalAt(terminated, k);
        return new PrimitiveIterator.OfLong() {
            private long next = first;
            // The terminated ordinals passed so far: as many as the first ordinal is past k.
            private int passed = (int) (first - k);

            @Override
            public boolean hasNext() {
                return true;
            }

            @Override
            public long nextLong() {
                long current = next;
                next = current + 1;
                while (passed < terminated.size() && terminated.get(passed) == next) {
                    next++;
                    passed++;
                }
                return current;
            }
        };
    }

    /**
     * The private IPv4 address of the instance {@code ordinal}, counted from 1, of a cluster's instance group numbered
     * {@code group}: an instance keeps it while its cluster's other groups resize, as an EC2 instance does.
     */
    static String privateIpAddress(int group, long ordinal) {
        return "10." + group + "." + (ordinal - 1) / 254 + "." + ((ordinal - 1) % 254 + 1);
    }

    /**
     * A cluster's instance group's number in its instances' addresses: 0 for the primary node's group, the first MASTER
     * group, and from 1 for the others in the order the cluster has them, which only adds to the end.
     */
    static int groupNumber(List<EmrInstanceGroup> groups, EmrInstanceGroup group) {
        return numberAmong(groups, group, EmrService::isMasterGroup);
    }

    /** A cluster's instance fleet's number in its instances' addresses, as {@link #groupNumber} gives a group's. */
    static int fleetNumber(List<EmrInstanceFleet> fleets, EmrInstanceFleet fleet) {
        return numberAmong(fleets, fleet, EmrService::isMasterFleet);
    }

    private static <T> int numberAmong(List<T> all, T one, Predicate<T> isMaster) {
        T primary = all.stream().filter(isMaster).findFirst().orElse(null);
        if (one == primary) {
            return 0;
        }
        int number = 1;
        for (T other : all) {
            if (other == one) {
                return number;
            }
            if (other != primary) {
                number++;
            }
        }
        throw new IllegalArgumentException("The instance group or fleet is not one of the cluster's");
    }

    /**
     * The EC2 instance that a cluster's instance {@code ordinal}, counted from 1, of its group or fleet numbered
     * {@code group} is, as ListInstances gives it and its instance metadata answers: its id, the cluster's account as
     * its owner, its instance type, private address and name, public name, the cluster's availability zone, and the
     * cluster's EC2 instance profile ({@code JobFlowRole}).
     */
    Instance nodeInstance(EmrCluster cluster, String accountId, int group, long ordinal) {
        List<EmrHandler.ListedInstances> listed = EmrHandler.listedInstances(cluster, false);
        long index = ordinal;
        String instanceType = null;
        String imageId = cluster.getCustomAmiId();
        for (EmrHandler.ListedInstances set : listed) {
            if (set.number() == group) {
                index = firstIndex(listed, set) + ordinal - 1;
                instanceType = set.instanceType();
                // A group's own CustomAmiId is the one its instances run, over the cluster's.
                for (EmrInstanceGroup instanceGroup : cluster.getInstanceGroups()) {
                    if (set.groupId() != null && set.groupId().equals(instanceGroup.getId())
                            && instanceGroup.getCustomAmiId() != null) {
                        imageId = instanceGroup.getCustomAmiId();
                    }
                }
                break;
            }
        }
        Instance instance = new Instance();
        instance.setInstanceId(ec2InstanceId(index));
        instance.setLaunchTime(cluster.getCreationDateTime());
        instance.setOwnerId(accountId);
        instance.setInstanceType(instanceType);
        instance.setImageId(imageId);
        String address = privateIpAddress(group, ordinal);
        instance.setPrivateIpAddress(address);
        instance.setPrivateDnsName(AwsRegions.ec2PrivateIpDnsName(address, cluster.getRegion()));
        instance.setPublicDnsName(publicDnsName(index, cluster.getRegion()));
        instance.setPublicIpAddress(publicIpAddress(index));
        instance.setPlacement(new Placement(availabilityZone(cluster)));
        instance.setRegion(cluster.getRegion());
        instance.setState(InstanceState.running());
        String profile = cluster.getJobFlowRole();
        if (profile != null && !profile.isBlank()) {
            instance.setIamInstanceProfileArn(AwsArnUtils.looksLikeArn(profile) ? profile
                    : AwsArnUtils.Arn.global(regionResolver.partitionForRegion(cluster.getRegion()), "iam", accountId,
                            "instance-profile/" + profile).toString());
            // As IAM shapes a profile's id, which the metadata reports where IAM holds no such profile.
            instance.setIamInstanceProfileId("AIPA" + instance.getInstanceId().substring(2));
        }
        // Its metadata refuses a read without a token, IMDSv1's, where the cluster allows only IMDSv2.
        if (imdsV2Only(cluster)) {
            LaunchTemplateData.MetadataOptions options = LaunchTemplateData.MetadataOptions.launchDefaults();
            options.setHttpTokens("required");
            instance.setMetadataOptions(options);
        }
        return instance;
    }

    // The EC2 instance a cluster's node, named as ClusterStorage.identify has it, is as the cluster stands now; null
    // for a cluster that is gone.
    private Instance nodeIdentity(String clusterId, String accountId, String region, String node) {
        int dash = node.indexOf('-');
        int group = Integer.parseInt(node.substring(0, dash));
        long ordinal = Long.parseLong(node.substring(dash + 1));
        return RequestScopes.callAs(accountId, region, () -> call(() -> clusterStore.get(clusterId)
                .map(cluster -> nodeInstance(cluster, accountId, group, ordinal)).orElse(null)));
    }

    /**
     * The availability zone a cluster's instances are in: the one DescribeCluster's {@code Ec2InstanceAttributes}
     * gives, else its Region's first.
     */
    static String availabilityZone(EmrCluster cluster) {
        String recorded = null;
        if (cluster.getEc2Attributes() != null) {
            try {
                recorded = JsonNodes.asText(SNAPSHOT_MAPPER.readTree(cluster.getEc2Attributes()).path("Ec2AvailabilityZone"), null);
            } catch (JacksonException ignored) {
                // RunJobFlow stored them as an object; one an earlier Floci stored without a zone gets the Region's.
            }
        }
        return recorded != null && !recorded.isBlank() ? recorded : AvailabilityZones.first(cluster.getRegion());
    }

    // The primary instance's: the first of the MASTER group or fleet, which ListInstances numbers before the others.
    static String masterInstanceId(EmrCluster cluster) {
        return ec2InstanceId(1);
    }

    // The primary instance's private DNS name, as ListInstances gives it, which names the cluster's HDFS: the same
    // while the other groups resize, so an hdfs:// path naming it keeps leading there.
    static String masterPrivateDnsName(EmrCluster cluster) {
        return AwsRegions.ec2PrivateIpDnsName(privateIpAddress(0, 1), cluster.getRegion());
    }

    static boolean isMasterGroup(EmrInstanceGroup group) {
        return "MASTER".equals(group.getInstanceGroupType());
    }

    static boolean isMasterFleet(EmrInstanceFleet fleet) {
        return "MASTER".equals(fleet.getInstanceFleetType());
    }

    /** What a step's thread asks the service while its driver goes: a step has no timeout to report. */
    private final class StepProgress implements SparkJobRunner.Progress {

        private final StepLaunch launch;
        // Whether the step's driver has started, so it may have left an application's logs on the cluster's nodes.
        private volatile boolean driverStarted;

        StepProgress(StepLaunch launch) {
            this.launch = launch;
        }

        @Override
        public void started() {
            // The step has been RUNNING since it started; the driver's start changes nothing a caller sees.
            driverStarted = true;
        }

        @Override
        public void timedOut() {
            // A step runs until its driver ends.
        }

        @Override
        public boolean cancelled() {
            return teardowns.get() != launch.teardownsBefore()
                    || !RequestScopes.callAs(launch.accountId(), launch.region(),
                            () -> mayGoOn(launch, driverStarted));
        }
    }

    /** Stores a cluster a call changed, once every change that falls due by now is made. */
    private void store(EmrCluster cluster) {
        advance(cluster);
        releaseEnded(cluster);
        clusterStore.put(cluster.getId(), cluster);
        wakeForNextChange(cluster);
    }

    /**
     * Makes every change of the cluster that falls due by now, and whether there was one. What its groups' automatic
     * scaling policies attached goes once it has ended.
     */
    private boolean advance(EmrCluster cluster) {
        boolean endedBefore = EmrClusterLifecycle.isTerminated(cluster.getState());
        boolean changed = lifecycle.advance(cluster, now(), regionOf(cluster));
        if (!endedBefore && EmrClusterLifecycle.isTerminated(cluster.getState())) {
            queueScalingChecks(cluster);
        }
        return changed;
    }

    private void wakeForNextChange(EmrCluster cluster) {
        String accountId = regionResolver.getAccountId();
        Instant due = lifecycle.nextChange(cluster, regionOf(cluster));
        if (samplesOnClusterWork(cluster)) {
            // Its next change, the end of its idle timeout, waits for a look at its work then.
            Instant looking = looksDue.get(accountId + "/" + cluster.getId());
            if (looking == null || due != null && due.isBefore(looking)) {
                lookAt(accountId, cluster.getId(), regionOf(cluster), looking == null ? now() : due);
            }
        } else if (due != null) {
            wakeAt(accountId, cluster, due);
        }
    }

    // Whether what keeps the cluster busy on its primary node counts now: it waits, in the docker runner mode, with an
    // AutoTerminationPolicy its release has.
    private boolean samplesOnClusterWork(EmrCluster cluster) {
        return clusterStorage != null && EmrClusterLifecycle.WAITING.equals(cluster.getState())
                && EmrClusterLifecycle.endsWhenIdle(cluster, regionOf(cluster));
    }

    // Looks at the cluster's work at {@code due}, in place of any look due later.
    private void lookAt(String accountId, String clusterId, String region, Instant due) {
        looksDue.put(accountId + "/" + clusterId, due);
        long generationThen = generation;
        wakeups.at(due, () -> wakeups.probe(() -> {
            sampleOnClusterWork(accountId, clusterId, region, due, generationThen);
            wakeups.deliver(eventPublisher::publishQueued);
        }));
    }

    /**
     * Looks at what keeps a waiting cluster busy on its primary node, the look due at {@code due}, as of when it is
     * taken: work found keeps it busy until the next look, a minute after this one ends; found idle, it ends where its
     * idle timeout has ended by then, else is looked at again a minute on, or at the timeout's end where that is
     * sooner. Its idle timeout ends it only once a look has found it idle (see {@link #idleFoundAt}). The node is asked
     * without holding the service, as Docker can take seconds to answer; where it cannot tell, the look is taken again
     * a minute on.
     */
    private void sampleOnClusterWork(String accountId, String clusterId, String region, Instant due,
                                     long generationThen) {
        String key = accountId + "/" + clusterId;
        try {
            RequestScopes.runAs(accountId, region, () -> {
                Look look;
                synchronized (this) {
                    look = lookDue(clusterId, key, due, generationThen);
                }
                if (look == null) {
                    return;
                }
                Instant lookedAt = clock.instant();
                ClusterStorage.OnClusterWork work = clusterStorage.onClusterWork(clusterId);
                // The first look counts the minute before it was due.
                Instant lookedBefore = look.lookedBefore() != null ? look.lookedBefore()
                        : due.minus(EmrClusterLifecycle.ON_CLUSTER_SAMPLE);
                boolean busy = EmrClusterLifecycle.busyOnCluster(look.releaseLabel(), work, interfacesUsed.get(key),
                        lookedBefore, lookedAt);
                synchronized (this) {
                    looked(accountId, clusterId, key, generationThen, due, lookedAt, busy);
                }
            });
        } catch (RuntimeException e) {
            LOG.warnv(e, "EMR could not look at the work on cluster {0}", clusterId);
            synchronized (this) {
                if (generation == generationThen && due.equals(looksDue.get(key))) {
                    unansweredLooks.add(key);
                    lookAt(accountId, clusterId, region, clock.instant().plus(EmrClusterLifecycle.ON_CLUSTER_SAMPLE));
                }
            }
        }
    }

    // A look due at a cluster: its release, and when it was last looked at, null where it has not been.
    private record Look(String releaseLabel, Instant lookedBefore) {
    }

    // The look due at a cluster, as stored, not brought up to date, since its idle timeout's end waits for this look;
    // null where a later look replaced it, or where the cluster no longer waits with a policy, which then has it
    // brought up to date.
    private Look lookDue(String clusterId, String key, Instant due, long generationThen) {
        if (generation != generationThen || !due.equals(looksDue.get(key))) {
            return null;
        }
        EmrCluster cluster = clusterStore.get(clusterId).orElse(null);
        if (cluster != null && samplesOnClusterWork(cluster)) {
            return new Look(cluster.getReleaseLabel() == null ? "" : cluster.getReleaseLabel(), lastLooks.get(key));
        }
        looksDue.remove(key);
        findCluster(clusterId);
        return null;
    }

    // What a look found, unless a later look replaced it, or the cluster has stopped waiting with a policy since.
    private void looked(String accountId, String clusterId, String key, long generationThen, Instant due,
                        Instant lookedAt, boolean busy) {
        if (generation != generationThen || !due.equals(looksDue.get(key))) {
            return;
        }
        EmrCluster stored = clusterStore.get(clusterId).orElse(null);
        if (stored == null || !samplesOnClusterWork(stored)) {
            looksDue.remove(key);
            findCluster(clusterId);
            return;
        }
        lastLooks.put(key, lookedAt);
        unansweredLooks.remove(key);
        // A minute after the look ends, however long Docker took to answer, so what it found is never already past.
        Instant next = now().plus(EmrClusterLifecycle.ON_CLUSTER_SAMPLE);
        if (busy) {
            lookAt(accountId, clusterId, regionOf(stored), next);
            keepWork(stored, ON_CLUSTER_WORK, next);
            return;
        }
        idleLooks.put(key, lookedAt);
        Instant ends = lifecycle.nextChange(stored, regionOf(stored));
        lookAt(accountId, clusterId, regionOf(stored),
                ends != null && ends.isAfter(lookedAt) && ends.isBefore(next) ? ends : next);
        findCluster(clusterId);
    }

    /**
     * When a look last found the cluster idle, where its idle timeout ends it only once a look at or after the end has
     * ({@link EmrClusterLifecycle.OtherWork#foundIdleAt}): a waiting cluster whose work on its primary node is looked
     * at; {@link Instant#MIN} where none has yet, as after a restart; null for any other.
     */
    private Instant idleFoundAt(EmrCluster cluster) {
        if (!samplesOnClusterWork(cluster)) {
            return null;
        }
        return idleLooks.getOrDefault(regionResolver.getAccountId() + "/" + cluster.getId(), Instant.MIN);
    }

    /**
     * Someone used one of the cluster's on-cluster application UIs just now, which keeps it busy for its
     * AutoTerminationPolicy until the next look at its work. Said without holding the service, on every request.
     */
    public void interfaceUsed(String accountId, String clusterId) {
        interfacesUsed.put(accountId + "/" + clusterId, clock.instant());
    }

    /**
     * A cluster EMR reports CloudWatch metrics of ({@link EmrMetricsPublisher}): the account and Region that hold it,
     * the cluster as brought up to date, whether Floci has work of it in hand, a step running, or a notebook execution
     * or a session that has not ended ({@code working}), whether it is in use for its AutoTerminationPolicy, that or
     * what the last look at its primary node found ({@code inUse}), null where that look counts and its node has not
     * answered one yet or did not answer the last, the notebook executions running on it, and whether its
     * ManagedScalingPolicy enables managed scaling ({@code managedScaling}), which then has its capacity and usage
     * metrics each minute.
     */
    record MetricTarget(String accountId, String region, EmrCluster cluster, boolean working, Boolean inUse,
                        int notebookExecutions, boolean managedScaling) {
    }

    /**
     * The clusters, of every account, EMR reports CloudWatch metrics of, each brought up to date: those running or
     * waiting, or where not {@code all} only those of them with one-minute metrics, those whose AutoTerminationPolicy
     * ends them once idle and those whose ManagedScalingPolicy enables managed scaling. "Amazon EMR pulls metrics from a
     * cluster", which one starting, bootstrapping or ending is not up to answer.
     */
    List<MetricTarget> metricTargets(boolean all) {
        List<AccountAwareStorageBackend.AccountEntry<EmrCluster>> stored = call(() -> clusterStore
                .scanAllAccountEntries(k -> true));
        List<MetricTarget> targets = new ArrayList<>();
        for (AccountAwareStorageBackend.AccountEntry<EmrCluster> entry : stored) {
            String accountId = entry.accountId();
            String region = regionOf(entry.value());
            if (EmrClusterLifecycle.isTerminated(entry.value().getState()) || !all
                    && entry.value().getAutoTerminationPolicy() == null
                    && entry.value().getManagedScalingPolicy() == null) {
                continue;
            }
            RequestScopes.callAs(accountId, region, () -> call(() -> findCluster(entry.key())
                    .filter(cluster -> EmrClusterLifecycle.RUNNING.equals(cluster.getState())
                            || EmrClusterLifecycle.WAITING.equals(cluster.getState()))
                    .filter(cluster -> all || EmrClusterLifecycle.endsWhenIdle(cluster, region)
                            || scalesManaged(cluster, region))
                    .map(cluster -> metricTarget(accountId, region, cluster))))
                    .ifPresent(targets::add);
        }
        return targets;
    }

    // The cluster, as a target, with the work Floci has of it in hand: what besides its steps has not ended, by id, and
    // whether that is only what was last found keeping it busy on its primary node, which a look at the node tells
    // again. With none, whether it is idle is not known where the looks count and none has been answered since the
    // last that was not, as its idle timeout then waits for one.
    private MetricTarget metricTarget(String accountId, String region, EmrCluster cluster) {
        Set<String> work = workInHand(cluster);
        boolean steps = EmrClusterLifecycle.RUNNING.equals(cluster.getState());
        boolean working = working(cluster, work);
        int notebookExecutions = (int) work.stream()
                .filter(id -> id.startsWith(EmrNotebookExecutionService.ID_PREFIX)).count();
        String key = accountId + "/" + cluster.getId();
        Boolean inUse = steps || !work.isEmpty() ? Boolean.TRUE
                : samplesOnClusterWork(cluster) && (!lastLooks.containsKey(key) || unansweredLooks.contains(key))
                ? null : Boolean.FALSE;
        return new MetricTarget(accountId, region, snapshotOf(cluster), working, inUse, notebookExecutions,
                scalesManaged(cluster, region));
    }

    // The work Floci has of the cluster in hand besides its steps, by id: what runs until it says it is done, and what
    // runs until a time after now.
    private Set<String> workInHand(EmrCluster cluster) {
        Instant now = now();
        Set<String> work = new HashSet<>(cluster.getWorkRunning());
        cluster.getWorkUntil().forEach((id, until) -> {
            if (until.isAfter(now)) {
                work.add(id);
            }
        });
        return work;
    }

    // Whether Floci has work of the cluster in hand: a step running, or of its work besides its steps, any but what was
    // last found keeping it busy on its primary node, which a look at the node tells again.
    private static boolean working(EmrCluster cluster, Set<String> work) {
        return EmrClusterLifecycle.RUNNING.equals(cluster.getState())
                || work.stream().anyMatch(id -> !ON_CLUSTER_WORK.equals(id));
    }

    /**
     * A cluster managed scaling looks at ({@link EmrManagedScaler}): the account and Region that hold it, its id, and
     * whether its nodes run YARN, which is then asked what it has of the cluster.
     */
    record ScalingTarget(String accountId, String region, String clusterId, boolean yarnNodes) {
    }

    /**
     * The clusters managed scaling resizes, of every account, each brought up to date: those running or waiting with a
     * ManagedScalingPolicy their release has in their Region. "Amazon EMR managed scaling only works with YARN
     * applications", so not one with Trino alone, which runs no YARN.
     */
    List<ScalingTarget> scalingTargets() {
        List<AccountAwareStorageBackend.AccountEntry<EmrCluster>> stored = call(() -> clusterStore
                .scanAllAccountEntries(k -> true));
        List<ScalingTarget> targets = new ArrayList<>();
        for (AccountAwareStorageBackend.AccountEntry<EmrCluster> entry : stored) {
            String accountId = entry.accountId();
            String region = regionOf(entry.value());
            if (EmrClusterLifecycle.isTerminated(entry.value().getState())
                    || entry.value().getManagedScalingPolicy() == null) {
                continue;
            }
            RequestScopes.callAs(accountId, region, () -> call(() -> findCluster(entry.key())
                    .filter(cluster -> scalesManaged(cluster, region))
                    .map(cluster -> new ScalingTarget(accountId, region, cluster.getId(), yarnNodes(cluster)))))
                    .ifPresent(targets::add);
        }
        return targets;
    }

    // Whether managed scaling resizes the cluster, in that Region, now: it runs or waits, with a ManagedScalingPolicy
    // its release has there, and YARN.
    private static boolean scalesManaged(EmrCluster cluster, String region) {
        return runsOrWaits(cluster) && cluster.getManagedScalingPolicy() != null
                && EmrClusterLifecycle.scalesManaged(cluster.getReleaseLabel(), region)
                && !EmrSparkSteps.trinoAlone(cluster.getReleaseLabel(), cluster.getApplications(), SNAPSHOT_MAPPER);
    }

    /**
     * What YARN has of the target's cluster and asks of it, on its primary node, asked without holding the service, as
     * Docker can take seconds to answer: null where its nodes run no YARN, or its node is not up. Throws where the node
     * does not answer.
     */
    ClusterStorage.YarnDemand yarnDemand(ScalingTarget target) {
        if (clusterStorage == null || !target.yarnNodes()) {
            return null;
        }
        return RequestScopes.callAs(target.accountId(), target.region(),
                () -> clusterStorage.yarnDemand(target.clusterId()));
    }

    /**
     * Resizes the target's cluster as managed scaling would for its load ({@link EmrManagedScaling}), within its
     * policy's limits, an instance type's vCPUs being {@code vcpus}' count of them: the load is Floci's work of it in
     * hand, and where its nodes run YARN, what YARN has of it and asks of it ({@code yarn}). Nothing where it no longer
     * runs or waits with such a policy, or where its nodes run YARN and its node did not say. A resize reaches its
     * nodes as one by ModifyInstanceGroups or ModifyInstanceFleet does, and a task group of Spot Instances it creates
     * is added as by AddInstanceGroups.
     */
    void scaleManaged(ScalingTarget target, ClusterStorage.YarnDemand yarn, Function<String, Optional<Integer>> vcpus) {
        RequestScopes.runAs(target.accountId(), target.region(), () -> run(() -> {
            EmrCluster cluster = findCluster(target.clusterId()).orElse(null);
            if (cluster == null || !scalesManaged(cluster, target.region())) {
                return;
            }
            boolean yarnNodes = yarnNodes(cluster);
            if (yarnNodes && yarn == null) {
                return;
            }
            boolean working = working(cluster, workInHand(cluster));
            EmrManagedScaling.Demand demand = EmrManagedScaling.Demand.of(working, yarnNodes ? yarn : null,
                    yarnNodes ? nodesStarting(cluster, yarn) : 0);
            if (EmrManagedScaling.resize(cluster, EmrManagedScaling.Limits.of(cluster.getManagedScalingPolicy()),
                    demand, vcpus, coreFloor(cluster), group -> addGroup(cluster, group))) {
                clusterStore.put(cluster.getId(), cluster);
                resizeNodes(cluster);
            }
        }));
    }

    // Whether the cluster's nodes run YARN: it runs it (see runsYarn), and a step has started its nodes.
    private boolean yarnNodes(EmrCluster cluster) {
        return runsYarn(cluster) && cluster.isStorageCreated();
    }

    // The NodeManagers the cluster asks for that YARN does not have active yet: one on each of its core and task nodes,
    // those past yarn-max-worker-nodes, which never start, among them, so the containers waiting for them do not ask
    // for more each minute, and one on its primary node where that works too, the core nodes it runs being the first
    // of those it asks for (workerNodes).
    private int nodesStarting(EmrCluster cluster, ClusterStorage.YarnDemand yarn) {
        boolean primary = primaryWorks(cluster, Math.min(askedNodes(cluster, true), maxWorkerNodes));
        long asked = askedNodes(cluster, false) + (primary ? 1 : 0);
        return (int) Math.min(Integer.MAX_VALUE, Math.max(0, asked - yarn.activeNodes()));
    }

    /**
     * What the target's primary node says of itself for its CloudWatch metrics, for the window from {@code from} to
     * {@code to}, its MapReduce jobs' counters only where {@code jobCounters}, asked without holding the service, as
     * Docker can take seconds to answer: {@link ClusterStorage.OnClusterMetrics#NONE} where Floci runs no node of it,
     * and null where its node is not up. Throws where the node does not answer.
     */
    ClusterStorage.OnClusterMetrics onClusterMetrics(MetricTarget target, Instant from, Instant to,
                                                     boolean jobCounters) {
        if (clusterStorage == null) {
            return ClusterStorage.OnClusterMetrics.NONE;
        }
        return RequestScopes.callAs(target.accountId(), target.region(),
                () -> clusterStorage.onClusterMetrics(target.cluster().getId(), from, to, jobCounters));
    }

    /**
     * The nodes running the target's NodeManagers, asked without holding the service, as Docker takes a second or two
     * to sample them: null where Floci runs none of them, or could not read what they use.
     */
    YarnNodes yarnNodes(MetricTarget target) {
        if (clusterStorage == null) {
            return null;
        }
        return RequestScopes.callAs(target.accountId(), target.region(), () -> {
            ClusterStorage.Yarn yarn = yarnOf(target.cluster());
            ClusterStorage.NodesInUse inUse = clusterStorage.nodesInUse(target.cluster().getId(),
                    yarn.primaryWorks());
            return inUse == null ? null : new YarnNodes(yarn.memoryMb(), yarn.vcores(), inUse);
        });
    }

    /**
     * The nodes running a cluster's NodeManagers: the memory, in MB, and the virtual cores Floci gives each, those its
     * NodeManager offers YARN's containers, and what they use of the machine they share.
     */
    record YarnNodes(int memoryMb, int vcores, ClusterStorage.NodesInUse inUse) {
    }

    /**
     * Brings the cluster up to date at {@code due}, as {@code accountId} in its Region, unless an
     * earlier wakeup will: that one sets the next. Its events go out by {@link Wakeups#deliver}.
     */
    private void wakeAt(String accountId, EmrCluster cluster, Instant due) {
        String key = accountId + "/" + cluster.getId();
        Instant set = wakeupsDue.get(key);
        if (set != null && !set.isAfter(due)) {
            return;
        }
        wakeupsDue.put(key, due);
        String id = cluster.getId();
        String region = regionOf(cluster);
        wakeups.at(due, () -> {
            wakeupsDue.remove(key, due);
            try {
                RequestScopes.runAs(accountId, region, () -> {
                    synchronized (this) {
                        findCluster(id);
                    }
                });
            } catch (RuntimeException e) {
                LOG.warnv(e, "EMR could not bring cluster {0} up to date", id);
            }
            wakeups.deliver(eventPublisher::publishQueued);
            deliverQueuedScaling();
        });
    }

    private String regionOf(EmrCluster cluster) {
        return cluster.getRegion() != null ? cluster.getRegion() : regionResolver.getRegion();
    }

    // Settles a restarted cluster's sessions on the timer's thread, in its own account, as its wakeup brings it up to
    // date.
    private void settleSessionsAt(String accountId, String clusterId, String region) {
        wakeups.at(clock.instant(), () -> {
            try {
                RequestScopes.runAs(accountId, region,
                        () -> run(() -> clusterStore.get(clusterId).ifPresent(this::settledSessions)));
            } catch (RuntimeException e) {
                LOG.warnv(e, "EMR could not settle the sessions of cluster {0}", clusterId);
            }
        });
    }

    // Whether {@code resize} is the last one asked of the cluster whose nodes are still to follow it.
    private boolean lastResize(String accountId, String clusterId, long resize) {
        return Long.valueOf(resize).equals(lastResizes.get(clusterKey(accountId, clusterId)));
    }

    // Takes up at {@code due} a resize a restart left unfinished, or one whose nodes could not follow it, as a resize
    // asked then would be, where the cluster still resizes; one that cannot be taken up is tried again.
    private void resumeResizeAt(String accountId, String clusterId, String region, Instant due) {
        wakeups.at(due, () -> {
            try {
                RequestScopes.runAs(accountId, region, () -> {
                    synchronized (this) {
                        clusterStore.get(clusterId).filter(EmrClusterLifecycle::resizes).ifPresent(this::resizeNodes);
                    }
                });
            } catch (RuntimeException e) {
                LOG.warnv(e, "EMR could not take up the resize of cluster {0}, which it tries again", clusterId);
                resumeResizeAt(accountId, clusterId, region, clock.instant().plus(RESIZE_RETRY));
            }
            wakeups.deliver(eventPublisher::publishQueued);
        });
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MILLIS);
    }

    /** {@code length} random upper-case letters and digits, as EMR's resource ids carry after their prefix. */
    static String randomId(int length) {
        StringBuilder sb = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            sb.append(UPPER_ALNUM.charAt(RANDOM.nextInt(UPPER_ALNUM.length())));
        }
        return sb.toString();
    }
}
