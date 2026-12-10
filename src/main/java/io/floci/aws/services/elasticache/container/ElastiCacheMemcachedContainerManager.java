package io.floci.aws.services.elasticache.container;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.ContainerTeardowns;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.Resettable;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerDetector;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.lifecycle.ShutdownHook;
import io.floci.aws.lifecycle.ShutdownOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Manages backend Docker container lifecycle for ElastiCache Memcached clusters.
 * In native (dev) mode, binds container port 11211 to a random host port.
 * In Docker mode, uses the container's internal network IP directly.
 */
@ApplicationScoped
public class ElastiCacheMemcachedContainerManager implements ShutdownHook, Resettable {

    private static final Logger LOG = Logger.getLogger(ElastiCacheMemcachedContainerManager.class);
    private static final int BACKEND_PORT = 11211;

    private static final int BACKEND_READY_DEADLINE_MS = 60_000;
    private static final int BACKEND_READY_RETRY_MS = 100;
    private static final int BACKEND_PROBE_CONNECT_MS = 2_000;
    private static final byte[] TEXT_VERSION = "version\r\n".getBytes(StandardCharsets.UTF_8);

    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final ContainerLogStreamer logStreamer;
    private final ContainerDetector containerDetector;
    private final EmulatorConfig config;
    private final RegionResolver regionResolver;
    private final Map<String, ElastiCacheContainerHandle> activeContainers = new ConcurrentHashMap<>();
    private volatile boolean dockerUnavailableLogged;

    @Inject
    public ElastiCacheMemcachedContainerManager(ContainerBuilder containerBuilder,
                                                ContainerLifecycleManager lifecycleManager,
                                                ContainerLogStreamer logStreamer,
                                                ContainerDetector containerDetector,
                                                EmulatorConfig config,
                                                RegionResolver regionResolver) {
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.logStreamer = logStreamer;
        this.containerDetector = containerDetector;
        this.config = config;
        this.regionResolver = regionResolver;
    }

    /**
     * Attempts {@link #start} and reports the backend as unavailable instead of propagating the
     * failure, when the cause is that no Docker daemon is reachable from Floci: Floci running
     * inside Docker without a mounted socket, or a stopped daemon on the host. A failure raised
     * while the daemon <em>is</em> reachable is a genuine container problem and still propagates,
     * so nothing changes for a Floci that can start Memcached containers.
     *
     * @return the container handle, or {@code null} when no Docker daemon is reachable and no
     *         container was created
     */
    public ElastiCacheContainerHandle tryStart(String clusterId, String image, String region) {
        try {
            ElastiCacheContainerHandle handle = start(clusterId, image, region);
            dockerUnavailableLogged = false;
            return handle;
        } catch (RuntimeException e) {
            if (isDockerReachable()) {
                throw e;
            }
            ElastiCacheContainerHandle partial = activeContainers.get(clusterId);
            if (partial != null) {
                stop(partial);
                throw e;
            }
            if (!dockerUnavailableLogged) {
                dockerUnavailableLogged = true;
                LOG.warnv("No Docker daemon is reachable from Floci ({0}). ElastiCache metadata "
                        + "operations keep working and cache clusters still reach ''available'', but "
                        + "they have no backing Memcached container until a daemon becomes "
                        + "reachable.", e.getMessage());
            }
            return null;
        }
    }

    /**
     * Probes the configured Docker endpoint, which is how a missing daemon is told apart from a
     * container that failed for its own reasons.
     */
    public boolean isDockerReachable() {
        return lifecycleManager.isDockerReachable();
    }

    /** {@code region} is null for a cluster recorded without one, which then counts as the default region's. */
    public ElastiCacheContainerHandle start(String clusterId, String image, String region) {
        String effectiveRegion = region != null ? region : regionResolver.getDefaultRegion();
        LOG.infov("Starting Memcached container for cluster: {0}", clusterId);

        String containerName = ContainerStorageHelper.resourceName(config, "memcached", null, clusterId);
        lifecycleManager.removeIfExists(containerName);

        ContainerBuilder.Builder specBuilder = containerBuilder.newContainer(image)
                .withName(containerName)
                .withDockerNetwork(config.services().elasticache().dockerNetwork())
                .withLogRotation()
                .withPushedLogs()
                .withLabels(ContainerStorageHelper.resourceIdentityLabels(
                        "elasticache", clusterId, regionResolver.getAccountId(), effectiveRegion));

        if (!containerDetector.isRunningInContainer()) {
            specBuilder.withDynamicPort(BACKEND_PORT);
        } else {
            specBuilder.withExposedPort(BACKEND_PORT);
        }

        ContainerSpec spec = specBuilder.build();
        ContainerInfo info = lifecycleManager.createAndStart(spec);
        EndpointInfo endpoint = info.getEndpoint(BACKEND_PORT);

        LOG.infov("Memcached backend for cluster {0}: {1}", clusterId, endpoint);

        ElastiCacheContainerHandle handle = new ElastiCacheContainerHandle(
                info.containerId(), clusterId, endpoint.host(), endpoint.port());
        activeContainers.put(clusterId, handle);

        String shortId = info.containerId().length() >= 8
                ? info.containerId().substring(0, 8)
                : info.containerId();
        String logGroup = "/aws/elasticache/cluster/" + clusterId + "/engine-log";
        String logStream = logStreamer.generateLogStreamName(shortId);

        Closeable logHandle = logStreamer.attachPolled(
                info.containerId(), logGroup, logStream, effectiveRegion, "elasticache-memcached:" + clusterId);
        handle.setLogStream(logHandle);

        waitForBackendReady(clusterId, endpoint.host(), endpoint.port());

        return handle;
    }

    private static void waitForBackendReady(String clusterId, String host, int port) {
        long deadline = System.currentTimeMillis() + BACKEND_READY_DEADLINE_MS;
        int attempt = 0;
        while (System.currentTimeMillis() < deadline) {
            attempt++;
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress(host, port), BACKEND_PROBE_CONNECT_MS);
                s.setSoTimeout(BACKEND_PROBE_CONNECT_MS);
                OutputStream out = s.getOutputStream();
                out.write(TEXT_VERSION);
                out.flush();
                String line = readLine(s.getInputStream());
                if (line.startsWith("VERSION")) {
                    if (attempt > 1) {
                        LOG.infov("Memcached backend ready for cluster {0} after {1} probe attempt(s)", clusterId, attempt);
                    }
                    return;
                }
            } catch (IOException e) {
                if (LOG.isDebugEnabled()) {
                    LOG.debugv("Memcached probe for cluster {0} attempt {1}: {2}", clusterId, attempt, e.getMessage());
                }
            }
            try {
                Thread.sleep(BACKEND_READY_RETRY_MS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new RuntimeException("Interrupted while waiting for Memcached backend " + clusterId, ie);
            }
        }
        throw new RuntimeException(
                "Memcached backend for cluster " + clusterId + " did not become ready on " + host + ":" + port
                        + " within " + BACKEND_READY_DEADLINE_MS + "ms");
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\r') {
                in.read(); // consume \n
                break;
            }
            sb.append((char) b);
        }
        return sb.toString();
    }

    public void stop(ElastiCacheContainerHandle handle) {
        if (handle == null) {
            return;
        }
        ElastiCacheContainerHandle existing = activeContainers.remove(handle.getGroupId());
        Closeable logStream = handle.getLogStream() != null ? handle.getLogStream()
                : (existing != null ? existing.getLogStream() : null);
        lifecycleManager.stopAndRemove(handle.getContainerId(), logStream);
    }

    @Override
    public String shutdownHookName() {
        return "ElastiCache Memcached container";
    }

    @Override
    public int shutdownOrder() {
        return ShutdownOrder.SIDECAR_CONTAINERS + 20;
    }

    @Override
    public void onShutdown() {
        stopAll();
    }

    @Override
    public void beforeReset() {
        stopAllForReset();
    }

    @Override
    public void clear() {
        // The manager's runtime state is released by stopAll before storage is wiped.
    }

    public void stopAllForReset() {
        ContainerTeardowns.stopForReset(List.copyOf(activeContainers.values()), handle -> {
            lifecycleManager.stopAndRemoveStrict(handle.getContainerId(), handle.getLogStream());
            activeContainers.remove(handle.getGroupId(), handle);
        });
    }

    public void stopAll() {
        List<ElastiCacheContainerHandle> handles = new ArrayList<>(activeContainers.values());
        if (!handles.isEmpty()) {
            LOG.infov("Stopping {0} Memcached container(s)", handles.size());
        }
        for (ElastiCacheContainerHandle handle : handles) {
            stop(handle);
        }
    }
}
