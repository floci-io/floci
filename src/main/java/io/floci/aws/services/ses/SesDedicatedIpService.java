package io.floci.aws.services.ses;

import com.fasterxml.jackson.core.type.TypeReference;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ses.model.DedicatedIpPool;
import io.floci.aws.services.ses.model.Tag;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * Dedicated IP pools (the {@code dedicatedIpPoolStore}), extracted from {@link SesService} as part of
 * the store-based domain split. A clean leaf reached through the {@code SesService}
 * facade, which delegates here; the facade's configuration-set delivery-options validation also
 * checks pool existence through {@link #dedicatedIpPoolExists}.
 */
@ApplicationScoped
public class SesDedicatedIpService implements SesTaggable {

    private static final Logger LOG = Logger.getLogger(SesDedicatedIpService.class);

    private static final Set<String> SCALING_MODES = Set.of("STANDARD", "MANAGED");

    private final StorageBackend<String, DedicatedIpPool> dedicatedIpPoolStore;
    // Serializes pool check-then-write mutations (create/delete/tag/scaling) so concurrent creates
    // for the same name can't both succeed and tagging or scaling can't resurrect a concurrently
    // deleted pool.
    private final Object poolMutationLock = new Object();

    @Inject
    public SesDedicatedIpService(StorageFactory storageFactory) {
        this.dedicatedIpPoolStore = storageFactory.create("ses", "ses-dedicated-ip-pools.json",
                new TypeReference<Map<String, DedicatedIpPool>>() {});
    }

    SesDedicatedIpService(StorageBackend<String, DedicatedIpPool> dedicatedIpPoolStore) {
        this.dedicatedIpPoolStore = dedicatedIpPoolStore;
    }

    public DedicatedIpPool createDedicatedIpPool(String poolName, String scalingMode, List<Tag> tags,
                                                 String region) {
        if (poolName == null || poolName.isBlank()) {
            throw new AwsException("BadRequestException", "PoolName is required.", 400);
        }
        String effectiveScaling = (scalingMode == null || scalingMode.isBlank()) ? "STANDARD" : scalingMode;
        if (!SCALING_MODES.contains(effectiveScaling)) {
            throw new AwsException("BadRequestException", "The ScalingMode parameter is invalid.", 400);
        }
        SesTags.validate(tags);
        String key = dedicatedIpPoolKey(region, poolName);
        DedicatedIpPool pool = new DedicatedIpPool(poolName, effectiveScaling);
        pool.setTags(tags);
        synchronized (poolMutationLock) {
            if (dedicatedIpPoolStore.get(key).isPresent()) {
                throw new AwsException("AlreadyExistsException",
                        "The pool <" + poolName + "> already exists.", 400);
            }
            dedicatedIpPoolStore.put(key, pool);
        }
        LOG.infov("Created SES dedicated IP pool: {0} in region {1}", poolName, region);
        return pool;
    }

    public DedicatedIpPool getDedicatedIpPool(String poolName, String region) {
        return dedicatedIpPoolStore.get(dedicatedIpPoolKey(region, poolName))
                .orElseThrow(() -> new AwsException("NotFoundException",
                        "The requested pool <" + poolName + "> does not exist.", 404));
    }

    public boolean dedicatedIpPoolExists(String poolName, String region) {
        return dedicatedIpPoolStore.get(dedicatedIpPoolKey(region, poolName)).isPresent();
    }

    public PaginatedResult<String> listDedicatedIpPools(String region, SesListPaging paging, Integer pageSize,
                                                        String nextToken) {
        return paging.page(region, listDedicatedIpPools(region), Function.identity(), pageSize, nextToken);
    }

    /** By name, the order Floci settles on where SES's own changes with the page size. */
    public List<String> listDedicatedIpPools(String region) {
        String prefix = "dedicatedIpPool::" + region + "::";
        return dedicatedIpPoolStore.scan(k -> k.startsWith(prefix)).stream()
                .map(DedicatedIpPool::getPoolName)
                .sorted()
                .toList();
    }

    public void deleteDedicatedIpPool(String poolName, String region) {
        String key = dedicatedIpPoolKey(region, poolName);
        synchronized (poolMutationLock) {
            if (dedicatedIpPoolStore.get(key).isEmpty()) {
                throw new AwsException("NotFoundException",
                        "The requested pool <" + poolName + "> does not exist.", 404);
            }
            dedicatedIpPoolStore.delete(key);
        }
        LOG.infov("Deleted SES dedicated IP pool: {0} in region {1}", poolName, region);
    }

    @Override
    public List<Tag> storedTags(String poolName, String region, String accountId) {
        return AccountAwareStorageBackend.readInAccount(dedicatedIpPoolStore, accountId,
                        dedicatedIpPoolKey(region, poolName))
                .map(DedicatedIpPool::getTags)
                .<List<Tag>>map(ArrayList::new)
                .orElse(List.of());
    }

    @Override
    public List<Tag> listTags(String poolName, String region) {
        DedicatedIpPool pool = dedicatedIpPoolStore.get(dedicatedIpPoolKey(region, poolName))
                .orElseThrow(() -> tagTargetNotFound(poolName));
        return new ArrayList<>(pool.getTags());
    }

    /**
     * Merges the incoming tags into the stored pool. The lookup and write share the mutation lock
     * so tagging can't resurrect a concurrently deleted pool or lose a concurrent tag update.
     */
    @Override
    public void tag(String poolName, String region, List<Tag> newTags) {
        String key = dedicatedIpPoolKey(region, poolName);
        synchronized (poolMutationLock) {
            DedicatedIpPool pool = dedicatedIpPoolStore.get(key)
                    .orElseThrow(() -> tagTargetNotFound(poolName));
            pool.setTags(SesTags.merge(pool.getTags(), newTags));
            dedicatedIpPoolStore.put(key, pool);
        }
        LOG.infov("Tagged SES dedicated IP pool: {0} in region {1} (+{2} tags)", poolName, region, newTags.size());
    }

    @Override
    public void untag(String poolName, String region, List<String> tagKeys) {
        String key = dedicatedIpPoolKey(region, poolName);
        synchronized (poolMutationLock) {
            DedicatedIpPool pool = dedicatedIpPoolStore.get(key)
                    .orElseThrow(() -> tagTargetNotFound(poolName));
            Set<String> toRemove = new HashSet<>(tagKeys);
            // Copy-on-write: the stored list may be immutable, and unlocked readers iterate it.
            List<Tag> remaining = new ArrayList<>(pool.getTags());
            remaining.removeIf(t -> toRemove.contains(t.key()));
            pool.setTags(remaining);
            dedicatedIpPoolStore.put(key, pool);
        }
        LOG.infov("Untagged SES dedicated IP pool: {0} in region {1} (-{2} keys)", poolName, region, tagKeys.size());
    }

    private static AwsException tagTargetNotFound(String poolName) {
        // The tag endpoints use AWS's "No DedicatedIpPool present with name" wording
        // (probe-confirmed), unlike the CRUD "The requested pool <X> does not exist."
        return new AwsException("NotFoundException",
                "No DedicatedIpPool present with name: " + poolName, 404);
    }

    // ──────────────────────── Dedicated IPs (IP-level) ────────────────────────
    //
    // SES has no API to create a dedicated IP: they are leased out-of-band
    // (STANDARD) or auto-provisioned by AWS (MANAGED). Floci does not model that,
    // so an account has no dedicated IPs: GetDedicatedIps is empty and any
    // IP-targeted operation reports the IP as not found, matching real AWS for an
    // account with no leased IPs (verified 2026-06-21).

    /** Always empty (see the section note above), but the page size and token are still checked. */
    public PaginatedResult<String> listDedicatedIps(String region, SesListPaging paging, Integer pageSize,
                                                    String nextToken) {
        return paging.page(region, List.<String>of(), Function.identity(), pageSize, nextToken);
    }

    private AwsException dedicatedIpNotFound(String ip) {
        return new AwsException("NotFoundException",
                "Could not find dedicated IP <" + ip + "> under this account.", 404);
    }

    public void getDedicatedIp(String ip, String region) {
        // Unconditional, hence void: the account holds no dedicated IPs (see the section note
        // above), so the lookup can only fail, the way real AWS answers with no leased IPs.
        throw dedicatedIpNotFound(ip);
    }

    public void putDedicatedIpInPool(String ip, String destinationPoolName, String region) {
        // AWS validates the required DestinationPoolName before it checks the IP.
        if (destinationPoolName == null || destinationPoolName.isBlank()) {
            throw new AwsException("BadRequestException", "Pool name can't be blank.", 400);
        }
        // AWS checks the IP before the destination pool.
        throw dedicatedIpNotFound(ip);
    }

    // WarmupPercentage is a required integer in 0..100 (AWS returns -1 only in responses, for
    // managed pools). AWS validates it before it looks up the IP; a non-integer value is a
    // SerializationException raised at the controller's JSON layer before reaching here.
    public void putDedicatedIpWarmupAttributes(String ip, Integer warmupPercentage, String region) {
        if (warmupPercentage == null) {
            throw new AwsException("BadRequestException", "Warmup Percentage can't be null.", 400);
        }
        if (warmupPercentage < 0 || warmupPercentage > 100) {
            throw new AwsException("BadRequestException",
                    "Warmup Percentage must be between 0 and 100.", 400);
        }
        throw dedicatedIpNotFound(ip);
    }

    public void putDedicatedIpPoolScalingAttributes(String poolName, String scalingMode, String region) {
        // AWS validates ScalingMode before it checks that the pool exists.
        if (scalingMode == null || !SCALING_MODES.contains(scalingMode)) {
            throw new AwsException("BadRequestException", "The ScalingMode parameter is invalid.", 400);
        }
        String key = dedicatedIpPoolKey(region, poolName);
        synchronized (poolMutationLock) {
            DedicatedIpPool pool = dedicatedIpPoolStore.get(key)
                    .orElseThrow(() -> new AwsException("NotFoundException",
                            "The requested pool <" + poolName + "> does not exist.", 404));
            // AWS rejects downgrading a MANAGED pool back to STANDARD.
            if ("MANAGED".equals(pool.getScalingMode()) && "STANDARD".equals(scalingMode)) {
                throw new AwsException("BadRequestException", "The ScalingMode parameter is invalid.", 400);
            }
            pool.setScalingMode(scalingMode);
            dedicatedIpPoolStore.put(key, pool);
        }
        LOG.infov("Updated ScalingMode on dedicated IP pool {0} in region {1}: {2}",
                poolName, region, scalingMode);
    }

    private static String dedicatedIpPoolKey(String region, String name) {
        return "dedicatedIpPool::" + region + "::" + name;
    }
}
