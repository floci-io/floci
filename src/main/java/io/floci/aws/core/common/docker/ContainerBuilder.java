package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.model.AccessMode;
import com.github.dockerjava.api.model.Bind;
import com.github.dockerjava.api.model.Device;
import com.github.dockerjava.api.model.DeviceRequest;
import com.github.dockerjava.api.model.HealthCheck;
import com.github.dockerjava.api.model.LogConfig;
import com.github.dockerjava.api.model.Mount;
import com.github.dockerjava.api.model.MountType;
import com.github.dockerjava.api.model.Ulimit;
import com.github.dockerjava.api.model.Volume;
import com.github.dockerjava.api.model.VolumeOptions;
import com.github.dockerjava.api.model.VolumesFrom;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.NetworkExposureGuard;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.core.docker.DockerHostResolver;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Fluent builder for constructing {@link ContainerSpec} instances.
 * Provides sensible defaults and integrates with Floci configuration.
 *
 * <p>Example usage:
 * <pre>{@code
 * ContainerSpec spec = containerBuilder.newContainer("nginx:latest")
 *     .withName("floci-my-service")
 *     .withEnv("MY_VAR", "value")
 *     .withDynamicPort(8080)
 *     .withDockerNetwork(config.services().myService().dockerNetwork())
 *     .withLogRotation()
 *     .build();
 * }</pre>
 *
 * <p>Shared code: other Floci emulators have their own copy. Replace this one when floci-core has it, see
 * <a href="https://github.com/floci-io/floci-core/issues/48">floci-core#48</a>.
 */
@ApplicationScoped
public class ContainerBuilder {

    private static final String HOST_DOCKER_INTERNAL = "host.docker.internal";

    /** The registry host an image names before its first {@code /}, a name or a bracketed IPv6 address, and a port. */
    private static final Pattern REGISTRY_HOST = Pattern.compile("(\\[[^\\]/]+\\]|[^/:\\[]+)(?::[0-9]+)?/");

    private final EmulatorConfig config;
    private final DockerHostResolver dockerHostResolver;
    private final EmbeddedDnsServer embeddedDnsServer;
    private final CurrentContainerNetworkResolver currentContainerNetworkResolver;
    private final ContainerEngineDetector containerEngineDetector;
    private final GelfLogListener gelfLogListener;

    @Inject
    public ContainerBuilder(EmulatorConfig config, DockerHostResolver dockerHostResolver,
                            EmbeddedDnsServer embeddedDnsServer,
                            CurrentContainerNetworkResolver currentContainerNetworkResolver,
                            ContainerEngineDetector containerEngineDetector,
                            GelfLogListener gelfLogListener) {
        this.config = config;
        this.dockerHostResolver = dockerHostResolver;
        this.embeddedDnsServer = embeddedDnsServer;
        this.currentContainerNetworkResolver = currentContainerNetworkResolver;
        this.containerEngineDetector = containerEngineDetector;
        this.gelfLogListener = gelfLogListener;
    }

    public ContainerBuilder(EmulatorConfig config, DockerHostResolver dockerHostResolver,
                            EmbeddedDnsServer embeddedDnsServer,
                            CurrentContainerNetworkResolver currentContainerNetworkResolver,
                            ContainerEngineDetector containerEngineDetector) {
        this(config, dockerHostResolver, embeddedDnsServer, currentContainerNetworkResolver,
                containerEngineDetector, GelfLogListener.disabled());
    }

    public ContainerBuilder(EmulatorConfig config, DockerHostResolver dockerHostResolver,
                            EmbeddedDnsServer embeddedDnsServer,
                            CurrentContainerNetworkResolver currentContainerNetworkResolver) {
        this(config, dockerHostResolver, embeddedDnsServer, currentContainerNetworkResolver, null);
    }

    public ContainerBuilder(EmulatorConfig config, DockerHostResolver dockerHostResolver,
                            EmbeddedDnsServer embeddedDnsServer) {
        this(config, dockerHostResolver, embeddedDnsServer, null);
    }

    /**
     * Creates a new builder for a container with the specified image.
     *
     * @param image Docker image name (e.g., "nginx:latest")
     * @return a new Builder instance
     */
    public Builder newContainer(String image) {
        Builder builder = new Builder(resolveImage(image), config, dockerHostResolver, embeddedDnsServer,
                currentContainerNetworkResolver, containerEngineDetector);
        if (gelfLogListener.enabled()) {
            builder.logDriver = gelfLogListener;
        }
        return builder;
    }

    /**
     * The Docker network a spec built with {@link Builder#withDockerNetwork} would land on: the
     * service's own setting, else the global default, else the network Floci itself is attached
     * to. Exposed because a caller occasionally needs that name before it has a spec to read it
     * from, for instance to allocate an address on the network the container is about to join.
     */
    public Optional<String> resolveDockerNetwork(Optional<String> serviceNetwork) {
        return resolveDockerNetwork(serviceNetwork, config, currentContainerNetworkResolver);
    }

    /**
     * The address {@link Builder#withEmbeddedDns} hands a container as its first resolver, when a
     * container on the network {@link Builder#withDockerNetwork} picks for {@code serviceNetwork} can
     * reach it; empty when it cannot or the embedded DNS server is not running. Exposed for a container
     * that must name that resolver alone in a file of its own, as a k3s node does for its pods, where an
     * unreachable one leaves no resolver at all. Floci in a container listens on its own address on its
     * own network, which Docker isolates from every other user-defined network. Floci running natively
     * listens on the Docker bridge address, which every container already gets as its resolver.
     */
    public Optional<String> embeddedDnsServerIpReachableOn(Optional<String> serviceNetwork) {
        Optional<String> dnsServerIp = embeddedDnsServer != null ? embeddedDnsServer.getServerIp() : Optional.empty();
        Optional<String> flociNetwork = currentContainerNetworkResolver != null
                ? currentContainerNetworkResolver.resolveNetworkName()
                : Optional.empty();
        if (dnsServerIp.isEmpty() || flociNetwork.isEmpty()) {
            return dnsServerIp;
        }
        return resolveDockerNetwork(serviceNetwork).equals(flociNetwork) ? dnsServerIp : Optional.empty();
    }

    private static Optional<String> resolveDockerNetwork(Optional<String> serviceNetwork, EmulatorConfig config,
                                                         CurrentContainerNetworkResolver currentContainerNetworkResolver) {
        return serviceNetwork
                .or(() -> config.docker().network())
                .filter(n -> !n.isBlank())
                .or(() -> currentContainerNetworkResolver != null
                        ? currentContainerNetworkResolver.resolveNetworkName()
                        : Optional.empty());
    }

    /**
     * The reference an image is launched under: {@code floci.docker.image-registry-base} in front of it, unless it is
     * already under that base, is an image id, or is in a registry on the Docker host's loopback (Floci's own ECR
     * among them), which no mirror holds.
     */
    public String resolveImage(String image) {
        return resolveImage(image, configuredImageRegistryBase(config));
    }

    static String resolveImage(String image, Optional<String> imageRegistryBase) {
        if (image == null || image.isBlank() || ImageCacheService.isImageId(image) || inLoopbackRegistry(image)) {
            return image;
        }
        return normalizeImageRegistryBase(imageRegistryBase)
                .filter(base -> !image.startsWith(base + "/"))
                .map(base -> base + "/" + image)
                .orElse(image);
    }

    /**
     * Whether an image is in a registry on the Docker host's loopback: {@code localhost}, a {@code .localhost} name,
     * Floci's {@code localhost.floci.io} alias or a loopback address in any spelling, with or without a port. Floci's
     * ECR hands its images out, and rewrites AWS-shaped ECR URIs to, {@code localhost:<port>/<account>/<region>/<repo>}
     * or {@code <account>.dkr.ecr.<region>.localhost[.floci.io]:<port>/<repo>}.
     */
    private static boolean inLoopbackRegistry(String image) {
        Matcher registry = REGISTRY_HOST.matcher(image);
        if (!registry.lookingAt()) {
            return false;
        }
        String host = registry.group(1).toLowerCase(Locale.ROOT);
        return host.endsWith(".localhost") || host.equals("localhost.floci.io") || host.endsWith(".localhost.floci.io")
                || NetworkExposureGuard.isLoopback(host);
    }

    private static Optional<String> configuredImageRegistryBase(EmulatorConfig config) {
        if (config == null || config.docker() == null) {
            return Optional.empty();
        }
        return config.docker().imageRegistryBase();
    }

    private static Optional<String> normalizeImageRegistryBase(Optional<String> imageRegistryBase) {
        return imageRegistryBase
                .map(String::trim)
                .filter(value -> !value.isBlank())
                .map(value -> {
                    while (value.endsWith("/")) {
                        value = value.substring(0, value.length() - 1);
                    }
                    return value;
                });
    }

    /** Returns whether an extra-host entry explicitly maps host.docker.internal to an address. */
    public static boolean isHostDockerInternalEntry(String entry) {
        int separator = entry.indexOf(':');
        return separator > 0 && separator < entry.length() - 1
                && HOST_DOCKER_INTERNAL.equalsIgnoreCase(entry.substring(0, separator));
    }

    /**
     * Fluent builder for constructing ContainerSpec instances.
     */
    public static class Builder {
        /** Docker's capability name for a GPU, as used by {@code docker run --gpus}. */
        private static final List<List<String>> GPU_CAPABILITY = List.of(List.of("gpu"));
        /** Count understood by the daemon as "every device it has", i.e. {@code --gpus all}. */
        private static final int ALL_DEVICES = -1;
        /**
         * Device-request driver that selects a Container Device Interface device by name.
         * Podman resolves this on its Docker-compatible create API (containers/podman#19338);
         * Docker's own NVIDIA path uses the count/id form instead.
         */
        private static final String CDI_DRIVER = "cdi";
        private static final String HOST_DOCKER_INTERNAL_GATEWAY = HOST_DOCKER_INTERNAL + ":host-gateway";

        private final String image;
        private final EmulatorConfig config;
        private final DockerHostResolver dockerHostResolver;
        private final EmbeddedDnsServer embeddedDnsServer;
        private final CurrentContainerNetworkResolver currentContainerNetworkResolver;
        private final ContainerEngineDetector containerEngineDetector;

        private String name;
        private final List<String> env = new ArrayList<>();
        private List<String> cmd;
        private List<String> entrypoint;
        private String workingDir;
        private Long memoryBytes;
        private Long nanoCpus;
        private Integer cpuShares;
        private boolean readonlyRootfs;
        private boolean init;
        private final Map<Integer, Integer> portBindings = new HashMap<>();
        private final List<Integer> loopbackPortBindings = new ArrayList<>();
        private final Map<Integer, String> portBindingHostIps = new HashMap<>();
        private final List<Integer> exposedPorts = new ArrayList<>();
        private String networkMode;
        private final List<Mount> mounts = new ArrayList<>();
        private final List<Bind> binds = new ArrayList<>();
        private final List<VolumesFrom> volumesFrom = new ArrayList<>();
        private final List<String> extraHosts = new ArrayList<>();
        private boolean automaticHostGatewayAdded;
        private final Map<String, String> labels = new HashMap<>();
        private LogConfig logConfig;
        private boolean privileged;
        private String cgroupnsMode;
        private String user;
        private final List<String> groupAdd = new ArrayList<>();
        private final List<String> dnsServers = new ArrayList<>();
        private final List<String> linkLocalIps = new ArrayList<>();
        private final List<DeviceRequest> deviceRequests = new ArrayList<>();
        private final List<String> capAdd = new ArrayList<>();
        private final List<String> capDrop = new ArrayList<>();
        private final List<Device> devices = new ArrayList<>();
        private Long shmSizeBytes;
        private final Map<String, String> tmpfs = new HashMap<>();
        private final Map<String, String> storageOpts = new HashMap<>();
        private Long memorySwapBytes;
        private Long memorySwappiness;
        private final List<Ulimit> ulimits = new ArrayList<>();
        private boolean javaTrustStore;
        private String dnsName;
        private final List<String> joinedNetworks = new ArrayList<>();
        private HealthCheck healthCheck;
        private String httpsFlociEndpoint;
        private GelfLogListener logDriver;
        private boolean pushedLogs;

        Builder(String image, EmulatorConfig config, DockerHostResolver dockerHostResolver,
                EmbeddedDnsServer embeddedDnsServer,
                CurrentContainerNetworkResolver currentContainerNetworkResolver,
                ContainerEngineDetector containerEngineDetector) {
            this.image = image;
            this.config = config;
            this.dockerHostResolver = dockerHostResolver;
            this.embeddedDnsServer = embeddedDnsServer;
            this.currentContainerNetworkResolver = currentContainerNetworkResolver;
            this.containerEngineDetector = containerEngineDetector;
        }

        /**
         * Sets the container name.
         */
        public Builder withName(String name) {
            this.name = name;
            return this;
        }

        /**
         * Adds a single environment variable.
         */
        public Builder withEnv(String key, String value) {
            this.env.add(key + "=" + value);
            return this;
        }

        /**
         * Adds multiple environment variables from a list of "KEY=value" strings.
         */
        public Builder withEnv(List<String> env) {
            this.env.addAll(env);
            return this;
        }

        /**
         * Removes the environment variable {@code key}, however many times it was added.
         */
        public Builder withoutEnv(String key) {
            String entry = key + "=";
            this.env.removeIf(variable -> variable.startsWith(entry));
            return this;
        }

        /**
         * Sets the container command (overrides image CMD).
         */
        public Builder withCmd(List<String> cmd) {
            this.cmd = cmd;
            return this;
        }

        /**
         * Sets the container command from a single string (for simple commands).
         */
        public Builder withCmd(String cmd) {
            this.cmd = List.of(cmd);
            return this;
        }

        /**
         * Sets the container entrypoint (overrides image ENTRYPOINT).
         */
        public Builder withEntrypoint(List<String> entrypoint) {
            this.entrypoint = entrypoint;
            return this;
        }

        /**
         * Sets the working directory inside the container (overrides image WORKDIR).
         */
        public Builder withWorkingDir(String workingDir) {
            this.workingDir = workingDir;
            return this;
        }

        /**
         * Sets the memory limit in megabytes.
         */
        public Builder withMemoryMb(int memoryMb) {
            this.memoryBytes = (long) memoryMb * 1024 * 1024;
            return this;
        }

        /**
         * Sets the memory limit in bytes.
         */
        public Builder withMemoryBytes(long memoryBytes) {
            this.memoryBytes = memoryBytes;
            return this;
        }

        /**
         * Caps the container at a fraction of the host's CPUs, expressed the way ECS expresses it:
         * 1024 CPU units is one vCPU.
         */
        public Builder withCpuUnits(int cpuUnits) {
            return withNanoCpus(cpuUnits * 1_000_000_000L / 1024L);
        }

        /** Sets the CPU quota in billionths of a CPU. */
        public Builder withNanoCpus(long nanoCpus) {
            this.nanoCpus = nanoCpus;
            return this;
        }

        /**
         * Sets the container's relative CPU weight, which is what a container-level {@code cpu}
         * means when several containers share a task's CPU allocation.
         */
        public Builder withCpuShares(int cpuShares) {
            this.cpuShares = cpuShares;
            return this;
        }

        /** Mounts the container's own filesystem read only. */
        public Builder withReadonlyRootfs() {
            this.readonlyRootfs = true;
            return this;
        }

        /**
         * Runs Docker's init process as PID 1, which forwards signals to the command (Docker
         * {@code --init}). The kernel gives PID 1 no default signal actions, so a command that
         * installs no SIGTERM handler of its own ignores the stop request and only goes when
         * Docker sends SIGKILL at the end of the stop timeout.
         */
        public Builder withInit() {
            this.init = true;
            return this;
        }

        /**
         * With TLS on, has the container's JVMs trust Floci's CA: the CA bundle's Java trust store goes in beside
         * the bundle, and {@code JAVA_TOOL_OPTIONS} points at it, ahead of the options the container would have
         * had, so a trust store they name replaces Floci's. For a container whose workload may be Java.
         */
        public Builder withJavaTrustStore() {
            this.javaTrustStore = true;
            return this;
        }

        /**
         * Names Floci over https, {@code httpsFlociEndpoint}, instead of over http in the container's
         * {@code AWS_ENDPOINT_URL} and {@code FLOCI_ENDPOINT}, once the container trusts Floci's CA: the CA bundle
         * went in, the Java trust store too when {@link #withJavaTrustStore} asked for it, and neither the
         * environment nor, for the JVM's options, the image names a trust store of its own. Otherwise both stay
         * http. Only Floci's own entry for each is switched, the first in the environment, so an entry the workload
         * adds after it, which the container gets instead, is kept as it is. For a container whose every runtime
         * reads the CA bundle's variables, or the Java trust store, so an https endpoint works wherever http did.
         */
        public Builder withHttpsFlociEndpoint(String httpsFlociEndpoint) {
            this.httpsFlociEndpoint = httpsFlociEndpoint;
            return this;
        }

        /**
         * Adds a port binding from container port to a specific host port, on the host address
         * {@link PublishedPortAddress} chooses: the same reach as Floci's own listener.
         */
        public Builder withPortBinding(int containerPort, int hostPort) {
            this.portBindings.put(containerPort, hostPort);
            this.exposedPorts.add(containerPort);
            return this;
        }

        /**
         * Adds a port binding to a specific host port on a specific host interface.
         *
         * <p>Use this for a port whose reachability is an operator decision rather than a fixed
         * property of the container: the caller passes the configured address through, and a null
         * or blank one falls back to {@link PublishedPortAddress}'s address, as
         * {@link #withPortBinding(int, int)} does.
         */
        public Builder withPortBinding(int containerPort, int hostPort, String hostIp) {
            withPortBinding(containerPort, hostPort);
            if (hostIp != null && !hostIp.isBlank()) {
                this.portBindingHostIps.put(containerPort, hostIp.strip());
            }
            return this;
        }

        /**
         * Publishes a container port to the host loopback interface only.
         *
         * <p>Use this for implementation backends reached through Floci's public data plane,
         * not for customer-facing service endpoints.
         */
        public Builder withLoopbackPortBinding(int containerPort, int hostPort) {
            this.portBindings.put(containerPort, hostPort);
            this.loopbackPortBindings.add(containerPort);
            this.exposedPorts.add(containerPort);
            return this;
        }

        /**
         * Adds a port binding with dynamic host port allocation, on the host address
         * {@link PublishedPortAddress} chooses. Use this when you don't care which host port is used.
         */
        public Builder withDynamicPort(int containerPort) {
            return withPortBinding(containerPort, 0);
        }

        /**
         * Exposes a port without creating a host binding.
         * Useful when containers communicate via Docker network.
         */
        public Builder withExposedPort(int port) {
            this.exposedPorts.add(port);
            return this;
        }

        /**
         * Sets the Docker network mode directly.
         */
        public Builder withNetworkMode(String networkMode) {
            this.networkMode = networkMode;
            return this;
        }

        /**
         * Adds a link-local IPv4 address to the container's endpoint on the configured Docker
         * network, which must be user-defined. Only that one network is supported. The spec is
         * rejected at {@link #build()} when the address or the network is not valid for this.
         * Docker does not check that an address is unique on the network, so callers allocate them.
         */
        public Builder withLinkLocalIp(String ip) {
            if (ip != null && !ip.isBlank() && !linkLocalIps.contains(ip.trim())) {
                linkLocalIps.add(ip.trim());
            }
            return this;
        }

        /**
         * Gives the container {@code name} as its host name and as its alias on the user-defined network it joins at
         * creation, so the other containers there reach it by that name.
         */
        public Builder withDnsName(String name) {
            this.dnsName = name;
            return this;
        }

        /**
         * Joins the container to {@code network} too, a user-defined network, before it starts, with no alias of its
         * own there, so it reaches the containers on that network from its first moment.
         */
        public Builder withJoinedNetwork(String network) {
            if (network != null && !network.isBlank() && !joinedNetworks.contains(network)) {
                joinedNetworks.add(network);
            }
            return this;
        }

        /**
         * Replaces the image's HEALTHCHECK. Docker takes a member left unset from the image's, and a test of
         * {@code NONE} turns the image's check off.
         */
        public Builder withHealthCheck(HealthCheck healthCheck) {
            this.healthCheck = healthCheck;
            return this;
        }

        /**
         * Sets the Docker network from a service-specific Optional, falling back to
         * the global services.dockerNetwork() if not present.
         * This is the standard pattern for Floci container services.
         */
        public Builder withDockerNetwork(Optional<String> serviceNetwork) {
            ContainerBuilder.resolveDockerNetwork(serviceNetwork, config, currentContainerNetworkResolver)
                    .ifPresent(n -> this.networkMode = n);
            return this;
        }

        /**
         * Adds a bind mount from host path to container path.
         */
        public Builder withBind(String hostPath, String containerPath) {
            this.binds.add(new Bind(hostPath, new Volume(containerPath)));
            return this;
        }

        public Builder withReadOnlyBind(String hostPath, String containerPath) {
            this.binds.add(new Bind(hostPath, new Volume(containerPath), AccessMode.ro));
            return this;
        }

        /**
         * Adds a read-write named volume mount.
         */
        public Builder withNamedVolume(String volumeName, String containerPath) {
            return withNamedVolume(volumeName, containerPath, false);
        }

        /**
         * Adds a named volume mount, read-only when {@code readOnly} is true.
         */
        public Builder withNamedVolume(String volumeName, String containerPath, boolean readOnly) {
            return withMount(volumeMount(volumeName, containerPath, readOnly));
        }

        /**
         * Adds a mount of a named volume that is ready as it is: Docker copies nothing of the image's into it, even
         * where it is empty.
         */
        public Builder withPreparedVolume(String volumeName, String containerPath, boolean readOnly) {
            return withMount(volumeMount(volumeName, containerPath, readOnly)
                    .withVolumeOptions(new VolumeOptions().withNoCopy(true)));
        }

        private static Mount volumeMount(String volumeName, String containerPath, boolean readOnly) {
            return new Mount().withType(MountType.VOLUME).withSource(volumeName).withTarget(containerPath)
                    .withReadOnly(readOnly);
        }

        /**
         * Inherits every volume declared by another container.
         */
        public Builder withVolumesFrom(String sourceContainerId, boolean readOnly) {
            volumesFrom.add(new VolumesFrom(sourceContainerId, readOnly ? AccessMode.ro : AccessMode.rw));
            return this;
        }

        /**
         * Adds a mount (any type: volume, bind, tmpfs).
         */
        public Builder withMount(Mount mount) {
            this.mounts.add(mount);
            return this;
        }

        /**
         * Adds the host.docker.internal extra host entry on Linux Docker.
         * Docker Desktop provides this hostname; Podman may provide it when the host address is known.
         */
        public Builder withHostDockerInternalOnLinux() {
            if (dockerHostResolver.isLinuxHost()
                    && extraHosts.stream().noneMatch(ContainerBuilder::isHostDockerInternalEntry)
                    && (containerEngineDetector == null || !containerEngineDetector.isPodmanDaemon())) {
                this.extraHosts.add(HOST_DOCKER_INTERNAL_GATEWAY);
                this.automaticHostGatewayAdded = true;
            }
            return this;
        }

        /**
         * Adds a custom extra host entry.
         */
        public Builder withExtraHost(String hostname, String ip) {
            String entry = hostname + ":" + ip;
            if (automaticHostGatewayAdded && isHostDockerInternalEntry(entry)) {
                this.extraHosts.remove(HOST_DOCKER_INTERNAL_GATEWAY);
                this.automaticHostGatewayAdded = false;
            }
            this.extraHosts.add(entry);
            return this;
        }

        /**
         * Adds a single Docker label. Merged over the default floci-aws labels at
         * container creation; a per-spec label wins on key conflicts.
         */
        public Builder withLabel(String key, String value) {
            this.labels.put(key, value);
            return this;
        }

        /**
         * Adds multiple Docker labels. Merged over the default floci-aws labels at
         * container creation; per-spec labels win on key conflicts.
         */
        public Builder withLabels(Map<String, String> labels) {
            this.labels.putAll(labels);
            return this;
        }

        /**
         * Enables log rotation with default settings from configuration.
         * Uses json-file driver with max-size and max-file from config.
         */
        public Builder withLogRotation() {
            String maxSize = config.docker().logMaxSize();
            String maxFile = config.docker().logMaxFile();
            return withLogRotation(maxSize, maxFile);
        }

        /**
         * Enables log rotation with custom settings.
         *
         * @param maxSize maximum log file size (e.g., "10m", "100k", "1g")
         * @param maxFile maximum number of log files to retain
         */
        public Builder withLogRotation(String maxSize, String maxFile) {
            this.logConfig = new LogConfig(
                    LogConfig.LoggingType.JSON_FILE,
                    Map.of("max-size", maxSize, "max-file", maxFile));
            return this;
        }

        /**
         * Marks a container whose owner attaches its log with one of the {@code attachPolled} methods of
         * {@link ContainerLogStreamer}. In the opt-in log-driver mode the daemon then pushes that log to Floci
         * instead of Floci reading it on a timer; a container nobody attaches keeps its json-file log.
         */
        public Builder withPushedLogs() {
            this.pushedLogs = true;
            return this;
        }

        /**
         * Sets a custom log configuration.
         */
        public Builder withLogConfig(LogConfig logConfig) {
            this.logConfig = logConfig;
            return this;
        }

        /**
         * Runs the container in privileged mode (required for k3s and similar containers
         * that need full system access).
         */
        public Builder withPrivileged(boolean privileged) {
            this.privileged = privileged;
            return this;
        }

        public Builder withCgroupnsMode(String cgroupnsMode) {
            this.cgroupnsMode = cgroupnsMode;
            return this;
        }

        /**
         * Sets the user the container process runs as, formatted {@code "uid[:gid]"}
         * (Docker's top-level container user). Null or blank leaves the image {@code USER}
         * in effect.
         */
        public Builder withUser(String user) {
            this.user = user;
            return this;
        }

        /**
         * Adds a supplementary group id to the container process (Docker {@code --group-add}),
         * so it can access group-owned resources without changing its primary uid/gid. Blank
         * ids are ignored.
         */
        public Builder withGroupAdd(String groupId) {
            if (groupId != null && !groupId.isBlank()) {
                this.groupAdd.add(groupId);
            }
            return this;
        }

        /**
         * Requests {@code count} GPUs, the equivalent of {@code docker run --gpus <count>}.
         * The daemon chooses which devices. Prefer {@link #withGpuDeviceIds(List)} or
         * {@link #withCdiDevices(List)} when the caller has to pin specific hardware.
         *
         * <p>Docker only. Podman accepts this form on its Docker-compatible API and then
         * starts the container with no device attached (containers/podman#22645), so a
         * caller that may be talking to Podman should use {@link #withCdiDevices(List)},
         * whose failure mode is a refused start rather than a silent CPU-only container.
         *
         * @param count how many GPUs to request; must be at least one
         * @throws IllegalArgumentException if {@code count} is below one
         * @throws IllegalStateException if a device request was already made
         */
        public Builder withGpuCount(int count) {
            if (count < 1) {
                throw new IllegalArgumentException(
                        "GPU count must be at least 1, or use withAllGpus(); got " + count);
            }
            requireNoExistingDeviceRequest();
            deviceRequests.add(new DeviceRequest()
                    .withCount(count)
                    .withCapabilities(GPU_CAPABILITY));
            return this;
        }

        /**
         * Requests every GPU the daemon exposes, the equivalent of {@code docker run --gpus all}.
         * Docker only, with the same Podman caveat as {@link #withGpuCount(int)}.
         *
         * @throws IllegalStateException if a device request was already made
         */
        public Builder withAllGpus() {
            requireNoExistingDeviceRequest();
            deviceRequests.add(new DeviceRequest()
                    .withCount(ALL_DEVICES)
                    .withCapabilities(GPU_CAPABILITY));
            return this;
        }

        /**
         * Requests specific GPUs by daemon-assigned id, the equivalent of
         * {@code docker run --gpus '"device=0,GPU-<uuid>"'}. Ids are indices or vendor UUIDs.
         *
         * <p>Indices are not stable across hosts or reboots, so a caller pinning hardware
         * should prefer a UUID.
         *
         * @param deviceIds device ids to request; must be non-empty and individually non-blank
         * @throws IllegalArgumentException if the list is empty or holds a blank id
         * @throws IllegalStateException if a device request was already made
         */
        public Builder withGpuDeviceIds(List<String> deviceIds) {
            requireUsableIds(deviceIds, "GPU device id");
            requireNoExistingDeviceRequest();
            // Count and ids are alternatives in Docker's API, and sending both is rejected
            // by the daemon, so this form deliberately leaves the count unset.
            deviceRequests.add(new DeviceRequest()
                    .withDeviceIds(List.copyOf(deviceIds))
                    .withCapabilities(GPU_CAPABILITY));
            return this;
        }

        /**
         * Requests devices by Container Device Interface name, such as
         * {@code nvidia.com/gpu=GPU-<uuid>}. CDI is how a Podman daemon exposes accelerators
         * over its Docker-compatible API, and it is not GPU-specific: the name identifies
         * whatever device the host's CDI specs describe.
         *
         * <p>No capability is attached, because the CDI name already selects the device;
         * the daemon resolves it against the host's CDI specs and fails the container start
         * if it cannot.
         *
         * @param cdiDeviceNames fully-qualified CDI names, each {@code <vendor>/<class>=<name>}
         * @throws IllegalArgumentException if the list is empty, or a name is blank or unqualified
         * @throws IllegalStateException if a device request was already made
         */
        public Builder withCdiDevices(List<String> cdiDeviceNames) {
            requireUsableIds(cdiDeviceNames, "CDI device name");
            for (String name : cdiDeviceNames) {
                // Catches the common mistake of passing a device path such as /dev/nvidia0,
                // which the daemon would otherwise reject with an unresolvable-device error
                // that does not say what was actually wrong with the value.
                if (!name.contains("/") || !name.contains("=")) {
                    throw new IllegalArgumentException(
                            "CDI device name must be fully qualified as <vendor>/<class>=<name>; got " + name);
                }
            }
            requireNoExistingDeviceRequest();
            deviceRequests.add(new DeviceRequest()
                    .withDriver(CDI_DRIVER)
                    .withDeviceIds(List.copyOf(cdiDeviceNames)));
            return this;
        }

        /**
         * Adds a capability to the daemon's default set ({@code --cap-add}), named without the
         * {@code CAP_} prefix, or {@code ALL}.
         */
        public Builder withCapAdd(String capability) {
            this.capAdd.add(capability);
            return this;
        }

        /**
         * Drops a capability from the daemon's default set ({@code --cap-drop}), named without the
         * {@code CAP_} prefix, or {@code ALL}.
         */
        public Builder withCapDrop(String capability) {
            this.capDrop.add(capability);
            return this;
        }

        /**
         * Exposes a host device inside the container ({@code --device}).
         *
         * @param cgroupPermissions any of {@code r}, {@code w} and {@code m}, as Docker takes them
         */
        public Builder withDevice(String hostPath, String containerPath, String cgroupPermissions) {
            this.devices.add(new Device(cgroupPermissions, containerPath, hostPath));
            return this;
        }

        /**
         * Sets the size of {@code /dev/shm} ({@code --shm-size}).
         */
        public Builder withShmSizeBytes(long shmSizeBytes) {
            this.shmSizeBytes = shmSizeBytes;
            return this;
        }

        /**
         * Mounts a tmpfs at {@code containerPath} ({@code --tmpfs}), with Docker's option string,
         * such as {@code "noexec,size=64m"}.
         */
        public Builder withTmpfs(String containerPath, String options) {
            this.tmpfs.put(containerPath, options);
            return this;
        }

        /**
         * Sets a storage driver option for the container's writable layer ({@code --storage-opt}).
         */
        public Builder withStorageOpt(String key, String value) {
            this.storageOpts.put(key, value);
            return this;
        }

        /**
         * Caps memory plus swap ({@code --memory-swap}); a value equal to the memory limit means
         * the container does not swap.
         */
        public Builder withMemorySwapBytes(long memorySwapBytes) {
            this.memorySwapBytes = memorySwapBytes;
            return this;
        }

        /**
         * Sets the container's swappiness, 0 to 100 ({@code --memory-swappiness}).
         */
        public Builder withMemorySwappiness(long memorySwappiness) {
            this.memorySwappiness = memorySwappiness;
            return this;
        }

        /**
         * Sets a resource limit ({@code --ulimit name=soft:hard}), {@code -1} meaning unlimited.
         */
        public Builder withUlimit(String name, long softLimit, long hardLimit) {
            this.ulimits.add(new Ulimit(name, softLimit, hardLimit));
            return this;
        }

        private void requireNoExistingDeviceRequest() {
            if (!deviceRequests.isEmpty()) {
                throw new IllegalStateException(
                        "A device request is already set; count, device ids and CDI names are alternatives");
            }
        }

        private static void requireUsableIds(List<String> ids, String description) {
            if (ids == null || ids.isEmpty()) {
                throw new IllegalArgumentException("At least one " + description + " is required");
            }
            for (String id : ids) {
                if (id == null || id.isBlank()) {
                    throw new IllegalArgumentException("A " + description + " must not be blank");
                }
            }
        }

        /**
         * Injects Floci's embedded DNS server into the container so virtual-hosted
         * S3 hostnames (my-bucket.localhost.floci.io) resolve to Floci's Docker
         * network IP. No-op when explicit resolvers were already supplied or the embedded
         * DNS server is not running.
         *
         * <p>When {@code floci.dns.container-fallback-enabled} is set, the configured public
         * fallback resolvers are appended after Floci's IP so the container's own resolver can
         * fall through for public hostnames if Floci's embedded forwarder cannot answer.
         */
        public Builder withEmbeddedDns() {
            if (!dnsServers.isEmpty()) {
                return this;
            }
            embeddedDnsServer.getServerIp().ifPresent(flociIp -> {
                dnsServers.add(flociIp);
                if (config.dns().containerFallbackEnabled()) {
                    for (String fallback : config.dns().containerFallbackServers()) {
                        if (fallback != null && !fallback.isBlank() && !dnsServers.contains(fallback.trim())) {
                            dnsServers.add(fallback.trim());
                        }
                    }
                }
            });
            return this;
        }

        /** Adds a DNS server to the container configuration. */
        public Builder withDnsServer(String dnsServer) {
            if (dnsServer != null && !dnsServer.isBlank()) {
                dnsServers.add(dnsServer);
            }
            return this;
        }

        /**
         * Builds the immutable ContainerSpec.
         */
        public ContainerSpec build() {
            LogConfig effectiveLogConfig = logConfig;
            Map<String, String> effectiveLabels = labels;
            if (pushedLogs && logDriver != null && logConfig != null
                    && logConfig.getType() == LogConfig.LoggingType.JSON_FILE) {
                // The opt-in log-driver mode: the daemon pushes this container's log to Floci.
                String token = GelfLogListener.newToken();
                effectiveLabels = new HashMap<>(labels);
                effectiveLabels.put(GelfLogListener.LOG_TOKEN_LABEL, token);
                effectiveLogConfig = logDriver.logConfigFor(token, logConfig.getConfig());
            }
            return new ContainerSpec(
                    image,
                    name,
                    List.copyOf(env),
                    cmd != null ? List.copyOf(cmd) : null,
                    entrypoint != null ? List.copyOf(entrypoint) : null,
                    memoryBytes,
                    Map.copyOf(portBindings),
                    List.copyOf(loopbackPortBindings),
                    List.copyOf(exposedPorts),
                    networkMode,
                    List.copyOf(mounts),
                    List.copyOf(binds),
                    List.copyOf(volumesFrom),
                    List.copyOf(extraHosts),
                    Map.copyOf(effectiveLabels),
                    effectiveLogConfig,
                    privileged,
                    cgroupnsMode,
                    List.copyOf(dnsServers),
                    workingDir,
                    user,
                    List.copyOf(groupAdd),
                    List.copyOf(deviceRequests),
                    nanoCpus,
                    cpuShares,
                    readonlyRootfs,
                    List.copyOf(linkLocalIps),
                    Map.copyOf(portBindingHostIps),
                    init,
                    new LinuxOptions(List.copyOf(capAdd), List.copyOf(capDrop), List.copyOf(devices),
                            shmSizeBytes, Map.copyOf(tmpfs), Map.copyOf(storageOpts),
                            memorySwapBytes, memorySwappiness, List.copyOf(ulimits)),
                    javaTrustStore,
                    dnsName,
                    List.copyOf(joinedNetworks),
                    healthCheck,
                    httpsFlociEndpoint
            );
        }
    }
}
