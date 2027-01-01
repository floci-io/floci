package io.floci.aws.services.redshift;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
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
 *
 * <p>Records that are kept in the Region of their cluster, such as usage limits and endpoint access, come
 * from {@link #regional}: {@link #find} and {@link #live} then answer only with those of the request's
 * Region, and a record's cluster counts as gone once that identifier names a cluster of another Region.
 */
final class ClusterOwnedRecords<T> {

    private final AccountAwareStorageBackend<T> store;
    private final Function<T, String> keyOf;
    private final Function<T, String> clusterOf;
    private final Function<AccountEntry<T>, String> ownerOfEntry;
    private final Predicate<T> clusterLive;
    private final Predicate<T> inScope;

    ClusterOwnedRecords(AccountAwareStorageBackend<T> store, Function<T, String> keyOf,
                        Function<T, String> clusterOf, Predicate<T> clusterLive) {
        this(store, keyOf, clusterOf, AccountEntry::accountId, clusterLive, record -> true);
    }

    private ClusterOwnedRecords(AccountAwareStorageBackend<T> store, Function<T, String> keyOf,
                                Function<T, String> clusterOf, Function<AccountEntry<T>, String> ownerOfEntry,
                                Predicate<T> clusterLive, Predicate<T> inScope) {
        this.store = store;
        this.keyOf = keyOf;
        this.clusterOf = clusterOf;
        this.ownerOfEntry = ownerOfEntry;
        this.clusterLive = clusterLive;
        this.inScope = inScope;
    }

    /**
     * Records that each keep, under {@code regionOf}, the Region of their cluster. A record's cluster is still
     * there while the account has a cluster of that identifier in the record's own Region: an account's cluster
     * identifiers are unique across Regions, so one in another Region means the record's cluster is gone, and
     * the record with it. {@link #find} and {@link #live} leave out the records of other Regions than the
     * request's, without deleting them.
     */
    static <T> ClusterOwnedRecords<T> regional(AccountAwareStorageBackend<T> store, Function<T, String> keyOf,
                                               Function<T, String> clusterOf, Function<T, String> regionOf,
                                               RedshiftService redshift, RegionResolver regionResolver) {
        return regional(store, keyOf, clusterOf, regionOf, AccountEntry::accountId,
                record -> regionResolver.getAccountId(), redshift, regionResolver);
    }

    /**
     * Regional records whose cluster may belong to another account than the one storing the record, identified
     * by {@code ownerOf}. Liveness checks and cluster removal both follow {@code ownerOf} while deleting from
     * the account that holds the record.
     */
    static <T> ClusterOwnedRecords<T> regional(AccountAwareStorageBackend<T> store, Function<T, String> keyOf,
                                               Function<T, String> clusterOf, Function<T, String> regionOf,
                                               Function<T, String> ownerOf, RedshiftService redshift,
                                               RegionResolver regionResolver) {
        return regional(store, keyOf, clusterOf, regionOf, entry -> ownerOf.apply(entry.value()),
                ownerOf, redshift, regionResolver);
    }

    private static <T> ClusterOwnedRecords<T> regional(AccountAwareStorageBackend<T> store, Function<T, String> keyOf,
                                                       Function<T, String> clusterOf, Function<T, String> regionOf,
                                                       Function<AccountEntry<T>, String> ownerOfEntry,
                                                       Function<T, String> ownerOfRecord, RedshiftService redshift,
                                                       RegionResolver regionResolver) {
        return new ClusterOwnedRecords<>(store, keyOf, clusterOf, ownerOfEntry,
                record -> redshift.clusterRegion(ownerOfRecord.apply(record), clusterOf.apply(record))
                        .filter(region -> region.equals(regionOf.apply(record)))
                        .isPresent(),
                record -> regionResolver.getRegion().equals(regionOf.apply(record)));
    }

    /** Deletes the records of {@code clusterIdentifier} in {@code accountId}; a cluster removal listener. */
    void removeOfCluster(String accountId, String clusterIdentifier) {
        for (AccountEntry<T> entry : store.scanAllAccountEntries(key -> true)) {
            if (accountId.equals(ownerOfEntry.apply(entry)) && clusterIdentifier.equals(clusterOf.apply(entry.value()))) {
                store.deleteForAccount(entry.accountId(), entry.key());
            }
        }
    }

    /**
     * The request's account's records whose cluster is still there, those of the request's Region when the
     * records are Regional; a record whose cluster is gone is deleted as it is found.
     */
    List<T> live() {
        return store.scan(key -> true).stream()
                .filter(record -> {
                    if (clusterLive.test(record)) {
                        return true;
                    }
                    store.delete(keyOf.apply(record));
                    return false;
                })
                .filter(inScope)
                .toList();
    }

    /**
     * The record under {@code key}, when its cluster is still there, and the record is of the request's Region
     * when the records are Regional; a record whose cluster is gone is deleted as it is found.
     */
    Optional<T> find(String key) {
        Optional<T> record = store.get(key);
        if (record.isPresent() && !clusterLive.test(record.get())) {
            store.delete(key);
            return Optional.empty();
        }
        return record.filter(inScope);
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
