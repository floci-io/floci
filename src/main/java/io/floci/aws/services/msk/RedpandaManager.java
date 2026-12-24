package io.floci.aws.services.msk;

import com.github.dockerjava.api.exception.NotFoundException;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.core.common.docker.ContainerLiveness;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.PortAllocator;
import io.floci.aws.core.common.docker.PublishedPortAddress;
import io.floci.aws.services.msk.model.MskCluster;
import io.floci.core.docker.ContainerDetector;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

@ApplicationScoped
public class RedpandaManager {

    private static final Logger LOG = Logger.getLogger(RedpandaManager.class);
    private static final int KAFKA_PORT = 9092;
    // Second Kafka listener, only used when Floci runs in a container: published to a host port
    // and advertised with a host-reachable address, for clients outside the Docker network.
    static final int KAFKA_HOST_LISTENER_PORT = 9093;
    static final int ADMIN_PORT = 9644;
    static final String NODE_EXPORTER_SUFFIX = "-node-exporter";
    /** The {@link ContainerStorageHelper#COMPONENT_LABEL} of a node exporter, which shares its broker's identity. */
    static final String NODE_EXPORTER_COMPONENT = "node-exporter";

    // Redpanda's Admin API exposes readiness at /v1/status/ready. /ready always returns 404
    private static final String ADMIN_READY_PATH = "/v1/status/ready";
    private static final String ADMIN_SCRAM_USERS_PATH = "/v1/security/users";
    private static final String ADMIN_SCRAM_USER_PATH_TEMPLATE = "/v1/security/users/%s";
    /** How long a listing by the broker's rpk may take before the broker is taken as unable to answer. */
    private static final int RPK_TIMEOUT_SECONDS = 15;

    private record StartedBroker(int hostPort, ContainerInfo info) {
    }

    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final ContainerLogStreamer logStreamer;
    private final ContainerDetector containerDetector;
    private final EmulatorConfig config;
    private final RegionResolver regionResolver;
    private final PortAllocator portAllocator;
    private final ObjectMapper objectMapper;
    private final Map<String, Closeable> logStreams = new ConcurrentHashMap<>();
    // Container mode only, keyed like logStreams: the host port the host listener is published
    // on (not recoverable from the bootstrap string, which may be the Docker-network address).
    private final Map<String, Integer> hostListenerPorts = new ConcurrentHashMap<>();
    /** The listings whose last run failed, by cluster ARN and command, each warned of once until it answers again. */
    private final Set<String> failedListings = ConcurrentHashMap.newKeySet();
    private volatile boolean dockerUnavailableLogged;

    @Inject
    public RedpandaManager(ContainerBuilder containerBuilder,
                           ContainerLifecycleManager lifecycleManager,
                           ContainerLogStreamer logStreamer,
                           ContainerDetector containerDetector,
                           EmulatorConfig config,
                           RegionResolver regionResolver,
                           PortAllocator portAllocator,
                           ObjectMapper objectMapper) {
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.logStreamer = logStreamer;
        this.containerDetector = containerDetector;
        this.config = config;
        this.regionResolver = regionResolver;
        this.portAllocator = portAllocator;
        this.objectMapper = objectMapper;
    }

    /**
     * Attempts {@link #startContainer} and reports the broker as unavailable instead of
     * propagating the failure, when the cause is that no Docker daemon is reachable from Floci:
     * Floci running inside Docker without a mounted socket, or a stopped daemon on the host. A
     * failure raised while the daemon <em>is</em> reachable is a genuine container problem and
     * still propagates, so nothing changes for a Floci that can start Redpanda containers.
     *
     * @return {@code true} when the container started, {@code false} when no Docker daemon is
     *         reachable
     */
    public boolean tryStartContainer(MskCluster cluster) {
        try {
            startContainer(cluster);
            dockerUnavailableLogged = false;
            return true;
        } catch (RuntimeException e) {
            if (isDockerReachable()) {
                throw e;
            }
            if (!dockerUnavailableLogged) {
                dockerUnavailableLogged = true;
                LOG.warnv("No Docker daemon is reachable from Floci ({0}). MSK metadata operations "
                        + "keep working and clusters still reach ACTIVE, but they have no backing "
                        + "Kafka broker until a daemon becomes reachable.", e.getMessage());
            }
            return false;
        }
    }

    /**
     * Probes the configured Docker endpoint, which is how a missing daemon is told apart from a
     * container that failed for its own reasons.
     */
    public boolean isDockerReachable() {
        return lifecycleManager.isDockerReachable();
    }

    /** Whether the cluster's first start downloads the broker's image, or its node exporter's when it runs one. */
    public boolean needsImagePull(MskCluster cluster) {
        return lifecycleManager.needsImagePull(config.services().msk().defaultImage())
                || (MskBrokerAddresses.runsNodeExporter(cluster)
                        && lifecycleManager.needsImagePull(config.services().msk().nodeExporterImage()));
    }

    /**
     * Downloads the images the cluster's first start needs. A node exporter image that cannot be downloaded is only
     * logged, as the cluster runs without its node exporter then.
     */
    public void pullImages(MskCluster cluster) {
        lifecycleManager.pullImage(config.services().msk().defaultImage());
        if (!MskBrokerAddresses.runsNodeExporter(cluster)) {
            return;
        }
        try {
            lifecycleManager.pullImage(config.services().msk().nodeExporterImage());
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not download the node exporter image of MSK cluster {0}", cluster.getClusterName());
        }
    }

    public void startContainer(MskCluster cluster) {
        String image = config.services().msk().defaultImage();
        LOG.infov("Starting Redpanda container for MSK cluster: {0} using image {1}", cluster.getClusterName(), image);

        String containerName = containerName(cluster);

        // Cleanup stale container
        ContainerStorageHelper.removeStaleContainer(config, lifecycleManager, containerName);

        // Redpanda embeds broker addresses in Kafka protocol responses (Metadata,
        // FindCoordinator, ...) and clients reconnect directly to whatever address
        // it advertises. Without --advertise-kafka-addr, Redpanda advertises its own
        // self-perceived loopback (127.0.0.1:9092), which no client outside the
        // container can ever reach — so we must resolve and pass the externally
        // reachable address up front. The host port has to be known before the
        // container starts (the flag is a startup arg), so in native mode we
        // pre-allocate it ourselves instead of letting Docker assign one dynamically.
        //
        // One advertised address cannot serve both sibling containers and the host, so Redpanda
        // gets two listeners. A Kafka client is always handed the address of the listener it
        // connected through:
        //   internal (9092): <containerName>:9092, resolved by sibling containers through
        //                    Docker's embedded DNS, or mapped to the broker's address
        //                    ({@link #siblingBroker}) on a network that does not resolve names
        //   host     (9093): published to a pre-allocated host port and advertised as
        //                    <bootstrap-hostname or localhost>:<port>, for clients on the Docker host,
        //                    Floci itself among them when it runs natively
        boolean inContainer = containerDetector.isRunningInContainer();
        // allocate() cannot see a non-Docker process holding a host port when Floci runs in a
        // container, so Docker can still refuse the port it picked. allocateAndStart then moves on
        // to the next port in the range, and releases the port when anything else fails before
        // the container starts, volume setup included. Once it returns, the running container
        // holds the port until stopContainer releases it.
        StartedBroker started = portAllocator.allocateAndStart(
                config.services().msk().kafkaHostPortBase(),
                config.services().msk().kafkaHostPortMax(),
                port -> new StartedBroker(port, lifecycleManager.createAndStart(
                        brokerSpec(cluster, image, containerName, inContainer, port))));
        int kafkaHostPort = started.hostPort();
        ContainerInfo info = started.info();
        String hostListenerAddr = hostListenerHostname() + ":" + kafkaHostPort;
        cluster.setContainerId(info.containerId());

        if (inContainer) {
            hostListenerPorts.put(clusterIdentityKey(cluster), kafkaHostPort);
            // GetBootstrapBrokers reports the internal listener by the name the broker advertises
            // for it, a hostname as on AWS: a client that bootstrapped from the container IP would
            // be handed that name by the first Metadata response anyway. When the host listener
            // was asked for explicitly, both listeners are listed: a client connects through
            // whichever entry it can reach, and the broker then advertises that listener's
            // address. The container name fails fast on the host, where it does not resolve,
            // while an unroutable IP would wait for a connect timeout. It goes first for callers
            // that read only the first entry.
            String internalListenerAddr = containerName + ":" + KAFKA_PORT;
            cluster.setBootstrapBrokers(explicitBootstrapHostname().isPresent()
                    ? internalListenerAddr + "," + hostListenerAddr
                    : internalListenerAddr);
            LOG.infov("Redpanda host listener for MSK cluster {0} published at {1}",
                    cluster.getClusterName(), hostListenerAddr);
        } else {
            EndpointInfo hostListener = info.getEndpoint(KAFKA_HOST_LISTENER_PORT);
            cluster.setBootstrapBrokers(hostListener.host() + ":" + hostListener.port());
        }
        LOG.infov("Redpanda container {0} started. Bootstrap: {1}", info.containerId(), cluster.getBootstrapBrokers());

        // Attach log streaming (new feature)
        String shortId = info.containerId().length() >= 8
                ? info.containerId().substring(0, 8)
                : info.containerId();
        String logGroup = "/aws/msk/cluster/" + cluster.getClusterName();
        String logStream = logStreamer.generateLogStreamName(shortId);
        String region = regionResolver.regionOf(cluster.getClusterArn());

        String account = AwsArnUtils.accountOrDefault(cluster.getClusterArn(), regionResolver.getDefaultAccountId());
        Closeable logHandle = logStreamer.attachPolledForAccount(
                account, info.containerId(), logGroup, logStream, region, "msk:" + cluster.getClusterName());
        if (logHandle != null) {
            logStreams.put(clusterIdentityKey(cluster), logHandle);
        }
    }

    /**
     * Builds the broker's container spec for one candidate host port. The port is part of the
     * Redpanda startup args, so the spec is rebuilt for each port {@link PortAllocator#allocateAndStart}
     * tries.
     */
    private ContainerSpec brokerSpec(MskCluster cluster, String image, String containerName,
                                     boolean inContainer, int kafkaHostPort) {
        // A natively running Floci dials the host listener where the port is published, so it
        // advertises that address and not a configured bootstrap hostname.
        String hostListenerAddr = (inContainer ? hostListenerHostname() : publishedHostname()) + ":" + kafkaHostPort;

        // Build command
        List<String> cmd = new ArrayList<>(List.of(
                "redpanda", "start", "--overprovisioned", "--smp", "1",
                "--memory", "512M", "--reserve-memory", "0M",
                "--kafka-addr",
                "internal://0.0.0.0:" + KAFKA_PORT + ",host://0.0.0.0:" + KAFKA_HOST_LISTENER_PORT,
                "--advertise-kafka-addr",
                "internal://" + containerName + ":" + KAFKA_PORT + ",host://" + hostListenerAddr));

        // Build container spec. The internal listener stays on the Docker network and only the
        // host listener is published. The broker resolves the name it advertises itself, which
        // the default bridge's DNS does not, so a client in its container (rpk) follows the
        // metadata it answers.
        ContainerBuilder.Builder specBuilder = containerBuilder.newContainer(image)
                .withName(containerName)
                .withExtraHost(containerName, "127.0.0.1")
                .withDockerNetwork(config.docker().network())
                .withLogRotation()
                .withPushedLogs()
                .withLabels(ContainerStorageHelper.resourceIdentityLabels(
                        "msk", cluster.getClusterName(),
                        AwsArnUtils.accountOrDefault(cluster.getClusterArn(), regionResolver.getAccountId()),
                        regionResolver.regionOf(cluster.getClusterArn())));

        specBuilder.withExposedPort(KAFKA_PORT).withPortBinding(KAFKA_HOST_LISTENER_PORT, kafkaHostPort);
        if (!inContainer) {
            specBuilder.withDynamicPort(ADMIN_PORT);
        } else {
            specBuilder.withExposedPort(ADMIN_PORT);
        }

        // Handle persistence mounting
        if (ContainerStorageHelper.isNamedVolumeMode(config)) {
            ContainerStorageHelper.applyNamedVolume(specBuilder, lifecycleManager,
                    resolveVolumeName(cluster), "/var/lib/redpanda/data");
        } else {
            // Legacy host-path mode: host-persistent-path is an absolute path
            String hostDataPath = legacyCompatibleHostPath(cluster).toAbsolutePath().toString();
            ContainerStorageHelper.ensureHostDir(containerDetector, hostDataPath);
            specBuilder.withBind(hostDataPath, "/var/lib/redpanda/data");
        }

        specBuilder.withCmd(cmd);
        return specBuilder.build();
    }

    public boolean isReady(MskCluster cluster) {
        if (cluster.getBootstrapBrokers() == null) {
            return false;
        }

        try {
            String adminUrl = adminBaseUrl(cluster) + ADMIN_READY_PATH;
            HttpURLConnection conn = (HttpURLConnection) URI.create(adminUrl).toURL().openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(1000);
            conn.setReadTimeout(1000);
            return conn.getResponseCode() == 200;
        } catch (Exception e) {
            return false;
        }
    }

    /** Whether the cluster's broker was started and is gone or stopped; false when Docker does not answer. */
    public boolean hasBrokerExited(MskCluster cluster) {
        return cluster.getContainerId() != null
                && lifecycleManager.probeContainer(cluster.getContainerId()) == ContainerLiveness.NOT_RUNNING;
    }

    /**
     * Starts the cluster's node exporter in its broker's network namespace, where it answers on
     * {@value MskBrokerAddresses#NODE_EXPORTER_PORT} at the broker's address, as MSK's open monitoring serves it on
     * each broker; the ID of its container.
     */
    public String startNodeExporter(MskCluster cluster) {
        String name = containerName(cluster) + NODE_EXPORTER_SUFFIX;
        ContainerStorageHelper.removeStaleContainer(config, lifecycleManager, name);
        Map<String, String> labels = new HashMap<>(ContainerStorageHelper.resourceIdentityLabels("msk",
                cluster.getClusterName(),
                AwsArnUtils.accountOrDefault(cluster.getClusterArn(), regionResolver.getAccountId()),
                regionResolver.regionOf(cluster.getClusterArn())));
        labels.put(ContainerStorageHelper.COMPONENT_LABEL, NODE_EXPORTER_COMPONENT);
        ContainerSpec spec = containerBuilder.newContainer(config.services().msk().nodeExporterImage())
                .withName(name)
                .withLabels(labels)
                .withNetworkMode("container:" + cluster.getContainerId())
                .withCmd(List.of("--web.listen-address=:" + MskBrokerAddresses.NODE_EXPORTER_PORT))
                .withLogRotation()
                .build();
        String containerId = lifecycleManager.createAndStart(spec).containerId();
        LOG.infov("Node exporter {0} of MSK cluster {1} started on port {2}", containerId, cluster.getClusterName(),
                String.valueOf(MskBrokerAddresses.NODE_EXPORTER_PORT));
        return containerId;
    }

    public void stopContainer(MskCluster cluster) {
        if (cluster.getNodeExporterContainerId() != null) {
            // It lives in the broker's network namespace, so it goes first.
            lifecycleManager.stopAndRemove(cluster.getNodeExporterContainerId(), null);
            cluster.setNodeExporterContainerId(null);
        }
        // A broker started again lists anew, and is warned of anew if it cannot.
        failedListings.removeIf(listing -> listing.startsWith(cluster.getClusterArn() + " "));
        if (cluster.getContainerId() == null) {
            return;
        }

        // Close log stream
        Closeable logHandle = logStreams.remove(clusterIdentityKey(cluster));

        lifecycleManager.stopAndRemove(cluster.getContainerId(), logHandle);
        LOG.infov("Redpanda container {0} stopped and removed", cluster.getContainerId());

        releaseKafkaHostPort(cluster);
    }

    /**
     * The broker's admin base URL, resolved from the persisted container id the same way
     * container start resolves endpoints: the bound host port in native mode, the container's
     * reachable address in container mode. Nothing is kept in memory, so it still works for a
     * cluster left in CREATING by a Floci process that was killed and restarted, and an IP is
     * used rather than the container name, which Docker's default bridge network does not resolve.
     *
     * <p>The network startContainer put the broker on is preferred, as it was when createAndStart
     * resolved the Kafka endpoint: in container mode the broker publishes the host listener, so
     * it is on the default bridge as well, and the bridge address is not one Floci can reach.
     */
    String adminBaseUrl(MskCluster cluster) {
        String network = containerBuilder.resolveDockerNetwork(config.docker().network()).orElse(null);
        EndpointInfo admin = lifecycleManager.resolveEndpoint(cluster.getContainerId(), ADMIN_PORT, network);
        return "http://" + admin.host() + ":" + admin.port();
    }

    /**
     * How a sibling container reaches the cluster's broker: its internal listener, by the name the broker advertises
     * for it, and the broker's address on Floci's Docker network, which a container on a network that resolves no
     * container names, as Docker's default bridge, maps that name to. Empty while no broker runs: none was started,
     * its container is gone, or it is stopped and so has no address. Throws when Docker does not answer.
     */
    public Optional<SiblingBroker> siblingBroker(MskCluster cluster) {
        if (cluster.getContainerId() == null) {
            return Optional.empty();
        }
        String network = containerBuilder.resolveDockerNetwork(config.docker().network()).orElse(null);
        String address;
        try {
            address = lifecycleManager.resolveContainerNetworkIp(cluster.getContainerId(), network);
        } catch (NotFoundException expected) {
            // Its container was removed, as by a Docker reset: no broker runs until the cluster starts one again.
            return Optional.empty();
        }
        if (address == null || address.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(new SiblingBroker(containerName(cluster), KAFKA_PORT, address));
    }

    /**
     * The names of the cluster's topics, its internal ones too, as the broker's rpk lists them
     * ({@code rpk topic list --internal --format json}): those a client's metadata request is told of. Empty while no
     * broker runs or it cannot answer, as while it starts.
     */
    public Optional<List<String>> listTopics(MskCluster cluster) {
        return rpkNames(cluster, "name", "rpk", "topic", "list", "--internal", "--format", "json");
    }

    /**
     * The IDs of the cluster's groups, as the broker's rpk lists them ({@code rpk group list --format json}, which rpk
     * takes from Redpanda v26.2.1). Empty while no broker runs or it cannot answer, as while it starts.
     */
    public Optional<List<String>> listGroups(MskCluster cluster) {
        return rpkNames(cluster, "group", "rpk", "group", "list", "--format", "json");
    }

    /**
     * The {@code field} of each entry the broker's rpk lists as JSON with {@code cmd}; empty when it cannot. A broker
     * that runs and fails to list is warned of once, with what rpk said, until it lists again: what reads the listing
     * decides nothing anew meanwhile, and an image whose rpk takes no {@code --format} would never list.
     */
    private Optional<List<String>> rpkNames(MskCluster cluster, String field, String... cmd) {
        if (cluster.getContainerId() == null) {
            return Optional.empty();
        }
        ContainerExec.Result result;
        try {
            result = ContainerExec.run(lifecycleManager.getDockerClient(), cluster.getContainerId(), cmd,
                    RPK_TIMEOUT_SECONDS);
        } catch (NotFoundException expected) {
            // Its container was removed, as by a Docker reset: no broker answers until the cluster starts one again.
            return Optional.empty();
        }
        String listing = cluster.getClusterArn() + " " + String.join(" ", cmd);
        Optional<List<String>> names = result.timedOut() || result.exitCode() != 0 ? Optional.empty()
                : names(objectMapper, result.stdout(), field);
        if (names.isPresent()) {
            failedListings.remove(listing);
        } else if (failedListings.add(listing)) {
            LOG.warnv("The broker of MSK cluster {0} did not list with {1}{2}: {3}", cluster.getClusterName(),
                    String.join(" ", cmd), result.timedOut() ? " in time" : "", result.summary());
        } else {
            LOG.debugv("The broker of MSK cluster {0} still does not list with {1}", cluster.getClusterName(),
                    String.join(" ", cmd));
        }
        return names;
    }

    /**
     * The {@code field} of each entry of {@code listed}, the JSON list rpk prints with {@code --format json}
     * ({@code [{"name":"orders","partitions":3,"replicas":1}]}); empty when it is no JSON list or an entry has no
     * {@code field} text, as a listing missing an entry would leave what it names undecided.
     */
    static Optional<List<String>> names(ObjectMapper objectMapper, String listed, String field) {
        JsonNode entries;
        try {
            entries = objectMapper.readTree(listed);
        } catch (JacksonException expected) {
            // rpk printed an error, not the list: the caller logs it and reads nothing until the broker answers.
            return Optional.empty();
        }
        if (entries == null || !entries.isArray()) {
            return Optional.empty();
        }
        List<String> names = new ArrayList<>();
        for (JsonNode entry : entries) {
            if (!entry.path(field).isString()) {
                return Optional.empty();
            }
            names.add(entry.path(field).stringValue(null));
        }
        return Optional.of(List.copyOf(names));
    }

    /** A broker's internal listener, {@code name:port}, and the address the name stands for on Floci's network. */
    public record SiblingBroker(String name, int port, String address) {

        public String bootstrap() {
            return name + ":" + port;
        }
    }

    private String containerName(MskCluster cluster) {
        return ContainerStorageHelper.resourceName(config, "msk", cluster.getVolumeId(), cluster.getClusterName());
    }

    private void releaseKafkaHostPort(MskCluster cluster) {
        if (containerDetector.isRunningInContainer()) {
            Integer hostPort = hostListenerPorts.remove(clusterIdentityKey(cluster));
            if (hostPort != null) {
                portAllocator.release(hostPort);
            }
            return;
        }
        String bootstrap = cluster.getBootstrapBrokers();
        if (bootstrap == null) {
            return;
        }
        int separatorIndex = bootstrap.lastIndexOf(':');
        if (separatorIndex < 0) {
            return;
        }
        try {
            portAllocator.release(Integer.parseInt(bootstrap.substring(separatorIndex + 1)));
        } catch (NumberFormatException e) {
            // bootstrap string not in host:port form - nothing to release
        }
    }

    public void removeClusterStorage(MskCluster cluster) {
        ContainerStorageHelper.removeNamedVolume(config, lifecycleManager, resolveVolumeName(cluster));
    }

    /**
     * The hostname the host listener advertises: the configured bootstrap hostname, else
     * {@link #publishedHostname()}.
     */
    private String hostListenerHostname() {
        return explicitBootstrapHostname().orElseGet(this::publishedHostname);
    }

    /**
     * Where the published Kafka port answers on the Docker host: {@code localhost}, or the one address Floci
     * publishes container ports on when that is all it binds. A client is sent to the advertised address after
     * bootstrapping, so it has to be one the port answers on.
     */
    private String publishedHostname() {
        return PublishedPortAddress.specificHost(lifecycleManager.defaultPublishedHostIp()).orElse("localhost");
    }

    /** The configured bootstrap hostname, treating a blank value as unset. */
    private Optional<String> explicitBootstrapHostname() {
        return config.services().msk().bootstrapHostname().filter(h -> !h.isBlank());
    }

    private String clusterIdentityKey(MskCluster cluster) {
        return cluster.getClusterArn() != null ? cluster.getClusterArn() : cluster.getClusterName();
    }

    private String clusterStorageId(MskCluster cluster) {
        String account = AwsArnUtils.accountOrDefault(cluster.getClusterArn(), regionResolver.getDefaultAccountId());
        String region = regionResolver.regionOf(cluster.getClusterArn());
        return ContainerStorageHelper.dockerName(config,
                "msk-" + account + "-" + region + "-" + cluster.getClusterName());
    }

    private Path legacyCompatibleHostPath(MskCluster cluster) {
        Path scopedPath = ContainerStorageHelper.hostResourcePath(config, "msk", clusterStorageId(cluster));
        Path legacyPath = ContainerStorageHelper.hostResourcePath(config, "msk", cluster.getClusterName());
        return cluster.getResourceRegion() == null && Files.exists(legacyPath)
                ? legacyPath
                : scopedPath;
    }

    /**
     * The cluster's Docker volume name, backfilled once for records written before the field existed:
     * those predate the {@code floci-aws-} migration, so their data is in the legacy-named volume
     * and must keep resolving there. Never use the live helper here, which would strand that data
     * under a freshly created volume.
     */
    private String resolveVolumeName(MskCluster cluster) {
        if (cluster.getDockerVolumeName() == null || cluster.getDockerVolumeName().isBlank()) {
            cluster.setDockerVolumeName(ContainerStorageHelper.legacyResourceName(
                    config, "msk", cluster.getVolumeId(), cluster.getClusterName()));
        }
        return cluster.getDockerVolumeName();
    }

    public void createUser(MskCluster cluster, String username, String password) {
        byte[] payload;
        try {
            // Amazon MSK supports only SCRAM-SHA-512 for SCRAM authentication
            payload = objectMapper.writeValueAsBytes(Map.of(
                "username", username, "password", password, "algorithm", "SCRAM-SHA-512"));
        } catch (JacksonException e) {
            throw new AwsException("InternalServerErrorException", "Failed to serialize SCRAM credentials.", 500);
        }
        String encodedUsername = URLEncoder.encode(username, StandardCharsets.UTF_8).replace("+", "%20");
        AdminResponse response = listUsers(cluster).contains(username)
            ? sendAdminRequest(cluster, ADMIN_SCRAM_USER_PATH_TEMPLATE.formatted(encodedUsername), "PUT", payload)
            : sendAdminRequest(cluster, ADMIN_SCRAM_USERS_PATH, "POST", payload);
        
        int status = response.status();
        if (status < 200 || status >= 300) {
            throw new AwsException("InternalServerErrorException",
                "Kafka user creation failed with HTTP status " + status + ".", 500);
        }
    }

    public void deleteUser(MskCluster cluster, String username) {
        String encodedUsername = URLEncoder.encode(username, StandardCharsets.UTF_8).replace("+", "%20");
        AdminResponse response = sendAdminRequest(cluster, ADMIN_SCRAM_USER_PATH_TEMPLATE.formatted(encodedUsername), "DELETE", null);
        int status = response.status();
        if (status != 404 && (status < 200 || status >= 300)) {
            throw new AwsException("InternalServerErrorException",
                "Kafka user deletion failed with HTTP status " + status + ".", 500);
        }
    }

    public Set<String> listUsers(MskCluster cluster) {
        AdminResponse response = sendAdminRequest(cluster, ADMIN_SCRAM_USERS_PATH, "GET", null);
        if (response.status() != 200) {
            throw new AwsException("InternalServerErrorException", "Unable to list Kafka SCRAM users.", 500);
        }
        JsonNode users;
        try {
            users = objectMapper.readTree(response.body());
        } catch (JacksonException e) {
            throw new AwsException("InternalServerErrorException", "Invalid Kafka user list response.", 500);
        }
        if (users == null || !users.isArray()) {
            throw new AwsException("InternalServerErrorException", "Invalid Kafka user list response.", 500);
        }
        Set<String> result = new LinkedHashSet<>();
        for (JsonNode user : users) {
            if (user.isString()) {
                result.add(user.stringValue(null));
            }
        }
        return result;
    }

    private record AdminResponse(int status, byte[] body) {
    }

    AdminResponse sendAdminRequest(MskCluster cluster, String path, String method, byte[] payload) {
        if (cluster.getContainerId() == null || cluster.getBootstrapBrokers() == null) {
            throw new AwsException("ServiceUnavailableException", "Cluster has no backing Kafka broker.", 503);
        }
        String adminUrl;
        try {
            adminUrl = adminBaseUrl(cluster);
        } catch (RuntimeException e) {
            LOG.warnv("Failed to resolve the admin endpoint of container {0} for MSK cluster {1}: {2}",
                    cluster.getContainerId(), cluster.getClusterName(), e.getMessage());
            throw new AwsException("ServiceUnavailableException", "Cluster has no backing Kafka broker.", 503);
        }
        String url = path.startsWith("/") ? adminUrl + path : adminUrl + "/" + path;
        try {
            HttpURLConnection connection = (HttpURLConnection) URI.create(url).toURL().openConnection();
            try {
                connection.setRequestMethod(method);
                connection.setConnectTimeout(5000);
                connection.setReadTimeout(5000);
                if (payload != null) {
                    connection.setRequestProperty("Content-Type", "application/json");
                    connection.setDoOutput(true);
                    connection.setFixedLengthStreamingMode(payload.length);
                    try (OutputStream output = connection.getOutputStream()) {
                        output.write(payload);
                    }
                }
                int status = connection.getResponseCode();
                byte[] body = new byte[0];
                InputStream responseStream = status >= 400 ? connection.getErrorStream() : connection.getInputStream();
                if (responseStream != null) {
                    try (InputStream input = responseStream) {
                        body = input.readAllBytes();
                    }
                }
                return new AdminResponse(status, body);
            } finally {
                connection.disconnect();
            }
        } catch (IOException e) {
            // Do not include the broker response or exception text: either can contain credentials.
            throw new AwsException("ServiceUnavailableException", "Unable to contact the Kafka management API.", 503);
        }
    }
}
