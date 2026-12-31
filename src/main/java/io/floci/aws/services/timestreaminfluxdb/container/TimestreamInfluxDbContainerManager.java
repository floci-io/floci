package io.floci.aws.services.timestreaminfluxdb.container;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.PortAllocator;
import io.floci.aws.core.storage.MemoryRunDirectory;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.ContainerExec;
import io.floci.core.docker.ContainerTeardown;
import io.floci.core.docker.RetryingTarCopier;
import io.floci.core.storage.StorageSettings;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Runs the InfluxDB 2.x containers that back Timestream for InfluxDB resources. The HTTP
 * listener is published on a host port from the configured range in every topology, because no
 * Floci proxy fronts InfluxDB traffic. Data and the influx CLI configuration written by the
 * image's setup mode live on per-resource volumes, so restarts and parameter changes keep both.
 */
@ApplicationScoped
public class TimestreamInfluxDbContainerManager implements ContainerTeardown {

    static final String SERVICE = "timestream-influxdb";
    static final int INFLUX_PORT = 8086;
    private static final Logger LOG = Logger.getLogger(TimestreamInfluxDbContainerManager.class);
    private static final String DATA_PATH = "/var/lib/influxdb2";
    private static final String CONFIG_PATH = "/etc/influxdb2";
    private static final String CLI_CONFIG_FILE = CONFIG_PATH + "/influx-configs";
    private static final int READINESS_RETRY_MS = 500;
    private static final int EXEC_TIMEOUT_SECONDS = 300;

    public record InfluxDbSetup(String username, String password, String organization, String bucket) {
    }

    public record InfluxDbEndpoint(String containerId, String host, int port) {
    }

    private record RunningContainer(String containerId, int hostPort) {
    }

    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final ContainerDetector containerDetector;
    private final PortAllocator portAllocator;
    private final EmulatorConfig config;
    /** Whether the records are in memory. */
    private final boolean inMemory;
    private final Map<String, RunningContainer> running = new ConcurrentHashMap<>();

    @Inject
    public TimestreamInfluxDbContainerManager(ContainerBuilder containerBuilder,
                                              ContainerLifecycleManager lifecycleManager,
                                              ContainerDetector containerDetector,
                                              PortAllocator portAllocator,
                                              EmulatorConfig config,
                                              ServiceConfigAccess serviceConfigAccess) {
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.containerDetector = containerDetector;
        this.portAllocator = portAllocator;
        this.config = config;
        this.inMemory = StorageSettings.MEMORY.equals(serviceConfigAccess.storageMode("timestreaminfluxdb"));
    }

    public boolean isDockerReachable() {
        return lifecycleManager.isDockerReachable();
    }

    /**
     * The data volume name a newly created resource is stamped with: the current prefix, so the
     * name is persisted on the record rather than recomputed later.
     */
    public String volumeName(String resourceId) {
        return ContainerStorageHelper.resourceName(config, SERVICE, null, resourceId);
    }

    /**
     * The data volume name as it was before the {@code floci-aws-} migration, for records that
     * predate the persisted field: their data lives under this name and must keep resolving there.
     */
    public String legacyVolumeName(String resourceId) {
        return ContainerStorageHelper.legacyResourceName(config, SERVICE, null, resourceId);
    }

    public InfluxDbEndpoint start(String resourceId, String dataVolumeName, String accountId, String region,
                                  InfluxDbSetup setup, Map<String, String> engineEnvironment) {
        EmulatorConfig.TimestreamInfluxDbServiceConfig serviceConfig = config.services().timestreamInfluxdb();
        String containerName = containerName(resourceId);
        LOG.infov("Starting InfluxDB container {0} for {1} using image {2}",
                containerName, resourceId, serviceConfig.defaultImage());

        lifecycleManager.removeIfExists(containerName);
        releasePort(resourceId);

        ContainerBuilder.Builder builder = containerBuilder.newContainer(serviceConfig.defaultImage())
                .withName(containerName)
                .withDockerNetwork(serviceConfig.dockerNetwork())
                .withLogRotation()
                .withLabels(ContainerStorageHelper.resourceIdentityLabels(SERVICE, resourceId, accountId, region));
        if (setup != null) {
            builder.withEnv("DOCKER_INFLUXDB_INIT_MODE", "setup")
                    .withEnv("DOCKER_INFLUXDB_INIT_USERNAME", setup.username())
                    .withEnv("DOCKER_INFLUXDB_INIT_PASSWORD", setup.password())
                    .withEnv("DOCKER_INFLUXDB_INIT_ORG", setup.organization())
                    .withEnv("DOCKER_INFLUXDB_INIT_BUCKET", setup.bucket());
        }
        for (Map.Entry<String, String> entry : engineEnvironment.entrySet()) {
            builder.withEnv(entry.getKey(), entry.getValue());
        }

        int hostPort = portAllocator.allocate(serviceConfig.hostPortBase(), serviceConfig.hostPortMax());
        builder.withPortBinding(INFLUX_PORT, hostPort);

        ContainerInfo info;
        try {
            applyVolumes(builder, resourceId, dataVolumeName);
            info = lifecycleManager.createAndStart(builder.build());
        } catch (RuntimeException e) {
            lifecycleManager.removeIfExists(containerName);
            portAllocator.release(hostPort);
            throw e;
        }
        running.put(resourceId, new RunningContainer(info.containerId(), hostPort));
        EndpointInfo endpoint = info.getEndpoint(INFLUX_PORT);
        LOG.infov("InfluxDB container {0} for {1} listening on {2} (host port {3})",
                info.containerId(), resourceId, endpoint, String.valueOf(hostPort));
        return new InfluxDbEndpoint(info.containerId(), endpoint.host(), endpoint.port());
    }

    public void waitUntilReady(InfluxDbEndpoint endpoint) {
        int timeoutSeconds = config.services().timestreamInfluxdb().readinessTimeoutSeconds();
        long deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(timeoutSeconds);
        while (System.currentTimeMillis() < deadline) {
            if (isHealthy(endpoint)) {
                return;
            }
            try {
                Thread.sleep(READINESS_RETRY_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted waiting for InfluxDB at " + endpoint.host(), e);
            }
        }
        throw new IllegalStateException("InfluxDB at " + endpoint.host() + ":" + endpoint.port()
                + " did not become healthy within " + timeoutSeconds + "s");
    }

    boolean isHealthy(InfluxDbEndpoint endpoint) {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) URI.create(
                    "http://" + endpoint.host() + ":" + endpoint.port() + "/health").toURL().openConnection();
            connection.setConnectTimeout(1000);
            connection.setReadTimeout(1000);
            return connection.getResponseCode() == 200;
        } catch (IOException e) {
            LOG.debugv("InfluxDB health probe at {0}:{1} not ready: {2}",
                    endpoint.host(), String.valueOf(endpoint.port()), e.getMessage());
            return false;
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    public InfluxDbEndpoint restart(String containerId) {
        lifecycleManager.getDockerClient().restartContainerCmd(containerId).exec();
        EndpointInfo endpoint = lifecycleManager.resolveEndpoint(containerId, INFLUX_PORT,
                containerBuilder.resolveDockerNetwork(config.services().timestreamInfluxdb().dockerNetwork()).orElse(null));
        return new InfluxDbEndpoint(containerId, endpoint.host(), endpoint.port());
    }

    public void stop(String resourceId, String containerId) {
        RunningContainer container = running.remove(resourceId);
        if (container != null) {
            portAllocator.release(container.hostPort());
        }
        String effectiveId = containerId != null ? containerId : container != null ? container.containerId() : null;
        if (effectiveId != null) {
            lifecycleManager.stopAndRemove(effectiveId, null);
        } else {
            lifecycleManager.removeIfExists(containerName(resourceId));
        }
    }

    /** Removes the persisted data volume and its {@code -config} sibling according to storage policy. */
    public void removeStorage(String dataVolumeName) {
        if (ContainerStorageHelper.isNamedVolumeMode(config)) {
            ContainerStorageHelper.removeNamedVolume(config, lifecycleManager, dataVolumeName);
            ContainerStorageHelper.removeNamedVolume(config, lifecycleManager, dataVolumeName + "-config");
        }
    }

    public void backup(String containerId, String backupId) {
        String workDir = "/tmp/floci-backup-" + backupId;
        execOrThrow(containerId, new String[]{"influx", "backup", workDir}, "influx backup");
        try {
            Path directory = backupDirectory(inMemory);
            Files.createDirectories(directory);
            copyFromContainer(containerId, workDir, directory.resolve(backupId + ".tar"));
            copyFromContainer(containerId, CLI_CONFIG_FILE, directory.resolve(backupId + "-cli.tar"));
        } catch (IOException e) {
            throw new IllegalStateException("Failed to store InfluxDB backup " + backupId, e);
        } finally {
            execQuietly(containerId, new String[]{"rm", "-rf", workDir});
        }
    }

    public void restore(String containerId, String backupId) {
        Path directory = readDirectory(backupId);
        String workDir = "/tmp/floci-backup-" + backupId;
        try {
            copyToContainer(containerId, directory.resolve(backupId + ".tar"), "/tmp");
            execOrThrow(containerId, new String[]{"influx", "restore", "--full", workDir}, "influx restore");
            copyToContainer(containerId, directory.resolve(backupId + "-cli.tar"), CONFIG_PATH);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to restore InfluxDB backup " + backupId, e);
        } finally {
            execQuietly(containerId, new String[]{"rm", "-rf", workDir});
        }
    }

    public void deleteBackupArtifacts(String backupId) {
        Path directory = MemoryRunDirectory.existing(Path.of(config.storage().persistentPath()), inMemory)
                .map(TimestreamInfluxDbContainerManager::backups).orElse(null);
        if (directory == null) {
            return;
        }
        for (String suffix : List.of(".tar", "-cli.tar")) {
            try {
                Files.deleteIfExists(directory.resolve(backupId + suffix));
            } catch (IOException e) {
                LOG.warnv(e, "Failed to delete InfluxDB backup artifact {0}{1}", backupId, suffix);
            }
        }
    }

    @Override
    public void stopManagedContainers() {
        List<String> resourceIds = new ArrayList<>(running.keySet());
        if (!resourceIds.isEmpty()) {
            LOG.infov("Stopping {0} Timestream for InfluxDB container(s) on shutdown", resourceIds.size());
        }
        for (String resourceId : resourceIds) {
            stop(resourceId, null);
        }
    }

    /**
     * Maps the InfluxDBv2 members of a DB parameter group onto the {@code INFLUXD_*} environment
     * variables of the same InfluxDB configuration options. Duration members become InfluxDB
     * duration strings; InfluxDB has no day unit, so days are expressed in hours.
     */
    public static Map<String, String> engineEnvironment(JsonNode influxDbV2Parameters) {
        Map<String, String> environment = new LinkedHashMap<>();
        if (influxDbV2Parameters == null || !influxDbV2Parameters.isObject()) {
            return environment;
        }
        Iterator<Map.Entry<String, JsonNode>> fields = influxDbV2Parameters.properties().iterator();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> field = fields.next();
            JsonNode value = field.getValue();
            String rendered = value.isObject() ? duration(value) : JsonNodes.asText(value);
            environment.put("INFLUXD_" + upperSnake(field.getKey()), rendered);
        }
        return environment;
    }

    private static String duration(JsonNode value) {
        long amount = JsonNodes.asLong(value.path("value"), 0L);
        return switch (JsonNodes.asText(value.path("durationType"))) {
            case "days" -> (amount * 24) + "h";
            case "hours" -> amount + "h";
            case "minutes" -> amount + "m";
            case "milliseconds" -> amount + "ms";
            default -> amount + "s";
        };
    }

    private static String upperSnake(String camelCase) {
        StringBuilder result = new StringBuilder();
        for (char c : camelCase.toCharArray()) {
            if (Character.isUpperCase(c) && !result.isEmpty()) {
                result.append('_');
            }
            result.append(Character.toUpperCase(c));
        }
        return result.toString();
    }

    private String containerName(String resourceId) {
        return ContainerStorageHelper.resourceName(config, SERVICE, null, resourceId);
    }

    private void releasePort(String resourceId) {
        RunningContainer previous = running.remove(resourceId);
        if (previous != null) {
            portAllocator.release(previous.hostPort());
        }
    }

    private void applyVolumes(ContainerBuilder.Builder builder, String resourceId, String dataVolumeName) {
        if (ContainerStorageHelper.isNamedVolumeMode(config)) {
            ContainerStorageHelper.applyNamedVolume(builder, lifecycleManager, dataVolumeName, DATA_PATH);
            ContainerStorageHelper.applyNamedVolume(builder, lifecycleManager, dataVolumeName + "-config", CONFIG_PATH);
            return;
        }
        Path base = ContainerStorageHelper.hostResourcePath(config, SERVICE, resourceId);
        String dataDir = base.resolve("data").toAbsolutePath().toString();
        String configDir = base.resolve("config").toAbsolutePath().toString();
        ContainerStorageHelper.ensureHostDir(containerDetector, dataDir, configDir);
        builder.withBind(dataDir, DATA_PATH).withBind(configDir, CONFIG_PATH);
    }

    private Path backupDirectory(boolean inMemory) {
        return backups(MemoryRunDirectory.of(Path.of(config.storage().persistentPath()), inMemory));
    }

    /** Where to read the backup from: in memory mode a seeded record names files that another run keeps. */
    private Path readDirectory(String backupId) {
        return MemoryRunDirectory.readFrom(backupDirectory(inMemory), backupDirectory(false),
                own -> Files.exists(own.resolve(backupId + ".tar")));
    }

    private static Path backups(Path directory) {
        return directory.resolve(SERVICE).resolve("backups");
    }

    private void copyFromContainer(String containerId, String containerPath, Path target) throws IOException {
        try (InputStream archive = lifecycleManager.getDockerClient()
                .copyArchiveFromContainerCmd(containerId, containerPath).exec()) {
            Files.copy(archive, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private void copyToContainer(String containerId, Path archive, String remotePath) throws IOException {
        copyToContainer(containerId, archive, remotePath, RetryingTarCopier.DEFAULT_BACKOFF_MS);
    }

    void copyToContainer(String containerId, Path archive, String remotePath, long backoffMillis) throws IOException {
        RetryingTarCopier.copyStreamed(lifecycleManager.getDockerClient(), containerId, remotePath,
                archive.getFileName().toString(), out -> {
                    try (InputStream stream = Files.newInputStream(archive)) {
                        stream.transferTo(out);
                    }
                }, RetryingTarCopier.DEFAULT_MAX_ATTEMPTS, backoffMillis);
    }

    private void execOrThrow(String containerId, String[] command, String description) {
        ContainerExec.Result result = exec(containerId, command);
        if (result.exitCode() != 0) {
            throw new IllegalStateException(description + " failed with exit code " + result.exitCode()
                    + ": " + result.stderr() + result.stdout());
        }
    }

    private void execQuietly(String containerId, String[] command) {
        try {
            exec(containerId, command);
        } catch (RuntimeException e) {
            LOG.debugv("Cleanup command in container {0} failed: {1}", containerId, e.getMessage());
        }
    }

    private ContainerExec.Result exec(String containerId, String[] command) {
        return ContainerExec.run(lifecycleManager.getDockerClient(), containerId, command, EXEC_TIMEOUT_SECONDS);
    }
}
