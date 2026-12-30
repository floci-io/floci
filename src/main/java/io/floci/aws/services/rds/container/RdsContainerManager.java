package io.floci.aws.services.rds.container;

import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Frame;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.ContainerTeardowns;
import io.floci.aws.core.common.PostgresWire;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.core.common.docker.ContainerLiveness;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.ExecInput;
import io.floci.aws.services.rds.model.DatabaseEngine;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.ContainerExec;
import io.floci.core.docker.RetryingTarCopier;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.lifecycle.ShutdownHook;
import io.floci.core.lifecycle.ShutdownOrder;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.jboss.logging.Logger;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Manages backend Docker container lifecycle for RDS DB instances and clusters.
 * Starts postgres/mysql/mariadb containers and resolves the backend host:port for the auth proxy.
 * Every client of a container enters it through {@link #enterRuntime(String)}, which is how an Aurora Serverless
 * v2 cluster with MinCapacity 0 knows when it is idle enough to pause and when to resume.
 */
@ApplicationScoped
public class RdsContainerManager implements RdsBackendGate, RdsBackendEndpointResolver, Resettable, ShutdownHook {

    private static final Logger LOG = Logger.getLogger(RdsContainerManager.class);
    private static final Pattern SAFE_STORAGE_COMPONENT = Pattern.compile("[A-Za-z0-9._-]+");
    private static final Pattern MYSQL_PARAMETER_NAME = Pattern.compile("[A-Za-z][A-Za-z0-9_.-]*");
    private static final String SQLCMD = "/opt/mssql-tools18/bin/sqlcmd";
    /**
     * Where the server listens and keeps its data, which the proxy and the volume depend on, and
     * the settings that would lock the proxy out: it talks to the server without TLS, so
     * {@code require_secure_transport} refuses it, and {@code skip_grant_tables} turns
     * networking off.
     */
    private static final Set<String> FLOCI_CONTROLLED_MYSQL_PARAMETERS = Set.of(
            "bind_address", "datadir", "port", "require_secure_transport", "skip_grant_tables",
            "skip_networking", "socket");
    /** RDS parameters whose server option has another name: {@code time_zone} has no option of its own. */
    private static final Map<String, String> MYSQL_OPTION_NAMES = Map.of("time_zone", "default-time-zone");
    /** How long a server started with a parameter group's options gets to start listening. */
    private static final int PARAMETER_GROUP_START_SECONDS = 120;
    private static final long PARAMETER_GROUP_POLL_MILLIS = 200;
    /**
     * The role RDS for PostgreSQL runs its own management tasks as ("rdsadmin – A role that's created to handle
     * many of the management tasks that the administrator with superuser privileges would perform on a
     * standalone PostgreSQL database", RDS User Guide, "Understanding the rds_superuser role"). A PostgreSQL
     * backend is initialized as this role, and the master user is created as an ordinary role beside it.
     */
    static final String POSTGRES_ADMIN_ROLE = "rdsadmin";

    /** The extensions RDS supports that PostgreSQL does not mark trusted, which the master user may create. */
    static final List<String> UNTRUSTED_EXTENSIONS = List.of("dblink", "pg_cron", "pg_stat_statements", "vector");

    /** The bootstrap superuser of a PostgreSQL cluster, whatever initdb named it. */
    private static final String POSTGRES_SUPERUSER_SQL = "SELECT rolname FROM pg_catalog.pg_roles WHERE oid = 10";

    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final ContainerLogStreamer logStreamer;
    private final ContainerDetector containerDetector;
    private final EmulatorConfig config;
    private final RegionResolver regionResolver;
    private final ServiceConfigAccess serviceConfigAccess;
    private final long uploadBackoffMillis;
    private final Map<String, RdsContainerHandle> activeContainers = new ConcurrentHashMap<>();
    private final Map<String, String> activeStorageOwners = new ConcurrentHashMap<>();
    private final Set<String> claimedRuntimes = ConcurrentHashMap.newKeySet();
    private final Set<String> cleanupPending = ConcurrentHashMap.newKeySet();
    private final Set<String> preCreateCleanupPending = ConcurrentHashMap.newKeySet();
    private final Set<String> parameterGroupRefusals = ConcurrentHashMap.newKeySet();
    private volatile boolean dockerUnavailableLogged;
    // Auto-pause state of every running container, by runtime id. The timer thread only keeps
    // time: each task it fires runs on a virtual thread of its own, since a pause first asks the
    // RDS service whether the cluster may pause. Events reach the listener one at a time, in order.
    private final Map<String, AutoPauseController> autoPauses = new ConcurrentHashMap<>();
    private final ScheduledExecutorService autoPauseTimer = Executors.newSingleThreadScheduledExecutor(
            runnable -> {
                Thread thread = new Thread(runnable, "rds-auto-pause-timer");
                thread.setDaemon(true);
                return thread;
            });
    private final ExecutorService autoPauseEvents = Executors.newSingleThreadExecutor(
            Thread.ofVirtual().name("rds-auto-pause-events").factory());
    private final AutoPauseController.Freezer dockerFreezer = new AutoPauseController.Freezer() {
        @Override
        public void pause(String containerId) {
            pauseContainer(containerId);
        }

        @Override
        public void unpause(String containerId) {
            unpauseContainer(containerId);
        }
    };

    @Inject
    public RdsContainerManager(ContainerBuilder containerBuilder,
                               ContainerLifecycleManager lifecycleManager,
                               ContainerLogStreamer logStreamer,
                               ContainerDetector containerDetector,
                               EmulatorConfig config,
                               RegionResolver regionResolver,
                               ServiceConfigAccess serviceConfigAccess) {
        this(containerBuilder, lifecycleManager, logStreamer, containerDetector, config,
                regionResolver, serviceConfigAccess, RetryingTarCopier.DEFAULT_BACKOFF_MS);
    }

    RdsContainerManager(ContainerBuilder containerBuilder,
                        ContainerLifecycleManager lifecycleManager,
                        ContainerLogStreamer logStreamer,
                        ContainerDetector containerDetector,
                        EmulatorConfig config,
                        RegionResolver regionResolver,
                        ServiceConfigAccess serviceConfigAccess,
                        long uploadBackoffMillis) {
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.logStreamer = logStreamer;
        this.containerDetector = containerDetector;
        this.config = config;
        this.regionResolver = regionResolver;
        this.serviceConfigAccess = serviceConfigAccess;
        this.uploadBackoffMillis = uploadBackoffMillis;
    }

    public RdsContainerHandle start(String instanceId, String volumeId, DatabaseEngine engine,
                                    String image, String masterUsername,
                                    String masterPassword, String dbName) {
        return start(instanceId, instanceId, volumeId, engine, image,
                masterUsername, masterPassword, dbName);
    }

    public RdsContainerHandle start(
            String runtimeId, String instanceId, String volumeId, DatabaseEngine engine,
            String image, String masterUsername, String masterPassword, String dbName) {
        String exactVolumeName = ContainerStorageHelper.resourceName(
                config, "rds", volumeId, instanceId);
        return start(runtimeId, instanceId, instanceId, exactVolumeName,
                engine, image, masterUsername, masterPassword, dbName);
    }

    /**
     * Attempts {@link #start} and reports the backend as unavailable instead of propagating the
     * failure when the cause is that no Docker daemon is reachable from Floci: Floci running
     * inside Docker without a mounted socket, or a stopped daemon on the host. A failure raised
     * while the daemon <em>is</em> reachable is a genuine container problem and still propagates,
     * so nothing changes for a Floci that can start database containers.
     * <p>
     * A handle retained by an earlier cleanup failure is cleaned up first, so a container
     * created just before the daemon went away, or one whose stop failed after its proxy did
     * not start, is removed once the daemon is back instead of blocking the runtime's next
     * start. An identity that names only the fixed container name came from a
     * start that failed before Docker created anything, and is dropped when the daemon is
     * unreachable so the runtime can retry.
     *
     * A server that stops while starting with its parameter group's options leaves no container
     * either, and {@link #refusedParameterGroup} reports it until the runtime's next start.
     *
     * @param engineParameters the overrides of the parameter group the engine runs with
     * @return the container handle, or {@code null} when no Docker daemon is reachable or the
     *         server refused its parameter group
     */
    public RdsContainerHandle tryStart(
            String runtimeId, String instanceId, String containerStorageResourceId,
            String dockerVolumeName, DatabaseEngine engine, String image,
            String masterUsername, String masterPassword, String dbName,
            Map<String, String> engineParameters) {
        String effectiveRuntimeId = runtimeId == null || runtimeId.isBlank() ? instanceId : runtimeId;
        parameterGroupRefusals.remove(effectiveRuntimeId);
        try {
            retryRetainedCleanup(effectiveRuntimeId);
            RdsContainerHandle handle = start(runtimeId, instanceId, containerStorageResourceId,
                    dockerVolumeName, engine, image, masterUsername, masterPassword, dbName,
                    engineParameters);
            dockerUnavailableLogged = false;
            return handle;
        } catch (ParameterGroupRefusedException e) {
            parameterGroupRefusals.add(effectiveRuntimeId);
            LOG.warnv("The database of {0} did not start with its parameter group, so it reports "
                    + "incompatible-parameters until a reboot starts it with values the server accepts: {1}",
                    instanceId, e.getMessage());
            return null;
        } catch (RuntimeException e) {
            if (isDockerReachable()) {
                throw e;
            }
            // The retained identity names the container, which is the normalised form of the
            // volume name: a pre-migration volume keeps its legacy name while its container takes
            // the current prefix, so the two are no longer the same string.
            discardNeverCreatedIdentity(effectiveRuntimeId,
                    ContainerStorageHelper.dockerName(config, dockerVolumeName));
            if (!dockerUnavailableLogged) {
                dockerUnavailableLogged = true;
                LOG.warnv("No Docker daemon is reachable from Floci ({0}). RDS metadata operations "
                        + "keep working and DB instances still reach ''available'', but they have no "
                        + "backing database container until a daemon becomes reachable.",
                        e.getMessage());
            }
            return null;
        }
    }

    /**
     * Whether the runtime's last start found its server refusing the parameter group's options,
     * which AWS reports as incompatible-parameters.
     */
    public boolean refusedParameterGroup(String runtimeId) {
        return runtimeId != null && parameterGroupRefusals.contains(runtimeId);
    }

    /**
     * Probes the configured Docker endpoint, which is how a missing daemon is told apart from a
     * container that failed for its own reasons.
     */
    public boolean isDockerReachable() {
        return lifecycleManager.isDockerReachable();
    }

    /**
     * A handle retained because its cleanup failed, whether from a failed start or from a stop
     * that could not remove the container, is cleaned up before the runtime starts again. A live
     * handle that is not pending cleanup is left alone, so a concurrent duplicate start is still
     * rejected by {@link #start}.
     */
    private void retryRetainedCleanup(String runtimeId) {
        RdsContainerHandle retained = activeContainers.get(runtimeId);
        if (retained != null && cleanupPending.contains(runtimeId)) {
            stop(retained);
        }
    }

    private void discardNeverCreatedIdentity(String runtimeId, String containerName) {
        RdsContainerHandle retained = activeContainers.get(runtimeId);
        if (retained == null || !preCreateCleanupPending.contains(runtimeId)
                || retained.getHost() != null
                || !retained.getContainerId().equals(containerName)) {
            return;
        }
        activeContainers.remove(runtimeId, retained);
        releaseOwnership(retained.getStorageKey(), retained.getContainerKey(), runtimeId);
    }

    public RdsContainerHandle start(
            String runtimeId, String instanceId, String containerStorageResourceId,
            String dockerVolumeName, DatabaseEngine engine, String image,
            String masterUsername, String masterPassword, String dbName) {
        return start(runtimeId, instanceId, containerStorageResourceId, dockerVolumeName,
                engine, image, masterUsername, masterPassword, dbName, Map.of(), false);
    }

    public RdsContainerHandle start(
            String runtimeId, String instanceId, String containerStorageResourceId,
            String dockerVolumeName, DatabaseEngine engine, String image,
            String masterUsername, String masterPassword, String dbName,
            Map<String, String> engineParameters) {
        return start(runtimeId, instanceId, containerStorageResourceId, dockerVolumeName,
                engine, image, masterUsername, masterPassword, dbName, engineParameters, false);
    }

    /**
     * Starts the PostgreSQL container a snapshot export restores into. {@code runtimeArn} gives it
     * the task's account and region, and {@code volumeId}, unique to the task, names the container
     * and its volume. It backs no DB instance, so its log goes to no instance's log group, it never
     * pauses, and its data lives in a Docker volume of its own in every storage mode, which
     * {@link #discardExport} removes once the export ends.
     */
    public RdsContainerHandle startForExport(String runtimeArn, String exportTaskIdentifier, String volumeId,
                                             String image, String masterUsername, String masterPassword) {
        return start(runtimeArn, exportTaskIdentifier, volumeId, exportVolumeName(volumeId),
                DatabaseEngine.POSTGRES, image, masterUsername, masterPassword, null, Map.of(), true);
    }

    /**
     * Removes an export's container, if it is still there, and its volume, which no storage mode
     * keeps. Also clears what an export left behind when Floci stopped while it ran.
     */
    public void discardExport(String volumeId) {
        String volumeName = exportVolumeName(volumeId);
        lifecycleManager.removeIfExistsStrict(ContainerStorageHelper.dockerName(config, volumeName));
        lifecycleManager.removeVolumeStrict(volumeName);
    }

    private String exportVolumeName(String volumeId) {
        return ContainerStorageHelper.resourceName(config, "rds", volumeId, volumeId);
    }

    private RdsContainerHandle start(
            String runtimeId, String instanceId, String containerStorageResourceId,
            String dockerVolumeName, DatabaseEngine engine, String image,
            String masterUsername, String masterPassword, String dbName,
            Map<String, String> engineParameters, boolean ephemeral) {
        LOG.infov("Starting RDS backend container for instance: {0} engine={1}", instanceId, engine);

        String effectiveRuntimeId = runtimeId == null || runtimeId.isBlank()
                ? instanceId : runtimeId;
        String storageResourceId = requireSafeStorageComponent(
                containerStorageResourceId, "container storage resource ID");
        String exactVolumeName = requireSafeStorageComponent(
                dockerVolumeName, "Docker volume name");
        int enginePort = engine.defaultPort();
        // The volume keeps whatever name it was persisted under, including a legacy one, because
        // it holds the data. The container is disposable, so it always takes the current prefix;
        // dockerName normalises an already-prefixed input, which is what makes that possible.
        String containerName = ContainerStorageHelper.dockerName(config, exactVolumeName);
        String storageKey = storageKey(storageResourceId, exactVolumeName);
        String containerKey = "container:" + containerName;
        if (!claimedRuntimes.add(effectiveRuntimeId)) {
            throw new IllegalStateException(
                    "RDS runtime " + effectiveRuntimeId + " already has an active container");
        }
        try {
            claimStorage(storageKey, effectiveRuntimeId);
        } catch (RuntimeException | Error e) {
            claimedRuntimes.remove(effectiveRuntimeId);
            throw e;
        }
        try {
            claimStorage(containerKey, effectiveRuntimeId);
        } catch (RuntimeException | Error e) {
            releaseOwnership(storageKey, null, effectiveRuntimeId);
            throw e;
        }

        String cleanupContainerId = containerName;
        boolean createAttempted = false;
        RdsContainerHandle handle = null;
        try {
            // Remove any stale container with the same name only after storage ownership is
            // secured. The legacy-named twin must go too: a container left by a pre-migration
            // version still holds this volume's engine lock, and failing to clear it must abort
            // the start rather than surface later as a corrupt-looking database.
            lifecycleManager.removeIfExistsStrict(containerName);
            String legacyContainerName = ContainerStorageHelper.legacyDockerName(config, exactVolumeName);
            if (!legacyContainerName.equals(containerName)) {
                lifecycleManager.removeIfExistsStrict(legacyContainerName);
            }
            cleanupContainerId = null;

            // Build environment variables
            List<String> envVars = buildEnvVars(engine, masterUsername, masterPassword, dbName);

            RuntimeIdentity runtimeIdentity = resolveRuntimeIdentity(effectiveRuntimeId);

        // Build container spec with bind mounts for persistence. Publish the
        // engine port to the host only in native mode; in Docker mode the auth
        // proxy reaches the DB via the container network.
            ContainerBuilder.Builder specBuilder = containerBuilder.newContainer(image)
                    .withName(containerName)
                    .withEnv(envVars)
                    .withDockerNetwork(config.services().rds().dockerNetwork())
                    .withLogRotation()
                    .withLabels(ContainerStorageHelper.resourceIdentityLabels(
                            "rds", instanceId, runtimeIdentity.accountId(), runtimeIdentity.region()));
            if (!ephemeral) {
                // Only a container whose log is attached below gets it pushed; an ephemeral one is never read.
                specBuilder.withPushedLogs();
            }

            if (!containerDetector.isRunningInContainer()) {
                specBuilder.withDynamicPort(enginePort);
            } else {
                specBuilder.withExposedPort(enginePort);
            }

        // Handle persistence mounting
            if (ephemeral) {
                ContainerStorageHelper.applyNamedVolume(specBuilder, lifecycleManager, exactVolumeName,
                        engineDefaultDataPath(engine, image));
            } else {
                addPersistenceMounts(
                        specBuilder, storageResourceId, exactVolumeName, engine, image);
            }

        // Add engine-specific command
        List<String> cmd = buildContainerCmd(engine, image, engineParameters);
        if (!cmd.isEmpty()) {
            specBuilder.withCmd(cmd);
        }

            ContainerSpec spec = specBuilder.build();

        // Create and start container separately so a failed start retains the cleanup identity.
            // The fixed name remains a valid cleanup identity if create succeeds but its response
            // is lost before Docker returns the generated ID.
            cleanupContainerId = containerName;
            createAttempted = true;
            String createdContainerId = lifecycleManager.create(spec);
            cleanupContainerId = createdContainerId;
            if (needsMasterGrant(engine, masterUsername)) {
                installMasterGrantInitScript(createdContainerId, masterUsername);
            }
            if (engine == DatabaseEngine.POSTGRES && bootstrapsAsAdminRole(masterUsername)) {
                installPostgresMasterInitScript(createdContainerId, masterUsername, masterPassword, dbName);
            }
            ContainerInfo info = lifecycleManager.startCreated(createdContainerId, spec);
            EndpointInfo endpoint = info.getEndpoint(enginePort);

            LOG.infov("RDS backend for instance {0}: {1}", instanceId, endpoint);
            if (!engineParameterOptions(engine, engineParameters).isEmpty()) {
                awaitServerWithParameterGroup(containerName, info.containerId(), enginePort);
            }
            RdsContainerHandle.PostgresSuperuser postgresSuperuser = initializeEngine(
                    containerName, info.containerId(), engine, masterUsername, masterPassword, dbName);

            handle = new RdsContainerHandle(
                    info.containerId(), effectiveRuntimeId, instanceId,
                    endpoint.host(), endpoint.port(), storageKey, containerKey);
            handle.setPostgresSuperuser(postgresSuperuser);

        // Attach log streaming
            if (!ephemeral) {
                String shortId = info.containerId().length() >= 8
                        ? info.containerId().substring(0, 8)
                        : info.containerId();
                String logGroup = "/aws/rds/instance/" + instanceId + "/error";
                String logStream = logStreamer.generateLogStreamName(shortId);

                Closeable logHandle = runtimeIdentity.arnAccountId() != null
                        ? logStreamer.attachPolledForAccount(
                                runtimeIdentity.arnAccountId(), info.containerId(), logGroup,
                                logStream, runtimeIdentity.region(), "rds:" + effectiveRuntimeId)
                        : logStreamer.attachPolled(
                                info.containerId(), logGroup, logStream, runtimeIdentity.region(),
                                "rds:" + effectiveRuntimeId);
                handle.setLogStream(logHandle);
            }
            // Before the handle is returned, so that the connections of every proxy started on it
            // are counted from the first one.
            if (!ephemeral) {
                registerAutoPause(effectiveRuntimeId, handle);
            }
            activeContainers.put(effectiveRuntimeId, handle);

            return handle;
        } catch (RuntimeException | Error e) {
            if (handle != null) {
                activeContainers.remove(effectiveRuntimeId, handle);
            }
            boolean cleaned = cleanupContainerId == null;
            if (cleanupContainerId != null) {
                try {
                    lifecycleManager.stopAndRemoveStrict(
                            cleanupContainerId,
                            handle != null ? handle.getLogStream() : null);
                    cleaned = true;
                } catch (RuntimeException | Error cleanupFailure) {
                    e.addSuppressed(cleanupFailure);
                    RdsContainerHandle retained = handle != null ? handle
                            : new RdsContainerHandle(
                            cleanupContainerId, effectiveRuntimeId, instanceId,
                            null, 0, storageKey, containerKey);
                    activeContainers.put(effectiveRuntimeId, retained);
                    cleanupPending.add(effectiveRuntimeId);
                    if (!createAttempted) {
                        preCreateCleanupPending.add(effectiveRuntimeId);
                    }
                    LOG.errorv(cleanupFailure,
                            "Failed to clean up RDS container {0}; retaining storage ownership for {1}",
                            cleanupContainerId, effectiveRuntimeId);
                }
            }
            if (cleaned) {
                releaseOwnership(storageKey, containerKey, effectiveRuntimeId);
            }
            throw e;
        }
    }

    /**
     * Resolves the region and account id backing an RDS runtime identity. {@code accountId} is
     * never blank (falls back to {@link RegionResolver#getAccountId}); {@code arnAccountId} keeps
     * the pre-existing null-when-absent semantics that log-stream routing depends on to pick
     * between {@code attach} and {@code attachForAccount}.
     */
    private RuntimeIdentity resolveRuntimeIdentity(String runtimeId) {
        String region = regionResolver.getDefaultRegion();
        String arnAccountId = null;
        try {
            AwsArnUtils.Arn runtimeArn = AwsArnUtils.parse(runtimeId);
            if ("rds".equals(runtimeArn.service())) {
                if (!runtimeArn.region().isBlank()) {
                    region = runtimeArn.region();
                }
                if (!runtimeArn.accountId().isBlank()) {
                    arnAccountId = runtimeArn.accountId();
                }
            }
        } catch (IllegalArgumentException ignored) {
            LOG.debugv("Using legacy RDS runtime identity for log routing: {0}", runtimeId);
        }
        String accountId = arnAccountId != null ? arnAccountId : regionResolver.getAccountId();
        return new RuntimeIdentity(region, accountId, arnAccountId);
    }

    private record RuntimeIdentity(String region, String accountId, String arnAccountId) {}

    public void stop(RdsContainerHandle handle) {
        if (handle == null) {
            return;
        }
        RdsContainerHandle active = activeContainers.get(handle.getRuntimeId());
        RdsContainerHandle effectiveHandle = active != null ? active : handle;
        releaseAutoPause(effectiveHandle.getRuntimeId());
        try {
            lifecycleManager.stopAndRemoveStrict(
                    effectiveHandle.getContainerId(), effectiveHandle.getLogStream());
        } catch (RuntimeException | Error e) {
            activeContainers.putIfAbsent(effectiveHandle.getRuntimeId(), effectiveHandle);
            claimedRuntimes.add(effectiveHandle.getRuntimeId());
            cleanupPending.add(effectiveHandle.getRuntimeId());
            throw e;
        }
        activeContainers.remove(effectiveHandle.getRuntimeId(), effectiveHandle);
        releaseOwnership(
                effectiveHandle.getStorageKey(), effectiveHandle.getContainerKey(),
                effectiveHandle.getRuntimeId());
    }

    /**
     * Retries cleanup for a runtime retained after an earlier stop failure.
     *
     * <p>The persisted RDS model intentionally clears stale Docker endpoint fields after a failed
     * restore. The runtime ARN remains stable and is therefore the safe lookup key for a later
     * delete retry.
     */
    public void stopByRuntimeId(String runtimeId) {
        if (runtimeId == null || runtimeId.isBlank()) {
            return;
        }
        RdsContainerHandle active = activeContainers.get(runtimeId);
        if (active != null) {
            stop(active);
        }
    }

    /** Removes a failed creation's container even after its transient Docker handle is lost. */
    public void stopForDelete(String runtimeId, String dockerVolumeName) {
        stopByRuntimeId(runtimeId);
        String exactVolumeName = requireSafeStorageComponent(dockerVolumeName, "Docker volume name");
        String currentName = ContainerStorageHelper.dockerName(config, exactVolumeName);
        String legacyName = ContainerStorageHelper.legacyDockerName(config, exactVolumeName);
        String currentKey = "container:" + currentName;
        String legacyKey = legacyName.equals(currentName) ? null : "container:" + legacyName;
        if (!claimedRuntimes.add(runtimeId)) {
            throw new IllegalStateException("RDS runtime " + runtimeId + " already has an active container");
        }
        boolean cleanupPendingForRetry = false;
        String cleanupName = currentName;
        try {
            claimStorage(currentKey, runtimeId);
            if (legacyKey != null) {
                claimStorage(legacyKey, runtimeId);
            }
            try {
                lifecycleManager.removeIfExistsStrict(currentName);
                if (legacyKey != null) {
                    cleanupName = legacyName;
                    lifecycleManager.removeIfExistsStrict(legacyName);
                }
            } catch (RuntimeException | Error e) {
                activeContainers.put(runtimeId, new RdsContainerHandle(
                        cleanupName, runtimeId, runtimeId, null, 0, currentKey, legacyKey));
                cleanupPending.add(runtimeId);
                cleanupPendingForRetry = true;
                throw e;
            }
        } finally {
            if (!cleanupPendingForRetry) {
                releaseOwnership(currentKey, legacyKey, runtimeId);
            }
        }
    }

    /**
     * Probes a backing RDS container. UNKNOWN means the Docker probe failed and the container's
     * state is not known, which is not the same as the container being gone.
     */
    public ContainerLiveness probeContainer(String containerId) {
        if (containerId == null || containerId.isBlank()) {
            return ContainerLiveness.NOT_RUNNING;
        }
        return lifecycleManager.probeContainer(containerId);
    }

    /** Resolves the current endpoint for the container owned by an RDS runtime. */
    public EndpointInfo resolveBackendEndpoint(String runtimeId, DatabaseEngine engine) {
        if (runtimeId == null || runtimeId.isBlank()) {
            throw new IllegalArgumentException("RDS runtime ID is required to resolve its backend endpoint");
        }
        RdsContainerHandle handle = activeContainers.get(runtimeId);
        if (handle == null) {
            throw new IllegalStateException("RDS runtime " + runtimeId + " has no active container");
        }
        String preferredNetwork = containerBuilder.resolveDockerNetwork(
                config.services().rds().dockerNetwork()).orElse(null);
        return lifecycleManager.resolveEndpoint(
                handle.getContainerId(), engine.defaultPort(), preferredNetwork);
    }

    /**
     * Moves a runtime to a new id, as a blue/green switchover does when it renames an instance and
     * so changes its ARN. The running container, its storage claims, pending cleanup and
     * auto-pause follow the instance, so a later stop or delete under the new ARN still finds
     * them. The container itself is not touched.
     */
    public void renameRuntime(String oldRuntimeId, String newRuntimeId, String newInstanceId) {
        if (oldRuntimeId == null || newRuntimeId == null || oldRuntimeId.equals(newRuntimeId)) {
            return;
        }
        if (activeContainers.containsKey(newRuntimeId) || claimedRuntimes.contains(newRuntimeId)) {
            throw new IllegalStateException("RDS runtime " + newRuntimeId + " already has an active container");
        }
        RdsContainerHandle handle = activeContainers.remove(oldRuntimeId);
        if (handle != null) {
            RdsContainerHandle moved = new RdsContainerHandle(handle.getContainerId(), newRuntimeId,
                    newInstanceId, handle.getHost(), handle.getPort(),
                    handle.getStorageKey(), handle.getContainerKey());
            moved.setLogStream(handle.getLogStream());
            moved.setPostgresSuperuser(handle.getPostgresSuperuser());
            activeContainers.put(newRuntimeId, moved);
        }
        activeStorageOwners.replaceAll((key, owner) -> owner.equals(oldRuntimeId) ? newRuntimeId : owner);
        for (Set<String> runtimes : List.of(claimedRuntimes, cleanupPending, preCreateCleanupPending)) {
            if (runtimes.remove(oldRuntimeId)) {
                runtimes.add(newRuntimeId);
            }
        }
        AutoPauseController autoPause = autoPauses.remove(oldRuntimeId);
        if (autoPause != null) {
            autoPauses.put(newRuntimeId, autoPause);
        }
    }

    /** Returns the retained runtime handle used to persist cleanup identity after a failed start. */
    public RdsContainerHandle getActiveHandle(String runtimeId) {
        if (runtimeId == null || runtimeId.isBlank()) {
            return null;
        }
        return activeContainers.get(runtimeId);
    }

    @Override
    public String shutdownHookName() {
        return "RDS container";
    }

    @Override
    public int shutdownOrder() {
        return ShutdownOrder.SIDECAR_CONTAINERS + 30;
    }

    @Override
    public void onShutdown() {
        stopAll();
    }

    public void stopAllForReset() {
        ContainerTeardowns.stopForReset(List.copyOf(activeContainers.values()), this::stop);
    }

    public void stopAll() {
        List<RdsContainerHandle> handles = new ArrayList<>(activeContainers.values());
        if (!handles.isEmpty()) {
            LOG.infov("Stopping {0} RDS container(s)", handles.size());
        }
        for (RdsContainerHandle handle : handles) {
            try {
                stop(handle);
            } catch (RuntimeException | Error e) {
                LOG.warnv(e, "Failed to stop RDS container {0}; continuing",
                        handle.getContainerId());
            }
        }
    }

    /**
     * Applies an Aurora Serverless v2 auto-pause interval to a running container: it pauses once
     * no client has used it for that many seconds, and a null interval, for MinCapacity above 0
     * or with auto-pause turned off, keeps it running. The listener decides whether the cluster
     * may pause at that moment and is told each step.
     */
    public void configureAutoPause(String runtimeId, Integer secondsUntilAutoPause,
                                   AutoPauseListener listener) {
        AutoPauseController controller = runtimeId != null ? autoPauses.get(runtimeId) : null;
        if (controller == null) {
            return;
        }
        boolean enabled = config.services().rds().auroraAutoPauseEnabled();
        controller.configure(enabled ? secondsUntilAutoPause : null, listener);
    }

    @Override
    public Lease enterRuntime(String runtimeId) throws InterruptedException {
        return enterRuntime(runtimeId, true);
    }

    @Override
    public Lease enterRuntime(String runtimeId, boolean waitForResume) throws InterruptedException {
        if (runtimeId == null || runtimeId.isBlank()) {
            throw new IllegalArgumentException("RDS runtime ID is required to enter its backend");
        }
        AutoPauseController controller = autoPauses.get(runtimeId);
        return controller != null ? controller.acquire(waitForResume) : Lease.NONE;
    }

    /** Returns a running backend for passive observation without acquiring a client lease or waking it. */
    public RdsContainerHandle postgresTelemetryBackend(String runtimeId) {
        AutoPauseController controller = autoPauses.get(runtimeId);
        if (controller != null && controller.state() != AutoPauseController.State.RUNNING) {
            return null;
        }
        return activeContainers.get(runtimeId);
    }

    /**
     * Runs a runtime's auto-pause idle check now instead of after SecondsUntilAutoPause, which
     * the API does not let drop below 300 seconds. Returns whether the container paused.
     */
    boolean pauseIfIdle(String runtimeId) {
        AutoPauseController controller = autoPauses.get(runtimeId);
        return controller != null && controller.pauseIfIdle();
    }

    /**
     * Release auto-pause for any runtime still tracked after the best-effort reset teardown.
     */
    @Override
    public void clear() {
        for (String runtimeId : List.copyOf(autoPauses.keySet())) {
            releaseAutoPause(runtimeId);
        }
        parameterGroupRefusals.clear();
    }

    @PreDestroy
    void shutdownAutoPause() {
        autoPauseTimer.shutdownNow();
        autoPauseEvents.shutdownNow();
    }

    private void registerAutoPause(String runtimeId, RdsContainerHandle handle) {
        Duration resumeDelay = Duration.ofMillis(
                Math.max(0, config.services().rds().auroraResumeDelayMillis()));
        AutoPauseController controller = new AutoPauseController(
                handle.getContainerId(), handle.getHost(), handle.getPort(), dockerFreezer,
                this::scheduleAutoPauseTask, autoPauseEvents, Clock.systemUTC(), resumeDelay);
        // Drop any controller still tied to this endpoint: Docker may have removed its container
        // without Floci observing the stop before assigning the endpoint to this runtime.
        for (Map.Entry<String, AutoPauseController> entry : List.copyOf(autoPauses.entrySet())) {
            if (entry.getValue().serves(handle.getHost(), handle.getPort())
                    && autoPauses.remove(entry.getKey(), entry.getValue())) {
                entry.getValue().close();
            }
        }
        AutoPauseController previous = autoPauses.put(runtimeId, controller);
        if (previous != null) {
            previous.close();
        }
    }

    /** Stops a runtime's auto-pause before its container goes away, thawing it when paused. */
    private void releaseAutoPause(String runtimeId) {
        AutoPauseController controller = autoPauses.remove(runtimeId);
        if (controller != null) {
            controller.close();
        }
    }

    /** Keeps a container awake, resuming it first, while Floci runs a command inside it. */
    private Lease holdContainer(String containerId) {
        if (containerId == null) {
            return Lease.NONE;
        }
        for (AutoPauseController controller : autoPauses.values()) {
            if (controller.runs(containerId)) {
                try {
                    return controller.acquire();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(
                            "Interrupted while resuming RDS container " + containerId, e);
                }
            }
        }
        return Lease.NONE;
    }

    private Future<?> scheduleAutoPauseTask(Runnable task, Duration delay) {
        try {
            return autoPauseTimer.schedule(
                    () -> Thread.ofVirtual().name("rds-auto-pause").start(task),
                    delay.toMillis(), TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
            throw new IllegalStateException("RDS auto-pause timer is shut down", e);
        }
    }

    private void pauseContainer(String containerId) {
        try {
            lifecycleManager.getDockerClient().pauseContainerCmd(containerId).exec();
        } catch (RuntimeException e) {
            // Docker refuses to pause a paused container; that one is where it should be.
            if (!isRunning(containerId, true)) {
                throw e;
            }
        }
    }

    private void unpauseContainer(String containerId) {
        try {
            lifecycleManager.getDockerClient().unpauseContainerCmd(containerId).exec();
        } catch (RuntimeException e) {
            // Docker refuses to unpause a container that is not paused, as after a manual
            // `docker unpause`; one still running is where it should be.
            if (!isRunning(containerId, false)) {
                throw e;
            }
        }
    }

    /** Whether the container runs, paused or not as asked; false when Docker cannot say. */
    private boolean isRunning(String containerId, boolean paused) {
        try {
            InspectContainerResponse.ContainerState state =
                    lifecycleManager.getDockerClient().inspectContainerCmd(containerId).exec().getState();
            return state != null && Boolean.TRUE.equals(state.getRunning())
                    && paused == Boolean.TRUE.equals(state.getPaused());
        } catch (RuntimeException e) {
            LOG.debugv("Could not inspect RDS container {0}: {1}", containerId, e.getMessage());
            return false;
        }
    }

    private void addPersistenceMounts(
            ContainerBuilder.Builder specBuilder, String storageResourceId,
            String exactVolumeName, DatabaseEngine engine, String image) {
        if (ContainerStorageHelper.isNamedVolumeMode(config)) {
            ContainerStorageHelper.applyNamedVolume(
                    specBuilder, lifecycleManager, exactVolumeName,
                    engineDefaultDataPath(engine, image));
            return;
        }

        // Legacy host-path mode: host-persistent-path is an absolute path
        String hostDataPath = ContainerStorageHelper.hostResourcePath(
                config, "rds", storageResourceId).toString();
        ContainerStorageHelper.ensureHostDir(containerDetector, hostDataPath);
        specBuilder.withBind(hostDataPath, engineDefaultDataPath(engine, image));
    }

    static String engineDefaultDataPath(DatabaseEngine engine, String image) {
        return switch (engine) {
            case POSTGRES -> postgresDataPath(image);
            case MYSQL, MARIADB -> "/var/lib/mysql";
            case SQLSERVER -> "/var/opt/mssql";
        };
    }

    private static String postgresDataPath(String image) {
        if (postgresImageMajorVersion(image) >= 18) {
            return "/var/lib/postgresql";
        }
        return "/var/lib/postgresql/data";
    }

    private static int postgresImageMajorVersion(String image) {
        if (image == null || image.isBlank()) {
            return -1;
        }
        String reference = image;
        int digestSeparator = reference.indexOf('@');
        if (digestSeparator >= 0) {
            reference = reference.substring(0, digestSeparator);
        }
        int slashSeparator = reference.lastIndexOf('/');
        int tagSeparator = reference.lastIndexOf(':');
        if (tagSeparator < slashSeparator || tagSeparator == reference.length() - 1) {
            return -1;
        }
        String tag = reference.substring(tagSeparator + 1);
        int end = 0;
        while (end < tag.length() && Character.isDigit(tag.charAt(end))) {
            end++;
        }
        if (end == 0) {
            return -1;
        }
        return Integer.parseInt(tag.substring(0, end));
    }

    /** Returns a PostgreSQL backend's superuser, and null for the other engines. */
    private RdsContainerHandle.PostgresSuperuser initializeEngine(String containerName, String containerId,
                                                                 DatabaseEngine engine, String masterUsername,
                                                                 String masterPassword, String dbName) {
        switch (engine) {
            case POSTGRES -> {
                return initializePostgres(containerName, containerId, masterUsername);
            }
            case SQLSERVER -> initializeSqlServerMaster(containerName, containerId,
                    masterUsername, masterPassword);
            case MYSQL, MARIADB -> {
            }
        }
        return null;
    }

    /** The master user a PostgreSQL backend is created with: the requested one, else {@code postgres}. */
    static String effectivePostgresMaster(String masterUsername) {
        return (masterUsername != null && !masterUsername.isBlank()) ? masterUsername : "postgres";
    }

    /**
     * Whether a new PostgreSQL backend is initialized as {@link #POSTGRES_ADMIN_ROLE} with the master user created
     * beside it, as on RDS. A master user that is itself named after that role stays the bootstrap superuser.
     */
    static boolean bootstrapsAsAdminRole(String masterUsername) {
        return !POSTGRES_ADMIN_ROLE.equals(effectivePostgresMaster(masterUsername));
    }

    /**
     * What a new PostgreSQL backend runs once, as {@link #POSTGRES_ADMIN_ROLE}, while its data directory is
     * initialized: the master user, created as RDS creates it, then {@link #postgresRdsRolesSql}, then the
     * requested database handed to the master. The image creates that database, so an image's own init scripts
     * (PostGIS installs its extension) still run in it. One requested under the name {@code rdsadmin} is the
     * master's too, so the master can open it although the role setup closes it to everyone else.
     */
    static String postgresMasterInitSql(String masterUsername, String masterPassword, String dbName) {
        String master = effectivePostgresMaster(masterUsername);
        String database = (dbName != null && !dbName.isBlank()) ? dbName : master;
        StringBuilder sql = new StringBuilder()
                .append("CREATE ROLE ").append(quotePostgresIdentifier(master)).append(" WITH LOGIN PASSWORD ")
                .append(postgresLiteral(masterPassword == null ? "" : masterPassword)).append(";\n")
                .append(postgresRdsRolesSql(master));
        if (!Set.of("postgres", "template0", "template1").contains(database)) {
            sql.append("ALTER DATABASE ").append(quotePostgresIdentifier(database))
                    .append(" OWNER TO ").append(quotePostgresIdentifier(master)).append(";\n");
        }
        return sql.toString();
    }

    /**
     * The roles and ownership RDS gives an instance, applied as {@link #POSTGRES_ADMIN_ROLE} when a backend is
     * initialized and again after a snapshot is restored into one; it may run any number of times. A psql
     * script, not one statement: it creates the {@code rdsadmin} database with {@code \gexec} when it is missing.
     *
     * <ul>
     *   <li>The master user is {@code LOGIN NOSUPERUSER INHERIT CREATEDB CREATEROLE NOREPLICATION VALID UNTIL
     *       'infinity'} and a member of {@code rds_superuser} with ADMIN OPTION, so it can grant the role to other
     *       users (RDS User Guide, "Understanding the rds_superuser role"), which PostgreSQL 16 and later refuse to a
     *       {@code CREATEROLE} role without it. It owns the {@code postgres} and {@code template1} databases.</li>
     *   <li>{@code rds_superuser} holds, with ADMIN OPTION, the predefined roles an RDS instance grants it, where
     *       the server has them, and {@code rds_password} and {@code rds_replication}, which the master can
     *       therefore grant to other users. {@code rds_iam} is granted to it with ADMIN OPTION alone on
     *       PostgreSQL 16 and later, so the master can grant it without becoming a member, which would make the
     *       master an IAM-only role; before 16 {@code CREATEROLE} already lets it.</li>
     *   <li>The {@code rdsadmin} database is closed to everyone but its owner.</li>
     * </ul>
     */
    static String postgresRdsRolesSql(String masterUsername) {
        String master = quotePostgresIdentifier(effectivePostgresMaster(masterUsername));
        return """
                DO $floci$
                DECLARE
                    predefined text;
                BEGIN
                    FOREACH predefined IN ARRAY ARRAY['rds_superuser', 'rds_password', 'rds_replication', 'rds_iam']
                    LOOP
                        IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = predefined) THEN
                            EXECUTE pg_catalog.format('CREATE ROLE %I', predefined);
                        END IF;
                    END LOOP;
                    FOREACH predefined IN ARRAY ARRAY['pg_checkpoint', 'pg_create_subscription', 'pg_maintain',
                            'pg_monitor', 'pg_read_all_data', 'pg_signal_backend', 'pg_use_reserved_connections',
                            'pg_write_all_data', 'rds_password', 'rds_replication']
                    LOOP
                        IF EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = predefined) THEN
                            EXECUTE pg_catalog.format('GRANT %I TO rds_superuser WITH ADMIN OPTION', predefined);
                        END IF;
                    END LOOP;
                    IF pg_catalog.current_setting('server_version_num')::int >= 160000 THEN
                        EXECUTE 'GRANT rds_iam TO rds_superuser WITH ADMIN OPTION, INHERIT FALSE, SET FALSE';
                    END IF;
                END
                $floci$;
                """
                + "ALTER ROLE " + master + " WITH LOGIN NOSUPERUSER INHERIT CREATEDB CREATEROLE NOREPLICATION"
                + " NOBYPASSRLS VALID UNTIL 'infinity';\n"
                + "GRANT rds_superuser TO " + master + " WITH ADMIN OPTION;\n"
                + "ALTER DATABASE postgres OWNER TO " + master + ";\n"
                + "ALTER DATABASE template1 OWNER TO " + master + ";\n"
                + "SELECT 'CREATE DATABASE " + POSTGRES_ADMIN_ROLE + "' WHERE NOT EXISTS "
                + "(SELECT 1 FROM pg_catalog.pg_database WHERE datname = '" + POSTGRES_ADMIN_ROLE + "')\n"
                + "\\gexec\n"
                + "REVOKE ALL ON DATABASE " + POSTGRES_ADMIN_ROLE + " FROM PUBLIC;\n";
    }

    /**
     * A PostgreSQL string literal that reads the same whatever {@code standard_conforming_strings} is, which a
     * parameter group or the master's own role settings can turn off. psql reads every statement here, and with
     * it off a plain literal would end at a password's {@code \'}, so psql would run what follows, a
     * {@code \!} shell command included.
     */
    static String postgresLiteral(String value) {
        return PostgresWire.quoteLiteral(value);
    }

    /**
     * Delivered as a {@code /docker-entrypoint-initdb.d} script, as {@link #installMasterGrantInitScript} is, so
     * it runs only against an empty data directory: a volume the backend has used before keeps the roles it
     * has, including one whose master user is still the bootstrap superuser.
     */
    private void installPostgresMasterInitScript(String containerId, String masterUsername, String masterPassword,
                                                 String dbName) {
        byte[] sql = postgresMasterInitSql(masterUsername, masterPassword, dbName).getBytes(StandardCharsets.UTF_8);
        RetryingTarCopier.copyBytes(lifecycleManager.getDockerClient(), containerId,
                "/docker-entrypoint-initdb.d", "floci-rds-master.sql", sql, 0644,
                RetryingTarCopier.DEFAULT_MAX_ATTEMPTS, uploadBackoffMillis);
    }

    private void initializeSqlServerMaster(String containerName, String containerId,
                                           String masterUsername, String masterPassword) {
        String effectiveUser = (masterUsername == null || masterUsername.isBlank()) ? "sa" : masterUsername;
        if ("sa".equalsIgnoreCase(effectiveUser)) {
            return;
        }
        execUntilSuccess(containerName, containerId,
                sqlServerScript("sa", masterPassword, sqlServerMasterLoginSql(effectiveUser, masterPassword)),
                "SQL Server master login");
    }

    /**
     * A command run in a backend container, with the environment that carries what it must not show:
     * Docker records an exec's command line, but not its environment.
     */
    record ExecCommand(String[] cmd, List<String> env) {
    }

    /** sqlcmd logged in as {@code login}, its password in the environment, running {@code sql} from stdin. */
    static ExecCommand sqlServerScript(String login, String password, String sql) {
        return new ExecCommand(
                ExecInput.command(SQLCMD, "-S", "127.0.0.1", "-C", "-U", login, "-i", "/dev/stdin"),
                List.of("SQLCMDPASSWORD=" + password, ExecInput.environment(sql + "\nGO")));
    }

    /**
     * psql as {@code role} on the {@code postgres} database, running {@code sql} from stdin as one transaction,
     * as {@code psql -c} runs a string of statements. {@code connection} goes before the rest of the options.
     */
    static ExecCommand postgresScript(String role, String sql, String... connection) {
        List<String> client = new ArrayList<>();
        client.add("psql");
        client.addAll(List.of(connection));
        client.addAll(List.of("-X", "-q", "-1", "-v", "ON_ERROR_STOP=1", "-U", role, "-d", "postgres", "-f", "-"));
        return new ExecCommand(ExecInput.command(client.toArray(String[]::new)), List.of(ExecInput.environment(sql)));
    }

    static String sqlServerMasterLoginSql(String masterUsername, String masterPassword) {
        if ("sa".equalsIgnoreCase(masterUsername)) {
            return "";
        }
        return "IF SUSER_ID(N'" + sqlServerLiteral(masterUsername) + "') IS NULL BEGIN "
                + "CREATE LOGIN " + sqlServerIdentifier(masterUsername)
                + " WITH PASSWORD = N'" + sqlServerLiteral(masterPassword) + "'; END;";
    }

    private static String sqlServerIdentifier(String value) {
        String escaped = value.replace("]", "]]");
        return "[" + escaped + "]";
    }

    private static String sqlServerLiteral(String value) {
        return value == null ? "" : value.replace("'", "''");
    }

    static String postgresIamRoleInitSql() {
        return """
                DO $$
                BEGIN
                    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'rds_iam') THEN
                        CREATE ROLE rds_iam;
                    END IF;
                    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'rds_replication') THEN
                        CREATE ROLE rds_replication;
                    END IF;
                END
                $$;
                """;
    }

    /**
     * Lets a member of {@code rds_replication}, directly or through another role, call the SQL replication slot
     * functions for logical slots, as on RDS, where stock PostgreSQL allows them only to a superuser or a role with
     * {@code REPLICATION}. Each built-in that runs PostgreSQL's own slot permission check is renamed with a
     * {@code floci_} prefix, and a SQL function takes its name, signature, argument names and defaults, as this
     * server's catalog has them. Where the current role is a superuser or has {@code REPLICATION}, it calls the
     * built-in with the caller's own privileges, so PostgreSQL decides as it would without it. Otherwise it calls a
     * {@code SECURITY DEFINER} function owned by the superuser that runs this, which lets a {@code session_user}
     * that is no superuser, is a member of {@code rds_replication} and may execute the function under its own name
     * use a logical slot, and otherwise raises the error the built-in would. Creating, copying, dropping or
     * advancing a physical slot is refused there. The function under the original name gets the built-in's
     * {@code EXECUTE} grants, and a renamed built-in called directly still runs PostgreSQL's own check against its
     * caller.
     *
     * <p>While other sessions change the catalog, {@code pg_create_logical_replication_slot} can return with the
     * transaction's resource owner current instead of its caller's, and a SQL function that called it then fails
     * with "snapshot reference is not owned by resource owner TopTransaction". So the functions reach that
     * built-in through {@code floci_guarded_pg_create_logical_replication_slot}, a PL/pgSQL function with the
     * built-in's {@code EXECUTE} grants that calls it inside a subtransaction, which keeps its caller's resource
     * owner. In a database an earlier Floci wrapped without it, the functions are changed to call it.
     *
     * <p>Run as a superuser in one database; it does nothing where the built-ins are already wrapped, and two runs
     * in one database at once are serialized by a transaction-level advisory lock, waited for at most five seconds.
     */
    public static String postgresSlotFunctionsSql() {
        return """
                BEGIN ISOLATION LEVEL READ COMMITTED READ WRITE;
                SET LOCAL search_path = pg_catalog, pg_temp;
                SET LOCAL lock_timeout = '5s';
                DO $floci$
                DECLARE
                    builtin record;
                    arguments text;
                    physical text;
                    grantee oid;
                    grantable boolean;
                    guarded text;
                    definition text;
                BEGIN
                    PERFORM pg_advisory_xact_lock(7380442993616419);
                    IF NOT EXISTS (SELECT FROM pg_proc WHERE proname = 'pg_create_logical_replication_slot'
                                AND pronamespace = 'pg_catalog'::regnamespace AND prolang = 12)
                            AND EXISTS (SELECT FROM pg_proc WHERE pronamespace = 'pg_catalog'::regnamespace
                                AND proname = 'floci_guarded_pg_create_logical_replication_slot') THEN
                        RETURN;
                    END IF;
                    CREATE OR REPLACE FUNCTION floci_slot_native() RETURNS boolean
                    LANGUAGE sql STABLE SET search_path = pg_catalog, pg_temp AS $native$
                        SELECT EXISTS (SELECT FROM pg_roles WHERE rolname = current_user AND (rolsuper OR rolreplication))
                    $native$;
                    CREATE OR REPLACE FUNCTION floci_check_slot_permissions(physical boolean, wrapper text)
                    RETURNS void LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp AS $check$
                    BEGIN
                        IF NOT physical AND EXISTS (SELECT FROM pg_roles WHERE rolname = session_user AND NOT rolsuper)
                                AND pg_has_role(session_user, 'rds_replication', 'MEMBER')
                                AND has_function_privilege(session_user, wrapper, 'EXECUTE') THEN
                            RETURN;
                        END IF;
                        IF current_setting('server_version_num')::int >= 160000 THEN
                            RAISE EXCEPTION 'permission denied to use replication slots'
                                USING ERRCODE = 'insufficient_privilege',
                                DETAIL = 'Only roles with the REPLICATION attribute may use replication slots.';
                        END IF;
                        RAISE EXCEPTION 'must be superuser or replication role to use replication slots'
                            USING ERRCODE = 'insufficient_privilege';
                    END
                    $check$;
                    FOR builtin IN
                        SELECT p.proname, p.pronargs, p.provariadic, p.proisstrict,
                               pg_get_function_arguments(p.oid) AS signature,
                               pg_get_function_identity_arguments(p.oid) AS identity,
                               pg_get_function_result(p.oid) AS result,
                               format('pg_catalog.%I(%s)', p.proname, oidvectortypes(p.proargtypes)) AS wrapper,
                               p.proacl AS acl
                        FROM pg_proc p
                        WHERE p.pronamespace = 'pg_catalog'::regnamespace AND p.prolang = 12
                          AND p.proname = ANY (ARRAY['pg_create_physical_replication_slot',
                              'pg_create_logical_replication_slot', 'pg_drop_replication_slot',
                              'pg_replication_slot_advance', 'pg_copy_physical_replication_slot',
                              'pg_copy_logical_replication_slot', 'pg_logical_slot_get_changes',
                              'pg_logical_slot_peek_changes', 'pg_logical_slot_get_binary_changes',
                              'pg_logical_slot_peek_binary_changes', 'pg_sync_replication_slots']::name[])
                    LOOP
                        SELECT string_agg(CASE WHEN builtin.provariadic <> 0 AND n = builtin.pronargs
                                   THEN 'VARIADIC $' ELSE '$' END || n, ', ' ORDER BY n)
                            INTO arguments FROM generate_series(1, builtin.pronargs) n;
                        physical := CASE
                            WHEN builtin.proname IN ('pg_create_physical_replication_slot',
                                    'pg_copy_physical_replication_slot') THEN 'true'
                            WHEN builtin.proname IN ('pg_drop_replication_slot', 'pg_replication_slot_advance')
                                THEN 'EXISTS (SELECT FROM pg_replication_slots WHERE slot_name = $1'
                                    || ' AND slot_type = ''physical'')'
                            ELSE 'false' END;
                        EXECUTE format('ALTER FUNCTION %I(%s) RENAME TO %I',
                            builtin.proname, builtin.identity, 'floci_' || builtin.proname);
                        -- PL/pgSQL rejects an input and an output parameter of the same name, as slot_name is.
                        EXECUTE format('CREATE FUNCTION pg_catalog.%I(%s) RETURNS %s LANGUAGE sql %s SECURITY DEFINER'
                                || ' SET search_path = pg_catalog, pg_temp AS %L',
                            'floci_member_' || builtin.proname, builtin.signature, builtin.result,
                            CASE WHEN builtin.proisstrict THEN 'STRICT' ELSE 'CALLED ON NULL INPUT' END,
                            format('SELECT floci_check_slot_permissions(%s, %L); SELECT * FROM %I(%s)',
                                physical, builtin.wrapper, 'floci_' || builtin.proname, arguments));
                        EXECUTE format('CREATE FUNCTION pg_catalog.%I(%s) RETURNS %s LANGUAGE sql %s'
                                || ' SET search_path = pg_catalog, pg_temp AS %L',
                            builtin.proname, builtin.signature, builtin.result,
                            CASE WHEN builtin.proisstrict THEN 'STRICT' ELSE 'CALLED ON NULL INPUT' END,
                            format('SELECT * FROM %I(%s) WHERE floci_slot_native()'
                                    || ' UNION ALL SELECT * FROM %I(%s) WHERE NOT floci_slot_native()',
                                'floci_' || builtin.proname, arguments,
                                'floci_member_' || builtin.proname, arguments));
                        IF builtin.acl IS NOT NULL THEN
                            EXECUTE format('REVOKE ALL ON FUNCTION %s FROM PUBLIC', builtin.wrapper);
                            FOR grantee, grantable IN
                                SELECT a.grantee, a.is_grantable FROM aclexplode(builtin.acl) a
                                WHERE a.privilege_type = 'EXECUTE'
                            LOOP
                                EXECUTE format('GRANT EXECUTE ON FUNCTION %s TO %s%s', builtin.wrapper,
                                    CASE WHEN grantee = 0 THEN 'PUBLIC' ELSE grantee::regrole::text END,
                                    CASE WHEN grantable THEN ' WITH GRANT OPTION' ELSE '' END);
                            END LOOP;
                        END IF;
                    END LOOP;
                    SELECT p.pronargs, oidvectortypes(p.proargtypes) AS types,
                            coalesce(p.proacl, acldefault('f', p.proowner)) AS acl
                        INTO STRICT builtin FROM pg_proc p
                        WHERE p.proname = 'floci_pg_create_logical_replication_slot'
                          AND p.pronamespace = 'pg_catalog'::regnamespace AND p.prolang = 12;
                    guarded := format('pg_catalog.floci_guarded_pg_create_logical_replication_slot(%s)', builtin.types);
                    SELECT string_agg('$' || n, ', ' ORDER BY n) INTO arguments
                        FROM generate_series(1, builtin.pronargs) n;
                    EXECUTE format('CREATE FUNCTION %s RETURNS TABLE (slot_name name, lsn pg_lsn) LANGUAGE plpgsql'
                            || ' SET search_path = pg_catalog, pg_temp AS %L', guarded,
                        format('BEGIN RETURN QUERY SELECT * FROM floci_pg_create_logical_replication_slot(%s);'
                            -- The handler is what gives the block its subtransaction.
                            || ' EXCEPTION WHEN OTHERS THEN RAISE; END', arguments));
                    EXECUTE format('REVOKE ALL ON FUNCTION %s FROM PUBLIC', guarded);
                    FOR grantee, grantable IN
                        SELECT a.grantee, a.is_grantable FROM aclexplode(builtin.acl) a
                        WHERE a.privilege_type = 'EXECUTE'
                    LOOP
                        EXECUTE format('GRANT EXECUTE ON FUNCTION %s TO %s%s', guarded,
                            CASE WHEN grantee = 0 THEN 'PUBLIC' ELSE grantee::regrole::text END,
                            CASE WHEN grantable THEN ' WITH GRANT OPTION' ELSE '' END);
                    END LOOP;
                    -- Replacing a function keeps its grants.
                    FOR definition IN
                        SELECT replace(pg_get_functiondef(p.oid), ' floci_pg_create_logical_replication_slot(',
                            ' floci_guarded_pg_create_logical_replication_slot(')
                        FROM pg_proc p WHERE p.pronamespace = 'pg_catalog'::regnamespace AND p.proname IN (
                            'pg_create_logical_replication_slot', 'floci_member_pg_create_logical_replication_slot')
                    LOOP
                        EXECUTE definition;
                    END LOOP;
                END
                $floci$;
                COMMIT;
                """;
    }

    /**
     * Lets a member of {@code rds_superuser} create or update an extension PostgreSQL marks trusted in a database
     * it has no {@code CREATE} privilege on, one another role owns for one, as on RDS, where {@code rds_superuser}
     * installs the extensions an instance supports and only other users need {@code CREATE} on the current
     * database for a trusted one (RDS User Guide, "PostgreSQL trusted extensions"). Stock PostgreSQL asks every
     * role that is not a superuser for that privilege.
     *
     * <p>An event trigger at the start of {@code CREATE EXTENSION} or {@code ALTER EXTENSION} grants {@code CREATE}
     * on the current database to the role running the command, the one {@code SET ROLE} names or else the
     * {@code session_user}, which is the role PostgreSQL checks the privilege of and makes the extension's owner,
     * when it is a member of {@code rds_superuser} that inherits its privileges and does not hold the privilege
     * already. One at the end of that command revokes it from the same role, so the role holds it for that one
     * command. A failed command takes the grant back with its transaction. Grants in one database wait for each
     * other through a transaction-level advisory lock, at most 30 seconds, since PostgreSQL refuses a second
     * concurrent update of the database's row with "tuple concurrently updated"; a session that holds the lock
     * longer fails the command rather than stalling it. A transaction-local setting counts the commands an
     * extension script runs inside the one that granted, such as the {@code ALTER EXTENSION ... DROP} in an update
     * script of {@code cube}, so the grant outlives them. Setting it by hand changes nothing but whether the
     * running role's own privilege is granted.
     *
     * <p>A third event trigger, {@code floci_extension_guard}, at the end of those commands refuses an extension of
     * {@link #UNTRUSTED_EXTENSIONS} with {@code 42501}, and rolls the command back, unless the current role is a
     * superuser or a member of {@code rds_superuser} that inherits its privileges. It runs with the privileges of the
     * caller, not as its owner, so {@code current_user}, which PostgreSQL has restored to the role that ran the
     * command by then, is the role judged: one in {@code SET ROLE} or inside a {@code SECURITY DEFINER} function is
     * judged as that role. What it reads, {@code pg_event_trigger_ddl_commands}, {@code pg_extension} and
     * {@code pg_roles}, any role may read.
     *
     * <p>The functions and triggers are made members of {@code plpgsql}, which initdb installs, so {@code pg_dump}
     * leaves them out and a dump restores where they already are, or on RDS. Run as a superuser in one database;
     * it replaces the functions and adds the triggers where they are missing, and two runs in one database at once
     * are serialized by a transaction-level advisory lock, waited for at most five seconds.
     */
    static String postgresExtensionPrivilegeSql() {
        String sql = """
                BEGIN ISOLATION LEVEL READ COMMITTED READ WRITE;
                SET LOCAL search_path = pg_catalog, pg_temp;
                SET LOCAL lock_timeout = '5s';
                SELECT pg_advisory_xact_lock(7380442993616420);
                CREATE OR REPLACE FUNCTION floci_extension_privilege_grant() RETURNS event_trigger
                LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp SET lock_timeout = '30s'
                AS $grant$
                DECLARE
                    depth text := current_setting('floci.extension_privilege', true);
                    actor name := COALESCE(NULLIF(current_setting('role'), 'none'), session_user);
                BEGIN
                    IF depth ~ '^[1-9][0-9]{0,8}$' THEN
                        PERFORM set_config('floci.extension_privilege', (depth::integer + 1)::text, true);
                    ELSIF NOT has_database_privilege(actor, current_database(), 'CREATE')
                            AND EXISTS (SELECT FROM pg_roles WHERE rolname = 'rds_superuser'
                                AND pg_has_role(actor, oid, 'USAGE')) THEN
                        PERFORM pg_advisory_xact_lock(7380442993616421);
                        IF NOT has_database_privilege(actor, current_database(), 'CREATE') THEN
                            EXECUTE format('GRANT CREATE ON DATABASE %I TO %I', current_database(), actor);
                            PERFORM set_config('floci.extension_privilege', '1', true);
                        END IF;
                    END IF;
                END
                $grant$;
                CREATE OR REPLACE FUNCTION floci_extension_privilege_revoke() RETURNS event_trigger
                LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $revoke$
                DECLARE
                    depth text := current_setting('floci.extension_privilege', true);
                    actor name := COALESCE(NULLIF(current_setting('role'), 'none'), session_user);
                BEGIN
                    -- The trusted install script creates cron as the bootstrap user. Let RDS administrators
                    -- delegate usage only on the schema that PostgreSQL records as part of this installation.
                    IF TG_TAG = 'CREATE EXTENSION' AND EXISTS (
                            SELECT FROM pg_event_trigger_ddl_commands() c JOIN pg_extension e
                                ON c.classid = 'pg_extension'::regclass AND c.objid = e.oid
                            JOIN pg_depend d ON d.refclassid = c.classid AND d.refobjid = e.oid AND d.deptype = 'e'
                            JOIN pg_namespace n ON d.classid = 'pg_namespace'::regclass AND d.objid = n.oid
                            WHERE e.extname = 'pg_cron' AND n.nspname = 'cron')
                            AND EXISTS (SELECT FROM pg_roles WHERE rolname = 'rds_superuser') THEN
                        GRANT USAGE ON SCHEMA cron TO rds_superuser WITH GRANT OPTION;
                    END IF;
                    IF depth = '1' THEN
                        PERFORM set_config('floci.extension_privilege', '', true);
                        EXECUTE format('REVOKE CREATE ON DATABASE %I FROM %I', current_database(), actor);
                    ELSIF depth ~ '^[1-9][0-9]{0,8}$' THEN
                        PERFORM set_config('floci.extension_privilege', (depth::integer - 1)::text, true);
                    END IF;
                END
                $revoke$;
                CREATE OR REPLACE FUNCTION floci_extension_guard() RETURNS event_trigger
                LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp AS $guard$
                DECLARE
                    refused name;
                BEGIN
                    SELECT e.extname INTO refused FROM pg_event_trigger_ddl_commands() c JOIN pg_extension e
                                ON c.classid = 'pg_extension'::regclass AND e.oid = c.objid
                            WHERE e.extname = ANY ('{@UNTRUSTED_EXTENSIONS@}'::name[])
                            ORDER BY e.extname LIMIT 1;
                    IF refused IS NOT NULL
                            AND NOT EXISTS (SELECT FROM pg_roles WHERE rolname = current_user AND rolsuper)
                            AND NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'rds_superuser'
                                AND pg_has_role(current_user, oid, 'USAGE')) THEN
                        RAISE EXCEPTION '%', format('permission denied to create extension "%s"', refused)
                            USING ERRCODE = '42501', HINT = 'Must be superuser to create this extension.';
                    END IF;
                END
                $guard$;
                DO $floci$
                BEGIN
                    IF NOT EXISTS (SELECT FROM pg_event_trigger WHERE evtname = 'floci_extension_privilege_grant') THEN
                        CREATE EVENT TRIGGER floci_extension_privilege_grant ON ddl_command_start
                            WHEN TAG IN ('CREATE EXTENSION', 'ALTER EXTENSION')
                            EXECUTE PROCEDURE floci_extension_privilege_grant();
                        ALTER EXTENSION plpgsql ADD EVENT TRIGGER floci_extension_privilege_grant;
                    END IF;
                    IF NOT EXISTS (SELECT FROM pg_event_trigger WHERE evtname = 'floci_extension_privilege_revoke') THEN
                        CREATE EVENT TRIGGER floci_extension_privilege_revoke ON ddl_command_end
                            WHEN TAG IN ('CREATE EXTENSION', 'ALTER EXTENSION')
                            EXECUTE PROCEDURE floci_extension_privilege_revoke();
                        ALTER EXTENSION plpgsql ADD EVENT TRIGGER floci_extension_privilege_revoke;
                    END IF;
                    IF NOT EXISTS (SELECT FROM pg_event_trigger WHERE evtname = 'floci_extension_guard') THEN
                        CREATE EVENT TRIGGER floci_extension_guard ON ddl_command_end
                            WHEN TAG IN ('CREATE EXTENSION', 'ALTER EXTENSION')
                            EXECUTE PROCEDURE floci_extension_guard();
                        ALTER EXTENSION plpgsql ADD EVENT TRIGGER floci_extension_guard;
                    END IF;
                    IF NOT EXISTS (SELECT FROM pg_depend WHERE classid = 'pg_proc'::regclass
                            AND objid = 'floci_extension_guard()'::regprocedure AND deptype = 'e') THEN
                        ALTER EXTENSION plpgsql ADD FUNCTION floci_extension_guard();
                    END IF;
                    IF NOT EXISTS (SELECT FROM pg_depend WHERE classid = 'pg_proc'::regclass
                            AND objid = 'floci_extension_privilege_grant()'::regprocedure AND deptype = 'e') THEN
                        ALTER EXTENSION plpgsql ADD FUNCTION floci_extension_privilege_grant();
                    END IF;
                    IF NOT EXISTS (SELECT FROM pg_depend WHERE classid = 'pg_proc'::regclass
                            AND objid = 'floci_extension_privilege_revoke()'::regprocedure AND deptype = 'e') THEN
                        ALTER EXTENSION plpgsql ADD FUNCTION floci_extension_privilege_revoke();
                    END IF;
                END
                $floci$;
                COMMIT;
                """;
        return sql.replace("@UNTRUSTED_EXTENSIONS@", String.join(",", UNTRUSTED_EXTENSIONS));
    }

    /**
     * What Floci installs in every database of a PostgreSQL backend: the replication slot functions of
     * {@link #postgresSlotFunctionsSql} and the extension privilege of {@link #postgresExtensionPrivilegeSql}.
     */
    public static String postgresDatabaseFunctionsSql() {
        return postgresSlotFunctionsSql() + postgresExtensionPrivilegeSql();
    }

    /**
     * A shell script that runs {@link #postgresDatabaseFunctionsSql} as the superuser named by its first argument
     * in every database that accepts connections, {@code template1} included, so a database created from it has
     * the functions too. The names are read NUL-delimited, so any name PostgreSQL accepts is kept as it is.
     */
    static String postgresDatabaseFunctionsScript() {
        return """
                set -e
                DATABASE_FUNCTIONS_SQL=$(cat <<'SQL'
                """ + postgresDatabaseFunctionsSql() + """
                SQL
                )
                export DATABASE_FUNCTIONS_SQL
                psql -h 127.0.0.1 -X -A -t -0 -v ON_ERROR_STOP=1 -U "$1" -d postgres -o /tmp/function-databases \
                  -c "SELECT datname FROM pg_catalog.pg_database WHERE datallowconn"
                xargs -0 -n 1 sh -c 'PGDATABASE="$1" psql -h 127.0.0.1 -X -q -v ON_ERROR_STOP=1 -U "$0" \
                  -c "$DATABASE_FUNCTIONS_SQL"' "$1" < /tmp/function-databases
                """;
    }

    /**
     * A shell script that marks the control files of the extensions in {@link #UNTRUSTED_EXTENSIONS} trusted, as
     * the superuser named by its first argument, so the owner of a database may create them: PostgreSQL then runs
     * their script as the bootstrap superuser without making the role one. {@code floci_extension_guard} of
     * {@link #postgresExtensionPrivilegeSql} keeps them to members of rds_superuser, so run it only after that
     * SQL is in every database. Files are found through {@code pg_config --sharedir}; an extension the image
     * does not ship is skipped, and a server before PostgreSQL 13, which has no trusted extensions, is left
     * alone. Safe to run again: a file already as wanted is not written.
     */
    static String postgresUntrustedExtensionControlsScript() {
        String names = String.join(" ", UNTRUSTED_EXTENSIONS);
        return """
                set -e
                version=$(psql -h 127.0.0.1 -X -A -t -v ON_ERROR_STOP=1 -U "$1" -d postgres \
                  -c "SHOW server_version_num")
                [ "$version" -ge 130000 ] || exit 0
                directory="$(pg_config --sharedir)/extension"
                for name in %s; do
                  for file in "$directory/$name.control" "$directory/$name"--*.control; do
                    [ -f "$file" ] || continue
                    primary=0
                    [ "$file" = "$directory/$name.control" ] && primary=1
                    temporary=$(mktemp "$file.XXXXXX")
                    cp -p "$file" "$temporary"
                    if ! awk -v primary="$primary" '
                      /^[ \t]*trusted[ \t]*=/ { if (!written) { print "trusted = true"; written = 1 } next }
                      { print }
                      END { if (primary == 1 && !written) { print "trusted = true" } }
                    ' "$file" > "$temporary"; then
                      rm -f "$temporary"
                      exit 1
                    fi
                    if cmp -s "$file" "$temporary"; then
                      rm -f "$temporary"
                    else
                      mv -f "$temporary" "$file"
                    fi
                  done
                done
                """.formatted(names);
    }

    static final class PostgresStartupSignal implements Consumer<String> {
        final Semaphore signal = new Semaphore(0);
        private boolean tcpListener;
        private boolean signalled;

        @Override
        public synchronized void accept(String line) {
            if (line.contains("listening on IPv4 address") || line.contains("listening on IPv6 address")) {
                tcpListener = true;
            }
            if (tcpListener && !signalled && line.contains("database system is ready to accept connections")) {
                signalled = true;
                signal.release();
            }
        }

    }

    /**
     * Connects over TCP loopback on purpose. The official image runs first-boot init against a
     * temporary server that listens only on the Unix socket, so a socket connection can succeed
     * before the final server is up. Loopback is trusted by the generated pg_hba.conf.
     *
     * <p>Runs on every start, so a data volume an earlier Floci initialized also gets the functions of
     * {@link #postgresDatabaseFunctionsSql} in each of its databases.
     */
    private RdsContainerHandle.PostgresSuperuser initializePostgres(String containerName, String containerId,
                                                                    String masterUsername) {
        String master = effectivePostgresMaster(masterUsername);
        String[] lookup = {
                "psql",
                "-h", "127.0.0.1",
                "-X", "-q", "-A", "-t",
                "-v", "ON_ERROR_STOP=1",
                "-U", master,
                "-d", "postgres",
                "-c", POSTGRES_SUPERUSER_SQL
        };
        PostgresStartupSignal startup = new PostgresStartupSignal();
        String superuser = master;
        // This path receives a newly created container, so replay cannot include a prior start.
        try (Closeable observation = logStreamer.observe(containerId, startup)) {
            String found = execUntilSuccess(containerName, containerId, new ExecCommand(lookup, List.of()),
                    "PostgreSQL superuser lookup", startup.signal).trim();
            if (!found.isEmpty()) {
                superuser = found;
            }
        } catch (IOException e) {
            LOG.warnv(e, "Could not close PostgreSQL startup observation for {0}", containerName);
        }
        // A backend Floci initialized as rdsadmin gets a password for this start only, which the proxy alone
        // knows; one whose master user is the bootstrap superuser keeps logging in with the master's password.
        String password = superuser.equals(master) ? null : randomPostgresPassword();
        String sql = postgresIamRoleInitSql() + (password == null ? ""
                : "ALTER ROLE " + quotePostgresIdentifier(superuser) + " WITH PASSWORD " + postgresLiteral(password)
                + ";\n");
        execUntilSuccess(containerName, containerId, postgresScript(superuser, sql, "-h", "127.0.0.1"),
                "PostgreSQL IAM role");
        execUntilSuccess(containerName, containerId,
                new String[]{"sh", "-c", postgresDatabaseFunctionsScript(), "sh", superuser},
                "PostgreSQL database functions");
        prepareUntrustedExtensionControls(containerName, containerId, superuser);
        return new RdsContainerHandle.PostgresSuperuser(superuser, password);
    }

    /**
     * Runs {@link #postgresUntrustedExtensionControlsScript} once, the server being up by now. An image that runs as
     * a non-root user or lacks {@code pg_config} fails the same way on every attempt, so a failure is logged and
     * the controls stay untrusted: the master then gets PostgreSQL's own refusal for the extensions, and the
     * instance still starts.
     */
    void prepareUntrustedExtensionControls(String containerName, String containerId, String superuser) {
        String[] cmd = {"sh", "-c", postgresUntrustedExtensionControlsScript(), "sh", superuser};
        String output;
        try {
            ContainerExec.Result result = execInContainer(containerId, cmd, 60);
            if (result.exitCode() == 0) {
                LOG.infov("Initialized PostgreSQL untrusted extension controls in RDS container {0}",
                        containerName);
                return;
            }
            output = result.stdout() + (result.stderr().isEmpty() ? "" : "\n" + result.stderr());
        } catch (RuntimeException e) {
            output = e.getMessage();
        }
        LOG.warnv("Could not mark the untrusted PostgreSQL extensions trusted in RDS container {0}, so the master"
                + " user cannot create them: {1}", containerName, output);
    }

    private static String randomPostgresPassword() {
        byte[] bytes = new byte[24];
        new SecureRandom().nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    /**
     * The superuser Floci runs its own SQL in a PostgreSQL backend as: {@link #POSTGRES_ADMIN_ROLE} for a backend
     * initialized as it, the master user for one whose master is the bootstrap superuser, as found when the
     * container started, and the master user for a container this manager did not start.
     */
    String postgresSuperuser(String containerId, String masterUsername) {
        RdsContainerHandle handle = activeHandleOfContainer(containerId);
        RdsContainerHandle.PostgresSuperuser superuser = handle == null ? null : handle.getPostgresSuperuser();
        return superuser != null ? superuser.user() : effectivePostgresMaster(masterUsername);
    }

    /**
     * The login the auth proxy hands an IAM session over through: the {@link #POSTGRES_ADMIN_ROLE} superuser
     * with this start's password, or null when the runtime has none, so the master user's login serves.
     */
    public RdsContainerHandle.PostgresSuperuser postgresHandoverLogin(String runtimeId) {
        RdsContainerHandle handle = runtimeId == null ? null : activeContainers.get(runtimeId);
        RdsContainerHandle.PostgresSuperuser superuser = handle == null ? null : handle.getPostgresSuperuser();
        return superuser == null || superuser.password() == null ? null : superuser;
    }

    private RdsContainerHandle activeHandleOfContainer(String containerId) {
        if (containerId == null) {
            return null;
        }
        for (RdsContainerHandle handle : activeContainers.values()) {
            if (containerId.equals(handle.getContainerId())) {
                return handle;
            }
        }
        return null;
    }

    /**
     * Propagates a ModifyDBInstance/ModifyDBCluster master-password rotation into the running DB
     * container, so the backend's stored credential matches what clients (and the auth proxy) use
     * from now on. For MySQL/MariaDB this runs as the master user itself with the old password —
     * changing your own password needs no extra privileges, and the container's root password is
     * the creation-time one, not reliably known after earlier rotations. SQL Server uses the
     * effective master login and its old password, so repeated rotations do not depend on the
     * unrelated {@code sa} credential. PostgreSQL's official image trusts local socket
     * connections, so psql needs no password at all. The passwords travel in the exec's
     * environment, not its command line: see {@link ExecCommand}.
     */
    public void rotateMasterPassword(String containerName, String containerId, DatabaseEngine engine,
                                     String masterUsername, String oldPassword, String newPassword) {
        try (Lease _ = holdContainer(containerId)) {
            execUntilSuccess(containerName, containerId,
                    passwordRotationCommand(engine, masterUsername, oldPassword, newPassword),
                    "master-password rotation");
        }
    }

    static ExecCommand passwordRotationCommand(DatabaseEngine engine, String masterUsername,
                                               String oldPassword, String newPassword) {
        if (engine == DatabaseEngine.POSTGRES) {
            String effectiveUser = (masterUsername != null && !masterUsername.isBlank())
                    ? masterUsername : "postgres";
            return postgresScript(effectiveUser, postgresPasswordRotationSql(effectiveUser, newPassword));
        }
        if (engine == DatabaseEngine.SQLSERVER) {
            String effectiveUser = (masterUsername != null && !masterUsername.isBlank())
                    ? masterUsername : "sa";
            return sqlServerScript(effectiveUser, oldPassword,
                    "ALTER LOGIN " + sqlServerIdentifier(effectiveUser)
                            + " WITH PASSWORD = N'" + sqlServerLiteral(newPassword)
                            + "' OLD_PASSWORD = N'" + sqlServerLiteral(oldPassword) + "';");
        }
        String effectiveUser = (masterUsername != null && !masterUsername.isBlank())
                ? masterUsername : "root";
        // MariaDB images ≥10.4 (Floci's floor is 10.11) ship only the `mariadb` client binary.
        String client = engine == DatabaseEngine.MARIADB ? "mariadb" : "mysql";
        return new ExecCommand(ExecInput.command(client, "-u" + effectiveUser),
                List.of(mysqlPasswordVariable(oldPassword),
                        ExecInput.environment(mysqlPasswordRotationSql(engine, newPassword))));
    }

    static String mysqlPasswordRotationSql(DatabaseEngine engine, String newPassword) {
        String escaped = newPassword.replace("\\", "\\\\").replace("'", "\\'");
        // MariaDB only accepts the PASSWORD() form; MySQL 8 only the plain literal.
        return engine == DatabaseEngine.MARIADB
                ? "SET PASSWORD = PASSWORD('" + escaped + "');"
                : "SET PASSWORD = '" + escaped + "';";
    }

    static String postgresPasswordRotationSql(String masterUsername, String newPassword) {
        return "ALTER ROLE " + quotePostgresIdentifier(masterUsername) + " WITH PASSWORD "
                + postgresLiteral(newPassword) + ";";
    }

    /**
     * The stock mysql/mariadb images grant {@code MYSQL_USER} only {@code ALL} on
     * {@code MYSQL_DATABASE}, so a master user cannot {@code CREATE DATABASE}, {@code CREATE USER}
     * or {@code GRANT} — operations real RDS master users perform routinely. A root master needs
     * nothing (and the images create no separate user for it).
     */
    static boolean needsMasterGrant(DatabaseEngine engine, String masterUsername) {
        return (engine == DatabaseEngine.MYSQL || engine == DatabaseEngine.MARIADB)
                && masterUsername != null && !masterUsername.isBlank() && !"root".equals(masterUsername);
    }

    static String mysqlMasterGrantSql(String masterUsername) {
        // Real RDS grants the master user a near-global privilege list (withholding SUPER, FILE
        // and SHUTDOWN); the emulator grants ALL for simplicity, mirroring how POSTGRES_USER is
        // already a superuser. Floci does not enforce AWS's MasterUsername charset, so the name
        // is escaped rather than trusted — this SQL runs as root inside the container.
        String escaped = masterUsername.replace("\\", "\\\\").replace("'", "\\'");
        return "GRANT ALL PRIVILEGES ON *.* TO '" + escaped + "'@'%' WITH GRANT OPTION;";
    }

    /**
     * Delivered as a {@code /docker-entrypoint-initdb.d} script installed between container create
     * and start, rather than a post-start root exec: the images run init scripts exactly once —
     * against an empty data directory, as root, after creating the master user. A reboot on a
     * reused volume therefore never re-runs it, which matters because the volume's real root
     * password survives a ModifyDBInstance master-password rotation (MYSQL_ROOT_PASSWORD only
     * takes effect on first initialization), so any post-start root exec would fail there.
     */
    private void installMasterGrantInitScript(String containerId, String masterUsername) {
        byte[] sql = mysqlMasterGrantSql(masterUsername).getBytes(StandardCharsets.UTF_8);
        RetryingTarCopier.copyBytes(lifecycleManager.getDockerClient(), containerId,
                "/docker-entrypoint-initdb.d", "floci-master-grants.sql", sql, 0644,
                RetryingTarCopier.DEFAULT_MAX_ATTEMPTS, uploadBackoffMillis);
    }

    private String execUntilSuccess(String containerName, String containerId, String[] cmd, String description) {
        return execUntilSuccess(containerName, containerId, new ExecCommand(cmd, List.of()), description);
    }

    private String execUntilSuccess(String containerName, String containerId, ExecCommand command,
                                    String description) {
        return execUntilSuccess(containerName, containerId, command, description, new Semaphore(0));
    }

    /** Runs {@code command} until it exits 0, for up to a minute, and returns what it wrote to stdout. */
    private String execUntilSuccess(String containerName, String containerId, ExecCommand command,
                                    String description, Semaphore startupSignal) {
        String lastOutput = "";
        for (int attempt = 1; attempt <= 60; attempt++) {
            try {
                ContainerExec.Result result = execInContainer(containerId, command.cmd(), command.env(), 5);
                lastOutput = result.stdout() + (result.stderr().isEmpty() ? "" : "\n" + result.stderr());
                if (result.exitCode() == 0) {
                    LOG.infov("Initialized {0} in RDS container {1}", description, containerName);
                    return result.stdout();
                }
            } catch (Exception e) {
                lastOutput = e.getMessage();
            }
            try {
                startupSignal.tryAcquire(1, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted initializing " + description + " in " + containerName, e);
            }
        }
        throw new IllegalStateException("Timed out initializing " + description + " in " + containerName + ": " + lastOutput);
    }

    /**
     * Waits for a server started with a parameter group's options to accept TCP connections. The
     * MySQL and MariaDB images check the options before they start anything, and every server reads
     * them as it starts, so a container that stops here refused one of them. A server still
     * starting when the wait ends is left to finish, as one started without a group is.
     */
    private void awaitServerWithParameterGroup(String containerName, String containerId, int enginePort) {
        String[] probe = {"bash", "-c", ": < /dev/tcp/127.0.0.1/" + enginePort};
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(PARAMETER_GROUP_START_SECONDS);
        String lastProbeError = null;
        do {
            if (hasStopped(containerId)) {
                throw new ParameterGroupRefusedException(serverErrors(containerId));
            }
            try {
                if (execInContainer(containerId, probe, 5).exitCode() == 0) {
                    return;
                }
            } catch (RuntimeException e) {
                // Logged only when the reason changes: the probe repeats five times a second.
                if (!Objects.equals(lastProbeError, e.getMessage())) {
                    lastProbeError = e.getMessage();
                    LOG.debugv("RDS container {0} is not accepting connections yet: {1}", containerName,
                            lastProbeError);
                }
            }
            try {
                TimeUnit.MILLISECONDS.sleep(PARAMETER_GROUP_POLL_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted waiting for the server in " + containerName, e);
            }
        } while (System.nanoTime() < deadline);
        LOG.warnv("The server in RDS container {0} was still starting after {1} s", containerName,
                PARAMETER_GROUP_START_SECONDS);
    }

    /** Whether Docker reports the container stopped; false when Docker cannot say. */
    private boolean hasStopped(String containerId) {
        try {
            InspectContainerResponse.ContainerState state =
                    lifecycleManager.getDockerClient().inspectContainerCmd(containerId).exec().getState();
            return state != null && Boolean.FALSE.equals(state.getRunning());
        } catch (RuntimeException e) {
            LOG.debugv("Could not inspect RDS container {0}: {1}", containerId, e.getMessage());
            return false;
        }
    }

    /** The error lines of a stopped server's log, or its last lines when it named no error. */
    private String serverErrors(String containerId) {
        List<String> lines;
        try {
            lines = readLog(containerId);
        } catch (RuntimeException e) {
            return "its log could not be read: " + e.getMessage();
        }
        if (lines == null || lines.isEmpty()) {
            return "the server stopped without writing a log";
        }
        List<String> errors = lines.stream().filter(line -> line.contains("ERROR")).toList();
        List<String> reported = errors.isEmpty() ? lines : errors;
        return String.join(" | ", reported.subList(Math.max(0, reported.size() - 5), reported.size()));
    }

    /** A server that stopped while starting with a parameter group's options. */
    private static final class ParameterGroupRefusedException extends IllegalStateException {
        ParameterGroupRefusedException(String serverErrors) {
            super(serverErrors);
        }
    }

    /** The most recent lines {@link #readLog} reads, so one call never holds an unbounded history. */
    public static final int MAX_LOG_LINES = 100_000;

    /**
     * The container's log as Docker keeps it, stdout and stderr, at most the last
     * {@link #MAX_LOG_LINES} lines, each with Docker's RFC 3339 timestamp in front. Null when Docker
     * no longer knows the container, so the caller can tell a missing backend from an empty log. A
     * read that does not finish in time fails rather than returning part of the log.
     */
    public List<String> readLog(String containerId) {
        return readLog(containerId, Duration.ofSeconds(10));
    }

    List<String> readLog(String containerId, Duration timeout) {
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        ResultCallback.Adapter<Frame> callback = new ResultCallback.Adapter<>() {
            @Override
            public void onNext(Frame frame) {
                synchronized (raw) {
                    raw.writeBytes(frame.getPayload());
                }
            }
        };
        try (callback) {
            boolean completed = lifecycleManager.getDockerClient().logContainerCmd(containerId)
                    .withStdOut(true).withStdErr(true).withTimestamps(true).withTail(MAX_LOG_LINES)
                    .exec(callback)
                    .awaitCompletion(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (!completed) {
                // Closing the callback (try-with-resources) stops the stream, so nothing writes into
                // the buffer after this read gives up.
                throw new IllegalStateException("Timed out reading the log of container " + containerId);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while reading the log of container " + containerId, e);
        } catch (NotFoundException e) {
            return null;
        } catch (IOException e) {
            throw new IllegalStateException("Could not close the log stream of container " + containerId, e);
        }
        String text;
        synchronized (raw) {
            text = raw.toString(StandardCharsets.UTF_8);
        }
        if (text.isEmpty()) {
            return List.of();
        }
        return List.of(text.split("\r?\n"));
    }

    public String createPostgresSnapshot(String containerId, String masterUsername) {
        String effectiveUser = postgresSuperuser(containerId, masterUsername);
        String[] cmd = {
                "pg_dumpall",
                "-U", effectiveUser
        };
        try (Lease _ = holdContainer(containerId)) {
            ContainerExec.Result result = execInContainer(containerId, cmd, 120);
            if (result.exitCode() != 0) {
                throw new RuntimeException("pg_dumpall failed with exit code " + result.exitCode() + ": " + result.stderr());
            }
            return result.stdout();
        } catch (Exception e) {
            throw new RuntimeException("Failed to create postgres snapshot", e);
        }
    }

    /**
     * Runs one query as the backend's superuser ({@link #postgresSuperuser}) and returns its rows, one per
     * line, unaligned and without headers. The session uses ISO dates in UTC, so a value's text output does not depend on the
     * image's defaults.
     */
    public String queryPostgres(String containerId, String masterUsername, String database, String sql) {
        ByteArrayOutputStream rows = new ByteArrayOutputStream();
        queryPostgres(containerId, masterUsername, database, sql, rows, 600);
        return rows.toString(StandardCharsets.UTF_8);
    }

    /**
     * {@link #queryPostgres(String, String, String, String)} writing the rows to {@code rows} as
     * psql prints them, so a large result never has to be held in memory.
     */
    public void queryPostgres(String containerId, String masterUsername, String database, String sql,
                              OutputStream rows, int timeoutSeconds) {
        String effectiveUser = postgresSuperuser(containerId, masterUsername);
        String[] cmd = {
                "env", "PGOPTIONS=-c DateStyle=ISO -c TimeZone=UTC -c IntervalStyle=postgres",
                "psql", "-X", "-q", "-A", "-t", "-v", "ON_ERROR_STOP=1",
                "-U", effectiveUser, "-d", database, "-c", sql
        };
        ByteArrayOutputStream errors = new ByteArrayOutputStream();
        try (Lease _ = holdContainer(containerId)) {
            ContainerExec.Result result = ContainerExec.run(lifecycleManager.getDockerClient(), containerId, cmd,
                    timeoutSeconds, rows, errors).throwIfTimedOut(containerId);
            if (result.exitCode() != 0) {
                throw new IllegalStateException("psql failed with exit code " + result.exitCode() + ": "
                        + errors.toString(StandardCharsets.UTF_8).trim());
            }
        }
    }

    /**
     * Replays a {@link #createPostgresSnapshot} dump as the backend's superuser. In a backend initialized as
     * {@link #POSTGRES_ADMIN_ROLE}, the roles and ownership RDS gives an instance are applied again afterwards,
     * so a dump of an older backend, whose master user was the bootstrap superuser, restores with the master
     * as RDS has it, and that role gets back the password of this start, which the dump replaced. The dump
     * recreates its databases from {@code template0}, so the functions of {@link #postgresDatabaseFunctionsSql}
     * are installed in each database as the dump connects to it, before its schema, where a view may name a
     * renamed built-in.
     */
    public void restorePostgresSnapshot(String containerId, String masterUsername, String sqlDump) {
        String master = effectivePostgresMaster(masterUsername);
        String superuser = postgresSuperuser(containerId, master);
        boolean adminBackend = !superuser.equals(master);
        Map<String, String> files = new LinkedHashMap<>();
        files.put("dump.sql", sqlDump);
        files.put("restore.sh", postgresRestoreScript(
                adminBackend ? postgresRdsRolesSql(master) : postgresIamRoleInitSql()));
        runSnapshotScript(containerId, "postgres-restore", files,
                new String[]{"sh", "/tmp/restore.sh", superuser}, List.of(), 60, 120, "psql restore");
        RdsContainerHandle handle = activeHandleOfContainer(containerId);
        RdsContainerHandle.PostgresSuperuser login = handle == null ? null : handle.getPostgresSuperuser();
        if (adminBackend && login != null && login.password() != null) {
            String sql = "ALTER ROLE " + quotePostgresIdentifier(superuser) + " WITH PASSWORD "
                    + postgresLiteral(login.password()) + ";";
            try (Lease _ = holdContainer(containerId)) {
                execUntilSuccess(containerId, containerId, postgresScript(superuser, sql),
                        "PostgreSQL superuser password");
            }
        }
    }

    /**
     * Uploads {@code files} into the container's {@code /tmp} and runs {@code cmd}, again every second
     * while it exits 2, which the snapshot scripts answer while the server does not accept connections
     * yet: a just-created MySQL or MariaDB container is still initializing its data directory on a
     * server that does not listen on TCP, and psql exits 2 when it cannot connect. Returns the
     * command's output; any other failure, or a server still not answering after {@code attempts}
     * tries, throws with {@code operation} and the command's error output.
     */
    private String runSnapshotScript(String containerId, String uploadName, Map<String, String> files,
                                     String[] cmd, List<String> env, int attempts, int timeoutSeconds,
                                     String operation) {
        try (Lease _ = holdContainer(containerId)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            try (TarArchiveOutputStream tar = new TarArchiveOutputStream(bos)) {
                tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_GNU);
                for (Map.Entry<String, String> file : files.entrySet()) {
                    addTarEntry(tar, file.getKey(), file.getValue());
                }
            }
            byte[] archive = bos.toByteArray();
            RetryingTarCopier.copyStreamed(lifecycleManager.getDockerClient(), containerId,
                    "/tmp", uploadName, out -> out.write(archive),
                    RetryingTarCopier.DEFAULT_MAX_ATTEMPTS, uploadBackoffMillis);

            boolean succeeded = false;
            try {
                ContainerExec.Result result = null;
                for (int i = 0; i < attempts; i++) {
                    result = ContainerExec.run(lifecycleManager.getDockerClient(), containerId, cmd, env,
                            timeoutSeconds);
                    if (result.exitCode() != 2) {
                        break;
                    }
                    try {
                        Thread.sleep(1000);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException("Interrupted while waiting to run " + operation, ie);
                    }
                }

                if (result == null || result.exitCode() != 0) {
                    String errMsg = result != null ? (result.stderr().isEmpty() ? result.stdout() : result.stderr()) : "";
                    throw new RuntimeException(operation + " failed with exit code "
                            + (result != null ? result.exitCode() : -1) + ": " + errMsg);
                }
                succeeded = true;
                return result.stdout();
            } finally {
                // On success the script's own EXIT trap has removed it.
                if (!succeeded && files.containsKey("dump.sql")) {
                    removeDump(containerId);
                }
            }
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("Failed to run " + operation, e);
        }
    }

    /**
     * Removes the uploaded dump when the script could not: it gave up on a server that never answered,
     * or its exec timed out or was killed. Best effort, since the container may be gone.
     */
    private void removeDump(String containerId) {
        try {
            ContainerExec.run(lifecycleManager.getDockerClient(), containerId,
                    new String[]{"rm", "-f", "/tmp/dump.sql"}, 30);
        } catch (RuntimeException e) {
            LOG.debugv("Could not remove /tmp/dump.sql from {0}: {1}", containerId, e.getMessage());
        }
    }

    /**
     * A logical copy of a MySQL or MariaDB server, the counterpart of {@link #createPostgresSnapshot}:
     * every user schema (with its routines, triggers and events), then every role and every account
     * but root and the image's own system accounts, recreated from {@code SHOW CREATE USER} and
     * {@code SHOW GRANTS}. The {@code mysql} system schema itself is not copied, since MySQL 8 cannot
     * load one into a fresh server. It runs as the master user, whom the instance's init script
     * granted ALL on *.*, once the server accepts that user over TCP: Floci reports an instance
     * {@code available} while the image is still initializing it.
     */
    public String createMysqlSnapshot(DatabaseEngine engine, String containerId,
                                      String masterUsername, String masterPassword) {
        MysqlTools tools = MysqlTools.of(engine);
        String[] cmd = {"sh", "/tmp/floci-mysql-dump.sh", tools.client(), tools.dump(), mysqlUser(masterUsername),
                tools.dumpFlags(), tools.accountClause(), tools.roleFilter()};
        return runSnapshotScript(containerId, "mysql-dump", Map.of("floci-mysql-dump.sh", mysqlDumpScript()),
                cmd, mysqlPasswordEnv(masterPassword), 120, 300, tools.dump());
    }

    /**
     * Replays a {@link #createMysqlSnapshot} copy into a just-created MySQL or MariaDB instance, once
     * its server accepts the master user over TCP rather than into the initializing server the
     * image is about to stop.
     */
    public void restoreMysqlSnapshot(DatabaseEngine engine, String containerId,
                                     String masterUsername, String masterPassword, String sqlDump) {
        MysqlTools tools = MysqlTools.of(engine);
        Map<String, String> files = new LinkedHashMap<>();
        files.put("dump.sql", sqlDump);
        files.put("restore.sh", mysqlRestoreScript());
        String[] cmd = {"sh", "/tmp/restore.sh", tools.client(), mysqlUser(masterUsername)};
        runSnapshotScript(containerId, "mysql-restore", files, cmd, mysqlPasswordEnv(masterPassword), 120, 300,
                tools.client() + " restore");
    }

    /**
     * The client binaries and dump flags of an engine, and the end of its account query. MariaDB
     * images ship only the {@code mariadb-*} names, and list roles in {@code mysql.user} next to
     * accounts, which {@code SHOW CREATE USER} refuses, so they are recreated with {@code CREATE ROLE}.
     * A MySQL role is an account, and {@code SHOW CREATE USER} names an account's default roles, so
     * the accounts used as roles are created first. MySQL's dump leaves out the GTID state, which a
     * fresh server would refuse to load.
     */
    record MysqlTools(String client, String dump, String dumpFlags, String accountClause, String roleFilter) {
        static MysqlTools of(DatabaseEngine engine) {
            return engine == DatabaseEngine.MARIADB
                    ? new MysqlTools("mariadb", "mariadb-dump", "", "AND is_role = 'N'", "is_role = 'Y'")
                    : new MysqlTools("mysql", "mysqldump", "--set-gtid-purged=OFF",
                            "ORDER BY (user, host) IN (SELECT FROM_USER, FROM_HOST FROM mysql.role_edges"
                                    + " UNION SELECT DEFAULT_ROLE_USER, DEFAULT_ROLE_HOST FROM mysql.default_roles) DESC",
                            "FALSE");
        }
    }

    /** The password goes in the exec's own environment, so it is not part of the command Docker records. */
    private static List<String> mysqlPasswordEnv(String masterPassword) {
        return List.of(mysqlPasswordVariable(masterPassword));
    }

    private static String mysqlPasswordVariable(String password) {
        return "MYSQL_PWD=" + (password == null ? "" : password);
    }

    private static String mysqlUser(String masterUsername) {
        return masterUsername != null && !masterUsername.isBlank() ? masterUsername : "root";
    }

    static String mysqlDumpScript() {
        return """
                #!/bin/sh
                # usage: floci-mysql-dump.sh <client> <dump> <user> <dump flags> <account clause> <role filter>
                # The password arrives in MYSQL_PWD. Names are read one per line, so the client
                # escapes a newline in one as \\n (batch mode without -r) and unesc restores it. A statement
                # carries names the instance's users chose, so the client reads it in binary mode, with its
                # client commands off, as the restore does.
                set -ef
                C="$1"; D="$2"; U="$3"; FLAGS="$4"; ACCOUNT_CLAUSE="$5"; ROLE_FILTER="$6"
                SQL() { "$C" --binary-mode -h127.0.0.1 --protocol=TCP -u"$U" -N -B -r -e "$1"; }
                NAMES() { "$C" --binary-mode -h127.0.0.1 --protocol=TCP -u"$U" -N -B -e "$1"; }
                # Sets R to the name in $1 with its escapes undone; the dot keeps a trailing newline.
                unesc() { R=$(printf '%b.' "$1"); R=${R%.}; }
                # Exit 2: the server does not accept the master user over TCP yet. Past this point a
                # failure exits 1, even mysqldump's own exit 2, so it is not retried as one.
                SQL "SELECT 1" >/dev/null 2>&1 || exit 2
                trap 'rc=$?; if [ "$rc" = 2 ]; then exit 1; fi' EXIT
                DBS=$(NAMES "SELECT schema_name FROM information_schema.schemata WHERE schema_name NOT IN \\
                  ('mysql','sys','performance_schema','information_schema')")
                set --
                while IFS= read -r db; do
                  if [ -n "$db" ]; then unesc "$db"; set -- "$@" "$R"; fi
                done <<EOF
                $DBS
                EOF
                if [ $# -gt 0 ]; then
                  # shellcheck disable=SC2086
                  "$D" -h127.0.0.1 --protocol=TCP -u"$U" --routines --events --triggers \\
                    --single-transaction --hex-blob --no-tablespaces $FLAGS --databases "$@"
                fi
                ROLES=$(NAMES "SELECT QUOTE(user) FROM mysql.user WHERE $ROLE_FILTER")
                ACCOUNTS=$(NAMES "SELECT CONCAT(QUOTE(user),'@',QUOTE(host)) FROM mysql.user WHERE user NOT IN \\
                  ('','root','mysql.sys','mysql.session','mysql.infoschema','mariadb.sys','healthcheck','PUBLIC') $ACCOUNT_CLAUSE")
                # Every role and account is created before any grant, which can name a role.
                while IFS= read -r role; do
                  if [ -n "$role" ]; then unesc "$role"; echo "CREATE ROLE IF NOT EXISTS $R;"; fi
                done <<EOF
                $ROLES
                EOF
                while IFS= read -r acct; do
                  if [ -n "$acct" ]; then
                    unesc "$acct"; acct=$R
                    # MySQL prints a binary password hash as hex only when asked; MariaDB has no such setting.
                    stmt=$(SQL "SET SESSION print_identified_with_as_hex = ON; SHOW CREATE USER $acct" 2>/dev/null \\
                           || SQL "SHOW CREATE USER $acct")
                    echo "$stmt;" | sed 's/^CREATE USER /CREATE USER IF NOT EXISTS /'
                  fi
                done <<EOF
                $ACCOUNTS
                EOF
                while IFS= read -r grantee; do
                  # Batch mode without -r prints each statement on one line (a newline in a name is \\n), so one row is
                  # one statement whatever a name contains; %b undoes the escapes.
                  if [ -n "$grantee" ]; then unesc "$grantee"; NAMES "SHOW GRANTS FOR $R" | while IFS= read -r g; do printf '%b;\\n' "$g"; done; fi
                done <<EOF
                $ROLES
                $ACCOUNTS
                EOF
                echo "FLUSH PRIVILEGES;"
                """;
    }

    static String mysqlRestoreScript() {
        return """
                #!/bin/sh
                # usage: restore.sh <client> <user>; the password arrives in MYSQL_PWD.
                C="$1"; U="$2"
                # The dump holds every schema and account; leave none behind for FILE-privileged readers.
                # Exit 2 means the server is not up: the caller retries, and needs the dump.
                trap 'rc=$?; [ "$rc" = 2 ] || rm -f /tmp/dump.sql' EXIT
                "$C" -h127.0.0.1 --protocol=TCP -u"$U" -e "SELECT 1" >/dev/null 2>&1 || exit 2
                # The replay runs in binary mode, which every MySQL (5.6.3) and MariaDB (10.0) client has:
                # for input it reads from a file or a pipe, every client command but DELIMITER and \\C (and
                # MariaDB's \\-, which turns its sandbox on) is off, so a line such as \\! is refused as an
                # unknown command, or sent to the server as SQL, rather than run in the container. A client
                # without the option fails the restore here.
                "$C" --binary-mode -h127.0.0.1 --protocol=TCP -u"$U" < /tmp/dump.sql || exit 1
                """;
    }

    /**
     * Gives a restored database the name a point in time restore asked for. {@code from} is the
     * database the source's dump brought over: its DBName, or the master user's name when it had
     * none, which is how the image names its default database. The rename runs connected to
     * template1, so it also works when {@code from} is {@code postgres}.
     */
    public void renamePostgresDatabase(String containerId, String masterUsername, String from, String to) {
        String effectiveUser = postgresSuperuser(containerId, masterUsername);
        String sql = "ALTER DATABASE " + quotePostgresIdentifier(from) + " RENAME TO " + quotePostgresIdentifier(to);
        String[] cmd = {"psql", "-v", "ON_ERROR_STOP=1", "-U", effectiveUser, "-d", "template1", "-c", sql};
        try (Lease _ = holdContainer(containerId)) {
            ContainerExec.Result result = execInContainer(containerId, cmd, 60);
            if (result.exitCode() != 0) {
                throw new RuntimeException("Renaming database " + from + " to " + to + " failed with exit code "
                        + result.exitCode() + ": " + result.stderr());
            }
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("Failed to rename database " + from + " to " + to, e);
        }
    }

    /** A PostgreSQL quoted identifier: wrapped in double quotes, with each embedded one doubled. */
    static String quotePostgresIdentifier(String name) {
        return "\"" + name.replace("\"", "\"\"") + "\"";
    }

    static String postgresRestoreScript() {
        return postgresRestoreScript(postgresIamRoleInitSql());
    }

    /**
     * The restore script, run as the backend's superuser, ending with {@code closingSql}, a psql script run once
     * the dump is replayed.
     */
    static String postgresRestoreScript(String closingSql) {
        return """
                #!/bin/sh
                set -e
                USER="$1"
                # The dump holds every database; leave none behind. Exit 2 means the server is not up:
                # the caller retries, and needs it.
                trap 'rc=$?; [ "$rc" = 2 ] || rm -f /tmp/dump.sql /tmp/dump_filtered.sql /tmp/database-functions.sql' EXIT

                # Drop every database but postgres, template0 and template1, including template
                # databases an image creates at startup (PostGIS's template_postgis), which the dump
                # creates again. Terminate target connections (including pg_cron workers).
                psql -v ON_ERROR_STOP=1 -U "$USER" -d postgres -tAc \\
                  "SELECT datname FROM pg_database WHERE datname NOT IN ('postgres', 'template0', 'template1')" \\
                  | while read -r db; do
                      [ -z "$db" ] && continue
                      psql -v ON_ERROR_STOP=1 -U "$USER" -d postgres -c "ALTER DATABASE \\"$db\\" IS_TEMPLATE false"
                      psql -v ON_ERROR_STOP=1 -U "$USER" -d postgres -c "DROP DATABASE IF EXISTS \\"$db\\" WITH (FORCE)"
                    done

                cat > /tmp/database-functions.sql <<'SQL'
                """ + postgresDatabaseFunctionsSql() + """
                SQL

                # Exclude the master user CREATE ROLE statement to avoid conflicts during restore, and install
                # Floci's database functions in each database the dump connects to
                sed -e "s/^CREATE ROLE \\\"\\?$USER\\\"\\?.*;/-- &/" /tmp/dump.sql \\
                  | awk '{ print } /^\\\\connect / { print "\\\\i /tmp/database-functions.sql" }' > /tmp/dump_filtered.sql
                mv /tmp/dump_filtered.sql /tmp/dump.sql
                chmod 600 /tmp/dump.sql

                # The databases kept above may belong to a role dropped below, as postgres and template1
                # belong to the master user of an instance initialized as rdsadmin
                psql -v ON_ERROR_STOP=1 -U "$USER" -d postgres -c "ALTER DATABASE postgres OWNER TO CURRENT_USER"
                psql -v ON_ERROR_STOP=1 -U "$USER" -d postgres -c "ALTER DATABASE template1 OWNER TO CURRENT_USER"

                # Drop all non-current-user, non-system roles
                psql -v ON_ERROR_STOP=1 -U "$USER" -d postgres -tAc \\
                  "SELECT rolname FROM pg_roles WHERE rolname <> current_user AND rolname NOT LIKE 'pg_%'" \\
                  | while read -r role; do
                      [ -z "$role" ] && continue
                      psql -v ON_ERROR_STOP=1 -U "$USER" -d postgres -c "DROP ROLE IF EXISTS \\"$role\\""
                    done

                # Replay the dump connected to postgres
                psql -v ON_ERROR_STOP=1 -U "$USER" -d postgres -f /tmp/dump.sql

                # What a dump does not bring back: the predefined roles of a dump taken before Floci created
                # them, and in an instance initialized as rdsadmin the roles and ownership RDS gives it
                psql -v ON_ERROR_STOP=1 -U "$USER" -d postgres <<'SQL'
                """ + closingSql + "SQL\n";
    }

    private static void addTarEntry(
            TarArchiveOutputStream tar,
            String name, String content) throws IOException {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        TarArchiveEntry entry =
                new TarArchiveEntry(name);
        entry.setSize(bytes.length);
        // The dump holds every schema; only root, who restores it, may read it.
        entry.setMode(name.endsWith(".sql") ? 0600 : 0755);
        tar.putArchiveEntry(entry);
        tar.write(bytes);
        tar.closeArchiveEntry();
    }

    ContainerExec.Result execInContainer(String containerId, String[] cmd, int timeoutSeconds) {
        return execInContainer(containerId, cmd, List.of(), timeoutSeconds);
    }

    ContainerExec.Result execInContainer(String containerId, String[] cmd, List<String> env, int timeoutSeconds) {
        return ContainerExec.run(lifecycleManager.getDockerClient(), containerId, cmd, env, timeoutSeconds);
    }

    public void removeVolume(String instanceId, String volumeId) {
        removeVolume(instanceId, instanceId,
                ContainerStorageHelper.resourceName(config, "rds", volumeId, instanceId));
    }

    public void removeVolume(
            String runtimeId, String containerStorageResourceId, String dockerVolumeName) {
        if (ContainerStorageHelper.isNamedVolumeMode(config)) {
            requireSafeStorageComponent(
                    containerStorageResourceId, "container storage resource ID");
            String exactVolumeName = requireSafeStorageComponent(
                    dockerVolumeName, "Docker volume name");
            String key = "volume:" + exactVolumeName;
            String owner = activeStorageOwners.get(key);
            if (owner != null) {
                throw new IllegalStateException(
                        "Refusing to remove active RDS storage " + exactVolumeName
                                + ", owned by " + owner);
            }
            ContainerStorageHelper.removeNamedVolumeStrict(
                    config, lifecycleManager, exactVolumeName);
        }
        // host-path mode: host directories are not removed automatically
    }

    private String storageKey(String storageResourceId, String exactVolumeName) {
        if (ContainerStorageHelper.isNamedVolumeMode(config)) {
            return "volume:" + exactVolumeName;
        }
        Path hostPath = ContainerStorageHelper.hostResourcePath(
                config, "rds", storageResourceId).toAbsolutePath().normalize();
        return "path:" + hostPath;
    }

    private void claimStorage(String storageKey, String runtimeId) {
        String existingOwner = activeStorageOwners.putIfAbsent(storageKey, runtimeId);
        if (existingOwner != null && !existingOwner.equals(runtimeId)) {
            throw new IllegalStateException(
                    "RDS storage " + storageKey + " is already owned by " + existingOwner);
        }
    }

    private void releaseOwnership(String storageKey, String containerKey, String runtimeId) {
        if (storageKey != null) {
            activeStorageOwners.remove(storageKey, runtimeId);
        }
        if (containerKey != null) {
            activeStorageOwners.remove(containerKey, runtimeId);
        }
        claimedRuntimes.remove(runtimeId);
        cleanupPending.remove(runtimeId);
        preCreateCleanupPending.remove(runtimeId);
    }

    private static String requireSafeStorageComponent(String value, String label) {
        if (value == null || value.isBlank()
                || ".".equals(value) || "..".equals(value)
                || !SAFE_STORAGE_COMPONENT.matcher(value).matches()) {
            throw new IllegalArgumentException("Invalid " + label + ": " + value);
        }
        return value;
    }

    static List<String> buildEnvVars(DatabaseEngine engine, String masterUsername,
                                     String masterPassword, String dbName) {
        String effectiveUser = (masterUsername != null && !masterUsername.isBlank()) ? masterUsername : "postgres";
        String effectiveDb = (dbName != null && !dbName.isBlank()) ? dbName : effectiveUser;

        List<String> envs = new ArrayList<>();
        switch (engine) {
            case POSTGRES -> {
                // Initialized as rdsadmin, whose password Floci sets again on every start; the master user is
                // created by the init script installPostgresMasterInitScript adds.
                boolean adminBootstrap = bootstrapsAsAdminRole(masterUsername);
                envs.add("POSTGRES_USER=" + (adminBootstrap ? POSTGRES_ADMIN_ROLE : effectiveUser));
                envs.add("POSTGRES_PASSWORD=" + (adminBootstrap ? randomPostgresPassword() : masterPassword));
                envs.add("POSTGRES_DB=" + effectiveDb);
                envs.add("POSTGRES_HOST_AUTH_METHOD=md5");
            }
            case MYSQL -> {
                envs.add("MYSQL_ROOT_PASSWORD=" + masterPassword);
                if (!"root".equals(effectiveUser)) {
                    envs.add("MYSQL_USER=" + effectiveUser);
                    envs.add("MYSQL_PASSWORD=" + masterPassword);
                }
                envs.add("MYSQL_DATABASE=" + effectiveDb);
            }
            case MARIADB -> {
                envs.add("MARIADB_ROOT_PASSWORD=" + masterPassword);
                if (!"root".equals(effectiveUser)) {
                    envs.add("MARIADB_USER=" + effectiveUser);
                    envs.add("MARIADB_PASSWORD=" + masterPassword);
                }
                envs.add("MARIADB_DATABASE=" + effectiveDb);
            }
            case SQLSERVER -> {
                envs.add("ACCEPT_EULA=Y");
                envs.add("MSSQL_SA_PASSWORD=" + masterPassword);
            }
        }
        return envs;
    }

    static List<String> buildContainerCmd(DatabaseEngine engine, String image) {
        return buildContainerCmd(engine, image, Map.of());
    }

    /**
     * The server options for an engine, with a parameter group's overrides ahead of the options
     * Floci needs, so a group cannot take away the authentication plugin the proxy relies on.
     */
    static List<String> buildContainerCmd(
            DatabaseEngine engine, String image, Map<String, String> engineParameters) {
        List<String> cmd = new ArrayList<>(engineParameterOptions(engine, engineParameters));
        cmd.addAll(authenticationOptions(engine, image));
        return cmd;
    }

    /**
     * A parameter group's overrides as server options. PostgreSQL takes only
     * {@code rds.logical_replication}, whose value of 1 becomes {@code wal_level=logical}; its
     * other values, and SQL Server's, give no options. For MySQL or MariaDB each
     * override takes the {@code --loose-} prefix, so a parameter only Aurora or RDS knows (or one
     * an older server does not have) is skipped with a warning instead of stopping the server. A
     * value that is a formula, such as {@code {DBInstanceClassMemory*3/4}}, is worked out by AWS
     * from the instance class and is left to the server's default, as are the parameters that
     * decide where the server listens and keeps its data, which Floci controls, and the ones that
     * would lock Floci's proxy out. {@code time_zone} is set through {@code --default-time-zone}, and
     * Aurora's {@code binlog_format=OFF}, which turns binary logging off, through
     * {@code --skip-log-bin}.
     */
    public static List<String> engineParameterOptions(
            DatabaseEngine engine, Map<String, String> engineParameters) {
        if (engine == DatabaseEngine.POSTGRES && engineParameters != null
                && "1".equals(engineParameters.get("rds.logical_replication"))) {
            return List.of("-c", "wal_level=logical");
        }
        if (engineParameters == null || engineParameters.isEmpty()
                || (engine != DatabaseEngine.MYSQL && engine != DatabaseEngine.MARIADB)) {
            return List.of();
        }
        List<String> options = new ArrayList<>();
        for (Map.Entry<String, String> parameter : new TreeMap<>(engineParameters).entrySet()) {
            String name = parameter.getKey();
            String value = parameter.getValue();
            if (name == null || value == null || !MYSQL_PARAMETER_NAME.matcher(name).matches()
                    || value.contains("{")) {
                continue;
            }
            String normalizedName = name.replace('-', '_').toLowerCase(Locale.ROOT);
            if (FLOCI_CONTROLLED_MYSQL_PARAMETERS.contains(normalizedName)) {
                continue;
            }
            if (normalizedName.equals("binlog_format") && value.equalsIgnoreCase("OFF")) {
                options.add("--skip-log-bin");
                continue;
            }
            options.add("--loose-" + MYSQL_OPTION_NAMES.getOrDefault(normalizedName, name) + "=" + value);
        }
        return options;
    }

    private static List<String> authenticationOptions(DatabaseEngine engine, String image) {
        // Keep the backend handshake on mysql_native_password so the transparent proxy can
        // validate the client scramble. MySQL 8.4 removed default-authentication-plugin and
        // requires the native plugin to be enabled separately before selecting it as the default.
        // Indeterminate tags and MySQL 9+ use the server default, which the proxy also supports.
        return switch (engine) {
            case MYSQL -> {
                Optional<MySqlVersion> version = mysqlImageVersion(image);
                if (version.isEmpty() || version.get().major() >= 9) {
                    yield List.of();
                }
                yield version.get().major() == 8 && version.get().minor() >= 4
                        ? List.of(
                                "--mysql-native-password=ON",
                                "--authentication-policy=mysql_native_password")
                        : List.of("--default-authentication-plugin=mysql_native_password");
            }
            case POSTGRES, MARIADB, SQLSERVER -> List.of();
        };
    }

    private static Optional<MySqlVersion> mysqlImageVersion(String image) {
        if (image == null || image.isBlank()) {
            return Optional.empty();
        }
        String reference = image;
        int digestSeparator = reference.indexOf('@');
        if (digestSeparator >= 0) {
            reference = reference.substring(0, digestSeparator);
        }
        int slashSeparator = reference.lastIndexOf('/');
        int tagSeparator = reference.lastIndexOf(':');
        if (tagSeparator < slashSeparator || tagSeparator == reference.length() - 1) {
            return Optional.empty();
        }
        String tag = reference.substring(tagSeparator + 1);
        int dot = tag.indexOf('.');
        if (dot <= 0 || dot == tag.length() - 1) {
            return Optional.empty();
        }
        int minorEnd = dot + 1;
        while (minorEnd < tag.length() && Character.isDigit(tag.charAt(minorEnd))) {
            minorEnd++;
        }
        if (minorEnd == dot + 1) {
            return Optional.empty();
        }
        try {
            int major = Integer.parseInt(tag.substring(0, dot));
            int minor = Integer.parseInt(tag.substring(dot + 1, minorEnd));
            return Optional.of(new MySqlVersion(major, minor));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }

    private record MySqlVersion(int major, int minor) {
    }
}
