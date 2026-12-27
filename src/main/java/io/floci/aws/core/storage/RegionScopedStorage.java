package io.floci.aws.core.storage;

import io.floci.aws.core.common.RegionResolver;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageBatch;
import tools.jackson.core.type.TypeReference;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

/**
 * A Region view of an explicitly versioned, factory-owned account store. Scope framing works for published and
 * custom labels alike. The factory imports legacy data before handing out the store; live reads never fall back to
 * the retained legacy files, so deleting a migrated record cannot resurrect it.
 */
public final class RegionScopedStorage<V> implements StorageBackend<String, V> {

    private static final VersionedRegionKeys REGIONS = VersionedRegionKeys.INSTANCE;
    private final StorageBackend<String, V> delegate;
    private final RegionResolver regions;

    public RegionScopedStorage(StorageFactory factory, RegionResolver regions, String service, String file,
                               TypeReference<Map<String, V>> type) {
        this(factory, regions, service, file, type, WriteProfile.DEFAULT);
    }

    public RegionScopedStorage(StorageFactory factory, RegionResolver regions, String service, String file,
                               TypeReference<Map<String, V>> type, WriteProfile profile) {
        this(factory.createRegional(service, file, type, profile, regions.getDefaultRegion()), regions);
    }

    private RegionScopedStorage(StorageBackend<String, V> delegate, RegionResolver regions) {
        this.delegate = delegate;
        this.regions = regions;
    }

    /** An explicit v2 view for a caller that already owns a versioned backend; it performs no format guessing. */
    static <V> RegionScopedStorage<V> versioned(StorageBackend<String, V> delegate, RegionResolver regions) {
        return new RegionScopedStorage<>(delegate, regions);
    }

    @Override
    public void put(String key, V value) {
        delegate.put(prefix() + key, value);
    }

    @Override
    public Optional<V> get(String key) {
        return delegate.get(prefix() + key);
    }

    /** Reads the named account and Region in place, including from a request in another account or Region. */
    public Optional<V> readInAccount(String accountId, String region, String key) {
        return AccountAwareStorageBackend.readInAccount(delegate, accountId, REGIONS.prefix(region) + key);
    }

    @Override
    public void delete(String key) {
        delegate.delete(prefix() + key);
    }

    @Override
    public void deleteDurably(String key) {
        delegate.deleteDurably(prefix() + key);
    }

    @Override
    public void apply(StorageBatch<String, V> batch) {
        String prefix = prefix();
        Map<String, V> puts = new LinkedHashMap<>();
        Set<String> deletes = new LinkedHashSet<>();
        batch.puts().forEach((key, value) -> puts.put(prefix + key, value));
        batch.deletes().forEach(key -> deletes.add(prefix + key));
        delegate.apply(StorageBatch.of(puts, deletes));
    }

    @Override
    public List<V> scan(Predicate<String> keyFilter) {
        List<V> values = new ArrayList<>();
        for (String key : keys()) {
            if (keyFilter.test(key)) {
                get(key).ifPresent(values::add);
            }
        }
        return values;
    }

    public record RegionEntry<V>(String region, String key, V value) { }

    /** Every Region of the request's account, with explicit scope provenance for workers. */
    public List<RegionEntry<V>> scanEveryRegion() {
        List<RegionEntry<V>> entries = new ArrayList<>();
        for (String stored : delegate.keys()) {
            String region = REGIONS.requireScope(stored);
            String key = stored.substring(REGIONS.prefix(region).length());
            delegate.get(stored).ifPresent(value -> entries.add(new RegionEntry<>(region, key, value)));
        }
        return entries;
    }

    @Override
    public Set<String> keys() {
        String prefix = prefix();
        Set<String> keys = new LinkedHashSet<>();
        for (String stored : delegate.keys()) {
            REGIONS.requireScope(stored);
            if (stored.startsWith(prefix)) {
                keys.add(stored.substring(prefix.length()));
            }
        }
        return keys;
    }

    void deleteMatchingAtomically(Predicate<String> keyFilter, Predicate<V> valueFilter) {
        String prefix = prefix();
        StorageOperations.deleteMatchingAtomically(delegate, stored -> {
            REGIONS.requireScope(stored);
            return stored.startsWith(prefix) && keyFilter.test(stored.substring(prefix.length()));
        }, valueFilter);
    }

    @Override
    public void clear() {
        apply(StorageBatch.deletes(keys()));
    }

    @Override
    public void flush() {
        delegate.flush();
    }

    @Override
    public void checkpoint() {
        delegate.checkpoint();
    }

    @Override
    public void load() {
        delegate.load();
    }

    private String prefix() {
        return REGIONS.prefix(regions.getRegion());
    }
}
