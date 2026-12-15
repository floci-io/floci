package io.floci.aws.services.docdb.container;

import com.github.dockerjava.api.exception.NotFoundException;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerDetector;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.RetryingTarCopier;
import io.floci.aws.lifecycle.ShutdownHook;
import io.floci.aws.lifecycle.ShutdownOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.Closeable;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@ApplicationScoped
public class DocDbContainerManager implements ShutdownHook {

    private static final Logger LOG = Logger.getLogger(DocDbContainerManager.class);
    private static final int MONGO_PORT = 27017;
    private static final String DATA_PATH = "/data/db";
    private static final int BACKEND_READY_DEADLINE_MS = 60_000;
    private static final int BACKEND_READY_RETRY_MS = 200;
    private static final int BACKEND_PROBE_CONNECT_MS = 2_000;

    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final ContainerLogStreamer logStreamer;
    private final ContainerDetector containerDetector;
    private final EmulatorConfig config;
    private final RegionResolver regionResolver;
    private final Map<String, DocDbContainerHandle> activeContainers = new ConcurrentHashMap<>();
    private volatile boolean dockerUnavailableLogged;
    private volatile boolean shuttingDown;

    @Inject
    public DocDbContainerManager(ContainerBuilder containerBuilder,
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
     * so nothing changes for a Floci that can start DocumentDB containers.
     *
     * @return the container handle, or {@code null} when no Docker daemon is reachable
     */
    public DocDbContainerHandle tryStart(String clusterId, String image, String masterUsername, String masterPassword,
                                         String region, String volumeId) {
        try {
            DocDbContainerHandle handle = start(clusterId, image, masterUsername, masterPassword, region, volumeId);
            dockerUnavailableLogged = false;
            return handle;
        } catch (RuntimeException e) {
            if (isDockerReachable()) {
                throw e;
            }
            if (!dockerUnavailableLogged) {
                dockerUnavailableLogged = true;
                LOG.warnv("No Docker daemon is reachable from Floci ({0}). DocumentDB metadata "
                        + "operations keep working and clusters still reach ''available'', but they "
                        + "have no backing MongoDB container until a daemon becomes reachable.",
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

    /**
     * Starts the cluster's MongoDB container. With a {@code volumeId} its data directory is the
     * cluster's own volume, or its directory under the host persistent path, which outlives the
     * container; without one the data goes when the container does.
     */
    public DocDbContainerHandle start(String clusterId, String image, String masterUsername, String masterPassword,
                                      String region, String volumeId) {
        if (shuttingDown) {
            throw new IllegalStateException("DocumentDB is shutting down");
        }
        LOG.infov("Starting DocumentDB container for cluster: {0}", clusterId);

        String accountId = regionResolver.getAccountId();
        String containerName = ContainerStorageHelper.resourceName(config, "docdb", null, clusterId,
                accountId, region);
        lifecycleManager.removeIfExists(containerName);

        List<String> envVars = List.of(
        "MONGO_INITDB_ROOT_USERNAME=" + masterUsername,
        "MONGO_INITDB_ROOT_PASSWORD=" + masterPassword
        );

        ContainerBuilder.Builder specBuilder = containerBuilder.newContainer(image)
                .withName(containerName)
                .withDockerNetwork(config.services().docdb().dockerNetwork())
                .withLogRotation()
                .withPushedLogs()
                .withEnv(envVars)
                .withLabels(ContainerStorageHelper.resourceIdentityLabels(
                        "docdb", clusterId, accountId, region));

        if (volumeId != null) {
            if (ContainerStorageHelper.isNamedVolumeMode(config)) {
                ContainerStorageHelper.applyNamedVolume(specBuilder, lifecycleManager,
                        volumeName(volumeId), DATA_PATH);
            } else {
                String path = ContainerStorageHelper.hostResourcePath(config, "docdb", volumeId).toString();
                ContainerStorageHelper.ensureHostDir(containerDetector, path);
                specBuilder.withBind(path, DATA_PATH);
            }
        }

        if (!containerDetector.isRunningInContainer()) {
            specBuilder.withDynamicPort(MONGO_PORT);
        } else {
            specBuilder.withExposedPort(MONGO_PORT);
        }


        ContainerSpec spec = specBuilder.build();
        ContainerInfo info = lifecycleManager.createAndStart(spec);
        DocDbContainerHandle handle = null;
        try {
            EndpointInfo endpoint = info.getEndpoint(MONGO_PORT);

            LOG.infov("DocumentDB container for cluster {0}: {1}", clusterId, endpoint);

            handle = new DocDbContainerHandle(
                    info.containerId(), clusterId, endpoint.host(), endpoint.port());
            // Docker IDs remain unique across accounts, regions, and same-named cluster replacements.
            activeContainers.put(info.containerId(), handle);

            String shortId = info.containerId().length() >= 8
                    ? info.containerId().substring(0, 8)
                    : info.containerId();
            String logGroup = "/aws/docdb/cluster/" + clusterId + "/audit";
            String logStream = logStreamer.generateLogStreamName(shortId);

            Closeable logHandle = logStreamer.attachPolled(
                    info.containerId(), logGroup, logStream, region, "docdb:" + clusterId);
            handle.setLogStream(logHandle);

            waitForBackendReady(clusterId, endpoint.host(), endpoint.port());
            if (shuttingDown) {
                throw new IllegalStateException("DocumentDB shut down while the container for cluster "
                        + clusterId + " was starting");
            }

            return handle;
        } catch (RuntimeException e) {
            // The caller gets no container, so the one started goes, and with it its hold on the volume.
            activeContainers.remove(info.containerId());
            try {
                lifecycleManager.stopAndRemove(info.containerId(), handle != null ? handle.getLogStream() : null);
            } catch (RuntimeException cleanup) {
                e.addSuppressed(cleanup);
            }
            throw e;
        }
    }

    public void stop(DocDbContainerHandle handle) {
        if (handle == null) {
            return;
        }
        DocDbContainerHandle active = activeContainers.remove(handle.getContainerId());
        lifecycleManager.stopAndRemove(handle.getContainerId(),
                active == null ? handle.getLogStream() : active.getLogStream());
    }

    /**
     * Removes a deleted cluster's data volume, unless the storage policy keeps volumes on delete.
     * A directory under the host persistent path is left in place.
     */
    public void removeStorage(String volumeId) {
        if (volumeId != null && ContainerStorageHelper.isNamedVolumeMode(config)) {
            ContainerStorageHelper.removeNamedVolume(config, lifecycleManager, volumeName(volumeId));
        }
    }

    /** Removes the data volume of a cluster that never reached its caller, whatever the storage policy. */
    public void discardStorage(String volumeId) {
        if (volumeId != null && ContainerStorageHelper.isNamedVolumeMode(config)) {
            lifecycleManager.removeVolume(volumeName(volumeId));
        }
    }

    private String volumeName(String volumeId) {
        return ContainerStorageHelper.dockerName(config, "docdb-" + volumeId);
    }

    /** Whether shutdown has begun, after which no container starts. */
    public boolean isShuttingDown() {
        return shuttingDown;
    }

    @Override
    public String shutdownHookName() {
        return "DocDB container";
    }

    @Override
    public int shutdownOrder() {
        return ShutdownOrder.SIDECAR_CONTAINERS + 50;
    }

    @Override
    public void onShutdown() {
        stopAll();
    }

    /**
     * Stops every container, at shutdown. No container starts after this begins, and one already starting removes
     * itself when it finishes, so none outlives it.
     */
    public void stopAll() {
        shuttingDown = true;
        List<DocDbContainerHandle> handles = new ArrayList<>(activeContainers.values());
        if (!handles.isEmpty()) {
            LOG.infov("Stopping {0} DocumentDB container(s) on shutdown", handles.size());
        }
        for (DocDbContainerHandle handle : handles) {
            stop(handle);
        }
    }

    /**
     * The master password the container was started with. A restore replays the source's users,
     * so the restored cluster's container must start with the same password for later dumps of
     * it to authenticate.
     */
    public String masterPassword(String containerId) {
        String[] env = lifecycleManager.getDockerClient().inspectContainerCmd(containerId).exec().getConfig().getEnv();
        if (env != null) {
            for (String entry : env) {
                if (entry.startsWith("MONGO_INITDB_ROOT_PASSWORD=")) {
                    return entry.substring("MONGO_INITDB_ROOT_PASSWORD=".length());
                }
            }
        }
        return null;
    }

    /**
     * The master password a container left behind was started with, or null when no container of that ID is left. A
     * cluster recorded before Floci kept the password has nowhere else to read it from.
     */
    public String survivingMasterPassword(String containerId) {
        if (containerId == null) {
            return null;
        }
        try {
            return masterPassword(containerId);
        } catch (NotFoundException e) {
            return null;
        }
    }

    /**
     * A snapshot of the cluster's data: a gzipped {@code mongodump} archive of every database,
     * users and roles included, base64 encoded so it travels through the exec's text output.
     * The container's own MONGO_INITDB credentials authenticate the dump.
     */
    public String dumpCluster(String containerId) {
        String[] cmd = {"bash", "-o", "pipefail", "-c",
                "mongodump --quiet --host 127.0.0.1 --port " + MONGO_PORT
                + " \"--username=$MONGO_INITDB_ROOT_USERNAME\" \"--password=$MONGO_INITDB_ROOT_PASSWORD\""
                + " --authenticationDatabase admin --archive --gzip | base64 -w0"};
        ContainerExec.Result result = ContainerExec.run(lifecycleManager.getDockerClient(), containerId, cmd, 600);
        if (result.exitCode() != 0) {
            throw new RuntimeException("mongodump failed with exit code " + result.exitCode() + ": " + result.stderr());
        }
        return result.stdout().trim();
    }

    /**
     * Loads a {@link #dumpCluster} archive into a cluster's container, replacing what it holds. The
     * archive carries the source's users, so the restored cluster keeps the snapshot's master
     * credentials, as a restore does on AWS. Waits for the server to accept writes first: a new
     * container may still be initializing or electing its replica-set primary.
     */
    public void restoreCluster(String containerId, String archiveBase64) {
        byte[] archive = Base64.getDecoder().decode(archiveBase64);
        RetryingTarCopier.copyBytes(lifecycleManager.getDockerClient(), containerId, "/tmp",
                "floci-docdb-restore.archive.gz", archive, 0644, RetryingTarCopier.DEFAULT_MAX_ATTEMPTS, 500);
        String auth = " \"--username=$MONGO_INITDB_ROOT_USERNAME\" \"--password=$MONGO_INITDB_ROOT_PASSWORD\" --authenticationDatabase admin";
        String[] ready = {"bash", "-c", "mongosh --quiet --host 127.0.0.1 --port " + MONGO_PORT + auth
                + " --eval 'quit(db.hello().isWritablePrimary ? 0 : 3)'"};
        ContainerExec.Result probe = null;
        for (int i = 0; i < 120; i++) {
            probe = ContainerExec.run(lifecycleManager.getDockerClient(), containerId, ready, 30);
            if (probe.exitCode() == 0) {
                break;
            }
            try {
                Thread.sleep(1000);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new RuntimeException("Interrupted waiting for MongoDB to accept writes", ie);
            }
        }
        if (probe == null || probe.exitCode() != 0) {
            throw new RuntimeException("MongoDB did not accept writes before the restore: "
                    + (probe != null ? probe.stderr() : ""));
        }
        String restore = "mongorestore --quiet --host 127.0.0.1 --port " + MONGO_PORT + auth
                + " --drop --archive=/tmp/floci-docdb-restore.archive.gz --gzip";
        // Replacing users invalidates the connection used to build indexes. Load authentication
        // last, including its schema version, while preserving custom collections in admin.
        String[] cmd = {"bash", "-c", restore
                + " --nsExclude='config.*' --nsExclude='admin.system.users'"
                + " --nsExclude='admin.system.roles' --nsExclude='admin.system.version'"
                + " && " + restore
                + " --nsInclude='admin.system.users' --nsInclude='admin.system.roles'"
                + " --nsInclude='admin.system.version' --noIndexRestore"
                + " && rm -f /tmp/floci-docdb-restore.archive.gz"};
        ContainerExec.Result result = ContainerExec.run(lifecycleManager.getDockerClient(), containerId, cmd, 600);
        if (result.exitCode() != 0) {
            throw new RuntimeException("mongorestore failed with exit code " + result.exitCode() + ": " + result.stderr());
        }
    }

    private static void waitForBackendReady(String clusterId, String host, int port) {
        long deadline = System.currentTimeMillis() + BACKEND_READY_DEADLINE_MS;
        int attempt = 0;
        while (System.currentTimeMillis() < deadline) {
            attempt++;
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress(host, port), BACKEND_PROBE_CONNECT_MS);
                if (attempt > 1) {
                    LOG.infov("MongoDB backend ready for cluster {0} after {1} probe attempt(s)",
                            clusterId, attempt);
                }
                return;
            } catch (IOException e) {
                if (LOG.isDebugEnabled()) {
                    LOG.debugv("MongoDB probe for cluster {0} attempt {1}: {2}",
                            clusterId, attempt, e.getMessage());
                }
            }
            try {
                Thread.sleep(BACKEND_READY_RETRY_MS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new RuntimeException(
                        "Interrupted while waiting for MongoDB backend " + clusterId, ie);
            }
        }
        throw new RuntimeException(
                "MongoDB backend for cluster " + clusterId + " did not become ready on "
                        + host + ":" + port + " within " + BACKEND_READY_DEADLINE_MS + "ms");
    }
}
