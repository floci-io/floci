package io.floci.aws.core.storage;

import io.floci.aws.core.common.RegionResolver;
import io.floci.core.storage.ScopeKeyCodec;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageBatch;
import tools.jackson.core.type.TypeReference;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Region view of a factory-owned account store, for a service whose resources are Regional: each key is
 * stored under the request's Region ({@code us-east-1/key}), so a Region sees only its own. Older,
 * regionless keys belong only to the configured default region; new writes always record their region
 * explicitly. A logical key may hold any character, a slash and a leading Region included, since every key
 * this view writes starts with its own Region. Only a stored key without one is read as regionless, so a
 * regionless key is one whose first label is not a Region: one {@link RegionResolver#isKnownRegion} admits,
 * the rule {@code AccountContextFilter} serves requests by. With
 * {@code floci.partitions.allow-unknown-regions}, a key stored for a Region no partition knows therefore reads
 * as a regionless one, and a regionless key stored before this view under a name starting with a Region
 * reads as that Region's.
 */
public final class RegionScopedStorage<V> implements StorageBackend<String, V> {

    private static final ScopeKeyCodec REGIONS = AwsRegionKeys.INSTANCE;

    private final StorageBackend<String, V> delegate;
    private final RegionResolver regions;

    public RegionScopedStorage(StorageFactory factory, RegionResolver regions, String service, String file,
                               TypeReference<Map<String, V>> type) {
        this(factory.create(service, file, type), regions);
    }

    /** The Region view of {@code delegate}, a store the caller made with options of its own. */
    public RegionScopedStorage(StorageBackend<String, V> delegate, RegionResolver regions) {
        this.delegate = delegate;
        this.regions = regions;
    }

    @Override
    public void put(String key, V value) {
        delegate.put(prefix() + key, value);
        if (regionlessHere(key) && delegate.get(key).isPresent()) {
            delegate.delete(key);
        }
    }

    @Override
    public Optional<V> get(String key) {
        return delegate.get(prefix() + key)
                .or(() -> regionlessHere(key) ? delegate.get(key) : Optional.empty());
    }

    /**
     * The value {@code region}'s view holds under {@code key} in {@code accountId}, whatever the request's account and
     * Region, read in place as {@link AccountAwareStorageBackend#readInAccount} reads it: for a lookup that must leave
     * the store as it is, as IAM's reads of the tags of the resource an ARN names must. A regionless key is read for
     * the default Region only, as {@link #get} reads it there.
     */
    public Optional<V> readInAccount(String accountId, String region, String key) {
        return AccountAwareStorageBackend.readInAccount(delegate, accountId, prefix(region) + key)
                .or(() -> regionlessIn(region, key)
                        ? AccountAwareStorageBackend.readInAccount(delegate, accountId, key) : Optional.empty());
    }

    /**
     * Deletes the key in the request's Region. In the default Region it also deletes the key's regionless copy and,
     * over an {@link AccountAwareStorageBackend}, the default account's entry stored before accounts under its raw
     * key (found by reading in place), which would otherwise be found and migrated back by the next {@link #get}.
     */
    @Override
    public void delete(String key) {
        if (regionlessHere(key)) {
            delegate.delete(key);
            if (delegate instanceof AccountAwareStorageBackend<V> accounts && storedBeforeAccounts(key)) {
                accounts.deleteRaw(key);
            }
        }
        delegate.delete(prefix() + key);
    }

    /**
     * Applies the batch in the request's Region as one delegate batch, each key prefixed with the Region as
     * {@link #put} and {@link #delete} store it. In the default Region they also drop a key's regionless copy,
     * and so does this: a deleted key's always, a put key's when one is stored. A batch that drops one is a
     * delegate batch of puts and deletes together, which a WAL delegate rejects. Over an
     * {@link AccountAwareStorageBackend}, a regionless copy can also be an entry of the default account stored before
     * accounts, under its raw key: it is found by reading in place and deleted under that raw key in the same
     * delegate batch, so it cannot come back after the key is deleted, and a batch the delegate refuses moves nothing.
     */
    @Override
    public void apply(StorageBatch<String, V> batch) {
        String prefix = prefix();
        Map<String, V> puts = new LinkedHashMap<>();
        Set<String> deletes = new LinkedHashSet<>();
        Set<String> legacy = new LinkedHashSet<>();
        for (String key : batch.deletes()) {
            deletes.add(prefix + key);
            if (regionlessHere(key)) {
                deletes.add(key);
                collectLegacy(key, legacy);
            }
        }
        batch.puts().forEach((key, value) -> {
            puts.put(prefix + key, value);
            if (regionlessHere(key)) {
                if (storedInAccount(key)) {
                    deletes.add(key);
                }
                collectLegacy(key, legacy);
            }
        });
        StorageBatch<String, V> regional = StorageBatch.of(puts, deletes);
        if (!legacy.isEmpty() && delegate instanceof AccountAwareStorageBackend<V> accounts) {
            accounts.applyRemovingLegacy(regional, legacy);
        } else {
            delegate.apply(regional);
        }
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

    /** A value of {@link #scanEveryRegion}: the Region whose view holds it, and its key there. */
    public record RegionEntry<V>(String region, String key, V value) {}

    /**
     * The request's account's values of every Region, each with the Region whose view holds it, a regionless key's
     * being the default Region's: for a worker that acts on every Region's resources, each in its own Region.
     */
    public List<RegionEntry<V>> scanEveryRegion() {
        List<RegionEntry<V>> entries = new ArrayList<>();
        for (String stored : delegate.keys()) {
            boolean prefixed = regionPrefixed(stored);
            String region = prefixed ? stored.substring(0, stored.indexOf('/')) : regions.getDefaultRegion();
            String key = prefixed ? stored.substring(region.length() + 1) : stored;
            delegate.get(stored).ifPresent(value -> entries.add(new RegionEntry<>(region, key, value)));
        }
        return entries;
    }

    @Override
    public Set<String> keys() {
        String prefix = prefix();
        boolean includeLegacy = defaultRegion();
        Set<String> keys = new HashSet<>();
        for (String stored : delegate.keys()) {
            String key = logicalKeyOf(stored, prefix, includeLegacy);
            if (key != null) {
                keys.add(key);
            }
        }
        return keys;
    }

    /**
     * Deletes, in one commit, the request's Region's values that {@code valueFilter} accepts, among the
     * logical keys {@code keyFilter} accepts. In the default Region the regionless keys go too, an account
     * store's unprefixed ones included, as {@link StorageOperations#deleteMatchingAtomically} deletes them
     * from the account store itself.
     */
    void deleteMatchingAtomically(Predicate<String> keyFilter, Predicate<V> valueFilter) {
        String prefix = prefix();
        boolean includeLegacy = defaultRegion();
        StorageOperations.deleteMatchingAtomically(delegate, stored -> {
            String key = logicalKeyOf(stored, prefix, includeLegacy);
            return key != null && keyFilter.test(key);
        }, valueFilter);
    }

    /**
     * The logical key {@code stored} holds in the Region whose keys start with {@code prefix}, or null when
     * it is another Region's. A regionless key is the default Region's, so it counts with {@code includeLegacy}.
     */
    private static String logicalKeyOf(String stored, String prefix, boolean includeLegacy) {
        if (stored.startsWith(prefix)) {
            return stored.substring(prefix.length());
        }
        return includeLegacy && !regionPrefixed(stored) ? stored : null;
    }

    @Override
    public void clear() {
        keys().forEach(this::delete);
    }

    @Override
    public void flush() {
        delegate.flush();
    }

    @Override
    public void load() {
        delegate.load();
    }

    private String prefix() {
        return prefix(regions.getRegion());
    }

    private static String prefix(String region) {
        return REGIONS.prefix(region);
    }

    private boolean defaultRegion() {
        return regions.getRegion().equals(regions.getDefaultRegion());
    }

    /** Whether {@code key} is stored regionless under the request's account, read in place (see {@link #apply}). */
    private boolean storedInAccount(String key) {
        if (delegate instanceof AccountAwareStorageBackend<V> accounts) {
            return accounts.getForAccount(accounts.accountId(), key).isPresent();
        }
        return delegate.get(key).isPresent();
    }

    /** Adds {@code key} when it is a pre-account entry of the request's (default) account, read in place. */
    private void collectLegacy(String key, Set<String> legacy) {
        if (storedBeforeAccounts(key)) {
            legacy.add(key);
        }
    }

    /**
     * Whether {@code key} is stored before accounts for the request's account: over an
     * {@link AccountAwareStorageBackend}, an entry of the default account under its raw key, read in place. The one
     * check {@link #delete} and {@link #apply} both use, so the two paths cannot drift apart.
     */
    private boolean storedBeforeAccounts(String key) {
        return delegate instanceof AccountAwareStorageBackend<V> accounts
                && accounts.getLegacyForAccount(accounts.accountId(), key).isPresent();
    }

    private boolean regionlessHere(String key) {
        return regionlessIn(regions.getRegion(), key);
    }

    /**
     * Whether {@code key} may also be stored regionless, as it was before this view, and is read that way in
     * {@code region}: only in the default Region, and only when it doesn't start with a Region, as a stored key of this
     * view does.
     */
    private boolean regionlessIn(String region, String key) {
        return key != null && region.equals(regions.getDefaultRegion()) && !regionPrefixed(key);
    }

    /** Whether {@code key} starts with a Region and a slash, as every key this view stores does. */
    private static boolean regionPrefixed(String key) {
        return REGIONS.scopeOf(key).isPresent();
    }
}
