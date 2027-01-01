package io.floci.aws.services.elasticache;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AvailabilityZones;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.BackupWindows;
import io.floci.aws.core.common.CacheIdentifiers;
import io.floci.aws.core.common.MemoizedSupplier;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.resource.ExplorerResource;
import io.floci.aws.core.resource.ResourceProvider;
import io.floci.aws.core.resource.SupportedResourceType;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.AccountAwareStorageBackend.AccountEntry;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.elasticache.ElastiCacheTagResourceArn.TagResourceRef;
import io.floci.aws.services.elasticache.container.ElastiCacheContainerHandle;
import io.floci.aws.services.elasticache.container.ElastiCacheContainerManager;
import io.floci.aws.services.elasticache.container.ElastiCacheMemcachedContainerManager;
import io.floci.aws.services.elasticache.container.ValkeyClusterFormation;
import io.floci.aws.services.elasticache.model.AuthMode;
import io.floci.aws.services.elasticache.model.AuthTokenUpdate;
import io.floci.aws.services.elasticache.model.CacheCluster;
import io.floci.aws.services.elasticache.model.CacheClusterStatus;
import io.floci.aws.services.elasticache.model.CacheParameterGroup;
import io.floci.aws.services.elasticache.model.CacheSubnetGroup;
import io.floci.aws.services.elasticache.model.ClusterNode;
import io.floci.aws.services.elasticache.model.ElastiCacheSnapshot;
import io.floci.aws.services.elasticache.model.ElastiCacheUser;
import io.floci.aws.services.elasticache.model.ElastiCacheUserGroup;
import io.floci.aws.services.elasticache.model.Endpoint;
import io.floci.aws.services.elasticache.model.LogDeliveryConfiguration;
import io.floci.aws.services.elasticache.model.ParameterGroupChange;
import io.floci.aws.services.elasticache.model.ReplicationGroup;
import io.floci.aws.services.elasticache.model.ReplicationGroupSettings;
import io.floci.aws.services.elasticache.model.ReplicationGroupStatus;
import io.floci.aws.services.elasticache.model.TransitEncryption;
import io.floci.aws.services.elasticache.proxy.ElastiCacheAuthProxy;
import io.floci.aws.services.elasticache.proxy.ElastiCacheProxyManager;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.kms.model.KmsKey;
import io.floci.aws.services.kms.model.KmsKeySpec;
import io.floci.aws.services.kms.model.KmsKeyUsage;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageJson;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Event;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.core.storage.AccountAwareStorageBackend.readInAccount;

/**
 * Core ElastiCache business logic — replication groups and users.
 * Creates Valkey containers and auth proxies on group creation.
 */
@ApplicationScoped
public class ElastiCacheService implements ResourceProvider, Resettable {

    private static final Logger LOG = Logger.getLogger(ElastiCacheService.class);

    private static final Pattern USER_ID_PATTERN =
            Pattern.compile("^[a-zA-Z][a-zA-Z0-9-]{0,127}$");
    private final AccountAwareStorageBackend<ReplicationGroup> groups;
    private final AccountAwareStorageBackend<CacheCluster> cacheClusters;
    /**
     * The Memcached cluster store, the one {@link ElastiCacheMemcachedService} writes.
     * {@link StorageFactory#create} keys backends by file path and hands the second caller the
     * first caller's instance, so this is that store rather than a copy of it: a cache cluster id
     * is one namespace whatever engine claims it, and only a reader of both can say it is free.
     */
    private final StorageBackend<String, CacheCluster> memcachedClusters;
    private static final String DEFAULT_USER_ID = "default";
    private final AccountAwareStorageBackend<ElastiCacheUser> users;
    private final AccountAwareStorageBackend<ElastiCacheUserGroup> userGroups;
    private final AccountAwareStorageBackend<CacheParameterGroup> parameterGroups;
    private final StorageBackend<String, CacheSubnetGroup> subnetGroups;
    private final AccountAwareStorageBackend<ElastiCacheSnapshot> snapshots;
    /** RDB archives, base64 encoded, keyed like the snapshot records they belong to. */
    private final AccountAwareStorageBackend<String> snapshotArchives;
    private final ElastiCacheContainerManager containerManager;
    private final ElastiCacheMemcachedContainerManager memcachedContainerManager;
    private final ElastiCacheProxyManager proxyManager;
    private final ValkeyClusterFormation clusterFormation;
    private final EmulatorConfig config;
    private final KmsService kmsService;
    private final Ec2Service ec2Service;
    private final CloudWatchLogsService logsService;
    private final RegionResolver regionResolver;
    private final Set<Integer> usedPorts = ConcurrentHashMap.newKeySet();
    /**
     * Ids claimed by in-flight creates: replication groups, standalone cache clusters and the
     * Memcached clusters {@link ElastiCacheMemcachedService} creates, all claiming against the
     * one instance so a create on either side sees the other's claim. Both redis paths name
     * their container {@code valkey-<id>} and register their proxy under the id, so a second
     * create of a live id would remove the first's container and orphan its listener.
     */
    private final ElastiCacheProvisioningIds provisioningIds;
    /**
     * Records whose advertised port this process holds in {@link #usedPorts}: standalone cache
     * clusters, and the replication groups that advertise one port of their own rather than a
     * port per node. A record restored from disk whose port was already taken keeps advertising
     * it but does not own it, and a delete that released it anyway would hand a live record's
     * port to the next create. One set for both because an id is unique across the stores, so
     * the two kinds cannot collide here either.
     */
    private final Set<String> recordsHoldingTheirPort = ConcurrentHashMap.newKeySet();

    /** Running cluster-mode clusters whose nodes have replication credentials: see {@link #secureClusterReplication}. */
    private final Set<String> securedClusterReplication = ConcurrentHashMap.newKeySet();

    /**
     * A record's entry in {@link #recordsHoldingTheirPort}: its owning account, then its id. Ids
     * are unique only within an account, so two accounts' records of the same name each hold
     * their own port and a delete in one must not release the other's.
     */
    private static String recordKey(String accountId, String id) {
        return accountId + "/" + id;
    }
    private final ConcurrentHashMap<String, Object> parameterGroupLocks = new ConcurrentHashMap<>();
    // Separates a cache parameter group's key's Region from its name (parameterGroupKey).
    private static final String PARAMETER_GROUP_KEY_SEPARATOR = "::";
    /**
     * Parameter groups claimed by in-flight creates and modifies, keyed by account and name (see
     * {@link #parameterGroupReservationKey}) with the number of requests holding each. A
     * replication group is only stored at the end of either, so the stored-groups scan alone
     * would let a delete slip in during that window and leave the group pointing at a
     * parameter group that no longer exists.
     */
    private final ConcurrentHashMap<String, Integer> reservedParameterGroups = new ConcurrentHashMap<>();
    /**
     * Guards user groups, their members and their association with replication groups, so a
     * delete, a membership change and an association cannot interleave. Taken inside a
     * replication group's lock, never around one.
     */
    private final Object userGroupLock = new Object();
    /**
     * User groups named by in-flight creates, keyed by account and id (see
     * {@link #userGroupReservationKey}) with the number of creates holding each: a
     * replication group is only stored once provisioning finishes, so the stored-groups scan
     * alone would let DeleteUserGroup remove a group that the new cache is about to use.
     */
    private final Map<String, Integer> reservedUserGroups = new HashMap<>();
    private final Event<ReplicationGroupDeleted> groupDeleted;

    @Inject
    public ElastiCacheService(ElastiCacheContainerManager containerManager,
                              ElastiCacheMemcachedContainerManager memcachedContainerManager,
                              ElastiCacheProxyManager proxyManager,
                              ValkeyClusterFormation clusterFormation,
                              StorageFactory storageFactory,
                              EmulatorConfig config,
                              Ec2Service ec2Service,
                              RegionResolver regionResolver,
                              KmsService kmsService,
                              CloudWatchLogsService logsService,
                              ElastiCacheProvisioningIds provisioningIds,
                              Event<ReplicationGroupDeleted> groupDeleted) {
        this.kmsService = kmsService;
        this.groupDeleted = groupDeleted;
        this.logsService = logsService;
        this.provisioningIds = provisioningIds;
        this.containerManager = containerManager;
        this.memcachedContainerManager = memcachedContainerManager;
        this.proxyManager = proxyManager;
        this.clusterFormation = clusterFormation;
        this.config = config;
        this.ec2Service = ec2Service;
        this.regionResolver = regionResolver;
        this.groups = storageFactory.create("elasticache", "elasticache-groups.json",
                new TypeReference<Map<String, ReplicationGroup>>() {});
        this.cacheClusters = storageFactory.create("elasticache", "elasticache-redis-clusters.json",
                new TypeReference<Map<String, CacheCluster>>() {});
        this.memcachedClusters = storageFactory.create("elasticache", "elasticache-cache-clusters.json",
                new TypeReference<Map<String, CacheCluster>>() {});
        this.users = storageFactory.create("elasticache", "elasticache-users.json",
                new TypeReference<Map<String, ElastiCacheUser>>() {});
        this.userGroups = storageFactory.create("elasticache", "elasticache-user-groups.json",
                new TypeReference<Map<String, ElastiCacheUserGroup>>() {});
        this.parameterGroups = storageFactory.create("elasticache", "elasticache-parameter-groups.json",
                new TypeReference<Map<String, CacheParameterGroup>>() {});
        this.subnetGroups = storageFactory.create("elasticache", "elasticache-subnet-groups.json",
                new TypeReference<Map<String, CacheSubnetGroup>>() {});
        this.snapshots = storageFactory.create("elasticache", "elasticache-snapshots.json",
                new TypeReference<Map<String, ElastiCacheSnapshot>>() {});
        this.snapshotArchives = storageFactory.create("elasticache", "elasticache-snapshot-data.json",
                new TypeReference<Map<String, String>>() {});
    }

    /**
     * The CreateReplicationGroup parameters floci models. Anything unset falls back to the
     * defaults a bare create has always had: one non-cluster node behind one proxy port.
     */
    public record CreateReplicationGroupRequest(
            String replicationGroupId,
            String description,
            AuthMode authMode,
            String authToken,
            String region,
            String engine,
            String engineVersion,
            String cacheNodeType,
            String cacheParameterGroupName,
            String cacheSubnetGroupName,
            String clusterMode,
            Integer numNodeGroups,
            Integer replicasPerNodeGroup,
            Integer numCacheClusters,
            Boolean automaticFailoverEnabled,
            Boolean multiAzEnabled,
            Integer port,
            ReplicationGroupSettings settings,
            Map<String, String> tags,
            List<String> userGroupIds,
            List<String> securityGroupIds,
            List<LogDeliveryConfiguration> logDeliveryConfigurations) {

        public CreateReplicationGroupRequest(String replicationGroupId, String description, AuthMode authMode,
                                             String authToken, String region, String engine, String engineVersion,
                                             String cacheNodeType, String cacheParameterGroupName,
                                             String cacheSubnetGroupName, String clusterMode, Integer numNodeGroups,
                                             Integer replicasPerNodeGroup, Integer numCacheClusters,
                                             Boolean automaticFailoverEnabled, Boolean multiAzEnabled, Integer port,
                                             ReplicationGroupSettings settings, Map<String, String> tags,
                                             List<String> userGroupIds, List<String> securityGroupIds) {
            this(replicationGroupId, description, authMode, authToken, region, engine, engineVersion, cacheNodeType,
                    cacheParameterGroupName, cacheSubnetGroupName, clusterMode, numNodeGroups, replicasPerNodeGroup,
                    numCacheClusters, automaticFailoverEnabled, multiAzEnabled, port, settings, tags, userGroupIds,
                    securityGroupIds, List.of());
        }
    }

    public ReplicationGroup createReplicationGroup(String groupId, String description,
                                                   AuthMode authMode, String authToken, String region) {
        return createReplicationGroup(groupId, description, authMode, authToken, region,
                ReplicationGroupSettings.defaults(), Map.of());
    }

    public ReplicationGroup createReplicationGroup(String groupId, String description,
                                                   AuthMode authMode, String authToken, String region,
                                                   ReplicationGroupSettings settings,
                                                   Map<String, String> tags) {
        return createReplicationGroup(new CreateReplicationGroupRequest(groupId, description,
                authMode, authToken, region, null, null, null, null, null, null,
                null, null, null, null, null, null, settings, tags, null, null));
    }

    public ReplicationGroup createReplicationGroup(CreateReplicationGroupRequest request) {
        return createReplicationGroup(request, null);
    }

    /**
     * A snapshot's RDB a new group is created holding: loaded into its backend before the group is
     * stored or its proxy started, so no client sees the group before its data.
     */
    private record SnapshotSeed(String snapshotName, String rdbBase64) {
    }

    private ReplicationGroup createReplicationGroup(CreateReplicationGroupRequest request, SnapshotSeed seed) {
        ReplicationGroupSettings settings = request.settings() != null
                ? request.settings() : ReplicationGroupSettings.defaults();
        settings.validate();
        // In AWS ElastiCache, auth tokens require in-transit encryption.
        // Issue #4502: Reject upfront before provisioning rather than creating plaintext cache.
        requireTransitEncryptionWithAuthToken(request.authMode(), request.authToken(),
                settings.transitEncryptionEnabled());
        settings.validateTransitEncryption(effectiveTransitEncryption(request));
        // resolved with the other validations, before a port is taken or a container started
        ReplicationGroupSettings resolvedSettings =
                settings.withKmsKeyId(resolveKmsKeyArn(settings.kmsKeyId(), request.region()));
        List<String> userGroupReservation = reserveUserGroups(request);
        try {
            return createReplicationGroupWithSettings(request, resolvedSettings, seed);
        } finally {
            releaseUserGroups(userGroupReservation);
        }
    }

    static boolean isEngineVersionAtLeast(String version, String required) {
        if (version == null || version.isBlank()) {
            return true;
        }
        String[] vParts = version.split("\\.");
        String[] rParts = required.split("\\.");
        int max = Math.max(vParts.length, rParts.length);
        for (int i = 0; i < max; i++) {
            int v = i < vParts.length ? parseVersionPart(vParts[i]) : 0;
            int r = i < rParts.length ? parseVersionPart(rParts[i]) : 0;
            if (v != r) {
                return v > r;
            }
        }
        return true;
    }

    private static int parseVersionPart(String s) {
        try {
            return Integer.parseInt(s.replaceAll("\\D.*", ""));
        } catch (NumberFormatException e) {
            return 0;
        }
    }
    /**
     * Checks the user groups a create names and marks them in use until the create finishes,
     * under {@link #userGroupLock} so the check and the claim cannot straddle a DeleteUserGroup.
     */
    private List<String> reserveUserGroups(CreateReplicationGroupRequest request) {
        if (request.userGroupIds() == null || request.userGroupIds().isEmpty()) {
            return List.of();
        }
        String engine = engineFor(request);
        String engineVersion = request.engineVersion() != null ? request.engineVersion() : defaultEngineVersion(engine);
        boolean transitEncrypted = effectiveTransitEncryption(request);
        synchronized (userGroupLock) {
            List<String> reserved = new ArrayList<>();
            for (String userGroupId : request.userGroupIds()) {
                ElastiCacheUserGroup userGroup = getUserGroup(userGroupId);
                requireAssociable(userGroup, transitEncrypted, engine, engineVersion);
                reserved.add(userGroupReservationKey(userGroup.getUserGroupId()));
            }
            reserved.forEach(key -> reservedUserGroups.merge(key, 1, Integer::sum));
            return reserved;
        }
    }

    private void releaseUserGroups(List<String> reserved) {
        synchronized (userGroupLock) {
            reserved.forEach(key -> reservedUserGroups.computeIfPresent(key, (k, count) -> count > 1 ? count - 1 : null));
        }
    }

    // user groups are stored per account, so two accounts can each hold a group of the same id
    private String userGroupReservationKey(String userGroupId) {
        return userGroups.accountId() + "/" + userGroupId;
    }

    private ReplicationGroup createReplicationGroupWithSettings(CreateReplicationGroupRequest request,
                                                                ReplicationGroupSettings resolvedSettings,
                                                                SnapshotSeed seed) {
        String groupId = request.replicationGroupId();
        // Held until the group is persisted (or the attempt fails) so a concurrent
        // DeleteCacheParameterGroup sees the dependency before the stored-groups scan can.
        String parameterGroupReservation = reserveParameterGroup(request.cacheParameterGroupName(), request.region());
        try {
            // A standalone cache cluster of that id counts as taken, memcached included: see
            // provisioningIds, and cacheClusterIdTaken for the same test the other way round.
            if (groups.get(groupId).isPresent() || cacheClusters.get(groupId).isPresent()
                    || memcachedClusters.get(groupId).isPresent()) {
                throw new AwsException("ReplicationGroupAlreadyExists",
                        "Replication group " + groupId + " already exists.", 400);
            }
            // Claim the id for the whole provisioning attempt so a concurrent create can't race
            // ahead and be stopped by this request's handle-less rollback fallback.
            if (!provisioningIds.claim(groupId)) {
                throw new AwsException("ReplicationGroupAlreadyExists",
                        "Replication group " + groupId + " is already being created.", 400);
            }

            try {
                String engine = engineFor(request);
                String engineVersion = request.engineVersion() != null ? request.engineVersion() : defaultEngineVersion(engine);
                if (request.authMode() == AuthMode.IAM) {
                    requireIamEngineVersionCompatible(engine, engineVersion);
                    if (!isTransitEncryptionRequested(request)) {
                        throw new AwsException("InvalidParameterCombination",
                                "Transit encryption must be enabled to use IAM authentication.", 400);
                    }
                }
                if (resolveClusterEnabled(request)) {
                    return provisionClusterModeGroup(request, resolvedSettings);
                }
                return provisionSingleNodeGroup(request, resolvedSettings, seed);
            } finally {
                provisioningIds.release(groupId);
            }
        } finally {
            releaseParameterGroup(parameterGroupReservation);
        }
    }

    /**
     * Checks the parameter group exists and marks it in use for the calling create or modify, under the
     * same monitor {@link #deleteCacheParameterGroup} takes, so the existence check and the claim
     * can't straddle a delete. Returns the reservation key, or {@code null} when the request
     * names no parameter group, for the matching {@link #releaseParameterGroup} call.
     */
    private String reserveParameterGroup(String requestedName, String region) {
        if (requestedName == null || requestedName.isBlank()) {
            return null;
        }
        synchronized (lockFor(parameterGroupKey(region, requestedName))) {
            requireParameterGroup(requestedName, region);
            String reservation = parameterGroupReservationKey(region, requestedName);
            reservedParameterGroups.merge(reservation, 1, Integer::sum);
            return reservation;
        }
    }

    private void releaseParameterGroup(String reservation) {
        if (reservation == null) {
            return;
        }
        reservedParameterGroups.computeIfPresent(reservation,
                (key, holders) -> holders > 1 ? holders - 1 : null);
    }

    /**
     * Parameter groups are stored per account and Region, so a reservation is scoped the same way: the
     * account the store is currently prefixing keys with, then the group's key. Without that, one
     * account's or Region's in-flight request would block another's delete of its own group of the
     * same name.
     */
    private String parameterGroupReservationKey(String name) {
        return parameterGroupReservationKey(regionResolver.getRegion(), name);
    }

    private String parameterGroupReservationKey(String region, String name) {
        return parameterGroups.accountId() + "/" + parameterGroupKey(region, name);
    }

    private ReplicationGroup provisionSingleNodeGroup(CreateReplicationGroupRequest request,
                                                      ReplicationGroupSettings resolvedSettings,
                                                      SnapshotSeed seed) {
        String groupId = request.replicationGroupId();
        AuthMode authMode = request.authMode();
        int proxyPort = allocateProxyPort(request.port());
        String image = config.services().elasticache().defaultImage();

        LOG.infov("Creating replication group {0} with authMode={1} on proxy port {2}",
                groupId, authMode, String.valueOf(proxyPort));

        ElastiCacheContainerHandle handle = null;
        try {
            // A replication group record is metadata: its id, endpoint host and proxy port are
            // derived from configuration and need no Docker, so the group is created and reaches
            // 'available' even when no daemon is reachable. Only connecting to the cache needs
            // the container.
            // A snapshot is placed in the data directory before the server starts, so the server
            // loads it itself and no server version needs DEBUG.
            try {
                handle = seed == null
                        ? containerManager.tryStart(groupId, image, request.region())
                        : containerManager.tryStart(groupId, image, request.region(), seed.rdbBase64());
            } catch (ElastiCacheContainerManager.SnapshotRestoreException e) {
                LOG.warnv(e, "Failed to restore snapshot {0} into replication group {1}",
                        seed.snapshotName(), groupId);
                throw new AwsException("InvalidSnapshotState", "Failed to restore snapshot " + seed.snapshotName()
                        + " into replication group " + groupId + ": " + e.getMessage(), 400);
            }
            if (seed != null && handle == null) {
                throw new AwsException("InvalidReplicationGroupState", "Replication group " + groupId
                        + " has no running backend to restore snapshot " + seed.snapshotName() + " into.", 400);
            }

            String endpointHost = resolveEndpointHost();
            Endpoint endpoint = new Endpoint(endpointHost, proxyPort);
            ReplicationGroup group = new ReplicationGroup(
                    groupId, request.description(), ReplicationGroupStatus.AVAILABLE,
                    authMode, endpoint, Instant.now(), proxyPort);
            group.setAuthToken(request.authToken());
            group.setArn(regionResolver.buildArn("elasticache", request.region(),
                    "replicationgroup:" + groupId));
            group.setRegion(request.region());
            group.setNumCacheClusters(request.numCacheClusters() != null
                    ? validateRange("NumCacheClusters", request.numCacheClusters(), 1, 6)
                    : 1);
            applyCommonAttributes(group, request, resolvedSettings);

            if (handle != null) {
                group.setContainerId(handle.getContainerId());
                group.setContainerHost(handle.getHost());
                group.setContainerPort(handle.getPort());
            }

            synchronized (lockFor("rg:" + groupId)) {
                // Re-verify under userGroupLock immediately before publishing to close race window (#4502)
                synchronized (userGroupLock) {
                    if (group.getUserGroupIds() != null) {
                        for (String userGroupId : group.getUserGroupIds()) {
                            ElastiCacheUserGroup userGroup = getUserGroup(userGroupId);
                            requireAssociable(userGroup, group.isEncryptedInTransit(), group.getEngine(), group.getEngineVersion());
                        }
                    }
                    groups.put(groupId, group);
                }
                if (handle != null) {
                    proxyManager.startProxy(groupId, authMode, proxyPort,
                            handle.getHost(), handle.getPort(),
                            groupAuthenticator(groups.accountId(), groupId));
                } else {
                    LOG.warnv("Replication group {0} created without a backing cache container: no "
                            + "Docker daemon is reachable. Metadata operations work; connections to "
                            + "the cache do not until a daemon appears.", groupId);
                }
                // Under the same monitor as the put, for the reason given on recordsHoldingTheirPort.
                recordsHoldingTheirPort.add(recordKey(groups.accountId(), groupId));
            }

            LOG.infov("Replication group {0} created, endpoint={1}:{2}", groupId, endpointHost, String.valueOf(proxyPort));
            return group;
        } catch (RuntimeException e) {
            LOG.warnv("Replication group {0} provisioning failed, rolling back: {1}", groupId, e.getMessage());
            rollbackReplicationGroup(groupId, handle, proxyPort);
            throw e;
        }
    }

    private ReplicationGroup provisionClusterModeGroup(CreateReplicationGroupRequest request,
                                                       ReplicationGroupSettings resolvedSettings) {
        String groupId = request.replicationGroupId();
        AuthMode authMode = request.authMode();
        int numNodeGroups = request.numNodeGroups() != null
                ? validateNumNodeGroups(request.numNodeGroups())
                : 1;
        int replicasPerNodeGroup = request.replicasPerNodeGroup() != null
                ? validateRange("ReplicasPerNodeGroup", request.replicasPerNodeGroup(), 0, 5)
                : 0;
        String image = config.services().elasticache().defaultImage();
        String endpointHost = resolveClusterAnnounceHost();
        String announceIp = resolveAnnounceIp(endpointHost);

        LOG.infov("Creating cluster-mode replication group {0} with {1} node group(s), {2} replica(s) each",
                groupId, String.valueOf(numNodeGroups), String.valueOf(replicasPerNodeGroup));

        List<ClusterNode> nodes = new ArrayList<>();
        List<ElastiCacheContainerHandle> handles = new ArrayList<>();
        List<String> startedProxyKeys = new ArrayList<>();
        String inFlightMemberId = null;
        try {
            for (int shard = 0; shard < numNodeGroups; shard++) {
                String nodeGroupId = String.format("%04d", shard + 1);
                int[] slots = ValkeyClusterFormation.slotRange(shard, numNodeGroups);
                for (int member = 0; member <= replicasPerNodeGroup; member++) {
                    String memberId = groupId + "-" + nodeGroupId + "-" + String.format("%03d", member + 1);
                    // The group's Port is reported from the first node's proxy port, so only that
                    // node can honor a requested port; the rest take whatever is free.
                    Integer requestedPort = nodes.isEmpty() ? request.port() : null;
                    nodes.add(new ClusterNode(memberId, nodeGroupId, member == 0,
                            allocateProxyPort(requestedPort), slots[0] + "-" + slots[1]));
                }
            }

            List<ValkeyClusterFormation.Node> formationNodes = new ArrayList<>(nodes.size());
            for (ClusterNode node : nodes) {
                inFlightMemberId = node.getMemberClusterId();
                ElastiCacheContainerHandle handle = containerManager.start(
                        node.getMemberClusterId(), image,
                        clusterNodeFlags(endpointHost, announceIp, node.getProxyPort()), request.region());
                inFlightMemberId = null;
                handles.add(handle);
                node.setContainerId(handle.getContainerId());
                node.setContainerHost(handle.getHost());
                node.setContainerPort(handle.getPort());
                String networkIp = handle.getNetworkIp() != null ? handle.getNetworkIp() : handle.getHost();
                formationNodes.add(new ValkeyClusterFormation.Node(
                        handle.getHost(), handle.getPort(), networkIp,
                        Integer.parseInt(node.getNodeGroupId()) - 1, node.isPrimary()));
            }

            clusterFormation.form(groupId, formationNodes, numNodeGroups);

            for (int i = 0; i < nodes.size(); i++) {
                ClusterNode node = nodes.get(i);
                ElastiCacheContainerHandle handle = handles.get(i);
                proxyManager.startProxy(node.getMemberClusterId(), authMode, node.getProxyPort(),
                        handle.getHost(), handle.getPort(),
                        groupAuthenticator(groups.accountId(), groupId));
                startedProxyKeys.add(node.getMemberClusterId());
            }

            Endpoint configurationEndpoint = new Endpoint(endpointHost, nodes.getFirst().getProxyPort());
            ReplicationGroup group = new ReplicationGroup(
                    groupId, request.description(), ReplicationGroupStatus.AVAILABLE,
                    authMode, configurationEndpoint, Instant.now(), nodes.getFirst().getProxyPort());
            group.setAuthToken(request.authToken());
            group.setArn(regionResolver.buildArn("elasticache", request.region(),
                    "replicationgroup:" + groupId));
            group.setRegion(request.region());
            group.setClusterEnabled(true);
            group.setNumNodeGroups(numNodeGroups);
            group.setReplicasPerNodeGroup(replicasPerNodeGroup);
            group.setNumCacheClusters(nodes.size());
            group.setClusterNodes(nodes);
            applyCommonAttributes(group, request, resolvedSettings);

            // Re-verify under userGroupLock immediately before publishing to close race window (#4502)
            synchronized (userGroupLock) {
                if (group.getUserGroupIds() != null) {
                    for (String userGroupId : group.getUserGroupIds()) {
                        ElastiCacheUserGroup userGroup = getUserGroup(userGroupId);
                        requireAssociable(userGroup, group.isEncryptedInTransit(), group.getEngine(), group.getEngineVersion());
                    }
                }
                groups.put(groupId, group);
            }
            LOG.infov("Cluster-mode replication group {0} created, configuration endpoint={1}:{2}",
                    groupId, endpointHost, String.valueOf(configurationEndpoint.port()));
            return group;
        } catch (RuntimeException e) {
            LOG.warnv("Cluster-mode replication group {0} provisioning failed, rolling back: {1}",
                    groupId, e.getMessage());
            rollbackClusterModeGroup(groupId, startedProxyKeys, handles, inFlightMemberId,
                    nodes.stream().map(ClusterNode::getProxyPort).toList());
            throw e;
        }
    }

    /** AWS settles a configuration naming a CloudWatch Logs group that does not exist to an error. */
    private LogDeliveryConfiguration settleLogDelivery(LogDeliveryConfiguration configuration, String region) {
        if ("cloudwatch-logs".equals(configuration.destinationType())
                && !logsService.logGroupExists(configuration.logGroup(), region)) {
            return configuration.failed(CloudWatchLogsService.missingLogGroupReason(configuration.logGroup()));
        }
        return configuration;
    }

    private void applyCommonAttributes(ReplicationGroup group, CreateReplicationGroupRequest request,
                                       ReplicationGroupSettings resolvedSettings) {
        group.setEngine(engineFor(request));
        if (request.userGroupIds() != null) {
            request.userGroupIds().forEach(id -> group.getUserGroupIds().add(normalizeUserGroupId(id)));
        }
        group.setEngineVersion(request.engineVersion() != null && !request.engineVersion().isBlank()
                ? request.engineVersion()
                : defaultEngineVersion(group.getEngine()));
        group.setCacheNodeType(request.cacheNodeType() != null && !request.cacheNodeType().isBlank()
                ? request.cacheNodeType()
                : "cache.t4g.micro");
        group.setCacheParameterGroupName(request.cacheParameterGroupName());
        group.setCacheSubnetGroupName(request.cacheSubnetGroupName());
        group.setSecurityGroupIds(request.securityGroupIds());
        group.setLogDeliveryConfigurations(request.logDeliveryConfigurations().stream()
                .map(c -> settleLogDelivery(c, request.region())).toList());
        group.setAutomaticFailoverEnabled(Boolean.TRUE.equals(request.automaticFailoverEnabled()));
        group.setMultiAzEnabled(Boolean.TRUE.equals(request.multiAzEnabled()));
        group.setSnapshotWindow(ReplicationGroupSettings.DEFAULT_SNAPSHOT_WINDOW);
        resolvedSettings.applyTo(group);
        if (request.tags() != null && !request.tags().isEmpty()) {
            group.setTags(new LinkedHashMap<>(request.tags()));
        }
    }

    private static boolean isTransitEncryptionRequested(CreateReplicationGroupRequest request) {
        return request.settings() != null && Boolean.TRUE.equals(request.settings().transitEncryptionEnabled());
    }

    private static void requireTransitEncryptionWithAuthToken(AuthMode authMode, String authToken,
                                                              Boolean transitEncryptionEnabled) {
        boolean hasAuthToken = (authToken != null && !authToken.isBlank())
                || authMode == AuthMode.PASSWORD;
        if (hasAuthToken && Boolean.FALSE.equals(transitEncryptionEnabled)) {
            throw new AwsException("InvalidParameterCombination",
                    "Transit encryption must be enabled to use an auth token.", 400);
        }
    }

    private static boolean effectiveTransitEncryption(CreateReplicationGroupRequest request) {
        if (request.settings() != null && request.settings().transitEncryptionEnabled() != null) {
            return request.settings().transitEncryptionEnabled();
        }
        return request.authMode() == AuthMode.PASSWORD
                || (request.authToken() != null && !request.authToken().isBlank());
    }

    private String engineFor(CreateReplicationGroupRequest request) {
        return request.engine() != null && !request.engine().isBlank()
                ? normalizeEngine(request.engine())
                : defaultEngineForImage();
    }

    private static String defaultEngineVersion(String engine) {
        if ("memcached".equals(engine)) {
            return ElastiCacheMemcachedService.ENGINE_VERSION;
        }
        return "valkey".equals(engine) ? "8.1" : "7.1";
    }

    private String defaultEngineForImage() {
        String image = config.services().elasticache().defaultImage();
        return image != null && image.contains("valkey") ? "valkey" : "redis";
    }

    /**
     * Cluster mode follows AWS's signal — the parameter group — plus the request shapes that
     * imply it: an explicit ClusterMode, or more than one node group. ClusterMode
     * {@code compatible} — the mid-migration state — is deliberately not modelled; it enables
     * cluster mode only when one of the other signals also does.
     */
    private boolean resolveClusterEnabled(CreateReplicationGroupRequest request) {
        if ("enabled".equalsIgnoreCase(request.clusterMode())) {
            return true;
        }
        String parameterGroupName = request.cacheParameterGroupName();
        if (parameterGroupName != null && enablesClusterMode(parameterGroupName, request.region())) {
            return true;
        }
        return request.numNodeGroups() != null && request.numNodeGroups() > 1;
    }

    /** Whether the parameter group is a default one for cluster mode, or a custom one that sets cluster-enabled. */
    private boolean enablesClusterMode(String parameterGroupName, String region) {
        return parameterGroupName.endsWith(".cluster.on") || findParameterGroup(parameterGroupName, region)
                .map(group -> "yes".equalsIgnoreCase(group.getParameters().get("cluster-enabled")))
                .orElse(false);
    }

    /**
     * Refuses a parameter group of another family than that of the version the replication group has, or that the same
     * request upgrades it to, as AWS was recorded refusing a create:
     * https://github.com/aws/aws-emulator-evaluation-suite/blob/8105249defdbe2bc58a38aabfe5ac240df3eb4e3/behavioral/elasticache/check_cluster_mode_group_with_cluster_disabled_parameter_group_rejected.py
     * A version of no known family takes any. Without a version in the request, the family of the current parameter
     * group is taken too: an earlier upgrade can have set it, while Floci kept the version.
     */
    private void requireFamilyOfItsVersion(ReplicationGroup group, ParameterGroupChange change, String region) {
        String engine = change.engine() == null ? group.getEngine() : change.engine();
        String version = change.engineVersion() == null ? group.getEngineVersion() : change.engineVersion();
        String found = requireParameterGroup(change.name(), region).getFamily();
        if (change.engineVersion() == null && group.getCacheParameterGroupName() != null
                && findParameterGroup(group.getCacheParameterGroupName(), region)
                        .filter(current -> found.equals(current.getFamily())).isPresent()) {
            return;
        }
        ENGINE_VERSIONS.stream()
                .filter(known -> known.engine().equalsIgnoreCase(engine)
                        && (version + ".").startsWith(known.engineVersion() + "."))
                .map(CacheEngineVersion::family).findFirst().filter(family -> !family.equals(found))
                .ifPresent(family -> {
                    throw new AwsException("InvalidParameterCombination", "Expected a parameter group of family "
                            + family + " but found one of family " + found, 400);
                });
    }

    /**
     * Refuses a parameter group that would turn cluster mode on or off, in the words AWS answers with
     * (https://github.com/hashicorp/terraform-provider-aws/issues/35636). The code is inferred: it is the one of the
     * same refusal for the databases parameter (https://github.com/pulumi/pulumi-aws/issues/427).
     */
    private void requireSameClusterMode(ReplicationGroup group, String parameterGroupName, String region) {
        if (enablesClusterMode(parameterGroupName, region) != group.isClusterEnabled()) {
            throw new AwsException("InvalidParameterValue", "The parameter cluster-enabled has a different value in "
                    + "the requested parameter group than the current parameter group. This parameter value cannot "
                    + "be changed for a cache cluster.", 400);
        }
    }

    /**
     * Nodes announce the cluster announce hostname as their preferred endpoint, so MOVED/ASK
     * redirects and CLUSTER SLOTS hand clients the exact name floci reports as the configuration
     * endpoint — how (or whether) that name resolves inside floci's own container is irrelevant.
     * The best-effort IPv4 stays announced for consumers that read the address fields instead.
     */
    private static List<String> clusterNodeFlags(String endpointHost, String announceIp, int proxyPort) {
        return List.of(
                "--cluster-enabled", "yes",
                "--cluster-announce-hostname", endpointHost,
                "--cluster-preferred-endpoint-type", "hostname",
                "--cluster-announce-client-ipv4", announceIp,
                "--cluster-announce-port", String.valueOf(proxyPort),
                "--cluster-announce-bus-port", "16379");
    }

    private static String resolveAnnounceIp(String endpointHost) {
        try {
            for (InetAddress address : InetAddress.getAllByName(endpointHost)) {
                if (address instanceof Inet4Address) {
                    return address.getHostAddress();
                }
            }
        } catch (UnknownHostException e) {
            LOG.warnv("Could not resolve {0} to an IPv4 for cluster announce, using 127.0.0.1: {1}",
                    endpointHost, e.getMessage());
        }
        return "127.0.0.1";
    }

    private static int validateRange(String parameterName, int value, int min, int max) {
        if (value < min || value > max) {
            throw new AwsException("InvalidParameterValue",
                    parameterName + " must be between " + min + " and " + max + ".", 400);
        }
        return value;
    }

    /** 500 is AWS's raised NumNodeGroups quota (the default is 90; 500 with a limit increase). */
    private static final int MAX_NODE_GROUPS = 500;

    private static int validateNumNodeGroups(int value) {
        if (value > MAX_NODE_GROUPS) {
            throw new AwsException("NodeGroupsPerReplicationGroupQuotaExceeded",
                    "The request cannot be processed because it would exceed the maximum allowed"
                            + " number of node groups (shards) in a single replication group."
                            + " The maximum is " + MAX_NODE_GROUPS + ".", 400);
        }
        return validateRange("NumNodeGroups", value, 1, MAX_NODE_GROUPS);
    }

    private void rollbackClusterModeGroup(String groupId, List<String> startedProxyKeys,
                                          List<ElastiCacheContainerHandle> handles,
                                          String inFlightMemberId, Collection<Integer> proxyPorts) {
        for (String proxyKey : startedProxyKeys) {
            try {
                proxyManager.stopProxy(proxyKey);
            } catch (RuntimeException e) {
                LOG.warnv("Error stopping proxy {0} during rollback of group {1}: {2}",
                        proxyKey, groupId, e.getMessage());
            }
        }
        for (ElastiCacheContainerHandle handle : handles) {
            try {
                containerManager.stop(handle);
            } catch (RuntimeException e) {
                LOG.warnv("Error stopping container {0} during rollback of group {1}: {2}",
                        handle.getContainerId(), groupId, e.getMessage());
            }
        }
        if (inFlightMemberId != null) {
            try {
                containerManager.stopByGroupId(inFlightMemberId);
            } catch (RuntimeException e) {
                LOG.warnv("Error stopping in-flight container {0} during rollback of group {1}: {2}",
                        inFlightMemberId, groupId, e.getMessage());
            }
        }
        for (int port : proxyPorts) {
            releaseProxyPort(port);
        }
    }

    @Override
    public void beforeReset() {
        proxyManager.stopAllForReset();
        containerManager.stopAllForReset();
        memcachedContainerManager.stopAllForReset();
    }

    @Override
    public void clear() {
        usedPorts.clear();
        recordsHoldingTheirPort.clear();
        securedClusterReplication.clear();
    }

    /**
     * Brings the data plane back up for every group restored from disk. Invoked from
     * {@link ElastiCacheStartupHook} after {@code storageFactory.loadAll()}, alongside the other
     * services that restore persisted runtime. Only topology survives a restart — containers,
     * proxies and port reservations are process-local — so each group is re-provisioned from
     * its persisted record, and a group whose data plane cannot come back is reported
     * {@code create-failed} instead of available.
     *
     * <p>A group that is not re-provisioned is worse than one that is reported failed. Its
     * status stays {@code available} with nothing behind the endpoint, so the control plane
     * answers healthy while every connection fails, and the proxy port it still advertises is
     * free for the next create to take — pointing the old endpoint at an unrelated cache rather
     * than failing cleanly.
     *
     * <p>Standalone Redis and Valkey cache clusters are restored the same way, and must be: they
     * are the same Valkey container behind the same auth proxy on a port from the same range as a
     * cluster-mode-disabled group, so leaving them out would reproduce exactly the state above
     * for the one shape that reaches Floci through {@code aws_elasticache_cluster}. Memcached
     * clusters are {@code ElastiCacheMemcachedService}'s to restore, from its own store.
     *
     * <p>Container restarts and cluster formation can take a readiness timeout and a formation
     * timeout per group, so the data-plane work runs in the background and must not delay
     * emulator readiness. Records are marked {@code creating} synchronously, each proxy port
     * reserved at the same time, before any request can claim it, and flip to {@code available}
     * or to the failure status their store models as their restoration finishes.
     */
    public CompletableFuture<Void> restorePersistedRuntime() {
        // Every account's records, each written back under the account that owns it: there is no
        // request context at boot, so the plain scan and put see and write the default account only,
        // leaving other accounts' groups without a data plane and their ports free for the next create.
        // Records stored before account prefixing are moved under the default account first, as
        // get() would on first read. Restored in place, they would come back on every boot and
        // outlive a delete, which only removes the prefixed key.
        String defaultAccountId = regionResolver.getDefaultAccountId();
        groups.migrateLegacyEntries(defaultAccountId, key -> !key.contains("/"),
                ReplicationGroup::getReplicationGroupId, group -> true);
        cacheClusters.migrateLegacyEntries(defaultAccountId, key -> !key.contains("/"),
                CacheCluster::getCacheClusterId, cluster -> true);
        List<AccountEntry<ReplicationGroup>> clusterModeToRestore = new ArrayList<>();
        List<AccountEntry<ReplicationGroup>> singleNodeToRestore = new ArrayList<>();
        List<AccountEntry<CacheCluster>> cacheClustersToRestore = new ArrayList<>();
        for (AccountEntry<ReplicationGroup> entry : groups.scanAllAccountEntries(k -> true)) {
            ReplicationGroup group = entry.value();
            if (group.getStatus() == ReplicationGroupStatus.DELETING) {
                continue;
            }
            if (group.isClusterEnabled() && !group.getClusterNodes().isEmpty()) {
                reserveClusterModeGroup(entry, clusterModeToRestore);
            } else {
                reserveSingleNodeGroup(entry, singleNodeToRestore);
            }
            groups.putForAccount(entry.accountId(), entry.key(), group);
        }
        for (AccountEntry<CacheCluster> entry : cacheClusters.scanAllAccountEntries(k -> true)) {
            if (entry.value().getCacheClusterStatus() == CacheClusterStatus.DELETING) {
                continue;
            }
            reserveCacheCluster(entry, cacheClustersToRestore);
            cacheClusters.putForAccount(entry.accountId(), entry.key(), entry.value());
        }
        if (clusterModeToRestore.isEmpty() && singleNodeToRestore.isEmpty()
                && cacheClustersToRestore.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }
        LOG.infov("Restoring {0} cluster-mode and {1} single-node replication group(s) and {2} "
                        + "standalone cache cluster(s) in the background",
                String.valueOf(clusterModeToRestore.size()), String.valueOf(singleNodeToRestore.size()),
                String.valueOf(cacheClustersToRestore.size()));
        return CompletableFuture.runAsync(() -> {
            clusterModeToRestore.forEach(this::restoreClusterModeGroup);
            singleNodeToRestore.forEach(this::restoreSingleNodeGroup);
            cacheClustersToRestore.forEach(this::restoreCacheCluster);
        });
    }

    private void reserveClusterModeGroup(AccountEntry<ReplicationGroup> entry,
                                         List<AccountEntry<ReplicationGroup>> toRestore) {
        ReplicationGroup group = entry.value();
        List<Integer> reserved = new ArrayList<>();
        try {
            for (ClusterNode node : group.getClusterNodes()) {
                node.setProxyPort(reserveOrAllocateProxyPort(node.getProxyPort()));
                reserved.add(node.getProxyPort());
            }
            group.setStatus(ReplicationGroupStatus.CREATING);
            toRestore.add(entry);
        } catch (RuntimeException e) {
            reserved.forEach(this::releaseProxyPort);
            group.setStatus(ReplicationGroupStatus.CREATE_FAILED);
            group.setConfigurationEndpoint(null);
            LOG.warnv(e, "Failed to restore cluster-mode replication group {0}",
                    group.getReplicationGroupId());
        }
    }

    /**
     * Reserves the port a cluster-mode-disabled group comes back advertising and marks it
     * {@code creating} for {@link #restoreSingleNodeGroup}. The endpoint host is re-derived from
     * configuration rather than replayed from the record, so a group restored under a changed
     * {@code FLOCI_HOSTNAME} advertises the name this process actually answers to.
     */
    private void reserveSingleNodeGroup(AccountEntry<ReplicationGroup> entry,
                                        List<AccountEntry<ReplicationGroup>> toRestore) {
        ReplicationGroup group = entry.value();
        try {
            group.setProxyPort(reserveOrAllocateProxyPort(group.getProxyPort()));
            group.setConfigurationEndpoint(new Endpoint(resolveEndpointHost(), group.getProxyPort()));
            group.setStatus(ReplicationGroupStatus.CREATING);
            // The reservation above succeeded, so this process owns the port whether or not it is
            // the one the record came back with. Without this the delete path would decline to
            // free a port nothing else holds, and the reservation would outlive the group.
            recordsHoldingTheirPort.add(recordKey(entry.accountId(), group.getReplicationGroupId()));
            toRestore.add(entry);
        } catch (RuntimeException e) {
            group.setStatus(ReplicationGroupStatus.CREATE_FAILED);
            group.setConfigurationEndpoint(null);
            LOG.warnv(e, "Failed to restore replication group {0}", group.getReplicationGroupId());
        }
    }

    /**
     * Reserves the proxy port a standalone cache cluster comes back advertising and marks it
     * {@code creating} for {@link #restoreCacheCluster}, the same pair of steps
     * {@link #reserveSingleNodeGroup} performs for a cluster-mode-disabled group. As there, the
     * endpoint host is re-derived from configuration rather than replayed, so a cluster restored
     * under a changed {@code FLOCI_HOSTNAME} advertises the name this process answers to.
     *
     * <p>A cluster whose port cannot be reserved is reported {@code restore-failed}, the status
     * AWS models on {@code CacheCluster}; a replication group reports {@code create-failed},
     * which is the value its own model carries.
     */
    private void reserveCacheCluster(AccountEntry<CacheCluster> entry, List<AccountEntry<CacheCluster>> toRestore) {
        CacheCluster cluster = entry.value();
        String clusterId = cluster.getCacheClusterId();
        try {
            Endpoint persisted = cluster.getConfigurationEndpoint();
            int proxyPort = reserveOrAllocateProxyPort(persisted != null ? persisted.port() : 0);
            cluster.setConfigurationEndpoint(new Endpoint(resolveEndpointHost(), proxyPort));
            cluster.setCacheClusterStatus(CacheClusterStatus.CREATING);
            recordsHoldingTheirPort.add(recordKey(entry.accountId(), clusterId));
            toRestore.add(entry);
        } catch (RuntimeException e) {
            cluster.setCacheClusterStatus(CacheClusterStatus.RESTORE_FAILED);
            cluster.setConfigurationEndpoint(null);
            LOG.warnv(e, "Failed to restore cache cluster {0}", clusterId);
        }
    }

    /**
     * Restarts the container and auth proxy behind a standalone Redis or Valkey cache cluster,
     * the same pair {@link #provisionCacheCluster} creates. The cache comes back empty, as it
     * does for a replication group: only the record is persisted, never the keyspace.
     *
     * <p>Uses {@code tryStart} for the same reason the create path does: with no Docker daemon
     * reachable the cluster keeps its metadata and reports available without a container, rather
     * than being failed for a daemon that may appear later.
     *
     * <p>The container work runs outside the cluster's monitor, so a restore that may pull an
     * image does not hold a delete of the same cluster behind it. The write-back takes the
     * monitor and re-reads the record, because a delete taken while the container started has
     * already removed it.
     */
    private void restoreCacheCluster(AccountEntry<CacheCluster> entry) {
        String accountId = entry.accountId();
        CacheCluster cluster = entry.value();
        String clusterId = cluster.getCacheClusterId();
        String image = config.services().elasticache().defaultImage();
        try {
            ElastiCacheContainerHandle handle = containerManager.tryStart(clusterId, image,
                    regionResolver.regionOf(cluster.getArn()));
            synchronized (lockFor("cc:" + clusterId)) {
                if (cacheClusterRestoreTargetLost(accountId, clusterId)) {
                    abandonRestoredCacheClusterContainer(clusterId, handle);
                    return;
                }
                if (handle != null) {
                    cluster.setContainerId(handle.getContainerId());
                    cluster.setContainerHost(handle.getHost());
                    cluster.setContainerPort(handle.getPort());
                    startCacheClusterProxy(accountId, cluster, handle);
                } else {
                    // Cleared rather than left alone: whatever the record carried describes a
                    // container from the previous process, and nothing must read it as live.
                    cluster.setContainerId(null);
                    cluster.setContainerHost(null);
                    cluster.setContainerPort(0);
                    LOG.warnv("Cache cluster {0} restored without a backing cache container: no "
                            + "Docker daemon is reachable. Metadata operations work; connections to "
                            + "the cache do not until a daemon appears.", clusterId);
                }
                cluster.setCacheClusterStatus(CacheClusterStatus.AVAILABLE);
                cacheClusters.putForAccount(accountId, clusterId, cluster);
                LOG.infov("Restored cache cluster {0}, endpoint={1}:{2}", clusterId,
                        cluster.getConfigurationEndpoint().address(),
                        String.valueOf(cluster.getConfigurationEndpoint().port()));
            }
        } catch (RuntimeException e) {
            failCacheClusterRestore(accountId, cluster, e);
        }
    }

    /**
     * Whether the cache cluster a restore is about to write back is still there to write back to.
     * Callers must hold the cluster's monitor, for the reason given on
     * {@link #restoreTargetLost}.
     */
    private boolean cacheClusterRestoreTargetLost(String accountId, String clusterId) {
        return cacheClusters.getForAccount(accountId, clusterId)
                .map(current -> current.getCacheClusterStatus() == CacheClusterStatus.DELETING)
                .orElse(true);
    }

    /**
     * Drops the container a restore started for a cache cluster that was deleted while it ran.
     * The proxy port is deliberately not released here: the delete that removed the record
     * released it already, and a second release would return a port a later create has since
     * taken to the pool.
     */
    private void abandonRestoredCacheClusterContainer(String clusterId, ElastiCacheContainerHandle handle) {
        if (handle != null) {
            try {
                containerManager.stop(handle);
            } catch (RuntimeException e) {
                LOG.warnv("Error stopping container for deleted cache cluster {0}: {1}",
                        clusterId, e.getMessage());
            }
        }
        LOG.infov("Discarded the restored data plane for cache cluster {0}: it was deleted while "
                + "it was being restored", clusterId);
    }

    /**
     * Reports a cache cluster whose data plane could not be brought back as
     * {@code restore-failed} without deleting the record: the cluster still exists on the control
     * plane, it just has nothing behind it. Tears down whatever the attempt left running and
     * frees the port, so the next create can use it rather than leaking a reservation nothing
     * serves.
     *
     * <p>A cluster deleted while the failed attempt ran gets the teardown but no write-back and
     * no port release, for the reasons {@link #failSingleNodeRestore} gives.
     */
    private void failCacheClusterRestore(String accountId, CacheCluster cluster, RuntimeException cause) {
        String clusterId = cluster.getCacheClusterId();
        synchronized (lockFor("cc:" + clusterId)) {
            try {
                proxyManager.stopProxy(clusterId);
            } catch (RuntimeException e) {
                LOG.warnv("Error stopping proxy for cache cluster {0}: {1}", clusterId, e.getMessage());
            }
            try {
                containerManager.stopByGroupId(clusterId);
            } catch (RuntimeException e) {
                LOG.warnv("Error stopping container for cache cluster {0}: {1}", clusterId, e.getMessage());
            }
            if (cacheClusterRestoreTargetLost(accountId, clusterId)) {
                LOG.warnv(cause, "Failed to restore cache cluster {0}, which was deleted while it "
                        + "was being restored", clusterId);
                return;
            }
            Endpoint endpoint = cluster.getConfigurationEndpoint();
            if (endpoint != null && recordsHoldingTheirPort.remove(recordKey(accountId, clusterId))) {
                releaseProxyPort(endpoint.port());
            }
            cluster.setContainerId(null);
            cluster.setContainerHost(null);
            cluster.setContainerPort(0);
            cluster.setCacheClusterStatus(CacheClusterStatus.RESTORE_FAILED);
            cluster.setConfigurationEndpoint(null);
            try {
                cacheClusters.putForAccount(accountId, clusterId, cluster);
            } catch (RuntimeException persistFailure) {
                cause.addSuppressed(persistFailure);
            }
            LOG.warnv(cause, "Failed to restore cache cluster {0}", clusterId);
        }
    }

    /**
     * Restarts the container and auth proxy behind a cluster-mode-disabled group, the same pair
     * {@link #provisionSingleNodeGroup} creates. The cache comes back empty, as it does for
     * cluster-mode groups: only the topology is persisted, never the keyspace.
     *
     * <p>Uses {@code tryStart} for the same reason the create path does: with no Docker daemon
     * reachable, the group keeps its metadata and reports available without a container, rather
     * than being failed for a daemon that may appear later. A failure raised while the daemon
     * <em>is</em> reachable is a genuine container problem and fails the group.
     *
     * <p>The container work runs outside the group's monitor, as it does on create: a restore
     * that may pull an image must not hold a delete of the same group behind it. The write-back
     * takes the monitor and re-reads the record, because a delete taken while the container
     * started has already removed it.
     */
    private void restoreSingleNodeGroup(AccountEntry<ReplicationGroup> entry) {
        String accountId = entry.accountId();
        ReplicationGroup group = entry.value();
        String groupId = group.getReplicationGroupId();
        String image = config.services().elasticache().defaultImage();
        try {
            ElastiCacheContainerHandle handle = containerManager.tryStart(groupId, image,
                    regionResolver.regionOf(group.getArn()));
            synchronized (lockFor("rg:" + groupId)) {
                if (restoreTargetLost(accountId, groupId)) {
                    abandonRestoredContainer(groupId, handle);
                    return;
                }
                if (handle != null) {
                    group.setContainerId(handle.getContainerId());
                    group.setContainerHost(handle.getHost());
                    group.setContainerPort(handle.getPort());
                    proxyManager.startProxy(groupId, group.getAuthMode(), group.getProxyPort(),
                            handle.getHost(), handle.getPort(),
                            groupAuthenticator(accountId, groupId));
                } else {
                    // Cleared rather than left alone: whatever the record carried describes a
                    // container from the previous process, and nothing must read it as live.
                    group.setContainerId(null);
                    group.setContainerHost(null);
                    group.setContainerPort(0);
                    LOG.warnv("Replication group {0} restored without a backing cache container: no "
                            + "Docker daemon is reachable. Metadata operations work; connections to "
                            + "the cache do not until a daemon appears.", groupId);
                }
                group.setStatus(ReplicationGroupStatus.AVAILABLE);
                groups.putForAccount(accountId, groupId, group);
                LOG.infov("Restored replication group {0}, endpoint={1}:{2}", groupId,
                        group.getConfigurationEndpoint().address(),
                        String.valueOf(group.getProxyPort()));
            }
        } catch (RuntimeException e) {
            failSingleNodeRestore(accountId, group, e);
        }
    }

    /**
     * Whether the record a restore is about to write back is still there to write back to. Callers
     * must hold the group's monitor: a delete taken while the container work ran removed the record
     * under that same monitor, and a restore that put its group back afterwards would resurrect a
     * group the caller was told had been deleted, as {@code available}, with a fresh container
     * behind it.
     */
    private boolean restoreTargetLost(String accountId, String groupId) {
        return groups.getForAccount(accountId, groupId)
                .map(current -> current.getStatus() == ReplicationGroupStatus.DELETING)
                .orElse(true);
    }

    /**
     * Drops the container a restore started for a group that was deleted while it ran. The proxy
     * port is deliberately not released: the delete that removed the record released it already,
     * and releasing it a second time would return a port a later create has since taken to the
     * pool, letting two groups be handed the same one.
     */
    private void abandonRestoredContainer(String groupId, ElastiCacheContainerHandle handle) {
        if (handle != null) {
            try {
                containerManager.stop(handle);
            } catch (RuntimeException e) {
                LOG.warnv("Error stopping container for deleted replication group {0}: {1}",
                        groupId, e.getMessage());
            }
        }
        LOG.infov("Discarded the restored data plane for replication group {0}: it was deleted "
                + "while it was being restored", groupId);
    }

    /**
     * Reports a group whose data plane could not be brought back, without deleting the record:
     * the group still exists on the control plane, it just has nothing behind it. Tears down
     * whatever the attempt left running and frees the port, so the next create can use it rather
     * than leaking a reservation nothing serves.
     *
     * <p>A group deleted while the failed attempt ran gets the teardown but no write-back and no
     * port release: reporting {@code create-failed} would put a deleted group back, and the
     * delete released the port itself.
     */
    private void failSingleNodeRestore(String accountId, ReplicationGroup group, RuntimeException cause) {
        String groupId = group.getReplicationGroupId();
        synchronized (lockFor("rg:" + groupId)) {
            try {
                proxyManager.stopProxy(groupId);
            } catch (RuntimeException e) {
                LOG.warnv("Error stopping proxy for replication group {0}: {1}", groupId, e.getMessage());
            }
            try {
                containerManager.stopByGroupId(groupId);
            } catch (RuntimeException e) {
                LOG.warnv("Error stopping container for replication group {0}: {1}", groupId, e.getMessage());
            }
            if (restoreTargetLost(accountId, groupId)) {
                LOG.warnv(cause, "Failed to restore replication group {0}, which was deleted while "
                        + "it was being restored", groupId);
                return;
            }
            // Dropped from the holders as it is released, so the delete of a failed group does
            // not free the port a second time and hand a live record's port to the next create.
            if (recordsHoldingTheirPort.remove(recordKey(accountId, groupId))) {
                releaseProxyPort(group.getProxyPort());
            }
            group.setContainerId(null);
            group.setContainerHost(null);
            group.setContainerPort(0);
            group.setStatus(ReplicationGroupStatus.CREATE_FAILED);
            group.setConfigurationEndpoint(null);
            try {
                groups.putForAccount(accountId, groupId, group);
            } catch (RuntimeException persistFailure) {
                cause.addSuppressed(persistFailure);
            }
            LOG.warnv(cause, "Failed to restore replication group {0}", groupId);
        }
    }

    /**
     * Restarts the containers, cluster formation and proxies behind a cluster-mode group. Like
     * {@link #restoreSingleNodeGroup}, the container work runs outside the group's monitor and
     * only the write-back takes it, so a delete that ran in the meantime is seen before the
     * group is put back.
     */
    private void restoreClusterModeGroup(AccountEntry<ReplicationGroup> entry) {
        String accountId = entry.accountId();
        ReplicationGroup group = entry.value();
        String groupId = group.getReplicationGroupId();
        String image = config.services().elasticache().defaultImage();
        String endpointHost = resolveClusterAnnounceHost();
        String announceIp = resolveAnnounceIp(endpointHost);
        List<ClusterNode> nodes = group.getClusterNodes();

        List<ElastiCacheContainerHandle> handles = new ArrayList<>();
        List<String> startedProxyKeys = new ArrayList<>();
        List<Integer> reservedPorts = nodes.stream().map(ClusterNode::getProxyPort).toList();
        String inFlightMemberId = null;
        try {
            List<ValkeyClusterFormation.Node> formationNodes = new ArrayList<>(nodes.size());
            for (ClusterNode node : nodes) {
                inFlightMemberId = node.getMemberClusterId();
                ElastiCacheContainerHandle handle = containerManager.start(
                        node.getMemberClusterId(), image,
                        clusterNodeFlags(endpointHost, announceIp, node.getProxyPort()),
                        regionResolver.regionOf(group.getArn()));
                inFlightMemberId = null;
                handles.add(handle);
                node.setContainerId(handle.getContainerId());
                node.setContainerHost(handle.getHost());
                node.setContainerPort(handle.getPort());
                String networkIp = handle.getNetworkIp() != null ? handle.getNetworkIp() : handle.getHost();
                formationNodes.add(new ValkeyClusterFormation.Node(
                        handle.getHost(), handle.getPort(), networkIp,
                        Integer.parseInt(node.getNodeGroupId()) - 1, node.isPrimary()));
            }

            clusterFormation.form(groupId, formationNodes, group.getNumNodeGroups());

            synchronized (lockFor("rg:" + groupId)) {
                if (restoreTargetLost(accountId, groupId)) {
                    // No ports: the delete that removed the record released every one of them.
                    rollbackClusterModeGroup(groupId, startedProxyKeys, handles, inFlightMemberId,
                            List.of());
                    LOG.infov("Discarded the restored data plane for cluster-mode replication group "
                            + "{0}: it was deleted while it was being restored", groupId);
                    return;
                }
                for (int i = 0; i < nodes.size(); i++) {
                    ClusterNode node = nodes.get(i);
                    ElastiCacheContainerHandle handle = handles.get(i);
                    proxyManager.startProxy(node.getMemberClusterId(), group.getAuthMode(), node.getProxyPort(),
                            handle.getHost(), handle.getPort(),
                            groupAuthenticator(accountId, groupId));
                    startedProxyKeys.add(node.getMemberClusterId());
                }

                group.setConfigurationEndpoint(new Endpoint(endpointHost, nodes.getFirst().getProxyPort()));
                group.setStatus(ReplicationGroupStatus.AVAILABLE);
                groups.putForAccount(accountId, groupId, group);
                LOG.infov("Restored cluster-mode replication group {0}: {1} node(s), configuration endpoint={2}:{3}",
                        groupId, String.valueOf(nodes.size()), endpointHost,
                        String.valueOf(group.getConfigurationEndpoint().port()));
            }
        } catch (RuntimeException e) {
            failClusterModeRestore(accountId, group, startedProxyKeys, handles, inFlightMemberId, reservedPorts, e);
        }
    }

    /**
     * Reports a cluster-mode group whose data plane could not be brought back, mirroring
     * {@link #failSingleNodeRestore}: the record stays, reporting {@code create-failed} with no
     * endpoint, unless a delete removed it while the attempt ran. In that case the rollback still
     * runs but the ports are left to the delete that released them, and nothing is written back.
     */
    private void failClusterModeRestore(String accountId, ReplicationGroup group, List<String> startedProxyKeys,
                                        List<ElastiCacheContainerHandle> handles,
                                        String inFlightMemberId, Collection<Integer> reservedPorts,
                                        RuntimeException cause) {
        String groupId = group.getReplicationGroupId();
        synchronized (lockFor("rg:" + groupId)) {
            boolean lost = restoreTargetLost(accountId, groupId);
            rollbackClusterModeGroup(groupId, startedProxyKeys, handles, inFlightMemberId,
                    lost ? List.of() : reservedPorts);
            if (lost) {
                LOG.warnv(cause, "Failed to restore cluster-mode replication group {0}, which was "
                        + "deleted while it was being restored", groupId);
                return;
            }
            for (ClusterNode node : group.getClusterNodes()) {
                node.setContainerId(null);
                node.setContainerHost(null);
                node.setContainerPort(0);
            }
            group.setStatus(ReplicationGroupStatus.CREATE_FAILED);
            group.setConfigurationEndpoint(null);
            try {
                groups.putForAccount(accountId, groupId, group);
            } catch (RuntimeException persistFailure) {
                cause.addSuppressed(persistFailure);
            }
            LOG.warnv(cause, "Failed to restore cluster-mode replication group {0}", groupId);
        }
    }

    private void rollbackReplicationGroup(String groupId, ElastiCacheContainerHandle handle, int proxyPort) {
        try {
            if (handle != null) {
                proxyManager.stopProxy(groupId);
            }
        } catch (RuntimeException e) {
            LOG.warnv("Error stopping proxy for replication group {0}: {1}", groupId, e.getMessage());
        }
        try {
            if (handle != null) {
                containerManager.stop(handle);
            } else {
                // No handle: a readiness timeout throws before start() can return one.
                containerManager.stopByGroupId(groupId);
            }
        } catch (RuntimeException e) {
            LOG.warnv("Error stopping container for replication group {0}: {1}", groupId, e.getMessage());
        } finally {
            groups.delete(groupId);
            recordsHoldingTheirPort.remove(recordKey(groups.accountId(), groupId));
            releaseProxyPort(proxyPort);
        }
    }

    public ReplicationGroup getReplicationGroup(String groupId) {
        return groups.get(groupId).orElseThrow(() ->
                new AwsException("ReplicationGroupNotFoundFault",
                        "Replication group " + groupId + " not found.", 404));
    }

    public Collection<ReplicationGroup> listReplicationGroups(String filterGroupId) {
        if (filterGroupId != null && !filterGroupId.isBlank()) {
            return groups.get(filterGroupId).filter(g -> regionResolver.inRequestRegion(g.getArn()))
                    .map(List::of)
                    .orElseThrow(() -> new AwsException("ReplicationGroupNotFoundFault",
                            "Replication group " + filterGroupId + " not found.", 404));
        }
        return groups.scan(k -> true).stream().filter(g -> regionResolver.inRequestRegion(g.getArn())).toList();
    }

    public void deleteReplicationGroup(String groupId) {
        // one monitor per group for delete and modify: a modify's read-modify-write could
        // otherwise write the group back after this removed it
        synchronized (lockFor("rg:" + groupId)) {
            ReplicationGroup group = groups.get(groupId).orElseThrow(() ->
                    new AwsException("ReplicationGroupNotFoundFault",
                            "Replication group " + groupId + " not found.", 404));

            group.setStatus(ReplicationGroupStatus.DELETING);
            groups.put(groupId, group);

            if (group.isClusterEnabled() && !group.getClusterNodes().isEmpty()) {
                for (ClusterNode node : group.getClusterNodes()) {
                    proxyManager.stopProxy(node.getMemberClusterId());
                    if (node.getContainerId() != null) {
                        containerManager.stop(new ElastiCacheContainerHandle(
                                node.getContainerId(), node.getMemberClusterId(),
                                node.getContainerHost(), node.getContainerPort()));
                    } else {
                        // Transient container fields are lost across a Floci restart; the
                        // deterministic container name still finds the node.
                        containerManager.stopByGroupId(node.getMemberClusterId());
                    }
                    releaseProxyPort(node.getProxyPort());
                }
            } else {
                proxyManager.stopProxy(groupId);

                if (group.getContainerId() != null) {
                    containerManager.stop(new ElastiCacheContainerHandle(
                            group.getContainerId(), groupId, group.getContainerHost(), group.getContainerPort()));
                }

                // Only a port this process reserved for this record, as on the cluster path: a
                // restored group whose port was already taken advertises one it does not own.
                if (recordsHoldingTheirPort.remove(recordKey(groups.accountId(), groupId))) {
                    releaseProxyPort(group.getProxyPort());
                }
            }
            groups.delete(groupId);
            groupDeleted.fire(new ReplicationGroupDeleted(group.getArn()));
            LOG.infov("Replication group {0} deleted", groupId);
        }
    }

    // ── Snapshots ─────────────────────────────────────────────────────────────

    /**
     * Takes a manual snapshot of a cluster-mode-disabled replication group: the RDB file of its
     * backend, complete when this returns, so the snapshot is {@code available} straight away.
     * A cache cluster id names the group it is a member of.
     */
    public ElastiCacheSnapshot createSnapshot(String snapshotName, String groupId, String cacheClusterId) {
        return createSnapshot(snapshotName, groupId, cacheClusterId, Map.of());
    }

    public ElastiCacheSnapshot createSnapshot(String snapshotName, String groupId, String cacheClusterId,
                                              Map<String, String> tags) {
        if (snapshotName == null || snapshotName.isBlank()) {
            throw new AwsException("InvalidParameterValue", "The parameter SnapshotName must be provided.", 400);
        }
        ReplicationGroup group = snapshotSource(groupId, cacheClusterId);
        String sourceId = group.getReplicationGroupId();
        if (group.isClusterEnabled()) {
            throw new AwsException("InvalidParameterValue", "Floci takes snapshots of cluster-mode-disabled"
                    + " replication groups only; " + sourceId + " is cluster-mode enabled.", 400);
        }
        // The group's monitor, which delete and modify take, is held while its RDB is read, so the
        // backend cannot be stopped under the SAVE; the group is read again under it.
        synchronized (lockFor("snapshot:" + snapshotName)) {
            synchronized (lockFor("rg:" + sourceId)) {
                return createSnapshotOf(snapshotName, getReplicationGroup(sourceId), cacheClusterId, tags);
            }
        }
    }

    private ElastiCacheSnapshot createSnapshotOf(String snapshotName, ReplicationGroup group, String cacheClusterId,
                                                 Map<String, String> tags) {
        String sourceId = group.getReplicationGroupId();
        if (snapshots.get(snapshotName).isPresent()) {
            throw new AwsException("SnapshotAlreadyExistsFault",
                    "Snapshot " + snapshotName + " already exists.", 400);
        }
        if (group.getStatus() != ReplicationGroupStatus.AVAILABLE) {
            throw new AwsException("InvalidReplicationGroupState",
                    "Replication group " + sourceId + " is not available.", 400);
        }
        if (group.getContainerId() == null) {
            throw new AwsException("InvalidReplicationGroupState",
                    "Replication group " + sourceId + " has no running backend to snapshot.", 400);
        }
        String archive;
        try {
            archive = containerManager.snapshot(group.getContainerId());
        } catch (RuntimeException e) {
            LOG.warnv(e, "Failed to snapshot replication group {0}", sourceId);
            throw new AwsException("InvalidReplicationGroupState",
                    "Failed to read the data of replication group " + sourceId + ": " + e.getMessage(), 400);
        }
        if (archive == null || archive.isEmpty()) {
            throw new AwsException("InvalidReplicationGroupState",
                    "Replication group " + sourceId + " returned no data to snapshot.", 400);
        }
        ElastiCacheSnapshot snapshot = new ElastiCacheSnapshot();
        snapshot.setSnapshotName(snapshotName);
        snapshot.setReplicationGroupId(sourceId);
        snapshot.setReplicationGroupDescription(group.getDescription());
        snapshot.setCacheClusterId(cacheClusterId == null || cacheClusterId.isBlank() ? null : cacheClusterId);
        snapshot.setSnapshotStatus("available");
        snapshot.setSnapshotSource("manual");
        snapshot.setEngine(group.getEngine());
        snapshot.setEngineVersion(group.getEngineVersion());
        snapshot.setCacheNodeType(group.getCacheNodeType());
        snapshot.setNumCacheClusters(group.getNumCacheClusters());
        snapshot.setArn(regionResolver.buildArn("elasticache", regionResolver.regionOf(group.getArn()),
                "snapshot:" + snapshotName));
        snapshot.setCreatedAt(Instant.now());
        snapshot.setSizeBytes(archive.length() * 3L / 4L);
        snapshot.setTags(tags != null ? new LinkedHashMap<>(tags) : new LinkedHashMap<>());
        snapshotArchives.put(snapshotName, archive);
        snapshots.put(snapshotName, snapshot);
        LOG.infov("ElastiCache snapshot {0} of {1} created ({2} bytes)",
                snapshotName, sourceId, String.valueOf(snapshot.getSizeBytes()));
        return snapshot;
    }

    /** The replication group a CreateSnapshot names, directly or through one of its cache clusters. */
    private ReplicationGroup snapshotSource(String groupId, String cacheClusterId) {
        boolean namesGroup = groupId != null && !groupId.isBlank();
        if (cacheClusterId == null || cacheClusterId.isBlank()) {
            if (namesGroup) {
                return getReplicationGroup(groupId);
            }
            throw new AwsException("InvalidParameterValue",
                    "Either ReplicationGroupId or CacheClusterId must be provided.", 400);
        }
        Optional<ReplicationGroup> member = listMemberCacheClusters(cacheClusterId).stream()
                .findFirst().map(MemberCacheCluster::group);
        if (namesGroup) {
            ReplicationGroup group = getReplicationGroup(groupId);
            if (member.isEmpty() || !groupId.equals(member.get().getReplicationGroupId())) {
                throw new AwsException("InvalidParameterCombination", "Cache cluster " + cacheClusterId
                        + " is not a member of replication group " + groupId + ".", 400);
            }
            return group;
        }
        if (member.isPresent()) {
            return member.get();
        }
        if (cacheClusters.get(cacheClusterId).isPresent() || memcachedClusters.get(cacheClusterId).isPresent()) {
            throw new AwsException("InvalidParameterValue", "Floci takes snapshots of replication groups;"
                    + " " + cacheClusterId + " is a standalone cache cluster.", 400);
        }
        throw new AwsException("CacheClusterNotFound", "Cache cluster " + cacheClusterId + " not found.", 404);
    }

    public ElastiCacheSnapshot getSnapshot(String snapshotName) {
        return snapshots.get(snapshotName).orElseThrow(() ->
                new AwsException("SnapshotNotFoundFault", "Snapshot " + snapshotName + " not found.", 404));
    }

    /**
     * A page of {@link #describeSnapshots(String, String, String, String)}, in snapshot name order:
     * {@code MaxRecords} 20 to 50, 50 when not given, and a {@code Marker} from the previous page.
     */
    public PaginatedResult<ElastiCacheSnapshot> describeSnapshots(String snapshotName, String groupId,
                                                                  String cacheClusterId, String snapshotSource,
                                                                  Integer maxRecords, String marker) {
        if (maxRecords != null && (maxRecords < 20 || maxRecords > 50)) {
            throw new AwsException("InvalidParameterValue", "MaxRecords must be between 20 and 50.", 400);
        }
        List<ElastiCacheSnapshot> matching = describeSnapshots(snapshotName, groupId, cacheClusterId, snapshotSource)
                .stream().sorted(Comparator.comparing(ElastiCacheSnapshot::getSnapshotName)).toList();
        return Pagination.paginate(matching, ElastiCacheSnapshot::getSnapshotName,
                maxRecords != null ? maxRecords : 50, marker, "elasticache-snapshots",
                token -> new AwsException("InvalidParameterValue", "Invalid Marker.", 400));
    }

    /** Snapshots matching every one of the name, replication group, cache cluster and source given. */
    public List<ElastiCacheSnapshot> describeSnapshots(String snapshotName, String groupId, String cacheClusterId,
                                                       String snapshotSource) {
        List<ElastiCacheSnapshot> candidates = snapshotName != null && !snapshotName.isBlank()
                ? List.of(getSnapshot(snapshotName))
                : snapshots.scan(k -> true);
        return candidates.stream()
                .filter(s -> groupId == null || groupId.isBlank() || groupId.equals(s.getReplicationGroupId()))
                .filter(s -> cacheClusterId == null || cacheClusterId.isBlank()
                        || cacheClusterId.equals(s.getCacheClusterId()))
                .filter(s -> snapshotSource == null || snapshotSource.isBlank()
                        || snapshotSource.equals(s.getSnapshotSource()))
                .toList();
    }

    public ElastiCacheSnapshot deleteSnapshot(String snapshotName) {
        if (snapshotName == null || snapshotName.isBlank()) {
            throw new AwsException("InvalidParameterValue", "The parameter SnapshotName must be provided.", 400);
        }
        synchronized (lockFor("snapshot:" + snapshotName)) {
            ElastiCacheSnapshot snapshot = getSnapshot(snapshotName);
            snapshots.delete(snapshotName);
            snapshotArchives.delete(snapshotName);
            snapshot.setSnapshotStatus("deleting");
            return snapshot;
        }
    }

    /**
     * CreateReplicationGroup with a SnapshotName: a new cluster-mode-disabled group holding the
     * snapshot's data. The snapshot and its archive are read together, under the lock delete takes,
     * and checked before the group exists, so a snapshot whose archive is gone is refused rather than
     * restored as an empty group. The archive is loaded before the group is stored or its proxy
     * started, and a group it cannot be loaded into is rolled back like any failed create.
     */
    public ReplicationGroup createReplicationGroupFromSnapshot(CreateReplicationGroupRequest request,
                                                               String snapshotName) {
        String archive;
        synchronized (lockFor("snapshot:" + snapshotName)) {
            getSnapshot(snapshotName);
            archive = snapshotArchives.get(snapshotName).orElse(null);
            if (archive == null || archive.isEmpty()) {
                throw new AwsException("InvalidSnapshotState",
                        "Snapshot " + snapshotName + " has no data to restore.", 400);
            }
        }
        if (resolveClusterEnabled(request)) {
            throw new AwsException("InvalidParameterCombination", "Snapshot " + snapshotName
                    + " is of a cluster-mode-disabled replication group and cannot seed the cluster-mode-enabled"
                    + " group " + request.replicationGroupId() + ".", 400);
        }
        return createReplicationGroup(request, new SnapshotSeed(snapshotName, archive));
    }

    // ── Cache Clusters (single-node Redis/Valkey) ─────────────────────────────

    /**
     * The CreateCacheCluster parameters floci models for a standalone redis or valkey cluster.
     * AWS accepts that action for redis and valkey as well as memcached, as long as the cluster
     * has exactly one node, and terraform's {@code aws_elasticache_cluster} with
     * {@code engine = "redis"} emits precisely that call: no replication group is involved, so
     * these clusters are stored on their own and never appear in DescribeReplicationGroups.
     */
    public record CreateCacheClusterRequest(
            String cacheClusterId,
            String engine,
            String engineVersion,
            String cacheNodeType,
            Integer numCacheNodes,
            Integer port,
            AuthMode authMode,
            String authToken,
            String cacheParameterGroupName,
            String cacheSubnetGroupName,
            Integer snapshotRetentionLimit,
            String snapshotWindow,
            String preferredMaintenanceWindow,
            String preferredAvailabilityZone,
            List<String> securityGroupIds,
            String networkType,
            String ipDiscovery,
            Boolean atRestEncryptionEnabled,
            String region,
            Map<String, String> tags,
            Boolean autoMinorVersionUpgrade,
            Boolean transitEncryptionEnabled) {

        public CreateCacheClusterRequest(
                String cacheClusterId,
                String engine,
                String engineVersion,
                String cacheNodeType,
                Integer numCacheNodes,
                Integer port,
                AuthMode authMode,
                String authToken,
                String cacheParameterGroupName,
                String cacheSubnetGroupName,
                Integer snapshotRetentionLimit,
                String snapshotWindow,
                String preferredMaintenanceWindow,
                String preferredAvailabilityZone,
                List<String> securityGroupIds,
                String networkType,
                String ipDiscovery,
                Boolean atRestEncryptionEnabled,
                String region,
                Map<String, String> tags) {
            this(cacheClusterId, engine, engineVersion, cacheNodeType, numCacheNodes, port,
                    authMode, authToken, cacheParameterGroupName, cacheSubnetGroupName,
                    snapshotRetentionLimit, snapshotWindow, preferredMaintenanceWindow,
                    preferredAvailabilityZone, securityGroupIds, networkType, ipDiscovery,
                    atRestEncryptionEnabled, region, tags, null, null);
        }

        public CreateCacheClusterRequest(
                String cacheClusterId,
                String engine,
                String engineVersion,
                String cacheNodeType,
                Integer numCacheNodes,
                Integer port,
                AuthMode authMode,
                String authToken,
                String cacheParameterGroupName,
                String cacheSubnetGroupName,
                Integer snapshotRetentionLimit,
                String snapshotWindow,
                String preferredMaintenanceWindow,
                String preferredAvailabilityZone,
                List<String> securityGroupIds,
                String networkType,
                String ipDiscovery,
                Boolean atRestEncryptionEnabled,
                String region,
                Map<String, String> tags,
                Boolean autoMinorVersionUpgrade) {
            this(cacheClusterId, engine, engineVersion, cacheNodeType, numCacheNodes, port,
                    authMode, authToken, cacheParameterGroupName, cacheSubnetGroupName,
                    snapshotRetentionLimit, snapshotWindow, preferredMaintenanceWindow,
                    preferredAvailabilityZone, securityGroupIds, networkType, ipDiscovery,
                    atRestEncryptionEnabled, region, tags, autoMinorVersionUpgrade, null);
        }
    }

    public CacheCluster createCacheCluster(CreateCacheClusterRequest request) {
        return createCacheCluster(request, null, null, null);
    }

    CacheCluster createServerlessBacking(CreateCacheClusterRequest request, String cacheName,
                                        String accountId, String userGroupId) {
        return createCacheCluster(request, cacheName, accountId, userGroupId);
    }

    void validateServerlessDependencies(List<String> subnetIds, List<String> securityGroupIds,
                                       String kmsKeyId, String region) {
        String vpc = null;
        if (subnetIds != null && !subnetIds.isEmpty()) {
            List<Subnet> resolved = ec2Service.describeSubnets(region, subnetIds, Map.of());
            if (new HashSet<>(subnetIds).size() != subnetIds.size() || resolved.size() != subnetIds.size()) {
                throw new AwsException("InvalidParameterValue", "SubnetIds contain duplicate or missing subnets.", 400);
            }
            vpc = resolved.getFirst().getVpcId();
            for (Subnet subnet : resolved) {
                if (!vpc.equals(subnet.getVpcId())) {
                    throw new AwsException("InvalidParameterValue", "All subnets must belong to the same VPC.", 400);
                }
            }
        }
        if (securityGroupIds != null && !securityGroupIds.isEmpty()) {
            List<SecurityGroup> resolved = ec2Service.describeSecurityGroups(region, securityGroupIds, List.of(), Map.of());
            if (new HashSet<>(securityGroupIds).size() != securityGroupIds.size() || resolved.size() != securityGroupIds.size()) {
                throw new AwsException("InvalidParameterValue", "SecurityGroupIds contain duplicate or missing groups.", 400);
            }
            if (vpc == null) {
                vpc = resolved.getFirst().getVpcId();
            }
            for (SecurityGroup group : resolved) {
                if (!vpc.equals(group.getVpcId())) {
                    throw new AwsException("InvalidParameterValue", "Security groups and subnets must belong to the same VPC.", 400);
                }
            }
        }
        if (kmsKeyId != null) {
            KmsKey key;
            try {
                key = kmsService.describeKey(kmsKeyId, region);
            } catch (AwsException exception) {
                if ("NotFoundException".equals(exception.getErrorCode())) {
                    throw new AwsException("InvalidParameterValue", "KmsKeyId does not identify a key in this account and region.", 400);
                }
                throw exception;
            }
            if (!key.isEnabled() || key.getKeySpec() != KmsKeySpec.SYMMETRIC_DEFAULT
                    || key.getKeyUsage() != KmsKeyUsage.ENCRYPT_DECRYPT) {
                throw new AwsException("InvalidParameterValue", "KmsKeyId must identify an enabled symmetric encryption key.", 400);
            }
        }
    }

    private CacheCluster createCacheCluster(CreateCacheClusterRequest request, String cacheName,
                                           String accountId, String userGroupId) {
        String clusterId = request.cacheClusterId();
        String engine = normalizeEngine(request.engine());
        if (request.numCacheNodes() != null && request.numCacheNodes() != 1) {
            throw new AwsException("InvalidParameterValue",
                    "NumCacheNodes should be 1 if engine is " + engine, 400);
        }
        // In AWS ElastiCache, auth tokens require in-transit encryption.
        // Issue #4502: Reject upfront before provisioning rather than creating plaintext cache.
        requireTransitEncryptionWithAuthToken(request.authMode(), request.authToken(),
                request.transitEncryptionEnabled());
        // The snapshot members take the replication group's checks, so one request worded one way
        // is refused the same way whichever action carries it.
        cacheClusterSettings(request).validate();
        if (request.preferredMaintenanceWindow() != null && !request.preferredMaintenanceWindow().isBlank()) {
            BackupWindows.parseMaintenanceWindow(request.preferredMaintenanceWindow());
        }
        requireCacheSubnetGroup(subnetGroups, request.cacheSubnetGroupName());
        String parameterGroupReservation = reserveParameterGroup(request.cacheParameterGroupName(), request.region());
        try {
            if (cacheClusterIdTaken(clusterId)) {
                throw new AwsException("CacheClusterAlreadyExists",
                        "Cache cluster " + clusterId + " already exists.", 400);
            }
            if (!provisioningIds.claim(clusterId)) {
                throw new AwsException("CacheClusterAlreadyExists",
                        "Cache cluster " + clusterId + " is already being created.", 400);
            }
            try {
                return provisionCacheCluster(request, engine, cacheName, accountId, userGroupId);
            } finally {
                provisioningIds.release(clusterId);
            }
        } finally {
            releaseParameterGroup(parameterGroupReservation);
        }
    }

    /**
     * Whether any of the three stores already answers for that id. A Memcached cluster of the
     * same name is only a describe that reports one id twice, but a replication group is worse:
     * see provisioningIds for what its container and proxy would lose.
     */
    private boolean cacheClusterIdTaken(String clusterId) {
        return cacheClusters.get(clusterId).isPresent()
                || groups.get(clusterId).isPresent()
                || memcachedClusters.get(clusterId).isPresent();
    }

    /**
     * A named subnet group must exist. Storing a name nothing resolves would have the describe
     * report a group a caller cannot look up, and AWS refuses the create instead.
     *
     * <p>{@code CreateReplicationGroup} does not make this check, so a replication group can
     * still be created against a subnet group that is not there.
     */
    static void requireCacheSubnetGroup(StorageBackend<String, CacheSubnetGroup> subnetGroups, String name) {
        if (name == null || name.isBlank()) {
            return;
        }
        if (subnetGroups.get(name).isEmpty()) {
            throw new AwsException("CacheSubnetGroupNotFoundFault",
                    "Cache subnet group " + name + " not found.", 400);
        }
    }

    /**
     * The request's snapshot members as the replication group models them, so both actions share
     * one set of checks and one set of defaults.
     */
    private static ReplicationGroupSettings cacheClusterSettings(CreateCacheClusterRequest request) {
        return new ReplicationGroupSettings(request.atRestEncryptionEnabled(), null,
                request.snapshotRetentionLimit(), request.snapshotWindow());
    }

    /**
     * Provisions the cluster exactly as {@link #provisionSingleNodeGroup} provisions a
     * cluster-mode-disabled replication group: the same Valkey container, fronted by the same
     * auth proxy on a port from the same range, so the endpoint a describe reports answers RESP.
     */
    private CacheCluster provisionCacheCluster(CreateCacheClusterRequest request, String engine,
                                              String cacheName, String accountId, String userGroupId) {
        String clusterId = request.cacheClusterId();
        AuthMode authMode = request.authMode() != null ? request.authMode() : AuthMode.NO_AUTH;
        int proxyPort = allocateProxyPort(request.port());
        String image = config.services().elasticache().defaultImage();

        LOG.infov("Creating single-node {0} cache cluster {1} with authMode={2} on proxy port {3}",
                engine, clusterId, authMode, String.valueOf(proxyPort));

        ElastiCacheContainerHandle handle = null;
        try {
            // As for a replication group, the record is metadata: it reaches 'available' even
            // when no Docker daemon is reachable, and only connecting to the cache needs the
            // container.
            handle = containerManager.tryStart(clusterId, image, request.region());

            CacheCluster cluster = new CacheCluster(clusterId, CacheClusterStatus.AVAILABLE, engine,
                    request.engineVersion() != null && !request.engineVersion().isBlank()
                            ? request.engineVersion()
                            : defaultEngineVersion(engine),
                    new Endpoint(resolveEndpointHost(), proxyPort), Instant.now());
            cluster.setNumCacheNodes(1);
            cluster.setCacheNodeType(request.cacheNodeType() != null && !request.cacheNodeType().isBlank()
                    ? request.cacheNodeType()
                    : "cache.t4g.micro");
            cluster.setAuthMode(authMode);
            cluster.setAuthToken(request.authToken());
            cluster.setRegion(request.region());
            cluster.setServerlessCacheName(cacheName);
            cluster.setOwnerAccountId(accountId);
            cluster.setUserGroupId(userGroupId);
            cluster.setArn(regionResolver.buildArn("elasticache", request.region(), "cluster:" + clusterId));
            cluster.setCacheParameterGroupName(request.cacheParameterGroupName());
            cluster.setCacheSubnetGroupName(request.cacheSubnetGroupName());
            applyCacheClusterSettings(cluster, request);
            if (request.tags() != null && !request.tags().isEmpty()) {
                cluster.setTags(new LinkedHashMap<>(request.tags()));
            }
            if (handle != null) {
                cluster.setContainerId(handle.getContainerId());
                cluster.setContainerHost(handle.getHost());
                cluster.setContainerPort(handle.getPort());
            }

            // Resolved here, inside the request: the proxy calls the validator on its own thread,
            // where the store's implicit account is the default one rather than the owner's.
            String ownerAccountId = cacheClusters.accountId();
            synchronized (lockFor("cc:" + clusterId)) {
                cacheClusters.put(clusterId, cluster);
                if (handle != null) {
                    startCacheClusterProxy(ownerAccountId, cluster, handle);
                } else {
                    LOG.warnv("Cache cluster {0} created without a backing cache container: no "
                            + "Docker daemon is reachable. Metadata operations work; connections to "
                            + "the cache do not until a daemon appears.", clusterId);
                }
                // Under the same monitor as the put: a delete slipping into the gap would find
                // no claim on the port and leave the reservation behind for good.
                recordsHoldingTheirPort.add(recordKey(ownerAccountId, clusterId));
            }

            LOG.infov("Cache cluster {0} created, endpoint={1}:{2}", clusterId,
                    cluster.getConfigurationEndpoint().address(), String.valueOf(proxyPort));
            return cluster;
        } catch (RuntimeException e) {
            LOG.warnv("Cache cluster {0} provisioning failed, rolling back: {1}", clusterId, e.getMessage());
            rollbackCacheCluster(clusterId, handle, proxyPort);
            throw e;
        }
    }

    /**
     * The optional members a request may carry, stored so a describe can echo them. Every one is
     * an optional {@code aws_elasticache_cluster} argument: dropping any of them would read back
     * as unset on the next plan, which is a diff terraform can never settle.
     */
    private void applyCacheClusterSettings(CacheCluster cluster, CreateCacheClusterRequest request) {
        cluster.setSnapshotRetentionLimit(request.snapshotRetentionLimit() != null
                ? request.snapshotRetentionLimit() : 0);
        cluster.setSnapshotWindow(request.snapshotWindow() != null && !request.snapshotWindow().isBlank()
                ? request.snapshotWindow() : ReplicationGroupSettings.DEFAULT_SNAPSHOT_WINDOW);
        cluster.setPreferredMaintenanceWindow(request.preferredMaintenanceWindow() != null
                && !request.preferredMaintenanceWindow().isBlank()
                ? BackupWindows.lowerCase(request.preferredMaintenanceWindow())
                : BackupWindows.DEFAULT_MAINTENANCE_WINDOW);
        cluster.setPreferredAvailabilityZone(request.preferredAvailabilityZone() != null
                && !request.preferredAvailabilityZone().isBlank()
                ? request.preferredAvailabilityZone()
                : AvailabilityZones.first(regionResolver.getRegion()));
        cluster.setNetworkType(request.networkType() != null && !request.networkType().isBlank()
                ? request.networkType() : "ipv4");
        cluster.setIpDiscovery(request.ipDiscovery() != null && !request.ipDiscovery().isBlank()
                ? request.ipDiscovery() : "ipv4");
        cluster.setAtRestEncryptionEnabled(Boolean.TRUE.equals(request.atRestEncryptionEnabled()));
        cluster.setTransitEncryptionEnabled(request.transitEncryptionEnabled());
        cluster.setAutoMinorVersionUpgrade(request.autoMinorVersionUpgrade());
        if (request.securityGroupIds() != null && !request.securityGroupIds().isEmpty()) {
            cluster.setSecurityGroupIds(new ArrayList<>(request.securityGroupIds()));
        }
    }

    private void rollbackCacheCluster(String clusterId, ElastiCacheContainerHandle handle, int proxyPort) {
        try {
            if (handle != null) {
                proxyManager.stopProxy(clusterId);
            }
        } catch (RuntimeException e) {
            LOG.warnv("Error stopping proxy for cache cluster {0}: {1}", clusterId, e.getMessage());
        }
        try {
            if (handle != null) {
                containerManager.stop(handle);
            } else {
                // No handle: a readiness timeout throws before start() can return one.
                containerManager.stopByGroupId(clusterId);
            }
        } catch (RuntimeException e) {
            LOG.warnv("Error stopping container for cache cluster {0}: {1}", clusterId, e.getMessage());
        } finally {
            cacheClusters.delete(clusterId);
            recordsHoldingTheirPort.remove(recordKey(cacheClusters.accountId(), clusterId));
            releaseProxyPort(proxyPort);
        }
    }

    /**
     * The standalone cluster by that id, or all of them. Reports no match as an empty list rather
     * than a fault: DescribeCacheClusters answers from three sources, and only the last one to
     * find nothing can say the id does not exist.
     */
    public List<CacheCluster> findCacheClusters(String filterClusterId) {
        if (filterClusterId != null && !filterClusterId.isBlank()) {
            return cacheClusters.get(filterClusterId).filter(cluster -> cluster.getServerlessCacheName() == null)
                    .map(List::of).orElseGet(List::of);
        }
        return cacheClusters.scan(k -> true).stream().filter(cluster -> cluster.getServerlessCacheName() == null).toList();
    }

    public CacheCluster deleteCacheCluster(String clusterId) {
        return deleteCacheCluster(clusterId, false);
    }

    CacheCluster deleteServerlessBacking(String clusterId) {
        return deleteCacheCluster(clusterId, true);
    }

    private CacheCluster deleteCacheCluster(String clusterId, boolean internal) {
        synchronized (lockFor("cc:" + clusterId)) {
            CacheCluster cluster = cacheClusters.get(clusterId)
                    .filter(record -> internal || record.getServerlessCacheName() == null).orElseThrow(() ->
                    new AwsException("CacheClusterNotFound",
                            "Cache cluster " + clusterId + " not found.", 404));

            cluster.setCacheClusterStatus(CacheClusterStatus.DELETING);
            cacheClusters.put(clusterId, cluster);

            proxyManager.stopProxy(clusterId);
            if (cluster.getContainerId() != null) {
                containerManager.stop(new ElastiCacheContainerHandle(cluster.getContainerId(), clusterId,
                        cluster.getContainerHost(), cluster.getContainerPort()));
            } else {
                // Transient container fields are lost across a Floci restart; the deterministic
                // container name still finds the cluster's container.
                containerManager.stopByGroupId(clusterId);
            }
            // Only a port this process reserved for this record: a restored cluster whose port
            // was already taken advertises one it does not own, and freeing it would hand the
            // holder's port to the next create.
            if (cluster.getConfigurationEndpoint() != null
                    && recordsHoldingTheirPort.remove(recordKey(cacheClusters.accountId(), clusterId))) {
                releaseProxyPort(cluster.getConfigurationEndpoint().port());
            }

            cacheClusters.delete(clusterId);
            LOG.infov("Cache cluster {0} deleted", clusterId);
            return cluster;
        }
    }

    /**
     * A standalone cluster's AUTH token, checked the same way {@link #validatePassword} checks a
     * replication group's: only the single-argument AUTH form, since a cluster created this way
     * carries no user list.
     */
    public boolean validateCacheClusterPassword(String clusterId, String username, String password) {
        return validateCacheClusterPassword(cacheClusters.accountId(), clusterId, username, password);
    }

    /**
     * The account-explicit form the proxy calls: it authenticates on its own thread, outside any
     * request, where the store's implicit account is the default one rather than the owner's.
     */
    private boolean validateCacheClusterPassword(String accountId, String clusterId, String username,
                                                 String password) {
        CacheCluster cluster = cacheClusters.getForAccount(accountId, clusterId).orElse(null);
        if (cluster == null || cluster.getAuthToken() == null) {
            return false;
        }
        return (username == null || username.isEmpty()) && cluster.getAuthToken().equals(password);
    }

    private void putRuntimeCluster(CacheCluster cluster) {
        if (cluster.getOwnerAccountId() == null) {
            cacheClusters.put(cluster.getCacheClusterId(), cluster);
        } else {
            cacheClusters.putForAccount(cluster.getOwnerAccountId(), cluster.getCacheClusterId(), cluster);
        }
    }

    CacheCluster getServerlessBacking(String id, String accountId) {
        return cacheClusters.getForAccount(accountId, id)
                .filter(cluster -> cluster.getServerlessCacheName() != null)
                .orElseThrow(() -> new AwsException("CacheClusterNotFound", "Serverless backing cache not found.", 404));
    }

    void updateServerlessUserGroup(String id, String accountId, String groupId) {
        synchronized (lockFor("cc:" + id)) {
            CacheCluster cluster = getServerlessBacking(id, accountId);
            cluster.setUserGroupId(groupId);
            putRuntimeCluster(cluster);
        }
    }

    private void startCacheClusterProxy(String accountId, CacheCluster cluster, ElastiCacheContainerHandle handle) {
        if (cluster.getServerlessCacheName() == null) {
            proxyManager.startProxy(cluster.getCacheClusterId(), cluster.getAuthMode(),
                    cluster.getConfigurationEndpoint().port(), handle.getHost(), handle.getPort(),
                    new ElastiCacheAuthProxy.PasswordValidator() {
                        @Override
                        public boolean validatePassword(String username, String password) {
                            return validateCacheClusterPassword(accountId, cluster.getCacheClusterId(), username, password);
                        }

                        @Override
                        public TransitEncryption transitEncryption() {
                            return cluster.isEncryptedInTransit()
                                    ? TransitEncryption.REQUIRED : TransitEncryption.NONE;
                        }
                    });
        } else {
            proxyManager.startProxy(cluster.getCacheClusterId(), AuthMode.NO_AUTH,
                    cluster.getConfigurationEndpoint().port(), handle.getHost(), handle.getPort(),
                    serverlessAuthenticator(cluster), cluster.getServerlessCacheName());
        }
    }

    private ElastiCacheAuthProxy.PasswordValidator serverlessAuthenticator(CacheCluster original) {
        String id = original.getCacheClusterId();
        String account = original.getOwnerAccountId();
        return new ElastiCacheAuthProxy.PasswordValidator() {
            private ElastiCacheUser member(String username, boolean requireEnabled) {
                String name = username == null || username.isEmpty() ? "default" : username;
                synchronized (users) {
                    CacheCluster cluster = cacheClusters.getForAccount(account, id).orElse(null);
                    if (cluster == null || cluster.getUserGroupId() == null) {
                        return null;
                    }
                    ElastiCacheUserGroup group = userGroups.getForAccount(account, normalizeUserGroupId(cluster.getUserGroupId())).orElse(null);
                    if (group == null) {
                        return null;
                    }
                    return group.getUserIds().stream().map(userId -> users.getForAccount(account, userId).orElse(null))
                            .filter(user -> user != null && name.equals(user.getUserName()) && (!requireEnabled || user.isEnabled()))
                            .findFirst().orElse(null);
                }
            }

            @Override
            public boolean validatePassword(String username, String password) {
                ElastiCacheUser user = member(username, true);
                return user != null && (user.getAuthMode() == AuthMode.NO_AUTH
                        || user.getAuthMode() == AuthMode.PASSWORD && user.getPasswords().contains(password));
            }

            @Override
            public boolean hasMembers() {
                return cacheClusters.getForAccount(account, id).map(cluster -> cluster.getUserGroupId() != null)
                        .orElse(true);
            }

            @Override
            public AuthMode memberAuthMode(String username) {
                ElastiCacheUser user = member(username, true);
                return user == null ? null : user.getAuthMode();
            }

            @Override
            public TransitEncryption transitEncryption() {
                return TransitEncryption.REQUIRED;
            }

            @Override
            public String accessString(String username) {
                ElastiCacheUser user = member(username, false);
                return user == null ? null : user.getAccessString();
            }

            @Override
            public String ownerAccountId() {
                return account;
            }

            // The serverless cache's ARN as ElastiCacheServerlessService mints it, in the cache's account and Region.
            @Override
            public List<String> connectResources(String username) {
                CacheCluster cluster = cacheClusters.getForAccount(account, id).orElse(null);
                return ElastiCacheService.this.connectResources(account, cluster == null ? null : regionResolver.buildArn(
                        "elasticache", cluster.getRegion(), account,
                        "serverlesscache:" + cluster.getServerlessCacheName()), member(username, true));
            }
        };
    }

    /**
     * A replication-group member viewed as the cache cluster AWS reports it as. The terraform
     * provider follows {@code MemberClusters} into DescribeCacheClusters, so every member name
     * a describe hands out must answer there.
     */
    public record MemberCacheCluster(ReplicationGroup group, String cacheClusterId,
                                     int port, boolean primary) {}

    public List<MemberCacheCluster> listMemberCacheClusters(String filterClusterId) {
        List<MemberCacheCluster> members = new ArrayList<>();
        for (ReplicationGroup group : groups.scan(k -> true)) {
            if (!regionResolver.inRequestRegion(group.getArn())) {
                continue;
            }
            for (MemberCacheCluster member : memberCacheClusters(group)) {
                if (filterClusterId == null || filterClusterId.isBlank()
                        || filterClusterId.equals(member.cacheClusterId())) {
                    members.add(member);
                }
            }
        }
        return members;
    }

    public List<MemberCacheCluster> memberCacheClusters(ReplicationGroup group) {
        List<MemberCacheCluster> members = new ArrayList<>();
        if (group.isClusterEnabled() && !group.getClusterNodes().isEmpty()) {
            for (ClusterNode node : group.getClusterNodes()) {
                members.add(new MemberCacheCluster(group, node.getMemberClusterId(),
                        node.getProxyPort(), node.isPrimary()));
            }
            return members;
        }
        List<Integer> numbers = memberNumbers(group);
        int primary = primaryMember(group, numbers);
        for (int number : numbers) {
            members.add(new MemberCacheCluster(group,
                    group.getReplicationGroupId() + "-" + String.format("%03d", number),
                    group.getProxyPort(), number == primary));
        }
        return members;
    }

    /**
     * A node whose engine runs: its ids, where its server listens, the key of the proxy in front of it, and the
     * container its server runs in.
     */
    public record EngineNode(String nodeId, String shardId, String host, int port, String proxyKey,
                             String containerId) {}

    /** An available replication group of {@code accountId}, with the nodes whose engine runs. */
    public record RunningGroup(String accountId, ReplicationGroup group, List<EngineNode> nodes) {}

    /**
     * Every available replication group, in every account and Region, that has a node whose engine runs: each node of
     * a cluster-mode group, and the primary of a group without cluster mode, whose replicas share its engine.
     */
    public List<RunningGroup> runningGroups() {
        List<RunningGroup> running = new ArrayList<>();
        for (AccountEntry<ReplicationGroup> entry : groups.scanAllAccountEntries(k -> true)) {
            ReplicationGroup group = entry.value();
            if (group.getStatus() != ReplicationGroupStatus.AVAILABLE) {
                continue;
            }
            List<EngineNode> nodes = new ArrayList<>();
            String groupId = group.getReplicationGroupId();
            if (group.isClusterEnabled() && !group.getClusterNodes().isEmpty()) {
                for (ClusterNode node : group.getClusterNodes()) {
                    if (node.getContainerHost() != null && node.getContainerPort() > 0) {
                        nodes.add(new EngineNode(node.getMemberClusterId(), groupId + "-" + node.getNodeGroupId(),
                                node.getContainerHost(), node.getContainerPort(), node.getMemberClusterId(),
                                node.getContainerId()));
                    }
                }
            } else if (group.getContainerHost() != null && group.getContainerPort() > 0) {
                memberCacheClusters(group).stream().filter(MemberCacheCluster::primary).findFirst().ifPresent(primary ->
                        nodes.add(new EngineNode(primary.cacheClusterId(), groupId + "-0001",
                                group.getContainerHost(), group.getContainerPort(), groupId, group.getContainerId())));
            }
            if (!nodes.isEmpty()) {
                running.add(new RunningGroup(entry.accountId(), group, List.copyOf(nodes)));
            }
        }
        return running;
    }

    /** A cluster-mode-disabled group's member numbers, in order: 1 to NumCacheClusters until a count change. */
    private static List<Integer> memberNumbers(ReplicationGroup group) {
        if (!group.getMemberNumbers().isEmpty()) {
            return group.getMemberNumbers();
        }
        List<Integer> numbers = new ArrayList<>();
        for (int number = 1; number <= group.getNumCacheClusters(); number++) {
            numbers.add(number);
        }
        return numbers;
    }

    /** The member a cluster-mode-disabled group reports as primary: the first, unless TestFailover moved it. */
    private static int primaryMember(ReplicationGroup group, List<Integer> numbers) {
        return numbers.contains(group.getPrimaryMemberNumber()) ? group.getPrimaryMemberNumber() : numbers.getFirst();
    }

    // ── Replicas and failover ─────────────────────────────────────────────────

    /**
     * IncreaseReplicaCount and DecreaseReplicaCount for a cluster-mode-disabled group. Its members
     * share one backend, so a replica is a member cache cluster the group reports, added or removed at
     * once, since {@code ApplyImmediately=False} is not supported. Up to five replicas, and at least one
     * while Multi-AZ is enabled. New members take the next numbers; a decrease removes the
     * highest-numbered replicas and never the primary, which AWS does not delete.
     */
    public ReplicationGroup changeReplicaCount(String groupId, Integer newReplicaCount, Boolean applyImmediately,
                                               boolean increase) {
        requireGroupId(groupId);
        if (applyImmediately == null) {
            throw new AwsException("InvalidParameterValue", "The parameter ApplyImmediately must be provided.", 400);
        }
        if (!applyImmediately) {
            throw new AwsException("InvalidParameterValue", "ApplyImmediately=False is not currently supported.", 400);
        }
        if (newReplicaCount == null) {
            throw new AwsException("InvalidParameterValue", "The parameter NewReplicaCount must be provided.", 400);
        }
        synchronized (lockFor("rg:" + groupId)) {
            ReplicationGroup group = requireFailoverCapable(groupId,
                    increase ? "IncreaseReplicaCount" : "DecreaseReplicaCount");
            validateRange("NewReplicaCount", newReplicaCount, group.isMultiAzEnabled() ? 1 : 0, 5);
            List<Integer> numbers = new ArrayList<>(memberNumbers(group));
            int primary = primaryMember(group, numbers);
            int current = numbers.size() - 1;
            if (increase ? newReplicaCount <= current : newReplicaCount >= current) {
                throw new AwsException("InvalidParameterValue", "NewReplicaCount " + newReplicaCount + " must be "
                        + (increase ? "greater" : "less") + " than the " + current + " replica(s) replication group "
                        + groupId + " has.", 400);
            }
            if (increase) {
                int next = numbers.getLast();
                while (numbers.size() < newReplicaCount + 1) {
                    numbers.add(++next);
                }
            } else {
                for (int i = numbers.size() - 1; i >= 0 && numbers.size() > newReplicaCount + 1; i--) {
                    if (numbers.get(i) != primary) {
                        numbers.remove(i);
                    }
                }
            }
            group.setMemberNumbers(numbers);
            group.setNumCacheClusters(numbers.size());
            group.setPrimaryMemberNumber(primary);
            groups.put(groupId, group);
            LOG.infov("Replication group {0} now has {1} replica(s)", groupId, String.valueOf(newReplicaCount));
            return group;
        }
    }

    /**
     * TestFailover on a cluster-mode-disabled group, whose only node group is 0001: the next member
     * becomes primary and the old primary a replica. The members share one backend, so the data and
     * the endpoints stay as they are; the roles every API reports change.
     */
    public ReplicationGroup testFailover(String groupId, String nodeGroupId) {
        requireGroupId(groupId);
        if (nodeGroupId == null || nodeGroupId.isBlank()) {
            throw new AwsException("InvalidParameterValue", "The parameter NodeGroupId must be provided.", 400);
        }
        synchronized (lockFor("rg:" + groupId)) {
            ReplicationGroup group = requireFailoverCapable(groupId, "TestFailover");
            if (!"0001".equals(nodeGroupId)) {
                throw new AwsException("NodeGroupNotFoundFault", "Node group " + nodeGroupId
                        + " not found in replication group " + groupId + ".", 404);
            }
            List<Integer> numbers = memberNumbers(group);
            if (!group.isAutomaticFailoverEnabled() || numbers.size() < 2) {
                throw new AwsException("InvalidReplicationGroupState", "Replication group " + groupId
                        + " needs automatic failover enabled and at least one replica to fail over.", 400);
            }
            int primary = primaryMember(group, numbers);
            group.setPrimaryMemberNumber(numbers.get((numbers.indexOf(primary) + 1) % numbers.size()));
            groups.put(groupId, group);
            LOG.infov("Replication group {0} failed over to member {1}", groupId,
                    String.valueOf(group.getPrimaryMemberNumber()));
            return group;
        }
    }

    private static void requireGroupId(String groupId) {
        if (groupId == null || groupId.isBlank()) {
            throw new AwsException("InvalidParameterValue", "The parameter ReplicationGroupId must be provided.", 400);
        }
    }

    /** The group, read under its monitor by the caller: available and cluster-mode disabled. */
    private ReplicationGroup requireFailoverCapable(String groupId, String operation) {
        ReplicationGroup group = getReplicationGroup(groupId);
        if (group.isClusterEnabled()) {
            throw new AwsException("InvalidParameterValue", "Floci supports " + operation
                    + " on cluster-mode-disabled replication groups only; " + groupId + " is cluster-mode enabled.", 400);
        }
        if (group.getStatus() != ReplicationGroupStatus.AVAILABLE) {
            throw new AwsException("InvalidReplicationGroupState",
                    "Replication group " + groupId + " is not available.", 400);
        }
        return group;
    }

    public ReplicationGroup modifyReplicationGroup(String groupId, List<String> userGroupIdsToAdd,
                                                    List<String> userGroupIdsToRemove) {
        return modifyReplicationGroup(groupId, userGroupIdsToAdd, userGroupIdsToRemove,
                ReplicationGroupSettings.unchanged());
    }

    /**
     * Each id in {@code userGroupIdsToAdd} names a user group. An id that names no user group but
     * does name a user associates that user directly, which is how Floci accepted the list before
     * it modelled user groups; AWS itself only takes user group ids here.
     */
    public ReplicationGroup modifyReplicationGroup(String groupId, List<String> userGroupIdsToAdd,
                                                    List<String> userGroupIdsToRemove,
                                                    ReplicationGroupSettings settings) {
        return modifyReplicationGroup(groupId, userGroupIdsToAdd, userGroupIdsToRemove, false, false, settings, null);
    }

    /**
     * {@code removeUserGroups} drops every user group the cache had before this request, and
     * {@code deleteAuthToken} is AuthTokenUpdateStrategy DELETE, which AWS allows only when the
     * cache moves to user groups. A cache whose last user group goes has no access control, as
     * on AWS, unless it kept an auth token by joining user groups without the DELETE.
     * {@code securityGroupIds} replaces the whole stored list; a null leaves the memberships
     * untouched, which is what a request that names none means.
     */
    public ReplicationGroup modifyReplicationGroup(String groupId, List<String> userGroupIdsToAdd,
                                                    List<String> userGroupIdsToRemove,
                                                    boolean removeUserGroups, boolean deleteAuthToken,
                                                    ReplicationGroupSettings settings,
                                                    List<String> securityGroupIds) {
        return modifyReplicationGroup(groupId, userGroupIdsToAdd, userGroupIdsToRemove, removeUserGroups,
                deleteAuthToken ? AuthTokenUpdate.DELETE : AuthTokenUpdate.NONE, settings, securityGroupIds);
    }

    /**
     * As above, with any change of the auth token. It and a new parameter group take effect at once, also without
     * ApplyImmediately. The parameter group is held until the replication group is stored, as on create.
     */
    public ReplicationGroup modifyReplicationGroup(String groupId, List<String> userGroupIdsToAdd,
                                                    List<String> userGroupIdsToRemove,
                                                    boolean removeUserGroups, AuthTokenUpdate authToken,
                                                    ReplicationGroupSettings settings,
                                                    List<String> securityGroupIds) {
        String region = regionResolver.regionOf(getReplicationGroup(groupId).getArn());
        String parameterGroupReservation = settings.parameterGroup() == null ? null
                : reserveParameterGroup(settings.parameterGroup().name(), region);
        try {
            return modifyWithParameterGroupHeld(groupId, userGroupIdsToAdd, userGroupIdsToRemove, removeUserGroups,
                    authToken, settings, securityGroupIds, region);
        } finally {
            releaseParameterGroup(parameterGroupReservation);
        }
    }

    private ReplicationGroup modifyWithParameterGroupHeld(String groupId, List<String> userGroupIdsToAdd,
                                                          List<String> userGroupIdsToRemove,
                                                          boolean removeUserGroups, AuthTokenUpdate authToken,
                                                          ReplicationGroupSettings settings,
                                                          List<String> securityGroupIds, String region) {
        boolean deleteAuthToken = authToken.strategy() == AuthTokenUpdate.Strategy.DELETE;
        settings.validate();
        synchronized (lockFor("rg:" + groupId)) {
            ReplicationGroup group = getReplicationGroup(groupId);
            boolean encryptedInTransit = settings.transitEncryptionEnabled() != null
                    ? settings.transitEncryptionEnabled() : group.isEncryptedInTransit();
            settings.validateTransitEncryption(encryptedInTransit);
            if (!group.isEncryptedInTransit() && encryptedInTransit
                    && !"preferred".equals(settings.transitEncryptionMode())) {
                throw new AwsException("InvalidParameterCombination",
                        "TransitEncryptionMode must be preferred when enabling transit encryption.", 400);
            }
            if (group.isEncryptedInTransit() && !encryptedInTransit) {
                throw new AwsException("InvalidParameterCombination", "Transit encryption cannot be disabled.", 400);
            }
            if (settings.parameterGroup() != null) {
                requireFamilyOfItsVersion(group, settings.parameterGroup(), region);
                requireSameClusterMode(group, settings.parameterGroup().name(), region);
            }
            // every check before any change: the store hands out its own object, so a mutation
            // made before a later refusal would stay visible
            if (authToken.givesToken()) {
                requireTakesTokenUpdate(group, authToken, encryptedInTransit, settings.transitEncryptionMode() != null
                        ? settings.transitEncryptionMode() : group.getTransitEncryptionMode());
            }
            synchronized (userGroupLock) {
                Set<String> userGroupsToAdd = new LinkedHashSet<>();
                Set<String> directUsersToAdd = new LinkedHashSet<>();
                if (userGroupIdsToAdd != null) {
                    for (String id : userGroupIdsToAdd) {
                        Optional<ElastiCacheUserGroup> userGroup = userGroups.get(normalizeUserGroupId(id));
                        if (userGroup.isPresent()) {
                            requireAssociable(userGroup.get(), encryptedInTransit, group.getEngine(), group.getEngineVersion());
                            userGroupsToAdd.add(userGroup.get().getUserGroupId());
                        } else if (findUser(id).isPresent()) {
                            ElastiCacheUser u = findUser(id).get();
                            if (u.getAuthMode() == AuthMode.IAM) {
                                if (!encryptedInTransit) {
                                    throw new AwsException("InvalidParameterCombination",
                                            "Transit encryption must be enabled to use IAM authentication.", 400);
                                }
                                requireIamEngineVersionCompatible(group.getEngine(), group.getEngineVersion());
                            }
                            directUsersToAdd.add(id);
                        } else {
                            throw userGroupNotFound(id);
                        }
                    }
                }

                Set<String> nextUserGroupIds = new LinkedHashSet<>(removeUserGroups ? Set.of() : group.getUserGroupIds());
                nextUserGroupIds.addAll(userGroupsToAdd);
                if (userGroupIdsToRemove != null) {
                    userGroupIdsToRemove.forEach(id -> nextUserGroupIds.remove(normalizeUserGroupId(id)));
                }
                if (deleteAuthToken && nextUserGroupIds.isEmpty()) {
                    throw new AwsException("InvalidParameterCombination",
                            "AuthTokenUpdateStrategy DELETE is allowed only when transitioning to RBAC: "
                                    + "add a user group in the same request.", 400);
                }
                // A group's access control is either an AUTH token or its user groups, so the token would be of no use.
                if (authToken.givesToken() && !nextUserGroupIds.isEmpty()) {
                    throw new AwsException("InvalidParameterCombination",
                            "The auth token of a replication group with a user group cannot be changed: "
                                    + "remove its user groups in the same request.", 400);
                }

                Set<String> nextUserIds = new HashSet<>(group.getAssociatedUserIds());
                nextUserIds.addAll(directUsersToAdd);
                if (userGroupIdsToRemove != null) {
                    nextUserIds.removeAll(userGroupIdsToRemove);
                }
                Set<String> seenUserNames = new HashSet<>();
                for (String userId : nextUserIds) {
                    ElastiCacheUser u = findUser(userId).orElse(null);
                    if (u != null && !seenUserNames.add(u.getUserName())) {
                        throw new AwsException("DuplicateUserName",
                                "Duplicate user name " + u.getUserName() + " in user group.", 400);
                    }
                }

                boolean hadUserGroups = !group.getUserGroupIds().isEmpty();
                boolean tookUnencrypted = group.transitEncryption() != TransitEncryption.REQUIRED;
                settings.applyTo(group);
                group.setUserGroupIds(nextUserGroupIds);
                group.getAssociatedUserIds().addAll(directUsersToAdd);
                if (userGroupIdsToRemove != null) {
                    group.getAssociatedUserIds().removeAll(userGroupIdsToRemove);
                }
                if (deleteAuthToken) {
                    group.setAuthToken(null);
                    group.setPreviousAuthToken(null);
                }
                if (securityGroupIds != null) {
                    group.setSecurityGroupIds(securityGroupIds);
                }
                if (hadUserGroups && nextUserGroupIds.isEmpty()) {
                    group.setTransitEncryptionEnabled(group.isEncryptedInTransit());
                    // A token a ROTATE left optional is still one until its SET.
                    group.setAuthMode(group.getAuthToken() != null && group.getAuthMode() == AuthMode.PASSWORD
                            ? AuthMode.PASSWORD : AuthMode.NO_AUTH);
                }
                if (authToken.givesToken()) {
                    updateAuthToken(group, authToken);
                }

                groups.put(groupId, group);
                if (tookUnencrypted && group.transitEncryption() == TransitEncryption.REQUIRED) {
                    dropUnencryptedConnections(group);
                }
                return group;
            }
        }
    }

    /**
     * "You can make this modification if the engine version is Valkey 7.2 or higher or Redis 5.0.6 or higher.
     * ElastiCache must also have encryption in transit enabled and transit encryption mode required", and a SET gives
     * the "same value as the last AUTH token" and "can only be used with a cluster that has 2 AUTH tokens or 1 optional
     * AUTH token from using a ROTATE strategy before"
     * (https://docs.aws.amazon.com/AmazonElastiCache/latest/dg/auth.html#auth-modifyng-token). AWS refuses another
     * token with InvalidParameterValue:
     * https://github.com/aws/aws-emulator-evaluation-suite/blob/f50b34c641b6bf6672ece25e44e6ac269475d276/behavioral/elasticache/check_deploy_replication_group_cfn_auth_enforced.py
     */
    private static void requireTakesTokenUpdate(ReplicationGroup group, AuthTokenUpdate update,
                                                boolean encryptedInTransit, String transitEncryptionMode) {
        if (!encryptedInTransit || "preferred".equals(transitEncryptionMode)) {
            throw new AwsException("InvalidParameterCombination",
                    "Transit encryption must be enabled and required to change the auth token.", 400);
        }
        String oldest = "valkey".equalsIgnoreCase(group.getEngine()) ? "7.2" : "5.0.6";
        if (!isEngineVersionAtLeast(group.getEngineVersion(), oldest)) {
            throw new AwsException("InvalidParameterCombination", "The auth token can be changed from engine version "
                    + oldest + " on, not in " + group.getEngineVersion() + ".", 400);
        }
        if (update.strategy() == AuthTokenUpdate.Strategy.SET) {
            if (!group.rotatesAuthToken()) {
                throw new AwsException("InvalidParameterCombination",
                        "AuthTokenUpdateStrategy SET is allowed only after ROTATE.", 400);
            }
            if (!update.token().equals(group.getAuthToken())) {
                throw new AwsException("InvalidParameterValue",
                        "AuthTokenUpdateStrategy SET must be specified with the AuthToken of the last ROTATE.", 400);
            }
        }
    }

    /**
     * Gives the group its new token. ROTATE leaves the one before it valid, and a group that asked for none open:
     * "you can still connect without authentication. To require the AUTH token, ... use the SET update strategy."
     */
    private static void updateAuthToken(ReplicationGroup group, AuthTokenUpdate update) {
        if (update.strategy() == AuthTokenUpdate.Strategy.SET) {
            group.setPreviousAuthToken(null);
            group.setAuthMode(AuthMode.PASSWORD);
        } else if (!update.token().equals(group.getAuthToken())) {
            group.setPreviousAuthToken(group.getAuthToken());
            group.setAuthToken(update.token());
        }
    }

    /** Required transit encryption drops every unencrypted connection, the node endpoints' included. */
    private void dropUnencryptedConnections(ReplicationGroup group) {
        proxyManager.dropUnencryptedConnections(group.getReplicationGroupId());
        for (ClusterNode node : group.getClusterNodes()) {
            proxyManager.dropUnencryptedConnections(node.getMemberClusterId());
        }
    }

    /**
     * A live account takes the key as a key id, key ARN or alias and reports the key ARN on the
     * group; a key it cannot use is one fault whatever the reason.
     */
    private String resolveKmsKeyArn(String kmsKeyId, String region) {
        if (kmsKeyId == null || kmsKeyId.isBlank()) {
            return null;
        }
        if (kmsService == null) {
            throw new IllegalStateException("ElastiCacheService was built without a KmsService; "
                    + "a KmsKeyId cannot be resolved");
        }
        KmsKey key;
        try {
            key = kmsService.describeKey(kmsKeyId, region);
        } catch (AwsException e) {
            throw kmsKeyNotAccessible(kmsKeyId);
        }
        if (!key.isEnabled() || KmsService.isPendingDeletion(key)) {
            throw kmsKeyNotAccessible(kmsKeyId);
        }
        return key.getArn();
    }

    private static AwsException kmsKeyNotAccessible(String kmsKeyId) {
        return new AwsException("InvalidParameterValue",
                "KMS key does not exist with key id: " + kmsKeyId, 400);
    }

    public ElastiCacheUser createUser(String userId, String userName, AuthMode authMode,
                                      List<String> passwords, String accessString, String engine) {
        return createUser(userId, userName, authMode, passwords, accessString, engine, Map.of());
    }

    public ElastiCacheUser createUser(String userId, String userName, AuthMode authMode,
                                      List<String> passwords, String accessString, String engine,
                                      Map<String, String> tags) {
        if (authMode == AuthMode.IAM) {
            validateIamUser(userId, userName);
        }
        if (findUser(userId).isPresent()) {
            throw new AwsException("UserAlreadyExists",
                    "User " + userId + " already exists.", 400);
        }

        // Engine is required on AWS, but Floci's CreateUser accepted requests without
        // it, so a missing value keeps the previous implicit redis.
        String normalizedEngine = (engine == null || engine.isBlank()) ? "redis" : normalizeEngine(engine);
        ElastiCacheUser user = new ElastiCacheUser(
                userId, userName, authMode,
                passwords != null ? passwords : List.of(),
                accessString != null ? accessString : "on ~* +@all",
                normalizedEngine, "active", Instant.now());
        user.setArn(regionResolver.buildArn("elasticache", regionResolver.getRegion(), "user:" + userId));
        user.setTags(tags);

        users.put(userId, user);
        LOG.infov("ElastiCache user {0} created with authMode={1}", userId, authMode);
        return user;
    }

    /**
     * The tags of the user, user group, replication group, cache cluster, snapshot, subnet group or parameter group the
     * ARN names, in the caller's account, the ones {@code ListTagsForResource} reads, copied under the lock their tag
     * changes hold; empty for an ARN of another account, of another kind (a serverless cache is {@link
     * ElastiCacheServerlessService#storedTags}), or naming no resource this service holds. A resource stored with its
     * ARN is matched on its kind and id ({@link #sameResource}), as the handlers find it; a subnet group, stored by
     * name alone, only in the request's Region, where {@code ListTagsForResource} reads it; a parameter group in the
     * ARN's Region. Read in place: the lookups the handlers make move a pre-multi-account entry into the caller's
     * account, which a read made before the request is allowed must not do. The resource is found before its lock is
     * taken, so an ARN naming nothing leaves no lock behind, and found again under it, so a delete in between is seen.
     */
    public Map<String, String> storedTags(String arn) {
        AwsArnUtils.Arn parsed;
        try {
            parsed = AwsArnUtils.parse(arn);
        } catch (IllegalArgumentException expected) {
            // Not an ARN: it names no resource.
            return Map.of();
        }
        String[] resource = parsed.resource().split(":", 2);
        if (!"elasticache".equals(parsed.service()) || resource.length != 2
                || !regionResolver.getAccountId().equals(parsed.accountId())) {
            return Map.of();
        }
        String account = parsed.accountId();
        String region = parsed.region();
        String id = resource[1];
        return switch (resource[0]) {
            case "user" -> heldTags(arn, () -> readInAccount(users, account, id), ElastiCacheUser::getArn,
                    ElastiCacheUser::getTags, () -> userGroupLock);
            case "usergroup" -> heldTags(arn, () -> readInAccount(userGroups, account, id.toLowerCase(Locale.ROOT)),
                    ElastiCacheUserGroup::getArn, ElastiCacheUserGroup::getTags, () -> userGroupLock);
            case "replicationgroup" -> heldTags(arn, () -> readInAccount(groups, account, id), ReplicationGroup::getArn,
                    ReplicationGroup::getTags, () -> lockFor("rg:" + id));
            case "cluster" -> heldTags(arn, () -> readInAccount(cacheClusters, account, id)
                            .or(() -> readInAccount(memcachedClusters, account, id))
                            .filter(cluster -> cluster.getServerlessCacheName() == null),
                    CacheCluster::getArn, CacheCluster::getTags, () -> lockFor("cc:" + id));
            case "snapshot" -> heldTags(arn, () -> readInAccount(snapshots, account, id), ElastiCacheSnapshot::getArn,
                    ElastiCacheSnapshot::getTags, () -> lockFor("snapshot:" + id));
            case "subnetgroup" -> region.equals(regionResolver.getRegion())
                    ? heldTags(arn, () -> readInAccount(subnetGroups, account, id), group -> arn,
                            CacheSubnetGroup::getTags, () -> lockFor("sng:" + id))
                    : Map.of();
            case "parametergroup" -> heldTags(arn,
                    () -> readInAccount(parameterGroups, account, parameterGroupKey(region, id)), group -> arn,
                    CacheParameterGroup::getTags, () -> lockFor(parameterGroupKey(region, id)));
            default -> Map.of();
        };
    }

    /**
     * Whether {@code stored}, the ARN a resource is stored with, names the resource {@code arn} does as the handlers
     * find it: by its kind and id, in any case, whatever Region either names. The handlers that change or delete a
     * user, a user group, a replication group, a cluster or a snapshot find it by its id alone, whatever Region a
     * request is signed for, so IAM checks the one they act on with its tags.
     */
    private static boolean sameResource(String arn, String stored) {
        if (stored == null) {
            return false;
        }
        try {
            return AwsArnUtils.parse(arn).resource().equalsIgnoreCase(AwsArnUtils.parse(stored).resource());
        } catch (IllegalArgumentException expected) {
            // A stored ARN that is not one names no resource a request can.
            return false;
        }
    }

    /** The locks this service keeps; tests read this to see that a read of a resource it does not hold leaves none. */
    int heldLocks() {
        return parameterGroupLocks.size();
    }

    /**
     * A copy of the tags of the resource {@code find} gives when its ARN ({@code arnOf}) names the resource {@code arn}
     * does ({@link #sameResource}), taken under {@code lock}, which is asked for only once the resource is found.
     */
    private static <T> Map<String, String> heldTags(String arn, Supplier<Optional<T>> find, Function<T, String> arnOf,
                                                    Function<T, Map<String, String>> tagsOf, Supplier<Object> lock) {
        if (find.get().filter(resource -> sameResource(arn, arnOf.apply(resource))).isEmpty()) {
            return Map.of();
        }
        synchronized (lock.get()) {
            return find.get().filter(resource -> sameResource(arn, arnOf.apply(resource)))
                    .map(tagsOf)
                    .<Map<String, String>>map(LinkedHashMap::new)
                    .orElse(Map.of());
        }
    }

    public Map<String, String> addTagsToResource(String resourceArn, Map<String, String> tags,
                                                  String region) {
        TagResourceRef ref = ElastiCacheTagResourceArn.parse(resourceArn, region, regionResolver);
        return switch (ref.type()) {
            case "user" -> updateUserTags(ref, tags);
            case "usergroup" -> updateUserGroupTags(ref, tags);
            case "replicationgroup" -> updateReplicationGroupTags(ref, tags);
            case "cluster" -> updateCacheClusterTags(ref, tags);
            case "subnetgroup" -> updateCacheSubnetGroupTags(ref, tags);
            case "parametergroup" -> updateCacheParameterGroupTags(ref, tags);
            case "snapshot" -> updateSnapshotTags(ref, tags, null);
            default -> throw ElastiCacheTagResourceArn.invalid(resourceArn);
        };
    }

    public Map<String, String> removeTagsFromResource(String resourceArn, List<String> tagKeys,
                                                       String region) {
        TagResourceRef ref = ElastiCacheTagResourceArn.parse(resourceArn, region, regionResolver);
        return switch (ref.type()) {
            case "user" -> removeUserTags(ref, tagKeys);
            case "usergroup" -> removeUserGroupTags(ref, tagKeys);
            case "replicationgroup" -> removeReplicationGroupTags(ref, tagKeys);
            case "cluster" -> removeCacheClusterTags(ref, tagKeys);
            case "subnetgroup" -> removeCacheSubnetGroupTags(ref, tagKeys);
            case "parametergroup" -> removeCacheParameterGroupTags(ref, tagKeys);
            case "snapshot" -> updateSnapshotTags(ref, Map.of(), tagKeys);
            default -> throw ElastiCacheTagResourceArn.invalid(resourceArn);
        };
    }

    private Map<String, String> updateUserTags(TagResourceRef ref, Map<String, String> tags) {
        synchronized (userGroupLock) {
            ElastiCacheUser user = getUser(ref.id());
            requireResourceArn(user.getArn(), ref.resourceArn(), "UserNotFound", ref.id());
            user.getTags().putAll(tags);
            users.put(ref.id(), user);
            return new LinkedHashMap<>(user.getTags());
        }
    }

    private Map<String, String> removeUserTags(TagResourceRef ref, List<String> tagKeys) {
        synchronized (userGroupLock) {
            ElastiCacheUser user = getUser(ref.id());
            requireResourceArn(user.getArn(), ref.resourceArn(), "UserNotFound", ref.id());
            tagKeys.forEach(user.getTags()::remove);
            users.put(ref.id(), user);
            return new LinkedHashMap<>(user.getTags());
        }
    }

    private Map<String, String> updateUserGroupTags(TagResourceRef ref, Map<String, String> tags) {
        synchronized (userGroupLock) {
            ElastiCacheUserGroup userGroup = getUserGroup(ref.id());
            requireResourceArn(userGroup.getArn(), ref.resourceArn(), "UserGroupNotFound", ref.id());
            userGroup.getTags().putAll(tags);
            userGroups.put(userGroup.getUserGroupId(), userGroup);
            return new LinkedHashMap<>(userGroup.getTags());
        }
    }

    private Map<String, String> removeUserGroupTags(TagResourceRef ref, List<String> tagKeys) {
        synchronized (userGroupLock) {
            ElastiCacheUserGroup userGroup = getUserGroup(ref.id());
            requireResourceArn(userGroup.getArn(), ref.resourceArn(), "UserGroupNotFound", ref.id());
            tagKeys.forEach(userGroup.getTags()::remove);
            userGroups.put(userGroup.getUserGroupId(), userGroup);
            return new LinkedHashMap<>(userGroup.getTags());
        }
    }

    private Map<String, String> updateReplicationGroupTags(TagResourceRef ref, Map<String, String> tags) {
        synchronized (lockFor("rg:" + ref.id())) {
            ReplicationGroup group = getReplicationGroup(ref.id());
            requireResourceArn(group.getArn(), ref.resourceArn(), "ReplicationGroupNotFoundFault", ref.id());
            group.getTags().putAll(tags);
            groups.put(ref.id(), group);
            return new LinkedHashMap<>(group.getTags());
        }
    }

    private Map<String, String> removeReplicationGroupTags(TagResourceRef ref, List<String> tagKeys) {
        synchronized (lockFor("rg:" + ref.id())) {
            ReplicationGroup group = getReplicationGroup(ref.id());
            requireResourceArn(group.getArn(), ref.resourceArn(), "ReplicationGroupNotFoundFault", ref.id());
            tagKeys.forEach(group.getTags()::remove);
            groups.put(ref.id(), group);
            return new LinkedHashMap<>(group.getTags());
        }
    }

    private Map<String, String> updateCacheClusterTags(TagResourceRef ref, Map<String, String> tags) {
        synchronized (lockFor("cc:" + ref.id())) {
            StorageBackend<String, CacheCluster> store = cacheClusters.get(ref.id()).isPresent()
                    ? cacheClusters : memcachedClusters;
            CacheCluster cluster = store.get(ref.id())
                    .filter(value -> value.getServerlessCacheName() == null)
                    .orElseThrow(() -> new AwsException("CacheClusterNotFound",
                            "Cache cluster " + ref.id() + " not found.", 404));
            requireResourceArn(cluster.getArn(), ref.resourceArn(), "CacheClusterNotFound", ref.id());
            cluster.getTags().putAll(tags);
            store.put(ref.id(), cluster);
            return new LinkedHashMap<>(cluster.getTags());
        }
    }

    private Map<String, String> removeCacheClusterTags(TagResourceRef ref, List<String> tagKeys) {
        synchronized (lockFor("cc:" + ref.id())) {
            StorageBackend<String, CacheCluster> store = cacheClusters.get(ref.id()).isPresent()
                    ? cacheClusters : memcachedClusters;
            CacheCluster cluster = store.get(ref.id())
                    .filter(value -> value.getServerlessCacheName() == null)
                    .orElseThrow(() -> new AwsException("CacheClusterNotFound",
                            "Cache cluster " + ref.id() + " not found.", 404));
            requireResourceArn(cluster.getArn(), ref.resourceArn(), "CacheClusterNotFound", ref.id());
            tagKeys.forEach(cluster.getTags()::remove);
            store.put(ref.id(), cluster);
            return new LinkedHashMap<>(cluster.getTags());
        }
    }

    private Map<String, String> updateCacheSubnetGroupTags(TagResourceRef ref, Map<String, String> tags) {
        synchronized (lockFor("sng:" + ref.id())) {
            CacheSubnetGroup group = subnetGroups.get(ref.id()).orElseThrow(() ->
                    new AwsException("CacheSubnetGroupNotFoundFault", "Cache subnet group " + ref.id() + " not found.", 400));
            requireResourceArn(regionResolver.buildArn("elasticache", regionResolver.getRegion(),
                    "subnetgroup:" + ref.id()).toString(), ref.resourceArn(),
                    "CacheSubnetGroupNotFoundFault", ref.id(), 400);
            group.getTags().putAll(tags);
            subnetGroups.put(ref.id(), group);
            return new LinkedHashMap<>(group.getTags());
        }
    }

    private Map<String, String> removeCacheSubnetGroupTags(TagResourceRef ref, List<String> tagKeys) {
        synchronized (lockFor("sng:" + ref.id())) {
            CacheSubnetGroup group = subnetGroups.get(ref.id()).orElseThrow(() ->
                    new AwsException("CacheSubnetGroupNotFoundFault", "Cache subnet group " + ref.id() + " not found.", 400));
            requireResourceArn(regionResolver.buildArn("elasticache", regionResolver.getRegion(),
                    "subnetgroup:" + ref.id()).toString(), ref.resourceArn(),
                    "CacheSubnetGroupNotFoundFault", ref.id(), 400);
            tagKeys.forEach(group.getTags()::remove);
            subnetGroups.put(ref.id(), group);
            return new LinkedHashMap<>(group.getTags());
        }
    }

    /** Adds {@code tags} to a snapshot and removes {@code tagKeys}, under the lock its create and delete take. */
    private Map<String, String> updateSnapshotTags(TagResourceRef ref, Map<String, String> tags, List<String> tagKeys) {
        synchronized (lockFor("snapshot:" + ref.id())) {
            ElastiCacheSnapshot snapshot = getSnapshot(ref.id());
            requireResourceArn(snapshot.getArn(), ref.resourceArn(), "SnapshotNotFoundFault", ref.id());
            snapshot.getTags().putAll(tags);
            if (tagKeys != null) {
                tagKeys.forEach(snapshot.getTags()::remove);
            }
            snapshots.put(ref.id(), snapshot);
            return new LinkedHashMap<>(snapshot.getTags());
        }
    }

    private Map<String, String> updateCacheParameterGroupTags(TagResourceRef ref, Map<String, String> tags) {
        synchronized (parameterGroupLock(ref.id())) {
            CacheParameterGroup group = parameterGroups.get(parameterGroupKey(ref.id())).orElseThrow(() ->
                    new AwsException("CacheParameterGroupNotFound", "Cache parameter group " + ref.id() + " not found.", 404));
            requireResourceArn(regionResolver.buildArn("elasticache", regionResolver.getRegion(),
                    "parametergroup:" + ref.id()).toString(), ref.resourceArn(),
                    "CacheParameterGroupNotFound", ref.id());
            group.getTags().putAll(tags);
            parameterGroups.put(parameterGroupKey(ref.id()), group);
            return new LinkedHashMap<>(group.getTags());
        }
    }

    private Map<String, String> removeCacheParameterGroupTags(TagResourceRef ref, List<String> tagKeys) {
        synchronized (parameterGroupLock(ref.id())) {
            CacheParameterGroup group = parameterGroups.get(parameterGroupKey(ref.id())).orElseThrow(() ->
                    new AwsException("CacheParameterGroupNotFound", "Cache parameter group " + ref.id() + " not found.", 404));
            requireResourceArn(regionResolver.buildArn("elasticache", regionResolver.getRegion(),
                    "parametergroup:" + ref.id()).toString(), ref.resourceArn(),
                    "CacheParameterGroupNotFound", ref.id());
            tagKeys.forEach(group.getTags()::remove);
            parameterGroups.put(parameterGroupKey(ref.id()), group);
            return new LinkedHashMap<>(group.getTags());
        }
    }

    private static void requireResourceArn(String actualArn, String requestedArn, String errorCode, String id) {
        requireResourceArn(actualArn, requestedArn, errorCode, id, 404);
    }

    private static void requireResourceArn(String actualArn, String requestedArn, String errorCode, String id,
                                           int httpStatus) {
        if (actualArn == null || !actualArn.equalsIgnoreCase(requestedArn)) {
            throw new AwsException(errorCode, "Resource " + id + " not found.", httpStatus);
        }
    }

    /**
     * AWS provisions a built-in user with id and name {@code default} in every account; redis
     * user groups must contain a user named default. Seeded on first touch of the user store.
     *
     * ponytail: users are keyed per account, not per region, so the ARN carries the region of the
     * first request that seeded it; region-scope the user store if per-region ARNs matter.
     */
    private void ensureDefaultUser() {
        if (users.get(DEFAULT_USER_ID).isPresent()) {
            return;
        }
        // re-checked under the lock tag updates hold, so a racing seed cannot overwrite a tag just added
        synchronized (userGroupLock) {
            if (users.get(DEFAULT_USER_ID).isEmpty()) {
                ElastiCacheUser user = new ElastiCacheUser(DEFAULT_USER_ID, DEFAULT_USER_ID, AuthMode.NO_AUTH,
                        List.of(), "on ~* +@all", "redis", "active", Instant.now());
                user.setArn(regionResolver.buildArn("elasticache", regionResolver.getRegion(),
                        "user:" + DEFAULT_USER_ID));
                users.put(DEFAULT_USER_ID, user);
            }
        }
    }

    /** AWS: the built-in default user cannot be modified or deleted; a custom user named default can. */
    private static void requireNotBuiltInDefault(String userId, String action) {
        if (DEFAULT_USER_ID.equals(userId)) {
            throw new AwsException("InvalidParameterValue", "The default user cannot be " + action + ".", 400);
        }
    }

    private Optional<ElastiCacheUser> findUser(String userId) {
        ensureDefaultUser();
        return users.get(userId);
    }

    public ElastiCacheUser getUser(String userId) {
        return findUser(userId).orElseThrow(() ->
                new AwsException("UserNotFound", "User " + userId + " not found.", 404));
    }

    public Collection<ElastiCacheUser> listUsers(String filterUserId, String filterEngine) {
        // UserId wins when both filters are sent; AWS documents no interaction between them.
        if (filterUserId != null && !filterUserId.isBlank()) {
            return findUser(filterUserId).flatMap(this::inRequestRegion)
                    .map(List::of)
                    .orElseThrow(() -> new AwsException("UserNotFound",
                            "User " + filterUserId + " not found.", 404));
        }
        ensureDefaultUser();
        if (filterEngine != null && !filterEngine.isBlank()) {
            return users.scan(k -> true).stream()
                    .map(this::inRequestRegion).flatMap(Optional::stream)
                    .filter(u -> filterEngine.equalsIgnoreCase(u.getEngine()))
                    .toList();
        }
        return users.scan(k -> true).stream().map(this::inRequestRegion).flatMap(Optional::stream).toList();
    }

    /**
     * Replication groups, cache clusters (including Memcached ones, which DescribeCacheClusters lists too), users and
     * user groups are stored per account; like AWS, the Describe* listings only show the requesting Region's
     * ({@link RegionResolver#inRequestRegion}). The getters stay unscoped: credential lookups, restore and validation
     * run outside a request.
     *
     * <p>{@code user} as the request's Region lists it, or empty when it is another Region's. AWS has the built-in
     * default user in every Region; Floci seeds one per account, so it is listed in every Region, with that
     * Region's ARN.
     */
    private Optional<ElastiCacheUser> inRequestRegion(ElastiCacheUser user) {
        if (!DEFAULT_USER_ID.equals(user.getUserId())) {
            return regionResolver.inRequestRegion(user.getArn()) ? Optional.of(user) : Optional.empty();
        }
        String arn = regionResolver.buildArn("elasticache", regionResolver.getRegion(), "user:" + DEFAULT_USER_ID);
        if (arn.equals(user.getArn())) {
            return Optional.of(user);
        }
        ElastiCacheUser regional = new ElastiCacheUser(user.getUserId(), user.getUserName(), user.getAuthMode(),
                user.getPasswords(), user.getAccessString(), user.getEngine(), user.getStatus(), user.getCreatedAt());
        regional.setTags(user.getTags());
        regional.setArn(arn);
        return Optional.of(regional);
    }

    /**
     * Applies a ModifyUser request. A non-null {@code authMode} switches the user's
     * authentication and replaces its passwords with {@code passwords}; {@code accessString}
     * replaces the access string and {@code appendAccessString} adds to it.
     */
    public ElastiCacheUser modifyUser(String userId, AuthMode authMode, List<String> passwords,
                                      String accessString, String appendAccessString, String engine) {
        ElastiCacheUser user = getUser(userId);
        requireNotBuiltInDefault(userId, "modified");
        // Storage backends hand back the live stored object, so validate everything
        // before the first setter — a rejected request must not leave changes behind.
        String normalizedEngine = (engine == null || engine.isBlank()) ? null : normalizeEngine(engine);
        ElastiCacheUser modified = applyUserModification(userId, user, authMode, passwords, accessString,
                appendAccessString, normalizedEngine);
        if (accessString != null || appendAccessString != null) {
            reapplyAccessString(userId, modified);
        }
        return modified;
    }

    /** Lets the open sessions of every cache the user can sign in to pick up its new access string. */
    private void reapplyAccessString(String userId, ElastiCacheUser user) {
        for (ReplicationGroup group : groups.scan(k -> true)) {
            if (effectiveUserIds(groups.accountId(), group).contains(userId)) {
                proxyManager.refreshUser(group.getReplicationGroupId(), user.getUserName());
                // Each node of a cluster-mode group has a proxy and a backend ACL of its own.
                for (ClusterNode node : group.getClusterNodes()) {
                    proxyManager.refreshUser(node.getMemberClusterId(), user.getUserName());
                }
            }
        }
        for (CacheCluster cluster : cacheClusters.scan(k -> true)) {
            if (cluster.getServerlessCacheName() != null && cluster.getUserGroupId() != null) {
                String account = cluster.getOwnerAccountId() != null ? cluster.getOwnerAccountId() : cacheClusters.accountId();
                ElastiCacheUserGroup group = userGroups.getForAccount(account,
                        normalizeUserGroupId(cluster.getUserGroupId())).orElse(null);
                if (group != null && group.getUserIds().contains(userId)) {
                    proxyManager.refreshUser(cluster.getCacheClusterId(), user.getUserName());
                }
            }
        }
    }

    private ElastiCacheUser applyUserModification(String userId, ElastiCacheUser user, AuthMode authMode,
                                                  List<String> passwords, String accessString,
                                                  String appendAccessString, String normalizedEngine) {
        synchronized (userGroupLock) {
            String nextEngine = normalizedEngine != null ? normalizedEngine : user.getEngine();
            AuthMode nextAuthMode = authMode != null ? authMode : user.getAuthMode();
            if (nextAuthMode == AuthMode.IAM) {
                validateIamUser(userId, user.getUserName());
                for (ElastiCacheUserGroup userGroup : userGroups.scan(k -> true)) {
                    if (userGroup.getUserIds().contains(userId)) {
                        for (ReplicationGroup group : replicationGroupsUsing(userGroup.getUserGroupId())) {
                            if (!group.isEncryptedInTransit()) {
                                throw new AwsException("InvalidParameterCombination",
                                        "Transit encryption must be enabled to use IAM authentication.", 400);
                            }
                            requireIamEngineVersionCompatible(group.getEngine(), group.getEngineVersion());
                        }
                    }
                }
                // Validate replication groups where user is directly associated (#4502)
                for (ReplicationGroup group : groups.scan(k -> true)) {
                    if (group.getAssociatedUserIds() != null && group.getAssociatedUserIds().contains(userId)) {
                        if (!group.isEncryptedInTransit()) {
                            throw new AwsException("InvalidParameterCombination",
                                    "Transit encryption must be enabled to use IAM authentication.", 400);
                        }
                        requireIamEngineVersionCompatible(group.getEngine(), group.getEngineVersion());
                    }
                }
            }
            if (!nextEngine.equals(user.getEngine()) || nextAuthMode != user.getAuthMode()) {
                // the user must still satisfy every user group that holds it
                for (ElastiCacheUserGroup userGroup : userGroups.scan(k -> true)) {
                    if (userGroup.getUserIds().contains(userId)) {
                        requireMemberAllowed(userGroup.getEngine(), userId, nextEngine, nextAuthMode);
                    }
                }
            }
            if (authMode != null) {
                user.setAuthMode(authMode);
                user.setPasswords(passwords != null ? passwords : List.of());
            }
            if (accessString != null) {
                user.setAccessString(accessString);
            } else if (appendAccessString != null) {
                String current = user.getAccessString();
                user.setAccessString(current == null || current.isBlank()
                        ? appendAccessString
                        : current + " " + appendAccessString);
            }
            if (normalizedEngine != null) {
                user.setEngine(normalizedEngine);
            }
            users.put(userId, user);
            return user;
        }
    }

    public void deleteUser(String userId) {
        if (findUser(userId).isEmpty()) {
            throw new AwsException("UserNotFound", "User " + userId + " not found.", 404);
        }
        requireNotBuiltInDefault(userId, "deleted");
        synchronized (userGroupLock) {
            users.delete(userId);
            // AWS removes a deleted user from every user group it belongs to
            for (ElastiCacheUserGroup userGroup : userGroups.scan(k -> true)) {
                if (userGroup.getUserIds().remove(userId)) {
                    userGroups.put(userGroup.getUserGroupId(), userGroup);
                }
            }
        }
        for (ReplicationGroup group : groups.scan(k -> true)) {
            synchronized (lockFor("rg:" + group.getReplicationGroupId())) {
                if (group.getAssociatedUserIds().remove(userId)) {
                    groups.put(group.getReplicationGroupId(), group);
                }
            }
        }
        LOG.infov("ElastiCache user {0} deleted", userId);
    }

    // ── User groups ───────────────────────────────────────────────────────────

    public ElastiCacheUserGroup createUserGroup(String userGroupId, String engine, List<String> userIds,
                                                String region) {
        return createUserGroup(userGroupId, engine, userIds, region, Map.of());
    }

    public ElastiCacheUserGroup createUserGroup(String userGroupId, String engine, List<String> userIds,
                                                String region, Map<String, String> tags) {
        String id = normalizeUserGroupId(userGroupId);
        // Engine is required on AWS; a missing value defaults to redis as CreateUser does.
        String normalizedEngine = (engine == null || engine.isBlank()) ? "redis" : normalizeEngine(engine);
        Set<String> members = new LinkedHashSet<>(userIds != null ? userIds : List.of());
        synchronized (userGroupLock) {
            validateUserGroupMembers(normalizedEngine, members);
            if (userGroups.get(id).isPresent()) {
                throw new AwsException("UserGroupAlreadyExists",
                        "User group " + id + " already exists.", 400);
            }
            ElastiCacheUserGroup userGroup = new ElastiCacheUserGroup(
                    id, normalizedEngine, members, "active", Instant.now());
            userGroup.setArn(regionResolver.buildArn("elasticache", region, "usergroup:" + id));
            userGroup.setTags(tags);
            userGroups.put(id, userGroup);
            LOG.infov("ElastiCache user group {0} created with {1} users", id, members.size());
            return userGroup;
        }
    }

    public ElastiCacheUserGroup getUserGroup(String userGroupId) {
        return userGroups.get(normalizeUserGroupId(userGroupId)).orElseThrow(() -> userGroupNotFound(userGroupId));
    }

    public Collection<ElastiCacheUserGroup> listUserGroups(String filterUserGroupId) {
        if (filterUserGroupId != null && !filterUserGroupId.isBlank()) {
            ElastiCacheUserGroup userGroup = getUserGroup(filterUserGroupId);
            if (!regionResolver.inRequestRegion(userGroup.getArn())) {
                throw userGroupNotFound(filterUserGroupId);
            }
            return List.of(userGroup);
        }
        return userGroups.scan(k -> true).stream().filter(g -> regionResolver.inRequestRegion(g.getArn())).toList();
    }

    public ElastiCacheUserGroup modifyUserGroup(String userGroupId, List<String> userIdsToAdd,
                                                List<String> userIdsToRemove, String engine) {
        return updateUserGroup(userGroupId, engine, current -> {
            Set<String> members = new LinkedHashSet<>(current);
            if (userIdsToAdd != null) {
                members.addAll(userIdsToAdd);
            }
            if (userIdsToRemove != null) {
                members.removeAll(userIdsToRemove);
            }
            return members;
        });
    }

    public ElastiCacheUserGroup setUserGroupMembers(String userGroupId, List<String> userIds, String engine) {
        return updateUserGroup(userGroupId, engine,
                current -> userIds == null ? new LinkedHashSet<>() : new LinkedHashSet<>(userIds));
    }

    private ElastiCacheUserGroup updateUserGroup(String userGroupId, String engine,
                                                 UnaryOperator<Set<String>> membership) {
        String id = normalizeUserGroupId(userGroupId);
        synchronized (userGroupLock) {
            ElastiCacheUserGroup userGroup = getUserGroup(id);
            // Validate the resulting group before changing the stored object.
            String newEngine = (engine == null || engine.isBlank()) ? userGroup.getEngine() : normalizeEngine(engine);
            Set<String> members = membership.apply(userGroup.getUserIds());
            validateUserGroupMembers(newEngine, members);
            if (!newEngine.equals(userGroup.getEngine())) {
                for (ReplicationGroup group : replicationGroupsUsing(id)) {
                    requireEngineCompatible(newEngine, id, group.getEngine());
                }
                for (String cacheEngine : userGroup.getServerlessCacheEngines().values()) {
                    requireEngineCompatible(newEngine, id, cacheEngine);
                }
            }
            if (hasIamUser(members)) {
                for (ReplicationGroup group : replicationGroupsUsing(id)) {
                    if (!group.isEncryptedInTransit()) {
                        throw new AwsException("InvalidParameterCombination",
                                "Transit encryption must be enabled to use IAM authentication.", 400);
                    }
                    requireIamEngineVersionCompatible(group.getEngine(), group.getEngineVersion());
                }
            }
            userGroup.setEngine(newEngine);
            userGroup.setUserIds(members);
            userGroups.put(id, userGroup);
            return userGroup;
        }
    }

    public ElastiCacheUserGroup deleteUserGroup(String userGroupId) {
        String id = normalizeUserGroupId(userGroupId);
        synchronized (userGroupLock) {
            ElastiCacheUserGroup userGroup = getUserGroup(id);
            List<String> replicationGroupIds = replicationGroupIdsUsing(id);
            if (!replicationGroupIds.isEmpty() || reservedUserGroups.containsKey(userGroupReservationKey(id))) {
                throw new AwsException("InvalidUserGroupState",
                        "User group " + id + " is in use by a replication group. Disassociate it before deleting it.", 400);
            }
            if (!userGroup.getServerlessCacheEngines().isEmpty()) {
                throw new AwsException("InvalidUserGroupState",
                        "User group " + id + " is in use by a serverless cache. Disassociate it before deleting it.", 400);
            }
            userGroups.delete(id);
            userGroup.setStatus("deleting");
            LOG.infov("ElastiCache user group {0} deleted", id);
            return userGroup;
        }
    }

    /** Checks, under the user group lock, that a serverless cache of this engine may use the group. */
    void validateServerlessAssociation(String userGroupId, String cacheEngine) {
        synchronized (userGroupLock) {
            ElastiCacheUserGroup userGroup = getUserGroup(userGroupId);
            requireEngineCompatible(userGroup.getEngine(), userGroup.getUserGroupId(), normalizeEngine(cacheEngine));
        }
    }

    void attachServerlessCache(String userGroupId, String cacheName, String cacheEngine) {
        synchronized (userGroupLock) {
            ElastiCacheUserGroup userGroup = getUserGroup(userGroupId);
            requireEngineCompatible(userGroup.getEngine(), userGroup.getUserGroupId(), normalizeEngine(cacheEngine));
            userGroup.getServerlessCacheEngines().put(cacheName, normalizeEngine(cacheEngine));
            userGroups.put(userGroup.getUserGroupId(), userGroup);
        }
    }

    void detachServerlessCache(String userGroupId, String cacheName) {
        synchronized (userGroupLock) {
            Optional<ElastiCacheUserGroup> userGroup = userGroups.get(normalizeUserGroupId(userGroupId));
            if (userGroup.isPresent() && userGroup.get().getServerlessCacheEngines().remove(cacheName) != null) {
                userGroups.put(userGroup.get().getUserGroupId(), userGroup.get());
            }
        }
    }

    public List<String> replicationGroupIdsUsing(String userGroupId) {
        return replicationGroupsUsing(normalizeUserGroupId(userGroupId)).stream()
                .map(ReplicationGroup::getReplicationGroupId)
                .toList();
    }

    /** The request Region's user groups the user is a member of, as DescribeUserGroups lists them there. */
    public List<String> userGroupIdsContaining(String userId) {
        return userGroups.scan(k -> true).stream()
                .filter(g -> regionResolver.inRequestRegion(g.getArn()))
                .filter(g -> g.getUserIds().contains(userId))
                .map(ElastiCacheUserGroup::getUserGroupId)
                .toList();
    }

    private List<ReplicationGroup> replicationGroupsUsing(String normalizedUserGroupId) {
        return groups.scan(k -> true).stream()
                .filter(g -> g.getUserGroupIds().contains(normalizedUserGroupId))
                .toList();
    }

    /**
     * The users that can authenticate against a replication group: the members of its user
     * groups, read at the time of the check so a ModifyUserGroup applies at once, plus any user
     * associated with it directly.
     */
    private Set<String> effectiveUserIds(String accountId, ReplicationGroup group) {
        Set<String> userIds = new LinkedHashSet<>(group.getAssociatedUserIds());
        for (String userGroupId : group.getUserGroupIds()) {
            userGroups.getForAccount(accountId, userGroupId).ifPresent(g -> userIds.addAll(g.getUserIds()));
        }
        return userIds;
    }

    /**
     * A redis user group must contain a user named {@code default}; a valkey one need not, but
     * cannot contain a user without authentication. Valkey users only join valkey user groups,
     * and two members cannot share a user name.
     */
    private void validateUserGroupMembers(String engine, Set<String> userIds) {
        Set<String> userNames = new HashSet<>();
        boolean hasDefaultUser = false;
        for (String userId : userIds) {
            ElastiCacheUser user = getUser(userId);
            requireMemberAllowed(engine, userId, user.getEngine(), user.getAuthMode());
            if (!userNames.add(user.getUserName())) {
                throw new AwsException("DuplicateUserName",
                        "More than one user in the user group has the user name " + user.getUserName() + ".", 400);
            }
            hasDefaultUser |= "default".equals(user.getUserName());
        }
        if ("redis".equals(engine) && !hasDefaultUser) {
            throw new AwsException("DefaultUserRequired", "You must add default user to a user group.", 400);
        }
    }

    private static void requireMemberAllowed(String userGroupEngine, String userId, String userEngine,
                                             AuthMode authMode) {
        if ("redis".equals(userGroupEngine) && "valkey".equals(userEngine)) {
            throw new AwsException("InvalidParameterValue",
                    "User " + userId + " uses the valkey engine and can only belong to valkey user groups.", 400);
        }
        if ("valkey".equals(userGroupEngine) && authMode == AuthMode.NO_AUTH) {
            throw new AwsException("InvalidParameterValue",
                    "User " + userId + " requires no password and cannot belong to a valkey user group.", 400);
        }
    }

    /** RBAC needs in-transit encryption, and a valkey user group only serves valkey caches. */
    private void requireAssociable(ElastiCacheUserGroup userGroup, boolean encryptedInTransit, String engine, String engineVersion) {
        if (hasIamUser(userGroup)) {
            if (!encryptedInTransit) {
                throw new AwsException("InvalidParameterCombination",
                        "Transit encryption must be enabled to use IAM authentication.", 400);
            }
            requireIamEngineVersionCompatible(engine, engineVersion);
        }
        if (!encryptedInTransit) {
            throw new AwsException("InvalidParameterCombination",
                    "User group " + userGroup.getUserGroupId()
                            + " can only be associated with a replication group that has in-transit encryption enabled.", 400);
        }
        requireEngineCompatible(userGroup.getEngine(), userGroup.getUserGroupId(), engine);
    }

    private boolean hasIamUser(Collection<String> userIds) {
        if (userIds == null) {
            return false;
        }
        for (String uid : userIds) {
            ElastiCacheUser u = users.get(uid).orElse(null);
            if (u != null && u.getAuthMode() == AuthMode.IAM) {
                return true;
            }
        }
        return false;
    }

    private boolean hasIamUser(ElastiCacheUserGroup userGroup) {
        return userGroup != null && hasIamUser(userGroup.getUserIds());
    }

    private static void validateIamUser(String userId, String userName) {
        if (!USER_ID_PATTERN.matcher(userId).matches()) {
            throw new AwsException("InvalidParameterValue",
                    "The parameter UserId must be between 1 and 128 characters long, must contain only letters, numbers, and hyphens, and must start with a letter.", 400);
        }
        if ("default".equalsIgnoreCase(userName)) {
            throw new AwsException("InvalidParameterValue",
                    "The default user cannot be configured to use IAM authentication.", 400);
        }
        if (!userId.equals(userName)) {
            throw new AwsException("InvalidParameterCombination",
                    "UserId must be equal to UserName when AuthenticationMode Type is IAM.", 400);
        }
    }

    private static void requireIamEngineVersionCompatible(String engine, String engineVersion) {
        if ("redis".equalsIgnoreCase(engine) && !isEngineVersionAtLeast(engineVersion, "7.0")) {
            throw new AwsException("InvalidParameterCombination",
                    "IAM authentication is only supported for Redis version 7.0 and above.", 400);
        }
        if ("valkey".equalsIgnoreCase(engine) && !isEngineVersionAtLeast(engineVersion, "7.2")) {
            throw new AwsException("InvalidParameterCombination",
                    "IAM authentication is only supported for Valkey version 7.2 and above.", 400);
        }
    }

    private static void requireEngineCompatible(String userGroupEngine, String userGroupId, String replicationGroupEngine) {
        if ("valkey".equals(userGroupEngine) && !"valkey".equals(replicationGroupEngine)) {
            throw new AwsException("InvalidParameterCombination",
                    "User group " + userGroupId + " uses the valkey engine and can only be associated with a valkey cache.", 400);
        }
    }

    private static String normalizeUserGroupId(String userGroupId) {
        if (userGroupId == null || userGroupId.isBlank()) {
            throw new AwsException("InvalidParameterValue", "UserGroupId is required.", 400);
        }
        // AWS stores the id as a lowercase string
        return userGroupId.toLowerCase(Locale.ROOT);
    }

    private static AwsException userGroupNotFound(String userGroupId) {
        return new AwsException("UserGroupNotFound", "User group " + userGroupId + " not found.", 404);
    }

    /**
     * Validates a Redis AUTH password for the given group.
     * Checks the group-level authToken first, then falls back to the "default" user
     * associated with the group (per Redis 6+ ACL spec, single-arg AUTH only
     * authenticates the default user). Only users explicitly added via
     * ModifyReplicationGroup are checked, preventing cross-group credential leakage.
     */
    public boolean validatePassword(String groupId, String username, String password) {
        return validatePassword(groups.accountId(), groupId, username, password);
    }

    /**
     * The account-explicit form {@link #groupAuthenticator} calls, for the reason given on
     * {@link #validateCacheClusterPassword(String, String, String, String)}.
     */
    private boolean validatePassword(String accountId, String groupId, String username, String password) {
        ReplicationGroup group = groups.getForAccount(accountId, groupId).orElse(null);
        if (group == null) {
            return false;
        }

        if (username == null || username.isEmpty() || "default".equals(username)) {
            // AUTH password form: the group-level auth tokens first, unless user groups replaced them
            if (group.getUserGroupIds().isEmpty() && group.takesAuthToken(password)) {
                return true;
            }
            // Fall back to the "default" user among this group's members
            Set<String> groupUserIds = effectiveUserIds(accountId, group);
            ElastiCacheUser defaultUser = groupUserIds.stream()
                    .map(id -> users.getForAccount(accountId, id).orElse(null))
                    .filter(u -> u != null && "default".equals(u.getUserName()))
                    .findFirst()
                    .orElse(null);
            if (defaultUser == null || !defaultUser.isEnabled()) {
                return false;
            }
            if (defaultUser.getAuthMode() == AuthMode.NO_AUTH) {
                return true;
            }
            if (defaultUser.getAuthMode() == AuthMode.PASSWORD) {
                return defaultUser.getPasswords() != null && defaultUser.getPasswords().contains(password);
            }
            return false;
        }
        // AUTH username password form: find user by userName, scoped to group
        Set<String> groupUserIds = effectiveUserIds(accountId, group);
        ElastiCacheUser targetUser = groupUserIds.stream()
                .map(id -> users.getForAccount(accountId, id).orElse(null))
                .filter(u -> u != null && username.equals(u.getUserName()))
                .findFirst()
                .orElse(null);
        if (targetUser == null || !targetUser.isEnabled()) {
            return false;
        }
        if (targetUser.getAuthMode() == AuthMode.NO_AUTH) {
            return true;
        }
        if (targetUser.getAuthMode() == AuthMode.PASSWORD) {
            return targetUser.getPasswords() != null && targetUser.getPasswords().contains(password);
        }
        return false;
    }

    /**
     * Whether the proxy authenticates each user by its own mode. A user group switches that on
     * even while it has no members, since RBAC then admits nobody rather than every caller.
     */
    public boolean hasMembers(String groupId) {
        return hasMembers(groups.accountId(), groupId);
    }

    private boolean hasMembers(String accountId, String groupId) {
        ReplicationGroup group = groups.getForAccount(accountId, groupId).orElse(null);
        if (group == null) {
            return false;
        }
        if (!group.getUserGroupIds().isEmpty()) {
            return true;
        }
        return group.getAssociatedUserIds().stream()
                .anyMatch(id -> users.getForAccount(accountId, id).isPresent());
    }

    public AuthMode memberAuthMode(String groupId, String username) {
        return memberAuthMode(groups.accountId(), groupId, username);
    }

    private AuthMode memberAuthMode(String accountId, String groupId, String username) {
        ElastiCacheUser member = groupMember(accountId, groupId, username);
        return member == null ? null : member.getAuthMode();
    }

    /** The enabled user of the group that {@code username} names, {@code default} for a blank name; null for none. */
    private ElastiCacheUser groupMember(String accountId, String groupId, String username) {
        ReplicationGroup group = groups.getForAccount(accountId, groupId).orElse(null);
        if (group == null) {
            return null;
        }
        String target = (username == null || username.isEmpty()) ? "default" : username;
        return effectiveUserIds(accountId, group).stream()
                .map(id -> users.getForAccount(accountId, id).orElse(null))
                .filter(u -> u != null && target.equals(u.getUserName()) && u.isEnabled())
                .findFirst()
                .orElse(null);
    }

    /**
     * The resources an IAM authentication token connects to, on each of which its signer needs the connect action:
     * "The IAM identity needs an associated policy to grant the elasticache:Connect action to the ElastiCache cache
     * and ElastiCache user". The user is named by the ARN it is reported with. None when the cache or the user is
     * missing, so under IAM enforcement such a token signs in nowhere: a group persisted as IAM before IAM sign-in
     * needed an IAM user holds none.
     */
    private List<String> connectResources(String accountId, String cache, ElastiCacheUser member) {
        if (cache == null || member == null) {
            return List.of();
        }
        return List.of(cache, userArn(accountId, member));
    }

    /**
     * The ARN {@code user} of {@code accountId} is reported with: the one stored at CreateUser. A user persisted before
     * it was stored keeps the default-Region ARN it was always reported with, so its identity stays stable.
     */
    public String userArn(String accountId, ElastiCacheUser user) {
        if (user.getArn() != null) {
            return user.getArn();
        }
        return AwsArnUtils.Arn.of("elasticache", regionResolver.getDefaultRegion(), accountId,
                "user:" + user.getUserId()).toString();
    }

    /**
     * Bound to the account that owns the group, captured when the proxy is registered: the proxy
     * calls back on its own thread, where the store's implicit account is always the default one,
     * so a lookup by id alone would miss another account's group or find the default account's
     * group of the same name.
     */
    private ElastiCacheAuthProxy.PasswordValidator groupAuthenticator(String accountId, String groupId) {
        return new ElastiCacheAuthProxy.PasswordValidator() {
            @Override
            public boolean validatePassword(String username, String password) {
                return ElastiCacheService.this.validatePassword(accountId, groupId, username, password);
            }

            @Override
            public boolean hasMembers() {
                return ElastiCacheService.this.hasMembers(accountId, groupId);
            }

            @Override
            public AuthMode memberAuthMode(String username) {
                return ElastiCacheService.this.memberAuthMode(accountId, groupId, username);
            }

            @Override
            public AuthMode authMode() {
                return groups.getForAccount(accountId, groupId).map(ReplicationGroup::getAuthMode).orElse(null);
            }

            @Override
            public TransitEncryption transitEncryption() {
                return groups.getForAccount(accountId, groupId)
                        .map(ReplicationGroup::transitEncryption).orElse(TransitEncryption.REQUIRED);
            }

            @Override
            public String accessString(String username) {
                ReplicationGroup group = groups.getForAccount(accountId, groupId).orElse(null);
                if (group == null) {
                    return null;
                }
                return effectiveUserIds(accountId, group).stream()
                        .map(id -> users.getForAccount(accountId, id).orElse(null))
                        .filter(user -> user != null && username.equals(user.getUserName()))
                        .map(ElastiCacheUser::getAccessString).findFirst().orElse(null);
            }

            @Override
            public boolean clusterMode() {
                return groups.getForAccount(accountId, groupId).map(ReplicationGroup::isClusterEnabled).orElse(false);
            }

            @Override
            public void prepareClusterReplication() {
                secureClusterReplication(accountId, groupId);
            }

            @Override
            public String ownerAccountId() {
                return accountId;
            }

            @Override
            public List<String> connectResources(String username) {
                return ElastiCacheService.this.connectResources(accountId,
                        groups.getForAccount(accountId, groupId).map(ReplicationGroup::getArn).orElse(null),
                        groupMember(accountId, groupId, username));
            }
        };
    }

    /**
     * Gives the nodes of a cluster-mode group their replication credentials the first time one of them
     * is about to turn its default user off. The nodes' container ids name the running cluster, so a
     * cluster restored with new containers is secured again.
     */
    private void secureClusterReplication(String accountId, String groupId) {
        ReplicationGroup group = groups.getForAccount(accountId, groupId).orElse(null);
        if (group == null || group.getClusterNodes().isEmpty()) {
            return;
        }
        List<ClusterNode> nodes = group.getClusterNodes();
        String running = accountId + "/" + String.join(",", nodes.stream().map(ClusterNode::getContainerId).toList());
        synchronized (lockFor("rg-replication:" + accountId + "/" + groupId)) {
            if (securedClusterReplication.contains(running)) {
                return;
            }
            clusterFormation.secureReplication(groupId, nodes.stream()
                    .map(node -> new Endpoint(node.getContainerHost(), node.getContainerPort())).toList());
            securedClusterReplication.add(running);
        }
    }

    // AWS allows only redis and valkey.
    private static String normalizeEngine(String engine) {
        String normalized = engine.toLowerCase(Locale.ROOT);
        if (!"redis".equals(normalized) && !"valkey".equals(normalized)) {
            throw new AwsException("InvalidParameterValue",
                    "Engine must be 'redis' or 'valkey'.", 400);
        }
        return normalized;
    }

    private String resolveEndpointHost() {
        return config.hostname().orElse("localhost");
    }

    /**
     * Cluster-mode groups bake this name into MOVED/ASK redirects and topology responses that
     * every client must resolve, unlike the plain endpoint host that clients may override —
     * so a hostname resolvable only inside Floci's Docker network (e.g. a Compose service
     * name) needs the cluster-announce-hostname override.
     */
    private String resolveClusterAnnounceHost() {
        return config.services().elasticache().clusterAnnounceHostname()
                .filter(host -> !host.isBlank())
                .orElseGet(this::resolveEndpointHost);
    }

    private int allocateProxyPort() {
        return allocateProxyPort(null);
    }

    /**
     * Honors the request's {@code Port} when it is free and inside the proxy range, and otherwise
     * serves the cache on a port from that range instead of refusing it.
     *
     * <p>On AWS, Port belongs to a cache's own endpoint. 6379 is the Redis default, so nearly
     * every ElastiCache cluster in the world uses it and they coexist: AWS gives each cache a DNS
     * name of its own, and the port never has to distinguish them. Floci multiplexes every
     * cache's proxy onto one host, where a TCP port is exclusive and the port is the only thing
     * that does distinguish them. Refusing the second cache on 6379, which is what this method
     * used to do, diverges from AWS on an entirely ordinary request: any module standing up two
     * Redis clusters, and any suite running one per test in parallel, failed at the second
     * create.
     *
     * <p>Which leaves a choice about the port a caller pinned but cannot have, and only two of
     * the three obvious answers are safe. Refusing is the divergence above. Reporting the pinned
     * port anyway, while listening on another, is worse than it sounds: the endpoint then names
     * a listener belonging to a <em>different</em> cache, so a client that dials it reads someone
     * else's data and is told nothing. That is the failure #4094 removed on the restore path,
     * where "the old endpoint then reached an unrelated cache instead of failing cleanly".
     *
     * <p>So the port a cache reports is always the port it is actually on. A caller that pinned
     * an unavailable port sees drift, which terraform surfaces as a replacement-forcing diff on
     * the next plan. That is a visible, reversible failure, where the alternative is a silent
     * wrong answer, and the create still succeeds. The WARN below names the port that was served
     * and why the pinned one could not be.
     *
     * <p>A port outside the proxy range is substituted for the same reason rather than refused:
     * the range bounds what this emulator may listen on, and never bounded what AWS accepts. The
     * only rejection left is a range check, 1150 to 65535, which is the bound
     * {@code RdsService.reserveProxyPort} applies to the same argument. Nothing here establishes
     * that it is ElastiCache's real lower bound on AWS, so do not read it as one; it is strictly
     * more permissive than the proxy-range check it replaced, which bounds the risk to accepting
     * a port AWS would refuse rather than refusing one AWS accepts.
     */
    private int allocateProxyPort(Integer requested) {
        int base = config.services().elasticache().proxyBasePort();
        int max = config.services().elasticache().proxyMaxPort();
        if (requested != null) {
            if (requested < 1150 || requested > 65535) {
                throw new AwsException("InvalidParameterValue",
                        "Port must be between 1150 and 65535.", 400);
            }
            if (requested >= base && requested <= max && usedPorts.add(requested)) {
                return requested;
            }
            int substitute = scanForFreePort(base, max);
            LOG.warnv("ElastiCache port {0} could not be served: it is {1}. This cache is on {2} "
                            + "instead, and that is the port its endpoint reports.",
                    String.valueOf(requested),
                    requested < base || requested > max
                            ? "outside the proxy range " + base + "-" + max
                            : "already in use by another cache here",
                    String.valueOf(substitute));
            return substitute;
        }
        return scanForFreePort(base, max);
    }

    private int scanForFreePort(int base, int max) {
        for (int port = base; port <= max; port++) {
            if (usedPorts.add(port)) {
                return port;
            }
        }
        // Proxy-port exhaustion is a Floci-side limit, but on the wire it must look like the
        // modeled capacity fault. botocore/smithy declare InsufficientCacheClusterCapacityFault
        // for CreateReplicationGroup: awsQueryError code InsufficientCacheClusterCapacity,
        // HTTP 400, Sender fault. The old InsufficientReplicationGroupCapacity/503 is invented —
        // no such shape exists, so SDK clients cannot map it. Keep the real cause in the log.
        LOG.warnv("ElastiCache proxy port range {0}-{1} exhausted; returning InsufficientCacheClusterCapacity", base, max);
        throw new AwsException("InsufficientCacheClusterCapacity",
                "The requested cache node type is not available in the specified Availability Zone.", 400);
    }

    private void releaseProxyPort(int port) {
        usedPorts.remove(port);
    }

    private int reserveOrAllocateProxyPort(int persistedPort) {
        if (persistedPort > 0 && usedPorts.add(persistedPort)) {
            return persistedPort;
        }
        return allocateProxyPort();
    }

    // ── Cache Subnet Groups ───────────────────────────────────────────────────

    /**
     * Creates a subnet group. The VPC and each subnet's availability zone are read from the
     * subnets rather than the request, because that is where AWS takes them from — which makes
     * resolving them against EC2 part of answering, not an optional check.
     */
    public CacheSubnetGroup createCacheSubnetGroup(String name, String description,
                                                   List<String> subnetIds, Map<String, String> tags) {
        validateSubnetGroupName(name);
        synchronized (lockFor("sng:" + name)) {
            if (subnetGroups.get(name).isPresent()) {
                throw new AwsException("CacheSubnetGroupAlreadyExists",
                        "Cache subnet group " + name + " already exists.", 400);
            }
            CacheSubnetGroup group = buildSubnetGroup(name, description, subnetIds);
            if (tags != null && !tags.isEmpty()) {
                group.setTags(tags);
            }
            subnetGroups.put(name, group);
            LOG.infov("Created cache subnet group {0} in {1}", name, group.getVpcId());
            return group;
        }
    }

    public List<CacheSubnetGroup> describeCacheSubnetGroups(String name) {
        if (name == null || name.isBlank()) {
            return subnetGroups.scan(key -> true);
        }
        return List.of(subnetGroups.get(name)
                .orElseThrow(() -> new AwsException("CacheSubnetGroupNotFoundFault",
                        "Cache subnet group " + name + " not found.", 400)));
    }

    /** Replaces the description and, when subnets are given, the whole subnet set. */
    public CacheSubnetGroup modifyCacheSubnetGroup(String name, String description, List<String> subnetIds) {
        return modifyCacheSubnetGroup(name, description, subnetIds, null);
    }

    /** As above; a non-null {@code tags} replaces the stored tag map, an empty one clears it. */
    public CacheSubnetGroup modifyCacheSubnetGroup(String name, String description, List<String> subnetIds,
                                                   Map<String, String> tags) {
        validateSubnetGroupName(name);
        synchronized (lockFor("sng:" + name)) {
            CacheSubnetGroup existing = subnetGroups.get(name)
                    .orElseThrow(() -> new AwsException("CacheSubnetGroupNotFoundFault",
                            "Cache subnet group " + name + " not found.", 400));
            String effectiveDescription = description == null ? existing.getDescription() : description;
            CacheSubnetGroup updated;
            if (subnetIds == null || subnetIds.isEmpty()) {
                // No subnets given means none change, so the stored ones are kept as they are:
                // re-resolving them would fail a description-only change if a subnet had since
                // been deleted from EC2.
                updated = new CacheSubnetGroup(name, effectiveDescription, existing.getVpcId(),
                        existing.getSubnetAvailabilityZones());
            } else {
                updated = buildSubnetGroup(name, effectiveDescription, subnetIds);
            }
            updated.setTags(tags != null ? tags : existing.getTags());
            subnetGroups.put(name, updated);
            return updated;
        }
    }

    public void deleteCacheSubnetGroup(String name) {
        validateSubnetGroupName(name);
        synchronized (lockFor("sng:" + name)) {
            if (subnetGroups.get(name).isEmpty()) {
                throw new AwsException("CacheSubnetGroupNotFoundFault",
                        "Cache Subnet Group " + name + " does not exist.", 400);
            }
            boolean inUse = cacheClusters.scan(k -> true).stream()
                            .anyMatch(c -> name.equals(c.getCacheSubnetGroupName()))
                    || memcachedClusters.scan(k -> true).stream()
                            .anyMatch(c -> name.equals(c.getCacheSubnetGroupName()))
                    || groups.scan(k -> true).stream()
                            .anyMatch(g -> name.equals(g.getCacheSubnetGroupName()));
            if (inUse) {
                throw new AwsException("CacheSubnetGroupInUse",
                        "The requested cache subnet group is currently in use.", 400);
            }
            subnetGroups.delete(name);
        }
        LOG.infov("Deleted cache subnet group {0}", name);
    }

    private CacheSubnetGroup buildSubnetGroup(String name, String description, List<String> subnetIds) {
        if (subnetIds == null || subnetIds.isEmpty()) {
            throw new AwsException("InvalidParameterValue",
                    "The parameter SubnetIds must be provided.", 400);
        }
        // The caller's region, not the configured default: subnets exist in the region they were
        // created in, and the ARN this group is reported under is built from that same region.
        String region = regionResolver.getRegion();
        List<Subnet> resolved = ec2Service.describeSubnets(region, subnetIds, Map.of());
        if (resolved.size() != subnetIds.size()) {
            throw new AwsException("InvalidParameterValue",
                    "Some input subnets in :[" + String.join(", ", subnetIds) + "] are invalid.", 400);
        }

        String vpcId = resolved.getFirst().getVpcId();
        List<String> foreign = resolved.stream()
                .filter(subnet -> subnet.getVpcId() != null && !vpcId.equals(subnet.getVpcId()))
                .map(Subnet::getSubnetId)
                .toList();
        if (!foreign.isEmpty()) {
            throw new AwsException("InvalidSubnet", "Subnets " + resolved.getFirst().getSubnetId()
                    + " and " + foreign.getFirst() + " are not in the same VPC.", 400);
        }

        // In the order the caller gave them: describeSubnets answers in the store's scan order,
        // which would make the reported order of a group's subnets arbitrary between calls.
        Map<String, String> zoneBySubnet = new LinkedHashMap<>();
        resolved.forEach(subnet -> zoneBySubnet.put(subnet.getSubnetId(), subnet.getAvailabilityZone()));
        Map<String, String> availabilityZones = new LinkedHashMap<>();
        subnetIds.forEach(id -> availabilityZones.put(id, zoneBySubnet.get(id)));
        return new CacheSubnetGroup(name, description, vpcId, availabilityZones);
    }

    /**
     * Subnet group names take the same identifier rule as parameter group names.
     *
     * <p>The not-found faults do not match, though, and the difference is AWS's: the subnet-group
     * fault keeps its {@code Fault} suffix on the wire and is a 400, while the parameter-group one
     * drops the suffix and is a 404. Both are declared that way in the service model.
     */
    private static void validateSubnetGroupName(String name) {
        if (name == null || name.isBlank() || !CacheIdentifiers.isValid(name)) {
            throw new AwsException("InvalidParameterValue",
                    CacheIdentifiers.refusal("CacheSubnetGroupName"), 400);
        }
    }

    // ── Cache Parameter Groups ────────────────────────────────────────────────

    /** One engine version DescribeCacheEngineVersions reports, with its parameter group family. */
    public record CacheEngineVersion(String engine, String engineVersion, String family) {}

    /**
     * The engine versions floci reports, oldest first within each engine, one or more per
     * parameter group family. Representative rather than exhaustive: AWS lists more patch versions
     * for the older families.
     */
    private static final List<CacheEngineVersion> ENGINE_VERSIONS = List.of(
            new CacheEngineVersion("memcached", "1.4.14", "memcached1.4"),
            new CacheEngineVersion("memcached", "1.4.24", "memcached1.4"),
            new CacheEngineVersion("memcached", "1.4.33", "memcached1.4"),
            new CacheEngineVersion("memcached", "1.4.34", "memcached1.4"),
            new CacheEngineVersion("memcached", "1.5.10", "memcached1.5"),
            new CacheEngineVersion("memcached", "1.5.16", "memcached1.5"),
            new CacheEngineVersion("memcached", "1.6.6", "memcached1.6"),
            new CacheEngineVersion("memcached", "1.6.12", "memcached1.6"),
            new CacheEngineVersion("memcached", "1.6.17", "memcached1.6"),
            new CacheEngineVersion("memcached", "1.6.22", "memcached1.6"),
            new CacheEngineVersion("redis", "2.6.13", "redis2.6"),
            new CacheEngineVersion("redis", "2.8.19", "redis2.8"),
            new CacheEngineVersion("redis", "2.8.21", "redis2.8"),
            new CacheEngineVersion("redis", "2.8.22", "redis2.8"),
            new CacheEngineVersion("redis", "2.8.23", "redis2.8"),
            new CacheEngineVersion("redis", "2.8.24", "redis2.8"),
            new CacheEngineVersion("redis", "3.2.4", "redis3.2"),
            new CacheEngineVersion("redis", "3.2.6", "redis3.2"),
            new CacheEngineVersion("redis", "3.2.10", "redis3.2"),
            new CacheEngineVersion("redis", "4.0.10", "redis4.0"),
            new CacheEngineVersion("redis", "5.0.0", "redis5.0"),
            new CacheEngineVersion("redis", "5.0.3", "redis5.0"),
            new CacheEngineVersion("redis", "5.0.4", "redis5.0"),
            new CacheEngineVersion("redis", "5.0.5", "redis5.0"),
            new CacheEngineVersion("redis", "5.0.6", "redis5.0"),
            new CacheEngineVersion("redis", "6.0", "redis6.x"),
            new CacheEngineVersion("redis", "6.2", "redis6.x"),
            new CacheEngineVersion("redis", "7.0", "redis7"),
            new CacheEngineVersion("redis", "7.1", "redis7"),
            new CacheEngineVersion("valkey", "7.2", "valkey7"),
            new CacheEngineVersion("valkey", "8.0", "valkey8"),
            new CacheEngineVersion("valkey", "8.1", "valkey8"),
            new CacheEngineVersion("valkey", "9.0", "valkey9"));

    /** The families AWS accepts, and validates a create against: one per engine version above. */
    private static final List<String> PARAMETER_GROUP_FAMILIES = ENGINE_VERSIONS.stream()
            .map(CacheEngineVersion::family).distinct().toList();

    /** The marker and the sort order: plain string order, as AWS lists them. */
    private static final Function<CacheEngineVersion, String> ENGINE_VERSION_KEY =
            v -> v.engine() + "/" + v.engineVersion();

    /**
     * DescribeCacheEngineVersions, one page. MaxRecords is 20..100 (default 100), as on the sibling
     * describes; the marker is the sort key of the last version returned.
     */
    public PaginatedResult<CacheEngineVersion> describeCacheEngineVersions(String engine, String engineVersion,
            String family, boolean defaultOnly, Integer maxRecords, String marker) {
        if (maxRecords != null && (maxRecords < 20 || maxRecords > 100)) {
            throw new AwsException("InvalidParameterValue",
                    "Invalid value for max records. Must be between 20 and 100", 400);
        }
        List<CacheEngineVersion> matching = describeCacheEngineVersions(engine, engineVersion, family, defaultOnly);
        return Pagination.paginate(matching, ENGINE_VERSION_KEY,
                maxRecords != null ? maxRecords : 100, marker, "elasticache-engine-versions",
                token -> new AwsException("InvalidParameterValue", "Invalid value " + marker + " for Marker.", 400));
    }

    /**
     * Each filter narrows the catalogue when given; an engine the catalogue lacks is refused, not
     * answered empty. {@code defaultOnly} keeps one version per engine: the one
     * {@code defaultEngineVersion} creates groups at, else the newest in the matching pool. The
     * result is in plain string order of engine and version, as AWS lists it ({@code 2.8.24}
     * before {@code 2.8.6}), which is also the order the marker pages in.
     */
    public List<CacheEngineVersion> describeCacheEngineVersions(String engine, String engineVersion,
                                                                String family, boolean defaultOnly) {
        if (engine != null && ENGINE_VERSIONS.stream().noneMatch(v -> v.engine().equalsIgnoreCase(engine))) {
            throw new AwsException("InvalidParameterValue", "Invalid engine name: " + engine, 400);
        }
        Stream<CacheEngineVersion> candidates = ENGINE_VERSIONS.stream()
                .filter(v -> engine == null || v.engine().equalsIgnoreCase(engine))
                .filter(v -> family == null || family.isBlank() || v.family().equals(family));
        if (defaultOnly) {
            List<CacheEngineVersion> pool = candidates.toList();
            if (engineVersion != null && !engineVersion.isBlank()) {
                // a named version asks for the default of its family, so 6.2 answers for redis6.x
                Set<String> families = pool.stream().filter(v -> v.engineVersion().equals(engineVersion))
                        .map(CacheEngineVersion::family).collect(Collectors.toSet());
                pool = pool.stream().filter(v -> families.contains(v.family())).toList();
            }
            // the engine's own default when the pool holds it, else the newest in the pool
            Map<String, CacheEngineVersion> defaults = new LinkedHashMap<>();
            for (CacheEngineVersion v : pool) {
                CacheEngineVersion kept = defaults.get(v.engine());
                if (kept == null || !kept.engineVersion().equals(defaultEngineVersion(v.engine()))) {
                    defaults.put(v.engine(), v);
                }
            }
            candidates = defaults.values().stream();
        }
        return candidates
                .filter(v -> engineVersion == null || engineVersion.isBlank() || v.engineVersion().equals(engineVersion))
                .sorted(Comparator.comparing(ENGINE_VERSION_KEY))
                .toList();
    }

    /** The families AWS also publishes a cluster-mode default for. */
    private static final List<String> CLUSTER_MODE_FAMILIES = List.of(
            "redis3.2", "redis4.0", "redis5.0", "redis6.x", "redis7", "valkey7", "valkey8", "valkey9");

    /**
     * The {@code default.*} groups AWS publishes. Derived rather than stored: nothing can modify or
     * delete them, so persisting them would only add records to migrate, a writer to race, and an
     * install predating this that needs backfilling.
     */
    private static List<CacheParameterGroup> defaultParameterGroups() {
        List<CacheParameterGroup> defaults = new ArrayList<>();
        for (String family : PARAMETER_GROUP_FAMILIES) {
            defaults.add(new CacheParameterGroup("default." + family, family,
                    "Default parameter group for " + family));
            if (CLUSTER_MODE_FAMILIES.contains(family)) {
                defaults.add(new CacheParameterGroup("default." + family + ".cluster.on", family,
                        "Customized default parameter group for " + family + " with cluster mode on"));
            }
        }
        return defaults;
    }

    /**
     * AWS applies the identifier rule to deletes as well as creates, which is why a {@code default.*}
     * group cannot be deleted: the dot fails this rule before anything looks the group up.
     */
    private static void validateParameterGroupName(String name) {
        if (name == null || name.isBlank() || !CacheIdentifiers.isValid(name)) {
            throw new AwsException("InvalidParameterValue",
                    CacheIdentifiers.refusal("CacheParameterGroupName"), 400);
        }
    }

    /**
     * One monitor per group name, taken by every writer before it reads. Guarding the record itself
     * would be too late: a create has no record yet, so two of them could both pass the existence
     * check, and a modify that resolved its record before locking would write back one a concurrent
     * delete had already removed.
     */
    private Object lockFor(String parameterGroupName) {
        return parameterGroupLocks.computeIfAbsent(parameterGroupName, key -> new Object());
    }

    /** {@link #lockFor} for the parameter group by that name in the request's Region: groups are Regional. */
    private Object parameterGroupLock(String name) {
        return lockFor(parameterGroupKey(name));
    }

    /**
     * A cache parameter group's key. Parameter groups are Regional, so the key holds the request's Region and the
     * name, and the same name can be used in another Region.
     */
    private String parameterGroupKey(String name) {
        return parameterGroupKey(regionResolver.getRegion(), name);
    }

    private static String parameterGroupKey(String region, String name) {
        return region + PARAMETER_GROUP_KEY_SEPARATOR + name;
    }

    /**
     * Moves the parameter groups stored before they were keyed by Region from their bare name onto the default
     * Region's key: they recorded no Region, and every Region saw them. Every other Region where one of the account's
     * replication groups or cache clusters names one gets a copy of its own, so it still finds it there.
     */
    @PostConstruct
    void migrateLegacyParameterGroups() {
        // Built only if a group is still stored under its bare name.
        Supplier<Map<String, Set<String>>> regionsUsing = new MemoizedSupplier<>(this::parameterGroupUses);
        parameterGroups.migrateLegacyEntriesToRegions(key -> !key.contains(PARAMETER_GROUP_KEY_SEPARATOR),
                regionResolver.getDefaultRegion(),
                (accountId, group) -> regionsUsing.get().getOrDefault(accountId + "/" + group.getName(), Set.of()),
                (region, group) -> group.getName() == null ? null : parameterGroupKey(region, group.getName()),
                StorageJson::copy);
    }

    /** The Regions where each account's replication groups and cache clusters name each group, by account and name. */
    private Map<String, Set<String>> parameterGroupUses() {
        Map<String, Set<String>> uses = new HashMap<>();
        for (AccountEntry<ReplicationGroup> group : groups.scanAllAccountEntries(k -> true)) {
            recordParameterGroupUse(uses, group.accountId(), group.value().getCacheParameterGroupName(),
                    group.value().getArn());
        }
        List<AccountEntry<CacheCluster>> clusters = new ArrayList<>(cacheClusters.scanAllAccountEntries(k -> true));
        if (memcachedClusters instanceof AccountAwareStorageBackend<CacheCluster> memcached) {
            clusters.addAll(memcached.scanAllAccountEntries(k -> true));
        }
        for (AccountEntry<CacheCluster> cluster : clusters) {
            recordParameterGroupUse(uses, cluster.accountId(), cluster.value().getCacheParameterGroupName(),
                    cluster.value().getArn());
        }
        return uses;
    }

    private void recordParameterGroupUse(Map<String, Set<String>> regionsUsing, String accountId, String name,
                                         String arn) {
        if (name != null) {
            regionsUsing.computeIfAbsent(accountId + "/" + name, ignored -> new LinkedHashSet<>())
                    .add(regionResolver.regionOf(arn));
        }
    }

    public CacheParameterGroup createCacheParameterGroup(String name, String family,
                                                         String description, Map<String, String> tags) {
        validateParameterGroupName(name);
        if (family == null || !PARAMETER_GROUP_FAMILIES.contains(family)) {
            throw new AwsException("InvalidParameterValue",
                    "CacheParameterGroupFamily " + family + " is not a valid parameter group family.", 400);
        }

        synchronized (parameterGroupLock(name)) {
            if (parameterGroups.get(parameterGroupKey(name)).isPresent()) {
                throw new AwsException("CacheParameterGroupAlreadyExists",
                        "Parameter group " + name + " already exists", 400);
            }
            CacheParameterGroup group = new CacheParameterGroup(name, family, description);
            if (tags != null) {
                group.setTags(new LinkedHashMap<>(tags));
            }
            parameterGroups.put(parameterGroupKey(name), group);
            LOG.infov("Created cache parameter group {0} ({1})", name, family);
            return group;
        }
    }

    /** Every group of the request's Region, or the one named. The published defaults are listed, as AWS lists them. */
    public List<CacheParameterGroup> describeCacheParameterGroups(String name) {
        if (name == null || name.isBlank()) {
            List<CacheParameterGroup> all = new ArrayList<>(defaultParameterGroups());
            String prefix = parameterGroupKey("");
            all.addAll(parameterGroups.scan(key -> key.startsWith(prefix)));
            return all;
        }
        return List.of(requireParameterGroup(name));
    }

    private static boolean isDefaultParameterGroup(String name) {
        return defaultParameterGroups().stream().anyMatch(group -> group.getName().equals(name));
    }

    /** The group by that name in the request's Region, whether stored or one of the published defaults. */
    public Optional<CacheParameterGroup> findParameterGroup(String name) {
        return findParameterGroup(name, regionResolver.getRegion());
    }

    /** As above; in {@code region}, the Region of the create or modify naming the group. */
    private Optional<CacheParameterGroup> findParameterGroup(String name, String region) {
        return parameterGroups.get(parameterGroupKey(region, name))
                .or(() -> defaultParameterGroups().stream()
                        .filter(group -> group.getName().equals(name))
                        .findFirst());
    }

    public CacheParameterGroup requireParameterGroup(String name) {
        return requireParameterGroup(name, regionResolver.getRegion());
    }

    private CacheParameterGroup requireParameterGroup(String name, String region) {
        return findParameterGroup(name, region)
                .orElseThrow(() -> new AwsException("CacheParameterGroupNotFound",
                        "CacheParameterGroup " + name + " not found.", 404));
    }

    /**
     * Records the parameters a caller sets. floci does not carry AWS's per-family catalogue of
     * parameter names, so it cannot tell a real name from a typo and does not try: rejecting names
     * missing from a partial catalogue would refuse configurations AWS accepts.
     */
    public void modifyCacheParameterGroup(String name, Map<String, String> parameters) {
        synchronized (parameterGroupLock(name)) {
            // Read inside the lock: a record resolved before it could have been deleted since, and
            // writing it back would restore the group the delete removed.
            CacheParameterGroup group = parameterGroups.get(parameterGroupKey(name)).orElse(null);
            if (group == null) {
                // Absent from the store means one of two different things, and they do not share
                // an error: a published default was never stored, whereas anything else is gone.
                if (isDefaultParameterGroup(name)) {
                    throw new AwsException("InvalidParameterValue",
                            "The parameter group " + name + " is a default group and cannot be modified.", 400);
                }
                throw new AwsException("CacheParameterGroupNotFound",
                        "CacheParameterGroup not found: " + name, 404);
            }
            Map<String, String> updated = new LinkedHashMap<>(group.getParameters());
            updated.putAll(parameters);
            group.setParameters(updated);
            parameterGroups.put(parameterGroupKey(name), group);
        }
        LOG.debugv("Modified {0} parameter(s) on cache parameter group {1}", parameters.size(), name);
    }

    /**
     * Sets the group's description, parameters and tags to exactly the ones given, for CloudFormation: a parameter
     * the group had and {@code parameters} leaves out is back at its default. The ElastiCache API has no call that
     * changes a description.
     */
    public CacheParameterGroup replaceCacheParameterGroup(String name, String description,
                                                          Map<String, String> parameters, Map<String, String> tags) {
        synchronized (parameterGroupLock(name)) {
            CacheParameterGroup existing = parameterGroups.get(parameterGroupKey(name))
                    .orElseThrow(() -> new AwsException("CacheParameterGroupNotFound",
                            "CacheParameterGroup not found: " + name, 404));
            CacheParameterGroup updated = new CacheParameterGroup(name, existing.getFamily(), description);
            updated.setParameters(new LinkedHashMap<>(parameters));
            updated.setTags(new LinkedHashMap<>(tags));
            parameterGroups.put(parameterGroupKey(name), updated);
            return updated;
        }
    }

    public void deleteCacheParameterGroup(String name) {
        validateParameterGroupName(name);
        synchronized (parameterGroupLock(name)) {
            if (parameterGroups.get(parameterGroupKey(name)).isEmpty()) {
                // AWS emits this without the space after the type name. Deliberately not
                // corrected: matching it is the point, and each action words this differently —
                // describe says "CacheParameterGroup <name> not found." and modify says
                // "CacheParameterGroup not found: <name>".
                throw new AwsException("CacheParameterGroupNotFound",
                        "CacheParameterGroupnot found: " + name, 404);
            }
            if (isParameterGroupInUse(name)) {
                throw new AwsException("InvalidCacheParameterGroupState",
                        "One or more cache clusters are still members of this parameter group "
                                + name + ", so the group cannot be deleted.", 400);
            }
            parameterGroups.delete(parameterGroupKey(name));
        }
        LOG.infov("Deleted cache parameter group {0}", name);
    }

    /**
     * Whether a stored replication group or cache cluster of the request's Region still references the parameter
     * group by that name, or a create or modify that named it is still running and about to store it.
     */
    private boolean isParameterGroupInUse(String name) {
        return reservedParameterGroups.containsKey(parameterGroupReservationKey(name))
                || groups.scan(key -> true).stream()
                        .anyMatch(group -> name.equals(group.getCacheParameterGroupName())
                                && regionResolver.inRequestRegion(group.getArn()))
                || cacheClusters.scan(key -> true).stream()
                        .anyMatch(cluster -> name.equals(cluster.getCacheParameterGroupName())
                                && regionResolver.inRequestRegion(cluster.getArn()))
                || memcachedClusters.scan(key -> true).stream()
                        .anyMatch(cluster -> name.equals(cluster.getCacheParameterGroupName())
                                && regionResolver.inRequestRegion(cluster.getArn()));
    }

    @Override
    public List<ExplorerResource> getResources() {
        List<ExplorerResource> resources = new ArrayList<>();
        for (ReplicationGroup group : groups.scan(k -> true)) {
            if (group.getArn() == null) {
                continue;
            }
            AwsArnUtils.Arn parsed = AwsArnUtils.parse(group.getArn());
            resources.add(new ExplorerResource(
                    group.getArn(), "elasticache:cluster", "elasticache",
                    parsed.region(), parsed.accountId(),
                    group.getCreatedAt() != null ? group.getCreatedAt() : Instant.now(),
                    Map.of()));
        }
        for (CacheCluster cluster : cacheClusters.scan(k -> true)) {
            if (cluster.getArn() == null || cluster.getServerlessCacheName() != null) {
                continue;
            }
            AwsArnUtils.Arn parsed = AwsArnUtils.parse(cluster.getArn());
            resources.add(new ExplorerResource(
                    cluster.getArn(), "elasticache:cluster", "elasticache",
                    parsed.region(), parsed.accountId(),
                    cluster.getCacheClusterCreateTime() != null
                            ? cluster.getCacheClusterCreateTime() : Instant.now(),
                    Map.of()));
        }
        return resources;
    }

    @Override
    public Set<SupportedResourceType> getSupportedResourceTypes() {
        return Set.of(new SupportedResourceType("elasticache:cluster", "elasticache", true));
    }
}
