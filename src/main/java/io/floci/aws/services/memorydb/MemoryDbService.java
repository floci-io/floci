package io.floci.aws.services.memorydb;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.StripedLocks;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.AccountAwareStorageBackend.AccountEntry;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.elasticache.proxy.SigV4Validator;
import io.floci.aws.services.memorydb.container.MemoryDbContainerHandle;
import io.floci.aws.services.memorydb.container.MemoryDbContainerManager;
import io.floci.aws.services.memorydb.model.Acl;
import io.floci.aws.services.memorydb.model.AuthMode;
import io.floci.aws.services.memorydb.model.Cluster;
import io.floci.aws.services.memorydb.model.ClusterStatus;
import io.floci.aws.services.memorydb.model.Endpoint;
import io.floci.aws.services.memorydb.model.ParameterGroup;
import io.floci.aws.services.memorydb.model.SubnetGroup;
import io.floci.aws.services.memorydb.model.User;
import io.floci.aws.services.memorydb.proxy.MemoryDbAuthProxy;
import io.floci.aws.services.memorydb.proxy.MemoryDbProxyManager;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

/**
 * Core MemoryDB business logic — clusters, ACLs and users.
 *
 * <p>Authentication follows the real MemoryDB model: a {@link User} is created with a
 * password or IAM auth mode, attached to an {@link Acl}, and a cluster references that
 * ACL via {@code ACLName}. A cluster therefore has no auth mode of its own — its
 * effective authentication is resolved from the users of the ACL it references.
 *
 * <p>The built-in {@code open-access} ACL and {@code default} user (which AWS provides
 * out of the box and which cannot be created or deleted) are synthesized rather than
 * stored, so they always exist for every account and map to the no-auth path.
 */
@ApplicationScoped
public class MemoryDbService {

    private static final Logger LOG = Logger.getLogger(MemoryDbService.class);
    private static final String DEFAULT_ENGINE = "redis";
    private static final String DEFAULT_ENGINE_VERSION = "7.1";
    private static final String DEFAULT_ACL = "open-access";
    private static final String DEFAULT_USER = "default";
    private static final String ACTIVE = "active";
    private static final String LEGACY_CLUSTER_BACKUP_PREFIX = "legacy-clusters/";
    private static final int REDIS_PORT = 6379;
    private static final int MAX_TAGS = 50;

    // Per the MemoryDB API: a user name must start with a letter and contain only
    // letters, digits and hyphens.
    private static final Pattern USER_NAME_PATTERN =
            Pattern.compile("[a-zA-Z][a-zA-Z0-9\\-]*");

    private final AccountAwareStorageBackend<Cluster> clusters;
    private final AccountAwareStorageBackend<User> users;
    private final AccountAwareStorageBackend<Acl> acls;
    private final MemoryDbContainerManager containerManager;
    private final MemoryDbProxyManager proxyManager;
    private final SigV4Validator sigV4Validator;
    private final EmulatorConfig config;
    private final RegionResolver regionResolver;
    private final MemoryDbGroupService groups;
    private final Set<Integer> usedPorts = ConcurrentHashMap.newKeySet();
    private final Set<String> provisioningClusterNames = ConcurrentHashMap.newKeySet();
    private final Map<String, Integer> ownedProxyPorts = new ConcurrentHashMap<>();
    private final StripedLocks clusterLocks = new StripedLocks(256);

    @Inject
    public MemoryDbService(MemoryDbContainerManager containerManager,
                           MemoryDbProxyManager proxyManager,
                           SigV4Validator sigV4Validator,
                           StorageFactory storageFactory,
                           EmulatorConfig config,
                           RegionResolver regionResolver,
                           MemoryDbGroupService groups) {
        this.containerManager = containerManager;
        this.proxyManager = proxyManager;
        this.sigV4Validator = sigV4Validator;
        this.config = config;
        this.regionResolver = regionResolver;
        this.groups = groups;
        this.clusters = storageFactory.create("memorydb", "memorydb-clusters.json",
                new TypeReference<Map<String, Cluster>>() {});
        this.users = storageFactory.create("memorydb", "memorydb-users.json",
                new TypeReference<Map<String, User>>() {});
        this.acls = storageFactory.create("memorydb", "memorydb-acls.json",
                new TypeReference<Map<String, Acl>>() {});
    }

    // ──────────────────────────── Clusters ────────────────────────────

    public Cluster createCluster(Cluster spec, String region) {
        String name = spec.getName();
        if (name == null || name.isBlank()) {
            throw new AwsException("InvalidParameterValueException", "ClusterName is required.", 400);
        }
        String resourceKey = key(region, name);
        // Claim the name for the whole provisioning attempt so a concurrent create can't race
        // ahead and be stopped by this request's handle-less rollback fallback. The existence
        // check follows the claim, so a create that ended before it is seen.
        String claimKey = regionResolver.getAccountId() + "/" + resourceKey;
        if (!provisioningClusterNames.add(claimKey)) {
            throw new AwsException("ClusterAlreadyExistsFault",
                    "Cluster " + name + " is already being created.", 400);
        }

        try {
            if (taken(clusters, name, region)) {
                throw new AwsException("ClusterAlreadyExistsFault",
                        "Cluster with specified name already exists.", 400);
            }
            String aclName = spec.getAclName();
            if (aclName == null || aclName.isBlank()) {
                throw new AwsException("InvalidParameterValueException", "ACLName is required.", 400);
            }
            requireAclExists(aclName, region);
            boolean authRequired = isAuthRequired(aclName, region);
            Map<String, String> tags = checkedTags(spec.getTags());

            Cluster cluster = new Cluster();
            cluster.setName(name);
            cluster.setAccountId(regionResolver.getAccountId());
            cluster.setRegion(region);
            cluster.setDescription(spec.getDescription());
            cluster.setStatus(ClusterStatus.AVAILABLE);
            cluster.setNodeType(spec.getNodeType() != null ? spec.getNodeType() : "db.t4g.small");
            cluster.setNumberOfShards(spec.getNumberOfShards() > 0 ? spec.getNumberOfShards() : 1);
            cluster.setEngine(spec.getEngine() != null ? spec.getEngine() : DEFAULT_ENGINE);
            cluster.setEngineVersion(spec.getEngineVersion() != null ? spec.getEngineVersion() : DEFAULT_ENGINE_VERSION);
            cluster.setAclName(aclName);
            cluster.setTlsEnabled(spec.isTlsEnabled());
            cluster.setArn(buildArn(region, "cluster", name));
            cluster.setCreatedAt(Instant.now());
            cluster.setTags(tags);
            if (!config.services().memorydb().mock() && config.storage() != null
                    && !"memory".equals(config.storage().mode())) {
                cluster.setVolumeId(UUID.randomUUID().toString());
            }

            try (MemoryDbGroupService.Hold held = groups.hold(region, cluster.getEngine(), cluster.getEngineVersion(),
                    spec.getParameterGroupName(), spec.getSubnetGroupName())) {
                cluster.setParameterGroupName(held.parameterGroup());
                cluster.setSubnetGroupName(held.subnetGroup());
                if (config.services().memorydb().mock()) {
                    LOG.infov("Creating MemoryDB cluster {0} in mock mode (no container)", name);
                    cluster.setClusterEndpoint(new Endpoint(resolveEndpointHost(), REDIS_PORT));
                    clusters.putAllAtomicallyForAccount(cluster.getAccountId(), Map.of(resourceKey, cluster));
                } else {
                    startBackend(cluster, authRequired);
                }
            }

            LOG.infov("MemoryDB cluster {0} created (acl={1}, authRequired={2}), endpoint={3}:{4}",
                    name, aclName, String.valueOf(authRequired), cluster.getClusterEndpoint().address(),
                    String.valueOf(cluster.getClusterEndpoint().port()));
            return cluster;
        } finally {
            provisioningClusterNames.remove(claimKey);
        }
    }

    public Cluster getCluster(String name) {
        return getCluster(name, currentRegion());
    }

    public Cluster getCluster(String name, String region) {
        if (name == null || name.isBlank()) {
            throw new AwsException("InvalidParameterValueException", "ClusterName is required.", 400);
        }
        return resourceGet(clusters, name, region).orElseThrow(() ->
                new AwsException("ClusterNotFoundFault", "Cluster not found.", 400));
    }

    public Collection<Cluster> describeClusters(String filterName) {
        return describeClusters(filterName, currentRegion());
    }

    public Collection<Cluster> describeClusters(String filterName, String region) {
        migrateLegacyClusters(region);
        if (filterName != null && !filterName.isBlank()) {
            return List.of(getCluster(filterName, region));
        }
        return clusters.scan(k -> k.startsWith(region + ":"));
    }

    /** Changes the description and the parameter group of a cluster. A null one stays as it is. */
    public Cluster updateCluster(String name, String description, String parameterGroup, String region) {
        Cluster cluster = getCluster(name, region);
        try (MemoryDbGroupService.Hold held = groups.hold(region, cluster.getEngine(), cluster.getEngineVersion(),
                parameterGroup, null)) {
            if (parameterGroup != null) {
                cluster.setParameterGroupName(held.parameterGroup());
            }
            if (description != null) {
                cluster.setDescription(description);
            }
            clusters.put(key(region, name), cluster);
        }
        return cluster;
    }

    public Cluster deleteCluster(String name) {
        return deleteCluster(name, currentRegion());
    }

    public Cluster deleteCluster(String name, String region) {
        Cluster cluster = getCluster(name, region);
        String ownerKey = cluster.getAccountId() + "/" + key(region, name);
        boolean pendingBackend;
        synchronized (clusterLocks.lockFor(ownerKey)) {
            pendingBackend = cluster.getStatus() == ClusterStatus.CREATING
                    || cluster.getStatus() == ClusterStatus.DELETING;
            cluster.setStatus(ClusterStatus.DELETING);
            clusters.putForAccount(cluster.getAccountId(), key(region, name), cluster);
        }
        String identity = identityName(cluster.getAccountId(), region, name);

        proxyManager.stopProxy(identity);

        if (cluster.getContainerId() != null) {
            containerManager.stop(new MemoryDbContainerHandle(
                    cluster.getContainerId(), identity, cluster.getContainerHost(), cluster.getContainerPort()));
        } else if (pendingBackend && !config.services().memorydb().mock()) {
            containerManager.stopByClusterName(identity, cluster.getAccountId(),
                        cluster.getRegion(), cluster.getName());
        }

        containerManager.removeStorage(identity, cluster.getVolumeId());
        synchronized (clusterLocks.lockFor(ownerKey)) {
            releaseOwnedProxyPort(ownerKey, cluster.getProxyPort());
            clusters.deleteForAccount(cluster.getAccountId(), key(region, name));
        }
        LOG.infov("MemoryDB cluster {0} deleted", name);
        return cluster;
    }

    public CompletableFuture<Void> restorePersistedRuntime() {
        if (config.services().memorydb().mock()) {
            return CompletableFuture.completedFuture(null);
        }
        List<RuntimeException> migrationFailures = new ArrayList<>();
        List<AccountEntry<Cluster>> persisted = migratePersistedClusters(migrationFailures);
        List<AccountEntry<Cluster>> pending = new ArrayList<>();
        RuntimeException reservationFailure = null;
        for (RuntimeException failure : migrationFailures) {
            if (reservationFailure == null) {
                reservationFailure = failure;
            } else {
                reservationFailure.addSuppressed(failure);
            }
        }
        for (AccountEntry<Cluster> entry : persisted) {
            Cluster cluster = entry.value();
            String ownerKey = entry.accountId() + "/" + entry.key();
            synchronized (clusterLocks.lockFor(ownerKey)) {
                if (!provisioningClusterNames.add(ownerKey)) {
                    continue;
                }
                try {
                    cluster.setAccountId(entry.accountId());
                    cluster.setRegion(restoredRegion(cluster));
                    if (cluster.getStatus() == ClusterStatus.DELETING) {
                        clusters.putAllAtomicallyForAccount(entry.accountId(), Map.of(entry.key(), cluster));
                        provisioningClusterNames.remove(ownerKey);
                        continue;
                    }
                    Integer ownedPort = ownedProxyPorts.get(ownerKey);
                    int requested = cluster.getProxyPort();
                    int port = ownedPort != null ? ownedPort
                            : requested >= config.services().memorydb().proxyBasePort()
                            && requested <= config.services().memorydb().proxyMaxPort()
                            && usedPorts.add(requested) ? requested : allocateProxyPort();
                    ownedProxyPorts.put(ownerKey, port);
                    cluster.setProxyPort(port);
                    cluster.setClusterEndpoint(null);
                    cluster.setStatus(ClusterStatus.CREATING);
                    if (cluster.getVolumeId() == null && config.storage() != null
                            && !"memory".equals(config.storage().mode())) {
                        cluster.setVolumeId(UUID.randomUUID().toString());
                    }
                    clusters.putAllAtomicallyForAccount(entry.accountId(), Map.of(entry.key(), cluster));
                    pending.add(entry);
                } catch (RuntimeException e) {
                    releaseOwnedProxyPort(ownerKey, cluster.getProxyPort());
                    provisioningClusterNames.remove(ownerKey);
                    if (cluster.getStatus() != ClusterStatus.DELETING) {
                        cluster.setStatus(ClusterStatus.CREATING);
                    }
                    cluster.setClusterEndpoint(null);
                    try {
                        clusters.putForAccount(entry.accountId(), entry.key(), cluster);
                    } catch (RuntimeException persistFailure) {
                        e.addSuppressed(persistFailure);
                    }
                    LOG.warnv(e, "Failed to reserve the MemoryDB runtime for {0}", ownerKey);
                    if (reservationFailure == null) {
                        reservationFailure = e;
                    } else {
                        reservationFailure.addSuppressed(e);
                    }
                }
            }
        }
        RuntimeException initialFailure = reservationFailure;
        return CompletableFuture.runAsync(() -> {
            RuntimeException failure = initialFailure;
            for (AccountEntry<Cluster> entry : pending) {
                try {
                    restoreCluster(entry);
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
        });
    }

    private List<AccountEntry<Cluster>> migratePersistedClusters(List<RuntimeException> failures) {
        List<AccountEntry<Cluster>> normalized = new ArrayList<>();
        Set<String> included = new HashSet<>();
        for (AccountEntry<Cluster> entry : clusters.scanAllAccountEntries(
                storedKey -> !storedKey.startsWith(LEGACY_CLUSTER_BACKUP_PREFIX))) {
            Cluster cluster = entry.value();
            try {
                boolean prefixed = clusters.getForAccount(entry.accountId(), entry.key())
                        .filter(current -> current == cluster).isPresent();
                AwsArnUtils.Arn arn = cluster.getArn() == null || cluster.getArn().isBlank()
                        ? null : AwsArnUtils.parse(cluster.getArn());
                String account = prefixed ? entry.accountId() : cluster.getAccountId();
                if (account == null || account.isBlank()) {
                    account = arn != null ? arn.accountId() : regionResolver.getDefaultAccountId();
                }
                String region = restoredRegion(cluster);
                if ((cluster.getAccountId() != null && !cluster.getAccountId().isBlank()
                        && !account.equals(cluster.getAccountId()))
                        || (arn != null && (!"memorydb".equals(arn.service())
                        || !account.equals(arn.accountId()) || !region.equals(arn.region())))) {
                    throw new IllegalStateException("MemoryDB persisted owner or region contradicts its storage key or ARN");
                }
                String name = cluster.getName();
                if (name == null || name.isBlank()) {
                    throw new IllegalStateException("MemoryDB persisted cluster has no name");
                }
                String logicalKey = key(region, name);
                if (!entry.key().equals(name) && !entry.key().equals(logicalKey)) {
                    throw new IllegalStateException("MemoryDB persisted cluster name contradicts its storage key");
                }
                String sourceKey = prefixed
                        ? AccountAwareStorageBackend.rawKey(entry.accountId(), entry.key()) : entry.key();
                String destinationKey = AccountAwareStorageBackend.rawKey(account, logicalKey);
                Optional<Cluster> existing = clusters.getForAccount(account, logicalKey);
                cluster.setAccountId(account);
                cluster.setRegion(region);
                if (existing.isPresent() && existing.get() != cluster) {
                    String backupKey = LEGACY_CLUSTER_BACKUP_PREFIX + UUID.randomUUID();
                    clusters.putAllAtomicallyForAccount(account, Map.of(backupKey, cluster));
                    clusters.deleteRaw(sourceKey);
                    LOG.warnv("MemoryDB legacy record at {0} conflicts with {1}; retained at {2}/{3} for recovery",
                            sourceKey, destinationKey, account, backupKey);
                    continue;
                }
                if (!sourceKey.equals(destinationKey)) {
                    clusters.putAllAtomicallyForAccount(account, Map.of(logicalKey, cluster));
                    clusters.deleteRaw(sourceKey);
                }
                if (included.add(destinationKey)) {
                    normalized.add(new AccountEntry<>(account, logicalKey, cluster));
                }
            } catch (RuntimeException failure) {
                failures.add(failure);
                LOG.warnv(failure, "Failed to migrate MemoryDB metadata at {0}/{1}",
                        entry.accountId(), entry.key());
            }
        }
        return normalized;
    }

    private void restoreCluster(AccountEntry<Cluster> entry) {
        Cluster cluster = entry.value();
        String ownerKey = entry.accountId() + "/" + entry.key();
        String identity = identityName(entry.accountId(), cluster.getRegion(), cluster.getName());
        MemoryDbContainerHandle handle = null;
        try {
            boolean authRequired = isAuthRequired(cluster.getAclName(), cluster.getRegion(), entry.accountId());
            String image = config.services().memorydb().defaultImage();
            boolean unavailable = false;
            if (cluster.getContainerId() != null) {
                if (!containerManager.isDockerReachable()) {
                    unavailable = true;
                } else {
                    handle = new MemoryDbContainerHandle(cluster.getContainerId(), identity,
                            cluster.getContainerHost(), cluster.getContainerPort());
                    containerManager.stop(handle);
                    clearBackend(cluster);
                    clusters.putAllAtomicallyForAccount(entry.accountId(), Map.of(entry.key(), cluster));
                    handle = null;
                }
            }
            if (!unavailable) {
                handle = containerManager.tryStart(identity, image, cluster.getVolumeId(),
                        entry.accountId(), cluster.getRegion(), cluster.getName());
            }
            boolean lost;
            synchronized (clusterLocks.lockFor(ownerKey)) {
                lost = restoreTargetLost(entry);
                if (!lost) {
                    if (handle != null) {
                        cluster.setContainerId(handle.getContainerId());
                        cluster.setContainerHost(handle.getHost());
                        cluster.setContainerPort(handle.getPort());
                        proxyManager.startProxy(identity, authRequired, cluster.getProxyPort(),
                                handle.getHost(), handle.getPort(),
                                clusterAuthenticator(cluster, entry.accountId()));
                    } else {
                        LOG.warnv("MemoryDB cluster {0} restored as metadata only: no Docker daemon is reachable",
                                ownerKey);
                    }
                    cluster.setClusterEndpoint(new Endpoint(resolveEndpointHost(), cluster.getProxyPort()));
                    cluster.setStatus(ClusterStatus.AVAILABLE);
                    clusters.putAllAtomicallyForAccount(entry.accountId(), Map.of(entry.key(), cluster));
                }
            }
            if (lost && handle != null) {
                containerManager.stop(handle);
            }
        } catch (RuntimeException e) {
            boolean cleaned = true;
            try {
                proxyManager.stopProxy(identity);
            } catch (RuntimeException cleanupFailure) {
                e.addSuppressed(cleanupFailure);
                cleaned = false;
            }
            try {
                if (handle != null) {
                    containerManager.stop(handle);
                } else {
                    containerManager.stopByClusterName(identity, cluster.getAccountId(),
                        cluster.getRegion(), cluster.getName());
                }
            } catch (RuntimeException cleanupFailure) {
                e.addSuppressed(cleanupFailure);
                cleaned = false;
            }
            synchronized (clusterLocks.lockFor(ownerKey)) {
                Optional<Cluster> current = clusters.getForAccount(entry.accountId(), entry.key());
                if (!restoreTargetLost(entry)
                        || (!cleaned && (current.isEmpty() || current.get() == cluster))) {
                    if (cluster.getStatus() != ClusterStatus.DELETING) {
                        cluster.setStatus(ClusterStatus.CREATING);
                    }
                    cluster.setClusterEndpoint(null);
                    if (cleaned) {
                        clearBackend(cluster);
                        releaseOwnedProxyPort(ownerKey, cluster.getProxyPort());
                    } else if (handle != null) {
                        cluster.setContainerId(handle.getContainerId());
                        cluster.setContainerHost(handle.getHost());
                        cluster.setContainerPort(handle.getPort());
                    }
                    try {
                        clusters.putAllAtomicallyForAccount(entry.accountId(), Map.of(entry.key(), cluster));
                    } catch (RuntimeException persistFailure) {
                        e.addSuppressed(persistFailure);
                    }
                }
            }
            LOG.warnv(e, "Failed to restore MemoryDB runtime for {0}", ownerKey);
            throw e;
        } finally {
            provisioningClusterNames.remove(ownerKey);
        }
    }

    private boolean restoreTargetLost(AccountEntry<Cluster> entry) {
        return clusters.getForAccount(entry.accountId(), entry.key())
                .map(current -> current != entry.value() || current.getStatus() == ClusterStatus.DELETING)
                .orElse(true);
    }

    private String restoredRegion(Cluster cluster) {
        if (cluster.getRegion() != null && !cluster.getRegion().isBlank()) {
            return cluster.getRegion();
        }
        if (AwsArnUtils.isArn(cluster.getArn())) {
            AwsArnUtils.Arn arn = AwsArnUtils.parse(cluster.getArn());
            if ("memorydb".equals(arn.service()) && !arn.region().isBlank()) {
                return arn.region();
            }
        }
        return regionResolver.getDefaultRegion();
    }

    private static void clearBackend(Cluster cluster) {
        cluster.setContainerId(null);
        cluster.setContainerHost(null);
        cluster.setContainerPort(0);
    }

    // ──────────────────────────── Users ────────────────────────────

    public User createUser(User spec, String region) {
        String name = spec.getName();
        if (name == null || name.isBlank()) {
            throw new AwsException("InvalidParameterValueException", "UserName is required.", 400);
        }
        if (!USER_NAME_PATTERN.matcher(name).matches()) {
            throw new AwsException("InvalidParameterValueException",
                    "UserName must start with a letter and contain only letters, digits and hyphens.", 400);
        }
        String resourceKey = key(region, name);
        if (DEFAULT_USER.equals(name) || taken(users, name, region)) {
            throw new AwsException("UserAlreadyExistsFault",
                    "User with specified name already exists.", 400);
        }
        if (spec.getAuthMode() == null) {
            throw new AwsException("InvalidParameterValueException",
                    "AuthenticationMode is required.", 400);
        }
        // AuthenticationMode.Type accepts "no-password" in the wire enum, but the service
        // rejects it on create: per the API, all newly-created users must authenticate with
        // a password or IAM. "no-password" is only ever the built-in default user.
        if (spec.getAuthMode() == AuthMode.NO_PASSWORD) {
            throw new AwsException("InvalidParameterValueException",
                    "AuthenticationMode Type must be 'password' or 'iam' for a new user.", 400);
        }
        if (spec.getAuthMode() == AuthMode.PASSWORD
                && (spec.getPasswords() == null || spec.getPasswords().isEmpty())) {
            throw new AwsException("InvalidParameterValueException",
                    "At least one password is required for password authentication.", 400);
        }
        if (spec.getAccessString() == null || spec.getAccessString().isBlank()) {
            throw new AwsException("InvalidParameterValueException", "AccessString is required.", 400);
        }

        User user = new User();
        user.setName(name);
        user.setAccountId(regionResolver.getAccountId());
        user.setRegion(region);
        user.setStatus(ACTIVE);
        user.setAuthMode(spec.getAuthMode());
        user.setPasswords(spec.getPasswords());
        user.setAccessString(spec.getAccessString());
        user.setMinimumEngineVersion(DEFAULT_ENGINE_VERSION);
        user.setArn(buildArn(region, "user", name));
        user.setCreatedAt(Instant.now());
        user.setTags(checkedTags(spec.getTags()));

        users.put(resourceKey, user);
        LOG.infov("MemoryDB user {0} created with authMode={1}", name, user.getAuthMode());
        return user;
    }

    public Collection<User> describeUsers(String filterName, String region) {
        if (filterName != null && !filterName.isBlank()) {
            return resourceGet(users, filterName, region)
                    .map(List::of)
                    .or(() -> DEFAULT_USER.equals(filterName)
                            ? Optional.of(List.of(builtinDefaultUser(region)))
                            : Optional.empty())
                    .orElseThrow(() -> new AwsException("UserNotFoundFault", "User not found.", 400));
        }
        migrateLegacyUsers(region);
        List<User> all = new ArrayList<>();
        all.add(builtinDefaultUser(region));
        all.addAll(users.scan(k -> k.startsWith(region + ":")));
        return all;
    }

    public User deleteUser(String name) {
        return deleteUser(name, currentRegion());
    }

    public User deleteUser(String name, String region) {
        if (DEFAULT_USER.equals(name)) {
            throw new AwsException("InvalidParameterValueException",
                    "The default user cannot be deleted.", 400);
        }
        User user = resourceGet(users, name, region).orElseThrow(() ->
                new AwsException("UserNotFoundFault", "User not found.", 400));
        users.delete(key(region, name));
        LOG.infov("MemoryDB user {0} deleted", name);
        return user;
    }

    // ──────────────────────────── ACLs ────────────────────────────

    public Acl createAcl(Acl spec, String region) {
        String name = spec.getName();
        if (name == null || name.isBlank()) {
            throw new AwsException("InvalidParameterValueException", "ACLName is required.", 400);
        }
        String resourceKey = key(region, name);
        if (DEFAULT_ACL.equals(name) || taken(acls, name, region)) {
            throw new AwsException("ACLAlreadyExistsFault",
                    "ACL with specified name already exists.", 400);
        }
        if (!spec.getUserNames().contains(DEFAULT_USER)) {
            throw new AwsException("DefaultUserRequired",
                    "A default user is required and must be specified.", 400);
        }
        Set<String> seen = new HashSet<>();
        for (String userName : spec.getUserNames()) {
            if (!seen.add(userName)) {
                throw new AwsException("DuplicateUserNameFault",
                        "Duplicate user name " + userName + " in ACL.", 400);
            }
            if (!userExists(userName, region)) {
                throw new AwsException("UserNotFoundFault", "User " + userName + " not found.", 400);
            }
        }

        Acl acl = new Acl();
        acl.setName(name);
        acl.setAccountId(regionResolver.getAccountId());
        acl.setRegion(region);
        acl.setStatus(ACTIVE);
        acl.setUserNames(new ArrayList<>(spec.getUserNames()));
        acl.setMinimumEngineVersion(DEFAULT_ENGINE_VERSION);
        acl.setArn(buildArn(region, "acl", name));
        acl.setCreatedAt(Instant.now());
        acl.setTags(checkedTags(spec.getTags()));

        acls.put(resourceKey, acl);
        LOG.infov("MemoryDB ACL {0} created with users={1}", name, acl.getUserNames());
        return acl;
    }

    public Collection<Acl> describeAcls(String filterName, String region) {
        if (filterName != null && !filterName.isBlank()) {
            return resourceGet(acls, filterName, region)
                    .map(List::of)
                    .or(() -> DEFAULT_ACL.equals(filterName)
                            ? Optional.of(List.of(builtinOpenAccessAcl(region)))
                            : Optional.empty())
                    .orElseThrow(() -> new AwsException("ACLNotFoundFault", "ACL not found.", 400));
        }
        migrateLegacyAcls(region);
        List<Acl> all = new ArrayList<>();
        all.add(builtinOpenAccessAcl(region));
        all.addAll(acls.scan(k -> k.startsWith(region + ":")));
        return all;
    }

    public Acl deleteAcl(String name) {
        return deleteAcl(name, currentRegion());
    }

    public Acl deleteAcl(String name, String region) {
        if (DEFAULT_ACL.equals(name)) {
            throw new AwsException("InvalidParameterValueException",
                    "The open-access ACL cannot be deleted.", 400);
        }
        Acl acl = resourceGet(acls, name, region).orElseThrow(() ->
                new AwsException("ACLNotFoundFault", "ACL not found.", 400));
        if (!clustersUsingAcl(name, region).isEmpty()) {
            throw new AwsException("InvalidACLStateFault",
                    "ACL " + name + " is associated with one or more clusters.", 400);
        }
        acls.delete(key(region, name));
        LOG.infov("MemoryDB ACL {0} deleted", name);
        return acl;
    }

    /** Names of ACLs that include the given user; used to populate the user response. */
    public List<String> aclNamesForUser(String userName) {
        return aclNamesForUser(userName, currentRegion());
    }

    public List<String> aclNamesForUser(String userName, String region) {
        migrateLegacyAcls(region);
        List<String> result = new ArrayList<>();
        if (DEFAULT_USER.equals(userName)) {
            result.add(DEFAULT_ACL);
        }
        acls.scan(k -> k.startsWith(region + ":")).stream()
                .filter(a -> a.getUserNames().contains(userName))
                .map(Acl::getName)
                .forEach(result::add);
        return result;
    }

    /** Names of clusters currently referencing the given ACL; used to populate the ACL response. */
    public List<String> clustersUsingAcl(String aclName) {
        return clustersUsingAcl(aclName, currentRegion());
    }

    public List<String> clustersUsingAcl(String aclName, String region) {
        migrateLegacyClusters(region);
        return clusters.scan(k -> k.startsWith(region + ":")).stream()
                .filter(c -> aclName.equals(c.getAclName()))
                .map(Cluster::getName)
                .toList();
    }

    // ──────────────────────────── Groups ────────────────────────────

    public ParameterGroup createParameterGroup(String name, String family, String description,
                                               Map<String, String> tags, String region) {
        return groups.createParameterGroup(name, family, description, checkedTags(tags), region);
    }

    public ParameterGroup deleteParameterGroup(String name, String region) {
        return groups.deleteParameterGroup(name, region, usedBy(region, Cluster::getParameterGroupName));
    }

    public SubnetGroup createSubnetGroup(String name, String description, List<String> subnetIds,
                                         Map<String, String> tags, String region) {
        return groups.createSubnetGroup(name, description, subnetIds, checkedTags(tags), region);
    }

    public SubnetGroup deleteSubnetGroup(String name, String region) {
        return groups.deleteSubnetGroup(name, region, usedBy(region, Cluster::getSubnetGroupName));
    }

    private Predicate<String> usedBy(String region, Function<Cluster, String> group) {
        return name -> clusters.scan(k -> k.startsWith(region + ":")).stream()
                .anyMatch(cluster -> name.equals(group.apply(cluster)));
    }

    // ──────────────────────────── Tags ────────────────────────────

    /**
     * The resource's tags, as a copy taken under the monitor its tag changes hold, so a concurrent change, IAM's read
     * of them for an {@code aws:ResourceTag} condition included ({@link #storedTags}), sees them whole or not at all.
     */
    public synchronized Map<String, String> listTags(String resourceArn) {
        return tags(resourceArn, UnaryOperator.identity());
    }

    /**
     * The tags of the caller's cluster, user, ACL or group the ARN names, by key, as {@link #listTags} reads them;
     * empty for an ARN of another account or Region, or one naming no resource MemoryDB holds.
     */
    public synchronized Map<String, String> storedTags(String resourceArn) {
        try {
            return listTags(resourceArn);
        } catch (AwsException expected) {
            // A resource the service does not hold has no stored tags for IAM to read.
            return Map.of();
        }
    }

    public synchronized Map<String, String> tagResource(String resourceArn, Map<String, String> tags) {
        refuseBuiltIn(resourceArn);
        return tags(resourceArn, stored -> {
            Map<String, String> merged = new LinkedHashMap<>(stored);
            merged.putAll(checkedTags(tags));
            return checkedTags(merged);
        });
    }

    public synchronized Map<String, String> untagResource(String resourceArn, List<String> tagKeys) {
        refuseBuiltIn(resourceArn);
        return tags(resourceArn, stored -> {
            List<String> absent = tagKeys.stream().filter(key -> !stored.containsKey(key)).toList();
            if (!absent.isEmpty()) {
                throw new AwsException("TagNotFoundFault",
                        "Failing request. These tags are not present : " + String.join(", ", absent), 400);
            }
            Map<String, String> remaining = new LinkedHashMap<>(stored);
            tagKeys.forEach(remaining::remove);
            return remaining;
        });
    }

    /** The tags to store: a tag given no value has an empty one, and the resource at most {@link #MAX_TAGS}. */
    private static Map<String, String> checkedTags(Map<String, String> tags) {
        if (tags == null) {
            return new LinkedHashMap<>();
        }
        if (tags.keySet().stream().anyMatch(key -> key.regionMatches(true, 0, "aws:", 0, "aws:".length()))) {
            throw new AwsException("InvalidParameterValueException",
                    "Tag keys cannot start with the reserved prefix \"aws:\".", 400);
        }
        if (tags.size() > MAX_TAGS) {
            throw new AwsException("TagQuotaPerResourceExceeded",
                    "A resource can have at most " + MAX_TAGS + " tags.", 400);
        }
        Map<String, String> checked = new LinkedHashMap<>();
        tags.forEach((key, value) -> checked.put(key, value == null ? "" : value));
        return checked;
    }

    // ──────────────────────────── Authentication ────────────────────────────

    /**
     * Validates a Redis AUTH attempt against the ACL the cluster references. A blank
     * username corresponds to the single-argument {@code AUTH <secret>} form and targets
     * the {@code default} user. The user's own auth mode decides how the secret is
     * checked: a password is compared against the user's passwords, an IAM token is
     * verified as a SigV4 presigned URL whose signer may connect to the cluster and user.
     */
    public boolean authenticate(String clusterName, String username, String secret) {
        return authenticate(clusterName, username, secret, currentRegion());
    }

    public boolean authenticate(String clusterName, String username, String secret, String region) {
        return authenticate(clusterName, username, secret, region, regionResolver.getAccountId(), null);
    }

    private boolean authenticate(String clusterName, String username, String secret, String region,
                                  String accountId, String sourceIp) {
        Cluster cluster = ownedResourceGet(clusters, accountId, clusterName, region).orElse(null);
        if (cluster == null) {
            return false;
        }
        if (DEFAULT_ACL.equals(cluster.getAclName())) {
            return true;
        }
        User user = aclMember(cluster, username, region, accountId);
        if (user == null || DEFAULT_USER.equals(user.getName())) {
            // AWS lets the built-in default user belong only to the open-access ACL, so it signs in nowhere else.
            return false;
        }
        return switch (user.getAuthMode()) {
            // A long-term key signs only for its own account's cluster.
            case IAM -> sigV4Validator.admits(secret, clusterName, user.getName(), accountId,
                    connectResources(cluster, user, region, accountId), sourceIp);
            case PASSWORD -> user.getPasswords() != null && user.getPasswords().contains(secret);
            case NO_PASSWORD -> true;
        };
    }

    /**
     * The user of the cluster's ACL that {@code username} names, the {@code default} user for a blank
     * name, or null when the ACL does not hold it.
     */
    private User aclMember(Cluster cluster, String username, String region, String accountId) {
        Acl acl = ownedResourceGet(acls, accountId, cluster.getAclName(), region).orElse(null);
        if (acl == null) {
            return null;
        }
        String target = (username == null || username.isEmpty()) ? DEFAULT_USER : username;
        if (!acl.getUserNames().contains(target)) {
            return null;
        }
        return resolveUser(target, region, accountId);
    }

    /**
     * Bound to the account that owns the cluster, since the proxy calls back on its own thread. A
     * cluster cannot change its ACL, so whether access strings apply is fixed when the proxy starts.
     */
    private MemoryDbAuthProxy.AuthValidator clusterAuthenticator(Cluster cluster, String accountId) {
        String name = cluster.getName();
        String region = cluster.getRegion();
        boolean ownAcl = !DEFAULT_ACL.equals(cluster.getAclName());
        return new MemoryDbAuthProxy.AuthValidator() {
            @Override
            public boolean authenticate(String username, String secret) {
                return authenticate(username, secret, null);
            }

            @Override
            public boolean authenticate(String username, String secret, String sourceIp) {
                return MemoryDbService.this.authenticate(name, username, secret, region, accountId, sourceIp);
            }

            @Override
            public boolean enforcesAccessStrings() {
                return ownAcl;
            }

            @Override
            public String accessString(String username) {
                return member(username).map(User::getAccessString).orElse(null);
            }

            @Override
            public boolean signsInWithIam(String username) {
                return member(username).map(user -> user.getAuthMode() == AuthMode.IAM).orElse(false);
            }

            private Optional<User> member(String username) {
                return ownedResourceGet(clusters, accountId, name, region)
                        .map(current -> aclMember(current, username, region, accountId));
            }
        };
    }

    /** True if the ACL has at least one user that requires a credential (password or IAM). */
    private boolean isAuthRequired(String aclName, String region) {
        return isAuthRequired(aclName, region, regionResolver.getAccountId());
    }

    private boolean isAuthRequired(String aclName, String region, String accountId) {
        if (DEFAULT_ACL.equals(aclName)) {
            return false;
        }
        Acl acl = ownedResourceGet(acls, accountId, aclName, region).orElse(null);
        if (acl == null) {
            return false;
        }
        return acl.getUserNames().stream()
                .map(name -> resolveUser(name, region, accountId))
                .filter(Objects::nonNull)
                .anyMatch(u -> u.getAuthMode() != AuthMode.NO_PASSWORD);
    }

    private void requireAclExists(String aclName, String region) {
        if (!DEFAULT_ACL.equals(aclName) && resourceGet(acls, aclName, region).isEmpty()) {
            throw new AwsException("ACLNotFoundFault", "ACL " + aclName + " not found.", 400);
        }
    }

    private boolean userExists(String name, String region) {
        return DEFAULT_USER.equals(name) || resourceGet(users, name, region).isPresent();
    }

    private User resolveUser(String name, String region, String accountId) {
        return ownedResourceGet(users, accountId, name, region)
                .orElseGet(() -> DEFAULT_USER.equals(name) ? builtinDefaultUser(region) : null);
    }

    /**
     * The account's resource of this name in the Region. One that an older Floci stored under its name alone is found
     * only under the name, account and Region it was stored for, and moves to the key it would have now.
     */
    private <V> Optional<V> ownedResourceGet(AccountAwareStorageBackend<V> store, String accountId,
                                            String name, String region) {
        String key = key(region, name);
        Optional<V> current = store.getForAccount(accountId, key);
        if (current.isPresent()) {
            return current.filter(resource -> name.equals(Identity.of(resource).name()));
        }
        Predicate<V> owned = resource -> storedFor(resource, accountId, region, name);
        store.getForAccountWithLegacyKeys(accountId, key, List.of(name), owned)
                .ifPresent(resource -> setOwner(resource, accountId, region));
        return store.getForAccountMigratingLegacyKeys(accountId, key, List.of(name), owned);
    }

    private User builtinDefaultUser(String region) {
        User user = new User();
        user.setName(DEFAULT_USER);
        user.setStatus(ACTIVE);
        user.setAuthMode(AuthMode.NO_PASSWORD);
        user.setAccessString("on ~* &* +@all");
        user.setMinimumEngineVersion(DEFAULT_ENGINE_VERSION);
        if (region != null) {
            user.setArn(buildArn(region, "user", DEFAULT_USER));
        }
        return user;
    }

    private Acl builtinOpenAccessAcl(String region) {
        Acl acl = new Acl();
        acl.setName(DEFAULT_ACL);
        acl.setStatus(ACTIVE);
        acl.setUserNames(new ArrayList<>(List.of(DEFAULT_USER)));
        acl.setMinimumEngineVersion(DEFAULT_ENGINE_VERSION);
        if (region != null) {
            acl.setArn(buildArn(region, "acl", DEFAULT_ACL));
        }
        return acl;
    }

    // ──────────────────────────── Internals ────────────────────────────

    /** The tags of the resource the ARN names, after {@code change}, which is stored when it changes them. */
    private Map<String, String> tags(String resourceArn, UnaryOperator<Map<String, String>> change) {
        String[] resource = ownResource(resourceArn);
        String type = resource[0];
        String name = resource[1];
        String region = currentRegion();
        Optional<Map<String, String>> tags = switch (type) {
            case "user" -> resourceGet(users, name, region)
                    .map(user -> changed(user.getTags(), change, user::setTags,
                            () -> users.put(key(region, name), user)));
            case "acl" -> resourceGet(acls, name, region)
                    .map(acl -> changed(acl.getTags(), change, acl::setTags, () -> acls.put(key(region, name), acl)));
            case "cluster" -> resourceGet(clusters, name, region)
                    .map(cluster -> changed(cluster.getTags(), change, cluster::setTags,
                            () -> clusters.put(key(region, name), cluster)));
            case MemoryDbGroupService.PARAMETER_GROUP, MemoryDbGroupService.SUBNET_GROUP ->
                    groups.tags(type, name, region, change);
            default -> throw new AwsException("InvalidARNFault",
                    "Resource Type is either not supported or invalid.", 400);
        };
        return tags.orElseThrow(() -> switch (type) {
            case "user" -> new AwsException("UserNotFoundFault",
                    name + " is either not present or not available", 400);
            case "acl" -> new AwsException("ACLNotFoundFault",
                    name + " is either not present or not available.", 400);
            case "cluster" -> new AwsException("ClusterNotFoundFault", name + " is not present", 400);
            case MemoryDbGroupService.PARAMETER_GROUP ->
                    new AwsException("ParameterGroupNotFoundFault", name + " is not present", 400);
            default -> new AwsException("SubnetGroupNotFoundFault", name + " is not present", 400);
        });
    }

    private static Map<String, String> changed(Map<String, String> stored, UnaryOperator<Map<String, String>> change,
                                               Consumer<Map<String, String>> set, Runnable save) {
        Map<String, String> changed = new LinkedHashMap<>(change.apply(stored));
        if (!changed.equals(stored)) {
            set.accept(new LinkedHashMap<>(changed));
            save.run();
        }
        return changed;
    }

    private void refuseBuiltIn(String resourceArn) {
        String[] resource = ownResource(resourceArn);
        boolean builtIn = switch (resource[0]) {
            case "user" -> DEFAULT_USER.equals(resource[1]);
            case "acl" -> DEFAULT_ACL.equals(resource[1]);
            case MemoryDbGroupService.PARAMETER_GROUP -> MemoryDbParameters.defaultGroup(resource[1]).isPresent();
            default -> false;
        };
        if (builtIn) {
            throw new AwsException("InvalidParameterValueException",
                    "Tagging on default resources is not supported", 400);
        }
    }

    /** The type and the name of the resource an ARN of the caller's account and Region names. */
    private String[] ownResource(String resourceArn) {
        if (resourceArn == null) {
            throw new AwsException("InvalidParameterValueException", "ResourceArn is required.", 400);
        }
        String[] resource = AwsArnUtils.resourceIfArnFor(resourceArn, "memorydb").orElse("").split("/", -1);
        if (resource.length != 2) {
            throw new AwsException("InvalidARNFault", "Input ARN string does not have 7 components.", 400);
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(resourceArn);
        if (!regionResolver.getAccountId().equals(arn.accountId())) {
            throw new AwsException("InvalidParameterValueException",
                    "The resource ARN does not belong to the caller's account.", 400);
        }
        if (!currentRegion().equals(arn.region()) || !regionResolver.inRegionPartition(arn)) {
            throw new AwsException("InvalidParameterValueException",
                    "Please check the region or customer ID specified in the request.", 400);
        }
        return resource;
    }

    private void startBackend(Cluster cluster, boolean authRequired) {
        String name = cluster.getName();
        String identity = identityName(cluster.getAccountId(), cluster.getRegion(), name);
        int proxyPort = allocateProxyPort();
        String ownerKey = cluster.getAccountId() + "/" + key(cluster.getRegion(), name);
        ownedProxyPorts.put(ownerKey, proxyPort);
        cluster.setProxyPort(proxyPort);
        cluster.setStatus(ClusterStatus.CREATING);
        try {
            clusters.putAllAtomicallyForAccount(cluster.getAccountId(),
                    Map.of(key(cluster.getRegion(), name), cluster));
        } catch (RuntimeException e) {
            releaseOwnedProxyPort(ownerKey, proxyPort);
            throw e;
        }
        String image = config.services().memorydb().defaultImage();
        LOG.infov("Creating MemoryDB cluster {0} with authRequired={1} on proxy port {2}",
                name, String.valueOf(authRequired), String.valueOf(proxyPort));

        MemoryDbContainerHandle handle = null;
        try {
            // A cluster record is metadata: its name, endpoint host and proxy port are derived
            // from configuration and need no Docker, so the cluster is created and reaches
            // 'available' even when no daemon is reachable. Only connecting to the cache needs
            // the container.
            handle = containerManager.tryStart(identity, image, cluster.getVolumeId(),
                    cluster.getAccountId(), cluster.getRegion(), cluster.getName());
            synchronized (clusterLocks.lockFor(ownerKey)) {
                if (clusters.getForAccount(cluster.getAccountId(), key(cluster.getRegion(), name))
                        .filter(current -> current == cluster && current.getStatus() != ClusterStatus.DELETING)
                        .isEmpty()) {
                    throw new IllegalStateException("MemoryDB cluster was deleted while its backend was starting");
                }
                if (handle != null) {
                    cluster.setContainerId(handle.getContainerId());
                    cluster.setContainerHost(handle.getHost());
                    cluster.setContainerPort(handle.getPort());

                    proxyManager.startProxy(identity, authRequired, proxyPort,
                            handle.getHost(), handle.getPort(),
                            clusterAuthenticator(cluster, cluster.getAccountId()));
                } else {
                    LOG.warnv("MemoryDB cluster {0} created without a backing container: no Docker "
                            + "daemon is reachable. Metadata operations work; connections to the "
                            + "cluster do not until a daemon appears.", name);
                }
                cluster.setClusterEndpoint(new Endpoint(resolveEndpointHost(), proxyPort));
                cluster.setStatus(ClusterStatus.AVAILABLE);
                clusters.putAllAtomicallyForAccount(cluster.getAccountId(),
                        Map.of(key(cluster.getRegion(), name), cluster));
            }
        } catch (RuntimeException e) {
            boolean cleaned = rollbackBackend(identity, handle, cluster, e);
            synchronized (clusterLocks.lockFor(ownerKey)) {
                try {
                    if (cluster.getStatus() != ClusterStatus.DELETING) {
                        cluster.setStatus(ClusterStatus.CREATING);
                    }
                    cluster.setClusterEndpoint(null);
                    if (cleaned) {
                        clearBackend(cluster);
                        clusters.deleteAllAtomicallyForAccounts(
                                Map.of(cluster.getAccountId(), Set.of(key(cluster.getRegion(), name))));
                        releaseOwnedProxyPort(ownerKey, proxyPort);
                    } else {
                        clusters.putAllAtomicallyForAccount(cluster.getAccountId(),
                                Map.of(key(cluster.getRegion(), name), cluster));
                    }
                } catch (RuntimeException persistenceFailure) {
                    e.addSuppressed(persistenceFailure);
                }
            }
            LOG.warnv(e, "MemoryDB cluster {0} provisioning failed; cleanup complete={1}", ownerKey, cleaned);
            throw e;
        }
    }

    private boolean rollbackBackend(String name, MemoryDbContainerHandle handle, Cluster cluster,
                                    RuntimeException failure) {
        boolean cleaned = true;
        try {
            if (handle != null) {
                proxyManager.stopProxy(name);
            }
        } catch (RuntimeException e) {
            failure.addSuppressed(e);
            cleaned = false;
        }
        try {
            if (handle != null) {
                containerManager.stop(handle);
            } else {
                containerManager.stopByClusterName(name, cluster.getAccountId(),
                        cluster.getRegion(), cluster.getName());
            }
        } catch (RuntimeException e) {
            failure.addSuppressed(e);
            cleaned = false;
        }
        if (cleaned) {
            try {
                containerManager.removeStorage(name, cluster.getVolumeId());
            } catch (RuntimeException e) {
                failure.addSuppressed(e);
                cleaned = false;
            }
        }
        return cleaned;
    }

    private String key(String region, String name) {
        return region + ":" + name;
    }

    private String currentRegion() {
        String region = regionResolver.getRegion();
        if (region != null) {
            return region;
        }
        String defaultRegion = regionResolver.getDefaultRegion();
        return defaultRegion != null ? defaultRegion : "us-east-1"; // partition-literal: reached only when the resolver has no default region (test constructors)
    }

    private String identityName(String accountId, String region, String name) {
        return accountId + "-" + region + "-" + name;
    }

    private <V> Optional<V> resourceGet(AccountAwareStorageBackend<V> store, String name, String region) {
        return ownedResourceGet(store, regionResolver.getAccountId(), name, region);
    }

    /** Whether the caller has one of this name in the Region, or something else under the key a new one would get. */
    private <V> boolean taken(AccountAwareStorageBackend<V> store, String name, String region) {
        String accountId = regionResolver.getAccountId();
        String key = key(region, name);
        return store.getForAccount(accountId, key).isPresent()
                || store.getForAccountWithLegacyKeys(accountId, key, List.of(name),
                        resource -> storedFor(resource, accountId, region, name)).isPresent();
    }

    private void migrateLegacyClusters(String region) {
        migrateLegacy(clusters, region);
    }

    private void migrateLegacyUsers(String region) {
        migrateLegacy(users, region);
    }

    private void migrateLegacyAcls(String region) {
        migrateLegacy(acls, region);
    }

    /** Moves what an older Floci stored for the caller in the Region to its present keys, for a call that lists it. */
    private <V> void migrateLegacy(AccountAwareStorageBackend<V> store, String region) {
        String accountId = regionResolver.getAccountId();
        List<String> names = new ArrayList<>();
        store.scanUnscopedLegacy(resource -> true).forEach(resource -> names.add(Identity.of(resource).name()));
        for (String storedKey : store.keysForAccount(accountId)) {
            if (!storedKey.startsWith(region + ":")) {
                store.getForAccount(accountId, storedKey).map(resource -> Identity.of(resource).name())
                        .filter(storedKey::equals).ifPresent(names::add);
            }
        }
        for (String name : names) {
            if (name != null && !name.isBlank()) {
                ownedResourceGet(store, accountId, name, region);
            }
        }
    }

    /**
     * Whether a resource was stored for this account, Region and name. Its ARN tells for one without an owner, and one
     * without either is of the default account and Region.
     */
    private boolean storedFor(Object resource, String accountId, String region, String name) {
        Identity stored = Identity.of(resource);
        String ownerAccount = regionResolver.getDefaultAccountId();
        String ownerRegion = regionResolver.getDefaultRegion();
        if (AwsArnUtils.isArn(stored.arn())) {
            AwsArnUtils.Arn arn = AwsArnUtils.parse(stored.arn());
            if (!accountId.equals(arn.accountId()) || !region.equals(arn.region())) {
                return false;
            }
            ownerAccount = accountId;
            ownerRegion = region;
        }
        return name.equals(stored.name())
                && accountId.equals(stored.accountId() != null ? stored.accountId() : ownerAccount)
                && region.equals(stored.region() != null ? stored.region() : ownerRegion);
    }

    /** What a stored cluster, user or ACL says of itself. */
    private record Identity(String name, String accountId, String region, String arn) {

        static Identity of(Object resource) {
            return switch (resource) {
                case Cluster cluster -> new Identity(cluster.getName(), cluster.getAccountId(), cluster.getRegion(),
                        cluster.getArn());
                case User user -> new Identity(user.getName(), user.getAccountId(), user.getRegion(), user.getArn());
                case Acl acl -> new Identity(acl.getName(), acl.getAccountId(), acl.getRegion(), acl.getArn());
                default -> throw new IllegalArgumentException("Not a MemoryDB resource: " + resource.getClass());
            };
        }
    }

    private static void setOwner(Object resource, String accountId, String region) {
        if (resource instanceof Cluster cluster) {
            cluster.setAccountId(accountId);
            cluster.setRegion(region);
        } else if (resource instanceof User user) {
            user.setAccountId(accountId);
            user.setRegion(region);
        } else if (resource instanceof Acl acl) {
            acl.setAccountId(accountId);
            acl.setRegion(region);
        }
    }

    private String buildArn(String region, String resourceType, String name) {
        return regionResolver.buildArn("memorydb", region, resourceType + "/" + name);
    }

    /**
     * The resources an IAM authentication token connects to, on each of which its signer needs the connect action:
     * "The IAM identity needs an associated policy to grant the memorydb:Connect action to the MemoryDB cluster and
     * MemoryDB user". A cluster or user persisted without its ARN is named by the ARN MemoryDB mints for it in the
     * cluster's account and {@code region}.
     */
    private List<String> connectResources(Cluster cluster, User user, String region, String accountId) {
        return List.of(storedOrMintedArn(cluster.getArn(), region, accountId, "cluster", cluster.getName()),
                storedOrMintedArn(user.getArn(), region, accountId, "user", user.getName()));
    }

    private String storedOrMintedArn(String stored, String region, String accountId, String resourceType,
                                     String name) {
        return stored != null && !stored.isBlank()
                ? stored : regionResolver.buildArn("memorydb", region, accountId, resourceType + "/" + name);
    }

    private String resolveEndpointHost() {
        return config.hostname().orElse("localhost");
    }

    private int allocateProxyPort() {
        int base = config.services().memorydb().proxyBasePort();
        int max = config.services().memorydb().proxyMaxPort();
        for (int port = base; port <= max; port++) {
            if (usedPorts.add(port)) {
                return port;
            }
        }
        throw new AwsException("InsufficientClusterCapacityFault",
                "No available proxy ports in range " + base + "-" + max, 503);
    }

    private void releaseProxyPort(int port) {
        usedPorts.remove(port);
    }

    private void releaseOwnedProxyPort(String ownerKey, int port) {
        if (ownedProxyPorts.remove(ownerKey, port)) {
            releaseProxyPort(port);
        }
    }
}
