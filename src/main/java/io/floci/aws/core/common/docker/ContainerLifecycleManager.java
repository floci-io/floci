package io.floci.aws.core.common.docker;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.ConnectToNetworkCmd;
import com.github.dockerjava.api.command.CreateContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.InspectVolumeResponse;
import com.github.dockerjava.api.command.ListVolumesResponse;
import com.github.dockerjava.api.command.RemoveContainerCmd;
import com.github.dockerjava.api.exception.ConflictException;
import com.github.dockerjava.api.exception.DockerException;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.exception.NotModifiedException;
import com.github.dockerjava.api.model.Bind;
import com.github.dockerjava.api.model.Capability;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ContainerConfig;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Info;
import com.github.dockerjava.api.model.Mount;
import com.github.dockerjava.api.model.MountType;
import com.github.dockerjava.api.model.Ports;
import com.github.dockerjava.api.model.Volume;
import com.github.dockerjava.api.model.VolumeOptions;
import com.github.dockerjava.api.model.WaitContainerCondition;
import com.github.dockerjava.core.command.WaitContainerResultCallback;
import io.floci.aws.config.ContainerCaBundle;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.StripedLocks;
import io.floci.aws.core.common.concurrent.KeyedWriteLocks;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.DockerRetry;
import io.floci.core.docker.RetryingTarCopier;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.Closeable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Manages Docker container lifecycle operations including create, start, stop, and remove.
 * Consolidates common container management patterns used across Floci services.
 *
 * <p>Shared code: other Floci emulators have their own copy. Replace this one when floci-core has it, see
 * <a href="https://github.com/floci-io/floci-core/issues/48">floci-core#48</a>.
 */
@ApplicationScoped
public class ContainerLifecycleManager {

    private static final Logger LOG = Logger.getLogger(ContainerLifecycleManager.class);

    /**
     * Label carrying a fresh id per {@code create()} invocation, used to tell this call's own
     * replayed create apart from a genuinely concurrent caller's, see
     * {@link #createWithRecovery}.
     */
    static final String CREATE_ATTEMPT_LABEL = "floci_create_attempt_id";
    static final String EFS_ACCESS_POINT_ROOT_LABEL = "io.floci.efs.access-point-root";
    private static final String EFS_ACCESS_POINT_STATE_VOLUME = "efs-access-point-state";
    private static final Pattern EFS_ACCESS_POINT_GENERATION =
            Pattern.compile("[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}");

    // Matches crun/runc's "join keyctl '<id>': Disk quota exceeded" error, which the OCI runtime
    // reports for the kernel session-keyring quota (kernel.keys.maxkeys), not actual disk space.
    // Under high concurrent container counts (podman machine's Fedora CoreOS default is 200 keys
    // per uid) this reads as a disk-space problem and sends operators looking in the wrong place.
    private static final Pattern KEYRING_QUOTA_PATTERN =
            Pattern.compile("join keyctl.*disk quota exceeded", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    /** Matches 3-4 octal digits (e.g. "0755", "755", "2775"), matching CreationInfo.Permissions. */
    public static final Pattern PERMISSIONS_PATTERN = Pattern.compile("^[0-7]{3,4}$");

    private static final long NANO_CPUS_PER_CPU = 1_000_000_000L;
    private static final String CONTAINER_NETWORK_MODE_PREFIX = "container:";

    private final DockerClient dockerClient;
    private final DockerClient streamingDockerClient;
    private final ImageProvider imageProvider;
    private final ContainerDetector containerDetector;
    private final EmulatorConfig config;
    private final long archiveRetryBackoffMillis;
    private final LongSupplier nanoTime;
    private final CreateWait createWait;
    private final GelfLogListener gelfLogListener;
    private final SshDockerEndpoint sshEndpoint;
    private final PublishedPortAddress publishedPortAddress;

    /** Volumes whose shared-ownership root has already been initialised this process (run-once guard). */
    private final ConcurrentHashMap<String, Boolean> initializedSharedVolumes = new ConcurrentHashMap<>();
    private record TrustSeed(String name, Map<String, String> labels) {}
    private static final String TRUST_VOLUME_LABEL = "io.floci.ca-trust-volume";
    private final Set<String> pendingTrustVolumeCleanup = ConcurrentHashMap.newKeySet();
    private final Set<TrustSeed> pendingTrustSeedCleanup = ConcurrentHashMap.newKeySet();

    private final StripedLocks accessPointVolumeLocks = new StripedLocks(64);
    private final Map<String, String> initializedAccessPointVolumes = new ConcurrentHashMap<>();

    /** The volumes that a container being created may fill, see {@link #inTurn}. */
    private final KeyedWriteLocks<String> fillingVolumes = new KeyedWriteLocks<>();

    /** Daemon CPU count, resolved on first use. Null until then, so that empty can mean "unknown". */
    private final AtomicReference<Info> daemonCpuInfo = new AtomicReference<>();

    /** Whether the daemon is Docker Desktop, resolved on first use and kept. Null until then. */
    private final AtomicReference<Boolean> dockerDesktop = new AtomicReference<>();

    @Inject
    public ContainerLifecycleManager(DockerClient dockerClient,
                                     @StreamingDocker DockerClient streamingDockerClient,
                                     ImageProvider imageProvider,
                                     ContainerDetector containerDetector,
                                     EmulatorConfig config,
                                     GelfLogListener gelfLogListener,
                                     SshDockerEndpoint sshEndpoint,
                                     PublishedPortAddress publishedPortAddress) {
        this(dockerClient, streamingDockerClient, imageProvider, containerDetector, config,
                RetryingTarCopier.DEFAULT_BACKOFF_MS, System::nanoTime, TimeUnit.NANOSECONDS::sleep,
                gelfLogListener, sshEndpoint, publishedPortAddress);
    }

    public ContainerLifecycleManager(DockerClient dockerClient,
                                     DockerClient streamingDockerClient,
                                     ImageProvider imageProvider,
                                     ContainerDetector containerDetector,
                                     EmulatorConfig config) {
        this(dockerClient, streamingDockerClient, imageProvider, containerDetector, config,
                GelfLogListener.disabled(), SshDockerEndpoint.none(), PublishedPortAddress.everyInterface());
    }

    ContainerLifecycleManager(DockerClient dockerClient,
                              ImageProvider imageProvider,
                              ContainerDetector containerDetector,
                              EmulatorConfig config,
                              long archiveRetryBackoffMillis) {
        this(dockerClient, imageProvider, containerDetector, config, archiveRetryBackoffMillis,
                System::nanoTime, TimeUnit.NANOSECONDS::sleep);
    }

    ContainerLifecycleManager(DockerClient dockerClient,
                              ImageProvider imageProvider,
                              ContainerDetector containerDetector,
                              EmulatorConfig config,
                              long archiveRetryBackoffMillis,
                              LongSupplier nanoTime,
                              CreateWait createWait) {
        this(dockerClient, dockerClient, imageProvider, containerDetector, config, archiveRetryBackoffMillis,
                nanoTime, createWait, GelfLogListener.disabled(), SshDockerEndpoint.none(),
                PublishedPortAddress.everyInterface());
    }

    ContainerLifecycleManager(DockerClient dockerClient,
                              ImageProvider imageProvider,
                              ContainerDetector containerDetector,
                              EmulatorConfig config,
                              GelfLogListener gelfLogListener) {
        this(dockerClient, imageProvider, containerDetector, config, gelfLogListener,
                PublishedPortAddress.everyInterface());
    }

    ContainerLifecycleManager(DockerClient dockerClient,
                              ImageProvider imageProvider,
                              ContainerDetector containerDetector,
                              EmulatorConfig config,
                              GelfLogListener gelfLogListener,
                              PublishedPortAddress publishedPortAddress) {
        this(dockerClient, dockerClient, imageProvider, containerDetector, config,
                RetryingTarCopier.DEFAULT_BACKOFF_MS, System::nanoTime, TimeUnit.NANOSECONDS::sleep, gelfLogListener,
                SshDockerEndpoint.none(), publishedPortAddress);
    }

    private ContainerLifecycleManager(DockerClient dockerClient,
                                      DockerClient streamingDockerClient,
                                      ImageProvider imageProvider,
                                      ContainerDetector containerDetector,
                                      EmulatorConfig config,
                                      long archiveRetryBackoffMillis,
                                      LongSupplier nanoTime,
                                      CreateWait createWait,
                                      GelfLogListener gelfLogListener,
                                      SshDockerEndpoint sshEndpoint,
                                      PublishedPortAddress publishedPortAddress) {
        this.gelfLogListener = gelfLogListener;
        this.sshEndpoint = sshEndpoint;
        this.publishedPortAddress = publishedPortAddress;
        this.dockerClient = dockerClient;
        this.streamingDockerClient = streamingDockerClient;
        this.imageProvider = imageProvider;
        this.containerDetector = containerDetector;
        this.config = config;
        this.archiveRetryBackoffMillis = archiveRetryBackoffMillis;
        this.nanoTime = nanoTime;
        this.createWait = createWait;
    }

    // A container created in the log-driver mode dials the listener as it starts, a stopped one adopted
    // after a restart of Floci included, and the start fails when nothing listens there.
    private void startLogListener() {
        if (!gelfLogListener.enabled()) {
            return;
        }
        try {
            gelfLogListener.ensureStarted();
        } catch (IllegalStateException e) {
            LOG.warnv("{0}: a container that sends its log there will not start: {1}", e.getMessage(),
                    e.getCause() == null ? "" : e.getCause().getMessage());
        }
    }

    /** Pause between creation checks; tests advance the monotonic clock instead of sleeping. */
    @FunctionalInterface
    interface CreateWait {
        void sleep(long nanos) throws InterruptedException;
    }

    /**
     * Creates and immediately starts a container. Delegates to
     * {@link #create} and {@link #startCreated}. Suitable when no
     * filesystem modifications are needed between creation and start.
     *
     * @param spec the container specification
     * @return information about the created container including resolved endpoints and published ports
     */
    public ContainerInfo createAndStart(ContainerSpec spec) {
        return createAndStart(spec, false);
    }

    /**
     * Creates and starts a container for a specific Docker platform.
     *
     * @param platform Docker platform, such as {@code linux/arm64}, or null for the daemon's own
     */
    public ContainerInfo createAndStart(ContainerSpec spec, String platform) {
        return createAndStart(spec, platform, false);
    }

    /**
     * Creates a container, runs {@code beforeStart} against its id, then starts it, for a launch
     * that must put files into the container before the process inside it runs. The container is
     * removed again if the setup or the start fails.
     */
    public ContainerInfo createAndStart(ContainerSpec spec, Consumer<String> beforeStart) {
        String resolvedImage = imageProvider.ensureImageExists(spec.image());
        return createAndStart(spec, resolvedImage, null, false, beforeStart);
    }

    /** Starts a disposable container, reclaiming its anonymous volumes if startup fails. */
    public ContainerInfo createAndStartEphemeral(ContainerSpec spec) {
        return createAndStart(spec, true);
    }

    /**
     * Starts a disposable container for a specific Docker platform, reclaiming its anonymous
     * volumes if startup fails.
     *
     * @param platform Docker platform, such as {@code linux/amd64}, or null for the daemon's own
     */
    public ContainerInfo createAndStartEphemeral(ContainerSpec spec, String platform) {
        return createAndStart(spec, platform, true);
    }

    private ContainerInfo createAndStart(ContainerSpec spec, boolean removeAnonymousVolumes) {
        String resolvedImage = imageProvider.ensureImageExists(spec.image());
        return createAndStart(spec, resolvedImage, null, removeAnonymousVolumes, null);
    }

    private ContainerInfo createAndStart(ContainerSpec spec, String platform, boolean removeAnonymousVolumes) {
        String resolvedImage = imageProvider.ensureImageExists(spec.image(), platform);
        return createAndStart(spec, resolvedImage, platform, removeAnonymousVolumes, null);
    }

    private ContainerInfo createAndStart(ContainerSpec spec, String resolvedImage, String platform,
                                         boolean removeAnonymousVolumes, Consumer<String> beforeStart) {
        String containerId = create(spec, resolvedImage, platform, removeAnonymousVolumes);
        try {
            if (beforeStart != null) {
                beforeStart.accept(containerId);
            }
            return withPublishedHostPorts(startCreated(containerId, spec), spec);
        } catch (RuntimeException failure) {
            removeFailedContainer(containerId, failure, removeVolumesOnFailure(spec, removeAnonymousVolumes));
            throw failure;
        }
    }

    private static boolean removeVolumesOnFailure(ContainerSpec spec, boolean removeAnonymousVolumes) {
        return removeAnonymousVolumes || spec.readonlyRootfs();
    }

    private void removeFailedContainer(String containerId, RuntimeException failure, boolean removeAnonymousVolumes) {
        if (!removeAnonymousVolumes) {
            removeIfExists(containerId);
            return;
        }
        try {
            removeIfExistsStrict(containerId, true);
        } catch (RuntimeException cleanupFailure) {
            failure.addSuppressed(cleanupFailure);
        }
    }

    /**
     * Resolves the image a container launch is about to run, pulling it as {@code policy} says.
     * A spec built from the returned image id runs exactly that image,
     * whatever a later pull of the same reference moves its tag to.
     *
     * @param platform the Docker platform the container runs, such as {@code linux/amd64}, or null
     *        for the daemon's own
     */
    public LaunchImage resolveImageForLaunch(String image, ImagePullPolicy policy, String platform) {
        return imageProvider.resolveForLaunch(image, policy, platform);
    }

    /**
     * Creates a container without starting it. Use {@link #startCreated} to
     * start it after any pre-start setup (e.g. copying files into the
     * container filesystem).
     *
     * @param spec the container specification
     * @return the container ID
     */
    public String create(ContainerSpec spec) {
        String resolvedImage = imageProvider.ensureImageExists(spec.image());
        return create(spec, resolvedImage, null);
    }

    /** Creates a container Docker removes as soon as its process exits. */
    public String createAutoRemoving(ContainerSpec spec) {
        String resolvedImage = imageProvider.ensureImageExists(spec.image());
        return create(spec, resolvedImage, null, true, true);
    }

    /**
     * Creates a container for a specific Docker platform.
     *
     * @param spec the container specification
     * @param platform Docker platform, such as {@code linux/arm64}
     * @return the container ID
     */
    public String create(ContainerSpec spec, String platform) {
        String resolvedImage = imageProvider.ensureImageExists(spec.image(), platform);
        return create(spec, resolvedImage, platform);
    }

    private String create(ContainerSpec spec, String resolvedImage, String platform) {
        return create(spec, resolvedImage, platform, false);
    }

    private String create(ContainerSpec spec, String resolvedImage, String platform, boolean removeAnonymousVolumes) {
        return create(spec, resolvedImage, platform, removeAnonymousVolumes, false);
    }

    private String create(ContainerSpec spec, String resolvedImage, String platform, boolean removeAnonymousVolumes,
                          boolean autoRemove) {
        String containerId = createWithCaBundle(spec, resolvedImage, platform, removeAnonymousVolumes, autoRemove);
        if (spec.hasNetworkConfiguration()) {
            try {
                attachNetworkBeforeStart(containerId, spec);
            } catch (RuntimeException e) {
                removeFailedContainer(containerId, e, removeVolumesOnFailure(spec, removeAnonymousVolumes));
                throw new IllegalStateException(
                        "Failed to attach pre-start network configuration for container " + containerId, e);
            }
        }
        for (String network : spec.joinedNetworks()) {
            try {
                dockerClient.connectToNetworkCmd().withContainerId(containerId).withNetworkId(network).exec();
            } catch (RuntimeException e) {
                removeFailedContainer(containerId, e, removeVolumesOnFailure(spec, removeAnonymousVolumes));
                throw new IllegalStateException("Could not connect container " + containerId + " to Docker network "
                        + network + ": " + e.getMessage(), e);
            }
        }
        return containerId;
    }

    private String createWithCaBundle(ContainerSpec spec, String resolvedImage, String platform,
                                      boolean removeAnonymousVolumes, boolean autoRemove) {
        LOG.debugv("Creating container from spec: image={0}, name={1}", spec.image(), spec.name());

        // Built once: a dynamic port binding allocates its host port here.
        HostConfig hostConfig = buildHostConfig(spec);
        if (autoRemove) {
            hostConfig.withAutoRemove(true);
        }
        Optional<Path> caBundle = ContainerCaBundle.hostPath(config);
        if (caBundle.isEmpty()) {
            return createContainer(spec, resolvedImage, platform, hostConfig, spec.env());
        }
        String volume = spec.readonlyRootfs() ? trustVolumeName(spec.name()) : null;
        String trustDirectory = volume != null ? "/floci-trust-" + UUID.randomUUID() : ContainerCaBundle.CONTAINER_DIR;
        List<String> env = ContainerCaBundle.appendEnv(spec.env(), trustDirectory);
        Path javaTrustStore = null;
        List<String> jvmImageEnv = List.of();
        if (spec.javaTrustStore()) {
            Optional<Path> trustStore = ContainerCaBundle.javaTrustStoreHostPath(config);
            Optional<List<String>> imageEnv = trustStore.isPresent() ? imageEnv(resolvedImage) : Optional.empty();
            if (imageEnv.isPresent()) {
                javaTrustStore = trustStore.get();
                jvmImageEnv = imageEnv.get();
                env = ContainerCaBundle.appendJavaTrustEnv(env, jvmImageEnv, trustDirectory);
            }
        }
        if (spec.httpsFlociEndpoint() != null && (!spec.javaTrustStore() || javaTrustStore != null)
                && !ContainerCaBundle.namesOwnTrustStore(spec.env(), jvmImageEnv)) {
            env = withHttpsFlociEndpoint(env, spec.httpsFlociEndpoint());
        }
        List<Mount> originalMounts = hostConfig.getMounts();
        if (spec.readonlyRootfs()) {
            // Docker 28 requires a source name for a read-only volume mount. ECS owns its lifetime.
            List<Mount> mounts = originalMounts == null ? new ArrayList<>() : new ArrayList<>(originalMounts);
            Map<String, String> labels = mergedLabels(spec.labels());
            labels.put(TRUST_VOLUME_LABEL, "true");
            mounts.add(new Mount().withType(MountType.VOLUME).withSource(volume).withTarget(trustDirectory).withReadOnly(true)
                    .withVolumeOptions(new VolumeOptions().withNoCopy(true).withLabels(labels)));
            hostConfig.withMounts(mounts);
        }
        String containerId;
        try {
            containerId = createContainer(spec, resolvedImage, platform, hostConfig, env);
        } finally {
            // Even a create whose response was lost may have allocated the named mount.
            if (volume != null) {
                pendingTrustVolumeCleanup.add(volume);
            }
        }
        boolean copied = spec.readonlyRootfs()
                ? populateReadOnlyTrustVolume(spec, containerId, volume, resolvedImage, platform,
                        caBundle.get(), javaTrustStore)
                : copyCaBundle(containerId, caBundle.get(), javaTrustStore);
        if (copied) {
            return containerId;
        }
        // SSL_CERT_FILE and friends replace the image's trust store, and so does JAVA_TOOL_OPTIONS
        // the JVM's, so they must never name a file that is not there. Start over without them: the
        // container keeps its own trust, and the spec's own environment names Floci over http.
        if (removeVolumesOnFailure(spec, removeAnonymousVolumes)) {
            removeIfExistsStrict(containerId, true);
        } else {
            dockerClient.removeContainerCmd(containerId).withForce(true).exec();
        }
        if (volume != null) {
            removeVolume(volume);
        }
        hostConfig.withMounts(originalMounts);
        return createContainer(spec, resolvedImage, platform, hostConfig, spec.env());
    }

    /** The private volume owned by a read-only task container, also derivable when recovering its task handle. */
    public static String trustVolumeName(String containerName) {
        return "floci-trust-" + (containerName == null ? UUID.randomUUID()
                : Digests.sha256Hex(containerName));
    }

    // Seed just the target's trust volume through the Docker API. This also works with a remote daemon:
    // neither a host bind path nor a writable task root filesystem is needed. The helper never starts.
    private boolean populateReadOnlyTrustVolume(ContainerSpec spec, String containerId, String volume, String image,
                                                String platform, Path bundle, Path javaTrustStore) {
        try {
            Mount writable = new Mount().withType(MountType.VOLUME).withSource(volume)
                    .withTarget(ContainerCaBundle.CONTAINER_DIR).withVolumeOptions(new VolumeOptions().withNoCopy(true));
            String attempt = UUID.randomUUID().toString();
            String helperName = "floci-trust-seed-" + attempt;
            Map<String, String> labels = mergedLabels(spec.labels());
            labels.put(CREATE_ATTEMPT_LABEL, attempt);
            CreateContainerCmd create = dockerClient.createContainerCmd(image).withName(helperName).withLabels(labels)
                    .withEntrypoint("/unused").withHostConfig(HostConfig.newHostConfig().withNetworkMode("none")
                            .withMounts(List.of(writable)));
            if (platform != null) {
                create.withPlatform(platform);
            }
            String helperId;
            try {
                helperId = createWithRecovery(create, helperName, labels);
            } catch (RuntimeException failure) {
                if (mayHaveCreatedContainer(failure)) {
                    // A delayed response or an unreadable inventory may have exhausted the recovery budget.
                    pendingTrustSeedCleanup.add(new TrustSeed(helperName, labels));
                }
                throw failure;
            }
            try {
                return copyCaBundle(helperId, bundle, javaTrustStore);
            } finally {
                try {
                    removeIfExistsStrict(helperId, true);
                } catch (RuntimeException cleanupFailure) {
                    pendingTrustSeedCleanup.add(new TrustSeed(helperName, labels));
                    LOG.warnv(cleanupFailure, "Will retry removing CA seed helper {0}", helperId);
                }
            }
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not prepare the CA volume for read-only container {0}", containerId);
            return false;
        }
    }

    /** Retries seed cleanup after transient daemon errors, including when the task was removed first. */
    public void retryTrustSeedCleanup() {
        for (TrustSeed seed : pendingTrustSeedCleanup) {
            try {
                findByNameStrict(seed.name()).filter(container -> matchesSpec(container, seed.labels()))
                        .ifPresent(container -> removeIfExistsStrict(container.getId(), true));
                pendingTrustSeedCleanup.remove(seed);
            } catch (RuntimeException failure) {
                LOG.debugv(failure, "CA seed cleanup pending for {0}", seed.name());
            }
        }
        Set<String> unused = new HashSet<>(pendingTrustVolumeCleanup);
        if (!unused.isEmpty()) {
            // One inventory for all outstanding volumes, including callers without an ECS task handle.
            // Docker also refuses removal if a mount was attached after the inventory was read.
            ListVolumesResponse inUse = dockerClient.listVolumesCmd().withDanglingFilter(false)
                    .withFilter("label", List.of(TRUST_VOLUME_LABEL + "=true")).exec();
            for (InspectVolumeResponse volume : inUse.getVolumes()) {
                unused.remove(volume.getName());
            }
            unused.forEach(this::removeVolume);
        }
    }

    /**
     * {@code env} with Floci's own {@code AWS_ENDPOINT_URL} and {@code FLOCI_ENDPOINT} naming {@code httpsEndpoint}
     * where they name the same host and port over http. Floci's entry for each is the first: a launcher puts the
     * workload's own entries after Floci's, and Docker gives the container the last. So a value the workload set
     * itself is kept, even one naming Floci over http.
     */
    static List<String> withHttpsFlociEndpoint(List<String> env, String httpsEndpoint) {
        String httpEndpoint = "http://" + httpsEndpoint.substring("https://".length());
        Set<String> seen = new HashSet<>();
        List<String> upgraded = new ArrayList<>(env.size());
        for (String entry : env) {
            int separator = entry.indexOf('=');
            String key = separator < 0 ? entry : entry.substring(0, separator);
            boolean floci = seen.add(key) && (key.equals("AWS_ENDPOINT_URL") || key.equals("FLOCI_ENDPOINT"));
            upgraded.add(floci && entry.equals(key + "=" + httpEndpoint) ? key + "=" + httpsEndpoint : entry);
        }
        return upgraded;
    }

    private String createContainer(ContainerSpec spec, String resolvedImage, String platform,
                                   HostConfig hostConfig, List<String> env) {
        CreateContainerCmd createCmd = dockerClient.createContainerCmd(resolvedImage)
                .withHostConfig(hostConfig);

        if (platform != null && !platform.isBlank()) {
            createCmd.withPlatform(platform);
        }

        if (spec.name() != null) {
            createCmd.withName(spec.name());
        }
        if (spec.user() != null && !spec.user().isBlank()) {
            createCmd.withUser(spec.user());
        }
        if (spec.dnsName() != null) {
            createCmd.withHostName(spec.dnsName()).withAliases(spec.dnsName());
        }
        if (env != null && !env.isEmpty()) {
            createCmd.withEnv(env);
        }
        if (spec.cmd() != null && !spec.cmd().isEmpty()) {
            createCmd.withCmd(spec.cmd());
        }
        if (spec.entrypoint() != null && !spec.entrypoint().isEmpty()) {
            createCmd.withEntrypoint(spec.entrypoint());
        }
        if (spec.workingDir() != null && !spec.workingDir().isBlank()) {
            createCmd.withWorkingDir(spec.workingDir());
        }
        if (spec.healthCheck() != null) {
            createCmd.withHealthcheck(spec.healthCheck());
        }
        // A container sharing a network namespace (host, none, container:<id>) has no endpoint
        // of its own for Docker to expose a port on, and the daemon refuses an exposed port
        // together with container:<id> ("conflicting options: port exposing and the container
        // type network mode"). The spec keeps the ports: resolveEndpoints still answers them
        // through the namespace's owner.
        if (spec.exposedPorts() != null && !spec.exposedPorts().isEmpty() && !spec.sharesNetworkNamespace()) {
            ExposedPort[] exposed = spec.exposedPorts().stream()
                    .map(ExposedPort::tcp)
                    .toArray(ExposedPort[]::new);
            createCmd.withExposedPorts(exposed);
        }
        // A fresh id per create() call, not per spec: two calls can carry identical image, name,
        // and labels (a second, genuinely concurrent caller racing on the same fixed name), and
        // matchesSpec must be able to tell that apart from a replay of THIS call's own create
        // hitting a lost-response conflict, see createWithRecovery.
        String createAttemptId = UUID.randomUUID().toString();
        Map<String, String> labels = mergedLabels(spec.labels());
        labels.put(CREATE_ATTEMPT_LABEL, createAttemptId);
        createCmd.withLabels(labels);

        String budgetedService = serviceBudget(labels);
        if (budgetedService != null) {
            DockerServiceBudget.reserve(budgetedService, config.docker().serviceMaxContainers().get(budgetedService));
        }
        String containerId;
        try {
            containerId = inTurn(hostConfig, () -> createWithRecovery(createCmd, spec.name(), labels));
            DockerContainerServices.record(containerId, spec.name(), labels);
        } catch (DockerException e) {
            if (ContainerRejectedException.isRejection(e)) {
                throw new ContainerRejectedException(e);
            }
            throw e;
        } finally {
            if (budgetedService != null) {
                DockerServiceBudget.release(budgetedService);
            }
        }
        LOG.infov("Created container {0} (name={1}, not yet started)", containerId, spec.name());
        return containerId;
    }

    /**
     * Runs {@code create} while no other create has a named volume of this one's. As part of a create, Docker copies
     * what the image has at a mount's path into the volume if that is empty. Two creates at once would fill it
     * together, and one fails with "failed to mkdir ...: file exists". Creates that share no volume, or mount it with
     * {@code NoCopy}, don't wait for each other.
     */
    private String inTurn(HostConfig hostConfig, Supplier<String> create) {
        // In one order for all, so that two creates that share several volumes never wait for each other's.
        List<String> volumes = volumesToFill(hostConfig).distinct().sorted().toList();
        int taken = 0;
        try {
            for (String volume : volumes) {
                // Tried first, as acquire refuses an interrupted thread even where it need not wait.
                if (!fillingVolumes.tryAcquire(volume)) {
                    fillingVolumes.acquire(volume);
                }
                taken++;
            }
            return create.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while another container was created on volume "
                    + volumes.get(taken), e);
        } finally {
            volumes.subList(0, taken).forEach(fillingVolumes::release);
        }
    }

    /** The named volumes that Docker copies the image's files into where they are empty. */
    private static Stream<String> volumesToFill(HostConfig hostConfig) {
        Stream<String> mounted = Objects.requireNonNullElse(hostConfig.getMounts(), List.<Mount>of()).stream()
                .filter(mount -> mount.getType() == MountType.VOLUME && mount.getSource() != null)
                .filter(mount -> mount.getVolumeOptions() == null
                        || !Boolean.TRUE.equals(mount.getVolumeOptions().getNoCopy()))
                .map(Mount::getSource);
        // A bind can name a volume in place of a host path, as in a --volume of the configured Docker flags.
        Stream<String> bound = Arrays.stream(hostConfig.getBinds())
                .filter(bind -> !Boolean.TRUE.equals(bind.getNoCopy()))
                .map(Bind::getPath)
                .filter(source -> !source.contains("/") && !source.contains("\\"));
        return Stream.concat(mounted, bound);
    }

    /** The service of a container to create when {@code floci.docker.service-max-containers} gives it a budget. */
    private String serviceBudget(Map<String, String> labels) {
        if (config == null || config.docker() == null) {
            return null;
        }
        Map<String, Integer> budgets = config.docker().serviceMaxContainers();
        if (budgets == null || budgets.isEmpty()) {
            return null;
        }
        String service = ContainerStorageHelper.labelValue(labels, ContainerStorageHelper.SERVICE_LABEL);
        return service != null && budgets.containsKey(service) ? service : null;
    }

    /**
     * Docker may have accepted a named create even when the response is lost. The transport
     * can surface the I/O failure directly or replay the request and receive a name conflict.
     * In either case, look up the name and adopt only the container with this call's attempt label.
     *
     * <p>The container may take time to appear in the list. Poll for up to one configured Docker
     * API timeout using monotonic elapsed time. Each lookup retains its own transport timeout.
     */
    private String createWithRecovery(CreateContainerCmd createCmd, String name,
                                      Map<String, String> expectedLabels) {
        try {
            return createCmd.exec().getId();
        } catch (RuntimeException e) {
            if (name == null || !mayHaveCreatedContainer(e)) {
                throw e;
            }
            long started = nanoTime.getAsLong();
            long budget = config.docker().apiTimeout().toNanos();
            int attempt = 0;
            while (!Thread.currentThread().isInterrupted()) {
                if (attempt > 0 && nanoTime.getAsLong() - started >= budget) {
                    break;
                }
                Optional<Container> existing;
                try {
                    existing = findByNameStrict(name);
                } catch (RuntimeException lookupFailure) {
                    // An unreadable inventory is not evidence that creation is still pending.
                    e.addSuppressed(lookupFailure);
                    throw e;
                }
                if (Thread.currentThread().isInterrupted()) {
                    break;
                }
                if (existing.isPresent()) {
                    if (matchesSpec(existing.get(), expectedLabels)) {
                        LOG.infov("Recovered container {0} after losing the create response for {1}",
                                existing.get().getId(), name);
                        return existing.get().getId();
                    }
                    break;
                }
                long remaining = budget - (nanoTime.getAsLong() - started);
                if (remaining <= 0) {
                    break;
                }
                if (attempt == 0) {
                    LOG.infov("Waiting for container {0} after losing its create response", name);
                }
                attempt++;
                long delay = TimeUnit.MILLISECONDS.toNanos(DockerRetry.backoffDelay(
                        attempt, RetryingDockerHttpClient.BACKOFF_MS, DockerRetry.BACKOFF_CAP_MS));
                try {
                    createWait.sleep(Math.min(remaining, delay));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    e.addSuppressed(interrupted);
                    break;
                }
            }
            throw e;
        }
    }

    private static boolean mayHaveCreatedContainer(RuntimeException failure) {
        if (failure instanceof DockerException response && response.getHttpStatus() > 0) {
            return response instanceof ConflictException;
        }
        return DockerRetry.isTransientIo(failure);
    }

    /**
     * Applies endpoint IPAM while the container is still in CREATED state. docker-java does not
     * expose Docker's {@code NetworkingConfig} on create, but it does expose the equivalent
     * network-connect endpoint, so the container is reconnected before it starts, with the alias
     * of its {@code dnsName} it was created with, which the endpoint it left took with it.
     */
    private void attachNetworkBeforeStart(String containerId, ContainerSpec spec) {
        if (!connectsAfterStart(spec)) {
            dockerClient.disconnectFromNetworkCmd()
                    .withContainerId(containerId)
                    .withNetworkId(spec.networkMode())
                    .exec();
        }
        ContainerNetwork endpoint = new ContainerNetwork().withIpamConfig(new LinkLocalIpam(spec.linkLocalIps()));
        if (spec.dnsName() != null) {
            endpoint.withAliases(spec.dnsName());
        }
        dockerClient.connectToNetworkCmd()
                .withContainerId(containerId)
                .withNetworkId(spec.networkMode())
                .withContainerNetwork(endpoint)
                .exec();
    }

    /**
     * Docker Engine accepts LinkLocalIPs, but docker-java omits the model property. Registered for
     * reflection because Jackson finds the added getter reflectively in a native image.
     */
    @RegisterForReflection
    private static final class LinkLocalIpam extends ContainerNetwork.Ipam {
        private final List<String> linkLocalIps;

        private LinkLocalIpam(List<String> linkLocalIps) {
            this.linkLocalIps = List.copyOf(linkLocalIps);
        }

        @JsonProperty("LinkLocalIPs")
        public List<String> getLinkLocalIps() {
            return linkLocalIps;
        }
    }

    /**
     * Copies the CA bundle into the created, not yet started, container so runtimes that read
     * {@code SSL_CERT_FILE} and friends at init find it, and beside it the Java trust store, when
     * {@code javaTrustStore} is not null, for the JVMs {@code JAVA_TOOL_OPTIONS} points at it. A copy
     * rather than a bind mount because when Floci itself runs in Docker its persistent path is not a
     * host path the daemon can mount. Returns false, after logging why, when a copy failed; an image
     * without {@code /etc} is the expected reason, and the caller then recreates the container
     * without the trust variables.
     */
    private boolean copyCaBundle(String containerId, Path bundle, Path javaTrustStore) {
        try {
            copyIntoContainerDir(containerId, bundle, ContainerCaBundle.FILE_NAME);
            LOG.debugv("Copied the CA bundle into container {0} at {1}", containerId, ContainerCaBundle.CONTAINER_PATH);
            if (javaTrustStore != null) {
                copyIntoContainerDir(containerId, javaTrustStore, ContainerCaBundle.JAVA_TRUST_STORE_FILE_NAME);
            }
            return true;
        } catch (Exception e) {
            LOG.warnv(e, "Could not copy the CA bundle or its Java trust store into container {0}; creating it"
                    + " again without the trust variables, so it keeps its own trust store and will not trust"
                    + " Floci HTTPS: {1}",
                    containerId, e.getMessage());
            return false;
        }
    }

    /**
     * Copies the CA bundle's Java trust store into {@code containerId} at
     * {@link ContainerCaBundle#JAVA_TRUST_STORE_PATH}, for a container whose JVMs are then pointed at
     * it, as {@link ContainerCaBundle#JAVA_TRUST_SHELL_LINE} does, and whose spec does not ask for it,
     * as {@link ContainerBuilder.Builder#withJavaTrustStore} does. Returns whether it is there: false
     * when TLS is off, the boot wrote no trust store, or the copy failed, which is logged; the JVMs then
     * keep the image's trust store.
     */
    public boolean copyJavaTrustStore(String containerId) {
        Optional<Path> trustStore = ContainerCaBundle.javaTrustStoreHostPath(config);
        if (trustStore.isEmpty()) {
            return false;
        }
        try {
            copyIntoContainerDir(containerId, trustStore.get(), ContainerCaBundle.JAVA_TRUST_STORE_FILE_NAME);
            return true;
        } catch (Exception e) {
            LOG.warnv("Could not copy the Java trust store into container {0}, whose JVMs keep the image''s trust"
                    + " store and will not trust Floci HTTPS: {1}", containerId, e.getMessage());
            return false;
        }
    }

    // Copies a file of the CA bundle's to the container's ContainerCaBundle.CONTAINER_DIR as name, readable by
    // any user, so a non-root USER can read it.
    private void copyIntoContainerDir(String containerId, Path file, String name) throws IOException {
        RetryingTarCopier.copyBytes(dockerClient, containerId, ContainerCaBundle.CONTAINER_DIR, name,
                Files.readAllBytes(file), 0644, RetryingTarCopier.DEFAULT_MAX_ATTEMPTS, archiveRetryBackoffMillis);
    }

    /**
     * Confirms a name-conflicting container is the one THIS create() call produced, not a stale or
     * differently-owned container, and not one from a genuinely concurrent create() sharing the same
     * fixed name, image, and spec labels. It must carry every label this call would have applied,
     * including a {@link #CREATE_ATTEMPT_LABEL} equal to this call's {@code createAttemptId}: the
     * one part of the label set a different concurrent call could never coincidentally reproduce,
     * and on its own sufficient proof of ownership.
     *
     * <p>Deliberately does NOT compare the image. The list API reports {@code getImage()} as an
     * image ID/digest rather than the tag once that tag has been re-pulled, retagged, or removed, so
     * a tag comparison would reject this call's own container and leak it untracked, the failure
     * this recovery exists to prevent, arising precisely under the daemon churn that makes a lost
     * create response likely. The attempt-id match already excludes every foreign container.
     */
    private static boolean matchesSpec(Container existing, Map<String, String> expectedLabels) {
        Map<String, String> actualLabels = existing.getLabels();
        return actualLabels != null && actualLabels.entrySet().containsAll(expectedLabels.entrySet());
    }

    /**
     * Starts a previously created container and resolves its endpoints.
     *
     * @param containerId the container ID returned by {@link #create}
     * @param spec the original spec (needed for network and endpoint resolution)
     * @return information about the running container including resolved endpoints
     */
    public ContainerInfo startCreated(String containerId, ContainerSpec spec) {
        startContainer(containerId);
        LOG.infov("Started container {0}", containerId);

        if (spec.networkMode() != null && !spec.networkMode().isBlank()
                && connectsAfterStart(spec) && !spec.hasNetworkConfiguration()) {
            try {
                dockerClient.connectToNetworkCmd()
                        .withContainerId(containerId)
                        .withNetworkId(spec.networkMode())
                        .exec();
                LOG.debugv("Connected container {0} to network {1}", containerId, spec.networkMode());
            } catch (NotFoundException e) {
                // Docker answers 404 when the network does not exist, which fails a container that
                // joins at creation, or when the container is already gone. Either way it cannot
                // reach its network, so fail the start instead of leaving it on the default bridge.
                // Docker's message says which of the two was missing.
                throw new IllegalStateException("Could not connect container " + containerId
                        + " to Docker network " + spec.networkMode() + ": " + e.getMessage(), e);
            } catch (Exception e) {
                LOG.warnv("Could not connect container {0} to network {1}: {2}",
                        containerId, spec.networkMode(), e.getMessage());
            }
        }

        Map<Integer, EndpointInfo> endpoints = resolveEndpoints(containerId, spec);
        return new ContainerInfo(containerId, endpoints);
    }

    private ContainerInfo withPublishedHostPorts(ContainerInfo info, ContainerSpec spec) {
        if (!spec.publishesPorts()) {
            return info;
        }

        InspectContainerResponse inspect = dockerClient.inspectContainerCmd(info.containerId()).exec();
        Map<Integer, Integer> publishedHostPorts = new HashMap<>();
        for (Integer containerPort : spec.portBindings().keySet()) {
            OptionalInt published = readPublishedHostPort(inspect, containerPort);
            if (published.isPresent()) {
                publishedHostPorts.put(containerPort, published.getAsInt());
            }
        }
        return new ContainerInfo(info.containerId(), info.endpoints(), publishedHostPorts);
    }

    /**
     * Starts {@code containerId}, treating "already running" as success and translating
     * crun/runc's kernel-keyring-quota error into a message that names the actual cause and a fix,
     * instead of the misleading "Disk quota exceeded" the OCI runtime reports. Transient socket
     * blips are retried below this call, at the transport seam
     * ({@link RetryingDockerHttpClient}); no retry may live here, where it would compound backoff
     * on the transport's already-exhausted budget.
     *
     * <p>The 304 handling is what makes the transport's replay safe: when the daemon honoured a
     * start whose response was lost to a broken pipe, the replayed start meets HTTP 304, a
     * successful response at transport level, which docker-java converts to
     * {@link NotModifiedException} above it. That reports the outcome we wanted and is swallowed.
     * Letting it escape would turn a recovered blip into a hard launch failure, the exact bug
     * the retry exists to remove.
     *
     * <p>Package-private so tests can verify a given call site routes through this translation
     * rather than a raw {@code dockerClient.startContainerCmd(...)} call.
     */
    void startContainer(String containerId) {
        startLogListener();
        try {
            dockerClient.startContainerCmd(containerId).exec();
        } catch (NotModifiedException alreadyRunning) {
            LOG.debugv("Container {0} was already running (304), treating start as done",
                    containerId);
        } catch (DockerException e) {
            String message = e.getMessage();
            if (message != null && KEYRING_QUOTA_PATTERN.matcher(message).find()) {
                throw new IllegalStateException(
                        "Container start failed: the container runtime's kernel session-keyring is "
                                + "out of quota (kernel.keys.maxkeys), not disk space. This is common "
                                + "under many concurrent containers on podman machine's default Fedora "
                                + "CoreOS sysctls (200 keys per uid). Raise the limit in the VM, e.g.: "
                                + "podman machine ssh \"sudo sysctl -w kernel.keys.maxkeys=20000 "
                                + "kernel.keys.maxbytes=2000000\". Original error: " + message, e);
            }
            throw e;
        }
    }

    /**
     * Stops and removes a container, closing any associated log stream.
     *
     * @param containerId the container ID to stop and remove
     * @param logStream optional log stream to close (may be null)
     */
    public void stopAndRemove(String containerId, Closeable logStream) {
        stopAndRemove(containerId, logStream, 5);
    }

    /**
     * Stops and removes a container, closing any associated log stream.
     *
     * @param containerId the container ID to stop and remove
     * @param logStream optional log stream to close (may be null)
     * @param stopTimeoutSeconds seconds to wait for the container to stop cleanly after
     *        SIGTERM before Docker sends SIGKILL. Must be a non-negative integer.
     */
    public void stopAndRemove(String containerId, Closeable logStream, int stopTimeoutSeconds) {
        boolean stoppedOrMissing = stop(containerId, stopTimeoutSeconds);
        readLastLogLines(logStream);

        // Force removal is the recovery path when Docker could not stop the container cleanly. It also
        // terminates the follow-log transport, allowing its terminal callback to drain the final tail.
        boolean removedOrMissing = false;
        try {
            dockerClient.removeContainerCmd(containerId).withForce(true).exec();
            removedOrMissing = true;
            LOG.debugv("Removed container {0}", containerId);
        } catch (NotFoundException e) {
            // Already gone
            removedOrMissing = true;
        } catch (Exception e) {
            LOG.warnv("Error removing container {0}: {1}", containerId, e.getMessage());
        }

        if (logStream != null && (stoppedOrMissing || removedOrMissing)) {
            closeLogStreamAfterContainerStop(logStream);
        }
    }

    /**
     * A log read on a timer ({@link ContainerLogStreamer#attachPolled}) has not seen what the container
     * wrote since its last read, and cannot once the container is removed, so read it between the stop
     * and the removal. A follow stream needs nothing: the removal ends it and it drains its own tail.
     */
    private static void readLastLogLines(Closeable logStream) {
        if (logStream instanceof PolledLogHandle polled) {
            polled.drainBeforeRemove();
        }
    }

    /**
     * Reads what a polled log has not seen yet, for a caller that force-removes its container itself
     * instead of going through {@link #stopAndRemove}: once the container is gone its log cannot be read.
     */
    public void readLogBeforeRemoval(Closeable logStream) {
        readLastLogLines(logStream);
    }

    /**
     * Stops a container and leaves it in place, for its output to be read before it is removed: one that
     * had already exited, or is gone, counts as stopped.
     *
     * @param stopTimeoutSeconds seconds to wait for the container to stop cleanly after
     *        SIGTERM before Docker sends SIGKILL. Must be a non-negative integer.
     * @return whether the container is stopped or already missing
     */
    public boolean stop(String containerId, int stopTimeoutSeconds) {
        LOG.infov("Stopping container {0}", containerId);
        try {
            dockerClient.stopContainerCmd(containerId).withTimeout(stopTimeoutSeconds).exec();
            return true;
        } catch (NotFoundException e) {
            LOG.debugv("Container {0} not found (already removed)", containerId);
            return true;
        } catch (NotModifiedException e) {
            // HTTP 304: the container had already exited, which is the outcome the stop wanted.
            LOG.debugv("Container {0} had already stopped", containerId);
            return true;
        } catch (Exception e) {
            LOG.warnv("Error stopping container {0}: {1}", containerId, e.getMessage());
            return false;
        }
    }

    /**
     * Releases lifecycle ownership of a log stream after its container has stopped. Docker's terminal
     * callback normally flushes the final tail; a bounded fallback handles a broken transport.
     */
    public void closeLogStreamAfterContainerStop(Closeable logStream) {
        try {
            logStream.close();
        } catch (Exception e) {
            LOG.debugv("Error closing log stream: {0}", e.getMessage());
        }
    }

    /**
     * Stops and removes a container, failing when Docker cannot confirm removal.
     *
     * <p>Most emulator shutdown paths intentionally use best-effort cleanup through
     * {@link #stopAndRemove(String, Closeable)}. Resource-deletion paths that must retain their
     * persisted record for a retry use this stricter variant instead. The log stream is closed
     * only once the container is gone; when removal fails it is left open for the retry.
     * A concurrent Docker removal is given up to five seconds to finish, followed by an
     * independent absence check before cleanup succeeds.
     */
    public void stopAndRemoveStrict(String containerId, Closeable logStream) {
        stopAndRemoveStrict(containerId, logStream, 5);
    }

    public void stopAndRemoveStrict(String containerId, Closeable logStream, int stopTimeoutSeconds) {
        stopAndRemoveStrict(containerId, logStream, stopTimeoutSeconds, false);
    }

    /**
     * Stops and removes a container, reporting whether Docker confirmed it gone, for a caller that
     * holds something of the container's, such as a link-local address, that must not be handed on
     * while the container survives. A failure is logged rather than thrown, and the log stream is
     * left open, as {@link #stopAndRemoveStrict(String, Closeable)} leaves it.
     */
    public boolean stopAndConfirmRemoved(String containerId, Closeable logStream, int stopTimeoutSeconds,
                                         boolean removeAnonymousVolumes) {
        try {
            stopAndRemoveStrict(containerId, logStream, stopTimeoutSeconds, removeAnonymousVolumes);
            return true;
        } catch (RuntimeException e) {
            LOG.warnv("Container {0} was not confirmed removed: {1}", containerId, e.getMessage());
            return false;
        }
    }

    /** Reports a confirmed stop before removal or log draining can block. */
    public boolean stopAndConfirmRemoved(String containerId, Closeable logStream, int stopTimeoutSeconds,
                                         boolean removeAnonymousVolumes, Runnable onStopped) {
        try {
            stopAndRemoveStrict(containerId, logStream, stopTimeoutSeconds, removeAnonymousVolumes, onStopped);
            return true;
        } catch (RuntimeException e) {
            LOG.warnv("Container {0} was not confirmed removed: {1}", containerId, e.getMessage());
            return false;
        }
    }

    /** Strict teardown that can also reclaim the container's anonymous volumes. */
    public void stopAndRemoveStrict(String containerId, Closeable logStream, int stopTimeoutSeconds,
                                     boolean removeAnonymousVolumes) {
        stopAndRemoveStrict(containerId, logStream, stopTimeoutSeconds, removeAnonymousVolumes, () -> { });
    }

    /** Strict teardown with a notification as soon as the container cannot send more traffic. */
    public void stopAndRemoveStrict(String containerId, Closeable logStream, int stopTimeoutSeconds,
                                    boolean removeAnonymousVolumes, Runnable onStopped) {
        LOG.infov("Stopping container {0}", containerId);

        Exception stopFailure = null;
        try {
            dockerClient.stopContainerCmd(containerId).withTimeout(stopTimeoutSeconds).exec();
        } catch (NotFoundException e) {
            LOG.debugv("Container {0} not found (already removed)", containerId);
            onStopped.run();
            closeLogStreamIfPresent(logStream);
            return;
        } catch (NotModifiedException e) {
            // HTTP 304: the container had already exited, which is the outcome the stop wanted.
            LOG.debugv("Container {0} had already stopped", containerId);
        } catch (Exception e) {
            stopFailure = e;
            LOG.warnv("Error stopping container {0}: {1}", containerId, e.getMessage());
        }
        if (stopFailure == null) {
            onStopped.run();
        }
        readLastLogLines(logStream);

        try {
            RemoveContainerCmd remove = dockerClient.removeContainerCmd(containerId).withForce(true);
            if (removeAnonymousVolumes) {
                remove.withRemoveVolumes(true);
            }
            remove.exec();
            LOG.debugv("Removed container {0}", containerId);
        } catch (NotFoundException e) {
            // Already gone, so cleanup succeeded.
        } catch (Exception e) {
            boolean absent = presenceOf(containerId) == ContainerPresence.ABSENT;
            if (!absent && e instanceof ConflictException) {
                absent = awaitConcurrentRemoval(containerId);
            }
            if (!absent) {
                IllegalStateException cleanupFailure = new IllegalStateException(
                        "Failed to remove container " + containerId, e);
                if (stopFailure != null) {
                    cleanupFailure.addSuppressed(stopFailure);
                }
                // Retain the stream and original failure for the caller's retry.
                throw cleanupFailure;
            }
            LOG.debugv("Container {0} is absent after its removal response failed", containerId);
        }
        if (stopFailure != null) {
            onStopped.run();
        }
        // Closed only once the container is stopped and gone, as in stopAndRemove, so the follower
        // can drain the final tail.
        closeLogStreamIfPresent(logStream);
    }

    private boolean awaitConcurrentRemoval(String containerId) {
        try (WaitContainerResultCallback callback = new WaitContainerResultCallback()) {
            dockerClient.waitContainerCmd(containerId).withCondition(WaitContainerCondition.REMOVED).exec(callback);
            callback.awaitCompletion(5, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            LOG.debugv("Interrupted waiting for container {0} removal", containerId);
            return false;
        } catch (Exception e) {
            // Removal can finish before the wait registers, or the wait transport can fail.
            // In either case, inspect must confirm absence before cleanup succeeds.
            LOG.debugv("Could not await container {0} removal: {1}", containerId, e.getMessage());
        }
        return presenceOf(containerId) == ContainerPresence.ABSENT;
    }

    private void closeLogStreamIfPresent(Closeable logStream) {
        if (logStream != null) {
            closeLogStreamAfterContainerStop(logStream);
        }
    }

    /**
     * Creates a named volume if it does not already exist. Idempotent — safe to call on every
     * container start. Labels the volume {@code floci=true} and
     * {@code floci_emulator=floci-aws} (plus {@code floci_namespace} when configured) so both
     * {@code docker volume prune --filter label=floci=true} (all emulators) and
     * {@code --filter label=floci_emulator=floci-aws} (this emulator only) work.
     *
     * <p>Transient socket blips on both daemon calls here, the existence check and the create,
     * are retried at the transport seam ({@link RetryingDockerHttpClient}). The existence guard
     * is what keeps the transport's replay safe: {@code POST /volumes/create} with the same name
     * is itself idempotent, and when the daemon created the volume but the response was lost to
     * a broken pipe, the replayed create finds it already there while later calls see it exists
     * and do nothing, the volume analogue of start treating an HTTP 304 as success.
     */
    public void ensureVolume(String volumeName) {
        createVolumeIfAbsent(volumeName, ContainerStorageHelper.defaultLabels(config));
    }

    /**
     * Creates a named volume without Floci's cleanup labels. The caller owns its lifecycle.
     * This excludes the volume from a Floci-scoped {@code docker volume prune} and from a
     * testcontainers module reaping a run's labelled child resources through labels injected
     * into {@code floci.docker.extra-labels}.
     */
    public void ensureUnmanagedVolume(String volumeName) {
        if (volumeExists(volumeName)) {
            return;
        }
        dockerClient.createVolumeCmd()
                .withName(volumeName)
                // An explicit empty map, never mergedLabels: the caller-owned volume
                // carries no Floci label, so no label-based sweep collects it.
                .withLabels(Map.of())
                .exec();
        LOG.debugv("Created unmanaged volume {0}", volumeName);
    }

    /** Creates a volume with resource ownership labels for recoverable cleanup. */
    public void ensureVolume(String volumeName, Map<String, String> labels) {
        createVolumeIfAbsent(volumeName, labels);
    }
    /** Creates the named volume when it is missing; returns whether it was created. */
    private boolean createVolumeIfAbsent(String volumeName, Map<String, String> labels) {
        if (volumeExists(volumeName)) {
            return false;
        }
        dockerClient.createVolumeCmd()
                .withName(volumeName)
                .withLabels(mergedLabels(labels))
                .exec();
        LOG.debugv("Created volume {0}", volumeName);
        return true;
    }

    /**
     * Default emulator labels overlaid with the spec's labels; a per-spec label
     * wins on key conflicts. Each new key with a legacy alias also gets that alias, with the
     * same value (see {@link ContainerStorageHelper#CONTAINER_LABEL_ALIASES}).
     */
    private Map<String, String> mergedLabels(Map<String, String> specLabels) {
        Map<String, String> labels = ContainerStorageHelper.defaultLabels(config);
        if (specLabels != null) {
            labels.putAll(specLabels);
        }
        return ContainerStorageHelper.CONTAINER_LABEL_ALIASES.withLegacyAliases(labels);
    }

    /**
     * Ensures the named volume exists (see {@link #ensureVolume}) and, when POSIX ownership is
     * requested, initialises the volume root once to emulate an Amazon EFS access point's
     * {@code RootDirectory.CreationInfo}. A Docker named volume is created {@code root:root 0755},
     * so a container whose image runs as a non-root {@code USER} (as ECS tasks and
     * access-point-mounted workloads typically do) cannot create files on it. This chowns/chmods
     * the mount root inside a short-lived helper container. A 4-digit octal
     * {@code rootPermissions} (e.g. {@code "2775"}) carries the setgid bit, so subdirectories
     * inherit the owner gid — matching {@code CreationInfo.Permissions} exactly.
     *
     * <p>The initialisation runs at most once per volume name per process. When no ownership is
     * configured (all of {@code ownerUid}/{@code ownerGid}/{@code rootPermissions} empty) this
     * degrades to a plain {@link #ensureVolume}, so the default behaviour is unchanged.
     *
     * @param volumeName      the named volume
     * @param ownerUid        owner uid for the volume root (EFS {@code CreationInfo.OwnerUid})
     * @param ownerGid        owner gid for the volume root (EFS {@code CreationInfo.OwnerGid})
     * @param rootPermissions octal permissions for the volume root (e.g. {@code "0777"}); empty skips init
     * @param initImage       lightweight image used for the one-off chown/chmod helper
     */
    public void ensureSharedVolume(String volumeName, OptionalInt ownerUid, OptionalInt ownerGid,
                                   Optional<String> rootPermissions, String initImage) {
        ensureSharedVolumeRoot(volumeName,
                ownerUid.isPresent() ? OptionalLong.of(ownerUid.getAsInt()) : OptionalLong.empty(),
                ownerGid.isPresent() ? OptionalLong.of(ownerGid.getAsInt()) : OptionalLong.empty(),
                rootPermissions, initImage);
    }

    /** True when {@code permissions} is 3 to 4 octal digits (e.g. "0755", "755", "2775"). */
    public static boolean isValidPermissions(String permissions) {
        return permissions != null && PERMISSIONS_PATTERN.matcher(permissions).matches();
    }

    /** Initialises an access point's root without narrowing AWS's unsigned 32-bit POSIX ids. */
    public void ensureSharedVolume(String volumeName, long ownerUid, long ownerGid,
                                   String rootPermissions, String initImage) {
        ensureSharedVolumeRoot(volumeName, OptionalLong.of(ownerUid), OptionalLong.of(ownerGid),
                Optional.of(rootPermissions), initImage);
    }

    /**
     * Initializes new Lambda access-point volumes before launch. The Docker label identifies a
     * volume generation, and the private state volume records success across emulator restarts.
     * A failed helper leaves the volume eligible for retry.
     */
    public void ensureAccessPointVolume(String volumeName, long ownerUid, long ownerGid,
                                        String rootPermissions, String initImage) {
        if (!isValidPermissions(rootPermissions)) {
            throw new IllegalArgumentException("Access-point root permissions must be 3-4 octal digits");
        }
        synchronized (accessPointVolumeLocks.lockFor(volumeName)) {
            createVolumeIfAbsent(volumeName, Map.of(EFS_ACCESS_POINT_ROOT_LABEL, UUID.randomUUID().toString()));
            Map<String, String> labels = tryVolumeLabels(volumeName).orElseThrow(
                    () -> new IllegalStateException("Could not read access-point volume labels: " + volumeName));
            String generation = labels.get(EFS_ACCESS_POINT_ROOT_LABEL);
            if (generation != null && EFS_ACCESS_POINT_GENERATION.matcher(generation).matches()
                    && !generation.equals(initializedAccessPointVolumes.get(volumeName))) {
                initSharedVolumeRoot(volumeName, OptionalLong.of(ownerUid), OptionalLong.of(ownerGid),
                        Optional.of(rootPermissions), initImage, generation);
                initializedAccessPointVolumes.put(volumeName, generation);
            }
        }
    }

    private void ensureSharedVolumeRoot(String volumeName, OptionalLong ownerUid, OptionalLong ownerGid,
                                        Optional<String> rootPermissions, String initImage) {
        // A volume created now is root:root 0755 again, so a memo left by a volume of the same name
        // that was removed since (e.g. DeleteApplication, docker volume rm) is stale.
        if (createVolumeIfAbsent(volumeName, ContainerStorageHelper.defaultLabels(config))) {
            initializedSharedVolumes.remove(volumeName);
        }
        if (rootPermissions.isEmpty() && ownerUid.isEmpty() && ownerGid.isEmpty()) {
            return;
        }
        // An EFS access point's CreationInfo requires OwnerUid and OwnerGid together; reject a
        // partial ownership config rather than emitting a malformed `chown uid:` (whose trailing
        // colon makes chown resolve the login group and fail in busybox for an unknown uid).
        if (ownerUid.isPresent() != ownerGid.isPresent()) {
            throw new IllegalArgumentException(
                    "floci.storage.efs owner-uid and owner-gid must be set together");
        }
        // Validate before splicing into the helper's `sh -c`, matching CreationInfo.Permissions
        // (^[0-7]{3,4}$), so a typo can't produce a mangled script that soft-fails.
        rootPermissions.ifPresent(p -> {
            if (!isValidPermissions(p)) {
                throw new IllegalArgumentException(
                        "floci.storage.efs root-permissions must be 3-4 octal digits (e.g. \"0777\","
                                + " or \"2775\" for setgid): " + p);
            }
        });
        // computeIfAbsent runs the one-off init under a per-volume lock, so a concurrent launch for
        // the same volume waits for it to finish rather than mounting a still root:root 0755 root.
        // Returning null on failure leaves the volume unmemoised, so the next launch retries.
        initializedSharedVolumes.computeIfAbsent(volumeName, k -> {
            try {
                initSharedVolumeRoot(volumeName, ownerUid, ownerGid, rootPermissions, initImage, null);
                return Boolean.TRUE;
            } catch (RuntimeException e) {
                LOG.warnv("Failed to initialise shared volume {0} ownership: {1}", volumeName, e.getMessage());
                return null;
            }
        });
    }

    private void initSharedVolumeRoot(String volumeName, OptionalLong ownerUid, OptionalLong ownerGid,
                                      Optional<String> rootPermissions, String initImage, String generation) {
        String mount = "/floci-shared-volume";
        String stateMount = "/floci-efs-state";
        String marker = stateMount + "/" + generation;
        StringBuilder script = new StringBuilder();
        List<Mount> mounts = new ArrayList<>();
        Mount rootMount = new Mount().withType(MountType.VOLUME).withSource(volumeName).withTarget(mount);
        mounts.add(rootMount);
        if (generation != null) {
            String stateVolume = ContainerStorageHelper.dockerName(config, EFS_ACCESS_POINT_STATE_VOLUME);
            // The helper releases this volume between launches. A Floci-labelled prune must
            // preserve its records even when it skips data volumes still mounted by functions.
            ensureUnmanagedVolume(stateVolume);
            rootMount.withVolumeOptions(new VolumeOptions().withNoCopy(true));
            mounts.add(new Mount().withType(MountType.VOLUME).withSource(stateVolume).withTarget(stateMount)
                    .withVolumeOptions(new VolumeOptions().withNoCopy(true)));
            script.append("if [ -d ").append(marker).append(" ]; then exit 0; fi; ");
        }
        // ownerUid and ownerGid are validated to be present together by the caller, so the chown
        // always has both operands (no trailing colon). setgid is expressed via a 4-digit octal
        // rootPermissions (e.g. "2775"), matching CreationInfo.Permissions.
        if (ownerUid.isPresent() && ownerGid.isPresent()) {
            script.append("chown ").append(ownerUid.getAsLong()).append(':').append(ownerGid.getAsLong())
                    .append(' ').append(mount).append(" && ");
        }
        rootPermissions.ifPresent(p -> script.append("chmod ").append(p).append(' ').append(mount).append(" && "));
        if (generation != null) {
            script.append("mkdir -m 0700 ").append(marker);
        } else {
            script.append("true");
        }

        String image = (initImage != null && !initImage.isBlank()) ? initImage : "busybox:stable";
        imageProvider.ensureImageExists(image);

        HostConfig hostConfig = HostConfig.newHostConfig().withMounts(mounts);
        CreateContainerCmd command = dockerClient.createContainerCmd(image)
                .withHostConfig(hostConfig)
                .withCmd("sh", "-c", script.toString());
        if (generation != null) {
            command.withUser("0");
        }
        runStorageInitHelper(command, "shared volume " + volumeName);
        LOG.infov("Initialised shared volume {0} root (cmd: {1})", volumeName, script);
    }

    /**
     * Makes a bind directory writable by the owner of the image's data directory. The
     * helper runs on the Docker daemon's host, using the workload image so custom image
     * ownership is respected. Only the mount root is changed; existing files are untouched.
     * Unlike shared-volume initialisation, failure propagates and every launch checks the root.
     */
    public void ensureBindDirectory(String hostPath, String image, String imageDataPath) {
        imageProvider.ensureImageExists(image);
        String mount = "/floci-bind-directory";
        String script = "ownership=$(stat -c '%u:%g' \"$1\") && "
                + "chown \"$ownership\" \"$2\" && chmod u+rwx \"$2\"";
        HostConfig hostConfig = HostConfig.newHostConfig()
                .withBinds(new Bind(hostPath, new Volume(mount)));
        CreateContainerCmd command = dockerClient.createContainerCmd(image)
                .withHostConfig(hostConfig)
                .withUser("0")
                .withEntrypoint("sh")
                .withCmd("-c", script, "floci-bind-init", imageDataPath, mount);
        runStorageInitHelper(command, "bind directory " + hostPath);
        LOG.infov("Initialised bind directory {0} using ownership from {1}:{2}", hostPath, image, imageDataPath);
    }

    private void runStorageInitHelper(CreateContainerCmd command, String description) {
        runHelper(command.withLabels(ContainerStorageHelper.defaultLabels(config)), "Storage init for " + description,
                Duration.ofSeconds(60), helperId -> { }, helperId -> { });
    }

    /**
     * Runs the container {@code command} makes to its end, then removes it: {@code beforeStart} gets its id first, to
     * copy what it reads into it, and {@code afterExit} once it has ended with status 0 within {@code timeout}, to copy
     * what it wrote out of it. One that ends with another status fails, its message starting with {@code description}.
     */
    public void runHelper(CreateContainerCmd command, String description, Duration timeout,
                          Consumer<String> beforeStart, Consumer<String> afterExit) {
        String helperId = command.exec().getId();
        try {
            beforeStart.accept(helperId);
            startContainer(helperId);
            Integer status = dockerClient.waitContainerCmd(helperId)
                    .exec(new WaitContainerResultCallback())
                    .awaitStatusCode(timeout.toSeconds(), TimeUnit.SECONDS);
            if (status == null || status != 0) {
                throw new IllegalStateException(description + " exited with status " + status);
            }
            afterExit.accept(helperId);
        } finally {
            try {
                dockerClient.removeContainerCmd(helperId).withForce(true).exec();
            } catch (Exception e) {
                LOG.warnv("Failed to remove helper container {0} ({1}): {2}", helperId, description, e.getMessage());
            }
        }
    }

    /**
     * Removes a named Docker volume, ignoring errors if it does not exist or is still in use.
     * Returns whether the volume is confirmed gone: true if it was removed or was already absent,
     * false if Docker refused (e.g. still in use by a container) or the attempt failed for some
     * other reason (e.g. a transient daemon error). Callers that need to retry a removal should
     * treat false as "unconfirmed, try again later" rather than "definitely still there" - a single
     * boolean here can't always distinguish those two cases from the daemon's response alone.
     */
    public boolean removeVolume(String volumeName) {
        try {
            dockerClient.removeVolumeCmd(volumeName).exec();
            LOG.debugv("Removed volume {0}", volumeName);
            pendingTrustVolumeCleanup.remove(volumeName);
            return true;
        } catch (NotFoundException e) {
            // Already gone, which satisfies the caller's goal just as much as removing it would.
            pendingTrustVolumeCleanup.remove(volumeName);
            return true;
        } catch (Exception e) {
            LOG.warnv("Error removing volume {0}: {1}", volumeName, e.getMessage());
            return false;
        }
    }

    /** Removes a named Docker volume and propagates failures so callers can retry safely. */
    public void removeVolumeStrict(String volumeName) {
        try {
            dockerClient.removeVolumeCmd(volumeName).exec();
            LOG.debugv("Removed volume {0}", volumeName);
        } catch (NotFoundException e) {
            // Already gone — nothing to do.
        } catch (Exception e) {
            throw new IllegalStateException("Failed to remove volume " + volumeName, e);
        }
    }

    /**
     * Creates the bridge network {@code networkName} with {@code labels}, as {@link #ensureVolume(String, Map)} does a
     * volume, when Docker has no network of that name, and uses one that exists as it is. Docker refuses to make a
     * network twice, so when another caller makes it between this one's look and its create, the conflict is checked
     * again and the network the other caller made is used. Containers on it reach each other, and containers on no
     * other network reach them through it.
     */
    public void ensureNetwork(String networkName, Map<String, String> labels) {
        if (networkExists(networkName)) {
            return;
        }
        try {
            dockerClient.createNetworkCmd()
                    .withName(networkName)
                    .withDriver("bridge")
                    .withLabels(mergedLabels(labels))
                    .exec();
        } catch (ConflictException e) {
            if (!networkExists(networkName)) {
                throw e;
            }
            LOG.debugv("Network {0} was made by another caller as this one made it", networkName);
            return;
        }
        LOG.debugv("Created network {0}", networkName);
    }

    private boolean networkExists(String networkName) {
        try {
            dockerClient.inspectNetworkCmd().withNetworkId(networkName).exec();
            return true;
        } catch (NotFoundException e) {
            return false;
        }
    }

    /** Connects the created container {@code containerId} to {@code networkName} too, before it starts. */
    public void connectToNetwork(String containerId, String networkName) {
        connectToNetwork(containerId, networkName, null);
    }

    /** Connects {@code containerId} to {@code networkName}, with {@code linkLocalIp} there too unless it is null. */
    public void connectToNetwork(String containerId, String networkName, String linkLocalIp) {
        connect(containerId, networkName, null, linkLocalIp);
    }

    /**
     * Connects the running container {@code containerId} to {@code networkName}, where its other containers reach it
     * as {@code alias}, unless it is on it already.
     */
    public void ensureConnected(String containerId, String networkName, String alias) {
        ensureConnected(containerId, networkName, alias, null);
    }

    /** As {@link #ensureConnected(String, String, String)}, with {@code linkLocalIp} there too unless it is null. */
    public void ensureConnected(String containerId, String networkName, String alias, String linkLocalIp) {
        if (networksOf(containerId).containsKey(networkName)) {
            return;
        }
        connect(containerId, networkName, new ContainerNetwork().withAliases(alias), linkLocalIp);
        LOG.debugv("Connected {0} to network {1} as {2}", containerId, networkName, alias);
    }

    // Connects containerId to networkName, at endpoint unless it is null, with linkLocalIp there too unless it is null.
    private void connect(String containerId, String networkName, ContainerNetwork endpoint, String linkLocalIp) {
        ContainerNetwork at = linkLocalIp == null ? endpoint
                : (endpoint != null ? endpoint : new ContainerNetwork())
                        .withIpamConfig(new LinkLocalIpam(List.of(linkLocalIp)));
        ConnectToNetworkCmd connect = dockerClient.connectToNetworkCmd()
                .withContainerId(containerId)
                .withNetworkId(networkName);
        if (at != null) {
            connect.withContainerNetwork(at);
        }
        connect.exec();
    }

    /**
     * The last {@code lines} lines the container {@code containerId} wrote, standard output and error together, or as
     * much of them as Docker gave within {@code timeout}; empty when it gave none. For the message of a container that
     * failed, which a failure to read them should not replace, so that is only logged.
     */
    public String lastLogLines(String containerId, int lines, Duration timeout) {
        StringBuffer output = new StringBuffer();
        ResultCallback.Adapter<Frame> reader = new ResultCallback.Adapter<>() {
            @Override
            public void onNext(Frame frame) {
                output.append(new String(frame.getPayload(), StandardCharsets.UTF_8));
            }
        };
        try (reader) {
            dockerClient.logContainerCmd(containerId).withStdOut(true).withStdErr(true).withTail(lines).exec(reader)
                    .awaitCompletion(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException e) {
            LOG.debugv(e, "Could not read the log of container {0}: {1}", containerId, e.getMessage());
        }
        return output.toString().strip();
    }

    /**
     * Disconnects the container {@code containerId} from {@code networkName} when it is on it: true once it is not,
     * false when Docker kept it there.
     */
    public boolean disconnectFromNetwork(String containerId, String networkName) {
        try {
            if (networksOf(containerId).containsKey(networkName)) {
                dockerClient.disconnectFromNetworkCmd()
                        .withContainerId(containerId)
                        .withNetworkId(networkName)
                        .withForce(true)
                        .exec();
                LOG.debugv("Disconnected {0} from network {1}", containerId, networkName);
            }
            return true;
        } catch (NotFoundException e) {
            return true;
        } catch (Exception e) {
            LOG.warnv("Error disconnecting {0} from network {1}: {2}", containerId, networkName, e.getMessage());
            return false;
        }
    }

    /** The networks the container {@code containerId} is on, by name; empty when Docker reports none. */
    public Map<String, ContainerNetwork> networksOf(String containerId) {
        InspectContainerResponse inspect = dockerClient.inspectContainerCmd(containerId).exec();
        Map<String, ContainerNetwork> networks = inspect.getNetworkSettings() != null
                ? inspect.getNetworkSettings().getNetworks() : null;
        return networks != null ? networks : Map.of();
    }

    /**
     * Removes the network {@code networkName}: true once it is gone, false when Docker kept it, as
     * {@link #removeVolume} says of a volume.
     */
    public boolean removeNetwork(String networkName) {
        try {
            dockerClient.removeNetworkCmd(networkName).exec();
            LOG.debugv("Removed network {0}", networkName);
            return true;
        } catch (NotFoundException e) {
            return true;
        } catch (Exception e) {
            LOG.warnv("Error removing network {0}: {1}", networkName, e.getMessage());
            return false;
        }
    }

    /**
     * Finds an existing container by name.
     *
     * @param name the container name to search for
     * @return the container if found
     */
    public Optional<Container> findByName(String name) {
        try {
            return findByNameStrict(name);
        } catch (Exception e) {
            LOG.debugv("Error searching for container {0}: {1}", name, e.getMessage());
        }
        return Optional.empty();
    }

    private Optional<Container> findByNameStrict(String name) {
        List<Container> containers = dockerClient.listContainersCmd()
                .withShowAll(true)
                .exec();
        for (Container c : containers) {
            String[] names = c.getNames();
            if (names == null) {
                continue;
            }
            for (String n : names) {
                // Docker prefixes names with /
                if (n.equals("/" + name) || n.equals(name)) {
                    return Optional.of(c);
                }
            }
        }
        return Optional.empty();
    }

    /**
     * Reads the environment a container was created with. The {@link Container} summaries
     * returned by {@link #findByName} carry no environment, so callers that must compare an
     * adoption candidate's baked-in configuration against current settings have to inspect it.
     *
     * <p>An unreadable container is reported as {@link Optional#empty()} rather than as an empty
     * environment: callers act destructively on what they find here, and "the container declares
     * no variables" and "the runtime would not tell me" must not lead to the same decision.
     *
     * @param containerId the container ID to inspect
     * @return the container's environment as {@code KEY=value} entries, or empty if it could
     *     not be read at all
     */
    public Optional<List<String>> containerEnv(String containerId) {
        try {
            String[] env = dockerClient.inspectContainerCmd(containerId).exec().getConfig().getEnv();
            return Optional.of(env == null ? List.of() : List.of(env));
        } catch (Exception e) {
            LOG.debugv("Could not read environment of container {0}: {1}", containerId, e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * The environment {@code resolvedImage} gives its containers, empty, after logging why, when it could
     * not be read.
     */
    private Optional<List<String>> imageEnv(String resolvedImage) {
        try {
            ContainerConfig imageConfig = dockerClient.inspectImageCmd(resolvedImage).exec().getConfig();
            String[] env = imageConfig == null ? null : imageConfig.getEnv();
            return Optional.of(env == null ? List.of() : List.of(env));
        } catch (Exception e) {
            LOG.warnv("Could not read the environment of image {0}, so the JVMs in its container keep the image''s"
                    + " trust store and will not trust Floci HTTPS: {1}", resolvedImage, e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Labels declared on an image, empty when they could not be read.
     *
     * <p>Ensures the image is present first, so the labels of an image that has never been pulled
     * are still readable. A failure is reported as empty rather than thrown: labels are advisory
     * metadata, and a caller that cannot read them must fall back to its own defaults rather than
     * fail the start it was preparing.
     */
    public Optional<Map<String, String>> imageLabels(String image) {
        try {
            String resolved = imageProvider.ensureImageExists(image);
            Map<String, String> labels = dockerClient.inspectImageCmd(resolved).exec().getConfig().getLabels();
            return Optional.of(labels == null ? Map.of() : Map.copyOf(labels));
        } catch (Exception e) {
            LOG.debugv("Could not read labels of image {0}: {1}", image, e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Commits {@code containerId}, stopped or running, as the image {@code repository}:{@code tag}, run as
     * {@code user} and labelled {@code labels}, and returns its id. The image takes the container's own
     * configuration wherever the commit sets none, its environment, entrypoint and command among them.
     */
    public String commit(String containerId, String repository, String tag, String user, Map<String, String> labels) {
        return dockerClient.commitCmd(containerId)
                .withRepository(repository)
                .withTag(tag)
                .withUser(user)
                .withLabels(labels)
                .exec();
    }

    /**
     * Removes {@code image}, forcibly. True when it is gone, removed now or already absent; false when the
     * daemon refused, which is logged, so a caller that must find it again keeps its reference.
     */
    public boolean removeImage(String image) {
        try {
            dockerClient.removeImageCmd(image).withForce(true).exec();
            LOG.infov("Removed Docker image {0}", image);
            return true;
        } catch (NotFoundException e) {
            LOG.debugv("Docker image {0} was already absent", image);
            return true;
        } catch (RuntimeException e) {
            LOG.warnv("Could not remove Docker image {0}: {1}", image, e.getMessage());
            return false;
        }
    }

    /** Whether a container exists and is running — distinguishing "gone" from "cannot tell". */
    public enum ContainerPresence {
        /** The container exists and is running. */
        RUNNING,
        /** The container exists but has exited or has not been started. */
        STOPPED,
        /** The container no longer exists. */
        ABSENT,
        /** The container runtime could not be reached, so its state is unknown. */
        UNKNOWN
    }

    /**
     * Probes whether a container is still there. Callers use this to tell a sidecar that has
     * genuinely vanished from one that is merely slow, so that recovery is triggered by the
     * former and never by the latter.
     *
     * @param containerId the container ID to probe, may be null
     * @return the container's presence, {@link ContainerPresence#UNKNOWN} if it could not be probed
     */
    public ContainerPresence presenceOf(String containerId) {
        if (containerId == null) {
            return ContainerPresence.ABSENT;
        }
        try {
            InspectContainerResponse.ContainerState state =
                    dockerClient.inspectContainerCmd(containerId).exec().getState();
            boolean running = state != null && Boolean.TRUE.equals(state.getRunning());
            return running ? ContainerPresence.RUNNING : ContainerPresence.STOPPED;
        } catch (NotFoundException e) {
            return ContainerPresence.ABSENT;
        } catch (Exception e) {
            LOG.debugv("Could not probe container {0}: {1}", containerId, e.getMessage());
            return ContainerPresence.UNKNOWN;
        }
    }

    /**
     * Adopts an existing container, starting it if stopped.
     * Useful for services like ECR that reuse containers across restarts.
     *
     * @param containerId the container ID to adopt
     * @param ports the container ports to resolve endpoints for
     * @return information about the adopted container
     */
    public ContainerInfo adopt(String containerId, List<Integer> ports) {
        return adopt(containerId, ports, Optional.empty());
    }

    /**
     * Adopts a container and resolves its endpoints on {@code preferredNetwork} when it is attached
     * there, as {@link #createAndStart} does with the spec's network. A container that is on the
     * default bridge as well as that network is otherwise reached at whichever address comes first.
     */
    public ContainerInfo adopt(String containerId, List<Integer> ports, Optional<String> preferredNetwork) {
        LOG.infov("Adopting existing container {0}", containerId);

        InspectContainerResponse inspect = dockerClient.inspectContainerCmd(containerId).exec();
        boolean running = Boolean.TRUE.equals(inspect.getState().getRunning());

        if (!running) {
            startContainer(containerId);
            LOG.infov("Started adopted container {0}", containerId);
            inspect = dockerClient.inspectContainerCmd(containerId).exec();
        }

        Map<Integer, EndpointInfo> endpoints = new HashMap<>();
        Map<Integer, Integer> publishedHostPorts = new HashMap<>();
        for (int port : ports) {
            endpoints.put(port, resolveEndpoint(inspect, port, preferredNetwork.orElse(null)));
            OptionalInt published = readPublishedHostPort(inspect, port);
            if (published.isPresent()) {
                publishedHostPorts.put(port, published.getAsInt());
            }
        }

        return new ContainerInfo(containerId, endpoints, publishedHostPorts);
    }

    /**
     * Reads the host port a container's internal port is published on, independent of
     * whether Floci itself runs inside a container. Unlike {@link #resolveEndpoint} —
     * which switches to container-IP + internal port in container mode — this always
     * reads the port binding, for URIs consumed by the host-side Docker daemon.
     */
    private static OptionalInt readPublishedHostPort(InspectContainerResponse inspect, int containerPort) {
        Ports ports = inspect.getNetworkSettings().getPorts();
        if (ports != null) {
            Ports.Binding[] binding = ports.getBindings().get(ExposedPort.tcp(containerPort));
            if (binding != null && binding.length > 0) {
                try {
                    return OptionalInt.of(Integer.parseInt(binding[0].getHostPortSpec()));
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return OptionalInt.empty();
    }

    /**
     * Removes a container by name if it exists. Useful for cleaning up stale containers
     * from previous runs before creating a new one.
     *
     * @param name the container name to remove
     */
    public void removeIfExists(String name) {
        try {
            dockerClient.removeContainerCmd(name).withForce(true).exec();
            LOG.infov("Removed stale container {0}", name);
        } catch (NotFoundException e) {
            // Not found - normal case
        } catch (Exception e) {
            LOG.debugv("Could not remove container {0}: {1}", name, e.getMessage());
        }
    }

    /**
     * Removes a container by name, failing when Docker cannot confirm removal.
     *
     * <p>Callers that are about to reuse a fixed container name must use this variant so a
     * daemon failure cannot be mistaken for successful stale-container cleanup.
     *
     * @param name the container name to remove
     */
    public void removeIfExistsStrict(String name) {
        removeIfExistsStrict(name, false);
    }

    /** Removes a container, optionally reclaiming anonymous volumes that are no longer in use. */
    public void removeIfExistsStrict(String name, boolean removeAnonymousVolumes) {
        try {
            RemoveContainerCmd remove = dockerClient.removeContainerCmd(name).withForce(true);
            if (removeAnonymousVolumes) {
                remove.withRemoveVolumes(true);
            }
            remove.exec();
            LOG.infov("Removed stale container {0}", name);
        } catch (NotFoundException e) {
            // Not found means the fixed name is available.
        } catch (Exception e) {
            throw new IllegalStateException("Failed to remove stale container " + name, e);
        }
    }

    /**
     * Returns whether the container is currently running. A missing container is treated as
     * not-running; any other Docker error (e.g. an inspect timeout under daemon overload) is also
     * treated as not-running, so a hung/dead container is not reused from the warm pool. A false
     * negative merely triggers a clean cold-start, which is far cheaper than blocking until the
     * function timeout. Callers that must not act on a failed probe use {@link #probeContainer}.
     *
     * @param containerId the container ID to inspect
     * @return true only if the container exists and is reported as running; false on any error
     */
    public boolean isContainerRunning(String containerId) {
        return probeContainer(containerId) == ContainerLiveness.RUNNING;
    }

    /**
     * Probes the container and tells a definite answer from a failed probe.
     *
     * @param containerId the container ID to inspect
     * @return RUNNING or NOT_RUNNING when Docker answered (a missing container is NOT_RUNNING),
     *         UNKNOWN when the inspect call itself failed
     */
    public ContainerLiveness probeContainer(String containerId) {
        try {
            InspectContainerResponse inspect = dockerClient.inspectContainerCmd(containerId).exec();
            return Boolean.TRUE.equals(inspect.getState().getRunning())
                    ? ContainerLiveness.RUNNING
                    : ContainerLiveness.NOT_RUNNING;
        } catch (NotFoundException e) {
            return ContainerLiveness.NOT_RUNNING;
        } catch (Exception e) {
            LOG.warnv("Liveness check failed for container {0}; state unknown: {1}",
                    containerId, e.getMessage());
            return ContainerLiveness.UNKNOWN;
        }
    }

    /**
     * Resolves the endpoint (host and port) to connect to a specific container port.
     *
     * @param containerId the container ID
     * @param containerPort the container port to resolve
     * @return the endpoint information
     */
    public EndpointInfo resolveEndpoint(String containerId, int containerPort) {
        InspectContainerResponse inspect = dockerClient.inspectContainerCmd(containerId).exec();
        return resolveEndpoint(inspect, containerPort, null, true);
    }

    /**
     * Like {@link #resolveEndpoint(String, int)}, but prefers the container's address on
     * {@code preferredNetwork}, as {@link #createAndStart} does with the spec's network. A
     * container that publishes ports is created on the default bridge and connected to its
     * service network after start, so without a preference the bridge address, which Floci
     * usually cannot reach, can be returned instead.
     */
    public EndpointInfo resolveEndpoint(String containerId, int containerPort, String preferredNetwork) {
        InspectContainerResponse inspect = dockerClient.inspectContainerCmd(containerId).exec();
        return resolveEndpoint(inspect, containerPort, preferredNetwork, true);
    }

    /**
     * Resolves the container's IP on its Docker network, independent of whether Floci runs
     * natively or in a container. Used for addresses that sibling containers (not Floci itself)
     * must dial — e.g. ElastiCache cluster-bus peering between Valkey nodes.
     */
    public String resolveContainerNetworkIp(String containerId, String preferredNetwork) {
        InspectContainerResponse inspect = dockerClient.inspectContainerCmd(containerId).exec();
        return resolveContainerIp(inspect, preferredNetwork);
    }

    /**
     * Whether starting a container from the image first downloads it, which can outlast the request that starts it.
     * False when the daemon cannot say, as the start itself then reports what is wrong.
     */
    public boolean needsImagePull(String image) {
        try {
            return imageProvider.needsPull(image);
        } catch (RuntimeException e) {
            LOG.debugv("Could not look up image {0}: {1}", image, e.getMessage());
            return false;
        }
    }

    /** Downloads the image unless the daemon has it. */
    public void pullImage(String image) {
        imageProvider.ensureImageExists(image);
    }

    /**
     * Whether the Docker daemon answers a ping, which is how a missing daemon is told apart from a
     * container that failed for its own reasons. The one probe the container-backed services share.
     */
    public boolean isDockerReachable() {
        try {
            dockerClient.pingCmd().exec();
            return true;
        } catch (RuntimeException e) {
            LOG.debugv("Docker daemon is not reachable: {0}", e.getMessage());
            return false;
        }
    }

    /**
     * Returns the underlying control-plane DockerClient for operations not covered by this
     * manager. Prefer using manager methods when available. A stream that stays open for a
     * container's lifetime belongs on the {@link StreamingDocker} client instead.
     */
    public DockerClient getDockerClient() {
        return dockerClient;
    }

    /**
     * Returns the {@link StreamingDocker} client, for a request that holds its connection for as long
     * as what it follows, so it never takes a control-plane lease: an exec start whose output may run
     * long, a container wait, or a followed log. Only those belong here: the streaming transport
     * replays nothing but a container wait after a dropped connection, while the control-plane one
     * also replays reads.
     */
    public DockerClient getStreamingDockerClient() {
        return streamingDockerClient;
    }

    /**
     * Returns {@code true} if the container runtime (Docker, Moby, or Podman) has a volume
     * with the given name. The volume does not need to be attached to the current container.
     * <p>
     * This method uses the Docker Engine API ({@code /volumes/{name}}) which is supported
     * by Docker, Moby, and Podman runtimes on all operating systems.
     *
     * @param name the volume name to look up
     * @return {@code true} if the volume exists, {@code false} otherwise
     */
    public boolean volumeExists(String name) {
        if (name == null || name.isBlank()) {
            return false;
        }
        // Is a Unix absolute or relative path (e.g. "/var/lib/data", "./data", "../data")
        if (name.startsWith("/") || name.startsWith(".")) {
            return false;
        }
        // Is a Windows absolute path (e.g. "C:\Users\data", "D:/sources/data")
        if (name.length() >= 3 && Character.isLetter(name.charAt(0))
                && name.charAt(1) == ':' && (name.charAt(2) == '\\' || name.charAt(2) == '/')) {
            return false;
        }
        try {
            dockerClient.inspectVolumeCmd(name).exec();
            LOG.debugv("Volume ''{0}'' exists in the container runtime", name);
            return true;
        } catch (NotFoundException e) {
            LOG.debugv("Volume ''{0}'' not found in the container runtime", name);
            return false;
        } catch (DockerException e) {
            LOG.warnv("Failed to inspect volume ''{0}'': {1}", name, e.getMessage());
            return false;
        }
    }

    /**
     * The labels on a named volume, or empty when it does not exist or the runtime cannot be
     * queried, so a caller deciding whether a volume is its own can fail closed.
     */
    public Optional<Map<String, String>> tryVolumeLabels(String name) {
        try {
            Map<String, String> labels = dockerClient.inspectVolumeCmd(name).exec().getLabels();
            return Optional.of(labels == null ? Map.of() : labels);
        } catch (NotFoundException e) {
            LOG.debugv("Volume ''{0}'' not found while reading its labels", name);
            return Optional.empty();
        } catch (DockerException e) {
            LOG.warnv("Failed to read labels of volume ''{0}'': {1}", name, e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Attempts to take an authoritative snapshot of all named volumes in the container runtime.
     * An empty optional means the runtime could not be queried; it is intentionally distinct from
     * a successful query that returned an empty set so cleanup callers fail closed.
     */
    public Optional<Set<String>> tryListVolumeNames() {
        try {
            ListVolumesResponse response = dockerClient.listVolumesCmd().exec();
            if (response == null) {
                LOG.warn("Container runtime returned no volume-list response");
                return Optional.empty();
            }
            List<InspectVolumeResponse> volumes = response.getVolumes();
            if (volumes == null) {
                LOG.warn("Container runtime returned a volume-list response without an inventory");
                return Optional.empty();
            }
            Set<String> names = volumes.stream()
                    .map(InspectVolumeResponse::getName)
                    .filter(name -> name != null && !name.isBlank())
                    .collect(java.util.stream.Collectors.toUnmodifiableSet());
            return Optional.of(names);
        } catch (RuntimeException e) {
            LOG.warnv("Failed to list container-runtime volumes: {0}", e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Capability names as a task definition or a caller gives them, with or without the
     * {@code CAP_} prefix and in any case. A name Docker does not know fails the create, as
     * {@code docker run --cap-add} does.
     */
    private static List<Capability> capabilities(List<String> names) {
        List<Capability> result = new ArrayList<>();
        for (String name : names) {
            String normalized = name.trim().toUpperCase(Locale.ROOT);
            if (normalized.startsWith("CAP_")) {
                normalized = normalized.substring("CAP_".length());
            }
            try {
                Capability capability = Capability.valueOf(normalized);
                if (!result.contains(capability)) {
                    result.add(capability);
                }
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("Unknown Linux capability: " + name, e);
            }
        }
        return result;
    }

    private HostConfig buildHostConfig(ContainerSpec spec) {
        HostConfig hostConfig = HostConfig.newHostConfig();

        // Privileged mode (required for e.g. k3s containers)
        if (spec.privileged()) {
            hostConfig.withPrivileged(true);
        }
        LinuxOptions linux = spec.linuxOptions();
        List<Capability> capDrop = new ArrayList<>();
        List<Capability> capAdd = capabilities(linux.capAdd());
        if ("true".equals(ContainerStorageHelper.labelValue(
                spec.labels(), ContainerStorageHelper.SECURITY_GROUP_WORKLOAD_LABEL))) {
            // The security group is enforced inside the namespace the workload shares, so the
            // workload must not be able to rewrite it, whatever capabilities it asks for. Docker
            // applies a named add over a drop, so the two are taken out of the adds as well; ALL
            // among the adds is every capability but the dropped ones, so it can stay.
            capDrop.add(Capability.NET_ADMIN);
            capDrop.add(Capability.NET_RAW);
            capAdd.removeAll(capDrop);
        }
        for (Capability capability : capabilities(linux.capDrop())) {
            if (!capDrop.contains(capability)) {
                capDrop.add(capability);
            }
        }
        // The firewall helper only has to program nftables in the namespace it already owns,
        // which needs CAP_NET_ADMIN and nothing else that privileged mode would also grant.
        if ("true".equals(ContainerStorageHelper.labelValue(
                spec.labels(), ContainerStorageHelper.SECURITY_GROUP_HELPER_LABEL))
                && !capAdd.contains(Capability.NET_ADMIN)) {
            capAdd.add(Capability.NET_ADMIN);
        }
        if (!capDrop.isEmpty()) {
            hostConfig.withCapDrop(capDrop.toArray(new Capability[0]));
        }
        if (!capAdd.isEmpty()) {
            hostConfig.withCapAdd(capAdd.toArray(new Capability[0]));
        }
        if (!linux.devices().isEmpty()) {
            hostConfig.withDevices(linux.devices());
        }
        if (linux.shmSizeBytes() != null) {
            hostConfig.withShmSize(linux.shmSizeBytes());
        }
        if (!linux.tmpfs().isEmpty()) {
            hostConfig.withTmpFs(linux.tmpfs());
        }
        if (!linux.storageOpts().isEmpty()) {
            hostConfig.withStorageOpt(linux.storageOpts());
        }
        if (!linux.ulimits().isEmpty()) {
            hostConfig.withUlimits(linux.ulimits());
        }

        if (spec.cgroupnsMode() != null && !spec.cgroupnsMode().isBlank()) {
            hostConfig.withCgroupnsMode(spec.cgroupnsMode());
        }

        // Supplementary groups (Docker --group-add), e.g. to give a process access to a
        // group-shared volume without changing its primary uid/gid.
        if (spec.groupAdd() != null && !spec.groupAdd().isEmpty()) {
            hostConfig.withGroupAdd(spec.groupAdd());
        }

        // Memory limit
        if (spec.hasMemoryLimit()) {
            hostConfig.withMemory(spec.memoryBytes());
        } else {
            ContainerStorageHelper.applyServiceMemory(config, spec.labels(), hostConfig);
        }
        if (linux.memorySwapBytes() != null) {
            hostConfig.withMemorySwap(linux.memorySwapBytes());
        }
        if (linux.memorySwappiness() != null) {
            hostConfig.withMemorySwappiness(linux.memorySwappiness());
        }

        // CPU quota and weight
        if (spec.nanoCpus() != null && spec.nanoCpus() > 0) {
            hostConfig.withNanoCPUs(clampToHostCpus(spec.nanoCpus()));
        }
        if (spec.cpuShares() != null && spec.cpuShares() > 0) {
            hostConfig.withCpuShares(spec.cpuShares());
        }
        if (spec.readonlyRootfs()) {
            hostConfig.withReadonlyRootfs(true);
        }
        if (spec.init()) {
            hostConfig.withInit(true);
        }

        // Port bindings — services decide whether to request them based on their
        // own in-container-vs-native logic. When Floci runs inside Docker, most
        // backends are reached via the docker network IP, so services omit the
        // binding. ECR's sibling registry is the exception: it always publishes
        // its port because host-side docker clients (and CDK in compat tests)
        // connect via localhost:<hostPort>.
        if (spec.publishesPorts()) {
            Ports ports = new Ports();
            for (Map.Entry<Integer, Integer> entry : spec.portBindings().entrySet()) {
                int containerPort = entry.getKey();
                int hostPort = entry.getValue();
                ports.bind(ExposedPort.tcp(containerPort), bindingFor(spec, containerPort, hostPort));
                LOG.debugv("Port binding: {0} -> {1}", String.valueOf(containerPort),
                        hostPort == 0 ? "dynamic" : String.valueOf(hostPort));
            }
            hostConfig.withPortBindings(ports);
        } else if (spec.hasPortBindings()) {
            LOG.infov("Container {0} joins network {1}, which publishes no host ports; it serves {2} directly there",
                    spec.name(), spec.networkMode(), spec.portBindings().keySet());
        }

        // Network mode: set during creation unless the container connects after start (see
        // connectsAfterStart). host, none and container:<id> publish nothing and cannot be
        // connected after creation, so they always go on the HostConfig.
        if (spec.networkMode() != null && !spec.networkMode().isBlank() && !connectsAfterStart(spec)) {
            hostConfig.withNetworkMode(spec.networkMode());
        }

        // Mounts (named volumes, bind mounts)
        if (spec.mounts() != null && !spec.mounts().isEmpty()) {
            hostConfig.withMounts(spec.mounts());
        }

        // Legacy binds
        if (spec.binds() != null && !spec.binds().isEmpty()) {
            hostConfig.withBinds(spec.binds().toArray(new Bind[0]));
        }

        if (spec.volumesFrom() != null && !spec.volumesFrom().isEmpty()) {
            hostConfig.withVolumesFrom(spec.volumesFrom());
        }

        // Docker rejects extra_hosts together with container:<id> network mode. Containers
        // sharing another container's network namespace already inherit its network path.
        if (spec.extraHosts() != null && !spec.extraHosts().isEmpty()
                && !isContainerNetworkMode(spec.networkMode())) {
            hostConfig.withExtraHosts(spec.extraHosts().toArray(new String[0]));
        }

        // Log configuration (log rotation)
        if (spec.hasLogConfig()) {
            hostConfig.withLogConfig(spec.logConfig());
        }

        // DNS servers — used to inject Floci's embedded DNS so spawned containers
        // can resolve *.localhost.floci.io to Floci's Docker network IP. Docker rejects them
        // together with container:<id> network mode, where the resolver comes from that container.
        if (spec.dnsServers() != null && !spec.dnsServers().isEmpty()
                && !isContainerNetworkMode(spec.networkMode())) {
            hostConfig.withDns(spec.dnsServers().toArray(new String[0]));
        }

        // Device requests (GPUs). Only set when a caller asked: a daemon configured with an
        // accelerator runtime as its default must not start handing devices to every
        // container Floci launches.
        if (spec.hasDeviceRequests()) {
            hostConfig.withDeviceRequests(spec.deviceRequests());
        }

        return hostConfig;
    }

    /**
     * The host address a container port this manager publishes binds when its caller names none:
     * {@link PublishedPortAddress#LOOPBACK} or a configured address, or null for every interface.
     * A caller that publishes with an explicit address for a reason of its own (an address family,
     * say) uses it to keep that choice as narrow as the default.
     */
    public String defaultPublishedHostIp() {
        return publishedPortAddress.defaultHostIp();
    }

    /**
     * The host interface a published port binds to.
     *
     * <p>An explicit address from {@code portBindingHostIps} wins, so a caller that reads the
     * address from configuration keeps control of it. {@code loopbackPortBindings} is the fixed
     * form of the same decision, for a port that is an implementation detail and must never leave
     * the host. A port in neither binds {@link PublishedPortAddress}'s address, which follows Floci's
     * own listener: loopback when Floci is reachable on loopback only, every interface (Docker's own
     * default) otherwise.
     *
     * <p>A host port of 0 leaves the port to the daemon, and the endpoint is read back from
     * inspect after start. A port Floci picked itself would be probed where Floci runs, not where
     * the daemon binds it: on Docker Desktop that is the VM, whose ephemeral range lies inside the
     * Mac's, so a VM socket on the same number fails the start with "address already in use".
     */
    private Ports.Binding bindingFor(ContainerSpec spec, int containerPort, int hostPort) {
        String hostIp = spec.portBindingHostIps() == null
                ? null
                : spec.portBindingHostIps().get(containerPort);
        if (hostIp == null || hostIp.isBlank()) {
            hostIp = spec.loopbackPortBindings().contains(containerPort)
                    ? PublishedPortAddress.LOOPBACK
                    : publishedPortAddress.defaultHostIp();
        }
        return new Ports.Binding(hostIp, hostPort == 0 ? null : String.valueOf(hostPort));
    }

    /**
     * Holds a CPU quota to what the daemon will accept. Docker rejects a NanoCpus above the
     * host's CPU count ("range of CPUs is from 0.01 to 8.00, as there are only 8 CPUs
     * available"), while ECS accepts a task cpu of up to 196608 units, so a 16 vCPU task
     * asked for verbatim would simply fail to start on a smaller machine. Emulating the
     * larger task on fewer CPUs is closer to the caller's intent than refusing to run it.
     */
    private long clampToHostCpus(long nanoCpus) {
        Info info = daemonCpuInfo();
        Integer cpus = info == null ? null : info.getNCPU();
        if (cpus == null || cpus <= 0) {
            return nanoCpus;
        }
        long ceiling = cpus * NANO_CPUS_PER_CPU;
        if (nanoCpus <= ceiling) {
            return nanoCpus;
        }
        LOG.warnv("Requested {0} nanoCPUs but the Docker daemon reports {1} CPUs; clamping to {2}",
                nanoCpus, cpus, ceiling);
        return ceiling;
    }

    /** Whether an optional quota should be skipped for this launch. */
    public boolean cpuQuotaUnavailable() {
        Info info = daemonCpuInfo();
        return info == null || Boolean.FALSE.equals(info.getCpuCfsQuota());
    }

    /** Cache successful discovery only so a transient error can be retried on a later launch. */
    private Info daemonCpuInfo() {
        Info cached = daemonCpuInfo.get();
        if (cached != null) {
            return cached;
        }
        try {
            Info info = dockerClient.infoCmd().exec();
            daemonCpuInfo.compareAndSet(null, info);
        } catch (RuntimeException e) {
            LOG.debugv(e, "Could not read the Docker daemon's CPU information");
        }
        return daemonCpuInfo.get();
    }

    /**
     * Whether a container joins its network only after it starts. On Docker Desktop, naming the
     * network at creation together with port bindings suppresses the published ports, so a
     * container that publishes ports is created on the default bridge and connected afterwards.
     * Any other daemon publishes them on the named network, so the container is created there and
     * joins it alone. A daemon that cannot be asked is treated as Docker Desktop, and the answer is
     * kept either way, so a container's create and its start always take the same path.
     */
    private boolean connectsAfterStart(ContainerSpec spec) {
        return spec.publishesPorts() && isDockerDesktop();
    }

    private boolean isDockerDesktop() {
        Boolean known = dockerDesktop.get();
        if (known != null) {
            return known;
        }
        boolean desktop = DockerDaemon.operatingSystem(dockerClient).map(DockerDaemon::isDockerDesktop).orElse(true);
        return dockerDesktop.compareAndSet(null, desktop) ? desktop : dockerDesktop.get();
    }

    private static boolean isContainerNetworkMode(String networkMode) {
        return networkMode != null && networkMode.startsWith(CONTAINER_NETWORK_MODE_PREFIX);
    }

    private static boolean isHostNetworkMode(InspectContainerResponse inspect) {
        HostConfig hostConfig = inspect.getHostConfig();
        return hostConfig != null && "host".equals(hostConfig.getNetworkMode());
    }

    private static String networkNamespaceOwner(InspectContainerResponse inspect) {
        HostConfig hostConfig = inspect.getHostConfig();
        String networkMode = hostConfig == null ? null : hostConfig.getNetworkMode();
        return isContainerNetworkMode(networkMode)
                ? networkMode.substring(CONTAINER_NETWORK_MODE_PREFIX.length())
                : null;
    }

    private Map<Integer, EndpointInfo> resolveEndpoints(String containerId, ContainerSpec spec) {
        if (spec.exposedPorts() == null || spec.exposedPorts().isEmpty()) {
            return Map.of();
        }

        InspectContainerResponse inspect = dockerClient.inspectContainerCmd(containerId).exec();
        Map<Integer, EndpointInfo> endpoints = new HashMap<>();

        for (int containerPort : spec.exposedPorts()) {
            endpoints.put(containerPort, resolveEndpoint(inspect, containerPort, spec.networkMode()));
        }

        return endpoints;
    }

    private EndpointInfo resolveEndpoint(InspectContainerResponse inspect, int containerPort) {
        return resolveEndpoint(inspect, containerPort, null);
    }

    private EndpointInfo resolveEndpoint(InspectContainerResponse inspect, int containerPort,
                                         String preferredNetwork) {
        return resolveEndpoint(inspect, containerPort, preferredNetwork, false);
    }

    private EndpointInfo resolveEndpoint(InspectContainerResponse inspect, int containerPort,
                                         String preferredNetwork, boolean requireReachable) {
        if (!containerDetector.isRunningInContainer()) {
            // Native mode: the bound host port, on the daemon's host
            Map<ExposedPort, Ports.Binding[]> bindings = inspect.getNetworkSettings().getPorts().getBindings();
            Ports.Binding[] binding = bindings.get(ExposedPort.tcp(containerPort));

            if (binding != null && binding.length > 0) {
                int hostPort = Integer.parseInt(binding[0].getHostPortSpec());
                return new EndpointInfo(nativeDialHost(binding[0].getHostIp()), hostPort);
            }
            if (requireReachable) {
                throw new IllegalStateException(
                        "Container " + inspect.getId() + " has no published binding for port " + containerPort);
            }
            // Creation can still expose an internal-only port to another container.
            return new EndpointInfo("localhost", containerPort);
        }
        String host = resolveReachableHost(inspect, preferredNetwork);
        if (requireReachable && (host == null || host.isBlank())) {
            throw new IllegalStateException(
                    "Container " + inspect.getId() + " has no reachable address for port " + containerPort);
        }
        return new EndpointInfo(host, containerPort);
    }

    /**
     * Whether a port published on loopback only ({@link ContainerBuilder.Builder#withLoopbackPortBinding}) is out of
     * Floci's reach: Floci runs natively and its Docker daemon is reached over SSH, so the port is bound on the remote
     * host's loopback, where no connection from Floci's host arrives.
     */
    public boolean loopbackPortsOutOfReach() {
        return !containerDetector.isRunningInContainer() && sshEndpoint.isRemote();
    }

    /**
     * The host a natively running Floci dials a binding published on {@code hostIp} on: the daemon's host for every
     * interface or {@code 127.0.0.1}, otherwise the address itself, bracketed when IPv6, since a port bound on one
     * specific address answers there only.
     */
    String nativeDialHost(String hostIp) {
        return PublishedPortAddress.specificHost(hostIp).orElseGet(sshEndpoint::publishedPortHost);
    }

    private String resolveReachableHost(InspectContainerResponse inspect, String preferredNetwork) {
        if (isHostNetworkMode(inspect)) {
            return "localhost";
        }
        String owner = networkNamespaceOwner(inspect);
        if (owner != null) {
            return resolveReachableHost(dockerClient.inspectContainerCmd(owner).exec(), preferredNetwork);
        }
        return resolveContainerIp(inspect, preferredNetwork);
    }

    private String resolveContainerIp(InspectContainerResponse inspect, String preferredNetwork) {
        Map<String, ContainerNetwork> networks = inspect.getNetworkSettings().getNetworks();
        if (networks != null) {
            // Prefer the configured network so that when the container is on both
            // bridge (default) and the service network, we return the right IP.
            if (preferredNetwork != null && networks.containsKey(preferredNetwork)) {
                String ip = networks.get(preferredNetwork).getIpAddress();
                if (ip != null && !ip.isBlank()) {
                    return ip;
                }
            }
            // Fall back to any network
            for (Map.Entry<String, ContainerNetwork> entry : networks.entrySet()) {
                String ip = entry.getValue().getIpAddress();
                if (ip != null && !ip.isBlank()) {
                    return ip;
                }
            }
        }
        // Fallback to the global IP
        return inspect.getNetworkSettings().getIpAddress();
    }

    /**
     * Information about a created or adopted container.
     *
     * @param containerId the Docker container ID
     * @param endpoints map of container port to resolved endpoint (host:port for connection)
     * @param publishedHostPorts map of container port to the host port it is published on;
     *                           a port without a binding is absent
     */
    public record ContainerInfo(
            String containerId,
            Map<Integer, EndpointInfo> endpoints,
            Map<Integer, Integer> publishedHostPorts
    ) {
        public ContainerInfo(String containerId, Map<Integer, EndpointInfo> endpoints) {
            this(containerId, endpoints, Map.of());
        }

        /**
         * Gets the endpoint for a specific container port.
         */
        public EndpointInfo getEndpoint(int containerPort) {
            return endpoints.get(containerPort);
        }

        /**
         * Gets the host port a container port is published on, regardless of whether
         * Floci itself runs inside a container. Empty when the port has no binding.
         */
        public OptionalInt publishedHostPort(int containerPort) {
            Integer published = publishedHostPorts.get(containerPort);
            return published != null ? OptionalInt.of(published) : OptionalInt.empty();
        }
    }

    /**
     * Network endpoint information for connecting to a container.
     *
     * @param host the host to connect to (localhost in native mode, container IP in Docker mode)
     * @param port the port to connect to
     */
    public record EndpointInfo(String host, int port) {
        @Override
        public String toString() {
            return host + ":" + port;
        }
    }
}
