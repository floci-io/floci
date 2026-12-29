package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.model.HostConfig;
import io.floci.aws.config.EmulatorConfig;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.FlociLabels;
import io.floci.core.docker.LabelAliases;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Central helper for child-container volume management across RDS, OpenSearch, MSK, and ECR.
 *
 * <p>Two modes:
 * <ul>
 *   <li>Named-volume (default) — Floci manages per-resource Docker named volumes labelled
 *       {@code floci=true}. Active when {@code FLOCI_STORAGE_HOST_PERSISTENT_PATH} is not set.</li>
 *   <li>Host-path (legacy) — active when {@code FLOCI_STORAGE_HOST_PERSISTENT_PATH} is set;
 *       callers fall through to their existing bind-mount logic.</li>
 * </ul>
 */
public final class ContainerStorageHelper {

    private static final Logger LOG = Logger.getLogger(ContainerStorageHelper.class);

    static final String CLOUD = "aws";

    /**
     * The base name this emulator owns, without a trailing separator. Each Floci emulator takes
     * its own cloud token so several can share one Docker daemon without colliding on names or
     * on {@code docker volume prune} filters.
     */
    public static final String NAME_PREFIX = FlociLabels.emulatorName(CLOUD);

    /** {@link #NAME_PREFIX} with its separator, the literal prefix of every name produced here. */
    static final String CONTAINER_PREFIX = NAME_PREFIX + "-";

    public static final String SERVICE_LABEL = FlociLabels.SERVICE;
    public static final String RESOURCE_ID_LABEL = FlociLabels.RESOURCE_ID;
    public static final String ACCOUNT_LABEL = FlociLabels.key("account");
    public static final String REGION_LABEL = FlociLabels.REGION;
    /** The label carrying {@link #ownerIdentity(EmulatorConfig)}. */
    public static final String OWNER_LABEL = FlociLabels.OWNER;
    /** Names a Floci-internal part that backs no single emulated resource on its own. */
    public static final String COMPONENT_LABEL = FlociLabels.key("component");
    /** The Floci process run that created an ECS container. */
    public static final String ECS_RUN_LABEL = FlociLabels.key("ecs.run");
    /** Marks the proxy holding the ECS container-credentials address on a network. */
    public static final String ECS_CREDENTIALS_PROXY_LABEL = FlociLabels.key("ecs.credentials-proxy");
    /** Marks the helper that owns a protected workload's network namespace and firewall. */
    public static final String SECURITY_GROUP_HELPER_LABEL = FlociLabels.key("security-group.helper");
    /** Marks a workload running inside a security-group helper's network namespace. */
    public static final String SECURITY_GROUP_WORKLOAD_LABEL = FlociLabels.key("security-group.workload");

    /**
     * The labels Floci wrote on containers before it took the {@code io.floci.*} namespace, each
     * mapped from the key that replaced it. The legacy key is still written next to its new key
     * with the same value, because containers outlive the process that labelled them and users
     * may filter on the old key. This table is the only place a legacy container key is spelled.
     */
    public static final LabelAliases CONTAINER_LABEL_ALIASES = new LabelAliases(
            Map.of(OWNER_LABEL, "floci_owner_port",
                    ECS_RUN_LABEL, "floci.ecs-run",
                    ECS_CREDENTIALS_PROXY_LABEL, "floci.ecs-task-role-credentials-proxy",
                    SECURITY_GROUP_HELPER_LABEL, "floci.security-group-helper",
                    SECURITY_GROUP_WORKLOAD_LABEL, "floci.security-group-workload",
                    COMPONENT_LABEL, "floci.component"),
            List.of());

    /**
     * {@link #CONTAINER_LABEL_ALIASES} for the Docker networks backing VPCs. The same new key can
     * have a different legacy key here: a network's owner was {@code floci_vpc_owner_port}.
     */
    public static final LabelAliases NETWORK_LABEL_ALIASES = new LabelAliases(
            Map.of(OWNER_LABEL, "floci_vpc_owner_port",
                    RESOURCE_ID_LABEL, "floci_vpc_id",
                    REGION_LABEL, "floci_vpc_region"),
            List.of(new LabelAliases.Composite(
                    Map.of(SERVICE_LABEL, "ec2", COMPONENT_LABEL, "vpc-network"), "floci_component", "ec2-vpc")));

    /**
     * The prefix this emulator used before it took the shared {@code floci-<cloud>-} convention.
     *
     * <p>Frozen forever. It exists only so resources created by earlier versions, above all
     * data-bearing Docker volumes, keep resolving to the names their data actually lives under.
     * Never change it, and never use it to name a newly created resource.
     */
    static final String LEGACY_PREFIX = "floci-";

    /** The services whose containers keep their data under the persistent path when that is a host directory. */
    static final Set<String> HOST_PATH_SERVICES = Set.of("amazonmq", "amplifygen3", "aps", "docdb", "dsql", "ec2",
            "memorydb", "msk", "neptune", "opensearch", "rds", "timestream-influxdb");

    private ContainerStorageHelper() {}

    /**
     * Canonical container/volume name for a resource. Uses {@code volumeId} when set;
     * falls back to {@code fallbackId} (the resource name) for resources created before
     * this change.
     */
    public static String resourceName(String service, String volumeId, String fallbackId) {
        return resourceName(null, service, volumeId, fallbackId);
    }

    public static String resourceName(EmulatorConfig config, String service, String volumeId, String fallbackId) {
        return dockerName(config, service + "-" + (volumeId != null ? volumeId : fallbackId));
    }

    /** Scopes name-based resources without changing the identity of an existing data volume. */
    public static String resourceName(EmulatorConfig config, String service, String volumeId, String fallbackId,
                                      String accountId, String region) {
        return resourceName(config, service, volumeId,
                sanitizeNamePart(accountId) + "-" + sanitizeNamePart(region) + "-" + fallbackId);
    }

    /**
     * Prefixes {@code baseName} with {@code floci-aws-} and the configured resource namespace,
     * which lands after the cloud token: {@code floci-aws-<namespace>-<base>}.
     *
     * <p>A name that already carries a prefix, current or legacy, is normalised rather than
     * prefixed a second time. That is what lets a container be named after the legacy volume it
     * mounts: pre-migration volumes keep their old name forever, while their containers, which
     * are disposable, always take the current one.
     */
    public static String dockerName(EmulatorConfig config, String baseName) {
        return applyPrefix(CONTAINER_PREFIX, config, baseName);
    }

    /**
     * {@link #resourceName(EmulatorConfig, String, String, String)} as it behaved before the
     * {@code floci-aws-} migration. Only for resolving resources an earlier version created;
     * never for naming a new one.
     */
    public static String legacyResourceName(
            EmulatorConfig config, String service, String volumeId, String fallbackId) {
        return legacyDockerName(config, service + "-" + (volumeId != null ? volumeId : fallbackId));
    }

    /**
     * {@link #dockerName(EmulatorConfig, String)} as it behaved before the {@code floci-aws-}
     * migration. Only for resolving resources an earlier version created; never for naming a
     * new one.
     */
    public static String legacyDockerName(EmulatorConfig config, String baseName) {
        return applyPrefix(LEGACY_PREFIX, config, baseName);
    }

    private static String applyPrefix(String prefix, EmulatorConfig config, String baseName) {
        String base = stripPrefix(baseName);
        String namespace = resourceNamespace(config);
        if (namespace.isBlank() || base.startsWith(namespace + "-")) {
            return prefix + base;
        }
        return prefix + namespace + "-" + base;
    }

    /** Removes whichever prefix {@code baseName} carries, so prefixing is idempotent. */
    private static String stripPrefix(String baseName) {
        if (baseName.startsWith(CONTAINER_PREFIX)) {
            return baseName.substring(CONTAINER_PREFIX.length());
        }
        if (baseName.startsWith(LEGACY_PREFIX)) {
            return baseName.substring(LEGACY_PREFIX.length());
        }
        return baseName;
    }

    /**
     * Like {@link #dockerName} but with a caller-supplied base prefix in place of the default
     * {@code floci}: {@code <prefix>-<rest>}, or {@code <prefix>-<namespace>-<rest>} when a
     * resource namespace is configured.
     */
    public static String prefixedDockerName(EmulatorConfig config, String prefix, String rest) {
        String namespace = resourceNamespace(config);
        if (namespace.isBlank()) {
            return prefix + "-" + rest;
        }
        return prefix + "-" + namespace + "-" + rest;
    }

    /**
     * Label keys reserved for the emulator itself. {@code floci} and {@code floci_emulator}
     * drive container/volume discovery and pruning (e.g.
     * {@code docker volume prune --filter label=floci=true}); {@code floci_namespace} scopes
     * resources when multiple Floci processes share one daemon. Extra labels using these keys
     * are ignored so user configuration can never break cleanup. Every key in
     * {@link #CONTAINER_LABEL_ALIASES} and {@link #NETWORK_LABEL_ALIASES}, new and legacy, is
     * reserved too, so a user label can never fake an owner or identity a cleanup path trusts.
     */
    private static final Set<String> RESERVED_LABEL_KEYS = reservedLabelKeys();

    private static Set<String> reservedLabelKeys() {
        Set<String> keys = new LinkedHashSet<>(FlociLabels.reservedKeys());
        keys.addAll(CONTAINER_LABEL_ALIASES.keys());
        keys.addAll(NETWORK_LABEL_ALIASES.keys());
        return Set.copyOf(keys);
    }

    /**
     * Labels applied to every emulator-created container and volume:
     * {@code floci=true} (umbrella across all Floci emulators),
     * {@code floci_emulator=floci-aws} (per-emulator discriminator), and
     * {@code floci_namespace} when a resource namespace is configured.
     * User-configured {@code floci.docker.extra-labels} entries are included first;
     * reserved keys always win on conflict.
     */
    public static Map<String, String> defaultLabels(EmulatorConfig config) {
        Map<String, String> labels = new LinkedHashMap<>();
        if (config != null && config.docker() != null && config.docker().extraLabels() != null) {
            for (EmulatorConfig.DockerConfig.LabelEntry entry : config.docker().extraLabels()) {
                String key = entry.key() == null ? "" : entry.key().trim();
                if (key.isEmpty() || RESERVED_LABEL_KEYS.contains(key)) {
                    LOG.warnv("Ignoring extra Docker label with {0} key: \"{1}\"",
                            key.isEmpty() ? "blank" : "reserved", key);
                    continue;
                }
                labels.put(key, entry.value() == null ? "" : entry.value());
            }
        }
        labels.putAll(FlociLabels.defaultLabels(CLOUD, resourceNamespace(config)));
        return labels;
    }

    /**
     * Labels tying a container to the specific AWS resource it emulates: {@code io.floci}
     * (cloud provider, for multi-cloud discovery), {@code io.floci.service},
     * {@code io.floci.resource-id}, {@code io.floci.account}, and {@code io.floci.region}.
     * Merged into a spec's own labels (never into {@link #defaultLabels}), so callers pass
     * this to {@link ContainerBuilder.Builder#withLabels}. A blank or null value omits that
     * key entirely, e.g. ECR's shared registry container has no per-resource id.
     */
    public static Map<String, String> resourceIdentityLabels(
            String service, String resourceId, String accountId, String region) {
        Map<String, String> scope = new LinkedHashMap<>();
        scope.put(ACCOUNT_LABEL, accountId);
        scope.put(REGION_LABEL, region);
        return FlociLabels.identityLabels(CLOUD, service, resourceId, scope);
    }

    /** {@link LabelAliases#labelValue} for a container's labels. */
    public static String labelValue(Map<String, String> labels, String key) {
        return CONTAINER_LABEL_ALIASES.labelValue(labels, key);
    }

    /**
     * Gives {@code hostConfig} the memory limit {@code floci.docker.service-memory-mb} sets for the service
     * {@code labels} name, or leaves it unlimited when it sets none.
     */
    public static void applyServiceMemory(EmulatorConfig config, Map<String, String> labels, HostConfig hostConfig) {
        Map<String, Integer> limits = config == null || config.docker() == null || labels == null
                ? null : config.docker().serviceMemoryMb();
        String service = limits == null ? null : labelValue(labels, SERVICE_LABEL);
        if (service == null || !limits.containsKey(service)) {
            return;
        }
        int limitMb = limits.get(service);
        if (limitMb <= 0) {
            throw new IllegalArgumentException("floci.docker.service-memory-mb." + service
                    + " must be a positive number of MiB, not " + limitMb);
        }
        hostConfig.withMemory(limitMb * 1024L * 1024L);
    }

    /**
     * Identity of the Floci deployment that owns a container, stamped as {@link #OWNER_LABEL} so a
     * startup sweep collects only its own leftovers. The API port alone collides when two
     * independently namespaced Flocis share a Docker daemon on the same internal port, so the
     * resource namespace goes in front of it; an unnamespaced Floci keeps the bare port.
     */
    public static String ownerIdentity(EmulatorConfig config) {
        String namespace = config.docker() == null || config.docker().resourceNamespace() == null
                ? "" : config.docker().resourceNamespace().orElse("");
        return namespace.isBlank() ? String.valueOf(config.port()) : namespace + "/" + config.port();
    }

    /** Where a container of {@code service}, one of {@link #HOST_PATH_SERVICES}, keeps the resource's data. */
    public static Path hostResourcePath(EmulatorConfig config, String service, String resourceId) {
        return serviceDirectory(config, config.storage().hostPersistentPath(), service).resolve(resourceId);
    }

    /** The directories of {@link #hostResourcePath}, by service, as this process sees them. */
    public static Stream<Path> serviceDirectories(EmulatorConfig config) {
        return HOST_PATH_SERVICES.stream()
                .map(service -> serviceDirectory(config, config.storage().persistentPath(), service));
    }

    private static Path serviceDirectory(EmulatorConfig config, String base, String service) {
        // A blank namespace adds nothing to the path.
        return Path.of(base, resourceNamespace(config), service);
    }

    /**
     * The configured resource namespace, sanitized for use inside Docker names and paths;
     * empty when no namespace is configured or {@code config} carries no Docker config.
     */
    public static String resourceNamespace(EmulatorConfig config) {
        if (config == null || config.docker() == null || config.docker().resourceNamespace() == null) {
            return "";
        }
        return sanitizeNamePart(config.docker().resourceNamespace().orElse(""));
    }

    private static String sanitizeNamePart(String value) {
        String cleaned = value.trim().replaceAll("[^A-Za-z0-9_.-]+", "-");
        while (cleaned.startsWith("-")) {
            cleaned = cleaned.substring(1);
        }
        while (cleaned.endsWith("-")) {
            cleaned = cleaned.substring(0, cleaned.length() - 1);
        }
        if (cleaned.equals(".") || cleaned.equals("..")) {
            return "";
        }
        return cleaned;
    }

    /**
     * Returns {@code true} when named-volume mode is active.
     * Returns {@code false} only when {@code FLOCI_STORAGE_HOST_PERSISTENT_PATH} is set to
     * an absolute path, indicating the caller should use a host bind-mount instead.
     * Volume names and relative paths are not supported in {@code host-persistent-path} —
     * they are treated as named-volume mode.
     */
    public static boolean isNamedVolumeMode(EmulatorConfig config) {
        String path = config.storage().hostPersistentPath();
        if (path == null || path.isBlank()) {
            return true;
        }
        return !Paths.get(path).isAbsolute() && !path.startsWith("/");
    }

    /**
     * Removes a stale container by name, including one an earlier version left under the legacy
     * prefix.
     *
     * <p>A container surviving from before the {@code floci-aws-} migration still holds its data
     * volume's lock, so a start that only cleared the current name would fail to acquire it. Both
     * names are cleared, and neither being present is fine.
     */
    public static void removeStaleContainer(
            EmulatorConfig config,
            ContainerLifecycleManager lifecycleManager,
            String containerName) {
        lifecycleManager.removeIfExists(containerName);
        String legacyName = legacyDockerName(config, containerName);
        if (!legacyName.equals(containerName)) {
            lifecycleManager.removeIfExists(legacyName);
        }
    }

    /** Mounts a persisted, exact Docker volume name without applying namespace rules again. */
    public static void applyNamedVolume(
            ContainerBuilder.Builder builder,
            ContainerLifecycleManager lifecycleManager,
            String volumeName,
            String internalMount) {
        lifecycleManager.ensureVolume(volumeName);
        builder.withNamedVolume(volumeName, internalMount);
    }

    /**
     * {@link #applyNamedVolume} for a volume an operator named through their own
     * configuration: created when absent without any Floci label, so nothing that sweeps
     * Floci-labelled volumes, a floci-scoped {@code docker volume prune} above all, and a
     * testcontainers module reaping a run's labelled child resources above all, collects it.
     * The operator named the volume, so its lifecycle is theirs.
     */
    public static void applyOperatorNamedVolume(
            ContainerBuilder.Builder builder,
            ContainerLifecycleManager lifecycleManager,
            String volumeName,
            String internalMount) {
        lifecycleManager.ensureUnmanagedVolume(volumeName);
        builder.withNamedVolume(volumeName, internalMount);
    }

    /**
     * Removes the named volume on resource delete, honouring the configured prune policy.
     *
     * <ul>
     *   <li>In {@code memory} storage mode: always removes (data cannot survive a restart anyway).</li>
     *   <li>In persistent modes: removes only when {@code prune-volumes-on-delete: true}.</li>
     * </ul>
     */
    public static void removeStorage(
            EmulatorConfig config,
            ContainerLifecycleManager lifecycleManager,
            String service,
            String volumeId,
            String fallbackId) {
        String volumeName = resourceName(config, service, volumeId, fallbackId);
        removeNamedVolume(config, lifecycleManager, volumeName);
    }

    /** Removes or retains a persisted, exact Docker volume name according to storage policy. */
    public static void removeNamedVolume(
            EmulatorConfig config,
            ContainerLifecycleManager lifecycleManager,
            String volumeName) {
        removeNamedVolume(config, lifecycleManager, volumeName, config.storage().mode());
    }

    /**
     * {@link #removeNamedVolume(EmulatorConfig, ContainerLifecycleManager, String)} for a service whose own storage
     * mode, {@code storageMode}, is the one its records are kept under, rather than the global mode.
     */
    public static void removeNamedVolume(
            EmulatorConfig config,
            ContainerLifecycleManager lifecycleManager,
            String volumeName,
            String storageMode) {
        boolean isMemory = "memory".equals(storageMode);
        if (isMemory || config.storage().pruneVolumesOnDelete()) {
            lifecycleManager.removeVolume(volumeName);
        } else {
            LOG.infov("Retained Docker volume {0}. Remove manually: docker volume rm {0}", volumeName);
        }
    }

    /**
     * Removes an exact named volume according to storage policy and propagates Docker failures.
     */
    public static void removeNamedVolumeStrict(
            EmulatorConfig config,
            ContainerLifecycleManager lifecycleManager,
            String volumeName) {
        boolean isMemory = "memory".equals(config.storage().mode());
        if (isMemory || config.storage().pruneVolumesOnDelete()) {
            lifecycleManager.removeVolumeStrict(volumeName);
        } else {
            LOG.infov("Retained Docker volume {0}. Remove manually: docker volume rm {0}",
                    volumeName);
        }
    }

    /**
     * Ensures each host data directory exists for host-path mode, when Floci runs on the Docker
     * host. The paths name directories on the Docker host: inside a container Floci cannot reach
     * them, so it leaves a missing bind source for the daemon to create. Managers call this in their
     * legacy host-path code paths.
     */
    public static void ensureHostDir(ContainerDetector containerDetector, String... hostDataPaths) {
        if (containerDetector.isRunningInContainer()) {
            return;
        }
        for (String hostDataPath : hostDataPaths) {
            ensureHostDir(hostDataPath);
        }
    }

    /**
     * Ensures the host data directory exists for host-path mode (absolute paths only), wherever
     * Floci runs; managers go through {@link #ensureHostDir(ContainerDetector, String...)}.
     */
    public static void ensureHostDir(String hostDataPath) {
        try {
            Files.createDirectories(Path.of(hostDataPath));
        } catch (IOException e) {
            LOG.errorv("Failed to create data directory {0}: {1}", hostDataPath, e.getMessage());
        }
    }
}
