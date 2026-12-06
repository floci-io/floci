package io.floci.aws.core.storage;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Generic storage abstraction for AWS emulator services.
 *
 * @param <K> the key type
 * @param <V> the value type
 */
public interface StorageBackend<K, V> {

    void put(K key, V value);

    /**
     * Store several entries as one logical write. Backends that can persist a batch more
     * efficiently should override this method; the default preserves compatibility for
     * lightweight and service-specific implementations.
     */
    default void putAll(Map<K, V> entries) {
        entries.forEach(this::put);
    }

    /**
     * Publish replacement values as one batch, including in snapshots and WAL replay.
     * Callers must not mutate values already stored here. Persistent and WAL backends
     * report write failures before publishing; hybrid retains its asynchronous durability.
     * Unsupported backends reject the operation without changing any entries.
     * Same as {@code apply(StorageBatch.puts(entries))}.
     */
    default void putAllAtomically(Map<K, V> entries) {
        apply(StorageBatch.puts(entries));
    }

    Optional<V> get(K key);

    void delete(K key);

    /**
     * Revoke a credential immediately, even if the backend cannot persist the deletion.
     * Backends with write-through durability may override this to remove the in-memory value
     * and log a failed write without interrupting credential retirement.
     */
    default void deleteForRevocation(K key) {
        delete(key);
    }

    /**
     * Remove keys as one storage commit, with the same durability guarantees as atomic puts.
     * Same as {@code apply(StorageBatch.deletes(keys))}.
     */
    default void deleteAllAtomically(Set<K> keys) {
        apply(StorageBatch.deletes(keys));
    }

    /**
     * Applies the batch as one change: readers of this backend see all of it or none of it, and where
     * the backend's on-disk format has a batch record, a reload sees all of it or none of it too.
     * Deletes run before puts. An empty batch changes no entries. The default throws
     * {@link UnsupportedOperationException} without changing any entries; every core backend but
     * {@link PartitionedFileStorage} overrides it.
     */
    default void apply(StorageBatch<K, V> batch) {
        throw new UnsupportedOperationException(batch.puts().isEmpty() && !batch.deletes().isEmpty()
                ? "Atomic deletions are not supported by this backend"
                : "Atomic batches are not supported by this backend");
    }

    /**
     * Return a new mutable list of values whose keys pass the filter. Callers may sort,
     * filter, or otherwise mutate the returned list without affecting the underlying store.
     */
    List<V> scan(Predicate<K> keyFilter);

    /** Return all keys in this store. */
    Set<K> keys();

    /** Whether the store holds no entries. */
    default boolean isEmpty() {
        return keys().isEmpty();
    }

    /** Persist data to disk if applicable. */
    void flush();

    /** Load data from disk on startup. */
    void load();

    /** Clear all data. */
    void clear();
}
