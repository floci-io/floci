package io.floci.aws.services.opensearch;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerFiles;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.PortAllocator;
import io.floci.aws.services.opensearch.model.Domain;
import io.floci.aws.services.opensearch.model.VolumeOwnership;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.RetryingTarCopier;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.File;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.function.Consumer;

/**
 * Manages the Docker lifecycle of OpenSearch containers for real-mode domains.
 * Not used when {@code floci.services.opensearch.mock=true}.
 */
@ApplicationScoped
public class OpenSearchDomainManager {

    private static final Logger LOG = Logger.getLogger(OpenSearchDomainManager.class);
    private static final int OPENSEARCH_PORT = 9200;
    private static final String CONTAINER_DATA_PATH = "/usr/share/opensearch/data";

    /**
     * The disk usage above which an engine refuses new indexes and writes. A domain's data lies on the disk of the
     * machine that runs Docker, whose usage says nothing about the room in the domain's own volume, so no usage of it
     * counts as too much.
     *
     * <p>{@code cluster.routing.allocation.disk.threshold_enabled=false} is no substitute: it stops the engine's disk
     * monitor, which in OpenSearch, and in Elasticsearch since 7.4, also lifts the write block an index got before, so
     * that index would stay read-only. Elasticsearch 7.1 never lifts that block itself, with either setting: it stays
     * until {@code index.blocks.read_only_allow_delete} is cleared on the index.
     */
    private static final List<String> DISK_WATERMARKS = List.of(
            "cluster.routing.allocation.disk.watermark.low",
            "cluster.routing.allocation.disk.watermark.high",
            "cluster.routing.allocation.disk.watermark.flood_stage");

    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final ContainerDetector containerDetector;
    private final PortAllocator portAllocator;
    private final OpenSearchSecurityFronts securityFronts;
    private final OpenSearchPackageStore packages;
    private final EmulatorConfig config;
    private volatile boolean dockerUnavailableLogged;
    private boolean shuttingDown;

    /** A container start that shutdown overtook: shutdown has removed the domains' containers, and this one too. */
    public static final class ShuttingDownException extends IllegalStateException {
        public ShuttingDownException(String domainName) {
            super("Floci is shutting down; OpenSearch domain " + domainName + " was not started");
        }
    }

    @Inject
    public OpenSearchDomainManager(ContainerBuilder containerBuilder,
                                   ContainerLifecycleManager lifecycleManager,
                                   ContainerDetector containerDetector,
                                   PortAllocator portAllocator,
                                   OpenSearchSecurityFronts securityFronts,
                                   OpenSearchPackageStore packages,
                                   EmulatorConfig config) {
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.containerDetector = containerDetector;
        this.portAllocator = portAllocator;
        this.securityFronts = securityFronts;
        this.packages = packages;
        this.config = config;
    }

    /**
     * Attempts {@link #startDomain} and reports the backend as unavailable instead of propagating
     * the failure, when the cause is that no Docker daemon is reachable from Floci: Floci running
     * inside Docker without a mounted socket, or a stopped daemon on the host. A failure raised
     * while the daemon <em>is</em> reachable is a genuine container problem and still propagates,
     * so nothing changes for a Floci that can start OpenSearch containers.
     *
     * @return {@code true} when the container started, {@code false} when no Docker daemon is
     *         reachable
     */
    public boolean tryStartDomain(Domain domain) {
        return tryStart(domain, false);
    }

    /**
     * {@link #tryStartDomain} for a domain started before, which the startup restore brings back: it keeps the storage
     * its record names, whatever {@code floci.services.opensearch.data-volume} says now, so it opens its own data. A
     * domain whose record names a bind-mounted directory without keeping its path, from before the path was kept, is
     * not started while that setting is gone, rather than started on other, empty storage.
     */
    public boolean tryRestartDomain(Domain domain) {
        if (domain.getVolumeOwnership() == VolumeOwnership.OPERATOR_BIND && !hasText(domain.getDataDirectory())
                && config.services().opensearch().dataVolume().filter(OpenSearchDomainManager::hasText).isEmpty()) {
            throw new IllegalStateException("OpenSearch domain " + domain.getDomainName() + " keeps its data in the "
                    + "directory floci.services.opensearch.data-volume named, which is no longer set; set it again "
                    + "to start the domain on its data");
        }
        return tryStart(domain, true);
    }

    private boolean tryStart(Domain domain, boolean restart) {
        try {
            startDomain(domain, restart);
            dockerUnavailableLogged = false;
            return true;
        } catch (ShuttingDownException e) {
            throw e;
        } catch (RuntimeException e) {
            if (isDockerReachable()) {
                throw e;
            }
            if (!dockerUnavailableLogged) {
                dockerUnavailableLogged = true;
                LOG.warnv("No Docker daemon is reachable from Floci ({0}). OpenSearch metadata "
                        + "operations keep working and domains still report Processing=false, but "
                        + "they have no backing search container until a daemon becomes reachable.",
                        e.getMessage());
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

    public void startDomain(Domain domain) {
        startDomain(domain, false);
    }

    private void startDomain(Domain domain, boolean restart) {
        if (isShuttingDown()) {
            throw new ShuttingDownException(domain.getDomainName());
        }
        String image = resolveImage(domain.getEngineVersion());
        AwsArnUtils.Arn arn = AwsArnUtils.parse(domain.getArn());
        String containerName = containerName(domain);

        LOG.infov("Starting OpenSearch container for domain: {0} (version={1}, image={2})",
                domain.getDomainName(), domain.getEngineVersion(), image);

        // Older container names omit account and Region, so only the persisted ID proves ownership.
        if (domain.getContainerId() != null && !domain.getContainerId().isBlank()) {
            lifecycleManager.removeIfExists(domain.getContainerId());
        }
        ContainerStorageHelper.removeStaleContainer(config, lifecycleManager, containerName);

        // A restart of an existing domain has just removed the old container, so its
        // reservation is stale; hand the port back before allocating a fresh one.
        if (domain.getHostPort() != null) {
            portAllocator.release(domain.getHostPort());
            domain.setHostPort(null);
        }

        ContainerBuilder.Builder specBuilder = containerBuilder.newContainer(image)
                .withName(containerName)
                .withDockerNetwork(config.docker().network())
                .withLogRotation()
                // The OpenSearch image's entrypoint is a bash script that runs the server as its
                // child rather than exec'ing it. As PID 1 that script ignores SIGTERM, so every
                // DeleteDomain, and every shutdown for each domain, waited out the whole stop timeout.
                .withInit()
                .withLabels(ContainerStorageHelper.resourceIdentityLabels(
                        "opensearch", domain.getDomainName(), arn.accountId(), arn.region()));

        // Container-name DNS only resolves on a user-defined Docker network, and
        // nothing guarantees the spawned OpenSearch container and floci itself land
        // on one together (see withDockerNetwork's own fallback chain) — a default
        // `docker run` leaves both on the anonymous bridge, which routes IPs
        // between containers but does no by-name resolution. The other
        // container-backed services (Neptune, MemoryDB, RDS) already address their
        // backends via the container's resolved IP (EndpointInfo) rather than its
        // Docker name; this container follows the same pattern below.
        //
        // Unlike those services, OpenSearch has no floci-internal proxy fronting the
        // backend, but for the SigV4 front of a domain with fine-grained access
        // control, so the Docker host-port binding is the ONLY way a client outside
        // the Docker network (e.g. on the host, with floci itself containerized)
        // can reach the domain. Publish it in both topologies: dropping it for the
        // in-container case cut off host clients entirely (#2746 follow-up).
        int hostPort = portAllocator.allocate(
                config.services().opensearch().proxyBasePort(),
                config.services().opensearch().proxyMaxPort());
        specBuilder.withPortBinding(OPENSEARCH_PORT, hostPort);

        boolean securityPlugin = OpenSearchSecurityPlugin.appliesTo(domain);
        ContainerInfo info;
        try {
            applyNodeSettings(specBuilder, image, securityPlugin);
            applyEngineEnv(specBuilder, domain.getEngineVersion(), image, securityPlugin);

            Optional<String> configuredDataVolume = config.services().opensearch().dataVolume()
                    .filter(dataVolume -> !dataVolume.isBlank());
            if (restart && applySavedOperatorStorage(specBuilder, domain, image)) {
                // Started again on the operator storage its record names, where its data is.
            } else if (configuredDataVolume.isPresent() && !(restart && isFlociManaged(domain))) {
                applyConfiguredDataVolume(specBuilder, domain, configuredDataVolume.get(), image);
            } else if (ContainerStorageHelper.isNamedVolumeMode(config)) {
                domain.setVolumeOwnership(VolumeOwnership.FLOCI_MANAGED);
                ContainerStorageHelper.applyNamedVolume(specBuilder, lifecycleManager,
                        resolveVolumeName(domain), containerDataPath(image));
            } else {
                // Legacy host-path mode: host-persistent-path is an absolute path
                Path dataPath = legacyCompatibleHostDataPath(domain);
                ContainerStorageHelper.ensureHostDir(containerDetector, dataPath.toString());
                String dataPathStr = dataPath.toAbsolutePath().normalize().toString();
                String persistentPathStr = Path.of(config.storage().persistentPath()).toAbsolutePath().normalize().toString();
                String hostDataPath = dataPathStr.replace(persistentPathStr, config.storage().hostPersistentPath());
                if (isElasticsearch(image)) {
                    // Its node exits on a directory its user can't write, such as one Docker or a root Floci made.
                    lifecycleManager.ensureBindDirectory(hostDataPath, image, containerDataPath(image));
                }
                specBuilder.withBind(hostDataPath, containerDataPath(image));
            }

            ContainerSpec spec = specBuilder.build();

            Map<String, byte[]> dictionaries =
                    packages.dictionaries(arn.accountId(), arn.region(), domain.getDomainName());
            Consumer<String> placeFiles = containerId -> {
                if (securityPlugin) {
                    placeSecurityConfig(containerId, domain);
                }
                dictionaries.forEach((id, content) -> placeDictionary(containerId, image, id, content));
            };
            info = securityPlugin || !dictionaries.isEmpty()
                    ? lifecycleManager.createAndStart(spec, placeFiles)
                    : lifecycleManager.createAndStart(spec);
        } catch (RuntimeException e) {
            portAllocator.release(hostPort);
            throw e;
        }
        // Under the lock markShuttingDown takes: a shutdown already under way has stopped the domains' containers by
        // the IDs their records name, so a container it overtook removes itself; otherwise the record names it before
        // shutdown reads it.
        synchronized (this) {
            if (shuttingDown) {
                lifecycleManager.stopAndRemove(info.containerId(), null);
                portAllocator.release(hostPort);
                throw new ShuttingDownException(domain.getDomainName());
            }
            domain.setContainerId(info.containerId());
            domain.setHostPort(hostPort);
            domain.setSecurityPluginEnabled(securityPlugin);
        }

        EndpointInfo endpoint = info.getEndpoint(OPENSEARCH_PORT);
        domain.setEndpoint("http://" + endpoint.host() + ":" + endpoint.port());
        if (securityPlugin && OpenSearchSecurityPlugin.hasFront(domain)) {
            try {
                startSecurityFront(domain);
            } catch (RuntimeException e) {
                // A domain its endpoint can't reach is no domain: its container goes, as for a start that failed.
                stopDomain(domain);
                throw e;
            }
        }

        LOG.infov("OpenSearch container {0} started for domain {1} at {2} (host port {3})",
                info.containerId(), domain.getDomainName(), endpoint, String.valueOf(hostPort));
    }

    /**
     * Starts the domain's SigV4 front, which its endpoint then names. A shutdown that overtook it, having stopped the
     * domain's front before it listened, finds it stopped again here.
     */
    private void startSecurityFront(Domain domain) {
        securityFronts.start(domain);
        if (isShuttingDown()) {
            securityFronts.stop(domain);
            throw new ShuttingDownException(domain.getDomainName());
        }
    }

    /**
     * The endpoint a client reaches the domain at, as {@code host:port} or a URL: for a domain with a SigV4 front, the
     * front's, and none until the front has a port, so it never names the node behind the front; otherwise the one
     * its record names.
     */
    public String clientEndpoint(Domain domain) {
        if (Boolean.TRUE.equals(domain.getSecurityPluginEnabled()) && OpenSearchSecurityPlugin.hasFront(domain)) {
            return securityFronts.endpoint(domain).orElse(null);
        }
        return domain.getEndpoint();
    }

    /**
     * Keeps the container a domain ran on before Floci restarted: one kept running across the shutdown
     * ({@code floci.services.opensearch.keep-running-on-shutdown}), or one that outlived a Floci that was killed. It is
     * started again if it stopped, its endpoint is read afresh, and its host port is reserved again so no other domain
     * is handed it. Only the container ID the record names proves the container is this domain's. False when there is
     * no such container to keep, or shutdown is under way.
     */
    public boolean adoptRunningDomain(Domain domain) {
        String containerId = domain.getContainerId();
        if (containerId == null || containerId.isBlank() || isShuttingDown()) {
            return false;
        }
        ContainerInfo info;
        try {
            info = lifecycleManager.adopt(containerId, List.of(OPENSEARCH_PORT),
                    containerBuilder.resolveDockerNetwork(config.docker().network()));
        } catch (RuntimeException e) {
            LOG.debugv("OpenSearch domain {0} has no container {1} to keep: {2}", domain.getDomainName(),
                    containerId, e.getMessage());
            return false;
        }
        OptionalInt hostPort = info.publishedHostPort(OPENSEARCH_PORT);
        if (hostPort.isEmpty()) {
            LOG.debugv("Container {0} of OpenSearch domain {1} publishes no port; not keeping it", containerId,
                    domain.getDomainName());
            return false;
        }
        EndpointInfo endpoint = info.getEndpoint(OPENSEARCH_PORT);
        synchronized (this) {
            if (shuttingDown) {
                // The record still names the container, so shutdown removes it, or keeps it running.
                return false;
            }
            portAllocator.markReserved(hostPort.getAsInt());
            domain.setHostPort(hostPort.getAsInt());
            domain.setEndpoint("http://" + endpoint.host() + ":" + endpoint.port());
        }
        if (Boolean.TRUE.equals(domain.getSecurityPluginEnabled()) && OpenSearchSecurityPlugin.hasFront(domain)) {
            try {
                startSecurityFront(domain);
            } catch (ShuttingDownException e) {
                return false;
            } catch (RuntimeException e) {
                // Not kept: the restart that follows starts the domain afresh, on a container of its own.
                LOG.warnv("Not keeping the running container {0} of OpenSearch domain {1}: {2}", containerId,
                        domain.getDomainName(), e.getMessage());
                return false;
            }
        }
        LOG.infov("Kept the running container {0} of OpenSearch domain {1} at {2}", containerId,
                domain.getDomainName(), domain.getEndpoint());
        return true;
    }

    /**
     * Removes a deleted domain's container, by the ID its record names and under its name in either form, and
     * releases its host port: for a delete the startup restore finishes. Each removal is confirmed with Docker, so
     * this throws while Docker keeps the container, and the record still names it.
     */
    public void removeDomainContainers(Domain domain) {
        securityFronts.stop(domain);
        if (domain.getContainerId() != null && !domain.getContainerId().isBlank()) {
            lifecycleManager.removeIfExistsStrict(domain.getContainerId());
        }
        String containerName = containerName(domain);
        lifecycleManager.removeIfExistsStrict(containerName);
        String legacyName = ContainerStorageHelper.legacyDockerName(config, containerName);
        if (!legacyName.equals(containerName)) {
            lifecycleManager.removeIfExistsStrict(legacyName);
        }
        domain.setContainerId(null);
        if (domain.getHostPort() != null) {
            portAllocator.release(domain.getHostPort());
            domain.setHostPort(null);
        }
    }

    /** Stops every domain's SigV4 front: Floci is shutting down, whether its containers keep running or not. */
    public void stopSecurityFronts() {
        securityFronts.stopAll();
    }

    /** Stops any domain container from starting or being kept: shutdown is removing them. */
    public synchronized void markShuttingDown() {
        shuttingDown = true;
    }

    /** Whether shutdown is under way, after which no domain container starts. */
    public synchronized boolean isShuttingDown() {
        return shuttingDown;
    }

    /**
     * Mounts the operator storage a domain started again keeps, the volume or the directory its record names, and
     * leaves it the operator's, so deleting the domain never removes it. False for Floci-managed storage, which the
     * storage mode places as it did at creation, and for a directory a record from before the path was kept does not
     * name, which only the setting that named it can find again.
     */
    private boolean applySavedOperatorStorage(ContainerBuilder.Builder specBuilder, Domain domain, String image) {
        if (domain.getVolumeOwnership() == VolumeOwnership.OPERATOR_NAMED && hasText(domain.getDockerVolumeName())) {
            ContainerStorageHelper.applyOperatorNamedVolume(specBuilder, lifecycleManager, domain.getDockerVolumeName(),
                    containerDataPath(image));
            return true;
        }
        if (domain.getVolumeOwnership() == VolumeOwnership.OPERATOR_BIND && hasText(domain.getDataDirectory())) {
            lifecycleManager.ensureBindDirectory(domain.getDataDirectory(), image, containerDataPath(image));
            specBuilder.withBind(domain.getDataDirectory(), containerDataPath(image));
            return true;
        }
        return false;
    }

    /** Storage Floci chose and owns, which a record from before the ownership marker always names. */
    private static boolean isFlociManaged(Domain domain) {
        return domain.getVolumeOwnership() == null || domain.getVolumeOwnership() == VolumeOwnership.FLOCI_MANAGED;
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    public boolean isReady(Domain domain) {
        String endpoint = domain.getEndpoint();
        if (endpoint == null || endpoint.isBlank()) {
            return false;
        }
        // The Security plugin answers its own health check without credentials once it has read its security index,
        // which a single node does only once it is up; the cluster health it guards needs a mapped user.
        boolean securityPlugin = Boolean.TRUE.equals(domain.getSecurityPluginEnabled());
        String url = endpoint + (securityPlugin ? OpenSearchSecurityPlugin.HEALTH_PATH : "/_cluster/health");
        try {
            HttpURLConnection conn = (HttpURLConnection) URI.create(url).toURL().openConnection();
            conn.setConnectTimeout(2000);
            conn.setReadTimeout(2000);
            int code = conn.getResponseCode();
            if (code == 200) {
                String body = new String(conn.getInputStream().readAllBytes());
                boolean ready = securityPlugin
                        ? body.contains("\"UP\"")
                        : body.contains("\"green\"") || body.contains("\"yellow\"");
                if (ready) {
                    LOG.infov("OpenSearch domain {0} is ready (internal check)", domain.getDomainName());
                }
                return ready;
            }
            return false;
        } catch (Exception e) {
            // Silently ignore during polling
            return false;
        }
    }

    /** Where a node finds a dictionary, from its configuration directory: the path an analyzer's settings name. */
    static String dictionaryPath(String packageId) {
        return "analyzers/" + packageId;
    }

    /** Places a dictionary in the domain's container, or nothing for a domain without one. */
    public void placeDictionary(Domain domain, String packageId, byte[] content) {
        if (hasText(domain.getContainerId())) {
            placeDictionary(domain.getContainerId(), resolveImage(domain.getEngineVersion()), packageId, content);
        }
    }

    private void placeDictionary(String containerId, String image, String packageId, byte[] content) {
        RetryingTarCopier.copyBytes(lifecycleManager.getDockerClient(), containerId,
                isElasticsearch(image) ? "/usr/share/elasticsearch/config" : "/usr/share/opensearch/config",
                dictionaryPath(packageId), content, 0644);
    }

    /**
     * Has the domain's updateable search analyzers read their dictionaries again, as AWS does once a new version is
     * associated. Not for a node with the Security plugin, which takes no request without a user's credentials, nor
     * for Elasticsearch, whose image does not have the API.
     */
    public void refreshSearchAnalyzers(Domain domain) {
        if (!hasText(domain.getContainerId()) || !hasText(domain.getEndpoint())
                || Boolean.TRUE.equals(domain.getSecurityPluginEnabled())
                || isElasticsearch(resolveImage(domain.getEngineVersion()))) {
            return;
        }
        try {
            HttpURLConnection connection = (HttpURLConnection) URI.create(
                    domain.getEndpoint() + "/_plugins/_refresh_search_analyzers/*").toURL().openConnection();
            connection.setRequestMethod("POST");
            connection.setConnectTimeout(2000);
            connection.setReadTimeout(10_000);
            LOG.debugv("Refreshed the search analyzers of OpenSearch domain {0}: {1}", domain.getDomainName(),
                    connection.getResponseCode());
        } catch (IOException e) {
            LOG.warnv("Could not refresh the search analyzers of OpenSearch domain {0}: {1}", domain.getDomainName(),
                    e.getMessage());
        }
    }

    /** Places the Security plugin's configuration in a created container, for its first start to read. */
    private void placeSecurityConfig(String containerId, Domain domain) {
        DockerClient docker = lifecycleManager.getDockerClient();
        String directory = securityConfigDirectory(docker, containerId);
        // Readable by the image's opensearch user, which runs the node.
        OpenSearchSecurityPlugin.configFiles(domain).forEach((name, content) -> RetryingTarCopier.copyBytes(
                docker, containerId, directory, name, content, 0644));
    }

    /**
     * Where the container's image reads the plugin's configuration. The image itself tells, not the engine version or
     * the image's name: {@code default-image} runs one image, under any name, for every version.
     */
    private static String securityConfigDirectory(DockerClient docker, String containerId) {
        // None of the file is read: only whether it is there counts.
        return ContainerFiles.read(docker, containerId, OpenSearchSecurityPlugin.CONFIG_DIRECTORY_1X + "/config.yml", 0)
                .map(present -> OpenSearchSecurityPlugin.CONFIG_DIRECTORY_1X)
                .orElse(OpenSearchSecurityPlugin.CONFIG_DIRECTORY);
    }

    public void stopDomain(Domain domain) {
        securityFronts.stop(domain);
        if (domain.getContainerId() == null) {
            return;
        }
        lifecycleManager.stopAndRemove(domain.getContainerId(), null);
        // The container no longer holds the binding, so the reservation must go with
        // it. Repeated create/delete would otherwise exhaust the configured range.
        if (domain.getHostPort() != null) {
            portAllocator.release(domain.getHostPort());
            domain.setHostPort(null);
        }
        LOG.infov("Stopped OpenSearch container for domain {0}", domain.getDomainName());
    }

    private String containerName(Domain domain) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(domain.getArn());
        return ContainerStorageHelper.resourceName(config, "opensearch", null,
                arn.accountId() + "-" + arn.region() + "-" + domain.getDomainName());
    }

    /**
     * The domain's host data directory, scoped by the account and region its ARN carries, so two
     * domains sharing one name across regions or accounts never share a data directory: two
     * OpenSearch nodes on one directory corrupt each other's cluster state. A record persisted
     * before the region marker existed keeps the bare-name directory while that directory still
     * exists, since that is where its data lives; a record carrying the marker never falls back.
     */
    private Path legacyCompatibleHostDataPath(Domain domain) {
        Path legacyPath = ContainerStorageHelper.hostResourcePath(config, "opensearch", domain.getDomainName());
        if (domain.getRegion() == null && Files.exists(legacyPath)) {
            return legacyPath;
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(domain.getArn());
        return ContainerStorageHelper.hostResourcePath(config, "opensearch",
                ContainerStorageHelper.dockerName(config,
                        "opensearch-" + arn.accountId() + "-" + arn.region() + "-" + domain.getDomainName()));
    }

    /**
     * Removes the domain's Docker volume on delete, honouring the configured prune policy.
     * The decision rides on the {@link VolumeOwnership} marker persisted when the storage
     * was selected, not on names recomputed from the configuration held at delete time: a
     * recomputed name stops matching the persisted one as soon as the resource namespace
     * changes, and a name composed from {@code floci.services.opensearch.data-volume} can
     * be spelled exactly like one Floci derives. Records predating the marker also predate
     * configured data volumes, so their volumes are always Floci-managed.
     */
    public void removeDomainStorage(Domain domain) {
        VolumeOwnership ownership = domain.getVolumeOwnership();
        if (ownership == VolumeOwnership.OPERATOR_BIND) {
            LOG.infov("Retained the bind-mounted data directory of domain {0}. It was named by "
                    + "floci.services.opensearch.data-volume, which Floci never removes.",
                    domain.getDomainName());
            return;
        }
        String volumeName = resolveVolumeName(domain);
        if (ownership == VolumeOwnership.OPERATOR_NAMED) {
            LOG.infov("Retained Docker volume {0}. It was named by "
                    + "floci.services.opensearch.data-volume, which Floci never removes. "
                    + "Remove manually: docker volume rm {0}", volumeName);
            return;
        }
        ContainerStorageHelper.removeNamedVolume(config, lifecycleManager, volumeName);
    }

    /**
     * The domain's Docker volume name, backfilled once for records written before the field
     * existed: those predate the {@code floci-aws-} migration, so their data is in the
     * legacy-named volume and must keep resolving there. Never use the live helper here, which
     * would strand that data under a freshly created volume.
     */
    private String resolveVolumeName(Domain domain) {
        if (domain.getDockerVolumeName() == null || domain.getDockerVolumeName().isBlank()) {
            domain.setDockerVolumeName(ContainerStorageHelper.legacyResourceName(
                    config, "opensearch", domain.getVolumeId(), domain.getDomainName()));
        }
        return domain.getDockerVolumeName();
    }

    /** Whether the domain's first start downloads its engine's image. */
    public boolean needsImagePull(Domain domain) {
        return lifecycleManager.needsImagePull(resolveImage(domain.getEngineVersion()));
    }

    private String resolveImage(String engineVersion) {
        return OpenSearchVersions.resolveImage(
                config.services().opensearch().defaultImage(), engineVersion);
    }

    /**
     * Where the image's node keeps its data. The image decides, not the engine version: {@code default-image} runs one
     * image for every version.
     */
    private static String containerDataPath(String image) {
        return isElasticsearch(image) ? "/usr/share/elasticsearch/data" : CONTAINER_DATA_PATH;
    }

    private static boolean isElasticsearch(String image) {
        return imageName(image).contains("elasticsearch");
    }

    /**
     * Whether the image is an OpenSearch 1.0 one, which starts and disables the Security plugin in its own way
     * ({@link #applyNodeSettings}).
     */
    private static boolean isOpenSearch10(String image) {
        return imageName(image).startsWith("opensearch:1.0.");
    }

    /** The image's last path segment, with its tag. */
    private static String imageName(String image) {
        return image.substring(image.lastIndexOf('/') + 1);
    }

    /**
     * Mounts the operator-configured {@code floci.services.opensearch.data-volume}. An
     * absolute path is bind-mounted as {@code <path>/<account-id>/<region>/<domain-name>}, nested under a
     * {@code <namespace>} subdirectory when a resource namespace is configured; any
     * other value is a Docker volume name and the domain gets its own
     * {@code <name>-<namespace>-<account-id>-<region>-<domain-name>} volume of it, without the namespace
     * segment when none is configured. Per-domain, per-deployment naming is deliberate:
     * two OpenSearch nodes sharing one data directory corrupt each other's cluster
     * state, and two namespaced deployments on one Docker daemon must not converge on
     * one volume through the same configured base. The domain record is stamped with
     * the volume name and the operator ownership marker so
     * {@link #removeDomainStorage} can tell operator-named storage, which it never
     * deletes, from the kind Floci derives. The bind branch clears any managed name
     * stamped at creation: a stale one would read as a volume the domain never mounted.
     * A volume created when absent carries no Floci label, so no sweep of
     * Floci-labelled volumes, a floci-scoped prune or a testcontainers run's
     * labelled-children reap, collects operator storage.
     */
    private void applyConfiguredDataVolume(ContainerBuilder.Builder specBuilder, Domain domain,
                                           String dataVolume, String image) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(domain.getArn());
        if (dataVolume.startsWith("/") || Path.of(dataVolume).isAbsolute()) {
            domain.setVolumeOwnership(VolumeOwnership.OPERATOR_BIND);
            domain.setDockerVolumeName(null);
            String namespace = ContainerStorageHelper.resourceNamespace(config);
            String hostPath;
            if (dataVolume.startsWith("/") && File.separatorChar != '/') {
                // A Linux daemon path must not be resolved against the Windows client's drive.
                String base = dataVolume.endsWith("/") ? dataVolume : dataVolume + "/";
                String prefix = namespace.isBlank() ? base : base + namespace + "/";
                hostPath = prefix + arn.accountId() + "/" + arn.region() + "/" + domain.getDomainName();
            } else {
                Path domainDataPath = namespace.isBlank()
                        ? Path.of(dataVolume, arn.accountId(), arn.region(), domain.getDomainName())
                        : Path.of(dataVolume, namespace, arn.accountId(), arn.region(), domain.getDomainName());
                ContainerStorageHelper.ensureHostDir(containerDetector, domainDataPath.toString());
                hostPath = domainDataPath.toAbsolutePath().normalize().toString();
            }
            lifecycleManager.ensureBindDirectory(hostPath, image, containerDataPath(image));
            specBuilder.withBind(hostPath, containerDataPath(image));
            // Kept, so the domain started again finds its data here whatever the setting says then.
            domain.setDataDirectory(hostPath);
            return;
        }
        String volumeName = ContainerStorageHelper.prefixedDockerName(
                config, dataVolume, arn.accountId() + "-" + arn.region() + "-" + domain.getDomainName());
        domain.setDockerVolumeName(volumeName);
        domain.setVolumeOwnership(VolumeOwnership.OPERATOR_NAMED);
        ContainerStorageHelper.applyOperatorNamedVolume(specBuilder, lifecycleManager, volumeName,
                containerDataPath(image));
    }

    /**
     * The node's own settings, which an image's entrypoint reads from the environment and hands the node as options.
     *
     * <p>An OpenSearch 1.0 image's node runs without that entrypoint, with the settings as options of its command. That
     * entrypoint stops the node when any child process of its own ends: the performance analyzer's agent, or the
     * command that listed the environment, if it ends only once the node runs. The container then exits with code 0 and
     * the domain never gets ready. No variable turns that, or the agent, off.
     *
     * <p>1.0 does not know {@code DISABLE_SECURITY_PLUGIN} either, and takes {@code plugins.security.disabled}. No other
     * image may get that setting: with the variable too, the 1.3.20 image refuses to start on a setting given twice,
     * and without the variable, one from 2.12 on exits for want of an admin password.
     */
    private static void applyNodeSettings(ContainerBuilder.Builder specBuilder, String image, boolean securityPlugin) {
        Map<String, String> settings = new LinkedHashMap<>();
        settings.put("discovery.type", "single-node");
        DISK_WATERMARKS.forEach(watermark -> settings.put(watermark, "100%"));
        if (securityPlugin) {
            // Fine-grained access control: the plugin runs from the configuration placed before the first start, and
            // the image's demo installer still makes its transport certificates. HTTP stays plain, as the endpoint is;
            // this overrides the setting the installer writes to opensearch.yml.
            settings.put("plugins.security.ssl.http.enabled", "false");
        }
        if (!isOpenSearch10(image)) {
            settings.forEach(specBuilder::withEnv);
            return;
        }
        if (!securityPlugin) {
            settings.put("plugins.security.disabled", "true");
        }
        List<String> command = new ArrayList<>();
        command.add("./bin/opensearch");
        settings.forEach((name, value) -> command.add("-E" + name + "=" + value));
        specBuilder.withCmd(command);
        // As the entrypoint sets it, so the node finds the statistics of its container's cgroup.
        specBuilder.withEnv("OPENSEARCH_JAVA_OPTS", "-Dopensearch.cgroups.hierarchy.override=/");
    }

    /**
     * Engine env that differs between OpenSearch lines and Elasticsearch. Both
     * the security-plugin setting and the v2.12+ initial admin password
     * are baked here rather than the call site so the {@link #startDomain}
     * builder chain stays linear.
     */
    private void applyEngineEnv(ContainerBuilder.Builder specBuilder, String engineVersion, String image,
                                boolean securityPlugin) {
        if (engineVersion != null && engineVersion.startsWith("Elasticsearch")) {
            // The OSS distribution of Elasticsearch ships without x-pack, so
            // any xpack.* setting is rejected as unknown and the node refuses
            // to boot. The default OSS build has no security plugin to disable:
            // add nothing here and let the image use its bare defaults.
            return;
        }
        if (!securityPlugin && !isOpenSearch10(image)) {
            specBuilder.withEnv("DISABLE_SECURITY_PLUGIN", "true");
        }
        // OpenSearch 2.12+ refuses to start without an initial admin password
        // even when the security plugin is disabled (the bootstrap check fires
        // before plugin config). Provide a fixed value: it isn't a real
        // credential, since with the plugin off nothing checks it, and with it
        // on the internal user database Floci places has no admin user to set
        // it on.
        if (requiresInitialAdminPassword(engineVersion)) {
            specBuilder.withEnv("OPENSEARCH_INITIAL_ADMIN_PASSWORD", "FlociAdmin1!");
        }
    }

    private boolean requiresInitialAdminPassword(String engineVersion) {
        if (engineVersion == null || !engineVersion.startsWith("OpenSearch_")) {
            return false;
        }
        String numeric = engineVersion.substring("OpenSearch_".length());
        int dot = numeric.indexOf('.');
        if (dot < 0) {
            return false;
        }
        try {
            int major = Integer.parseInt(numeric.substring(0, dot));
            int minor = Integer.parseInt(numeric.substring(dot + 1));
            return major > 2 || (major == 2 && minor >= 12);
        } catch (NumberFormatException e) {
            return false;
        }
    }
}
