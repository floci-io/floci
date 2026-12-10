package io.floci.aws.services.elasticache;

import io.floci.aws.core.common.AwsException;
import jakarta.enterprise.context.ApplicationScoped;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * Ids claimed by in-flight creates: replication groups, standalone cache clusters and Memcached
 * clusters alike. One set, because the three share a namespace in floci whatever AWS does with
 * them, and because none of the create paths persists its record until after container startup.
 * Without a claim held across that window two creates of the same id both read three empty stores
 * and both go on to write, leaving one id in two stores: the redis paths would remove each other's
 * container and orphan a proxy listener, and a describe would report the id twice.
 *
 * <p>A separate bean rather than a field on one service, so both {@link ElastiCacheService} and
 * {@link ElastiCacheMemcachedService} claim against the same instance.
 */
@ApplicationScoped
public class ElastiCacheProvisioningIds {

    private final Set<String> claimed = new HashSet<>();
    private final List<CompletableFuture<Void>> restores = new ArrayList<>();
    private boolean resetting;

    /**
     * Claims the id for the calling create. Returns false when another in-flight create already
     * holds it, in which case the caller must not release it.
     */
    public synchronized boolean claim(String id) {
        requireProvisioningAllowed();
        return claimed.add(id);
    }

    /** Releases a claim this caller took. Safe to call on any exit path. */
    public synchronized void release(String id) {
        claimed.remove(id);
    }

    synchronized CompletableFuture<Void> restore(Supplier<CompletableFuture<Void>> start) {
        requireProvisioningAllowed();
        CompletableFuture<Void> restore = start.get();
        restores.add(restore);
        return restore;
    }

    /** Reserves a reset only when no runtime can still be published by a create or a restore. */
    synchronized void checkReset() {
        restores.removeIf(CompletableFuture::isDone);
        if (!claimed.isEmpty() || !restores.isEmpty()) {
            throw new AwsException("ServiceUnavailable",
                    "ElastiCache provisioning is still in progress. Retry the reset.", 503);
        }
        resetting = true;
    }

    synchronized void resume() {
        resetting = false;
    }

    private void requireProvisioningAllowed() {
        if (resetting) {
            throw new AwsException("ServiceUnavailable", "ElastiCache state reset is in progress.", 503);
        }
    }
}
