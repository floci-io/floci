package io.floci.aws.services.elasticache;

import com.fasterxml.jackson.core.type.TypeReference;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.Resettable;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.elasticache.ElastiCacheTagResourceArn.TagResourceRef;
import io.floci.aws.services.elasticache.model.AuthMode;
import io.floci.aws.services.elasticache.model.CacheCluster;
import io.floci.aws.services.elasticache.model.ServerlessCache;
import io.floci.aws.services.elasticache.model.ServerlessCache.CacheUsageLimits;
import io.floci.aws.services.elasticache.model.ServerlessCache.DataStorage;
import io.floci.aws.services.elasticache.model.ServerlessCache.EcpuPerSecond;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@ApplicationScoped
public class ElastiCacheServerlessService implements Resettable {
    private static final Logger LOG = Logger.getLogger(ElastiCacheServerlessService.class);

    private final AccountAwareStorageBackend<ServerlessCache> caches;
    private final RegionResolver resolver;
    private final ElastiCacheService runtime;
    private final ElastiCacheMemcachedService memcached;
    private final ConcurrentHashMap<String, Object> locks = new ConcurrentHashMap<>();

    @Inject
    public ElastiCacheServerlessService(StorageFactory factory, RegionResolver resolver, ElastiCacheService runtime,
                                        ElastiCacheMemcachedService memcached) {
        this.caches = factory.create("elasticache", "elasticache-serverless-caches.json",
                new TypeReference<Map<String, ServerlessCache>>() {});
        this.resolver = resolver;
        this.runtime = runtime;
        this.memcached = memcached;
    }

    public record CreateServerlessCacheRequest(String serverlessCacheName, String engine, String majorEngineVersion,
                                               String description, List<String> subnetIds, List<String> securityGroupIds,
                                               String userGroupId, String kmsKeyId, CacheUsageLimits cacheUsageLimits,
                                               Integer snapshotRetentionLimit, String dailySnapshotTime,
                                               List<String> snapshotArnsToRestore, Map<String, String> tags) {}

    public record ModifyServerlessCacheRequest(String serverlessCacheName, String description, String engine,
                                               String majorEngineVersion, List<String> securityGroupIds,
                                               String userGroupId, Boolean removeUserGroup, CacheUsageLimits cacheUsageLimits,
                                               Integer snapshotRetentionLimit, String dailySnapshotTime,
                                               boolean resetUnset) {

        /** The API form: an omitted field leaves the stored value unchanged. */
        public ModifyServerlessCacheRequest(String serverlessCacheName, String description, String engine,
                                            String majorEngineVersion, List<String> securityGroupIds,
                                            String userGroupId, Boolean removeUserGroup,
                                            CacheUsageLimits cacheUsageLimits, Integer snapshotRetentionLimit,
                                            String dailySnapshotTime) {
            this(serverlessCacheName, description, engine, majorEngineVersion, securityGroupIds, userGroupId,
                    removeUserGroup, cacheUsageLimits, snapshotRetentionLimit, dailySnapshotTime, false);
        }
    }

    public ServerlessCache createServerlessCache(CreateServerlessCacheRequest request) {
        String name = normalizedName(request.serverlessCacheName());
        String engine = normalizedEngine(request.engine());
        String major = request.majorEngineVersion() == null ? defaultMajor(engine) : request.majorEngineVersion();
        if (!defaultMajor(engine).equals(major)) {
            throw invalid("Only engine version " + defaultMajor(engine) + " is supported for " + engine + ".");
        }
        validateMetadata(request.description(), request.cacheUsageLimits(), request.snapshotRetentionLimit(),
                request.dailySnapshotTime());
        if (request.snapshotArnsToRestore() != null && !request.snapshotArnsToRestore().isEmpty()) {
            throw invalid("Snapshot restore is not supported locally.");
        }
        validateTagCount(request.tags());
        String rawGroup = request.userGroupId();
        String group = normalizedUserGroupId(rawGroup);
        String region = resolver.getRegion();
        validateGroup(group, engine, region);
        runtime.validateServerlessDependencies(request.subnetIds(), request.securityGroupIds(), request.kmsKeyId(), region);
        synchronized (lockFor(name)) {
            if (caches.get(key(name)).isPresent()) {
                throw new AwsException("ServerlessCacheAlreadyExistsFault", "Serverless cache " + name + " already exists.", 400);
            }
            boolean attached = false;
            CacheCluster backing = null;
            try {
                if (group != null) {
                    runtime.attachServerlessCache(group, key(name), engine);
                    attached = true;
                }
                String runtimeId = "serverless-" + UUID.randomUUID();
                ElastiCacheService.CreateCacheClusterRequest backingRequest = new ElastiCacheService.CreateCacheClusterRequest(
                        runtimeId, engine, null, null, 1, null, AuthMode.NO_AUTH, null, null, null,
                        0, null, null, null, null, null, null, false, region, Map.of());
                String account = resolver.getAccountId();
                backing = "memcached".equals(engine)
                        ? memcached.createServerlessBacking(backingRequest, name, account)
                        : runtime.createServerlessBacking(backingRequest, name, account, group);
                ServerlessCache cache = new ServerlessCache();
                cache.setServerlessCacheName(name);
                cache.setEngine(engine);
                cache.setMajorEngineVersion(major);
                cache.setFullEngineVersion(backing.getEngineVersion());
                cache.setDescription(request.description() == null ? "" : request.description());
                cache.setStatus("available");
                cache.setCreateTime(Instant.now());
                cache.setArn(resolver.buildArn("elasticache", region, "serverlesscache:" + name));
                cache.setEndpoint(backing.getConfigurationEndpoint());
                cache.setReaderEndpoint(backing.getConfigurationEndpoint());
                cache.setRegion(region);
                cache.setAccountId(account);
                cache.setBackingCacheClusterId(runtimeId);
                cache.setSubnetIds(request.subnetIds());
                cache.setSecurityGroupIds(request.securityGroupIds());
                cache.setUserGroupId(group);
                cache.setKmsKeyId(request.kmsKeyId());
                cache.setCacheUsageLimits(request.cacheUsageLimits());
                cache.setSnapshotRetentionLimit(request.snapshotRetentionLimit() == null ? 0 : request.snapshotRetentionLimit());
                cache.setDailySnapshotTime(request.dailySnapshotTime());
                cache.setTags(request.tags());
                caches.put(key(name), cache);
                return copy(cache);
            } catch (RuntimeException exception) {
                // Each step runs on its own so a failed backing delete never leaves the group attached.
                if (backing != null) {
                    try {
                        deleteBacking(engine, backing.getCacheClusterId());
                    } catch (RuntimeException cleanupFailure) {
                        exception.addSuppressed(cleanupFailure);
                    }
                }
                if (attached) {
                    try {
                        runtime.detachServerlessCache(group, key(name));
                    } catch (RuntimeException cleanupFailure) {
                        exception.addSuppressed(cleanupFailure);
                    }
                }
                throw exception;
            }
        }
    }

    public ServerlessCache getServerlessCache(String name) {
        String normalized = normalizedName(name);
        synchronized (lockFor(normalized)) {
            return current(requireCache(normalized));
        }
    }

    public List<ServerlessCache> describeServerlessCaches(String name) {
        if (name != null && !name.isBlank()) {
            return List.of(getServerlessCache(name));
        }
        return caches.scan(key -> key.startsWith(resolver.getRegion() + "/")).stream()
                .map(this::currentOrStored).toList();
    }

    public ServerlessCache modifyServerlessCache(ModifyServerlessCacheRequest request) {
        String name = normalizedName(request.serverlessCacheName());
        validateMetadata(request.description(), request.cacheUsageLimits(), request.snapshotRetentionLimit(),
                request.dailySnapshotTime());
        if (Boolean.TRUE.equals(request.removeUserGroup()) && request.userGroupId() != null) {
            throw new AwsException("InvalidParameterCombination", "UserGroupId and RemoveUserGroup conflict.", 400);
        }
        synchronized (lockFor(name)) {
            ServerlessCache previous = requireCache(name);
            if (request.securityGroupIds() != null) {
                runtime.validateServerlessDependencies(previous.getSubnetIds(), request.securityGroupIds(), null, previous.getRegion());
            }
            if (request.engine() != null && !previous.getEngine().equals(normalizedEngine(request.engine()))
                    || request.majorEngineVersion() != null && !previous.getMajorEngineVersion().equals(request.majorEngineVersion())) {
                throw invalid("Changing engine or engine version is not supported locally.");
            }
            ServerlessCache updated = copy(previous);
            String group = Boolean.TRUE.equals(request.removeUserGroup()) ? null
                    : request.userGroupId() == null ? previous.getUserGroupId() : normalizedUserGroupId(request.userGroupId());
            validateGroup(group, previous.getEngine(), previous.getRegion());
            boolean changedGroup = !Objects.equals(group, previous.getUserGroupId());
            if (changedGroup && group != null) {
                runtime.attachServerlessCache(group, key(name), previous.getEngine());
            }
            try {
                if (changedGroup && !"memcached".equals(previous.getEngine())) {
                    runtime.updateServerlessUserGroup(previous.getBackingCacheClusterId(), previous.getAccountId(), group);
                }
                updated.setUserGroupId(group);
                if (request.description() != null) {
                    updated.setDescription(request.description());
                }
                if (request.securityGroupIds() != null) {
                    updated.setSecurityGroupIds(request.securityGroupIds());
                }
                // CloudFormation sends the whole desired state, so an omitted field goes back to its create default.
                if (request.cacheUsageLimits() != null || request.resetUnset()) {
                    updated.setCacheUsageLimits(request.cacheUsageLimits());
                }
                if (request.snapshotRetentionLimit() != null || request.resetUnset()) {
                    updated.setSnapshotRetentionLimit(
                            request.snapshotRetentionLimit() == null ? 0 : request.snapshotRetentionLimit());
                }
                if (request.dailySnapshotTime() != null || request.resetUnset()) {
                    updated.setDailySnapshotTime(request.dailySnapshotTime());
                }
                caches.put(key(name), updated);
            } catch (RuntimeException exception) {
                if (changedGroup) {
                    try {
                        runtime.updateServerlessUserGroup(previous.getBackingCacheClusterId(), previous.getAccountId(), previous.getUserGroupId());
                        if (group != null) {
                            runtime.detachServerlessCache(group, key(name));
                        }
                    } catch (RuntimeException rollbackFailure) {
                        exception.addSuppressed(rollbackFailure);
                    }
                }
                throw exception;
            }
            if (changedGroup && previous.getUserGroupId() != null) {
                runtime.detachServerlessCache(previous.getUserGroupId(), key(name));
            }
            return current(updated);
        }
    }

    /** Drives the tags to exactly the given set, the way CloudFormation reconciles a resource on update. */
    public ServerlessCache replaceTags(String name, Map<String, String> tags) {
        validateTagCount(tags);
        String normalized = normalizedName(name);
        synchronized (lockFor(normalized)) {
            ServerlessCache updated = copy(requireCache(normalized));
            updated.setTags(tags);
            caches.put(key(normalized), updated);
            return current(updated);
        }
    }

    /**
     * The tags of the serverless cache the ARN names, in the caller's account and the ARN's Region, as
     * {@code ListTagsForResource} reads them; empty for an ARN of another account or kind, or naming no serverless
     * cache this service holds as that ARN. The cache is the one the handlers find under the name, which they read in
     * lower case, so a request spelling it in another case is checked with its tags. Read in place, never moving a
     * pre-multi-account entry into the caller's
     * account as the handlers' lookup does. A tag change stores a new map, so the copy read is of one whole set.
     */
    public Map<String, String> storedTags(String arn) {
        AwsArnUtils.Arn parsed;
        try {
            parsed = AwsArnUtils.parse(arn);
        } catch (IllegalArgumentException expected) {
            // Not an ARN: it names no serverless cache.
            return Map.of();
        }
        String resource = parsed.resource();
        if (!"elasticache".equals(parsed.service()) || !resource.startsWith("serverlesscache:")
                || !resolver.getAccountId().equals(parsed.accountId())) {
            return Map.of();
        }
        // The handlers find a cache by its name in lower case, whatever case a request spells it in.
        String name = resource.substring("serverlesscache:".length()).toLowerCase(Locale.ROOT);
        return AccountAwareStorageBackend.readInAccount(caches, parsed.accountId(), key(parsed.region(), name))
                .filter(cache -> arn.equalsIgnoreCase(cache.getArn()))
                .map(ServerlessCache::getTags)
                .orElse(Map.of());
    }

    public Map<String, String> addTagsToResource(String resourceArn, Map<String, String> tags, String region) {
        TagResourceRef ref = parseTagResourceArn(resourceArn, region);
        synchronized (lockFor(ref.id())) {
            ServerlessCache cache = requireCache(ref.id());
            requireResourceArn(cache.getArn(), ref.resourceArn(), ref.id());
            Map<String, String> updatedTags = cache.getTags();
            updatedTags.putAll(tags);
            cache.setTags(updatedTags);
            caches.put(key(ref.id()), cache);
            return cache.getTags();
        }
    }

    public Map<String, String> removeTagsFromResource(String resourceArn, List<String> tagKeys, String region) {
        TagResourceRef ref = parseTagResourceArn(resourceArn, region);
        synchronized (lockFor(ref.id())) {
            ServerlessCache cache = requireCache(ref.id());
            requireResourceArn(cache.getArn(), ref.resourceArn(), ref.id());
            Map<String, String> updatedTags = cache.getTags();
            tagKeys.forEach(updatedTags::remove);
            cache.setTags(updatedTags);
            caches.put(key(ref.id()), cache);
            return cache.getTags();
        }
    }

    private static void validateTagCount(Map<String, String> tags) {
        if (tags != null && tags.size() > 50) {
            throw new AwsException("TagQuotaPerResourceExceeded", "At most 50 tags are supported.", 400);
        }
    }

    public ServerlessCache deleteServerlessCache(String name) {
        return deleteServerlessCache(name, null);
    }

    public ServerlessCache deleteServerlessCache(String name, String finalSnapshotName) {
        if (finalSnapshotName != null) {
            throw invalid("Final snapshots are not supported locally.");
        }
        String normalized = normalizedName(name);
        synchronized (lockFor(normalized)) {
            ServerlessCache cache = requireCache(normalized);
            try {
                deleteBacking(cache.getEngine(), cache.getBackingCacheClusterId());
            } catch (AwsException e) {
                if (!"CacheClusterNotFound".equals(e.getErrorCode())) {
                    throw e;
                }
                LOG.warnv("Backing cluster {0} of serverless cache {1} is already gone, finishing the delete",
                        cache.getBackingCacheClusterId(), normalized);
            }
            if (cache.getUserGroupId() != null) {
                runtime.detachServerlessCache(cache.getUserGroupId(), key(normalized));
            }
            caches.delete(key(normalized));
            ServerlessCache deleted = copy(cache);
            deleted.setStatus("deleting");
            return deleted;
        }
    }

    private void deleteBacking(String engine, String id) {
        if ("memcached".equals(engine)) {
            memcached.deleteServerlessBacking(id);
        } else {
            runtime.deleteServerlessBacking(id);
        }
    }

    private ServerlessCache current(ServerlessCache cache) {
        ServerlessCache snapshot = copy(cache);
        CacheCluster backing = "memcached".equals(cache.getEngine())
                ? memcached.getServerlessBacking(cache.getBackingCacheClusterId(), cache.getAccountId())
                : runtime.getServerlessBacking(cache.getBackingCacheClusterId(), cache.getAccountId());
        snapshot.setEndpoint(backing.getConfigurationEndpoint());
        snapshot.setReaderEndpoint(backing.getConfigurationEndpoint());
        snapshot.setStatus(backing.getCacheClusterStatus().wireName());
        return snapshot;
    }

    private ServerlessCache currentOrStored(ServerlessCache cache) {
        try {
            return current(cache);
        } catch (AwsException e) {
            LOG.warnv("Serverless cache {0} has no backing cluster, listing its stored state: {1}",
                    cache.getServerlessCacheName(), e.getMessage());
            return copy(cache);
        }
    }

    private ServerlessCache requireCache(String name) {
        return caches.get(key(name)).orElseThrow(() -> new AwsException("ServerlessCacheNotFoundFault",
                "Serverless cache " + name + " not found.", 404));
    }

    private TagResourceRef parseTagResourceArn(String resourceArn, String region) {
        return ElastiCacheTagResourceArn.parse(resourceArn, region, resolver, "serverlesscache");
    }

    private static void requireResourceArn(String actualArn, String requestedArn, String id) {
        if (actualArn == null || !actualArn.equalsIgnoreCase(requestedArn)) {
            throw new AwsException("ServerlessCacheNotFoundFault",
                    "Serverless cache " + id + " not found.", 404);
        }
    }

    private String key(String name) {
        return key(resolver.getRegion(), name);
    }

    private static String key(String region, String name) {
        return region + "/" + name;
    }

    private Object lockFor(String name) {
        return locks.computeIfAbsent(resolver.getAccountId() + "/" + key(name), key -> new Object());
    }

    private void validateGroup(String group, String engine, String region) {
        if (group == null) {
            return;
        }
        if ("memcached".equals(engine)) {
            throw new AwsException("InvalidParameterCombination", "Memcached does not support user groups.", 400);
        }
        runtime.validateServerlessAssociation(group, engine);
    }

    private static String normalizedName(String name) {
        if (name == null || !name.matches("[a-zA-Z][a-zA-Z0-9-]{0,39}") || name.endsWith("-") || name.contains("--")) {
            throw invalid("ServerlessCacheName must contain 1 to 40 letters, digits and hyphens and begin with a letter.");
        }
        return name.toLowerCase(Locale.ROOT);
    }

    private static String normalizedUserGroupId(String userGroupId) {
        return userGroupId == null ? null : userGroupId.toLowerCase(Locale.ROOT);
    }

    private static String normalizedEngine(String engine) {
        if (engine == null || !List.of("valkey", "redis", "memcached").contains(engine.toLowerCase(Locale.ROOT))) {
            throw invalid("Engine must be valkey, redis or memcached.");
        }
        return engine.toLowerCase(Locale.ROOT);
    }

    private static String defaultMajor(String engine) {
        return switch (engine) {
            case "valkey" -> "8";
            case "redis" -> "7";
            default -> "1.6";
        };
    }

    private static void validateMetadata(String description, CacheUsageLimits limits, Integer retention, String time) {
        if (description != null && description.length() > 255) {
            throw invalid("Description cannot exceed 255 characters.");
        }
        if (retention != null && (retention < 0 || retention > 35)) {
            throw invalid("SnapshotRetentionLimit must be between 0 and 35.");
        }
        if (time != null && !time.matches("(?:[01][0-9]|2[0-3]):[0-5][0-9]")) {
            throw invalid("DailySnapshotTime must be HH:mm.");
        }
        if (limits != null) {
            DataStorage storage = limits.dataStorage();
            if (storage != null) {
                if (!"GB".equals(storage.unit())) {
                    throw invalid("DataStorage.Unit must be GB.");
                }
                validateBounds(storage.minimum(), storage.maximum());
            }
            EcpuPerSecond ecpu = limits.ecpuPerSecond();
            if (ecpu != null) {
                validateBounds(ecpu.minimum(), ecpu.maximum());
            }
        }
    }

    private static void validateBounds(Integer minimum, Integer maximum) {
        if (minimum != null && minimum < 0 || maximum != null && maximum < 1
                || minimum != null && maximum != null && minimum > maximum) {
            throw invalid("Usage limits must be nonnegative and minimum cannot exceed maximum.");
        }
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidParameterValue", message, 400);
    }

    @Override
    public void clear() {
        for (ServerlessCache cache : caches.scanAllAccounts()) {
            try {
                deleteBacking(cache.getEngine(), cache.getBackingCacheClusterId());
            } catch (RuntimeException e) {
                LOG.warnv(e, "Could not release backing cluster {0} of serverless cache {1} on reset",
                        cache.getBackingCacheClusterId(), cache.getServerlessCacheName());
            }
            if (cache.getUserGroupId() != null) {
                runtime.detachServerlessCache(cache.getUserGroupId(),
                        cache.getRegion() + "/" + cache.getServerlessCacheName());
            }
        }
        caches.clear();
    }

    private static ServerlessCache copy(ServerlessCache cache) {
        ServerlessCache copy = new ServerlessCache();
        copy.setServerlessCacheName(cache.getServerlessCacheName());
        copy.setEngine(cache.getEngine());
        copy.setMajorEngineVersion(cache.getMajorEngineVersion());
        copy.setFullEngineVersion(cache.getFullEngineVersion());
        copy.setDescription(cache.getDescription());
        copy.setStatus(cache.getStatus());
        copy.setArn(cache.getArn());
        copy.setCreateTime(cache.getCreateTime());
        copy.setEndpoint(cache.getEndpoint());
        copy.setReaderEndpoint(cache.getReaderEndpoint());
        copy.setRegion(cache.getRegion());
        copy.setAccountId(cache.getAccountId());
        copy.setBackingCacheClusterId(cache.getBackingCacheClusterId());
        copy.setUserGroupId(cache.getUserGroupId());
        copy.setKmsKeyId(cache.getKmsKeyId());
        copy.setSnapshotRetentionLimit(cache.getSnapshotRetentionLimit());
        copy.setDailySnapshotTime(cache.getDailySnapshotTime());
        copy.setCacheUsageLimits(cache.getCacheUsageLimits());
        copy.setSubnetIds(cache.getSubnetIds());
        copy.setSecurityGroupIds(cache.getSecurityGroupIds());
        copy.setTags(cache.getTags());
        return copy;
    }

}
