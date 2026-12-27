package io.floci.aws.services.redshift;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.AccountAwareStorageBackend.AccountEntry;

import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * The records of one store that each belong to a provisioned cluster but live outside it, such as scheduled
 * actions and usage limits. It keeps a record from outliving its cluster: {@link #removeOfCluster} deletes a
 * cluster's records as the cluster goes, {@link #store} checks the cluster again after writing, and
 * {@link #find} and {@link #live} drop a record whose cluster is gone, so a cluster created under the same
 * identifier later does not inherit its predecessor's records.
 *
 * <p>The owning service decides what "the cluster is still there" means through {@code clusterLive}, and
 * does its own locking: nothing here takes a lock, which is what lets {@link #removeOfCluster} run as a
 * cluster removal listener, under the cluster's lock.
 */
final class ClusterOwnedRecords<T> {

    private final AccountAwareStorageBackend<T> store;
    private final Function<T, String> keyOf;
    private final Function<T, String> clusterOf;
    private final Predicate<T> clusterLive;

    ClusterOwnedRecords(AccountAwareStorageBackend<T> store, Function<T, String> keyOf,
                        Function<T, String> clusterOf, Predicate<T> clusterLive) {
        this.store = store;
        this.keyOf = keyOf;
        this.clusterOf = clusterOf;
        this.clusterLive = clusterLive;
    }

    /** Deletes the records of {@code clusterIdentifier} in {@code accountId}; a cluster removal listener. */
    void removeOfCluster(String accountId, String clusterIdentifier) {
        for (AccountEntry<T> entry : store.scanAllAccountEntries(key -> true)) {
            if (entry.accountId().equals(accountId) && clusterIdentifier.equals(clusterOf.apply(entry.value()))) {
                store.deleteForAccount(accountId, entry.key());
            }
        }
    }

    /** The request's account's records whose cluster is still there; any other is deleted as it is found. */
    List<T> live() {
        return store.scan(key -> true).stream()
                .filter(record -> {
                    if (clusterLive.test(record)) {
                        return true;
                    }
                    store.delete(keyOf.apply(record));
                    return false;
                })
                .toList();
    }

    /** The record under {@code key}, when its cluster is still there; otherwise it is deleted as it is found. */
    Optional<T> find(String key) {
        Optional<T> record = store.get(key);
        if (record.isPresent() && !clusterLive.test(record.get())) {
            store.delete(key);
            return Optional.empty();
        }
        return record;
    }

    /**
     * Writes {@code record}, then checks that its cluster is still there. The cluster can be deleted between
     * the caller's own check and this write; its removal listener has already run by then, so the record is
     * removed again and {@code clusterGone} thrown, instead of the record being left behind.
     */
    void store(T record, Supplier<AwsException> clusterGone) {
        store.put(keyOf.apply(record), record);
        if (!clusterLive.test(record)) {
            store.delete(keyOf.apply(record));
            throw clusterGone.get();
        }
    }
}
