package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.exception.NotModifiedException;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ContainerConfig;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.DeviceRequest;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Mount;
import com.github.dockerjava.api.model.MountType;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerExitWatcher;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLiveness;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerReachableEndpoint;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.ImagePullPolicy;
import io.floci.aws.core.common.docker.PortAllocator;
import io.floci.aws.core.common.docker.SharedMounts;
import io.floci.aws.core.common.docker.StateDirectoryId;
import io.floci.aws.core.common.docker.UserDataPipeline;
import io.floci.aws.services.ec2.Ec2InstanceTypeCatalog.CatalogInstanceType;
import io.floci.aws.services.ec2.Ec2MetadataServer.DnsSuspension;
import io.floci.aws.services.ec2.model.GroupIdentifier;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceNetworkInterface;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.net.VpcNetworkManager;
import io.floci.aws.services.ec2.portforward.Ec2PortForwardManager;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.ContainerExec;
import io.floci.core.docker.DockerHostResolver;
import io.floci.core.docker.LabelAliases;
import io.floci.core.docker.RetryingTarCopier;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;

/**
 * Manages Docker container lifecycle for EC2 instances.
 * Handles launch, stop, start, terminate, and reboot operations.
 * SSH key injection and UserData execution are performed asynchronously after launch.
 * A running instance has a reachable container address, while best-effort link-local IMDS setup,
 * SSH initialization, and UserData may still be completing in the launch worker.
 */
@ApplicationScoped
public class Ec2ContainerManager {

    private static final Logger LOG = Logger.getLogger(Ec2ContainerManager.class);
    private static final List<String> ALLOWED_SSHD_PATHS = List.of("/usr/sbin/sshd", "/usr/local/sbin/sshd", "/sbin/sshd");
    // Inside containers, systemd's generators read PID 1's arguments instead of /proc/cmdline,
    // so these arguments apply runtime unit masks when container=docker is set.
    // https://github.com/systemd/systemd/blob/v252/src/basic/proc-cmdline.c#L17-L36
    // On an instance, systemd makes every mount shared at boot; in a container it doesn't, and the /run tmpfs stays
    // private, so a pod asking for mount propagation from under it (istio-cni's /var/run/netns, a CSI node plugin)
    // fails on a node whose own kubelet runs there. `mount --make-rshared /` runs first, as it does on an EKS cluster's
    // node, and init then takes over PID 1 with its arguments. POSIX sh, as in every image systemd runs in.
    static final List<String> SYSTEMD_INIT_COMMAND = List.of(
            "sh", "-c", SharedMounts.thenExec("/sbin/init", "mount propagation from the guest may not work"), "init",
            "systemd.mask=getty@.service",
            "systemd.mask=autovt@.service",
            "systemd.mask=console-getty.service",
            "systemd.mask=container-getty@.service",
            "systemd.mask=serial-getty@.service",
            "systemd.mask=getty-static.service");
    /** Exit code the sshd install probe uses for "sshd is present but scp is not". See startSshd. */
    static final int SSH_CLIENT_MISSING_EXIT_CODE = 2;
    private static final int LAUNCH_CORE_THREADS = 4;
    private static final int LAUNCH_MAX_THREADS = 8;
    private static final int LAUNCH_QUEUE_CAPACITY = 64;
    // ponytail: a fixed cap on concurrent post-start guest setups; a start beyond it skips the setup.
    private static final int GUEST_SETUP_CONCURRENCY = 16;
    /** Real host public keys, one line per type, come to well under a kilobyte together. */
    static final int SSH_HOST_KEYS_MAX_BYTES = 16 * 1024;
    private static final int SSH_HOST_KEYS_STDERR_BYTES = 1024;
    private static final long USER_DATA_EXECUTION_TIMEOUT_MINUTES = 30;
    // Wait for capacity so accepted launches are not dropped, but never run launch work on callers.
    static final RejectedExecutionHandler BLOCKING_BACKPRESSURE = (runnable, executor) -> {
        if (executor.isShutdown()) {
            throw new RejectedExecutionException("EC2 container manager is stopped");
        }
        try {
            executor.getQueue().put(runnable);
            if (executor.isShutdown() && executor.getQueue().remove(runnable)) {
                throw new RejectedExecutionException("EC2 container manager is stopped");
            }
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RejectedExecutionException("Interrupted while waiting for EC2 launch capacity", e);
        }
    };

    /**
     * Label identifying the Floci deployment that created an EC2 instance container, by its
     * resource namespace and API port. {@link #reconcileOrphanedContainers} lists on the existing
     * {@code io.floci.service=ec2} identity label (see
     * {@link ContainerStorageHelper#resourceIdentityLabels}) and then keeps
     * only containers carrying <em>this</em> deployment's owner: several emulators can share one
     * Docker daemon, and an unscoped sweep would reap a sibling's live instances.
     * {@code floci_namespace} is the documented scoping mechanism for that, but it is absent
     * unless a resource namespace is configured, so it cannot scope the default configuration.
     * Containers created before this label existed carry no owner and are therefore never swept.
     */
    static final String LABEL_OWNER = ContainerStorageHelper.OWNER_LABEL;
    private static final LabelAliases ALIASES = ContainerStorageHelper.CONTAINER_LABEL_ALIASES;

    /**
     * Identity of the Floci deployment that owns a container, for scoping the startup sweep.
     * The API port alone collides when two independently namespaced Flocis share a Docker daemon
     * on the same internal port, and each would then reap the other's live containers. Composing
     * the documented resource namespace in front of it separates exactly those deployments; an
     * unnamespaced single Floci keeps the bare port it already stamped.
     */
    private String ownerIdentity() {
        return ContainerStorageHelper.ownerIdentity(config);
    }
    static final String LABEL_SERVICE = ContainerStorageHelper.SERVICE_LABEL;
    static final String SERVICE_VALUE = "ec2";
    static final String LABEL_RESOURCE_ID = ContainerStorageHelper.RESOURCE_ID_LABEL;
    static final String LABEL_REGION = ContainerStorageHelper.REGION_LABEL;

    static int containerBridgeIpAttempts = 30;
    static long containerBridgeIpPollMillis = 500;
    private static final int PERSIST_ATTEMPTS = 5;
    private static final long PERSIST_RETRY_MILLIS = 100;
    /** Inspects tried, the delay doubling from the first, before an exited container is left unconfirmed. */
    private static final int EXIT_PROBE_ATTEMPTS = 5;
    private static final long EXIT_PROBE_FIRST_RETRY_MILLIS = 200;
    private static final int REBOOT_GRACE_SECONDS = 10;
    private static final long MAX_REBOOT_PROBE_DELAY_MILLIS = TimeUnit.SECONDS.toMillis(30);

    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final ContainerLogStreamer logStreamer;
    private final ContainerDetector containerDetector;
    private final DockerHostResolver dockerHostResolver;
    private final DockerClient dockerClient;
    private final PortAllocator portAllocator;
    private final EmulatorConfig config;
    private Clock clock = Clock.systemUTC();
    private final Ec2MetadataServer metadataServer;
    private final Ec2PortForwardManager portForwardManager;
    private final RegionResolver regionResolver;
    private final ContainerNetworkReachability containerNetworkReachability;
    private final VpcNetworkManager vpcNetworkManager;
    private final ContainerReachableEndpoint reachableEndpoint;
    private final Ec2InstanceTypeCatalog instanceTypeCatalog;
    private final Ec2GpuResolver gpuResolver;
    private SecurityGroupFirewallManager firewallManager;
    private final ExecutorService executor;
    private final Semaphore guestSetupSlots = new Semaphore(GUEST_SETUP_CONCURRENCY);
    private final Map<String, CompletableFuture<Void>> lifecycleOperations = new ConcurrentHashMap<>();
    /**
     * Writes an instance back to the store. The state changes made here run on executor threads
     * after the request that started them has returned, so nothing else would persist them: the
     * stored record would keep the state that request wrote, and a process stopped before the next
     * write would restore it as {@code pending} or {@code shutting-down} for good.
     */
    private volatile Consumer<Instance> persister = instance -> { };
    private volatile Consumer<Instance> guestShutdownHandler = instance -> { };
    private volatile NamespaceListener namespaceListener;
    /** Only the current watch may apply guest shutdown or resume watching after a failed reboot. */
    private final Map<String, GuestExitWatch> guestExitWatches = new ConcurrentHashMap<>();
    /** Instances whose service-network lookup failed and is retried on the next address read. */
    private final Set<String> serviceNetworkRetries = ConcurrentHashMap.newKeySet();
    /** The latest service-network lookup started per instance; only that one may publish. */
    private final Map<String, Long> serviceNetworkLookups = new ConcurrentHashMap<>();
    private final Set<String> serviceNetworkRetriesRunning = ConcurrentHashMap.newKeySet();
    /** Runs Docker inspection and service-network lookup retries on their own virtual threads. */
    private final ExecutorService retryExecutor;
    private final Duration userDataExecutionTimeout;
    private final Set<ResultCallback<Frame>> activeUserDataCallbacks = ConcurrentHashMap.newKeySet();

    private volatile boolean dockerUnavailableLogged;

    public void refreshSecurityGroups(String region, Map<String, SecurityGroup> groups,
                                      Map<String, List<String>> prefixLists) {
        if (firewallManager != null && firewallManager.enabled()) {
            firewallManager.refreshPolicies(region, groups, prefixLists);
        }
    }

    /** Gives a protected ENI's firewall the IPv6 addresses the ENI holds now; nothing when enforcement is off. */
    public void updateIpv6Addresses(String eniId, List<String> addresses) {
        if (firewallManager != null && firewallManager.enabled()) {
            firewallManager.updateIpv6Addresses(eniId, addresses);
        }
    }

    public void updateSecurityGroups(String eniId, Set<String> groupIds,
                                     Map<String, SecurityGroup> groups,
                                     Map<String, List<String>> prefixLists) {
        if (firewallManager != null && firewallManager.enabled()) {
            firewallManager.updateGroups(eniId, groupIds, groups, prefixLists);
        }
    }

    /** A workload's own Floci-owned namespace, or null when the instance is not protected. */
    private ProtectedNamespace protectedNamespace(Instance instance) {
        String containerId = instance.getDockerContainerId();
        if (containerId == null) {
            return null;
        }
        InspectContainerResponse worker = dockerClient.inspectContainerCmd(containerId).exec();
        String helperId = namespaceOwnerId(worker);
        if (helperId == null) {
            return null;
        }
        InspectContainerResponse helper = protectedHelper(instance, helperId);
        Map<String, ContainerNetwork> networks = helper.getNetworkSettings().getNetworks();
        String address = SecurityGroupFirewallManager.firstAddress(networks, ContainerNetwork::getIpAddress)
                .orElseThrow(() -> new IllegalStateException("EC2 firewall helper has no Docker IP"));
        return new ProtectedNamespace(helperId, address,
                SecurityGroupFirewallManager.firstAddress(networks, ContainerNetwork::getGlobalIPv6Address).orElse(null));
    }

    /** The firewall helper {@code helperId} of {@code instance}, once its labels show Floci made it for this instance. */
    private InspectContainerResponse protectedHelper(Instance instance, String helperId) {
        InspectContainerResponse helper = dockerClient.inspectContainerCmd(helperId).exec();
        Map<String, String> labels = helper.getConfig().getLabels();
        if (!ALIASES.consistent(helperId, labels)
                || !ALIASES.matches(labels, ContainerStorageHelper.SECURITY_GROUP_HELPER_LABEL, "true")
                || !"ec2".equals(labels.get(LABEL_SERVICE))
                || !instance.getInstanceId().equals(labels.get(LABEL_RESOURCE_ID))
                || !ALIASES.matches(labels, LABEL_OWNER, ownerIdentity())) {
            throw new IllegalStateException("EC2 workload network namespace is not Floci protected");
        }
        return helper;
    }

    /**
     * Starts again the firewall helper of a protected instance that a Docker or host restart stopped, with its
     * default-deny table, so its workload can start in the helper's namespace and its policy can be registered: the
     * helper outlives a workload stop, so a stopped instance keeps it running too. Nothing happens when security-group
     * enforcement is off, the instance isn't protected, or its helper runs.
     *
     * @throws RuntimeException when the helper can't be inspected or started
     */
    void restartStoppedFirewallHelper(Instance instance) {
        String containerId = instance.getDockerContainerId();
        if (firewallManager == null || !firewallManager.enabled() || containerId == null) {
            return;
        }
        String helperId = namespaceOwnerId(dockerClient.inspectContainerCmd(containerId).exec());
        if (helperId == null) {
            return;
        }
        InspectContainerResponse helper = protectedHelper(instance, helperId);
        if (Boolean.TRUE.equals(helper.getState().getRunning())) {
            return;
        }
        LOG.infov("Starting again the stopped firewall helper of EC2 instance {0}", instance.getInstanceId());
        firewallManager.restartNamespace(helperId);
    }

    private record ProtectedNamespace(String helperId, String transportAddress, String transportIpv6Address) {}

    /**
     * The container whose network namespace this one joined through a {@code container:} network
     * mode, as a security-group protected guest joins its firewall helper's; null when it has its own.
     */
    private static String namespaceOwnerId(InspectContainerResponse container) {
        String mode = container.getHostConfig() == null ? null : container.getHostConfig().getNetworkMode();
        return mode != null && mode.startsWith("container:") ? mode.substring("container:".length()) : null;
    }

    public void restoreSecurityGroups(Instance instance, String region, List<SecurityGroup> groups,
                                      Map<String, List<String>> prefixLists) {
        if (firewallManager == null || !firewallManager.enabled()) {
            return;
        }
        ProtectedNamespace namespace = protectedNamespace(instance);
        if (namespace == null) {
            throw new IllegalStateException("EC2 workload has no protected network namespace");
        }
        String helperId = namespace.helperId();
        String address = namespace.transportAddress();
        InstanceNetworkInterface eni = instance.getNetworkInterfaces().getFirst();
        String logical = instance.getLogicalPrivateIpAddress() != null
                ? instance.getLogicalPrivateIpAddress() : eni.getPrivateIpAddress();
        firewallManager.register(new SecurityGroupNftCompiler.Endpoint(regionResolver.getAccountId(), region,
                instance.getVpcId(), eni.getNetworkInterfaceId(), logical, eni.getIpv6Addresses(), address,
                namespace.transportIpv6Address(), instance.getSecurityGroups().stream()
                        .map(GroupIdentifier::getGroupId).collect(Collectors.toSet()), groups), helperId, prefixLists);
    }

    /** The instance whose container IMDS knows at {@code address}, any of its Docker attachments' addresses. */
    Optional<Instance> instanceRegisteredAt(String address) {
        return metadataServer == null || address == null ? Optional.empty()
                : metadataServer.registeredContainer(address);
    }

    @Inject
    public Ec2ContainerManager(ContainerBuilder containerBuilder,
                               ContainerLifecycleManager lifecycleManager,
                               ContainerLogStreamer logStreamer,
                               ContainerDetector containerDetector,
                               DockerHostResolver dockerHostResolver,
                               DockerClient dockerClient,
                               PortAllocator portAllocator,
                               EmulatorConfig config,
                               Ec2MetadataServer metadataServer,
                               Ec2PortForwardManager portForwardManager,
                               RegionResolver regionResolver,
                               ContainerNetworkReachability containerNetworkReachability,
                               VpcNetworkManager vpcNetworkManager,
                               ContainerReachableEndpoint reachableEndpoint,
                               SecurityGroupFirewallManager firewallManager,
                               Ec2InstanceTypeCatalog instanceTypeCatalog,
                               Clock clock) {
        this(containerBuilder, lifecycleManager, logStreamer, containerDetector, dockerHostResolver,
                dockerClient, portAllocator, config, metadataServer, portForwardManager, regionResolver,
                containerNetworkReachability, vpcNetworkManager, reachableEndpoint, firewallManager,
                instanceTypeCatalog);
        this.clock = clock;
    }

    public Ec2ContainerManager(ContainerBuilder containerBuilder,
                               ContainerLifecycleManager lifecycleManager,
                               ContainerLogStreamer logStreamer,
                               ContainerDetector containerDetector,
                               DockerHostResolver dockerHostResolver,
                               DockerClient dockerClient,
                               PortAllocator portAllocator,
                               EmulatorConfig config,
                               Ec2MetadataServer metadataServer,
                               Ec2PortForwardManager portForwardManager,
                               RegionResolver regionResolver,
                               ContainerNetworkReachability containerNetworkReachability,
                               VpcNetworkManager vpcNetworkManager,
                               ContainerReachableEndpoint reachableEndpoint,
                               SecurityGroupFirewallManager firewallManager,
                               Ec2InstanceTypeCatalog instanceTypeCatalog) {
        this(containerBuilder, lifecycleManager, logStreamer, containerDetector, dockerHostResolver,
                dockerClient, portAllocator, config, metadataServer, portForwardManager, regionResolver,
                containerNetworkReachability, vpcNetworkManager, reachableEndpoint, instanceTypeCatalog);
        this.firewallManager = firewallManager;
    }

    public Ec2ContainerManager(ContainerBuilder containerBuilder,
                               ContainerLifecycleManager lifecycleManager,
                               ContainerLogStreamer logStreamer,
                               ContainerDetector containerDetector,
                               DockerHostResolver dockerHostResolver,
                               DockerClient dockerClient,
                               PortAllocator portAllocator,
                               EmulatorConfig config,
                               Ec2MetadataServer metadataServer,
                               Ec2PortForwardManager portForwardManager,
                               RegionResolver regionResolver,
                               ContainerNetworkReachability containerNetworkReachability,
                               VpcNetworkManager vpcNetworkManager,
                               ContainerReachableEndpoint reachableEndpoint,
                               SecurityGroupFirewallManager firewallManager) {
        this(containerBuilder, lifecycleManager, logStreamer, containerDetector, dockerHostResolver,
                dockerClient, portAllocator, config, metadataServer, portForwardManager, regionResolver,
                containerNetworkReachability, vpcNetworkManager, reachableEndpoint, firewallManager,
                new Ec2InstanceTypeCatalog());
    }

    public Ec2ContainerManager(ContainerBuilder containerBuilder,
                               ContainerLifecycleManager lifecycleManager,
                               ContainerLogStreamer logStreamer,
                               ContainerDetector containerDetector,
                               DockerHostResolver dockerHostResolver,
                               DockerClient dockerClient,
                               PortAllocator portAllocator,
                               EmulatorConfig config,
                               Ec2MetadataServer metadataServer,
                               Ec2PortForwardManager portForwardManager,
                               RegionResolver regionResolver,
                               ContainerNetworkReachability containerNetworkReachability,
                               VpcNetworkManager vpcNetworkManager,
                               ContainerReachableEndpoint reachableEndpoint,
                               Ec2InstanceTypeCatalog instanceTypeCatalog) {
        this(containerBuilder, lifecycleManager, logStreamer, containerDetector, dockerHostResolver, dockerClient,
                portAllocator, config, metadataServer, portForwardManager, regionResolver,
                containerNetworkReachability, vpcNetworkManager, reachableEndpoint, instanceTypeCatalog,
                createLaunchExecutor(), createRetryExecutor(),
                Duration.ofMinutes(USER_DATA_EXECUTION_TIMEOUT_MINUTES));
    }

    public Ec2ContainerManager(ContainerBuilder containerBuilder,
                               ContainerLifecycleManager lifecycleManager,
                               ContainerLogStreamer logStreamer,
                               ContainerDetector containerDetector,
                               DockerHostResolver dockerHostResolver,
                               DockerClient dockerClient,
                               PortAllocator portAllocator,
                               EmulatorConfig config,
                               Ec2MetadataServer metadataServer,
                               Ec2PortForwardManager portForwardManager,
                               RegionResolver regionResolver,
                               ContainerNetworkReachability containerNetworkReachability,
                               VpcNetworkManager vpcNetworkManager,
                               ContainerReachableEndpoint reachableEndpoint) {
        this(containerBuilder, lifecycleManager, logStreamer, containerDetector, dockerHostResolver, dockerClient,
                portAllocator, config, metadataServer, portForwardManager, regionResolver,
                containerNetworkReachability, vpcNetworkManager, reachableEndpoint, new Ec2InstanceTypeCatalog());
    }

    Ec2ContainerManager(ContainerBuilder containerBuilder,
                        ContainerLifecycleManager lifecycleManager,
                        ContainerLogStreamer logStreamer,
                        ContainerDetector containerDetector,
                        DockerHostResolver dockerHostResolver,
                        DockerClient dockerClient,
                        PortAllocator portAllocator,
                        EmulatorConfig config,
                        Ec2MetadataServer metadataServer,
                        Ec2PortForwardManager portForwardManager,
                        RegionResolver regionResolver,
                        ContainerNetworkReachability containerNetworkReachability,
                        VpcNetworkManager vpcNetworkManager,
                        ContainerReachableEndpoint reachableEndpoint,
                        Ec2InstanceTypeCatalog instanceTypeCatalog,
                        ExecutorService executor,
                        ExecutorService retryExecutor,
                        Duration userDataExecutionTimeout) {
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.logStreamer = logStreamer;
        this.containerDetector = containerDetector;
        this.dockerHostResolver = dockerHostResolver;
        this.dockerClient = dockerClient;
        this.portAllocator = portAllocator;
        this.config = config;
        this.regionResolver = regionResolver;
        this.metadataServer = metadataServer;
        this.portForwardManager = portForwardManager;
        this.containerNetworkReachability = containerNetworkReachability;
        this.vpcNetworkManager = vpcNetworkManager;
        this.reachableEndpoint = reachableEndpoint;
        this.instanceTypeCatalog = instanceTypeCatalog != null ? instanceTypeCatalog : new Ec2InstanceTypeCatalog();
        this.gpuResolver = new Ec2GpuResolver(config, this.instanceTypeCatalog);
        this.executor = executor;
        this.retryExecutor = retryExecutor;
        this.userDataExecutionTimeout = userDataExecutionTimeout;
    }

    Ec2ContainerManager(ContainerBuilder containerBuilder,
                        ContainerLifecycleManager lifecycleManager,
                        ContainerLogStreamer logStreamer,
                        ContainerDetector containerDetector,
                        DockerHostResolver dockerHostResolver,
                        DockerClient dockerClient,
                        PortAllocator portAllocator,
                        EmulatorConfig config,
                        Ec2MetadataServer metadataServer,
                        Ec2PortForwardManager portForwardManager,
                        RegionResolver regionResolver,
                        ContainerNetworkReachability containerNetworkReachability,
                        VpcNetworkManager vpcNetworkManager,
                        ContainerReachableEndpoint reachableEndpoint,
                        SecurityGroupFirewallManager firewallManager,
                        ExecutorService executor,
                        Duration userDataExecutionTimeout,
                        Clock clock) {
        this(containerBuilder, lifecycleManager, logStreamer, containerDetector, dockerHostResolver, dockerClient,
                portAllocator, config, metadataServer, portForwardManager, regionResolver,
                containerNetworkReachability, vpcNetworkManager, reachableEndpoint, new Ec2InstanceTypeCatalog(),
                executor, createRetryExecutor(), userDataExecutionTimeout);
        this.firewallManager = firewallManager;
        this.clock = clock;
    }

    /**
     * Its own virtual threads, never {@link #createLaunchExecutor}'s: that pool blocks a full queue's
     * submitters, and a launch worker waiting on it for a retry could stall them all.
     */
    private static ExecutorService createRetryExecutor() {
        return Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("ec2-container-retry-", 0).factory());
    }

    private static ExecutorService createLaunchExecutor() {
        return new ThreadPoolExecutor(
                LAUNCH_CORE_THREADS,
                LAUNCH_MAX_THREADS,
                60L,
                TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(LAUNCH_QUEUE_CAPACITY),
                runnable -> {
                    Thread thread = new Thread(runnable, "ec2-container-launcher");
                    thread.setDaemon(true);
                    return thread;
                },
                BLOCKING_BACKPRESSURE);
    }

    @PreDestroy
    void stop() {
        guestExitWatches.clear();
        closeActiveUserDataCallbacks();
        executor.shutdownNow();
        retryExecutor.shutdownNow();
        closeActiveUserDataCallbacks();
    }

    /**
     * Whether the work {@link #stop()} interrupted has ended. Until then a worker can still write an instance back
     * to the store, as {@link #stop()} interrupts the work without waiting for it.
     */
    boolean workersStopped() {
        return executor.isTerminated() && retryExecutor.isTerminated();
    }

    /**
     * Launches a Docker container for the given EC2 instance.
     * The instance starts in pending state; an async thread transitions it to running
     * and handles SSH key injection and UserData execution. With no Docker daemon
     * reachable the instance goes straight to running as metadata only.
     *
     * @param instance    the EC2 instance model (mutated in-place as state transitions occur)
     * @param dockerImage Docker image URI resolved from the instance's AMI ID
     * @param publicKey   SSH public key content to inject (may be null)
     * @param region      AWS region (for CloudWatch log group naming)
     */
    public void launch(Instance instance, String dockerImage, String publicKey, String region) {
        launch(instance, ResolvedAmiImage.minimal(dockerImage), publicKey, region);
    }

    public void launch(Instance instance, ResolvedAmiImage image, String publicKey, String region) {
        launch(instance, image, publicKey, region, Ec2PortForwardManager.DesiredPorts.NONE);
    }

    /**
     * @param appPorts TCP ports opened by the instance's security groups to publish on the host
     *                 via socat sidecars once the container is running ({@code DesiredPorts.NONE} for none)
     */
    public void launch(Instance instance, ResolvedAmiImage image, String publicKey, String region,
                       Ec2PortForwardManager.DesiredPorts appPorts) {
        launch(instance, image, publicKey, region, appPorts, List.of(), Map.of());
    }

    public void launch(Instance instance, ResolvedAmiImage image, String publicKey, String region,
                       Ec2PortForwardManager.DesiredPorts appPorts, List<SecurityGroup> groups,
                       Map<String, List<String>> prefixLists) {
        launch(instance, image, publicKey, region, appPorts, groups, prefixLists, null);
    }

    public void launch(Instance instance, ResolvedAmiImage image, String publicKey, String region,
                       Ec2PortForwardManager.DesiredPorts appPorts, List<SecurityGroup> groups,
                       Map<String, List<String>> prefixLists, Runnable beforeRunning) {
        instance.setState(InstanceState.pending());

        // An instance record is metadata: id, addresses, tags and lifecycle state are all
        // served without a container runtime. Only the guest itself (SSH, UserData, SSM
        // commands) needs Docker, so when no daemon is reachable the instance still runs
        // instead of dying: Floci in Docker without a mounted socket, or a stopped daemon
        // on the host, would otherwise terminate every instance the moment it launched.
        if (!isDockerAvailable()) {
            // A GPU instance never runs as metadata only: that would be a GPU request answered
            // without the GPU.
            if ((firewallManager != null && firewallManager.enabled()) || requestsGpu(instance)) {
                failLaunch(instance);
            } else {
                markContainerlessRunning(instance);
            }
            return;
        }

        // Captured before anything can overwrite it: on a launch that never attaches to the VPC
        // network, exposeReachablePrivateAddress replaces the reported private IP with the bridge
        // one, and the address actually leased would otherwise be unrecoverable on the paths below.
        String leasedPrivateIp = instance.getPrivateIpAddress();

        try {
            executor.execute(() -> {
                try {
                    if (isLaunchCancelled(instance)) {
                        return;
                    }
                    String instanceId = instance.getInstanceId();
                // IMDS endpoint that this container should use
                String flociHost = dockerHostResolver.resolve();
                int imdsPort = config.services().ec2().imdsPort();
                StartedContainer started = createAndStartContainer(instance, image, region, flociHost, imdsPort,
                        leasedPrivateIp, groups, prefixLists);
                if (started == null) {
                    return;
                }
                int sshHostPort = started.sshHostPort();
                String containerId = started.containerId();
                String vpcAddress = started.vpcAddress();
                if (vpcAddress == null && started.namespace() == null) {
                    // Nothing holds the address, and moments from now this instance will be
                    // reporting its bridge address instead, so the lease would no longer be
                    // findable from the instance at terminate time. Give it back here.
                    vpcNetworkManager.releasePrivateIp(instance.getOwnerId(), region, instance.getSubnetId(), leasedPrivateIp);
                }

                if (isLaunchCancelled(instance)) {
                    failLaunch(instance, leasedPrivateIp);
                    return;
                }

                // Poll until Docker confirms the container is running
                boolean running = false;
                for (int i = 0; i < 30 && !running; i++) {
                    if (isLaunchCancelled(instance)) {
                        failLaunch(instance, leasedPrivateIp);
                        return;
                    }
                    running = lifecycleManager.isContainerRunning(containerId);
                    if (!running) {
                        Thread.sleep(500);
                    }
                }

                if (!running) {
                    LOG.warnv("EC2 instance {0} container {1} did not reach running state", instanceId, containerId);
                    failLaunch(instance, leasedPrivateIp);
                    return;
                }

                if (isLaunchCancelled(instance)) {
                    failLaunch(instance, leasedPrivateIp);
                    return;
                }

                // Discover the container's bridge IP for IMDS registration.
                // Docker can report the container as running before network
                // settings are populated; wait here so IMDS is registered
                // before link-local metadata validation and UserData run.
                String containerIp = started.namespace() == null
                        ? waitForContainerBridgeIp(containerId, instanceId, instance)
                        : started.namespace().transportAddress();
                if (vpcAddress != null && started.namespace() == null) {
                    // The VPC address is the one Floci reports and the one peers in the same VPC
                    // dial. The bridge address still identifies this container to IMDS, because
                    // the default route, and so the source address of its metadata requests, is
                    // the bridge.
                    if (containerIp != null && !containerIp.equals(vpcAddress)) {
                        instance.setImdsSourceIp(containerIp);
                        metadataServer.registerContainer(containerIp, instanceId, instance);
                    }
                    containerIp = vpcAddress;
                }
                if (containerIp != null && !containerIp.isBlank()) {
                    instance.setContainerBridgeIp(containerIp);
                    refreshServiceNetworkIp(instance);
                    if (started.namespace() == null) {
                        exposeReachablePrivateAddress(instance, containerIp,
                                config.services().ec2().awsFaithfulPrivateIp());
                    }
                    metadataServer.registerContainer(containerIp, instanceId, instance);
                }
                else {
                    LOG.warnv("EC2 instance {0} container {1} did not receive a usable bridge IP for IMDS",
                            instanceId, containerId);
                    failLaunch(instance, leasedPrivateIp);
                    return;
                }

                refreshMetadataAddresses(instance, containerId);

                // Set public-facing addresses only for instances due one, by the rule mock instances
                // follow too, or holding an Elastic IP their interface carries, which RunInstances
                // recorded. Private-subnet instances have no public IP/DNS, matching real EC2.
                if (instance.getPublicIpAddress() != null || AutomaticPublicAddress.isDue(instance, false)) {
                    exposeReachablePublicAddress(instance);
                }

                // The launch's volumes are attached by the time a poller sees running, and before UserData.
                if (beforeRunning != null) {
                    try {
                        beforeRunning.run();
                    } catch (Exception e) {
                        LOG.warnv("Error in before-running hook for instance {0}: {1}",
                                instanceId, e.getMessage());
                    }
                }

                // Published before the state flips, so a poller that sees running never sees it without the address.
                if (!markRunning(instance)) {
                    failLaunch(instance, leasedPrivateIp);
                    return;
                }
                persist(instance);
                watchForGuestShutdown(instance, containerId);

                LOG.infov("EC2 instance {0} running in container {1} (SSH host port {2})",
                        instanceId, containerId, String.valueOf(sshHostPort));

                leadOwnNameToPrivateAddress(instance, containerId);

                // IMDS proxy setup is best effort and has its own bounded commands. The instance
                // is already running once Docker has assigned its reachable network address.
                if (started.namespace() == null) {
                    // Created just now, privileged exactly when the operator allows it.
                    configureGuestMetadataEndpoint(containerId, instanceId,
                            metadataHost(started.vpcNetwork(), flociHost), imdsPort,
                            config.services().ec2().allowPrivilegedInstances(), () -> true);
                } else {
                    configureHelperMetadataEndpoint(started.namespace().helperId(), instanceId,
                            metadataHost(started.vpcNetwork(), flociHost), imdsPort);
                }

                // Routes from the subnet's route table, before UserData, which may use them.
                networkReady(instance, false);

                installInstanceConnectTrustAnchor(containerId, instanceId);

                // Publish security-group TCP ingress ports on the host via socat sidecars.
                if (appPorts != null && !appPorts.ports().isEmpty()) {
                    portForwardManager.reconcile(instance, appPorts);
                }

                // Inject SSH public key, if one was provided
                if (publicKey != null && !publicKey.isBlank()) {
                    injectSshKey(containerId, publicKey);
                }
                // sshd runs on every instance regardless of whether a key pair was supplied,
                // matching real AWS AMIs (which start it as part of normal boot, independent of
                // key-pair association) - starting it only when a key was present meant
                // run-instances without --key-name produced a "connection refused" instead of AWS's
                // actual behavior: a running daemon with simply nothing to authenticate against.
                // A systemd guest is the exception: its init starts sshd from the image's own unit,
                // as it does on EC2. A second sshd launched here raced that unit for port 22, and
                // whichever lost left either the unit failed or a daemon outside systemd that a
                // later `systemctl restart ssh` could not replace.
                if (!image.systemd()) {
                    startSshd(containerId, instanceId);
                }

                // Execute UserData
                String userData = instance.getUserData();
                if (userData != null && !userData.isBlank()) {
                    executeUserData(containerId, instanceId, userData, region);
                }

                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    failLaunch(instance, leasedPrivateIp);
                } catch (Exception e) {
                    LOG.warnv("Failed to launch EC2 instance {0}: {1}", instance.getInstanceId(), e.getMessage());
                    // The daemon can disappear between the probe above and any of the calls in
                    // this block. Losing Docker is not the instance's fault, so degrade to a
                    // metadata-only instance; a genuine container failure still fails the launch.
                    if ((firewallManager != null && firewallManager.enabled()) || requestsGpu(instance)
                            || isDockerAvailable()) {
                        failLaunch(instance, leasedPrivateIp);
                    } else {
                        markContainerlessRunning(instance);
                    }
                }
            });
        } catch (RejectedExecutionException e) {
            LOG.warnv("Could not schedule EC2 instance {0} launch because the launch executor is saturated or stopping",
                    instance.getInstanceId());
            failLaunch(instance, leasedPrivateIp);
        }
    }

    private StartedContainer createAndStartContainer(Instance instance, ResolvedAmiImage image, String region,
                                                     String flociHost, int imdsPort, String leasedPrivateIp,
                                                     List<SecurityGroup> groups,
                                                     Map<String, List<String>> prefixLists) {
        String instanceId = instance.getInstanceId();
        String containerName = ContainerStorageHelper.resourceName(config, "ec2", null, instanceId);
        String imdsEndpoint = "http://" + flociHost + ":" + imdsPort;
        String serviceEndpoint = reachableEndpoint.baseUrl();

        return portAllocator.allocateAndStart(
                config.services().ec2().sshPortRangeStart(),
                config.services().ec2().sshPortRangeEnd(), sshHostPort -> {
            if (isLaunchCancelled(instance)) {
                portAllocator.release(sshHostPort);
                return null;
            }
            SecurityGroupFirewallManager.Namespace namespace = null;
            String eniId = null;
            String containerId = null;
            boolean recorded = false;
            try {
                if (firewallManager != null && firewallManager.enabled()) {
                    if (instance.getNetworkInterfaces() == null || instance.getNetworkInterfaces().isEmpty()) {
                        throw new IllegalStateException("EC2 instance has no network interface to protect");
                    }
                    InstanceNetworkInterface eni = instance.getNetworkInterfaces().getFirst();
                    eniId = eni.getNetworkInterfaceId();
                    instance.setLogicalPrivateIpAddress(eni.getPrivateIpAddress());
                    namespace = firewallManager.createNamespace("ec2", instanceId,
                            regionResolver.getAccountId(), region, Optional.empty(), Map.of(22, sshHostPort));
                    firewallManager.register(new SecurityGroupNftCompiler.Endpoint(regionResolver.getAccountId(),
                            region, instance.getVpcId(), eniId, eni.getPrivateIpAddress(), eni.getIpv6Addresses(),
                            namespace.transportAddress(), namespace.transportIpv6Address(),
                            instance.getSecurityGroups().stream().map(g -> g.getGroupId())
                                    .collect(Collectors.toSet()), groups),
                            namespace.helperId(), prefixLists);
                }
                // Created from the image the AMI's tag names locally at this launch, pulled only when missing, as ECS
                // and EMR launch theirs: a worker image rebuilt under the same tag is what the next instance runs,
                // and a pull that moves the tag meanwhile can't change what this one does.
                ResolvedAmiImage launchImage = new ResolvedAmiImage(lifecycleManager.resolveImageForLaunch(
                        containerBuilder.resolveImage(image.dockerImage()), ImagePullPolicy.PREFER_CACHED,
                        image.dockerPlatform()).imageId(), image.guestRuntime(), image.cloudInit(),
                        image.dockerPlatform());
                ContainerSpec spec = buildContainerSpec(containerName, launchImage, region, serviceEndpoint,
                        imdsEndpoint, instanceId, sshHostPort, namespace, instance.getIamInstanceProfileArn() != null,
                        instance.getInstanceType(), instance.getGpuDevices());
                containerId = image.dockerPlatform() == null
                        ? lifecycleManager.create(spec)
                        : lifecycleManager.create(spec, image.dockerPlatform());
                if (!recordCreatedContainer(instance, containerId, sshHostPort)) {
                    lifecycleManager.removeIfExists(containerId);
                    if (namespace != null) {
                        firewallManager.unregister(eniId);
                        lifecycleManager.removeIfExists(namespace.helperId());
                    }
                    portAllocator.release(sshHostPort);
                    return null;
                }
                recorded = true;
                // Join the VPC's Docker network at the address the subnet allocated, before the
                // container starts, so the guest comes up already holding its private IP. The
                // default bridge attachment stays: it is what carries the published SSH host
                // port, which a network mode set at creation time would suppress.
                String vpcNetwork = namespace == null
                        ? vpcNetworkManager.attach(instance.getOwnerId(), region, instance.getVpcId(), instance.getSubnetId(),
                                containerId, leasedPrivateIp).orElse(null)
                        : null;
                String vpcAddress = vpcNetwork != null ? leasedPrivateIp : null;
                lifecycleManager.startCreated(containerId, spec);
                return new StartedContainer(containerId, sshHostPort, vpcAddress, namespace, eniId, vpcNetwork);
            } catch (Exception e) {
                boolean ownsCleanup = !recorded || clearRecordedContainer(instance, containerId, sshHostPort);
                if (!ownsCleanup) {
                    return null;
                }
                if (containerId != null) {
                    lifecycleManager.removeIfExists(containerId);
                }
                if (namespace != null) {
                    if (eniId != null) {
                        firewallManager.unregister(eniId);
                    }
                    lifecycleManager.removeIfExists(namespace.helperId());
                }
                throw e;
            }
        });
    }

    private ContainerSpec buildContainerSpec(String containerName, ResolvedAmiImage image, String region,
                                             String serviceEndpoint, String imdsEndpoint, String instanceId,
                                             int sshHostPort, SecurityGroupFirewallManager.Namespace namespace,
                                             boolean hasInstanceProfile, String instanceType,
                                             List<String> gpuDevices) {
        boolean privileged = namespace == null && config.services().ec2().allowPrivilegedInstances();
        if (image.systemd() && !config.services().ec2().allowPrivilegedInstances()) {
            // RunInstances refuses these images first; this keeps any other caller off the shapes that hand a systemd
            // guest the host, privilege or the host's cgroup tree.
            throw new IllegalStateException("A systemd guest needs floci.services.ec2.allow-privileged-instances");
        }
        // Minimal images keep the historic tail command, while cloud-image AMI guests can boot their init.
        ContainerBuilder.Builder specBuilder = containerBuilder.newContainer(image.dockerImage())
                .withName(containerName)
                .withEmbeddedDns()
                .withDockerNetwork(Optional.empty())
                .withEnv(localAwsEnvironment(region, serviceEndpoint, imdsEndpoint,
                        hasInstanceProfile))
                .withEnv("AWS_EC2_INSTANCE_ID", instanceId)
                .withHostDockerInternalOnLinux()
                .withLogRotation()
                .withLabels(ContainerStorageHelper.resourceIdentityLabels(
                        "ec2", instanceId, regionResolver.getAccountId(), region))
                // Which Floci owns this container, so the startup reconciler cannot reap a
                // sibling emulator's live instances off a shared daemon. See LABEL_OWNER.
                .withLabels(Map.of(LABEL_OWNER, ownerIdentity()))
                // Privileged guest code controls the Docker host, so only an operator's opt-in grants it. IMDS needs
                // none: a network helper sets its link-local address up in the guest's namespace.
                .withPrivileged(privileged)
                .withCmd(image.systemd() ? SYSTEMD_INIT_COMMAND : List.of("tail", "-f", "/dev/null"));
        if (config.services().ec2().instanceResourceLimits() && instanceType != null && !instanceType.isBlank()) {
            Optional<CatalogInstanceType> catalogType = instanceTypeCatalog.find(instanceType);
            if (catalogType.isPresent()) {
                CatalogInstanceType type = catalogType.get();
                specBuilder.withMemoryMb(type.memoryMib);
                specBuilder.withCpuUnits(type.vcpu * 1024);
            } else {
                LOG.debugv("EC2 instance {0} has unknown instance type {1}; launching without resource limits",
                        instanceId, instanceType);
            }
        }
        // The devices RunInstances gave the instance, not a fresh choice. Docker keeps the device
        // request with the container, so a stopped instance started again, or a rebooted one, comes
        // back with the same GPUs.
        gpuResolver.applyTo(specBuilder, instanceType, gpuDevices);
        if (namespace == null) {
            specBuilder.withPortBinding(22, sshHostPort);
        } else {
            specBuilder.withNetworkMode("container:" + namespace.helperId());
            specBuilder.withLabels(Map.of(ContainerStorageHelper.SECURITY_GROUP_WORKLOAD_LABEL, "true"));
        }
        if (image.systemd()) {
            applySystemdCgroup(specBuilder, privileged);
            specBuilder
                    .withEnv("container", "docker")
                    .withMount(new Mount().withType(MountType.TMPFS).withTarget("/run"))
                    .withMount(new Mount().withType(MountType.TMPFS).withTarget("/run/lock"));
            // Privileged guests can see the host's virtual consoles. Mask those device paths
            // so a guest getty cannot hang up a host session, and leave pseudo-terminals available.
            specBuilder.withReadOnlyBind("/dev/null", "/dev/console");
            for (int tty = 0; tty < 64; tty++) {
                specBuilder.withReadOnlyBind("/dev/null", "/dev/tty" + tty);
            }
            // The guest shares the Docker host's kernel but ships none of its modules, so
            // `modprobe br_netfilter` (Kubernetes node setup) fails with "not found" even
            // when the module is built in. Only the running kernel's directory is bound: the
            // guest's dpkg owns the rest of /lib/modules, and a read-only bind of the whole
            // tree breaks apt-get upgrade, DKMS and linux-modules-extra.
            String kernelVersion = hostKernelVersion();
            if (kernelVersion != null) {
                String modules = "/lib/modules/" + kernelVersion;
                specBuilder.withReadOnlyBind(modules, modules);
            }
        }
        return specBuilder.build();
    }

    /** The Docker daemon's kernel version, or null when it cannot be read (the modules bind is then skipped). */
    private String hostKernelVersion() {
        try {
            String version = dockerClient.infoCmd().exec().getKernelVersion();
            if (version != null && !version.isBlank()) {
                return version;
            }
        } catch (Exception e) {
            LOG.debugv("Could not read the Docker host''s kernel version: {0}", e.getMessage());
        }
        LOG.warn("Docker host kernel version unknown; systemd guest launches without /lib/modules");
        return null;
    }

    /**
     * The cgroup setup a systemd guest boots with. A privileged guest gets a private cgroup namespace,
     * as kind gives its nodes: Docker mounts that namespace's cgroupfs read-write for a privileged
     * container, so the guest's systemd owns its own subtree. With the host namespace and the host's
     * {@code /sys/fs/cgroup} bound in, every guest's systemd managed the same tree, so two Kubernetes
     * nodes shared one {@code kubepods.slice} and each kubelet tore down the other's pod sandboxes.
     *
     * <p>A guest under security-group enforcement runs unprivileged, and Docker mounts an unprivileged
     * container's private cgroupfs read-only, where systemd cannot create its slices. That guest keeps
     * the host namespace and the read-write bind it booted with before, and with it the shared tree.
     */
    static void applySystemdCgroup(ContainerBuilder.Builder spec, boolean privileged) {
        if (privileged) {
            spec.withCgroupnsMode("private");
        } else {
            spec.withCgroupnsMode("host").withBind("/sys/fs/cgroup", "/sys/fs/cgroup");
        }
    }

    private GuestExitWatch replaceGuestExitWatch(Instance instance, String containerId) {
        GuestExitWatch watch = new GuestExitWatch(instance, containerId);
        guestExitWatches.put(containerId, watch);
        return watch;
    }

    private void watchForGuestShutdown(Instance instance, String containerId) {
        replaceGuestExitWatch(instance, containerId).arm();
    }

    private final class GuestExitWatch {
        private final Instance instance;
        private final String containerId;
        private boolean inspectionFailed;

        private GuestExitWatch(Instance instance, String containerId) {
            this.instance = instance;
            this.containerId = containerId;
        }

        private boolean isCurrent() {
            if (guestExitWatches.get(containerId) != this) {
                return false;
            }
            synchronized (instance) {
                if (containerId.equals(instance.getDockerContainerId()) && "running".equals(stateName(instance))) {
                    return true;
                }
            }
            guestExitWatches.remove(containerId, this);
            return false;
        }

        private void arm() {
            if (isCurrent()) {
                ContainerExitWatcher.watch(dockerClient, lifecycleManager.getStreamingDockerClient(), containerId,
                        this::onExit);
            }
        }

        private void recoverAfterRestartError(String previousStart, long graceDeadlineMillis, long delayMillis) {
            if (executor.isShutdown() || !isCurrent()) {
                return;
            }
            boolean ready = false;
            try {
                InspectContainerResponse.ContainerState state = dockerClient.inspectContainerCmd(containerId).exec().getState();
                inspectionFailed = false;
                if (state != null) {
                    String lastStart = state.getStartedAt();
                    boolean startedAgain = previousStart != null && lastStart != null && !previousStart.equals(lastStart);
                    // A running container with the old start time may still be handling Docker's stop signal.
                    boolean graceElapsed = clock.millis() >= graceDeadlineMillis;
                    ready = startedAgain || (graceElapsed && Boolean.TRUE.equals(state.getRunning()));
                }
            } catch (NotFoundException gone) {
                guestExitWatches.remove(containerId, this);
                return;
            } catch (RuntimeException e) {
                if (!inspectionFailed) {
                    LOG.warnv(e, "Could not inspect EC2 container {0} after its reboot failed; retrying", containerId);
                    inspectionFailed = true;
                }
            }
            if (ready) {
                arm();
                return;
            }
            long remainingGraceMillis = graceDeadlineMillis - clock.millis();
            long pollDelayMillis = remainingGraceMillis > 0 ? Math.min(delayMillis, remainingGraceMillis) : delayMillis;
            long nextDelayMillis = Math.min(delayMillis * 2, MAX_REBOOT_PROBE_DELAY_MILLIS);
            CompletableFuture.delayedExecutor(pollDelayMillis, TimeUnit.MILLISECONDS, retryExecutor)
                    .execute(() -> recoverAfterRestartError(previousStart, graceDeadlineMillis, nextDelayMillis));
        }

        private void onExit(int exitCode) {
            if (!isCurrent()) {
                return;
            }
            // Only a container Docker reports stopped is a shutdown; one running again after a reboot is
            // not. The watch has reported its one exit, so a failed inspect is tried again, not dropped.
            ContainerLiveness liveness = lifecycleManager.probeContainer(containerId);
            for (int attempt = 1; liveness == ContainerLiveness.UNKNOWN && attempt < EXIT_PROBE_ATTEMPTS; attempt++) {
                if (!pause(EXIT_PROBE_FIRST_RETRY_MILLIS << (attempt - 1))) {
                    return;
                }
                liveness = lifecycleManager.probeContainer(containerId);
            }
            if (liveness != ContainerLiveness.NOT_RUNNING) {
                if (liveness == ContainerLiveness.UNKNOWN) {
                    LOG.warnv("EC2 instance {0}: Docker could not confirm its container {1} stopped after it "
                            + "exited, so a shutdown from its guest is not applied", instance.getInstanceId(), containerId);
                }
                return;
            }
            if (!guestExitWatches.remove(containerId, this)) {
                return;
            }
            LOG.infov("EC2 instance {0} shut down from its guest (container exit code {1})",
                    instance.getInstanceId(), String.valueOf(exitCode));
            try {
                guestShutdownHandler.accept(instance);
            } catch (Exception e) {
                LOG.warnv("Could not apply the shutdown behavior of EC2 instance {0}: {1}",
                        instance.getInstanceId(), e.getMessage());
            }
        }
    }

    /** Called when an instance's guest shuts itself down, so its shutdown behavior can be applied. */
    void setGuestShutdownHandler(Consumer<Instance> guestShutdownHandler) {
        this.guestShutdownHandler = guestShutdownHandler;
    }

    void setPersister(Consumer<Instance> persister) {
        this.persister = persister;
    }

    /** Told when an instance's network namespace comes up and when it goes. */
    interface NamespaceListener {

        /**
         * The namespace is up: at launch, before user data runs; when the instance starts again; after a reboot.
         *
         * @param mayHoldRoutes whether the namespace may hold routes Floci set before (a firewall helper's, which
         *     outlives the workload), rather than being new
         */
        void namespaceReady(Instance instance, boolean mayHoldRoutes);

        /** The instance stopped (its state stored), so it no longer runs in its namespace. */
        void namespaceGone(Instance instance);

        /** The instance's container is about to restart (a reboot): its namespace goes, and a new one comes up. */
        default void namespaceRestarting(Instance instance) {
        }
    }

    void setNamespaceListener(NamespaceListener namespaceListener) {
        this.namespaceListener = namespaceListener;
    }

    private void networkReady(Instance instance, boolean mayHoldRoutes) {
        NamespaceListener listener = namespaceListener;
        if (listener == null) {
            return;
        }
        try {
            listener.namespaceReady(instance, mayHoldRoutes);
        } catch (Exception e) {
            LOG.warnv("Error preparing the network of EC2 instance {0}: {1}", instance.getInstanceId(), e.getMessage());
        }
    }

    private void networkRestarting(Instance instance) {
        NamespaceListener listener = namespaceListener;
        if (listener == null) {
            return;
        }
        try {
            listener.namespaceRestarting(instance);
        } catch (Exception e) {
            LOG.warnv("Error releasing the network of EC2 instance {0}: {1}", instance.getInstanceId(), e.getMessage());
        }
    }

    private void networkGone(Instance instance) {
        NamespaceListener listener = namespaceListener;
        if (listener == null) {
            return;
        }
        try {
            listener.namespaceGone(instance);
        } catch (Exception e) {
            LOG.warnv("Error releasing the network of EC2 instance {0}: {1}", instance.getInstanceId(), e.getMessage());
        }
    }

    /** Whether {@code containerId} runs in a firewall helper's namespace; true when that can't be told. */
    private boolean isProtected(String containerId) {
        try {
            return namespaceOwnerId(dockerClient.inspectContainerCmd(containerId).exec()) != null;
        } catch (Exception e) {
            return true;
        }
    }

    /**
     * The host names (or addresses) at which {@code instance} reaches Floci: its metadata endpoint's host, Floci's
     * address on the Docker host, and its AWS service endpoint's host, as the instance's own environment names them.
     * They are resolved in the instance's namespace, where they may mean something else than in Floci's.
     */
    List<String> flociHosts(Instance instance) {
        Set<String> hosts = new LinkedHashSet<>();
        hosts.add(dockerHostResolver.resolve());
        try {
            hosts.add(URI.create(reachableEndpoint.baseUrl()).getHost());
        } catch (RuntimeException e) {
            // A service endpoint that isn't a URI is no host to resolve; the guard fails closed on what is left blank.
            hosts.add("");
        }
        if (instance.getDockerContainerId() != null) {
            hosts.add(metadataHost(instance, instance.getDockerContainerId()));
        }
        return hosts.stream().map(host -> host == null ? "" : host).toList();
    }

    /**
     * Runs {@code script} in {@code instance}'s network namespace (its firewall helper's, when security groups are
     * enforced), through {@link SecurityGroupFirewallManager#runInNamespace}.
     *
     * @return the result, or empty for an instance without a container, or when Floci has no firewall manager
     */
    Optional<ContainerExec.Result> runInNetworkNamespace(Instance instance, String script, int timeoutSeconds) {
        if (firewallManager == null || instance.getDockerContainerId() == null) {
            return Optional.empty();
        }
        ProtectedNamespace namespace = protectedNamespace(instance);
        String owner = namespace != null ? namespace.helperId() : instance.getDockerContainerId();
        return Optional.of(firewallManager.runInNamespace(owner, script, timeoutSeconds));
    }

    /**
     * Writes the instance's current state, and narrows the window in which an older state can be
     * the last one the store commits. A store may take its snapshot of the instance before it
     * commits it, as the write-ahead log does, so a slow writer can commit an older state after a
     * newer one. When the state moved on while a write was in flight the instance is written
     * again, without a lock around the store.
     *
     * <p>This is a mitigation, not an ordering guarantee. The check and the corrective write are not
     * atomic with the store's commit, and they cover only the writes made here: those the request
     * threads make through the service are not covered.
     *
     * <p>A write that fails is retried a few times before it is reported.
     */
    private void persist(Instance instance) {
        for (int attempt = 1; attempt <= PERSIST_ATTEMPTS; attempt++) {
            String writing = stateName(instance);
            try {
                persister.accept(instance);
            } catch (RuntimeException e) {
                LOG.warnv(e, "Could not persist the state of EC2 instance {0} (attempt {1} of {2})",
                        instance.getInstanceId(), attempt, PERSIST_ATTEMPTS);
                if (!pause(PERSIST_RETRY_MILLIS)) {
                    return;
                }
                continue;
            }
            if (writing.equals(stateName(instance))) {
                return;
            }
        }
        LOG.errorv("Could not confirm that the current state of EC2 instance {0} reached the store; "
                + "a later write or the next start will correct it", instance.getInstanceId());
    }

    private static String stateName(Instance instance) {
        InstanceState state = instance.getState();
        return state == null ? "" : state.getName();
    }

    /** Sleeps; false when the thread was interrupted, which also restores its interrupt flag. */
    private static boolean pause(long millis) {
        try {
            Thread.sleep(millis);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void failLaunch(Instance instance) {
        failLaunch(instance, instance.getPrivateIpAddress());
    }

    /**
     * Ends a launch that never reached RUNNING.
     *
     * <p>The private address was leased before the container existed, and {@link #terminate}, the
     * only other place it is given back, is not on this path: an instance that fails here is
     * already terminated, so nothing terminates it again and the lease would be held for the life
     * of the process. Detaching first is what makes the release safe; Docker keeps the address
     * reserved while the endpoint stands, and would refuse the next launch handed the same one.
     */
    private void failLaunch(Instance instance, String leasedPrivateIp) {
        String containerId;
        int sshHostPort;
        String containerIp;
        boolean alreadyCleaned;
        synchronized (instance) {
            // A launch cancelled after its address was published must not keep it.
            instance.setPublicIpAddress(null);
            instance.setPublicDnsName(null);
            alreadyCleaned = isLaunchCancelledState(instance)
                    && instance.getDockerContainerId() == null
                    && instance.getSshHostPort() <= 0
                    && (instance.getContainerBridgeIp() == null || instance.getContainerBridgeIp().isBlank());
            instance.markTerminated(clock.millis());
            containerId = instance.getDockerContainerId();
            sshHostPort = instance.getSshHostPort();
            containerIp = instance.getContainerBridgeIp();
            instance.setDockerContainerId(null);
            instance.setSshHostPort(0);
            instance.setContainerBridgeIp(null);
            instance.setServiceNetworkIp(null);
            serviceNetworkRetries.remove(instance.getInstanceId());
            serviceNetworkLookups.remove(instance.getInstanceId());
        }
        persist(instance);
        if (alreadyCleaned) {
            cleanupStep(instance, "GPU devices", () -> releaseGpuDevicesAtTheEnd(instance));
            return;
        }
        try {
            vpcNetworkManager.detach(instance.getOwnerId(), instance.getRegion(), instance.getVpcId(), containerId);
            vpcNetworkManager.releasePrivateIp(instance.getOwnerId(), instance.getRegion(), instance.getSubnetId(), leasedPrivateIp);
        } catch (Exception e) {
            LOG.warnv("Error releasing the VPC address of failed EC2 launch {0}: {1}",
                    instance.getInstanceId(), e.getMessage());
        }
        try {
            portForwardManager.unpublishAll(instance);
        } catch (Exception e) {
            LOG.warnv("Error removing EC2 port forwards during failed launch of {0}: {1}",
                    instance.getInstanceId(), e.getMessage());
        }
        if (containerId != null) {
            try {
                lifecycleManager.removeIfExists(containerId);
            } catch (Exception e) {
                LOG.warnv("Error removing failed EC2 container {0}: {1}", containerId, e.getMessage());
            }
        }
        cleanupStep(instance, "GPU devices", () -> releaseGpuDevicesAtTheEnd(instance));
        if (firewallManager != null && firewallManager.enabled()
                && instance.getNetworkInterfaces() != null && !instance.getNetworkInterfaces().isEmpty()) {
            firewallManager.unregister(instance.getNetworkInterfaces().getFirst().getNetworkInterfaceId());
        }
        if (sshHostPort > 0) {
            portAllocator.release(sshHostPort);
        }
        metadataServer.unregisterInstance(instance);
        if (containerIp != null && !containerIp.isBlank()) {
            try {
                metadataServer.unregisterContainer(containerIp, instance);
            } catch (Exception e) {
                LOG.warnv("Error unregistering failed EC2 instance {0}: {1}", instance.getInstanceId(), e.getMessage());
            }
        }
    }

    /**
     * Cancels a pending asynchronous launch. Returns {@code false} only when the instance reached
     * running state while the caller was waiting, in which case it must not be torn down as a timeout.
     *
     * <p>The terminal state is established atomically before cleanup. The launch worker checks that
     * state between phases, and {@link #recordCreatedContainer(Instance, String, int)} rejects and
     * removes a container whose blocking Docker create call returns after cancellation. A timed-out
     * CloudFormation waiter therefore cannot leave a late worker able to transition the instance to
     * running.</p>
     */
    boolean cancelLaunch(Instance instance) {
        synchronized (instance) {
            String state = instance.getState() != null ? instance.getState().getName() : null;
            if ("running".equals(state)) {
                return false;
            }
            instance.markTerminated(clock.millis());
        }
        failLaunch(instance);
        return true;
    }

    private static boolean isLaunchCancelled(Instance instance) {
        synchronized (instance) {
            return isLaunchCancelledState(instance);
        }
    }

    private static boolean markRunning(Instance instance) {
        synchronized (instance) {
            if (isLaunchCancelledState(instance)) {
                return false;
            }
            instance.setState(InstanceState.running());
            return true;
        }
    }

    private static boolean recordCreatedContainer(Instance instance, String containerId, int sshHostPort) {
        synchronized (instance) {
            if (isLaunchCancelledState(instance)) {
                return false;
            }
            instance.setSshHostPort(sshHostPort);
            instance.setDockerContainerId(containerId);
            return true;
        }
    }

    private static boolean clearRecordedContainer(Instance instance, String containerId, int sshHostPort) {
        synchronized (instance) {
            if (!Objects.equals(containerId, instance.getDockerContainerId())
                    || sshHostPort != instance.getSshHostPort()) {
                return false;
            }
            instance.setDockerContainerId(null);
            instance.setSshHostPort(0);
            return true;
        }
    }

    private static boolean isLaunchCancelledState(Instance instance) {
        String state = instance.getState() != null ? instance.getState().getName() : null;
        return "shutting-down".equals(state) || "terminated".equals(state);
    }

    private record StartedContainer(String containerId, int sshHostPort, String vpcAddress,
                                    SecurityGroupFirewallManager.Namespace namespace, String eniId, String vpcNetwork) {
    }

    /**
     * Where the instance's link-local IMDS proxy sends requests: Floci's address on the instance's VPC network when
     * Floci is on it, so IMDS sees the instance's own address there and answers for it, even with a docker host
     * override (a name or address other hosts reach Floci by, through which the request would come from the Docker
     * host, or which the guest resolves to something else). Otherwise {@code flociHost}.
     */
    private String metadataHost(String vpcNetwork, String flociHost) {
        return dockerHostResolver.attachedAddressOn(vpcNetwork).orElse(flociHost);
    }

    /**
     * As above, for an instance started again: its VPC's network when its container is on it, as it is when the
     * launch joined it. One the launch left on the bridge keeps {@code resolve()}, which it reaches.
     */
    private String metadataHost(Instance instance, String containerId) {
        String vpcNetwork = instance.getVpcId() == null ? null : vpcNetworkManager.networkNameFor(
                        instance.getOwnerId(), instance.getRegion(), instance.getVpcId())
                .filter(network -> isOnNetwork(containerId, network)).orElse(null);
        return metadataHost(vpcNetwork, dockerHostResolver.resolve());
    }

    /**
     * The address {@code instance} reaches Floci at, as its IMDS relay dials it ({@link #metadataHost(Instance,
     * String)}), or the Docker host for an instance without a container.
     */
    String flociHostFor(Instance instance) {
        String containerId = instance.getDockerContainerId();
        if (containerId == null) {
            return dockerHostResolver.resolve();
        }
        // An instance whose security groups are enforced joined its firewall helper's namespace: the helper holds
        // the network attachments, as at launch.
        ProtectedNamespace namespace = protectedNamespace(instance);
        return metadataHost(instance, namespace != null ? namespace.helperId() : containerId);
    }

    /** Whether the container is attached to {@code network}; false when it can't be inspected. */
    private boolean isOnNetwork(String containerId, String network) {
        try {
            return attachments(containerId).containsKey(network);
        } catch (RuntimeException e) {
            LOG.warnv("Could not read the networks of EC2 container {0}; its IMDS proxy dials the docker host: {1}",
                    containerId, e.getMessage());
            return false;
        }
    }

    /** The container's network attachments by network name, as Docker reports them; empty when it gives none. */
    private Map<String, ContainerNetwork> attachments(String containerId) {
        InspectContainerResponse inspect = dockerClient.inspectContainerCmd(containerId).exec();
        return inspect.getNetworkSettings() == null || inspect.getNetworkSettings().getNetworks() == null
                ? Map.of() : inspect.getNetworkSettings().getNetworks();
    }

    /**
     * Reports whether a Docker daemon is reachable, logging the transition in each
     * direction once rather than on every launch.
     */
    public boolean isDockerAvailable() {
        try {
            dockerClient.pingCmd().exec();
            if (dockerUnavailableLogged) {
                dockerUnavailableLogged = false;
                LOG.info("Docker daemon is reachable again; new EC2 instances get a backing container.");
            }
            return true;
        } catch (Exception e) {
            if (!dockerUnavailableLogged) {
                dockerUnavailableLogged = true;
                LOG.warnv("No Docker daemon is reachable from Floci ({0}). EC2 instances are emulated as "
                        + "metadata only: they reach running and honour stop, start and terminate, but have "
                        + "no backing container, so SSH, UserData and SSM command execution stay unavailable "
                        + "until a daemon is reachable.", e.getMessage());
            }
            return false;
        }
    }

    /** Whether the instance's container is due GPUs, counting a type its launch would refuse as one. */
    private boolean requestsGpu(Instance instance) {
        try {
            return gpuResolver.requestsGpu(instance.getInstanceType());
        } catch (AwsException refused) {
            LOG.debugv("EC2 instance {0} asks for GPUs Floci cannot give: {1}",
                    instance.getInstanceId(), refused.getMessage());
            return true;
        }
    }

    /**
     * Brings an instance to running with no container behind it. Stop, start, terminate and
     * reboot already handle a null container id, so the rest of the lifecycle keeps working.
     */
    private void markContainerlessRunning(Instance instance) {
        if (markRunning(instance)) {
            persist(instance);
            LOG.infov("EC2 instance {0} is running without a backing container (no Docker daemon reachable)",
                    instance.getInstanceId());
        }
    }

    /**
     * Synchronous stop for emulator shutdown: tears down the port-forward sidecars and
     * stops the container with a short timeout so N instances cannot exhaust the SIGTERM
     * grace window. Unlike {@link #stop}, runs on the caller's thread (the async executor
     * would be abandoned mid-flight during shutdown) and leaves state handling to the caller.
     */
    public void stopForShutdown(Instance instance) {
        String containerId = instance.getDockerContainerId();
        if (containerId == null) {
            return;
        }
        guestExitWatches.remove(containerId);
        portForwardManager.unpublishAll(instance);
        try {
            dockerClient.stopContainerCmd(containerId).withTimeout(5).exec();
            metadataServer.suspendDns(instance);
        } catch (NotFoundException | NotModifiedException ignored) {
            // The workload is confirmed absent or already stopped.
            metadataServer.suspendDns(instance);
        } catch (Exception e) {
            LOG.warnv("Error stopping EC2 container {0} on shutdown: {1}", containerId, e.getMessage());
        }
    }

    private void submitLifecycleOperation(String containerId, Runnable operation) {
        synchronized (lifecycleOperations) {
            CompletableFuture<Void> previous = lifecycleOperations.getOrDefault(containerId,
                    CompletableFuture.completedFuture(null));
            CompletableFuture<Void> completed = new CompletableFuture<>();
            lifecycleOperations.put(containerId, completed);
            previous.whenComplete((ignored, priorFailure) -> {
                try {
                    executor.submit(() -> {
                        try {
                            operation.run();
                        } finally {
                            lifecycleOperations.remove(containerId, completed);
                            completed.complete(null);
                        }
                    });
                } catch (RuntimeException failure) {
                    lifecycleOperations.remove(containerId, completed);
                    completed.completeExceptionally(failure);
                    LOG.warnv(failure, "Could not schedule lifecycle operation for EC2 container {0}", containerId);
                }
            });
        }
    }

    /**
     * Gracefully stops a running container (30 second timeout then SIGKILL).
     * Updates instance state through stopping → stopped.
     */
    public void stop(Instance instance) {
        String containerId = instance.getDockerContainerId();
        if (containerId == null) {
            instance.setState(InstanceState.stopped());
            return;
        }
        InstanceState stopping = InstanceState.stopping();
        instance.setState(stopping);
        guestExitWatches.remove(containerId);
        submitLifecycleOperation(containerId, () -> stopContainer(instance, containerId, stopping));
    }

    /**
     * Stops an instance left in the state {@code stopping} by a stop that may have ended without settling it. Does
     * nothing once the instance has left that state, such as for a termination or another start.
     */
    void settleStop(Instance instance, InstanceState stopping) {
        String containerId = instance.getDockerContainerId();
        if (containerId == null) {
            instance.compareAndSetState(stopping, InstanceState.stopped());
            return;
        }
        submitLifecycleOperation(containerId, () -> {
            if (instance.getState() == stopping) {
                stopContainer(instance, containerId, stopping);
            }
        });
    }

    private void stopContainer(Instance instance, String containerId, InstanceState stopping) {
        // Sidecars forward to the container's current IP, which Docker reassigns on the
        // next start; tear them down so no forward is left pointing at a stale address.
        portForwardManager.unpublishAll(instance);
        try {
            dockerClient.stopContainerCmd(containerId).withTimeout(30).exec();
            metadataServer.suspendDns(instance);
        } catch (NotFoundException | NotModifiedException ignored) {
            // The workload is confirmed absent or already stopped.
            metadataServer.suspendDns(instance);
        } catch (Exception e) {
            LOG.warnv("Error stopping EC2 container {0}: {1}", containerId, e.getMessage());
        }
        if (instance.compareAndSetState(stopping, InstanceState.stopped())) {
            persist(instance);
            networkGone(instance);
        }
    }

    /**
     * Starts a previously stopped container.
     * Updates instance state through pending → running.
     */
    public void start(Instance instance) {
        start(instance, null);
    }

    /**
     * Whether Docker confirms the instance's container exists and is stopped: false when it runs, is gone, or Docker
     * can't say. {@link ContainerLifecycleManager#probeContainer} reads a container that is gone as stopped too.
     */
    boolean containerStopped(Instance instance) {
        String containerId = instance.getDockerContainerId();
        if (containerId == null) {
            return false;
        }
        try {
            return Boolean.FALSE.equals(dockerClient.inspectContainerCmd(containerId).exec().getState().getRunning());
        } catch (NotFoundException e) {
            return false;
        } catch (RuntimeException e) {
            LOG.warnv("Could not tell whether EC2 instance {0}''s container is stopped: {1}", instance.getInstanceId(),
                    e.getMessage());
            return false;
        }
    }

    /**
     * Starts a previously stopped container, executing postStart once the container is running.
     */
    public void start(Instance instance, Runnable postStart) {
        start(instance, postStart, null);
    }

    /**
     * As above; {@code onFailedStart} runs when the container does not start and the instance is back to stopped,
     * before it is stored, so the caller can take back what it changed for the start.
     */
    public void start(Instance instance, Runnable postStart, Runnable onFailedStart) {
        String containerId = instance.getDockerContainerId();
        if (containerId == null) {
            instance.setState(InstanceState.running());
            if (postStart != null) {
                postStart.run();
            }
            return;
        }
        String accountId = instance.getOwnerId() != null ? instance.getOwnerId() : regionResolver.getAccountId();
        InstanceState pending = InstanceState.pending();
        instance.setState(pending);
        submitLifecycleOperation(containerId, () -> RequestScopes.runAs(accountId, instance.getRegion(), () -> {
            if (isLaunchCancelled(instance)) {
                return;
            }
            boolean setUpMetadataEndpoint = false;
            // A firewall helper's namespace outlives the workload, routes and all.
            boolean helperNamespace = false;
            boolean confirmedRunning = false;
            DnsSuspension dnsSuspension = metadataServer.suspendDns(instance);
            String protectedMetadataAddress = null;
            boolean retainedMetadataRegistration = false;
            try {
                String instanceId = instance.getInstanceId();
                ProtectedNamespace namespace = protectedNamespace(instance);
                helperNamespace = namespace != null;
                if (namespace != null) {
                    // The helper survives a workload stop. Migrate its old TCP/80 listener before
                    // a restarted guest can bind a wildcard HTTP server during boot.
                    protectedMetadataAddress = namespace.transportAddress();
                    retainedMetadataRegistration = metadataServer.registeredContainer(protectedMetadataAddress)
                            .filter(registered -> registered == instance).isPresent();
                    metadataServer.registerContainer(protectedMetadataAddress, instanceId, instance);
                    configureHelperMetadataEndpoint(namespace.helperId(), instanceId,
                            dockerHostResolver.resolve(), config.services().ec2().imdsPort());
                }
                dockerClient.startContainerCmd(containerId).exec();
                boolean running = false;
                for (int i = 0; i < 20 && !running; i++) {
                    running = lifecycleManager.isContainerRunning(containerId);
                    if (!running) {
                        Thread.sleep(500);
                    }
                }
                confirmedRunning = running;
                // A protected workload shares the helper's namespace, so it has no Docker network
                // attachment of its own to rediscover: the helper keeps the transport address
                // across the workload's stop/start, exactly as launch used it.
                String containerIp = namespace == null
                        ? waitForContainerBridgeIp(containerId, instanceId)
                        : namespace.transportAddress();
                if (containerIp != null && !containerIp.isBlank()) {
                    instance.setContainerBridgeIp(containerIp);
                    refreshServiceNetworkIp(instance);
                    if (namespace == null) {
                        exposeReachablePrivateAddress(instance, containerIp,
                                config.services().ec2().awsFaithfulPrivateIp());
                    }
                    // Docker hands out a new bridge IP on restart, so the previously reported
                    // public address can now point at another container entirely. An address the
                    // stop left in place is an Elastic IP's; a released automatic one is replaced
                    // only when the shared rule allows it.
                    if (instance.getPublicIpAddress() != null || AutomaticPublicAddress.isDue(instance, true)) {
                        exposeReachablePublicAddress(instance);
                    }
                    if (namespace == null) {
                        metadataServer.registerContainer(containerIp, instanceId, instance);
                    }
                    refreshImdsSourceRegistration(instance, containerId, containerIp);
                    refreshMetadataAddresses(instance, containerId);
                    // A plain restart loses its link-local address; a protected helper was
                    // prepared before starting the workload.
                    setUpMetadataEndpoint = namespace == null;
                }
            } catch (InterruptedException e) {
                settleFailedStart(instance, pending, onFailedStart);
                rollbackProtectedMetadataRegistration(instance, protectedMetadataAddress, retainedMetadataRegistration);
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                LOG.warnv("Error starting EC2 container {0}: {1}", containerId, e.getMessage());
                settleFailedStart(instance, pending, onFailedStart);
                rollbackProtectedMetadataRegistration(instance, protectedMetadataAddress, retainedMetadataRegistration);
                return;
            }
            InstanceState running = InstanceState.running();
            if (!instance.compareAndSetState(pending, running)) {
                rollbackProtectedMetadataRegistration(instance, protectedMetadataAddress, retainedMetadataRegistration);
                return;
            }
            if (confirmedRunning) {
                metadataServer.resumeDns(instance, dnsSuspension);
            }
            persist(instance);
            watchForGuestShutdown(instance, containerId);
            networkReady(instance, helperNamespace);
            if (postStart != null) {
                try {
                    postStart.run();
                } catch (Exception e) {
                    LOG.warnv("Error in post-start hook for instance {0}: {1}",
                            instance.getInstanceId(), e.getMessage());
                }
            }
            setUpGuestWhileRunning(instance, containerId, running, setUpMetadataEndpoint);
        }));
    }

    /** Leaves an instance whose container did not start stopped, unless something moved it on meanwhile. */
    private void settleFailedStart(Instance instance, InstanceState pending, Runnable onFailedStart) {
        if (instance.compareAndSetState(pending, InstanceState.stopped())) {
            if (onFailedStart != null) {
                onFailedStart.run();
            }
            persist(instance);
        }
    }

    private void rollbackProtectedMetadataRegistration(Instance instance, String address, boolean retained) {
        if (address == null || retained) {
            return;
        }
        metadataServer.rollbackContainerRegistration(address, instance);
    }

    /**
     * Brings up what a restarted container lost, as its boot would on EC2: its own host name's private address, the
     * link-local IMDS endpoint when {@code setUpMetadataEndpoint}, and sshd, which a minimal guest has no init to
     * start (a systemd guest starts it from the image's own unit, as at launch).
     *
     * <p>Best effort with its own bounded commands, as at launch, and off the container's lifecycle
     * queue: a slow setup holds neither the instance pending nor a stop queued behind this start.
     * It goes ahead only while {@code running} is still the instance's state, so a stop, terminate
     * or later start makes it stand down; an exec against a container already stopped just fails.
     *
     * <p>Not on {@link #executor}: the start runs on one of its workers, and its backpressure
     * blocks a submitter while the queue is full, so with every worker submitting nothing would
     * drain it. A setup waits for a free slot on its own virtual thread, holding no lifecycle worker,
     * and stands down if the instance left {@code running} meanwhile.
     */
    private void setUpGuestWhileRunning(Instance instance, String containerId, InstanceState running,
                                        boolean setUpMetadataEndpoint) {
        String instanceId = instance.getInstanceId();
        BooleanSupplier stillRunning = () -> instance.getState() == running;
        try {
            Thread.ofVirtual().name("ec2-guest-setup-" + instanceId).start(() -> {
                try {
                    guestSetupSlots.acquire();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    LOG.warnv("Gave up the guest setup of EC2 instance {0} while waiting for a slot", instanceId);
                    return;
                }
                try {
                    if (!stillRunning.getAsBoolean()) {
                        return;
                    }
                    leadOwnNameToPrivateAddress(instance, containerId);
                    if (setUpMetadataEndpoint) {
                        // A container keeps the privilege it was created with, which an earlier Floci decided.
                        configureGuestMetadataEndpoint(containerId, instanceId,
                                metadataHost(instance, containerId), config.services().ec2().imdsPort(),
                                runsPrivileged(containerId), stillRunning);
                    }
                    if (stillRunning.getAsBoolean() && !runsSystemd(containerId)) {
                        startSshd(containerId, instanceId);
                    }
                } catch (RuntimeException e) {
                    LOG.warnv("Could not set up EC2 instance {0} after its container started: {1}",
                            instanceId, e.getMessage());
                } finally {
                    guestSetupSlots.release();
                }
            });
        } catch (RuntimeException e) {
            LOG.warnv("Could not schedule the guest setup of EC2 instance {0}: {1}", instanceId, e.getMessage());
        }
    }

    /** Whether the container was created with the systemd guest runtime, whose init owns sshd. */
    private boolean runsSystemd(String containerId) {
        ContainerConfig containerConfig = dockerClient.inspectContainerCmd(containerId).exec().getConfig();
        return containerConfig != null && containerConfig.getCmd() != null
                && isSystemdInitCommand(Arrays.asList(containerConfig.getCmd()));
    }

    /**
     * The current systemd command, or the bare {@code /sbin/init} one that a container created before the shared-mount
     * wrapper still carries.
     */
    static boolean isSystemdInitCommand(List<String> command) {
        return SYSTEMD_INIT_COMMAND.equals(command) || (!command.isEmpty() && "/sbin/init".equals(command.getFirst()));
    }

    /** Setup slots not held by a running guest setup; all are free once every setup has finished. */
    int freeGuestSetupSlots() {
        return guestSetupSlots.availablePermits();
    }

    /** The setup slots themselves, so a test can hold them all as a burst of slow setups would. */
    Semaphore guestSetupSlots() {
        return guestSetupSlots;
    }

    ContainerLiveness probeContainer(String containerId) {
        if (containerId == null || containerId.isBlank()) {
            return ContainerLiveness.NOT_RUNNING;
        }
        return lifecycleManager.probeContainer(containerId);
    }

    boolean isContainerRunning(String containerId) {
        return probeContainer(containerId) == ContainerLiveness.RUNNING;
    }

    /**
     * Removes EC2 instance containers this Floci left behind on a previous run.
     *
     * <p>{@link #terminate} removes the container asynchronously after flipping the record to
     * {@code shutting-down}, and {@code launch} persists the container id only once Docker has
     * created it. A process killed across either edge — SIGKILL, OOM, {@code docker kill} — leaves
     * a container on the daemon that no surviving record refers to, so nothing on the next run
     * would ever collect it. {@code Ec2Service.stopManagedContainers} only covers the graceful
     * ShutdownEvent path, and {@code restoreMetadataRegistration} deliberately skips records in
     * {@code terminated}/{@code shutting-down}, so neither reaches these.
     *
     * <p><strong>Stopped instances are not orphans.</strong> Floci stops every running container
     * on shutdown and keeps the id so StartInstances can revive it; those records come back as
     * {@code stopped} and {@code stillDeclared} keeps them. Only containers with no surviving
     * record, or whose record is already terminated/shutting-down, are removed.
     *
     * <p><strong>Routers are left to their own sweep.</strong> The routers of VPC peering
     * connections and transit gateways carry the EC2 service label too, with no Region and no
     * instance id. While Docker-backed VPC networking is on, {@code VpcRouters.retainOnly} keeps
     * the routers of active resources and removes the rest at startup, so a router, as
     * {@code VpcRouters} labels it, is left alone here; with networking off nothing else removes
     * it, and it is swept as before.
     *
     * @param stillDeclared answers whether (region, instanceId) is still a live instance record
     * @return the number of containers removed
     */
    public int reconcileOrphanedContainers(BiPredicate<String, String> stillDeclared) {
        if (!config.services().ec2().reconcileContainersOnStartup()) {
            return 0;
        }
        String owner = ownerIdentity();
        int removed = 0;
        try {
            List<Container> containers = dockerClient.listContainersCmd()
                    .withShowAll(true)
                    .withLabelFilter(Map.of(LABEL_SERVICE, SERVICE_VALUE))
                    .exec();
            for (Container container : containers) {
                Map<String, String> labels = container.getLabels() == null ? Map.of() : container.getLabels();
                if (!ALIASES.consistent(container.getId(), labels) || !ALIASES.matches(labels, LABEL_OWNER, owner)
                        || sweptByVpcRouters(labels)) {
                    continue;
                }
                String instanceId = labels.get(LABEL_RESOURCE_ID);
                String region = labels.get(LABEL_REGION);
                if (instanceId != null && !instanceId.isBlank()
                        && region != null && !region.isBlank()
                        && stillDeclared.test(region, instanceId)) {
                    continue;
                }
                if (StateDirectoryId.keptByAnotherState(config, labels)) {
                    continue;
                }
                try {
                    lifecycleManager.removeIfExistsStrict(container.getId());
                } catch (RuntimeException e) {
                    LOG.warnv(e, "Could not remove orphaned EC2 container {0}; retaining its DNS origin",
                            container.getId());
                    continue;
                }
                metadataServer.suspendContainerDns(container.getId());
                removed++;
                LOG.infov("Reconciled orphaned EC2 container {0} (instance {1}) left by a previous run",
                        container.getId(), String.valueOf(instanceId));
            }
        } catch (Exception e) {
            LOG.warnv("Could not reconcile orphaned EC2 containers: {0}", e.getMessage());
        }
        if (removed > 0) {
            LOG.infov("Removed {0} orphaned EC2 container(s)", String.valueOf(removed));
        }
        return removed;
    }

    /**
     * Whether {@code labels} are those of a router {@code VpcRouters.retainOnly} sweeps at startup:
     * Docker-backed VPC networking is on, and the router component is paired with its own resource
     * label naming the container's resource, which an instance's image labels would not carry.
     */
    private boolean sweptByVpcRouters(Map<String, String> labels) {
        if (vpcNetworkManager == null || !vpcNetworkManager.enabled()) {
            return false;
        }
        String component = labels.get(ContainerStorageHelper.COMPONENT_LABEL);
        String routerLabel = TransitGatewayRouters.COMPONENT.equals(component) ? TransitGatewayRouters.GATEWAY_LABEL
                : VpcPeeringRouters.COMPONENT.equals(component) ? VpcPeeringRouters.CONNECTION_LABEL : null;
        String resourceId = labels.get(LABEL_RESOURCE_ID);
        return routerLabel != null && resourceId != null && resourceId.equals(labels.get(routerLabel));
    }

    private void refreshMetadataAddresses(Instance instance, String containerId) {
        try {
            Set<String> addresses = new HashSet<>();
            for (ContainerNetwork network : attachments(containerId).values()) {
                if (network != null && network.getIpAddress() != null && !network.getIpAddress().isBlank()) {
                    addresses.add(network.getIpAddress());
                }
            }
            // An incomplete Docker response must not discard the last known registrations.
            if (!addresses.isEmpty()) {
                metadataServer.reconcileContainerAddresses(addresses, instance);
            }
        } catch (RuntimeException e) {
            LOG.warnv("Could not refresh IMDS addresses for EC2 instance {0}, keeping existing registrations: {1}",
                    instance.getInstanceId(), e.getMessage());
        }
    }

    boolean restoreMetadataRegistration(Instance instance) {
        if (instance == null || instance.getDockerContainerId() == null) {
            return false;
        }
        String containerId = instance.getDockerContainerId();
        DnsSuspension dnsSuspension = metadataServer.dnsSuspension(instance);
        if (!lifecycleManager.isContainerRunning(containerId)) {
            return false;
        }

        String containerIp = getContainerBridgeIp(containerId);
        if (containerIp == null || containerIp.isBlank()) {
            containerIp = instance.getContainerBridgeIp();
        }
        if (containerIp == null || containerIp.isBlank()) {
            LOG.warnv("Could not restore IMDS registration for EC2 instance {0}: no container IP",
                    instance.getInstanceId());
            return false;
        }

        String previousContainerIp = instance.getContainerBridgeIp();
        if (previousContainerIp != null && !previousContainerIp.isBlank() && !previousContainerIp.equals(containerIp)) {
            metadataServer.unregisterContainer(previousContainerIp, instance);
        }
        instance.setContainerBridgeIp(containerIp);
        refreshServiceNetworkIp(instance);
        exposeReachablePrivateAddress(instance, containerIp, config.services().ec2().awsFaithfulPrivateIp());
        if (instance.getPublicIpAddress() != null || AutomaticPublicAddress.isDue(instance, true)) {
            exposeReachablePublicAddress(instance);
        }
        metadataServer.registerContainer(containerIp, instance.getInstanceId(), instance);
        refreshImdsSourceRegistration(instance, containerId, containerIp);
        refreshMetadataAddresses(instance, containerId);
        metadataServer.resumeDns(instance, dnsSuspension);
        return true;
    }

    /**
     * Keeps the IMDS registration of a VPC-attached instance's bridge address current.
     *
     * <p>An instance on a VPC network has two addresses, and only one of them is the one IMDS
     * sees. {@code Ec2MetadataServer} resolves an instance from the source address of the
     * request, and the container's default route is the bridge, so its metadata requests arrive
     * from the bridge address. The address Floci reports, and the one
     * {@link #getContainerBridgeIp} prefers, is the VPC address, so registering only that one
     * leaves IMDS with no entry for the address the requests actually come from.
     *
     * <p>{@code launch} gets this right. {@link #start} and {@link #restoreMetadataRegistration}
     * did not, and both are exactly where it goes wrong: Docker hands out a fresh bridge address
     * when a stopped container starts again, and an emulator restart rebuilds the registration
     * map empty. Either way the instance came back with its bridge address unregistered and
     * {@code imdsSourceIp} still naming the address of a previous run, which then also survived
     * as a stale entry pointing at this instance.
     *
     * @param reportedIp the address the instance reports, already registered by the caller; when
     *                   the bridge address is the same one, there is no second address to track
     */
    private void refreshImdsSourceRegistration(Instance instance, String containerId, String reportedIp) {
        String bridgeIp;
        try {
            bridgeIp = bridgeNetworkIp(containerId);
        } catch (RuntimeException e) {
            // An inspect that failed says nothing about where the container is attached, and the
            // unregister below is only correct for a container that definitely has no separate
            // bridge address. Reading "I could not find out" as "there is none" would tear down a
            // healthy instance's IMDS source registration over a transient Docker hiccup and put
            // nothing in its place, leaving its metadata requests unresolvable until some later
            // start or restore happened to succeed. Leave the registration exactly as it is; the
            // next start or restore refreshes it once inspect works again.
            LOG.warnv("Could not inspect container {0} for its bridge IP, leaving the IMDS source "
                    + "registration of EC2 instance {1} unchanged: {2}",
                    containerId, instance.getInstanceId(), e.getMessage());
            return;
        }
        // Nothing to track separately when the reported address is the bridge address: that is a
        // plain bridge-only instance, and the caller has already registered it.
        String current = bridgeIp != null && !bridgeIp.isBlank() && !bridgeIp.equals(reportedIp) ? bridgeIp : null;
        String previous = instance.getImdsSourceIp();

        if (previous != null && !previous.isBlank() && !previous.equals(current)) {
            metadataServer.unregisterContainer(previous, instance);
            instance.setImdsSourceIp(null);
        }
        if (current != null) {
            instance.setImdsSourceIp(current);
            metadataServer.registerContainer(current, instance.getInstanceId(), instance);
        }
    }

    /**
     * The container's address on Docker's default bridge, which is where its default route, and
     * so the source address of its IMDS requests, lives. Distinct from
     * {@link #getContainerBridgeIp}, which despite the name prefers the VPC network's address.
     *
     * <p>Returning null has to mean one thing only, "this container has no bridge address",
     * because callers act on that answer. A failed inspect is a different answer, "I could not
     * find out", so it propagates instead of being folded into the same null.
     *
     * @return the address, or null when the container is not on the default bridge at all
     * @throws RuntimeException if the container could not be inspected, leaving its bridge
     *                          attachment unknown rather than known to be absent
     */
    private String bridgeNetworkIp(String containerId) {
        InspectContainerResponse inspect = dockerClient.inspectContainerCmd(containerId).exec();
        if (inspect.getNetworkSettings() == null || inspect.getNetworkSettings().getNetworks() == null) {
            return null;
        }
        ContainerNetwork bridge = inspect.getNetworkSettings().getNetworks().get("bridge");
        return bridge == null || bridge.getIpAddress() == null || bridge.getIpAddress().isBlank()
                ? null : bridge.getIpAddress();
    }

    /**
     * The address Floci is willing to hand out as this instance's public address — chosen so
     * that whatever dials it reaches the guest on the service's own port.
     *
     * <p>Where container IPs are routable that is the container's IP: port 22 is really port
     * 22 there, and so is every other port the guest listens on, with no published mapping to
     * translate. Where they are not, it falls back to {@code 127.0.0.1}, which is where the
     * published high host ports live — reachable, though not on the ports AWS clients assume.
     *
     * @return the address, or null if the instance has no container IP yet
     */
    public String reachablePublicAddress(Instance instance) {
        if (instance == null) {
            return null;
        }
        if (config.services().ec2().publicIpFromServiceNetwork()) {
            retryServiceNetworkIp(instance);
            String serviceNetworkIp = instance.getServiceNetworkIp();
            if (serviceNetworkIp != null && !serviceNetworkIp.isBlank()) {
                return serviceNetworkIp;
            }
        }
        String containerIp = instance.getContainerBridgeIp();
        if (containerIp == null || containerIp.isBlank()) {
            return null;
        }
        return containerNetworkReachability.isContainerIpRoutable(containerIp) ? containerIp : "127.0.0.1";
    }

    /**
     * Records the instance's address on Floci's own Docker network, when
     * {@code publicIpFromServiceNetwork} is on and Floci runs as a container, so
     * {@link #reachablePublicAddress} reports it without asking Docker. Called where the container's
     * addresses are (re)learned: launch, start and restore.
     */
    void refreshServiceNetworkIp(Instance instance) {
        String instanceId = instance.getInstanceId();
        // A result is published only while the instance still runs the container the lookup read
        // and no later lookup has started, so a lookup that outlives a replacement, a teardown or a
        // stop and start of the same container cannot overwrite what came after it. Docker is asked
        // outside the instance lock.
        String containerId;
        long lookup;
        synchronized (instance) {
            if (isLaunchCancelledState(instance)) {
                // Torn down or going: nothing to report, and no lookup state to leave behind.
                return;
            }
            containerId = instance.getDockerContainerId();
            lookup = serviceNetworkLookups.merge(instanceId, 1L, Long::sum);
        }
        String address;
        try {
            address = resolveServiceNetworkIp(instanceId, containerId);
        } catch (RuntimeException e) {
            synchronized (instance) {
                if (containerId != null && isLatestServiceNetworkLookup(instance, containerId, lookup)) {
                    // A Docker hiccup is not an answer: keep what was recorded and let the next
                    // address read retry the lookup in the background.
                    serviceNetworkRetries.add(instanceId);
                }
            }
            LOG.debugv("Could not read the service-network address of {0}, will retry: {1}",
                    instanceId, e.getMessage());
            return;
        }
        synchronized (instance) {
            if (!isLatestServiceNetworkLookup(instance, containerId, lookup)) {
                return;
            }
            instance.setServiceNetworkIp(address);
            serviceNetworkRetries.remove(instanceId);
        }
    }

    boolean hasServiceNetworkLookupStateForTest(String instanceId) {
        return serviceNetworkLookups.containsKey(instanceId) || serviceNetworkRetries.contains(instanceId);
    }

    /** Called under the instance lock. */
    private boolean isLatestServiceNetworkLookup(Instance instance, String containerId, long lookup) {
        return Objects.equals(containerId, instance.getDockerContainerId())
                && Objects.equals(lookup, serviceNetworkLookups.get(instance.getInstanceId()));
    }

    /**
     * Retries a failed {@link #refreshServiceNetworkIp} in the background, at most one attempt per
     * instance at a time, so the address read that notices it never waits on Docker.
     */
    private void retryServiceNetworkIp(Instance instance) {
        String instanceId = instance.getInstanceId();
        if (!serviceNetworkRetries.contains(instanceId) || !serviceNetworkRetriesRunning.add(instanceId)) {
            return;
        }
        try {
            retryExecutor.execute(() -> {
                try {
                    refreshServiceNetworkIp(instance);
                } finally {
                    serviceNetworkRetriesRunning.remove(instanceId);
                }
            });
        } catch (RuntimeException e) {
            // Only a shutting-down executor refuses; the next address read tries again.
            serviceNetworkRetriesRunning.remove(instanceId);
            LOG.warnv("Could not schedule the service-network lookup retry for {0}: {1}",
                    instanceId, e.getMessage());
        }
    }

    private String resolveServiceNetworkIp(String instanceId, String containerId) {
        if (!config.services().ec2().publicIpFromServiceNetwork() || !containerDetector.isRunningInContainer()
                || containerId == null) {
            return null;
        }
        Optional<String> network = containerBuilder.resolveDockerNetwork(Optional.empty());
        if (network.isEmpty()) {
            return null;
        }
        InspectContainerResponse inspect = dockerClient.inspectContainerCmd(containerId).exec();
        // A security-group protected guest joins its firewall helper's network namespace and has
        // no attachment of its own: the helper's address on the network is the guest's.
        String helperId = namespaceOwnerId(inspect);
        if (helperId != null) {
            inspect = dockerClient.inspectContainerCmd(helperId).exec();
        }
        if (inspect.getNetworkSettings() == null || inspect.getNetworkSettings().getNetworks() == null) {
            return null;
        }
        ContainerNetwork attached = inspect.getNetworkSettings().getNetworks().get(network.get());
        return attached == null || attached.getIpAddress() == null || attached.getIpAddress().isBlank()
                ? null : attached.getIpAddress();
    }

    /**
     * Publishes {@link #reachablePublicAddress} as the instance's public IP and DNS name.
     * The DNS name is set to the same literal rather than an AWS-shaped
     * {@code ec2-…​.compute-1.amazonaws.com} hostname, because that hostname resolves nowhere
     * and callers that prefer PublicDnsName over PublicIpAddress would be handed a dead name.
     */
    void exposeReachablePublicAddress(Instance instance) {
        String publicAddress = reachablePublicAddress(instance);
        if (publicAddress == null) {
            return;
        }
        instance.setPublicIpAddress(publicAddress);
        instance.setPublicDnsName("127.0.0.1".equals(publicAddress) ? "localhost" : publicAddress);
    }

    static void exposeReachablePrivateAddress(Instance instance, String privateIp) {
        exposeReachablePrivateAddress(instance, privateIp, false);
    }

    /**
     * Overwrite the instance's reported private address with the container's
     * reachable bridge IP — unless {@code awsFaithful} is true (#1983), in which
     * case the CFN/subnet-allocated private IP set at launch is left untouched.
     * The container bridge IP is tracked separately (setContainerBridgeIp) and
     * used for routing/IMDS regardless of this flag.
     */
    static void exposeReachablePrivateAddress(Instance instance, String privateIp, boolean awsFaithful) {
        if (instance == null || privateIp == null || privateIp.isBlank()) {
            return;
        }
        if (awsFaithful) {
            return;
        }

        String privateDnsName = AwsRegions.ec2PrivateIpDnsName(privateIp, instance.getRegion());
        instance.setPrivateIpAddress(privateIp);
        instance.setPrivateDnsName(privateDnsName);
        if (instance.getNetworkInterfaces() != null) {
            instance.getNetworkInterfaces().forEach(networkInterface -> {
                networkInterface.setPrivateIpAddress(privateIp);
                networkInterface.setPrivateDnsName(privateDnsName);
            });
        }
    }

    /**
     * Terminates an instance: forcefully removes the container.
     * Updates state through shutting-down → terminated.
     * Sets terminatedAt for TTL pruning.
     */
    public void terminate(Instance instance) {
        terminate(instance, null);
    }

    /**
     * Terminates an instance and runs {@code afterTeardown} once the container is actually gone.
     *
     * <p>The teardown scheduled here is asynchronous, so anything that depends on the container
     * no longer holding a Docker resource cannot run at the call site. Reclaiming a deregistered
     * AMI's captured layer is the case that needs this: attempted while the container still
     * exists, the daemon refuses to delete the image, and with no later attempt the layer stays
     * on disk for the lifetime of the emulator.
     *
     * <p>The callback runs on the teardown executor, and only once the container is established
     * to be gone: removed, already absent, or never launched. Everything after removal can fail
     * without making the callback wrong, so it runs from a finally block, but running it when
     * removal itself failed would attempt work Docker is bound to refuse with no later retry
     * behind it. A skip is logged. Anything the callback throws is logged and swallowed rather
     * than killing the executor task.
     *
     * <p>Every release of the teardown is best effort and independent of the container removal, so
     * one that fails neither skips the removal nor keeps the instance from terminating. The
     * instance ends {@code terminated} even when Docker refuses the removal; the callback is then
     * skipped, and the container is collected on the next start.
     */
    public void terminate(Instance instance, Runnable afterTeardown) {
        String containerId;
        String containerIp;
        String imdsSourceIp;
        String firewallEniId;
        int sshHostPort;
        synchronized (instance) {
            containerId = instance.getDockerContainerId();
            containerIp = instance.getContainerBridgeIp();
            imdsSourceIp = instance.getImdsSourceIp();
            sshHostPort = instance.getSshHostPort();
            firewallEniId = instance.getNetworkInterfaces() == null || instance.getNetworkInterfaces().isEmpty()
                    ? null : instance.getNetworkInterfaces().getFirst().getNetworkInterfaceId();
            instance.setState(InstanceState.shuttingDown());
            if (containerId != null) {
                guestExitWatches.remove(containerId);
            }
            metadataServer.revokeInstanceCredentials(instance);
            // In-flight lookups no longer match and publish nothing; later ones see the state.
            serviceNetworkRetries.remove(instance.getInstanceId());
            serviceNetworkLookups.remove(instance.getInstanceId());
        }
        executor.submit(() -> {
            // The post-teardown hook's only precondition; see the Javadoc above for why.
            boolean containerGone = containerId == null;
            try {
                cleanupStep(instance, "port forwards", () -> portForwardManager.unpublishAll(instance));
                if (containerId != null) {
                    containerGone = removeContainer(containerId);
                    if (containerGone) {
                        metadataServer.suspendDns(instance);
                    }
                    // iptables/veth teardown lags behind container removal; prevents port-reuse conflicts.
                    pause(500);
                } else {
                    metadataServer.suspendDns(instance);
                }
                if (firewallManager != null && firewallManager.enabled() && firewallEniId != null) {
                    cleanupStep(instance, "firewall registration", () -> firewallManager.unregister(firewallEniId));
                }
                if (sshHostPort > 0) {
                    cleanupStep(instance, "SSH host port", () -> portAllocator.release(sshHostPort));
                }
                if (containerGone) {
                    cleanupStep(instance, "metadata registrations", () -> {
                        metadataServer.unregisterContainer(containerIp, instance);
                        metadataServer.unregisterContainer(imdsSourceIp, instance);
                        metadataServer.unregisterInstance(instance);
                    });
                    // A surviving Docker endpoint still owns its address and transport identity.
                    cleanupStep(instance, "private address", () -> vpcNetworkManager.releasePrivateIp(
                            instance.getOwnerId(), instance.getRegion(), instance.getSubnetId(),
                            instance.getPrivateIpAddress()));
                }
            } finally {
                // Whatever the teardown managed, the instance must not stay shutting-down: nothing
                // else would ever finish it, and a leftover container is collected on the next start.
                // Marked in the same step as the state and stored with it, so that neither a
                // launch reading the instance now nor a crash from here on can lose the hold.
                boolean dueGpus = dueGpusForTeardown(instance);
                synchronized (instance) {
                    instance.markTerminated(clock.millis());
                    markUnrecordedGpuHold(instance, dueGpus);
                }
                persist(instance);
                // Not on containerGone: that is also true of an instance with no container id
                // recorded, which says nothing of a container created just before a crash.
                cleanupStep(instance, "GPU devices", () -> releaseGpuDevicesOfLeftover(instance));
                if (afterTeardown != null && containerGone) {
                    try {
                        afterTeardown.run();
                    } catch (Exception e) {
                        LOG.warnv("Post-teardown hook failed for instance {0}: {1}",
                                instance.getInstanceId(), e.getMessage());
                    }
                } else if (afterTeardown != null) {
                    LOG.warnv("Skipping post-teardown hook for instance {0}: its container is "
                            + "not established to be gone, so anything waiting on the container "
                            + "being gone would fail", instance.getInstanceId());
                }
            }
        });
    }

    /**
     * Ends what a terminated instance holds of the host's GPUs, which is only over once Docker
     * says its container is gone. An instance due GPUs with no devices recorded, as every instance
     * in {@code count} mode is, is first marked as holding devices that cannot be identified: if
     * its container cannot be removed now, the mark is what keeps its GPUs from being given out
     * after a switch to a mode that names devices.
     */
    private void releaseGpuDevicesAtTheEnd(Instance instance) {
        boolean dueGpus = requestsGpu(instance);
        boolean marked;
        synchronized (instance) {
            marked = markUnrecordedGpuHold(instance, dueGpus);
        }
        if (!releaseGpuDevicesOfLeftover(instance) && marked) {
            persist(instance);
        }
    }

    /**
     * Called holding the instance's monitor.
     *
     * @return true when the instance was marked just now
     */
    private static boolean markUnrecordedGpuHold(Instance instance, boolean dueGpus) {
        if (!dueGpus || instance.getGpuDevices() != null || instance.isGpuDevicesUnidentified()) {
            return false;
        }
        instance.setGpuDevicesUnidentified(true);
        return true;
    }

    /** As {@link #requestsGpu}, for a teardown that has to finish whatever this runs into. */
    private boolean dueGpusForTeardown(Instance instance) {
        try {
            return requestsGpu(instance);
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not tell whether EC2 instance {0} is due GPUs during termination",
                    instance.getInstanceId());
            return false;
        }
    }

    /**
     * Frees the GPU devices a terminated instance still holds, once its container is established
     * to be gone. The instance is marked terminated before a failed launch's container is removed,
     * and stays terminated when Docker refuses a removal, and in both cases the container can
     * still use the devices, so they are not free to give to another instance yet. Removes the
     * container by name, which finds it whatever the instance still records of it. An instance
     * whose devices could not be identified holds them the same way, and is freed the same way.
     *
     * @return true when the instance holds no devices any more
     */
    boolean releaseGpuDevicesOfLeftover(Instance instance) {
        synchronized (instance) {
            if (instance.getGpuDevices() == null && !instance.isGpuDevicesUnidentified()) {
                return true;
            }
        }
        if (!removeContainer(ContainerStorageHelper.resourceName(config, "ec2", null, instance.getInstanceId()))) {
            return false;
        }
        synchronized (instance) {
            instance.setGpuDevices(null);
            instance.setGpuDevicesUnidentified(false);
        }
        persist(instance);
        return true;
    }

    /**
     * The GPU devices the instance's container was created with, read from the daemon, for an
     * instance that has none recorded. A stopped container still has its request, and gets the
     * same devices when it starts again.
     *
     * @return the devices, none when the instance has no container or its container was given no
     *         GPU; empty when they cannot be told, because the container was given GPUs by count
     *         and the daemon chose them, or the daemon could not be asked
     */
    Optional<List<String>> gpuDevicesOfContainer(Instance instance) {
        String container = ContainerStorageHelper.resourceName(config, "ec2", null, instance.getInstanceId());
        List<DeviceRequest> requests;
        try {
            HostConfig hostConfig = dockerClient.inspectContainerCmd(container).exec().getHostConfig();
            requests = hostConfig == null ? null : hostConfig.getDeviceRequests();
        } catch (NotFoundException e) {
            return Optional.of(List.of());
        } catch (RuntimeException e) {
            LOG.warnv("Could not read the GPU devices of EC2 container {0}: {1}", container, e.getMessage());
            return Optional.empty();
        }
        List<String> devices = new ArrayList<>();
        for (DeviceRequest request : requests == null ? List.<DeviceRequest>of() : requests) {
            if (request.getDeviceIds() == null || request.getDeviceIds().isEmpty()) {
                return Optional.empty();
            }
            devices.addAll(request.getDeviceIds());
        }
        return Optional.of(List.copyOf(devices));
    }

    /**
     * @return true when the container is gone, including when it was already absent
     */
    private boolean removeContainer(String containerId) {
        try {
            dockerClient.removeContainerCmd(containerId).withForce(true).exec();
            return true;
        } catch (NotFoundException e) {
            return true;
        } catch (Exception e) {
            LOG.warnv("Error removing EC2 container {0}: {1}", containerId, e.getMessage());
            return false;
        }
    }

    /**
     * Runs one best-effort release during teardown. Each release is independent of the others, and
     * above all of the container removal, so one that fails is logged and the rest still run.
     */
    private void cleanupStep(Instance instance, String step, Runnable release) {
        try {
            release.run();
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not release the {0} of EC2 instance {1} during termination; "
                    + "continuing with the rest", step, instance.getInstanceId());
        }
    }

    /**
     * Stops an instance's container for startup recovery and reports whether it is confirmed
     * stopped or gone. A Docker error while stopping, or while checking afterwards, is not
     * confirmation: the container may still be running.
     */
    boolean stopAndConfirm(Instance instance) {
        String containerId = instance.getDockerContainerId();
        if (containerId == null) {
            metadataServer.suspendDns(instance);
            return true;
        }
        stopForShutdown(instance);
        boolean stopped = lifecycleManager.probeContainer(containerId) == ContainerLiveness.NOT_RUNNING;
        if (stopped) {
            metadataServer.suspendDns(instance);
        }
        return stopped;
    }

    /**
     * Reboots an instance via docker restart.
     */
    public void reboot(Instance instance) {
        String containerId = instance.getDockerContainerId();
        if (containerId == null) {
            return;
        }
        // Queued behind the container's other lifecycle operations, so one reboot's re-armed watch
        // never sees the next reboot's restart.
        submitLifecycleOperation(containerId, () -> {
            if (isLaunchCancelled(instance)) {
                return;
            }
            GuestExitWatch watch = replaceGuestExitWatch(instance, containerId);
            networkRestarting(instance);
            restartAndWatchForGuestShutdown(containerId, watch);
            boolean protectedWorkload = isProtected(containerId);
            // Docker can replace the namespace even when it reports a restart error.
            networkReady(instance, protectedWorkload);
            // A plain restart gives the container a new namespace, without its link-local IMDS address, and possibly
            // new bridge addresses; a protected workload's IMDS endpoint lives in its helper, which kept running.
            boolean restoredMetadata = false;
            if (!protectedWorkload) {
                try {
                    restoredMetadata = restoreMetadataRegistration(instance);
                } catch (RuntimeException e) {
                    LOG.warnv("Could not restore the IMDS registration of EC2 instance {0} after its reboot: {1}",
                            instance.getInstanceId(), e.getMessage());
                }
            }
            if (restoredMetadata) {
                persist(instance);
            }
            InstanceState state = instance.getState();
            if (state != null && "running".equals(state.getName())) {
                setUpGuestWhileRunning(instance, containerId, state, restoredMetadata);
            }
        });
    }

    private void restartAndWatchForGuestShutdown(String containerId, GuestExitWatch watch) {
        String previousStart = containerStartedAt(containerId);
        try {
            dockerClient.restartContainerCmd(containerId).withTimeout(REBOOT_GRACE_SECONDS).exec();
            LOG.infov("Rebooted EC2 container {0}", containerId);
        } catch (RuntimeException e) {
            LOG.warnv(e, "Error rebooting EC2 container {0}", containerId);
            long graceDeadlineMillis = clock.millis() + TimeUnit.SECONDS.toMillis(REBOOT_GRACE_SECONDS);
            watch.recoverAfterRestartError(previousStart, graceDeadlineMillis, EXIT_PROBE_FIRST_RETRY_MILLIS);
            return;
        }
        watch.arm();
    }

    private String containerStartedAt(String containerId) {
        try {
            InspectContainerResponse.ContainerState state = dockerClient.inspectContainerCmd(containerId).exec().getState();
            return state == null ? null : state.getStartedAt();
        } catch (NotFoundException gone) {
            return null;
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not read the start time of EC2 container {0} before its reboot", containerId);
            return null;
        }
    }

    public boolean isContainerRunning(Instance instance) {
        return isContainerRunning(instance.getDockerContainerId());
    }

    /** Signals that an instance's file system could not be captured as a Docker image. */
    public static class CaptureFailedException extends RuntimeException {
        public CaptureFailedException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * Captures an instance's file system as a new Docker image, so that an AMI created from it
     * carries what was provisioned rather than pointing back at the base image.
     *
     * <p>Returns the image reference, or null when the instance has no container to capture.
     * A commit that is attempted and fails throws instead of returning null: an AMI with no
     * captured file system launches its ancestor, so reporting the failure as "no capture" would
     * hand back an available AMI whose contents are silently not what was asked for.
     *
     * @param tag repository:tag to commit to, unique per AMI
     * @throws CaptureFailedException if the commit was attempted and did not succeed
     */
    public String commitInstance(Instance instance, String tag) {
        String containerId = instance.getDockerContainerId();
        if (containerId == null) {
            return null;
        }
        try {
            // Committing a running container is what AWS does for CreateImage without
            // NoReboot; docker quiesces nothing either way, so the semantics match closely
            // enough. The container is left running -- CreateImage does not terminate its
            // source instance.
            String imageId = dockerClient.commitCmd(containerId)
                    .withRepository(tag.contains(":") ? tag.substring(0, tag.indexOf(':')) : tag)
                    .withTag(tag.contains(":") ? tag.substring(tag.indexOf(':') + 1) : "latest")
                    .exec();
            LOG.infov("Captured EC2 instance {0} as Docker image {1} ({2})",
                    instance.getInstanceId(), tag, imageId);
            return tag;
        } catch (Exception e) {
            LOG.warnv("Could not capture EC2 instance {0} as an image: {1}",
                    instance.getInstanceId(), e.getMessage());
            throw new CaptureFailedException("could not commit container " + containerId
                    + " of instance " + instance.getInstanceId() + ": " + e.getMessage(), e);
        }
    }

    /**
     * Removes an image previously produced by {@link #commitInstance}. Called when the AMI that
     * owns it is deregistered, so captures do not accumulate on disk indefinitely.
     *
     * @return true when the layer is known to be gone, either removed now or already absent;
     *         false when the daemon refused, in which case the caller must keep the reference
     *         so the layer can still be found and removed later
     */
    public boolean removeCommittedImage(String tag) {
        if (tag == null) {
            return true;
        }
        try {
            dockerClient.removeImageCmd(tag).withForce(true).exec();
            LOG.infov("Removed captured Docker image {0}", tag);
            return true;
        } catch (NotFoundException e) {
            // Already gone: deregistering twice, or the daemon was pruned. Not an error.
            LOG.debugv("Captured Docker image {0} was already absent", tag);
            return true;
        } catch (Exception e) {
            LOG.warnv("Could not remove captured Docker image {0}: {1}", tag, e.getMessage());
            return false;
        }
    }

    /**
     * Adds Floci's local CA to the guest's system trust store, so the unmodified EC2 Instance
     * Connect agent can verify the signer chain Floci serves through IMDS. On EC2 that chain ends
     * at a public root the AMI already trusts. The agent finds the root by its common name, as
     * {@code /etc/ssl/certs/<CN with underscores>.pem}, which is the name
     * {@code update-ca-certificates} gives a {@code <stem>.crt} it installs. Best effort: images
     * without a Debian-family trust store are left alone.
     */
    private void installInstanceConnectTrustAnchor(String containerId, String instanceId) {
        metadataServer.instanceConnect().ifPresent(keys -> {
            try {
                String dir = "/usr/local/share/ca-certificates";
                ContainerExec.Result probe = execInContainerForResult(containerId, new String[]{"sh", "-c",
                        "[ -d " + dir + " ] && command -v update-ca-certificates >/dev/null"}, 5);
                if (probe.exitCode() != 0) {
                    LOG.debugv("EC2 instance {0} has no update-ca-certificates trust store; EC2 Instance Connect "
                            + "keys cannot be verified there", instanceId);
                    return;
                }
                RetryingTarCopier.copyBytes(dockerClient, containerId, dir, keys.trustAnchorFileStem() + ".crt",
                        keys.trustAnchorPem().getBytes(StandardCharsets.UTF_8), 0644);
                ContainerExec.Result update = execInContainerForResult(containerId,
                        new String[]{"update-ca-certificates"}, 60);
                if (update.exitCode() != 0) {
                    LOG.warnv("Could not refresh the trust store of EC2 instance {0}: {1}", instanceId,
                            update.summary());
                }
            } catch (Exception e) {
                LOG.warnv("Could not install the EC2 Instance Connect trust anchor in EC2 instance {0}: {1}",
                        instanceId, e.getMessage());
            }
        });
    }

    private void injectSshKey(String containerId, String publicKey) {
        try {
            // Ensure .ssh directory exists with correct permissions
            execInContainer(containerId, new String[]{"sh", "-c",
                    "mkdir -p /root/.ssh && chmod 700 /root/.ssh"}, 10);

            // Copy authorized_keys via docker cp
            String keyContent = publicKey.trim() + "\n";
            RetryingTarCopier.copyBytes(dockerClient, containerId, "/root/.ssh",
                    "authorized_keys", keyContent.getBytes(StandardCharsets.UTF_8), 0600);

            execInContainer(containerId, new String[]{"chmod", "600", "/root/.ssh/authorized_keys"}, 5);
            LOG.infov("Injected SSH public key into container {0}", containerId);
        } catch (Exception e) {
            LOG.warnv("Could not inject SSH key into container {0}: {1}", containerId, e.getMessage());
        }
    }

    private void startSshd(String containerId, String instanceId) {
        try {
            // Exit 1 means sshd is absent and there is nothing to start; exit 2 means sshd is
            // there but the client package did not land. Only the first is fatal - see
            // sshdInstallProbeCommand() for why the probe distinguishes them.
            ContainerExec.Result install = execInContainerForResult(containerId, sshdInstallProbeCommand(), 120);
            if (install.exitCode() == SSH_CLIENT_MISSING_EXIT_CODE) {
                LOG.warnv("sshd is available on EC2 instance {0} but the OpenSSH client package is not:"
                        + " scp is missing, so provisioners that upload files over scp will fail: {1}",
                        instanceId, install.summary());
            } else if (install.exitCode() != 0) {
                LOG.warnv("Could not install openssh-server for EC2 instance {0}: {1}",
                        instanceId, install.summary());
                return;
            }
            // Generate host keys
            ContainerExec.Result keygen = execInContainerForResult(containerId, new String[]{"ssh-keygen", "-A"}, 10);
            if (keygen.exitCode() != 0) {
                LOG.warnv("Could not generate SSH host keys for EC2 instance {0}: {1}",
                        instanceId, keygen.summary());
                return;
            }
            // Modern OpenSSH refuses to start without its privilege-separation directory, and /run
            // is a fresh tmpfs in most container images, so /run/sshd genuinely isn't there yet.
            // It also refuses one that is group or world-writable, which is what mkdir alone leaves
            // when the exec runs with a umask of 0 (seen with rootless Docker 29.9, whose containerd
            // ran with that umask). chmod rather than mkdir -m, which would not repair a directory
            // an earlier launch created that way.
            ContainerExec.Result mkdir = execInContainerForResult(containerId,
                    new String[]{"sh", "-c", "mkdir -p /run/sshd && chmod 0755 /run/sshd"}, 5);
            if (mkdir.exitCode() != 0) {
                LOG.warnv("Could not create /run/sshd with mode 0755 for EC2 instance {0}: {1}",
                        instanceId, mkdir.summary());
                return;
            }
            // Start sshd without -D so it daemonizes itself and survives this exec session. Since sshd
            // requires execution with an absolute path, several paths are tried until it starts
            for (String sshdPath : ALLOWED_SSHD_PATHS) {
                ContainerExec.Result start = execInContainerForResult(containerId, new String[]{sshdPath}, 5);
                if (start.exitCode() != 0) {
                    LOG.warnv("Could not start sshd using path {0} for EC2 instance {1}: {2}", sshdPath, instanceId, start.summary());
                    continue;
                }
                LOG.infov("Started sshd in EC2 instance {0}", instanceId);
                return;
            }
        } catch (Exception e) {
            LOG.warnv("Could not start sshd in EC2 instance {0}: {1}", instanceId, e.getMessage());
        }
    }

    private void executeUserData(String containerId, String instanceId, String userData, String region) {
        String logGroup = "/aws/ec2/" + instanceId;
        String logStream = logStreamer != null ? logStreamer.generateLogStreamName("user-data") : null;

        Consumer<String> lineConsumer = line -> {
            if (logStreamer != null && logGroup != null && logStream != null && region != null) {
                logStreamer.streamToCloudWatchLogs(logGroup, logStream, region, line);
            }
        };

        UserDataPipeline.executeUserData(
                dockerClient, lifecycleManager.getStreamingDockerClient(), containerId, "EC2 instance " + instanceId,
                userData, userDataExecutionTimeout, lineConsumer, activeUserDataCallbacks,
                UserDataPipeline.CLOUD_INIT_OUTPUT_LOG_PATH);
    }

    private void closeActiveUserDataCallbacks() {
        activeUserDataCallbacks.forEach(callback -> closeUserDataCallback(callback, "active UserData"));
    }

    private void closeUserDataCallback(ResultCallback<Frame> callback, String context) {
        try {
            callback.close();
        } catch (IOException e) {
            LOG.warnv("Could not close Docker UserData callback for {0}: {1}", context, e.getMessage());
        }
    }

    static List<String> userDataShellScripts(String userData) {
        return UserDataPipeline.extractShellScripts(userData);
    }

    static String decodeUserDataPayload(String userData) {
        return UserDataPipeline.decodeUserDataPayload(userData);
    }

    static String[] userDataExecutionCommand() {
        return UserDataPipeline.executionCommand(UserDataPipeline.CLOUD_INIT_OUTPUT_LOG_PATH);
    }

    /**
     * The install-and-verify probe {@link #startSshd} execs in the guest. Extracted so tests can
     * assert against the string production actually issues rather than against a copy of it.
     *
     * <p>Installs openssh-server if absent. The trailing "command -v" checks make the script's own
     * exit code the source of truth for whether sshd is actually available afterward - without
     * them, a shell if/elif chain with no matching branch (no dnf/yum/apt-get/apk found) or whose
     * install command itself failed (e.g. no network yet, apt lock held) still exits 0 by bash
     * convention, so every later step in startSshd would silently no-op against a daemon that was
     * never installed while still logging success.
     *
     * <p>The client package is installed alongside the server because provisioning tools need scp
     * <em>on the instance</em>: Packer's default file transfer for a shell provisioner uploads the
     * script with scp, and real AMIs carry it. Installing only openssh-server leaves sftp-server
     * present but /usr/bin/scp absent, so the upload fails with "SCP failed to start. This usually
     * means that SCP is not properly installed on the remote system." The guard tests for scp too:
     * keying it on sshd alone would skip the install entirely on an image that already has the
     * server but no client. Package names differ - openssh-clients on rpm distributions,
     * openssh-client on Debian; apk's openssh already contains both.
     *
     * <p>The two failures are not equally fatal, so the script separates them: exit 1 means no sshd
     * and there is nothing to start, while exit 2 means sshd is there but the client package did
     * not land. A guest that can serve SSH but cannot scp is still worth starting - it just cannot
     * run a Packer shell provisioner - so that case warns and continues rather than leaving the
     * instance unreachable. Checking only sshd at the end would report that state as outright
     * success, which is the silent failure this probe exists to prevent.
     */
    static String[] sshdInstallProbeCommand() {
        return new String[]{"sh", "-c",
            // dnf and yum are Python programs: an image's PYTHONHOME or LD_LIBRARY_PATH made them
            // fail to start, so sshd was never installed.
            Ec2MetadataProxy.CLEAR_APPLICATION_PATHS + ";" +
            "if ! command -v sshd >/dev/null 2>&1 || ! command -v scp >/dev/null 2>&1; then" +
                    "  if command -v dnf >/dev/null 2>&1; then dnf install -y openssh-server openssh-clients >/dev/null 2>&1;" +
                    // yum is probed after dnf, and the order is load-bearing: Amazon Linux
                    // 2023 and modern Fedora/RHEL ship both, and there dnf is the supported
                    // front end while yum is only a compatibility shim over it. Amazon Linux
                    // 2 -- reached by explicitly requesting ami-amazonlinux2, not the default
                    // image -- ships only yum, so without this branch the chain falls through
                    // and sshd is never installed.
                    "  elif command -v yum >/dev/null 2>&1; then yum install -y openssh-server openssh-clients >/dev/null 2>&1;" +
                    "  elif command -v apt-get >/dev/null 2>&1; then DEBIAN_FRONTEND=noninteractive apt-get install -y openssh-server openssh-client >/dev/null 2>&1;" +
                    "  elif command -v apk >/dev/null 2>&1; then apk add --no-cache openssh >/dev/null 2>&1;" +
                    "  fi;" +
                    "fi;" +
                    "command -v sshd >/dev/null 2>&1 || exit 1;" +
                    "command -v scp >/dev/null 2>&1 || exit 2"};
    }

    static String[] metadataProxyInstallCommand() {
        return Ec2MetadataProxy.installEc2Command();
    }

    static String[] metadataProxyStartCommand(String flociHost, int imdsPort) {
        return Ec2MetadataProxy.startEc2Command(flociHost, imdsPort);
    }

    static String[] metadataRelayInstallCommand() {
        return Ec2MetadataProxy.installRelayCommand();
    }

    static String[] metadataRelayStartCommand(String flociHost, int imdsPort, boolean redirected) {
        return Ec2MetadataProxy.startRelayCommand(flociHost, imdsPort, redirected);
    }


    static List<String> localAwsEnvironment(String region, String serviceEndpoint, String imdsEndpoint) {
        return localAwsEnvironment(region, serviceEndpoint, imdsEndpoint, false);
    }

    static List<String> localAwsEnvironment(String region, String serviceEndpoint, String imdsEndpoint,
                                            boolean hasInstanceProfile) {
        List<String> environment = new ArrayList<>(List.of(
                "AWS_EC2_METADATA_SERVICE_ENDPOINT=" + imdsEndpoint,
                "AWS_ENDPOINT_URL=" + serviceEndpoint,
                "AWS_DEFAULT_REGION=" + region,
                "AWS_REGION=" + region));
        if (!hasInstanceProfile) {
            environment.addAll(List.of("AWS_ACCESS_KEY_ID=test", "AWS_SECRET_ACCESS_KEY=test",
                    "AWS_SESSION_TOKEN=test-session-token"));
        }
        return environment;
    }

    static String summarizeUserDataOutput(UserDataPipeline.BoundedOutput output) {
        return UserDataPipeline.summarizeUserDataOutput(output);
    }

    static class BoundedOutput extends UserDataPipeline.BoundedOutput {
        BoundedOutput(int capacity) {
            super(capacity);
        }
    }

    /**
     * Has the instance's own host name lead to its private address alone, as the private DNS name does on EC2. Docker
     * names the container once in its hosts file for each network it is on, in no fixed order, so a program that looks
     * its own name up to tell its peers where it is could give them its bridge address, which they cannot reach.
     *
     * <p>Docker writes the file again whenever the container starts, so this follows each start. A container that is
     * not on its VPC's network, as one that shares a firewall helper's namespace is not, keeps the file as it is: it
     * doesn't hold the private address. Best effort: an instance runs without it.
     */
    private void leadOwnNameToPrivateAddress(Instance instance, String containerId) {
        if (firewallManager == null || instance.getVpcId() == null) {
            return;
        }
        String instanceId = instance.getInstanceId();
        try {
            Optional<String> vpcNetwork = vpcNetworkManager.networkNameFor(instance.getOwnerId(),
                    instance.getRegion(), instance.getVpcId());
            if (vpcNetwork.isEmpty()) {
                return;
            }
            Map<String, ContainerNetwork> others = new HashMap<>(attachments(containerId));
            ContainerNetwork vpc = others.remove(vpcNetwork.get());
            if (vpc == null || vpc.getIpAddress() == null || vpc.getIpAddress().isBlank()) {
                return;
            }
            List<String> otherAddresses = others.values().stream()
                    .flatMap(network -> Stream.of(network.getIpAddress(), network.getGlobalIPv6Address()))
                    .filter(address -> address != null && !address.isBlank())
                    .toList();
            if (otherAddresses.isEmpty()) {
                return;
            }
            ContainerExec.Result result = firewallManager.runInNamespace(containerId,
                    ownNameScript("/etc/hosts", vpc.getIpAddress(), otherAddresses), 60);
            if (result.exitCode() != 0) {
                LOG.warnv("The host name of EC2 instance {0} may lead to an address outside its VPC: {1}",
                        instanceId, result.summary());
            }
        } catch (RuntimeException e) {
            LOG.warnv("The host name of EC2 instance {0} may lead to an address outside its VPC: {1}",
                    instanceId, e.getMessage());
        }
    }

    /**
     * Drops from {@code hostsFile} the lines that give the container's host name one of {@code otherAddresses}, and
     * leaves every other line, one that gives that name a loopback address included. Changes nothing, and fails, when
     * no line gives the name {@code privateAddress}, which would leave the name without an address. Run from a
     * container that joins the instance's network namespace, which has its hosts file and host name too. Docker mounts
     * the file, so it is written in place.
     */
    static String ownNameScript(String hostsFile, String privateAddress, List<String> otherAddresses) {
        return String.join("\n",
                "set -eu",
                "hosts=$(awk -v name=\"$(uname -n)\" -v own='" + privateAddress + "' -v others=' "
                        + String.join(" ", otherAddresses) + " ' '",
                // As text: awk reads a container id such as 41e981025755 as a number otherwise.
                "  { named = 0; for (i = 2; i <= NF && $i !~ /^#/; i++) if ($i \"\" == name \"\") named = 1 }",
                "  named && index(others, \" \" $1 \" \") { next }",
                "  named && $1 == own { found = 1 }",
                "  { print }",
                "  END { exit !found }' '" + hostsFile + "') || {",
                "  echo 'the hosts file does not name " + privateAddress + "' >&2",
                "  exit 1",
                "}",
                "[ \"$hosts\" = \"$(cat '" + hostsFile + "')\" ] || printf '%s\\n' \"$hosts\" > '" + hostsFile + "'");
    }

    /** The link-local IMDS endpoint of a protected instance, all of it in its firewall helper, which holds the namespace. */
    private void configureHelperMetadataEndpoint(String helperId, String instanceId, String flociHost, int imdsPort) {
        configureLinkLocalMetadataEndpoint(helperId, instanceId, metadataProxyInstallCommand(),
                metadataProxyStartCommand(flociHost, imdsPort), () -> true);
    }

    /**
     * The link-local IMDS endpoint of an instance in its own namespace. A privileged container, which only the
     * operator's opt-in creates, sets it up itself as it always has. Otherwise a network helper with
     * {@code CAP_NET_ADMIN} puts the address and the port 80 redirect there, so the guest itself only runs the relay
     * and needs no capability; without the helper the guest cannot hold the address, and is left without IMDS.
     */
    private void configureGuestMetadataEndpoint(String containerId, String instanceId, String flociHost, int imdsPort,
                                                boolean privileged, BooleanSupplier stillWanted) {
        if (privileged) {
            configureLinkLocalMetadataEndpoint(containerId, instanceId, metadataProxyInstallCommand(),
                    metadataProxyStartCommand(flociHost, imdsPort), stillWanted);
            return;
        }
        boolean redirected;
        try {
            if (!stillWanted.getAsBoolean()) {
                return;
            }
            if (firewallManager == null) {
                LOG.warnv("No network helper can add the link-local IMDS address for EC2 instance {0}", instanceId);
                return;
            }
            ContainerExec.Result address = firewallManager.runInNamespace(containerId,
                    Ec2MetadataProxy.metadataAddressScript(), 60);
            redirected = address.exitCode() == 0;
            if (!redirected && address.exitCode() != Ec2MetadataProxy.ADDRESS_WITHOUT_REDIRECT) {
                LOG.warnv("Could not add the link-local IMDS address for EC2 instance {0} from the network helper"
                        + " image (floci.network.security-group-enforcement.helper-image): {1}",
                        instanceId, address.summary());
                return;
            }
        } catch (Exception e) {
            LOG.warnv("Could not add the link-local IMDS address for EC2 instance {0} from the network helper image"
                    + " (floci.network.security-group-enforcement.helper-image): {1}", instanceId, e.getMessage());
            return;
        }
        configureLinkLocalMetadataEndpoint(containerId, instanceId, metadataRelayInstallCommand(),
                metadataRelayStartCommand(flociHost, imdsPort, redirected), stillWanted);
    }

    /** Whether Docker created the container privileged; false when it cannot be inspected. */
    private boolean runsPrivileged(String containerId) {
        try {
            HostConfig hostConfig = dockerClient.inspectContainerCmd(containerId).exec().getHostConfig();
            return hostConfig != null && Boolean.TRUE.equals(hostConfig.getPrivileged());
        } catch (RuntimeException e) {
            return false;
        }
    }

    private void configureLinkLocalMetadataEndpoint(String containerId, String instanceId, String[] installCommand,
                                                    String[] startCommand, BooleanSupplier stillWanted) {
        try {
            if (!stillWanted.getAsBoolean()) {
                return;
            }
            ContainerExec.Result install = execInContainerForResult(containerId, installCommand, 180);
            if (install.exitCode() != 0) {
                LOG.warnv("Could not install IMDS proxy dependencies for EC2 instance {0}: {1}",
                        instanceId, install.summary());
                return;
            }
            if (!stillWanted.getAsBoolean()) {
                return;
            }

            ContainerExec.Result start = execInContainerForResult(containerId, startCommand, 30);
            if (start.exitCode() != 0) {
                LOG.warnv("Could not start link-local IMDS proxy for EC2 instance {0}: {1}",
                        instanceId, start.summary());
                return;
            }

            LOG.infov("Configured link-local IMDS endpoint for EC2 instance {0}", instanceId);
        } catch (Exception e) {
            LOG.warnv("Could not configure link-local IMDS endpoint for EC2 instance {0}: {1}", instanceId, e.getMessage());
        }
    }

    private void execInContainer(String containerId, String[] cmd, int timeoutSeconds) {
        execInContainerForResult(containerId, cmd, timeoutSeconds);
    }

    private ContainerExec.Result execInContainerForResult(String containerId, String[] cmd, int timeoutSeconds) {
        BoundedOutput output = new BoundedOutput(UserDataPipeline.MAX_EXEC_OUTPUT_BYTES);
        ContainerExec.Result result;
        try {
            result = ContainerExec.run(dockerClient, containerId, cmd, timeoutSeconds, output, output);
        } catch (RuntimeException e) {
            if (Thread.currentThread().isInterrupted()) {
                throw e;
            }
            return new ContainerExec.Result(-1, "", Objects.requireNonNullElse(e.getMessage(), e.toString()), false);
        }
        if (result.timedOut()) {
            return result;
        }
        return new ContainerExec.Result(result.exitCode(), summarizeUserDataOutput(output), "", false);
    }

    private String getContainerBridgeIp(String containerId) {
        try {
            InspectContainerResponse inspect = dockerClient.inspectContainerCmd(containerId).exec();
            if (inspect.getNetworkSettings() != null) {
                Map<String, ContainerNetwork> networks = inspect.getNetworkSettings().getNetworks();
                if (networks != null) {
                    Optional<String> preferredIp = preferredMetadataSourceIp(networks);
                    if (preferredIp.isPresent()) {
                        return preferredIp.get();
                    }
                }
                String ip = inspect.getNetworkSettings().getIpAddress();
                if (ip != null && !ip.isBlank()) {
                    return ip;
                }
            }
        } catch (Exception e) {
            LOG.warnv("Could not inspect container {0} for bridge IP: {1}", containerId, e.getMessage());
        }
        return null;
    }

    private String waitForContainerBridgeIp(String containerId, String instanceId) throws InterruptedException {
        return waitForContainerBridgeIp(containerId, instanceId, null);
    }

    private String waitForContainerBridgeIp(String containerId, String instanceId, Instance instance)
            throws InterruptedException {
        for (int i = 0; i < containerBridgeIpAttempts; i++) {
            if (instance != null && isLaunchCancelled(instance)) {
                return null;
            }
            String containerIp = getContainerBridgeIp(containerId);
            if (containerIp != null && !containerIp.isBlank()) {
                return containerIp;
            }
            Thread.sleep(containerBridgeIpPollMillis);
        }
        LOG.warnv("Timed out waiting for EC2 instance {0} container {1} bridge IP", instanceId, containerId);
        return null;
    }

    static Optional<String> preferredMetadataSourceIp(Map<String, ContainerNetwork> networks) {
        return Ec2MetadataProxy.preferredMetadataSourceIp(networks);
    }

    /**
     * The instance's SSH host public keys, read from its running container. AWS prints these to
     * the console log at first boot (cloud-init's "SSH HOST KEY KEYS" block), which is how a
     * client verifies the host it connects to.
     */
    public String readSshHostKeys(String containerId) {
        String[] cmd = {"sh", "-c", "for f in /etc/ssh/ssh_host_*_key.pub; do [ -f \"$f\" ] && cat \"$f\"; done"};
        // The files are the guest's to write, so capture no more than real host keys can take.
        UserDataPipeline.BoundedOutput stdout = new UserDataPipeline.BoundedOutput(SSH_HOST_KEYS_MAX_BYTES);
        UserDataPipeline.BoundedOutput stderr = new UserDataPipeline.BoundedOutput(SSH_HOST_KEYS_STDERR_BYTES);
        ContainerExec.Result result = ContainerExec.run(dockerClient, containerId, cmd, 15, stdout, stderr);
        if (result.exitCode() != 0) {
            return "";
        }
        if (stdout.truncated()) {
            LOG.warnv("Ignoring SSH host keys of container {0}: {1} bytes exceed the {2}-byte limit",
                    containerId, stdout.totalBytes(), SSH_HOST_KEYS_MAX_BYTES);
            return "";
        }
        return new String(stdout.toByteArray(), StandardCharsets.UTF_8);
    }

}
