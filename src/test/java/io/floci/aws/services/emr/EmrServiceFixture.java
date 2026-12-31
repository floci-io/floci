package io.floci.aws.services.emr;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.emr.model.EmrCluster;
import io.floci.aws.services.emr.model.EmrInstanceGroup;
import io.floci.aws.services.emr.model.EmrNotebookExecution;
import io.floci.aws.services.emr.model.EmrStep;
import io.floci.aws.services.emrserverless.SessionServers;
import io.floci.aws.services.emrserverless.SparkJobRunner;
import io.floci.aws.services.eventbridge.EventBridgeService;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.SessionCreds;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.ManualClock;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * An {@link EmrService} on in-memory storage, with a clock the test moves and wakeups the test runs,
 * recording the {@code aws.emr} events it publishes. Each event is handed to {@link #target} as it is
 * published, as EventBridge's first delivery is, and checked to be published once the service is let go,
 * and, for a wakeup's, after it, as the timer's own thread never sends them. In the {@code docker} runner
 * mode a step's thread, and a bootstrap's, is one the test runs, with {@link #runStepThread}.
 */
final class EmrServiceFixture {

    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");

    static final String REGION = "us-east-1";
    static final String ACCOUNT = "000000000000";
    // The applications a notebook execution needs on its cluster.
    static final String NOTEBOOK_APPS = "[{\"Name\":\"Hadoop\"},{\"Name\":\"Spark\"},{\"Name\":\"Livy\"},"
            + "{\"Name\":\"JupyterEnterpriseGateway\"}]";

    /** A rule's target, given each event as it is published. */
    @FunctionalInterface
    interface Target {
        void deliver(JsonNode event) throws Exception;
    }

    private record Wakeup(Instant due, Runnable task) {}

    /**
     * A cluster's storage as what the service asked of it, each removal refused while {@link #refuse} is set, and
     * {@link #whileCreating} run as each is made.
     */
    static final class RecordingStorage implements ClusterStorage {
        // The address each cluster's HDFS answers at.
        static final String HDFS_ADDRESS = "172.18.0.5";
        // The Docker network of a cluster's own each cluster's HDFS is on.
        static final String HDFS_NETWORK = "floci-aws-emr-hdfs";
        final List<String> created = new ArrayList<>();
        // Each HDFS started: its cluster, primary node's host name, image and Docker network.
        final List<List<String>> hdfs = new ArrayList<>();
        // Each HDFS's metastore service asked for.
        final List<HiveMetastore> metastores = new ArrayList<>();
        // Each HDFS's YARN asked for.
        final List<Yarn> yarns = new ArrayList<>();
        // Each cluster and S3 folder its YARN applications' logs were put in.
        final List<List<String>> containerLogs = new ArrayList<>();
        // Floci's address on a cluster's network, which a node running YARN gives its executors.
        static final String FLOCI_ON_NETWORK = "http://floci:4566";
        // The container of the primary node of a cluster that runs the servers of its applications.
        static final String PRIMARY_NODE = "floci-emr-primary";
        // Whether a cluster's primary node has a network of its own, as with a docker-network that is not shared.
        boolean ownNetwork;
        RuntimeException hdfsFailure;
        // Runs as each HDFS starts, with what tells it the step is past starting.
        Consumer<BooleanSupplier> whileStartingHdfs = stopped -> { };
        final List<String> removed = new ArrayList<>();
        final List<Set<String>> kept = new ArrayList<>();
        // Each session of a cluster's instance profile's role asked for: its cluster, role and account.
        final List<List<String>> instanceSessions = new ArrayList<>();
        static final SessionCreds INSTANCE_SESSION = new SessionCreds("ASIAINSTANCE", "secret", "token");
        // Each resize asked for: its cluster and the nodes it wants.
        final List<ClusterStorage.Yarn> resizes = new ArrayList<>();
        // Run while a resize waits for the nodes it no longer wants to go.
        Runnable whileNodesLeave = () -> { };
        // How many resizes from now on fail to bring the nodes to their sizes, as when Docker refuses.
        int resizesRefused;
        // Each cluster whose Trino workers a resize brought to its nodes.
        final List<String> trinoResizes = new ArrayList<>();
        boolean refuse;
        Runnable whileCreating = () -> { };
        // Whether a cluster's network has an instance metadata relay, as where its steps have a network of Floci's.
        boolean metadata;
        // What a relay's start throws, if anything.
        RuntimeException metadataFailure;
        // Each relay started: its cluster and image; each instance given an address, by id; each address released.
        final List<List<String>> relays = new ArrayList<>();
        final List<Instance> given = new CopyOnWriteArrayList<>();
        final List<String> released = new CopyOnWriteArrayList<>();
        // Where each port of a primary node's web interfaces is reached, once the node is ready.
        final Map<Integer, ContainerLifecycleManager.EndpointInfo> webInterfaces = new HashMap<>();
        // The clusters whose history is kept; where each port of a kept history's container is reached, once it
        // answers; what was asked of the histories, in order; and the clusters each sweep kept.
        final Set<String> historiesKept = new HashSet<>();
        final Map<Integer, ContainerLifecycleManager.EndpointInfo> historyInterfaces = new HashMap<>();
        final List<String> historyEvents = new ArrayList<>();
        final List<Set<String>> historySweeps = new ArrayList<>();
        // Whether copying a cluster's event logs into its kept history fails.
        boolean keepFails;
        // How each cluster's nodes are known as EC2 instances.
        final Map<String, Function<String, Instance>> identities = new HashMap<>();

        @Override
        public boolean metadataServed(String dockerNetwork) {
            return metadata;
        }

        @Override
        public String metadataNetwork(String clusterId, String accountId, String region, String relayImage,
                                      String dockerNetwork) {
            if (!metadata) {
                return null;
            }
            relays.add(List.of(clusterId, relayImage));
            if (metadataFailure != null) {
                throw metadataFailure;
            }
            return HDFS_NETWORK;
        }

        @Override
        public synchronized String metadataAddress(String clusterId, Instance instance) {
            given.add(instance);
            return "169.254.0." + given.size();
        }

        @Override
        public void releaseMetadataAddress(String address) {
            released.add(address);
        }

        @Override
        public void identify(String clusterId, Function<String, Instance> nodes) {
            identities.put(clusterId, nodes);
        }

        @Override
        public SparkJobRunner.Storage volumes(String clusterId) {
            return new SparkJobRunner.Storage(clusterId + "-home", clusterId + "-mnt");
        }

        // What each cluster's primary node has keeping it busy, and each cluster whose node was asked, in order, by
        // the service, which asks without holding itself; what asking throws, if anything; and what runs while the
        // node is next asked, once.
        final Map<String, OnClusterWork> onClusterWork = new HashMap<>();
        final List<String> workAsked = new ArrayList<>();
        Object service;
        RuntimeException workFailure;
        Runnable whileAsked = () -> { };

        @Override
        public OnClusterWork onClusterWork(String clusterId) {
            assertFalse(service != null && Thread.holdsLock(service), "asked while EmrService was held");
            workAsked.add(clusterId);
            Runnable asked = whileAsked;
            whileAsked = () -> { };
            asked.run();
            if (workFailure != null) {
                throw workFailure;
            }
            return onClusterWork.getOrDefault(clusterId, OnClusterWork.NONE);
        }

        // What YARN has of each cluster on its primary node, null where the node says nothing, each cluster whose node
        // was asked, in order, by the service, which asks without holding itself, and what asking a cluster's throws.
        final Map<String, YarnDemand> yarnDemand = new HashMap<>();
        final List<String> yarnAsked = new ArrayList<>();
        final Map<String, RuntimeException> yarnFailures = new HashMap<>();

        @Override
        public YarnDemand yarnDemand(String clusterId) {
            assertFalse(service != null && Thread.holdsLock(service), "asked while EmrService was held");
            yarnAsked.add(clusterId);
            if (yarnFailures.containsKey(clusterId)) {
                throw yarnFailures.get(clusterId);
            }
            return yarnDemand.get(clusterId);
        }

        // What each cluster's primary node says for its CloudWatch metrics, null where it says nothing, and each
        // window it was asked for, as "<cluster id> <from> <to> <whether job counters too>".
        final Map<String, OnClusterMetrics> onClusterMetrics = new HashMap<>();
        final List<String> metricsAsked = new ArrayList<>();

        @Override
        public OnClusterMetrics onClusterMetrics(String clusterId, Instant from, Instant to, boolean jobCounters) {
            assertFalse(service != null && Thread.holdsLock(service), "asked while EmrService was held");
            metricsAsked.add(clusterId + " " + from + " " + to + " " + jobCounters);
            return onClusterMetrics.get(clusterId);
        }

        @Override
        public void create(String clusterId, String accountId, String region) {
            created.add(clusterId);
            whileCreating.run();
        }

        @Override
        public boolean ownNetwork(String dockerNetwork) {
            return ownNetwork;
        }

        @Override
        public Optional<ContainerLifecycleManager.EndpointInfo> webInterface(String clusterId, int port) {
            return Optional.ofNullable(webInterfaces.get(port));
        }

        @Override
        public boolean keepHistory(String clusterId) {
            if (keepFails) {
                historyEvents.add("could not keep " + clusterId);
                return false;
            }
            historyEvents.add("kept " + clusterId + (removed.contains(clusterId) ? " after its removal" : ""));
            historiesKept.add(clusterId);
            return true;
        }

        @Override
        public boolean historyKept(String clusterId) {
            return historiesKept.contains(clusterId);
        }

        @Override
        public Optional<ContainerLifecycleManager.EndpointInfo> historyInterface(String clusterId, String accountId,
                String region, Supplier<String> image, Consumer<String> released, String primaryHost, Yarn yarn,
                int port) {
            ContainerLifecycleManager.EndpointInfo endpoint = historyInterfaces.get(port);
            if (endpoint == null) {
                historyEvents.add("starting " + clusterId + " as " + primaryHost);
            }
            return Optional.ofNullable(endpoint);
        }

        @Override
        public void stopHistory(String clusterId) {
            historyEvents.add("stopped " + clusterId);
        }

        @Override
        public void removeHistoriesBut(Set<String> kept) {
            historySweeps.add(Set.copyOf(kept));
        }

        @Override
        public boolean resize(String clusterId, Supplier<Yarn> yarn) {
            resizes.add(yarn.get());
            if (resizesRefused > 0) {
                resizesRefused--;
                return false;
            }
            return true;
        }

        @Override
        public void awaitNodesGone(String clusterId) {
            whileNodesLeave.run();
        }

        @Override
        public boolean resizeQueryEngine(String clusterId) {
            trinoResizes.add(clusterId);
            return true;
        }

        @Override
        public void archiveContainerLogs(String clusterId, String accountId, String region, String logFolder) {
            containerLogs.add(List.of(clusterId, logFolder));
        }

        @Override
        public SparkJobRunner.Storage hdfs(String clusterId, String accountId, String region, String host,
                                           String image, String dockerNetwork, HiveMetastore hiveMetastore,
                                           Supplier<Yarn> yarn,
                                           BooleanSupplier stopped) {
            hdfs.add(Arrays.asList(clusterId, host, image, dockerNetwork, String.valueOf(hiveMetastore != null),
                    hiveMetastore != null ? hiveMetastore.role() : null));
            if (hiveMetastore != null) {
                metastores.add(hiveMetastore);
            }
            if (yarn != null) {
                yarns.add(yarn.get());
            }
            whileStartingHdfs.accept(stopped);
            if (hdfsFailure != null) {
                throw hdfsFailure;
            }
            SparkJobRunner.Storage storage = volumes(clusterId).withHdfs(host, HDFS_ADDRESS, HDFS_NETWORK);
            if (hiveMetastore != null) {
                storage = storage.withHiveMetastore("thrift://" + host + ":9083");
            }
            if (yarn == null) {
                return storage;
            }
            storage = storage.withYarn(host, FLOCI_ON_NETWORK);
            // A cluster whose primary node runs the servers of its applications, in its network namespace.
            return yarns.get(yarns.size() - 1).serverPorts().isEmpty() ? storage
                    : storage.withPrimaryNode(new SparkJobRunner.PrimaryNode(PRIMARY_NODE, FLOCI_ON_NETWORK));
        }

        @Override
        public boolean remove(String clusterId) {
            removed.add(clusterId);
            return !refuse;
        }

        @Override
        public Optional<SessionCreds> instanceSession(String clusterId, String role, String accountId) {
            instanceSessions.add(List.of(clusterId, role, accountId));
            return Optional.of(INSTANCE_SESSION);
        }

        @Override
        public void removeAllBut(Set<String> kept) {
            this.kept.add(kept);
        }
    }

    /** Makes no image: answers {@link #IMAGE} for each, or throws {@link #failure} when it is set. */
    static final class RecordingReleaseImages implements ReleaseImages {
        static final String IMAGE = "sha256:" + "3".repeat(64);
        // Each image asked for: its release, then the two it is made of, then whether it has Hive, and Pig.
        final List<List<String>> asked = new ArrayList<>();
        // The Trino image each one asked for has the CLI of, null for none, in the same order.
        final List<String> trinoImages = new ArrayList<>();
        // Whether each one asked for Sqoop, in the same order, for HBase, for Phoenix, and for Livy.
        final List<Boolean> sqoop = new ArrayList<>();
        final List<Boolean> hbase = new ArrayList<>();
        final List<Boolean> phoenix = new ArrayList<>();
        final List<Boolean> livy = new ArrayList<>();
        // Whether each one asked for has Zeppelin's server, in the same order, and Oozie's.
        final List<Boolean> zeppelin = new ArrayList<>();
        final List<Boolean> oozie = new ArrayList<>();
        // The Flink image each one asked for has EMR's Flink from, null for none, in the same order.
        final List<String> flinkImages = new ArrayList<>();
        // Each image released, by id.
        final List<String> released = new ArrayList<>();
        RuntimeException failure;

        @Override
        public String image(String releaseLabel, String sparkImage, String hiveImage, Contents contents) {
            asked.add(List.of(releaseLabel, sparkImage, hiveImage, String.valueOf(contents.hive()),
                    String.valueOf(contents.pig())));
            trinoImages.add(contents.engineImage());
            sqoop.add(contents.sqoop());
            hbase.add(contents.hbase());
            phoenix.add(contents.phoenix());
            livy.add(contents.livy());
            zeppelin.add(contents.zeppelin());
            oozie.add(contents.oozie());
            flinkImages.add(contents.flinkImage());
            if (failure != null) {
                throw failure;
            }
            return IMAGE;
        }

        @Override
        public void released(String imageId) {
            released.add(imageId);
        }
    }

    final ObjectMapper objectMapper = JacksonConfig.jsonMapper();
    final List<JsonNode> published = new CopyOnWriteArrayList<>();
    final ManualClock clock;
    final EmrEventPublisher publisher;
    // Not final: the events' check reads it, from the mock set up before the service is built.
    EmrService service;
    Target target = event -> { };
    private final List<Wakeup> wakeups = new CopyOnWriteArrayList<>();
    // Records the service's wakeups and deliveries in those lists, for pass() to run.
    private final EmrService.Wakeups recorded;
    // What attaches the service's automatic scaling policies: one that attaches nothing, unless a test gives its own.
    private EmrAutomaticScaling scaling = mock(EmrAutomaticScaling.class);
    // Whether what the service handed over to be delivered is being run, as on its delivery thread.
    private boolean delivering;
    private final List<Runnable> deliveries = new CopyOnWriteArrayList<>();
    // The docker runner mode's step threads, not yet run; a session server's thread may add one too.
    private final List<Runnable> stepThreads = new CopyOnWriteArrayList<>();
    // Whether the pool refuses what it is handed, as a pool shut down does.
    volatile boolean threadsRefused;
    private final ThreadLocal<Boolean> waking = new ThreadLocal<>();
    final InMemoryStorageFactory storage;
    private final SparkJobRunner runner;
    private final BootstrapRunner bootstrap;
    // The docker runner mode's; null in the immediate one.
    final RecordingStorage clusterStorage;
    final RecordingReleaseImages releaseImages;
    private final IamService iam;
    private final int[] durations;
    // How the docker runner mode's session servers are asked whether they answer; null for no session servers.
    private final SessionServers.Probe sessionProbe;

    /** The service as configured by default, every duration 0. */
    EmrServiceFixture() {
        this(0, 0, 0);
    }

    EmrServiceFixture(int startupDelaySeconds, int stepDurationSeconds, int terminationDelaySeconds) {
        this(new InMemoryStorageFactory(ACCOUNT), new ManualClock(START), null, null, null, null, null, null,
                startupDelaySeconds, stepDurationSeconds, terminationDelaySeconds);
    }

    /** The service as configured by default, every duration 0, on {@code storage}, so a test can seed its stores. */
    static EmrServiceFixture on(InMemoryStorageFactory storage) {
        return new EmrServiceFixture(storage, new ManualClock(START), null, null, null, null, null, null, 0, 0, 0);
    }

    /** The service in the {@code docker} runner mode, every duration 0, its steps run by {@code runner}. */
    static EmrServiceFixture docker(SparkJobRunner runner, IamService iam) {
        return docker(runner, null, iam);
    }

    /** As {@link #docker(SparkJobRunner, IamService)}, its clusters' bootstrap actions run by {@code bootstrap}. */
    static EmrServiceFixture docker(SparkJobRunner runner, BootstrapRunner bootstrap, IamService iam) {
        return new EmrServiceFixture(new InMemoryStorageFactory(ACCOUNT), new ManualClock(START), runner, bootstrap,
                new RecordingStorage(), new RecordingReleaseImages(), iam, null, 0, 0, 0);
    }

    /**
     * As {@link #docker(SparkJobRunner, IamService)}, its sessions' Spark Connect servers run by {@code runner} too,
     * each on a thread of its own, and asked whether they answer by {@code probe}.
     */
    static EmrServiceFixture dockerSessions(SparkJobRunner runner, IamService iam, SessionServers.Probe probe) {
        return new EmrServiceFixture(new InMemoryStorageFactory(ACCOUNT), new ManualClock(START), runner, null,
                new RecordingStorage(), new RecordingReleaseImages(), iam, probe, 0, 0, 0);
    }

    private EmrServiceFixture(InMemoryStorageFactory storage, ManualClock clock, SparkJobRunner runner,
                              BootstrapRunner bootstrap, RecordingStorage clusterStorage,
                              RecordingReleaseImages releaseImages, IamService iam,
                              SessionServers.Probe sessionProbe, int... durations) {
        this.sessionProbe = sessionProbe;
        this.storage = storage;
        this.clock = clock;
        this.runner = runner;
        this.bootstrap = bootstrap;
        this.clusterStorage = clusterStorage;
        this.releaseImages = releaseImages;
        this.iam = iam;
        this.durations = durations;
        EventBridgeService eventBridge = mock(EventBridgeService.class);
        doAnswer(invocation -> {
            // The call that made the change has let go of the service by now.
            assertFalse(Thread.holdsLock(service), "published while EmrService was held");
            assertFalse(Boolean.TRUE.equals(waking.get()), "published by a wakeup itself");
            JsonNode event = objectMapper.createObjectNode()
                    .put("detail-type", invocation.<String>getArgument(1))
                    .set("detail", objectMapper.readTree(invocation.<String>getArgument(2)));
            published.add(event);
            target.deliver(event);
            return null;
        }).when(eventBridge).publishServiceEvent(eq("aws.emr"), anyString(), anyString(), isNull(), eq(REGION));
        RegionResolver regionResolver = new RegionResolver(REGION, ACCOUNT);
        publisher = new EmrEventPublisher(eventBridge, objectMapper, regionResolver);
        recorded = new EmrService.Wakeups() {
            @Override
            public void at(Instant due, Runnable task) {
                wakeups.add(new Wakeup(due, task));
            }

            @Override
            public void deliver(Runnable delivery) {
                deliveries.add(delivery);
            }
        };
        service = sessionProbe == null
                ? new EmrService(storage, config(false), regionResolver, publisher, clock, recorded, runner, bootstrap,
                        clusterStorage, releaseImages, this::handToThread, iam, scaling)
                : new EmrService(storage, config(false), regionResolver, publisher, clock, recorded, runner, bootstrap,
                        clusterStorage, releaseImages, this::handToThread, iam,
                        new SessionServers(SessionServers.Kind.SPARK_CONNECT, runner,
                                task -> Thread.ofPlatform().daemon().start(task), null, sessionProbe, clock),
                        scaling);
        if (clusterStorage != null) {
            clusterStorage.service = service;
        }
    }

    /**
     * Builds the service again on the same storage, clock and wakeups, its instance groups' automatic scaling policies
     * attached through {@code scaling}, and returns it.
     */
    EmrService withAutomaticScaling(EmrAutomaticScaling scaling) {
        this.scaling = scaling;
        service = new EmrService(storage, config(false), new RegionResolver(REGION, ACCOUNT), publisher, clock,
                recorded, runner, bootstrap, clusterStorage, releaseImages, this::handToThread, iam, scaling);
        return service;
    }

    /** Runs what the service handed over to be delivered, as its delivery thread would. */
    void deliver() {
        delivering = true;
        try {
            while (!deliveries.isEmpty()) {
                deliveries.remove(0).run();
            }
        } finally {
            delivering = false;
        }
    }

    /** Whether {@link #deliver} is running what the service handed over, as its delivery thread would. */
    boolean delivering() {
        return delivering;
    }

    /** A new service on the same storage and clock, as after a restart of Floci with persistent storage. */
    EmrServiceFixture restart() {
        return new EmrServiceFixture(storage, clock, runner, bootstrap, clusterStorage, releaseImages, iam,
                sessionProbe, durations);
    }

    /** A new service on the same storage and clock, as {@link #restart} builds, in the {@code immediate} mode. */
    EmrServiceFixture restartImmediate() {
        return new EmrServiceFixture(storage, clock, null, null, null, null, iam, null, durations);
    }

    /**
     * A new service on the same storage and clock, as {@link #restart} builds, but with {@code runner},
     * its wakeups set on {@code wakeups}, and leftover drivers removed when it starts.
     */
    EmrService restartReconciling(SparkJobRunner runner, EmrService.Wakeups wakeups) {
        return new EmrService(storage, config(true), new RegionResolver(REGION, ACCOUNT), publisher, clock, wakeups,
                runner, bootstrap, clusterStorage, releaseImages, this::handToThread, iam, scaling);
    }

    /**
     * A new service on the same storage and clock, as {@link #restart} builds, whose Hive steps run in the image
     * {@code hiveImageTemplate} names, its steps' threads this fixture's, and its events not delivered.
     */
    EmrService withHiveImageTemplate(String hiveImageTemplate) {
        EmulatorConfig config = config(false);
        when(config.services().emr().hiveImageTemplate()).thenReturn(Optional.of(hiveImageTemplate));
        return configured(config);
    }

    /**
     * A new service on the same storage and clock, as {@link #restart} builds, with Floci's Pig on, its steps' threads
     * this fixture's, and its events not delivered.
     */
    EmrService withPig() {
        EmulatorConfig config = config(false);
        when(config.services().emr().pig().enabled()).thenReturn(true);
        return configured(config);
    }

    /**
     * A new service on the same storage and clock, as {@link #restart} builds, with Floci's Sqoop on, its steps'
     * threads this fixture's, and its events not delivered.
     */
    EmrService withSqoop() {
        EmulatorConfig config = config(false);
        when(config.services().emr().sqoop().enabled()).thenReturn(true);
        return configured(config);
    }

    /**
     * A new service on the same storage and clock, as {@link #restart} builds, with Floci's Trino on at its defaults,
     * its steps' threads this fixture's, and its events not delivered.
     */
    EmrService withTrino() {
        return withEngines(true, false);
    }

    /**
     * A new service on the same storage and clock, as {@link #restart} builds, with Floci's Trino, PrestoDB, both or
     * neither on at their defaults, its steps' threads this fixture's, and its events not delivered.
     */
    EmrService withEngines(boolean trino, boolean presto) {
        EmulatorConfig config = config(false);
        when(config.services().emr().trino().enabled()).thenReturn(trino);
        when(config.services().emr().trino().image()).thenReturn("trinodb/trino:%s");
        when(config.services().emr().trino().memoryMb()).thenReturn(2048);
        when(config.services().emr().trino().maxWorkers()).thenReturn(4);
        when(config.services().emr().trino().workerMemoryMb()).thenReturn(1024);
        when(config.services().emr().presto().enabled()).thenReturn(presto);
        when(config.services().emr().presto().image()).thenReturn("prestodb/presto:%s");
        when(config.services().emr().presto().memoryMb()).thenReturn(2048);
        when(config.services().emr().presto().maxWorkers()).thenReturn(4);
        when(config.services().emr().presto().workerMemoryMb()).thenReturn(1024);
        return configured(config);
    }

    /**
     * A new service on the same storage and clock, as {@link #restart} builds, with Floci's HBase on, its steps'
     * threads this fixture's, and its events not delivered.
     */
    EmrService withHbase() {
        return withHbase(false);
    }

    /** A new service on the same storage and clock, with Floci's HBase on, and IAM enforcement as given. */
    EmrService withHbase(boolean iamEnforced) {
        return withEnabled(iamEnforced, config -> when(config.services().emr().hbase().enabled()).thenReturn(true));
    }

    /** A new service on the same storage and clock, with Floci's HBase and Phoenix on, and IAM enforcement as given. */
    EmrService withPhoenix(boolean iamEnforced) {
        return withEnabled(iamEnforced, config -> {
            when(config.services().emr().hbase().enabled()).thenReturn(true);
            when(config.services().emr().phoenix().enabled()).thenReturn(true);
        });
    }

    /** A new service on the same storage and clock, with Floci's Flink on at its default image. */
    EmrService withFlink() {
        return withFlink(false);
    }

    /** A new service on the same storage and clock, with Floci's Flink on, and IAM enforcement as given. */
    EmrService withFlink(boolean iamEnforced) {
        return withEnabled(iamEnforced, config -> {
            when(config.services().emr().flink().enabled()).thenReturn(true);
            when(config.services().emr().flink().imageTemplate())
                    .thenReturn("public.ecr.aws/emr-on-eks/flink/%s-flink:latest");
        });
    }

    /** A new service on the same storage and clock, with Floci's Livy on, and IAM enforcement as given. */
    EmrService withLivy(boolean iamEnforced) {
        return withEnabled(iamEnforced, config -> when(config.services().emr().livy().enabled()).thenReturn(true));
    }

    /**
     * A new service on the same storage and clock, with Floci's Zeppelin on, Floci's Livy too where {@code livy}, and
     * IAM enforcement as given.
     */
    EmrService withZeppelin(boolean livy, boolean iamEnforced) {
        return withEnabled(iamEnforced, config -> {
            when(config.services().emr().zeppelin().enabled()).thenReturn(true);
            when(config.services().emr().livy().enabled()).thenReturn(livy);
        });
    }

    /** A new service on the same storage and clock, with Floci's Oozie on, and IAM enforcement as given. */
    EmrService withOozie(boolean iamEnforced) {
        return withEnabled(iamEnforced, config -> when(config.services().emr().oozie().enabled()).thenReturn(true));
    }

    /**
     * A new service on the same storage and clock, with Floci's Hue on at its defaults, and IAM enforcement as given.
     */
    EmrService withHue(boolean iamEnforced) {
        return withHue(false, false, iamEnforced);
    }

    /**
     * A new service on the same storage and clock, with Floci's Hue on at its defaults, Floci's Livy too where {@code
     * livy}, Floci's Oozie where {@code oozie}, and IAM enforcement as given.
     */
    EmrService withHue(boolean livy, boolean oozie, boolean iamEnforced) {
        return withEnabled(iamEnforced, config -> {
            when(config.services().emr().hue().enabled()).thenReturn(true);
            when(config.services().emr().hue().image()).thenReturn("gethue/hue:%s");
            when(config.services().emr().hue().memoryMb()).thenReturn(1024);
            when(config.services().emr().livy().enabled()).thenReturn(livy);
            when(config.services().emr().oozie().enabled()).thenReturn(oozie);
        });
    }

    /**
     * A new service on the same storage and clock, with Floci's JupyterHub on, from {@code image}, Floci's Livy too
     * where {@code livy}, and IAM enforcement as given.
     */
    EmrService withJupyterHub(String image, boolean livy, boolean iamEnforced) {
        return withEnabled(iamEnforced, config -> {
            when(config.services().emr().jupyterhub().enabled()).thenReturn(true);
            when(config.services().emr().jupyterhub().image()).thenReturn(image);
            when(config.services().emr().jupyterhub().memoryMb()).thenReturn(2048);
            when(config.services().emr().livy().enabled()).thenReturn(livy);
        });
    }

    /** A new service on the same storage and clock, as {@link #restart} builds, with this default release label. */
    EmrService withDefaultReleaseLabel(String label) {
        EmulatorConfig config = config(false);
        when(config.services().emr().defaultReleaseLabel()).thenReturn(label);
        return configured(config);
    }

    // A new service on the same storage and clock, with what on turns on in its configuration, and IAM enforcement as
    // given.
    /** A new service on the same storage and clock, at its defaults, with IAM enforcement on. */
    EmrService withIamEnforcement() {
        return withEnabled(true, config -> { });
    }

    private EmrService withEnabled(boolean iamEnforced, Consumer<EmulatorConfig> on) {
        EmulatorConfig config = config(false);
        on.accept(config);
        when(config.services().iam().enforcementEnabled()).thenReturn(iamEnforced);
        return configured(config);
    }

    // A new service on the same storage and clock, as restart builds, on that configuration, its steps' threads this
    // fixture's, and its events not delivered.
    private EmrService configured(EmulatorConfig config) {
        return new EmrService(storage, config, new RegionResolver(REGION, ACCOUNT), publisher, clock,
                mock(EmrService.Wakeups.class), runner, bootstrap, clusterStorage, releaseImages, this::handToThread,
                iam, scaling);
    }

    private EmulatorConfig config(boolean reconcile) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().emr().defaultReleaseLabel()).thenReturn("emr-7.5.0");
        when(config.effectiveBaseUrl()).thenReturn("http://localhost:4566/");
        when(config.services().emr().clusterStartupDelaySeconds()).thenReturn(durations[0]);
        when(config.services().emr().stepDurationSeconds()).thenReturn(durations[1]);
        when(config.services().emr().clusterTerminationDelaySeconds()).thenReturn(durations[2]);
        when(config.services().emr().imageTemplate()).thenReturn(Optional.empty());
        when(config.services().emr().hiveImageTemplate()).thenReturn(Optional.empty());
        when(config.services().emr().dockerNetwork()).thenReturn(Optional.empty());
        when(config.services().emr().yarnNodeMemoryMb()).thenReturn(4096);
        when(config.services().emr().yarnNodeVcores()).thenReturn(4);
        when(config.services().emr().yarnMaxWorkerNodes()).thenReturn(4);
        when(config.services().emr().reconcileContainersOnStartup()).thenReturn(reconcile);
        return config;
    }

    private void handToThread(Runnable task) {
        if (threadsRefused) {
            throw new RejectedExecutionException("The pool takes no more threads");
        }
        stepThreads.add(task);
    }

    /** Runs the oldest step thread not yet run, as the docker runner mode's pool would. */
    void runStepThread() {
        stepThreads.remove(0).run();
    }

    /** Runs the step thread started last, ahead of those started before it. */
    void runLastStepThread() {
        stepThreads.remove(stepThreads.size() - 1).run();
    }

    /** How many step threads have been started and not yet run. */
    int stepThreadsWaiting() {
        return stepThreads.size();
    }

    /**
     * Moves the clock on by {@code duration} and runs the wakeups due by then, as the service's timer
     * would, the ones they set included, each followed by the delivery of its events.
     */
    void pass(Duration duration) {
        clock.advance(duration);
        Instant now = clock.instant();
        List<Wakeup> due;
        while (!(due = wakeups.stream().filter(wakeup -> !wakeup.due().isAfter(now)).toList()).isEmpty()) {
            wakeups.removeAll(due);
            for (Wakeup wakeup : due) {
                runWakeup(wakeup.task());
                deliver();
            }
        }
    }

    /** Runs a timer callback, forbidding event publication on that callback's thread. */
    void runWakeup(Runnable task) {
        Boolean previous = waking.get();
        waking.set(true);
        try {
            task.run();
        } finally {
            if (previous == null) {
                waking.remove();
            } else {
                waking.set(previous);
            }
        }
    }

    /** The times of the wakeups not yet run. */
    List<Instant> wakeupTimes() {
        return wakeups.stream().map(Wakeup::due).toList();
    }

    /** Each event's state, a step's followed by its name. */
    List<String> states() {
        return published.stream().map(event -> {
            JsonNode detail = event.path("detail");
            return detail.has("stepId")
                    ? detail.path("state").asString() + " " + detail.path("name").asString()
                    : detail.path("state").asString();
        }).toList();
    }

    /** The state of each instance group's state change event, in order. */
    List<String> groupStates() {
        return published.stream()
                .filter(event -> "EMR Instance Group State Change".equals(event.path("detail-type").asString()))
                .map(event -> event.path("detail").path("state").asString()).toList();
    }

    /** Each step's state, in order. */
    static List<String> stepStates(List<EmrStep> steps) {
        return steps.stream().map(EmrStep::getState).toList();
    }

    static EmrCluster cluster(String name, boolean keepAlive, EmrStep... steps) {
        EmrCluster cluster = new EmrCluster();
        cluster.setName(name);
        cluster.setKeepJobFlowAliveWhenNoSteps(keepAlive);
        cluster.setSteps(new ArrayList<>(List.of(steps)));
        return cluster;
    }

    /** An instance group of that type and that many m5.xlarge instances, as RunJobFlow and AddInstanceGroups get it. */
    static EmrInstanceGroup group(String type, int count) {
        EmrInstanceGroup group = new EmrInstanceGroup();
        group.setInstanceGroupType(type);
        group.setInstanceType("m5.xlarge");
        group.setRequestedInstanceCount(count);
        return group;
    }

    /** A StartNotebookExecution request for the cluster of that id, with only the members it needs. */
    static EmrNotebookExecution notebookExecution(String clusterId) {
        EmrNotebookExecution request = new EmrNotebookExecution();
        request.setEngineId(clusterId);
        request.setServiceRole("EMR_Notebooks_DefaultRole");
        request.setRelativePath("test.ipynb");
        request.setName("run");
        return request;
    }

    static EmrStep step(String name) {
        EmrStep step = new EmrStep();
        step.setName(name);
        step.setActionOnFailure("CONTINUE");
        return step;
    }
}
