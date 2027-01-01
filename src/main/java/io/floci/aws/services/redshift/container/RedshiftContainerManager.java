package io.floci.aws.services.redshift.container;

import com.github.dockerjava.api.exception.NotModifiedException;
import com.github.dockerjava.api.model.Container;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.ExecInput;
import io.floci.aws.services.redshift.model.Cluster;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.ContainerExec;
import io.floci.core.docker.RetryingTarCopier;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.jboss.logging.Logger;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

@ApplicationScoped
public class RedshiftContainerManager {

    private static final Logger LOG = Logger.getLogger(RedshiftContainerManager.class);
    private static final String DEFAULT_DATABASE = "dev";
    static final int DEFAULT_MAX_CONNECTIONS = 500;
    static final int LARGE_CLUSTER_MAX_CONNECTIONS = 2000;
    private static final long READINESS_TIMEOUT_SECONDS = 60;
    private static final long READINESS_POLL_MILLIS = 200;

    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final ContainerLogStreamer logStreamer;
    private final ContainerDetector containerDetector;
    private final EmulatorConfig config;
    private final long retryBackoffMillis;
    private final Map<String, RedshiftContainerHandle> containers = new ConcurrentHashMap<>();
    private final Map<String, String> adoptedContainers = new ConcurrentHashMap<>();

    @Inject
    public RedshiftContainerManager(ContainerBuilder containerBuilder,
                                    ContainerLifecycleManager lifecycleManager,
                                    ContainerLogStreamer logStreamer,
                                    ContainerDetector containerDetector,
                                    EmulatorConfig config) {
        this(containerBuilder, lifecycleManager, logStreamer, containerDetector, config,
                RetryingTarCopier.DEFAULT_BACKOFF_MS);
    }

    RedshiftContainerManager(ContainerBuilder containerBuilder,
                             ContainerLifecycleManager lifecycleManager,
                             ContainerLogStreamer logStreamer,
                             ContainerDetector containerDetector,
                             EmulatorConfig config, long retryBackoffMillis) {
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.logStreamer = logStreamer;
        this.containerDetector = containerDetector;
        this.config = config;
        this.retryBackoffMillis = retryBackoffMillis;
    }

    public RedshiftContainerHandle start(String accountId, String clusterIdentifier, String masterUsername, String masterPassword) {
        return start(accountId, clusterIdentifier, masterUsername, masterPassword, DEFAULT_DATABASE, null);
    }

    /** Starts the container with {@code databaseName} as its one database, instead of the default {@code dev}. */
    public RedshiftContainerHandle start(String accountId, String clusterIdentifier, String masterUsername,
                                         String masterPassword, String databaseName) {
        return start(accountId, clusterIdentifier, masterUsername, masterPassword, databaseName, null);
    }

    public RedshiftContainerHandle start(String accountId, String clusterIdentifier, String masterUsername,
                                         String masterPassword, String databaseName, String nodeType) {
        String image = config.services().redshift().imageVersion();
        String containerName = containerName(accountId, clusterIdentifier);
        // Only the current name: adoptOrStart does not look for legacy-named survivors.
        stop(accountId, clusterIdentifier);

        String effectiveDb = (databaseName != null && !databaseName.isBlank()) ? databaseName : DEFAULT_DATABASE;
        List<String> envVars = List.of(
                "POSTGRES_USER=" + masterUsername,
                "POSTGRES_PASSWORD=" + masterPassword,
                "POSTGRES_DB=" + effectiveDb
        );

        int maxConnections = maxConnections(clusterIdentifier, nodeType);
        ContainerBuilder.Builder specBuilder = containerBuilder.newContainer(image)
                .withName(containerName)
                .withEnv(envVars)
                .withCmd(List.of("postgres", "-c", "allow_system_table_mods=on", "-c", "max_connections=" + maxConnections))
                .withDockerNetwork(config.services().redshift().dockerNetwork())
                .withLogRotation()
                .withPushedLogs()
                .withLabels(ContainerStorageHelper.resourceIdentityLabels("redshift", clusterIdentifier, accountId, null));

        int enginePort = 5432; // Default postgres port
        if (!containerDetector.isRunningInContainer()) {
            specBuilder.withDynamicPort(enginePort);
        } else {
            specBuilder.withExposedPort(enginePort);
        }

        ContainerSpec spec = specBuilder.build();
        ContainerInfo info = lifecycleManager.createAndStartEphemeral(spec);
        return initializeAndRegisterHandle(info, accountId, clusterIdentifier, masterUsername, containerName, enginePort,
                effectiveDb, true, false);
    }

    /**
     * Starts a cluster's container the same way {@link #start}, except that a container
     * already running under this cluster's name (e.g. Floci's own process restarted but
     * Docker did not) is adopted instead of destroyed and recreated. The image's anonymous
     * volume is not reattached on recreation, so a blind recreate would discard the cluster's data;
     * adopting preserves it whenever the physical container survived. If no such container
     * exists (first start, or the container itself was removed), this falls back to
     * {@link #start}, and in that case the previous data is unrecoverable, matching this
     * project's decision not to provision reusable named volumes for Redshift containers.
     */
    public RedshiftContainerHandle adoptOrStart(String accountId, String clusterIdentifier, String masterUsername, String masterPassword) {
        return adoptOrStart(accountId, clusterIdentifier, masterUsername, masterPassword, DEFAULT_DATABASE, null);
    }

    /** As {@link #adoptOrStart(String, String, String, String)} for a container whose database is not {@code dev}. */
    public RedshiftContainerHandle adoptOrStart(String accountId, String clusterIdentifier, String masterUsername,
                                                String masterPassword, String databaseName) {
        return adoptOrStart(accountId, clusterIdentifier, masterUsername, masterPassword, databaseName, null);
    }

    public RedshiftContainerHandle adoptOrStart(String accountId, String clusterIdentifier, String masterUsername,
                                                String masterPassword, String databaseName, String nodeType) {
        String containerName = containerName(accountId, clusterIdentifier);
        Optional<Container> existing = lifecycleManager.findByName(containerName);
        if (existing.isEmpty()) {
            LOG.warnv("No surviving container for cluster {0}; starting a fresh empty one: the previous"
                    + " contents are not recoverable (no reusable named volume backs Redshift containers)", clusterIdentifier);
            return start(accountId, clusterIdentifier, masterUsername, masterPassword, databaseName, nodeType);
        }

        return adoptExisting(accountId, clusterIdentifier, masterUsername, databaseName, existing.get(), true);
    }

    /** Stops PostgreSQL without removing its container or data volume. Docker failures propagate. */
    public void pause(String accountId, String clusterIdentifier) {
        String key = containerKey(accountId, clusterIdentifier);
        RedshiftContainerHandle handle = containers.get(key);
        String id = handle == null ? containerName(accountId, clusterIdentifier) : handle.getContainerId();
        try {
            lifecycleManager.getDockerClient().stopContainerCmd(id).withTimeout(30).exec();
        } catch (NotModifiedException alreadyStopped) {
            LOG.debugv("Redshift container {0} was already stopped", id);
        }
        if (handle != null && handle.getLogStream() != null) {
            lifecycleManager.closeLogStreamAfterContainerStop(handle.getLogStream());
            handle.setLogStream(null);
        }
        containers.remove(key);
    }

    /** Resumes only the existing data-bearing container; never creates an empty replacement. */
    public RedshiftContainerHandle resume(String accountId, String clusterIdentifier,
                                           String masterUsername, String databaseName) {
        Container existing = lifecycleManager.findByName(containerName(accountId, clusterIdentifier))
                .orElseThrow(() -> new AwsException("InvalidClusterState",
                        "The paused container for cluster " + clusterIdentifier + " no longer exists", 400));
        return adoptExisting(accountId, clusterIdentifier, masterUsername, databaseName, existing, false);
    }

    private RedshiftContainerHandle adoptExisting(String accountId, String clusterIdentifier,
                                                   String masterUsername, String databaseName, Container existing,
                                                   boolean bootstrap) {
        String containerName = containerName(accountId, clusterIdentifier);
        String effectiveDb = (databaseName != null && !databaseName.isBlank()) ? databaseName : DEFAULT_DATABASE;
        adoptedContainers.put(containerKey(accountId, clusterIdentifier), existing.getId());
        LOG.infov("Adopting existing container {0} for cluster {1} to avoid discarding its data",
                containerName, clusterIdentifier);
        int enginePort = 5432;
        ContainerInfo info = lifecycleManager.adopt(existing.getId(), List.of(enginePort),
                containerBuilder.resolveDockerNetwork(config.services().redshift().dockerNetwork()));
        return initializeAndRegisterHandle(info, accountId, clusterIdentifier, masterUsername, containerName, enginePort,
                effectiveDb, bootstrap, true);
    }

    static int maxConnections(String clusterIdentifier, String nodeType) {
        return maxConnectionsForNodeType(nodeType);
    }

    static int maxConnectionsForNodeType(String nodeType) {
        if (nodeType == null || nodeType.isBlank()) {
            return DEFAULT_MAX_CONNECTIONS;
        }
        String normalized = nodeType.toLowerCase().trim();
        if (normalized.startsWith("ra3") || normalized.startsWith("rg")
                || normalized.endsWith("8xlarge") || normalized.endsWith("16xlarge")
                || normalized.equals("serverless")) {
            return LARGE_CLUSTER_MAX_CONNECTIONS;
        }
        return DEFAULT_MAX_CONNECTIONS;
    }

    private RedshiftContainerHandle initializeAndRegisterHandle(
            ContainerInfo info,
            String accountId,
            String clusterIdentifier,
            String masterUsername,
            String containerName,
            int enginePort,
            String databaseName, boolean bootstrap, boolean migrateExisting) {
        EndpointInfo endpoint = info.getEndpoint(enginePort);
        RedshiftContainerHandle handle = new RedshiftContainerHandle(
                info.containerId(), clusterIdentifier, endpoint.host(), endpoint.port());

        try {
            Closeable stream = logStreamer.attachPolled(
                    info.containerId(),
                    "/floci/redshift",
                    clusterIdentifier,
                    config.defaultRegion(),
                    "redshift:" + clusterIdentifier);
            handle.setLogStream(stream);
        } catch (Exception e) {
            LOG.warnv("Failed to stream logs for {0}", containerName);
        }

        try {
            waitForReady(containerName, info.containerId(), masterUsername, databaseName);
            if (bootstrap) {
                bootstrapCatalog(info.containerId(), masterUsername, databaseName);
            }
            if (migrateExisting) {
                Set<String> alreadyBootstrapped = bootstrap
                        ? ("template1".equals(databaseName) ? Set.of("template1") : Set.of("template1", databaseName))
                        : Set.of();
                migrateDatePartFunctions(info.containerId(), masterUsername, databaseName, alreadyBootstrapped);
            }
        } catch (RuntimeException e) {
            containers.put(containerKey(accountId, clusterIdentifier), handle);
            throw e;
        }
        containers.put(containerKey(accountId, clusterIdentifier), handle);
        return handle;
    }

    public void stop(String accountId, String clusterIdentifier) {
        String key = containerKey(accountId, clusterIdentifier);
        RedshiftContainerHandle handle = containers.get(key);
        String adoptedId = adoptedContainers.get(key);
        String containerId = handle == null
                ? adoptedContainers.getOrDefault(key, containerName(accountId, clusterIdentifier)) : handle.getContainerId();
        if (handle != null) {
            lifecycleManager.readLogBeforeRemoval(handle.getLogStream());
        }
        lifecycleManager.removeIfExistsStrict(containerId, true);
        releaseHandle(key, handle);
        if (containerId.equals(adoptedId)) {
            adoptedContainers.remove(key, adoptedId);
        }
    }

    /** Rolls back startup without destroying a container that survived an earlier process. */
    public void rollbackStartup(String accountId, String clusterIdentifier) {
        String key = containerKey(accountId, clusterIdentifier);
        String adoptedId = adoptedContainers.get(key);
        if (adoptedId == null) {
            stop(accountId, clusterIdentifier);
            return;
        }
        RedshiftContainerHandle handle = containers.get(key);
        if (handle != null && adoptedId.equals(handle.getContainerId())) {
            releaseHandle(key, handle);
        }
    }

    private void releaseHandle(String key, RedshiftContainerHandle handle) {
        if (handle != null) {
            Closeable stream = handle.getLogStream();
            if (stream != null) {
                try {
                    stream.close();
                } catch (Exception e) {
                    throw new IllegalStateException("Failed to close logs for Redshift container " + handle.getContainerId(), e);
                }
            }
            containers.remove(key, handle);
        }
    }

    public Optional<RedshiftContainerHandle> getContainer(String accountId, String clusterIdentifier) {
        return Optional.ofNullable(containers.get(containerKey(accountId, clusterIdentifier)));
    }

    /** Distinguishes clusters that share an identifier across accounts, e.g. for the in-memory map key and Docker container name. */
    private static String containerKey(String accountId, String clusterIdentifier) {
        return accountId + "/" + clusterIdentifier;
    }

    private String containerName(String accountId, String clusterIdentifier) {
        return ContainerStorageHelper.dockerName(config, "redshift-" + accountId + "-" + clusterIdentifier);
    }

    private RedshiftContainerHandle requireHandle(String accountId, String clusterIdentifier) {
        RedshiftContainerHandle handle = containers.get(containerKey(accountId, clusterIdentifier));
        if (handle == null) {
            throw new AwsException("ClusterNotFound", "Cluster container for " + clusterIdentifier + " not found", 404);
        }
        return handle;
    }

    private static String userOrDefault(String username) {
        return (username != null && !username.isBlank()) ? username : "postgres";
    }

    private static String databaseOrDefault(String dbname) {
        return (dbname != null && !dbname.isBlank()) ? dbname : DEFAULT_DATABASE;
    }

    /** Schema {@code bootstrap-catalog.sql} owns; the catalog views read it, so snapshots leave it alone. */
    public static final String BOOTSTRAP_SCHEMA = "floci_internal";

    public void takeSnapshot(String accountId, String clusterIdentifier, String username, String dbname, Path outputFile) {
        takeSnapshot(accountId, clusterIdentifier, username, dbname, outputFile, false);
    }

    /**
     * Dumps the database with pg_dump. With {@code skipBootstrapSchema} the {@link #BOOTSTRAP_SCHEMA}
     * is left out, which a dump meant to be replayed into a live, already bootstrapped container needs.
     */
    public void takeSnapshot(String accountId, String clusterIdentifier, String username, String dbname,
                             Path outputFile, boolean skipBootstrapSchema) {
        RedshiftContainerHandle handle = requireHandle(accountId, clusterIdentifier);

        String effectiveUser = userOrDefault(username);
        String effectiveDb = databaseOrDefault(dbname);

        String[] cmd = skipBootstrapSchema
                ? new String[]{"pg_dump", "-U", effectiveUser, "--exclude-schema=" + BOOTSTRAP_SCHEMA, effectiveDb,
                        "-f", "/tmp/dump.sql"}
                : new String[]{"pg_dump", "-U", effectiveUser, effectiveDb, "-f", "/tmp/dump.sql"};
        try {
            ContainerExec.Result result = execInContainer(handle.getContainerId(), cmd, 30);
            if (result.exitCode() != 0) {
                LOG.warnv("pg_dump failed for cluster {0} (exit {1}): {2}", clusterIdentifier, result.exitCode(), result.stderr());
                throw new AwsException("InternalFailure", "Failed to create snapshot for cluster " + clusterIdentifier + ": " + result.stderr(), 500);
            }

            try (InputStream in = lifecycleManager.getDockerClient().copyArchiveFromContainerCmd(handle.getContainerId(), "/tmp/dump.sql").exec();
                TarArchiveInputStream tar = new TarArchiveInputStream(in)) {
                tar.getNextTarEntry();
                Files.copy(tar, outputFile, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (AwsException e) {
            throw e;
        } catch (Exception e) {
            LOG.errorv(e, "Error executing pg_dump for cluster {0}", clusterIdentifier);
            throw new AwsException("InternalFailure", "Failed to execute pg_dump for cluster " + clusterIdentifier + ": " + e.getMessage(), 500);
        }
    }

    public void takeSnapshot(String accountId, String clusterIdentifier, String username, Path outputFile) {
        takeSnapshot(accountId, clusterIdentifier, username, "dev", outputFile);
    }

    public void alterUserPassword(String accountId, String clusterIdentifier, String username, String newPassword) {
        alterUserPassword(accountId, clusterIdentifier, username, newPassword, DEFAULT_DATABASE);
    }

    /** As the four-argument form, connecting to {@code databaseName} instead of {@code dev}. */
    public void alterUserPassword(String accountId, String clusterIdentifier, String username, String newPassword,
                                  String databaseName) {
        RedshiftContainerHandle handle = requireHandle(accountId, clusterIdentifier);
        String effectiveUser = userOrDefault(username);
        // Validate effectiveUser against safe SQL identifier pattern to prevent SQL injection.
        // psql runs every ;-separated statement of the script it reads, so a username like
        // "postgres; DROP TABLE ..." would run its own.
        if (!effectiveUser.matches("^[A-Za-z_][A-Za-z0-9_]*$")) {
            throw new AwsException("InvalidParameterValue", "Username must be a valid SQL identifier", 400);
        }
        // AWS ModifyCluster rejects ', ", \, / and @ in MasterUserPassword and enforces an
        // 8-64 length plus at least one uppercase, one lowercase and one digit, and we enforce
        // the same set for parity. The single-quote rejection is doubly load-bearing: the
        // password is spliced into a SQL literal here, so ' would also break that
        // literal, but it is AWS-correct regardless, so do not "fix" it away by escaping.
        if (newPassword != null) {
            for (char forbidden : new char[]{'\'', '"', '\\', '/', '@'}) {
                if (newPassword.indexOf(forbidden) >= 0) {
                    throw new AwsException("InvalidParameterValue",
                            "MasterUserPassword must not contain ', \", \\, / or @", 400);
                }
            }
            if (newPassword.length() < 8 || newPassword.length() > 64) {
                throw new AwsException("InvalidParameterValue",
                        "MasterUserPassword must be between 8 and 64 characters in length", 400);
            }
            if (!newPassword.matches(".*[A-Z].*") || !newPassword.matches(".*[a-z].*")
                    || !newPassword.matches(".*[0-9].*")) {
                throw new AwsException("InvalidParameterValue",
                        "MasterUserPassword must contain at least one uppercase letter, one lowercase letter and one number", 400);
            }
        }
        // The statement reaches psql through the exec's environment, which Docker does not record,
        // unlike the exec's command line.
        String sql = "ALTER USER " + effectiveUser + " PASSWORD '" + newPassword + "';";
        String[] cmd = ExecInput.command("psql", "-X", "-q", "-v", "ON_ERROR_STOP=1",
                "-U", effectiveUser, "-d", databaseName, "-f", "-");
        try {
            ContainerExec.Result result = execInContainer(handle.getContainerId(), cmd,
                    List.of(ExecInput.environment(sql)), 15);
            if (result.exitCode() != 0) {
                // Deliberately omit result.stderr() from the log and the exception: psql echoes
                // the failing ALTER USER statement, which contains the password literal.
                LOG.warnv("ALTER USER command failed for cluster {0} (exit {1})", clusterIdentifier, result.exitCode());
                throw new AwsException("InternalFailure", "Failed to change master password for cluster " + clusterIdentifier, 500);
            }
        } catch (AwsException e) {
            throw e;
        } catch (Exception e) {
            LOG.errorv(e, "Error changing master password for cluster {0}", clusterIdentifier);
            throw new AwsException("InternalFailure", "Failed to change master password for cluster " + clusterIdentifier + ": " + e.getMessage(), 500);
        }
    }

    public void createSnapshot(String accountId, Cluster cluster, Path outputFile) {
        if (cluster == null) {
            throw new AwsException("InvalidParameterValue", "Cluster cannot be null", 400);
        }
        takeSnapshot(accountId, cluster.getClusterIdentifier(), cluster.getMasterUsername(), "dev", outputFile);
    }

    public void restoreSnapshot(String accountId, String clusterIdentifier, String username, String dbname, Path sqlDumpFile) {
        restoreSnapshot(accountId, clusterIdentifier, username, dbname, sqlDumpFile, false);
    }

    /**
     * Replays the dump with psql. With {@code stopOnError} the first failing statement aborts the
     * replay and fails the call, instead of psql skipping it and exiting successfully.
     */
    public void restoreSnapshot(String accountId, String clusterIdentifier, String username, String dbname,
                                Path sqlDumpFile, boolean stopOnError) {
        RedshiftContainerHandle handle = requireHandle(accountId, clusterIdentifier);

        if (sqlDumpFile == null || !Files.exists(sqlDumpFile)) {
            LOG.infov("Empty snapshot dump for cluster {0}, skipping restore", clusterIdentifier);
            return;
        }

        String effectiveUser = userOrDefault(username);
        String effectiveDb = databaseOrDefault(dbname);
        String fileName = sqlDumpFile.getFileName().toString();

        try {
            RetryingTarCopier.copyHostResource(lifecycleManager.getDockerClient(), handle.getContainerId(),
                    "/tmp", sqlDumpFile.toString(), RetryingTarCopier.DEFAULT_MAX_ATTEMPTS, retryBackoffMillis);

            String[] cmd = stopOnError
                    ? new String[]{"psql", "-U", effectiveUser, "-d", effectiveDb, "-v", "ON_ERROR_STOP=1",
                            "-f", "/tmp/" + fileName}
                    : new String[]{"psql", "-U", effectiveUser, "-d", effectiveDb, "-f", "/tmp/" + fileName};
            ContainerExec.Result result = execInContainer(handle.getContainerId(), cmd, 60);
            if (result.exitCode() != 0) {
                LOG.warnv("psql restore failed for cluster {0} (exit {1}): {2}", clusterIdentifier, result.exitCode(), result.stderr());
                throw new AwsException("InternalFailure", "Failed to restore snapshot for cluster " + clusterIdentifier + ": " + result.stderr(), 500);
            }
        } catch (AwsException e) {
            throw e;
        } catch (Exception e) {
            LOG.errorv(e, "Error restoring snapshot for cluster {0}", clusterIdentifier);
            throw new AwsException("InternalFailure", "Failed to restore snapshot for cluster " + clusterIdentifier + ": " + e.getMessage(), 500);
        }
    }

    /** How long a table restore script may run before psql is killed; the exec timeout leaves it room to finish. */
    static final int TABLE_RESTORE_PSQL_SECONDS = 600;
    private static final int TABLE_RESTORE_EXEC_SECONDS = TABLE_RESTORE_PSQL_SECONDS + 30;

    /**
     * Replays a table restore script in one psql run and removes the copy of it from the container once psql
     * has ended, whichever way it ended. psql is killed by {@code timeout} on its own deadline, so a script that
     * is too slow ends before it commits instead of running on after the caller has reported a failure.
     */
    public void runTableRestoreScript(String accountId, String clusterIdentifier, String username, String dbname,
                                      Path script) {
        RedshiftContainerHandle handle = requireHandle(accountId, clusterIdentifier);
        String fileName = script.getFileName().toString();
        try {
            RetryingTarCopier.copyHostResource(lifecycleManager.getDockerClient(), handle.getContainerId(),
                    "/tmp", script.toString(), RetryingTarCopier.DEFAULT_MAX_ATTEMPTS, retryBackoffMillis);
            String[] cmd = {"sh", "-c", "timeout -s KILL " + TABLE_RESTORE_PSQL_SECONDS
                    + " psql -U \"$1\" -d \"$2\" -v ON_ERROR_STOP=1 -f \"$3\"; status=$?; rm -f \"$3\"; exit $status",
                    "sh", userOrDefault(username), databaseOrDefault(dbname), "/tmp/" + fileName};
            ContainerExec.Result result = execInContainer(handle.getContainerId(), cmd, TABLE_RESTORE_EXEC_SECONDS);
            if (result.timedOut() || result.exitCode() == 137) {
                throw new AwsException("InternalFailure", "ERROR:  the restore ran longer than "
                        + TABLE_RESTORE_PSQL_SECONDS + " seconds and was stopped", 500);
            }
            if (result.exitCode() != 0) {
                LOG.warnv("Table restore failed in cluster {0} (exit {1}): {2}", clusterIdentifier,
                        result.exitCode(), result.stderr());
                throw new AwsException("InternalFailure", result.stderr(), 500);
            }
        } catch (AwsException e) {
            throw e;
        } catch (Exception e) {
            LOG.errorv(e, "Error restoring a table in cluster {0}", clusterIdentifier);
            throw new AwsException("InternalFailure", "Failed to restore a table in cluster " + clusterIdentifier + ": "
                    + e.getMessage(), 500);
        }
    }

    private static final String DROP_USER_SCHEMAS_SQL = "DO $$ DECLARE s text; BEGIN "
            + "PERFORM lo_unlink(oid) FROM pg_largeobject_metadata; "
            + "FOR s IN SELECT nspname FROM pg_namespace WHERE nspname NOT IN ('pg_catalog', 'information_schema') "
            + "AND nspname <> '" + BOOTSTRAP_SCHEMA + "' AND nspname NOT LIKE 'pg\\_%' LOOP EXECUTE format('DROP SCHEMA %I CASCADE', s); END LOOP; "
            + "CREATE SCHEMA public; END $$;";

    /**
     * Drops every large object and every user schema except the bootstrap one, and recreates an
     * empty {@code public} one, so a following {@link #restoreSnapshot} replays into a clean
     * database rather than appending to what is already there.
     */
    public void resetUserSchemas(String accountId, String clusterIdentifier, String username, String dbname) {
        RedshiftContainerHandle handle = requireHandle(accountId, clusterIdentifier);
        String effectiveUser = userOrDefault(username);
        String effectiveDb = databaseOrDefault(dbname);
        String[] cmd = new String[]{"psql", "-U", effectiveUser, "-d", effectiveDb, "-c",
                DROP_USER_SCHEMAS_SQL};
        try {
            ContainerExec.Result result = execInContainer(handle.getContainerId(), cmd, 30);
            if (result.exitCode() != 0) {
                LOG.warnv("Schema reset failed for cluster {0} (exit {1}): {2}", clusterIdentifier,
                        result.exitCode(), result.stderr());
                throw new AwsException("InternalFailure", "Failed to reset the database of " + clusterIdentifier
                        + ": " + result.stderr(), 500);
            }
        } catch (AwsException e) {
            throw e;
        } catch (Exception e) {
            LOG.errorv(e, "Error resetting the database of cluster {0}", clusterIdentifier);
            throw new AwsException("InternalFailure", "Failed to reset the database of " + clusterIdentifier
                    + ": " + e.getMessage(), 500);
        }
    }

    public void restoreSnapshot(String accountId, String clusterIdentifier, String username, Path sqlDumpFile) {
        restoreSnapshot(accountId, clusterIdentifier, username, "dev", sqlDumpFile);
    }

    public void restoreSnapshot(String accountId, Cluster cluster, Path sqlDumpFile) {
        if (cluster == null) {
            throw new AwsException("InvalidParameterValue", "Cluster cannot be null", 400);
        }
        restoreSnapshot(accountId, cluster.getClusterIdentifier(), cluster.getMasterUsername(), "dev", sqlDumpFile);
    }

    private ContainerExec.Result execInContainer(String containerId, String[] cmd, int timeoutSeconds) {
        return execInContainer(containerId, cmd, List.of(), timeoutSeconds);
    }

    private ContainerExec.Result execInContainer(String containerId, String[] cmd, List<String> env,
                                                 int timeoutSeconds) {
        return ContainerExec.run(lifecycleManager.getDockerClient(), containerId, cmd, env, timeoutSeconds);
    }

    private void waitForReady(String containerName, String containerId, String username, String dbName) {
        String effectiveUser = userOrDefault(username);
        String[] cmd = {
                "psql",
                "-h", "127.0.0.1",
                "-v", "ON_ERROR_STOP=1",
                "-U", effectiveUser,
                "-d", dbName,
                "-c", "SELECT 1"
        };
        execUntilSuccess(containerName, containerId, cmd, "PostgreSQL readiness check");
    }

    private void execUntilSuccess(String containerName, String containerId, String[] cmd, String description) {
        String lastOutput = "";
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(READINESS_TIMEOUT_SECONDS);
        do {
            try {
                ContainerExec.Result result = execInContainer(containerId, cmd, 5);
                lastOutput = result.stderr();
                if (result.exitCode() == 0) {
                    LOG.infov("Initialized {0} in Redshift container {1}", description, containerName);
                    return;
                }
            } catch (Exception e) {
                lastOutput = e.getMessage();
            }
            try {
                TimeUnit.MILLISECONDS.sleep(READINESS_POLL_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted initializing " + description + " in " + containerName, e);
            }
        } while (System.nanoTime() < deadline);
        throw new IllegalStateException("Timed out initializing " + description + " in " + containerName + ": " + lastOutput);
    }

    /**
     * Bootstraps Redshift catalog and system views in the dev database so BI
     * and migration tooling can inspect metadata without relation-does-not-exist errors.
     */
    void bootstrapCatalog(String containerId, String username, String dbName) {
        String effectiveUser = userOrDefault(username);
        String effectiveDb = (dbName != null && !dbName.isBlank()) ? dbName : "dev";
        try (InputStream in = getClass().getResourceAsStream("/redshift/bootstrap-catalog.sql")) {
            if (in == null) {
                LOG.warnv("Redshift bootstrap-catalog.sql not found on classpath; skipping catalog seed for container {0}", containerId);
                return;
            }
            byte[] sqlBytes = in.readAllBytes();
            RetryingTarCopier.copyBytes(lifecycleManager.getDockerClient(), containerId, "/tmp",
                    "bootstrap-catalog.sql", sqlBytes, 0644,
                    RetryingTarCopier.DEFAULT_MAX_ATTEMPTS, retryBackoffMillis);

            List<String> targetDbs = effectiveDb.equals("template1")
                    ? List.of("template1")
                    : List.of("template1", effectiveDb);
            for (String db : targetDbs) {
                String[] cmd = new String[]{
                        "psql",
                        "-h", "127.0.0.1",
                        "-v", "ON_ERROR_STOP=1",
                        "-U", effectiveUser,
                        "-d", db,
                        "-f", "/tmp/bootstrap-catalog.sql"
                };
                ContainerExec.Result result = execInContainer(containerId, cmd, 30);
                if (result.exitCode() != 0) {
                    LOG.warnv("Redshift catalog bootstrap for {0} exited with code {1}: {2}", db, result.exitCode(), result.stderr());
                } else {
                    LOG.infov("Redshift catalog views bootstrapped successfully for {0} in container {1}", db, containerId);
                }
            }
        } catch (Exception e) {
            LOG.warnv(e, "Error bootstrapping Redshift catalog views for container {0}", containerId);
        }
    }

    private static final String PGDATE_PART_START = "-- floci:pgdate_part-start";
    private static final String PGDATE_PART_END = "-- floci:pgdate_part-end";

    static String datePartMigrationSql() {
        try (InputStream in = RedshiftContainerManager.class.getResourceAsStream("/redshift/bootstrap-catalog.sql")) {
            if (in == null) {
                return "";
            }
            String full = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            int start = full.indexOf(PGDATE_PART_START);
            int end = full.indexOf(PGDATE_PART_END);
            if (start < 0 || end <= start) {
                return "";
            }
            String body = full.substring(start + PGDATE_PART_START.length(), end).strip();
            return "CREATE SCHEMA IF NOT EXISTS floci_internal;\n"
                    + "GRANT USAGE ON SCHEMA floci_internal TO PUBLIC;\n"
                    + body;
        } catch (IOException e) {
            LOG.warnv(e, "Failed to read pgdate_part migration SQL from bootstrap-catalog.sql");
            return "";
        }
    }

    /**
     * Installs {@code pgdate_part} and its helpers in pre-existing databases (paused/resumed clusters,
     * adopted containers, and databases added earlier with {@code CREATE DATABASE}) without rerunning
     * the full catalog bootstrap.
     */
    void migrateDatePartFunctions(String containerId, String username, String dbName,
                                  Set<String> alreadyBootstrapped) {
        String migrationSql = datePartMigrationSql();
        if (migrationSql.isEmpty()) {
            return;
        }
        String effectiveUser = userOrDefault(username);
        String effectiveDb = databaseOrDefault(dbName);
        Set<String> targets = new LinkedHashSet<>();
        try {
            String[] listCmd = new String[]{
                    "psql",
                    "-h", "127.0.0.1",
                    "-U", effectiveUser,
                    "-d", effectiveDb,
                    "-At",
                    "-c", "SELECT datname FROM pg_database WHERE datallowconn AND datname <> 'template0'"
            };
            ContainerExec.Result listResult = execInContainer(containerId, listCmd, 15);
            if (listResult.exitCode() == 0 && listResult.stdout() != null) {
                for (String line : listResult.stdout().split("\\R")) {
                    String name = line.trim();
                    if (!name.isEmpty()) {
                        targets.add(name);
                    }
                }
            }
        } catch (Exception e) {
            LOG.warnv(e, "Failed to list databases for pgdate_part migration in container {0}", containerId);
        }
        if (targets.isEmpty() && alreadyBootstrapped.isEmpty()) {
            targets.add("template1");
            targets.add(effectiveDb);
        }
        targets.removeAll(alreadyBootstrapped);
        for (String db : targets) {
            try {
                String[] migrateCmd = new String[]{
                        "psql",
                        "-h", "127.0.0.1",
                        "-v", "ON_ERROR_STOP=1",
                        "-U", effectiveUser,
                        "-d", db,
                        "-c", migrationSql
                };
                ContainerExec.Result result = execInContainer(containerId, migrateCmd, 30);
                if (result.exitCode() != 0) {
                    LOG.warnv("pgdate_part migration for {0} exited with code {1}: {2}",
                            db, result.exitCode(), result.stderr());
                } else {
                    LOG.infov("Migrated pgdate_part functions for {0} in container {1}", db, containerId);
                }
            } catch (Exception e) {
                LOG.warnv(e, "Error migrating pgdate_part functions for {0} in container {1}", db, containerId);
            }
        }
    }

}
