package io.floci.aws.services.aps;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.core.common.docker.ContainerLiveness;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.SidecarHealthHelper;
import io.floci.core.docker.ContainerTeardown;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Lazily starts and manages the shared Cortex container behind AMP's Prometheus-compatible APIs.
 * AWS's FAQ describes AMP as "powered by Cortex", and Cortex is a stock upstream image: there is no
 * sidecar contract to speak, so readiness is its own {@code GET /ready}.
 *
 * <p>One container in Cortex's single-process mode ({@code -target=all}) backs every workspace,
 * each a Cortex tenant of its own, named by the {@code X-Scope-OrgID} header
 * {@link CortexSidecarClient} sets on every request. Cortex trusts that header, so the container
 * publishes its port on the host's loopback interface only, and clients reach it through the
 * data-plane controller, which checks the workspace and sets the tenant itself.
 *
 * <p>The configuration is Cortex's single-process example for blocks storage on the local file
 * system, given as flags since the image has no shell to write a file with: one in-memory ring,
 * replication factor one, and every store under {@code /data}. The container keeps no volume, so
 * its samples, like a managed Reposilite's packages, last as long as the container does. That is why
 * a container that stops answering its readiness check is waited for, and replaced only once Docker
 * reports it is no longer running: a slow Cortex keeps every workspace's samples.
 *
 * <p>Implements {@link ContainerTeardown}, so both shutdown and {@code /state/reset} stop the
 * container. A reset lets the next request start another; once shutdown has begun no start begins,
 * since nothing would stop it after Floci exits. A start already under way finishes, and the
 * shutdown's stop, which waits for it on this manager's lock, removes its container.
 */
@ApplicationScoped
public class CortexSidecarManager implements ContainerTeardown {

    static final String URL_ENV = "FLOCI_SERVICES_APS_CORTEX_URL";
    static final int CORTEX_PORT = 9009;
    static final String READY_PATH = "/ready";
    /** The path of the URL the Alertmanager serves under, Cortex's default {@code -http.alertmanager-http-prefix}. */
    static final String ALERTMANAGER_PREFIX = "/alertmanager";
    /**
     * How long Cortex's HTTP server takes to read a request and has to write its answer: Cortex's own
     * defaults for {@code -server.http-read-timeout} and {@code -server.http-write-timeout}, which the
     * container is run with, so {@link CortexSidecarClient} waits exactly as long as Cortex can answer.
     */
    static final Duration HTTP_READ_TIMEOUT = Duration.ofSeconds(30);
    static final Duration HTTP_WRITE_TIMEOUT = Duration.ofSeconds(30);

    private static final Logger LOG = Logger.getLogger(CortexSidecarManager.class);
    private static final String CONTAINER_NAME = "floci-cortex";
    private static final String COMPONENT = "cortex";
    private static final String DATA_DIR = "/data";

    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final EmulatorConfig config;

    private volatile String resolvedUrl;
    private volatile String containerId;
    private volatile boolean shuttingDown;

    @Inject
    public CortexSidecarManager(ContainerBuilder containerBuilder, ContainerLifecycleManager lifecycleManager,
                                EmulatorConfig config) {
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.config = config;
    }

    /**
     * The flags the managed container runs with: Cortex's single-process blocks example, with
     * multi-tenancy on and every store under {@value #DATA_DIR}. Cortex serves the Prometheus rules
     * and alerts APIs only with the ruler's API on, and the Alertmanager will not start without the
     * URL it is reached at, whose path is the one Cortex serves it under.
     */
    static List<String> command() {
        return List.of(
                "-target=all",
                "-auth.enabled=true",
                "-server.http-listen-port=" + CORTEX_PORT,
                "-server.http-read-timeout=" + HTTP_READ_TIMEOUT.toSeconds() + "s",
                "-server.http-write-timeout=" + HTTP_WRITE_TIMEOUT.toSeconds() + "s",
                "-log.level=warn",
                "-distributor.shard-by-all-labels=true",
                "-distributor.health-check-ingesters=true",
                "-distributor.replication-factor=1",
                "-ring.store=inmemory",
                "-ingester.min-ready-duration=0s",
                "-ingester.final-sleep=0s",
                "-ingester.num-tokens=512",
                "-blocks-storage.backend=filesystem",
                "-blocks-storage.filesystem.dir=" + DATA_DIR + "/blocks",
                "-blocks-storage.tsdb.dir=" + DATA_DIR + "/tsdb",
                "-blocks-storage.bucket-store.sync-dir=" + DATA_DIR + "/tsdb-sync",
                "-compactor.data-dir=" + DATA_DIR + "/compactor",
                "-compactor.ring.store=inmemory",
                "-querier.worker-match-max-concurrent=true",
                "-ruler.enable-api=true",
                "-ruler.rule-path=" + DATA_DIR + "/ruler",
                "-ruler-storage.backend=filesystem",
                "-ruler-storage.filesystem.dir=" + DATA_DIR + "/rules",
                "-alertmanager.storage.path=" + DATA_DIR + "/alertmanager",
                "-alertmanager-storage.backend=filesystem",
                "-alertmanager-storage.filesystem.dir=" + DATA_DIR + "/alertmanager-configs",
                "-alertmanager.web.external-url=http://localhost:" + CORTEX_PORT + ALERTMANAGER_PREFIX);
    }

    /** Base URL of a ready Cortex, starting the managed container if needed. */
    public synchronized String ensureReady() {
        if (resolvedUrl != null) {
            if (containerId == null || SidecarHealthHelper.probeHealth(resolvedUrl, READY_PATH)) {
                return resolvedUrl;
            }
            if (lifecycleManager.probeContainer(containerId) != ContainerLiveness.NOT_RUNNING) {
                // Running, or Docker could not say: a slow Cortex is waited for, never replaced, since its
                // replacement would start without any workspace's samples. Still unready, the wait throws.
                SidecarHealthHelper.waitForHealth(resolvedUrl, READY_PATH);
                return resolvedUrl;
            }
            discardStaleManagedEndpoint();
        }
        Optional<String> configuredUrl = config.services().aps().cortexUrl();
        if (configuredUrl.isPresent() && !configuredUrl.get().isBlank()) {
            resolvedUrl = trimTrailingSlash(configuredUrl.get().strip());
            LOG.infov("Using the Cortex at {0}, from {1}", resolvedUrl, URL_ENV);
            return resolvedUrl;
        }
        if (shuttingDown) {
            throw new IllegalStateException("Floci is shutting down, so the Cortex container is not started");
        }
        if (lifecycleManager.loopbackPortsOutOfReach()) {
            // Cortex trusts the tenant header, so its port is never published beyond loopback, and over SSH that
            // loopback is the remote host's.
            throw new IllegalStateException("Cortex's port is published on the Docker host's loopback only, which"
                    + " Floci, running natively with its Docker daemon reached over SSH, cannot reach; set " + URL_ENV
                    + " to a Cortex Floci can reach");
        }
        startContainer();
        return resolvedUrl;
    }

    private void discardStaleManagedEndpoint() {
        LOG.warnv("Cortex at {0} is no longer running; starting another managed container", resolvedUrl);
        resolvedUrl = null;
        try {
            removeManagedContainer();
        } catch (RuntimeException e) {
            // Not rethrown: the start that follows removes the container by its name again, strictly, and fails
            // with Docker's own reason if it still cannot.
            LOG.warnv(e, "Failed to remove the stale Cortex container {0}", containerId);
        }
    }

    /**
     * Removes the managed container, and forgets it only once Docker confirms it is gone, so a reset or shutdown
     * retries one that could not be removed. Callers clear the URL first, so no request reaches it meanwhile.
     */
    private void removeManagedContainer() {
        lifecycleManager.stopAndRemoveStrict(containerId, null);
        containerId = null;
    }

    private void startContainer() {
        String image = config.services().aps().cortexImage();
        LOG.infov("Starting the Cortex container for AMP using image {0}", image);
        String containerName = ContainerStorageHelper.dockerName(config, CONTAINER_NAME);
        // The name is reused, so a container left under it must be gone before another is created.
        lifecycleManager.removeIfExistsStrict(containerName);

        ContainerSpec spec = containerBuilder.newContainer(image)
                .withName(containerName)
                // One container serves every workspace, in any account or Region, so the identity names the
                // service only, as the EventBridge Pipes Kafka bridge's does.
                .withLabels(ContainerStorageHelper.resourceIdentityLabels("aps", null, null, null))
                .withLabels(Map.of(ContainerStorageHelper.COMPONENT_LABEL, COMPONENT))
                .withCmd(command())
                .withLoopbackPortBinding(CORTEX_PORT, 0)
                .withDockerNetwork(config.docker().network())
                .withEmbeddedDns()
                .withLogRotation()
                .build();
        ContainerInfo info = lifecycleManager.createAndStart(spec);
        containerId = info.containerId();
        EndpointInfo endpoint = info.getEndpoint(CORTEX_PORT);
        String url = "http://" + endpoint;
        try {
            SidecarHealthHelper.waitForHealth(url, READY_PATH);
        } catch (RuntimeException e) {
            try {
                removeManagedContainer();
            } catch (RuntimeException removal) {
                e.addSuppressed(removal);
            }
            throw e;
        }
        resolvedUrl = url;
        LOG.infov("Cortex for AMP is ready at {0}", resolvedUrl);
    }

    @Override
    public void beginShutdown() {
        shuttingDown = true;
    }

    @Override
    public synchronized void stopManagedContainers() {
        if (containerId == null) {
            resolvedUrl = null;
            return;
        }
        LOG.info("Stopping the Cortex container for AMP");
        // Forgotten first: a container that fails to stop still holds the samples written before the reset, so
        // the next use starts another, which removes it by name, rather than serving them.
        resolvedUrl = null;
        removeManagedContainer();
    }

    private static String trimTrailingSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }
}
