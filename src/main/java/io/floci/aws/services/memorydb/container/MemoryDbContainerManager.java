package io.floci.aws.services.memorydb.container;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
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
import io.floci.aws.services.elasticache.container.RespLineReader;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Manages backend Docker container lifecycle for MemoryDB clusters.
 * In native (dev) mode, binds container port 6379 to a random host port.
 * In Docker mode, uses the container's internal network IP directly.
 */
@ApplicationScoped
public class MemoryDbContainerManager implements ShutdownHook {

    private static final Logger LOG = Logger.getLogger(MemoryDbContainerManager.class);
    private static final int BACKEND_PORT = 6379;

    private static final int BACKEND_READY_DEADLINE_MS = 60_000;
    private static final int BACKEND_READY_RETRY_MS = 100;
    private static final int BACKEND_PROBE_CONNECT_MS = 2_000;
    private static final byte[] RESP_PING = "*1\r\n$4\r\nPING\r\n".getBytes(StandardCharsets.UTF_8);

    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final ContainerLogStreamer logStreamer;
    private final ContainerDetector containerDetector;
    private final EmulatorConfig config;
    private final RegionResolver regionResolver;
    private final Map<String, MemoryDbContainerHandle> activeContainers = new ConcurrentHashMap<>();
    private volatile boolean dockerUnavailableLogged;
    private final ReentrantReadWriteLock runtimeAdmission = new ReentrantReadWriteLock();
    private volatile boolean stopping;

    @Inject
    public MemoryDbContainerManager(ContainerBuilder containerBuilder,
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
     * failure, when the cause is that no Docker daemon is reachable from Floci — Floci running
     * inside Docker without a mounted socket, or a stopped daemon on the host. A failure raised
     * while the daemon <em>is</em> reachable is a genuine container problem and still propagates,
     * so nothing changes for a Floci that can start MemoryDB containers.
     *
     * @return the container handle, or {@code null} when no Docker daemon is reachable
     */
    public MemoryDbContainerHandle tryStart(String clusterName, String image) {
        return tryStart(clusterName, image, null, regionResolver.getAccountId(), resolvedRegion());
    }

    public MemoryDbContainerHandle tryStart(String clusterName, String image, String volumeId,
                                            String accountId, String region) {
        return tryStart(clusterName, image, volumeId, accountId, region, clusterName);
    }

    public MemoryDbContainerHandle tryStart(String runtimeIdentity, String image, String volumeId,
                                            String accountId, String region, String logicalName) {
        try {
            MemoryDbContainerHandle handle = start(runtimeIdentity, image, volumeId, accountId, region, logicalName);
            dockerUnavailableLogged = false;
            return handle;
        } catch (RuntimeException e) {
            if (stopping || isDockerReachable()) {
                throw e;
            }
            if (!dockerUnavailableLogged) {
                dockerUnavailableLogged = true;
                LOG.warnv("No Docker daemon is reachable from Floci ({0}). MemoryDB metadata "
                        + "operations keep working and clusters still reach ''available'', but they "
                        + "have no backing Redis/Valkey container until a daemon becomes reachable.",
                        e.getMessage());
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

    public MemoryDbContainerHandle start(String clusterName, String image) {
        return start(clusterName, image, null, regionResolver.getAccountId(), resolvedRegion());
    }

    public MemoryDbContainerHandle start(String clusterName, String image, String volumeId,
                                         String accountId, String region) {
        return start(clusterName, image, volumeId, accountId, region, clusterName);
    }

    public MemoryDbContainerHandle start(String runtimeIdentity, String image, String volumeId,
                                         String accountId, String region, String logicalName) {
        runtimeAdmission.readLock().lock();
        try {
            if (stopping) {
                throw new IllegalStateException("MemoryDB is shutting down");
            }
            return startAdmitted(runtimeIdentity, image, volumeId, accountId, region, logicalName);
        } finally {
            runtimeAdmission.readLock().unlock();
        }
    }

    private MemoryDbContainerHandle startAdmitted(String clusterName, String image, String volumeId,
                                                   String accountId, String region, String logicalName) {
        LOG.infov("Starting MemoryDB backend container for cluster: {0}", clusterName);

        String containerName = containerName(accountId, region, logicalName);

        lifecycleManager.removeIfExistsStrict(containerName, true);

        ContainerBuilder.Builder specBuilder = containerBuilder.newContainer(image)
                .withName(containerName)
                .withDockerNetwork(config.services().memorydb().dockerNetwork())
                .withLogRotation()
                .withPushedLogs()
                .withLabels(ContainerStorageHelper.resourceIdentityLabels(
                        "memorydb", clusterName, accountId, region));

        if (volumeId != null) {
            String volumeName = ContainerStorageHelper.resourceName(config, "memorydb", volumeId, clusterName);
            if (ContainerStorageHelper.isNamedVolumeMode(config)) {
                ContainerStorageHelper.applyNamedVolume(specBuilder, lifecycleManager, volumeName, "/data");
            } else {
                String path = ContainerStorageHelper.hostResourcePath(config, "memorydb", volumeId).toString();
                ContainerStorageHelper.ensureHostDir(containerDetector, path);
                specBuilder.withBind(path, "/data");
            }
            specBuilder.withCmd(List.of("--appendonly", "yes", "--appendfsync", "always"));
        }

        if (!containerDetector.isRunningInContainer()) {
            specBuilder.withDynamicPort(BACKEND_PORT);
        } else {
            specBuilder.withExposedPort(BACKEND_PORT);
        }

        ContainerSpec spec = specBuilder.build();

        ContainerInfo info = lifecycleManager.createAndStartEphemeral(spec);
        EndpointInfo endpoint = info.getEndpoint(BACKEND_PORT);

        LOG.infov("MemoryDB backend for cluster {0}: {1}", clusterName, endpoint);

        MemoryDbContainerHandle handle = new MemoryDbContainerHandle(
                info.containerId(), clusterName, endpoint.host(), endpoint.port());
        activeContainers.put(clusterName, handle);

        String shortId = info.containerId().length() >= 8
                ? info.containerId().substring(0, 8)
                : info.containerId();
        String logName = isDefaultScope(accountId, region) ? logicalName : clusterName;
        String logGroup = "/aws/memorydb/cluster/" + logName + "/engine-log";
        String logStream = logStreamer.generateLogStreamName(shortId);
        Closeable logHandle = logStreamer.attachPolled(
                info.containerId(), logGroup, logStream, region, "memorydb:" + clusterName);
        handle.setLogStream(logHandle);

        waitForBackendReady(clusterName, endpoint.host(), endpoint.port());
        if (stopping) {
            stop(handle);
            throw new IllegalStateException("MemoryDB shut down while the backend was starting");
        }

        return handle;
    }

    public void removeStorage(String clusterName, String volumeId) {
        if (volumeId != null && ContainerStorageHelper.isNamedVolumeMode(config)) {
            ContainerStorageHelper.removeNamedVolumeStrict(config, lifecycleManager,
                    ContainerStorageHelper.resourceName(config, "memorydb", volumeId, clusterName));
        }
    }

    private static void waitForBackendReady(String clusterName, String host, int port) {
        long deadline = System.currentTimeMillis() + BACKEND_READY_DEADLINE_MS;
        int attempt = 0;
        while (System.currentTimeMillis() < deadline) {
            attempt++;
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress(host, port), BACKEND_PROBE_CONNECT_MS);
                s.setTcpNoDelay(true);
                s.setSoTimeout(BACKEND_PROBE_CONNECT_MS);
                OutputStream out = s.getOutputStream();
                out.write(RESP_PING);
                out.flush();
                String line = RespLineReader.readAsciiLineCrLf(s.getInputStream());
                if (line.startsWith("+PONG")) {
                    if (attempt > 1) {
                        LOG.infov("MemoryDB backend ready for cluster {0} after {1} probe attempt(s)", clusterName, attempt);
                    }
                    return;
                }
                if (LOG.isDebugEnabled()) {
                    LOG.debugv("MemoryDB backend probe for cluster {0}: unexpected line {1}", clusterName, line);
                }
            } catch (IOException e) {
                if (LOG.isDebugEnabled()) {
                    LOG.debugv("MemoryDB backend probe for cluster {0} attempt {1}: {2}", clusterName, attempt, e.getMessage());
                }
            }
            try {
                Thread.sleep(BACKEND_READY_RETRY_MS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new RuntimeException("Interrupted while waiting for MemoryDB backend " + clusterName, ie);
            }
        }
        throw new RuntimeException(
                "MemoryDB backend for cluster " + clusterName + " did not become ready on " + host + ":" + port
                        + " within " + BACKEND_READY_DEADLINE_MS + "ms");
    }

    public void stop(MemoryDbContainerHandle handle) {
        if (handle == null) {
            return;
        }
        lifecycleManager.stopAndRemoveStrict(handle.getContainerId(), handle.getLogStream(), 5, true);
        activeContainers.remove(handle.getClusterName(), handle);
    }

    /**
     * Stops and removes the backend container for a cluster by name, if one exists.
     * Used by the service's provisioning rollback: {@link #start} registers the container in
     * {@code activeContainers} <em>before</em> {@link #waitForBackendReady}, so a readiness
     * timeout throws without ever returning the handle to the caller. In that case rollback
     * can't go through {@link #stop} (it has no handle), so it cleans up by name instead. Falls
     * back to the deterministic container name to catch a container that failed before it was
     * registered. Idempotent — a no-op when nothing is running for the name.
     */
    public void stopByClusterName(String clusterName) {
        stopByClusterName(clusterName, regionResolver.getAccountId(), resolvedRegion(), clusterName);
    }

    public void stopByClusterName(String clusterName, String accountId, String region, String logicalName) {
        MemoryDbContainerHandle handle = activeContainers.get(clusterName);
        if (handle != null) {
            stop(handle);
            return;
        }
        lifecycleManager.removeIfExistsStrict(containerName(accountId, region, logicalName), true);
    }

    private String containerName(String accountId, String region, String logicalName) {
        String name = isDefaultScope(accountId, region) ? logicalName : accountId + "_" + region + "_" + logicalName;
        return ContainerStorageHelper.resourceName(config, "memorydb", null, name);
    }

    private boolean isDefaultScope(String accountId, String region) {
        return Objects.equals(accountId, regionResolver.getDefaultAccountId())
                && Objects.equals(region, regionResolver.getDefaultRegion());
    }

    private String resolvedRegion() {
        String region = regionResolver.getRegion();
        return region != null ? region : regionResolver.getDefaultRegion();
    }

    @Override
    public String shutdownHookName() {
        return "MemoryDB container";
    }

    @Override
    public int shutdownOrder() {
        return ShutdownOrder.SIDECAR_CONTAINERS + 40;
    }

    @Override
    public void onShutdown() {
        stopAll();
    }

    public void stopAll() {
        stopping = true;
        boolean admitted;
        try {
            admitted = runtimeAdmission.writeLock().tryLock(BACKEND_READY_DEADLINE_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while awaiting MemoryDB backend startup", e);
        }
        if (!admitted) {
            throw new IllegalStateException("MemoryDB backend startup did not finish before shutdown deadline");
        }
        try {
            stopAdmittedContainers();
        } finally {
            runtimeAdmission.writeLock().unlock();
        }
    }

    private void stopAdmittedContainers() {
        List<MemoryDbContainerHandle> handles = new ArrayList<>(activeContainers.values());
        if (!handles.isEmpty()) {
            LOG.infov("Stopping {0} MemoryDB container(s) on shutdown", handles.size());
        }
        RuntimeException failure = null;
        for (MemoryDbContainerHandle handle : handles) {
            try {
                stop(handle);
            } catch (RuntimeException e) {
                if (failure == null) {
                    failure = e;
                } else {
                    failure.addSuppressed(e);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
    }
}
