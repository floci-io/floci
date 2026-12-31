package io.floci.aws.core.storage;

import io.floci.aws.core.common.MemoizedSupplier;
import io.floci.aws.core.common.RequestContext;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.ScopeSupplier;
import io.floci.core.storage.ScopedStorageBackend;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageBatch;
import jakarta.enterprise.context.ContextNotActiveException;
import jakarta.enterprise.inject.Instance;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

/**
 * floci-core's {@link ScopedStorageBackend} with AWS's account keys ({@link AwsAccountKeys}): every storage key is
 * prefixed with the current account ID, providing per-account resource isolation.
 *
 * <p>On the synchronous request path the account ID is read from {@link RequestContext},
 * which is populated by {@code AccountContextFilter} before any handler runs.
 * Outside a request (async workers, startup) the {@code defaultAccountId} is used.
 *
 * <p>Async workers that must access a specific account's data should use the explicit
 * {@code *ForAccount} overloads, passing the account ID stored on the resource model.
 *
 * <p>Backward compatibility: on a {@link #get} miss for the prefixed key, the un-prefixed
 * key is tried and the entry is migrated on read. This covers existing persistent/WAL data
 * created before multi-account support was added. A key already carrying an account prefix
 * is only read inside the caller's explicit namespace, never as a raw legacy key.
 *
 * <p>What only AWS needs sits here, on core's {@link #delegate()} and {@link #scopeWritten}: the legacy-key
 * lookups and migrations (each {@code synchronized}, so they share the monitor core's migrate-on-read holds), the
 * index of the accounts that own keys, and the map-entry writes of partitioned stores.
 */
public class AccountAwareStorageBackend<V> extends ScopedStorageBackend<V> {

    private static final Logger LOG = Logger.getLogger(AccountAwareStorageBackend.class);

    /** A stored value together with its owning AWS account and account-relative key. */
    public record AccountEntry<T>(String accountId, String key, T value) {}

    private final String defaultAccountId;

    // Accounts that own keys here, so a cross-account lookup does one get per account instead of a scan.
    // Tracking starts on the first cross-account lookup, so other stores pay one volatile read per write.
    // Accounts are never removed. A stale one only costs a missed get.
    private final Set<String> ownerAccounts = ConcurrentHashMap.newKeySet();
    private volatile boolean trackingOwners;
    private volatile boolean ownersComplete;

    public AccountAwareStorageBackend(StorageBackend<String, V> delegate,
                                      Instance<RequestContext> requestContextInstance,
                                      String defaultAccountId) {
        super(delegate, AwsAccountKeys.INSTANCE, requestAccount(requestContextInstance, defaultAccountId),
                defaultAccountId);
        this.defaultAccountId = defaultAccountId;
    }

    /**
     * The account of the calling credential, from {@link RequestContext}, or {@code defaultAccountId} outside a
     * request or without a request context.
     */
    private static ScopeSupplier requestAccount(Instance<RequestContext> requestContextInstance,
                                                String defaultAccountId) {
        if (requestContextInstance == null) {
            return ScopeSupplier.fixed(defaultAccountId);
        }
        MemoizedSupplier<RequestContext> requestContext = new MemoizedSupplier<>(() -> requestContextInstance.get());
        return ScopeSupplier.orElse(() -> {
            try {
                return requestContext.get().getAccountId();
            } catch (ContextNotActiveException ignored) {
                // outside request scope — fall through to default
                return null;
            }
        }, defaultAccountId);
    }

    /**
     * In-memory account-aware store with no request context (uses {@code defaultAccountId}).
     * Useful for unit tests and for callers that need an explicit {@link AccountAwareStorageBackend}.
     */
    public static <V> AccountAwareStorageBackend<V> inMemory(String defaultAccountId) {
        return new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, defaultAccountId);
    }

    /**
     * Reads {@code key} in {@code accountId}, for a caller outside any request (an async worker)
     * that knows the account owning the resource. A store that is not account-aware, or a null
     * {@code accountId}, falls back to {@link StorageBackend#get}.
     */
    public static <V> Optional<V> getInAccount(StorageBackend<String, V> store, String accountId, String key) {
        if (accountId != null && store instanceof AccountAwareStorageBackend<V> aware) {
            return aware.getForAccount(accountId, key);
        }
        return store.get(key);
    }

    /**
     * As {@link #getInAccount}, also finding a pre-multi-account entry of the default account, read in place
     * ({@link #getLegacyForAccount}), for a lookup that must leave the store as it is, as IAM's reads of a
     * resource's tags must.
     */
    public static <V> Optional<V> readInAccount(StorageBackend<String, V> store, String accountId, String key) {
        if (accountId != null && store instanceof AccountAwareStorageBackend<V> aware) {
            return aware.getForAccount(accountId, key).or(() -> aware.getLegacyForAccount(accountId, key));
        }
        return store.get(key);
    }

    /**
     * As {@link #readInAccount}, for a service that keeps {@code unstored} in place of a store when it runs without
     * storage: the value {@code unstored} holds under {@code key} when {@code store} is null.
     */
    public static <V> Optional<V> readInAccount(StorageBackend<String, V> store, Map<String, V> unstored,
                                                String accountId, String key) {
        return store == null ? Optional.ofNullable(unstored.get(key)) : readInAccount(store, accountId, key);
    }

    /**
     * The values in {@code accountId} whose key {@code keyFilter} accepts; the scanning counterpart of
     * {@link #getInAccount}, with the same fallback to {@link StorageBackend#scan}.
     */
    public static <V> List<V> scanInAccount(StorageBackend<String, V> store, String accountId,
                                            Predicate<String> keyFilter) {
        if (accountId != null && store instanceof AccountAwareStorageBackend<V> aware) {
            return aware.scanForAccount(accountId, keyFilter);
        }
        return store.scan(keyFilter);
    }

    /**
     * As {@link #scanInAccount}, also finding the default account's pre-multi-account entries, each read in place
     * ({@link #readInAccount}); the scanning counterpart of {@link #readInAccount}, for a scan that must leave the
     * store as it is, as IAM's reads of the resource a request names must.
     */
    public static <V> List<V> readAllInAccount(StorageBackend<String, V> store, String accountId,
                                               Predicate<String> keyFilter) {
        if (accountId != null && store instanceof AccountAwareStorageBackend<V> aware) {
            return aware.keysIncludingLegacyForAccount(accountId, keyFilter).stream()
                    .map(key -> readInAccount(store, accountId, key))
                    .flatMap(Optional::stream)
                    .toList();
        }
        return store.scan(keyFilter);
    }

    /**
     * Every account's entries whose key {@code keyFilter} accepts, for a caller outside any request (a background
     * worker, a cross-account index). A store that is not account-aware holds a single account's entries, which are
     * reported as {@code defaultAccountId}'s.
     */
    public static <V> List<AccountEntry<V>> entriesInEveryAccount(StorageBackend<String, V> store,
                                                                 String defaultAccountId, Predicate<String> keyFilter) {
        if (store instanceof AccountAwareStorageBackend<V> aware) {
            return aware.scanAllAccountEntries(keyFilter);
        }
        List<AccountEntry<V>> entries = new ArrayList<>();
        for (String key : store.keys()) {
            if (keyFilter.test(key)) {
                store.get(key).ifPresent(value -> entries.add(new AccountEntry<>(defaultAccountId, key, value)));
            }
        }
        return entries;
    }

    /** As {@link #entriesInEveryAccount}, the values only, for a caller that does not need their accounts. */
    public static <V> List<V> valuesInEveryAccount(StorageBackend<String, V> store, Predicate<String> keyFilter) {
        if (store instanceof AccountAwareStorageBackend<V> aware) {
            return aware.scanAllAccountEntries(keyFilter).stream().map(AccountEntry::value).toList();
        }
        return store.scan(keyFilter);
    }

    /** Writes {@code value} in {@code accountId}; the counterpart of {@link #getInAccount}. */
    public static <V> void putInAccount(StorageBackend<String, V> store, String accountId, String key, V value) {
        if (accountId != null && store instanceof AccountAwareStorageBackend<V> aware) {
            aware.putForAccount(accountId, key, value);
        } else {
            store.put(key, value);
        }
    }

    /** Deletes {@code key} in {@code accountId}; the counterpart of {@link #getInAccount}. */
    public static <V> void deleteInAccount(StorageBackend<String, V> store, String accountId, String key) {
        if (accountId != null && store instanceof AccountAwareStorageBackend<V> aware) {
            aware.deleteForAccount(accountId, key);
        } else {
            store.delete(key);
        }
    }

    @Override
    public void putAll(Map<String, V> entries) {
        putAllForAccount(currentScope(), entries);
    }

    /**
     * Applies the batch in the request's account, as {@link #apply} does, and in the same delegate batch deletes
     * {@code legacyKeys} as they are stored: entries of the default account kept under their raw key from before
     * accounts ({@link #getLegacyForAccount}). For a view that replaces a key and must drop its pre-account copy too,
     * without moving that copy into the account first, so a batch the delegate refuses changes nothing.
     */
    public void applyRemovingLegacy(StorageBatch<String, V> batch, Set<String> legacyKeys) {
        if (legacyKeys.isEmpty()) {
            apply(batch);
            return;
        }
        applyRemovingLegacy(currentScope(), batch, legacyKeys);
    }

    /**
     * As {@link #applyRemovingLegacy(StorageBatch, Set)}, in {@code accountId} rather than the request's account: for
     * a record a caller writes back into the account storing it, another's when a resource is shared.
     */
    public void applyRemovingLegacy(String accountId, StorageBatch<String, V> batch, Set<String> legacyKeys) {
        String prefix = codec().prefix(accountId);
        Map<String, V> prefixedPuts = new LinkedHashMap<>();
        batch.puts().forEach((key, value) -> prefixedPuts.put(prefix + key, value));
        Set<String> prefixedDeletes = new LinkedHashSet<>();
        batch.deletes().forEach(key -> prefixedDeletes.add(prefix + key));
        prefixedDeletes.addAll(legacyKeys);
        delegate().apply(StorageBatch.of(prefixedPuts, prefixedDeletes));
        if (!prefixedPuts.isEmpty()) {
            scopeWritten(accountId);
        }
    }

    /**
     * Every account's entries whose key {@code keyFilter} accepts, each once, with the account storing it, read as that
     * account reads it: its account-scoped entry over an unmigrated copy under the key from before accounts, which the
     * scan lists too.
     */
    public static <V> List<AccountEntry<V>> entriesOnceInEveryAccount(
            StorageBackend<String, V> store, String defaultAccountId, Predicate<String> keyFilter) {
        return onceEach(store, entriesInEveryAccount(store, defaultAccountId, keyFilter));
    }

    /**
     * The first entry under {@code key}, in any account, that {@code accept}s, read as its account reads it: the
     * account-scoped entry over an unmigrated copy under the key from before accounts, which the scan lists too.
     */
    public static <V> Optional<AccountEntry<V>> entryInAnyAccount(
            StorageBackend<String, V> store, String defaultAccountId, String key, Predicate<V> accept) {
        // One get per account storing entries, where the store keeps that index, rather than a scan of every key.
        List<AccountEntry<V>> listed = store instanceof AccountAwareStorageBackend<V> aware
                ? aware.findAllAccountEntries(key)
                : entriesInEveryAccount(store, defaultAccountId, key::equals);
        return onceEach(store, listed).stream()
                .filter(entry -> accept.test(entry.value()))
                .findFirst();
    }

    /**
     * Each (account, key) of {@code listed} once, read as that account reads it: its scoped entry over a legacy copy.
     */
    private static <V> List<AccountEntry<V>> onceEach(StorageBackend<String, V> store, List<AccountEntry<V>> listed) {
        Set<String> seen = new HashSet<>();
        List<AccountEntry<V>> entries = new ArrayList<>();
        for (AccountEntry<V> entry : listed) {
            if (seen.add(entry.accountId() + "/" + entry.key())) {
                readInAccount(store, entry.accountId(), entry.key())
                        .ifPresent(value -> entries.add(new AccountEntry<>(entry.accountId(), entry.key(), value)));
            }
        }
        return entries;
    }

    /**
     * Writes a record into {@code accountId}, which stores it, dropping its copy under the key from before accounts in
     * the same batch, so the copy never shows alone.
     */
    public static <V> void putInRecordAccount(StorageBackend<String, V> store, String accountId, String key, V value) {
        if (hasLegacyCopy(store, accountId, key)) {
            ((AccountAwareStorageBackend<V>) store).applyRemovingLegacy(accountId,
                    StorageBatch.of(Map.of(key, value), Set.of()), Set.of(key));
        } else {
            putInAccount(store, accountId, key, value);
        }
    }

    /**
     * Deletes a record from {@code accountId}, which stores it, with its copy under the key from before accounts in
     * the same batch: a batch the store refuses leaves both.
     */
    public static <V> void deleteInRecordAccount(StorageBackend<String, V> store, String accountId, String key) {
        if (hasLegacyCopy(store, accountId, key)) {
            ((AccountAwareStorageBackend<V>) store).applyRemovingLegacy(accountId,
                    StorageBatch.of(Map.of(), Set.of(key)), Set.of(key));
        } else {
            deleteInAccount(store, accountId, key);
        }
    }

    private static <V> boolean hasLegacyCopy(StorageBackend<String, V> store, String accountId, String key) {
        return accountId != null && store instanceof AccountAwareStorageBackend<V> aware
                && aware.getLegacyForAccount(accountId, key).isPresent();
    }

    public void putAllAtomicallyForAccount(String accountId, Map<String, V> entries) {
        applyIn(accountId, StorageBatch.puts(entries));
    }

    @Override
    public void load() {
        super.load();
        if (trackingOwners) {
            addOwnersFromKeys();
        }
    }

    // --- Explicit-account methods for async workers ---

    /** Scans all values across every account, without any account prefix filtering. */
    public List<V> scanAllAccounts() {
        return delegate().scan(k -> true);
    }

    /** Whether no account holds a value. */
    public boolean isEmptyInAllAccounts() {
        return delegate().isEmpty();
    }

    /** Removes matching values using their actual stored keys, including unprefixed legacy keys. */
    public int deleteAllAccountsMatching(Predicate<V> valueFilter) {
        int removed = 0;
        for (String rawKey : new ArrayList<>(delegate().keys())) {
            if (delegate().get(rawKey).filter(valueFilter).isEmpty()) {
                continue;
            }
            delegate().delete(rawKey);
            removed++;
        }
        return removed;
    }

    /**
     * Returns every stored entry with its raw delegate key intact.
     *
     * <p>Startup migrations use this form when the key itself is part of a resource's identity.
     * Keeping the account prefix prevents a value stored under a corrupt or foreign key from
     * being re-keyed solely from mutable fields in the value.
     */
    public Map<String, V> scanAllAccountsWithRawKeys() {
        Map<String, V> result = new LinkedHashMap<>();
        for (String rawKey : delegate().keys()) {
            delegate().get(rawKey).ifPresent(value -> result.put(rawKey, value));
        }
        return result;
    }

    /**
     * Passes every account-relative key with the account that owns it, as {@link #scanAllAccountEntries}
     * resolves them, without reading any value.
     */
    public void forEachKeyInAllAccounts(BiConsumer<String, String> accountAndKey) {
        for (String rawKey : delegate().keys()) {
            accountAndKey.accept(ownerOf(rawKey), hasAccountPrefix(rawKey) ? rawKey.substring(13) : rawKey);
        }
    }

    /**
     * Returns entries across every account while preserving the account that owns each logical key.
     * The filter receives the account-relative key. Keys without a 12-digit ASCII account prefix,
     * including legacy keys that contain slashes, are returned unchanged under the configured
     * default account. Unlike {@link #get}, this scan does not migrate legacy entries.
     */
    public List<AccountEntry<V>> scanAllAccountEntries(Predicate<String> keyFilter) {
        List<AccountEntry<V>> result = new ArrayList<>();
        for (String rawKey : delegate().keys()) {
            String accountId = ownerOf(rawKey);
            String logicalKey = hasAccountPrefix(rawKey) ? rawKey.substring(13) : rawKey;
            if (!keyFilter.test(logicalKey)) {
                continue;
            }
            delegate().get(rawKey).ifPresent(value ->
                    result.add(new AccountEntry<>(accountId, logicalKey, value)));
        }
        return result;
    }

    /**
     * Migrates legacy entries owned by {@code accountId} to account-relative destination keys.
     * The source key is deleted exactly, including for unprefixed gen-0 entries.
     */
    public synchronized void migrateLegacyEntries(
            String accountId,
            Predicate<String> legacyKeyFilter,
            Function<V, String> destinationKey,
            Predicate<V> legacyOwner) {
        migrateLegacyEntries(accountId, legacyKeyFilter,
                (ignored, value) -> destinationKey.apply(value), legacyOwner);
    }

    /**
     * Moves every entry saved before stores kept accounts apart, one under a key with no account prefix, into the
     * default account, which owns all of them, under the same key. A service whose keys kept their shape calls this
     * at load, so no later {@link #get} can move such an entry into whichever account happens to ask.
     */
    public synchronized void moveLegacyEntriesToTheDefaultAccount() {
        migrateLegacyEntries(defaultAccountId, key -> true, (key, value) -> key, value -> true);
    }

    /**
     * {@link #migrateLegacyEntries(String, Predicate, Function, Predicate)} in every account that
     * holds an entry here, an unprefixed entry counting as the default account's, moving every legacy
     * entry. For a store moving every record onto new keys at startup, when no request names an account.
     */
    public synchronized void migrateLegacyEntriesInAllAccounts(
            Predicate<String> legacyKeyFilter,
            Function<V, String> destinationKey) {
        migrateLegacyEntriesInAllAccounts(legacyKeyFilter, destinationKey, (accountId, value) -> true);
    }

    /**
     * As above; only the legacy entries {@code legacyOwner} accepts, given the account holding each.
     */
    public synchronized void migrateLegacyEntriesInAllAccounts(
            Predicate<String> legacyKeyFilter,
            Function<V, String> destinationKey,
            BiPredicate<String, V> legacyOwner) {
        Set<String> accounts = new LinkedHashSet<>();
        for (String rawKey : delegate().keys()) {
            accounts.add(ownerOf(rawKey));
        }
        for (String accountId : accounts) {
            migrateLegacyEntries(accountId, legacyKeyFilter, destinationKey,
                    value -> legacyOwner.test(accountId, value));
        }
    }

    /**
     * For records stored before they were keyed by Region, which recorded none and which every Region saw: in every
     * account, copies each legacy entry {@code legacyKeyFilter} accepts onto {@code keyIn}'s key of each Region other
     * than {@code defaultRegion} that {@code regionsUsing} gives for it (the Regions whose resources name it), where
     * that key is free, then moves the legacy entries onto {@code defaultRegion}'s key, as
     * {@link #migrateLegacyEntriesInAllAccounts(Predicate, Function)} moves them. {@code regionsUsing} is handed the
     * account holding the entry, and {@code keyIn} returning null leaves that entry where it is.
     */
    public synchronized void migrateLegacyEntriesToRegions(
            Predicate<String> legacyKeyFilter,
            String defaultRegion,
            BiFunction<String, V, Set<String>> regionsUsing,
            BiFunction<String, V, String> keyIn,
            UnaryOperator<V> copy) {
        for (AccountEntry<V> entry : scanAllAccountEntries(legacyKeyFilter)) {
            for (String region : regionsUsing.apply(entry.accountId(), entry.value())) {
                String key = keyIn.apply(region, entry.value());
                if (!region.equals(defaultRegion) && key != null && getForAccount(entry.accountId(), key).isEmpty()) {
                    putForAccount(entry.accountId(), key, copy.apply(entry.value()));
                }
            }
        }
        migrateLegacyEntriesInAllAccounts(legacyKeyFilter, value -> keyIn.apply(defaultRegion, value));
    }

    private synchronized void migrateLegacyEntries(
            String accountId,
            Predicate<String> legacyKeyFilter,
            BiFunction<String, V, String> destinationKey,
            Predicate<V> legacyOwner) {
        for (String rawKey : new ArrayList<>(delegate().keys())) {
            boolean prefixed = hasAccountPrefix(rawKey);
            if (!accountId.equals(ownerOf(rawKey))) {
                continue;
            }

            String logicalKey = prefixed ? rawKey.substring(13) : rawKey;
            if (!legacyKeyFilter.test(logicalKey)) {
                continue;
            }

            Optional<V> value = delegate().get(rawKey);
            if (value.isEmpty() || !legacyOwner.test(value.get())) {
                continue;
            }

            String newLogicalKey = destinationKey.apply(logicalKey, value.get());
            if (newLogicalKey == null) {
                continue;
            }

            String destination = accountId + "/" + newLogicalKey;
            if (!destination.equals(rawKey)) {
                if (delegate().get(destination).isEmpty()) {
                    delegate().put(destination, value.get());
                    scopeWritten(accountId);
                } else {
                    LOG.warnv("Legacy storage migration skipped stale value at {0}; destination {1} already exists",
                            rawKey, destination);
                }
                delegate().delete(rawKey);
            }
        }
    }

    /**
     * Returns all entries across every account as a map of logical-key (account prefix stripped)
     * to value. Entries without a slash-prefixed account segment are skipped.
     */
    public Map<String, V> scanAllAccountsAsMap() {
        Map<String, V> result = new LinkedHashMap<>();
        for (String rawKey : delegate().keys()) {
            int slash = rawKey.indexOf('/');
            if (slash < 0) {
                continue;
            }
            String logicalKey = rawKey.substring(slash + 1);
            delegate().get(rawKey).ifPresent(v -> result.put(logicalKey, v));
        }
        return result;
    }

    /**
     * Returns all entries across every account, keyed by the raw {@code accountId/logicalKey}
     * storage key rather than the stripped logical key {@link #scanAllAccountsAsMap()} returns,
     * so entries sharing a logical key across accounts stay distinguishable.
     *
     * <p>A key with no account segment (pre-multi-account data) is attributed to
     * {@code defaultAccountId} rather than skipped, and migrated in place — unlike {@link #get}'s
     * per-key migration, this bulk scan has no caller-supplied key to migrate later, so it acts
     * immediately: already-prefixed keys load first so a legacy key can never win a collision
     * against one already written under its proper prefix, and a superseded legacy key is
     * deleted rather than left to collide again on a later restart.
     */
    public Map<String, V> scanAllAccountsRaw() {
        Map<String, V> result = new LinkedHashMap<>();
        for (String rawKey : delegate().keys()) {
            if (rawKey.indexOf('/') >= 0) {
                delegate().get(rawKey).ifPresent(v -> result.put(rawKey, v));
            }
        }
        migrateLegacyEntries(defaultAccountId, key -> key.indexOf('/') < 0,
                (key, value) -> key, value -> true);
        for (String rawKey : delegate().keys()) {
            if (rawKey.indexOf('/') >= 0) {
                delegate().get(rawKey).ifPresent(v -> result.put(rawKey, v));
            }
        }
        return result;
    }

    public Optional<V> getForAccount(String accountId, String key) {
        return delegate().get(accountId + "/" + key);
    }

    /**
     * An unprefixed pre-multi-account entry, read in place (never migrated). Such entries belong
     * to {@code defaultAccountId}, as in {@link #scanAllAccountEntries}, so any other account
     * gets empty.
     */
    public Optional<V> getLegacyForAccount(String accountId, String key) {
        return defaultAccountId.equals(accountId) && !hasAccountPrefix(key)
                ? delegate().get(key) : Optional.empty();
    }

    /**
     * Returns an explicitly scoped entry, or safely migrates a matching legacy unscoped entry.
     *
     * <p>The caller-supplied predicate must establish that the legacy value belongs to the
     * destination account. This opt-in path avoids {@link #get(String)}'s request-context fallback,
     * which cannot validate ownership before migrating old data. Account-prefixed logical
     * keys are only eligible for the explicit scoped lookup, not the raw legacy fallback.
     */
    public synchronized Optional<V> getForAccountMigratingLegacy(
            String accountId, String key, Predicate<V> legacyOwner) {
        Optional<V> scoped = getForAccount(accountId, key);
        if (scoped.isPresent() || hasAccountPrefix(key)) {
            return scoped;
        }
        Optional<V> legacy = delegate().get(key).filter(legacyOwner);
        if (legacy.isEmpty()) {
            return Optional.empty();
        }
        delegate().put(accountId + "/" + key, legacy.get());
        scopeWritten(accountId);
        delegate().delete(key);
        return legacy;
    }

    /**
     * Returns an explicitly scoped entry, or safely migrates one of several older key shapes.
     *
     * <p>This is intended for resources whose logical key gained another scope component after
     * account isolation was already deployed. Both account-prefixed legacy keys and older
     * unprefixed keys are considered, but only when {@code legacyOwner} proves that the stored
     * value belongs to the requested destination scope. The destination is written before the
     * source is removed so a failed write cannot orphan the legacy value.
     */
    public synchronized Optional<V> getForAccountMigratingLegacyKeys(
            String accountId, String key, List<String> legacyKeys,
            Predicate<V> legacyOwner) {
        return getForAccountMigratingLegacyKeys(
                accountId, key, legacyKeys, legacyOwner, true);
    }

    /**
     * Variant of {@link #getForAccountMigratingLegacyKeys(String, String, List, Predicate)} that
     * can exclude unprefixed legacy keys when the value cannot prove account ownership.
     */
    public synchronized Optional<V> getForAccountMigratingLegacyKeys(
            String accountId, String key, List<String> legacyKeys,
            Predicate<V> legacyOwner, boolean includeUnscopedLegacyKeys) {
        String destinationKey = accountId + "/" + key;
        Set<String> candidates = legacyCandidates(accountId, key, legacyKeys, includeUnscopedLegacyKeys);

        Optional<V> scoped = delegate().get(destinationKey);
        if (scoped.isPresent()) {
            if (scoped.filter(legacyOwner).isEmpty()) {
                // A value under the destination key that does not belong to the requested
                // scope is corrupt. Preserve both it and every legacy candidate so the
                // caller fails closed without deleting the recoverable owned value.
                return Optional.empty();
            }
            for (String candidateKey : candidates) {
                if (delegate().get(candidateKey).filter(legacyOwner).isPresent()) {
                    delegate().delete(candidateKey);
                }
            }
            return scoped;
        }

        for (String candidateKey : candidates) {
            Optional<V> legacy = delegate().get(candidateKey).filter(legacyOwner);
            if (legacy.isEmpty()) {
                continue;
            }
            delegate().put(destinationKey, legacy.get());
            scopeWritten(accountId);
            delegate().delete(candidateKey);
            return legacy;
        }
        return Optional.empty();
    }

    /**
     * The value {@link #getForAccountMigratingLegacyKeys(String, String, List, Predicate)} returns, read in place: the
     * same keys, unprefixed ones included, and the same {@code legacyOwner} check, with nothing moved or deleted. For a
     * read that must leave the store as it is, such as the one IAM makes of a resource a request names before its
     * handler runs. It holds the monitor the migrating lookups hold, so it never sees a value between its move's write
     * and its delete.
     */
    public synchronized Optional<V> getForAccountWithLegacyKeys(
            String accountId, String key, List<String> legacyKeys, Predicate<V> legacyOwner) {
        Optional<V> scoped = delegate().get(accountId + "/" + key);
        if (scoped.isPresent()) {
            return scoped.filter(legacyOwner);
        }
        for (String candidateKey : legacyCandidates(accountId, key, legacyKeys, true)) {
            Optional<V> legacy = delegate().get(candidateKey).filter(legacyOwner);
            if (legacy.isPresent()) {
                return legacy;
            }
        }
        return Optional.empty();
    }

    /**
     * The raw keys a value of {@code key} in the account may sit under from before keys carried the account or the
     * scope {@code key} adds: the account's {@code legacyKeys}, and, when {@code includeUnscopedLegacyKeys},
     * {@code key} and each legacy key unprefixed. The destination key itself is never one.
     */
    private static Set<String> legacyCandidates(String accountId, String key, List<String> legacyKeys,
                                                boolean includeUnscopedLegacyKeys) {
        Set<String> candidates = new LinkedHashSet<>();
        if (includeUnscopedLegacyKeys) {
            candidates.add(key);
        }
        if (legacyKeys != null) {
            for (String legacyKey : legacyKeys) {
                if (legacyKey == null || legacyKey.isBlank()) {
                    continue;
                }
                candidates.add(accountId + "/" + legacyKey);
                if (includeUnscopedLegacyKeys) {
                    candidates.add(legacyKey);
                }
            }
        }
        candidates.remove(accountId + "/" + key);
        return candidates;
    }

    public void putForAccount(String accountId, String key, V value) {
        delegate().put(accountId + "/" + key, value);
        scopeWritten(accountId);
    }

    public void putAllForAccount(String accountId, Map<String, V> entries) {
        String prefix = accountId + "/";
        Map<String, V> prefixedEntries = new LinkedHashMap<>();
        entries.forEach((key, value) -> prefixedEntries.put(prefix + key, value));
        delegate().putAll(prefixedEntries);
        scopeWritten(accountId);
    }

    public void deleteForAccount(String accountId, String key) {
        delegate().delete(accountId + "/" + key);
    }

    /**
     * Deletes matching values in one commit, including unprefixed legacy
     * keys only for the configured default account. Does not migrate or rewrite survivors.
     */
    public synchronized void deleteMatchingIncludingLegacyAtomically(Predicate<V> valueFilter) {
        deleteMatchingIncludingLegacyAtomically(key -> true, valueFilter);
    }

    /**
     * As above; with {@code keyFilter}, only among the keys it accepts: the account-relative key, or an
     * unprefixed legacy key as it is stored.
     */
    public synchronized void deleteMatchingIncludingLegacyAtomically(Predicate<String> keyFilter,
                                                                     Predicate<V> valueFilter) {
        String account = currentScope();
        String accountPrefix = account + "/";
        Set<String> rawKeys = new LinkedHashSet<>();
        for (String rawKey : delegate().keys()) {
            boolean prefixed = hasAccountPrefix(rawKey);
            boolean owned = prefixed ? rawKey.startsWith(accountPrefix) : defaultAccountId.equals(account);
            if (owned) {
                String key = prefixed ? rawKey.substring(accountPrefix.length()) : rawKey;
                if (keyFilter.test(key) && delegate().get(rawKey).filter(valueFilter).isPresent()) {
                    rawKeys.add(rawKey);
                }
            }
        }
        delegate().apply(StorageBatch.deletes(rawKeys));
    }

    public void deleteAllAtomicallyForAccounts(Map<String, Set<String>> keysByAccount) {
        Set<String> rawKeys = new LinkedHashSet<>();
        keysByAccount.forEach((account, keys) -> keys.forEach(key -> rawKeys.add(account + "/" + key)));
        delegate().apply(StorageBatch.deletes(rawKeys));
    }

    /**
     * Deletes every entry the accounts own: those under an account's prefix and, for the default account, those
     * under an unprefixed key from before accounts. One commit, except in a partitioned store, which has no batch.
     */
    public synchronized void purgeAccounts(Set<String> accountIds) {
        Set<String> rawKeys = new LinkedHashSet<>();
        for (String rawKey : delegate().keys()) {
            if (accountIds.contains(ownerOf(rawKey))) {
                rawKeys.add(rawKey);
            }
        }
        if (writesEntries()) {
            rawKeys.forEach(delegate()::delete);
        } else {
            delegate().apply(StorageBatch.deletes(rawKeys));
        }
    }

    /** Whether the delegate only retains values in memory, without persistence or serialization. */
    public boolean isInMemory() {
        return delegate() instanceof InMemoryStorage<?, ?>;
    }

    // --- Entry writes, for map-valued stores whose backend persists one entry at a time ---

    /** Whether the backend persists one map entry at a time; the entry methods require it. */
    public boolean writesEntries() {
        return delegate() instanceof MapEntryWriter<?>;
    }

    public <E> void putEntry(String key, String entryKey, E entryValue) {
        putEntryForAccount(currentScope(), key, entryKey, entryValue);
    }

    public void removeEntry(String key, String entryKey) {
        removeEntryForAccount(currentScope(), key, entryKey);
    }

    public <E> void putEntryForAccount(String accountId, String key, String entryKey, E entryValue) {
        this.<E>entryWriter().putEntry(accountId + "/" + key, entryKey, entryValue);
        scopeWritten(accountId);
    }

    public void removeEntryForAccount(String accountId, String key, String entryKey) {
        entryWriter().removeEntry(accountId + "/" + key, entryKey);
    }

    /** As {@link MapEntryWriter#keepOnlyKeys}. The key it asks with is the raw one, {@code accountId + "/" + key}. */
    public <E> void keepOnlyKeys(Function<String, Map<String, E>> maps) {
        this.<E>entryWriter().keepOnlyKeys(maps);
    }

    @SuppressWarnings("unchecked")
    private <E> MapEntryWriter<E> entryWriter() {
        if (delegate() instanceof MapEntryWriter<?> writer) {
            return (MapEntryWriter<E>) writer;
        }
        throw new UnsupportedOperationException("This store does not persist single map entries");
    }

    /** Deletes the entry stored under {@code rawKey} exactly, as {@link #scanAllAccountsWithRawKeys} reports it. */
    public void deleteRaw(String rawKey) {
        delegate().delete(rawKey);
    }

    public List<V> scanForAccount(String accountId, Predicate<String> keyFilter) {
        String prefix = accountId + "/";
        return delegate().scan(k -> k.startsWith(prefix) && keyFilter.test(k.substring(prefix.length())));
    }

    /**
     * Scans with a filter that sees the stored key, {@code accountId + "/" + relativeKey}, so a prefix
     * test can run without building the relative key. The filter must check the {@code accountId + "/"}
     * prefix itself to keep the result to one account.
     */
    public List<V> scanRaw(Predicate<String> rawKeyFilter) {
        return delegate().scan(rawKeyFilter);
    }

    public static String rawKey(String accountId, String key) {
        return accountId + "/" + key;
    }

    /** Returns unprefixed pre-account values that satisfy an ownership predicate. */
    public List<V> scanUnscopedLegacy(Predicate<V> legacyOwner) {
        return delegate().scan(k -> !k.contains("/")).stream()
                .filter(legacyOwner)
                .toList();
    }

    /**
     * Account-relative keys, including unmigrated keys only for the configured default account.
     * Filters ownership before collecting keys and never fetches or migrates a stored value.
     */
    public Set<String> keysIncludingLegacyForAccount(String accountId, Predicate<String> keyFilter) {
        Set<String> keys = new LinkedHashSet<>();
        for (String rawKey : delegate().keys()) {
            if (!accountId.equals(ownerOf(rawKey))) {
                continue;
            }
            String key = hasAccountPrefix(rawKey) ? rawKey.substring(13) : rawKey;
            if (keyFilter.test(key)) {
                keys.add(key);
            }
        }
        return keys;
    }

    public Set<String> keysForAccount(String accountId) {
        String prefix = accountId + "/";
        return delegate().keys().stream()
                .filter(k -> k.startsWith(prefix))
                .map(k -> k.substring(prefix.length()))
                .collect(Collectors.toUnmodifiableSet());
    }

    /** A value together with the account partition that owns it, as recovered by {@link #findAnyAccountEntry}. */
    public record OwnedEntry<V>(String account, V value) {}

    /**
     * Resolves a logical key across every account's partition, modelling a globally-unique
     * namespace — as S3 bucket names are in AWS, where a bucket lives in one account but is
     * legitimately reachable cross-account. Tries the current caller's partition first (via
     * {@link #get}, which also covers pre-multi-account un-prefixed data), then falls back to any
     * other account that owns the key. Returns the first match, or empty if no account has it.
     *
     * <p>Unlike {@link #get}, a cross-account hit is <em>not</em> migrated into the caller's
     * partition: the entry legitimately belongs to its owning account and must stay there.
     */
    public Optional<V> findAnyAccount(String key) {
        return findAnyAccountEntry(key).map(OwnedEntry::value);
    }

    /**
     * Like {@link #findAnyAccount}, but also reports the owning account so a cross-account
     * <em>mutation</em> can write the value back to its owner's partition (via
     * {@link #putForAccount}) instead of forking a phantom copy into the caller's partition.
     * The caller's own hit, including un-prefixed data that {@link #get} migrates, is owned by the
     * current account context; any other hit is owned by the account whose partition holds it.
     */
    public Optional<OwnedEntry<V>> findAnyAccountEntry(String key) {
        String callerAccount = currentScope();
        Optional<V> own = delegate().get(callerAccount + "/" + key);
        // get locks the store on a miss, so call it only when there is legacy data to migrate
        if (own.isEmpty() && delegate().get(key).isPresent()) {
            own = get(key);
        }
        if (own.isPresent()) {
            return Optional.of(new OwnedEntry<>(callerAccount, own.get()));
        }
        if (!ownersComplete) {
            startTrackingOwners();
        }
        for (String account : ownerAccounts) {
            Optional<V> value = delegate().get(account + "/" + key);
            if (value.isPresent()) {
                return Optional.of(new OwnedEntry<>(account, value.get()));
            }
        }
        return Optional.empty();
    }

    /**
     * Returns what {@code scanAllAccountEntries(key::equals)} returns, in no particular order, with one
     * get per owning account instead of a scan. Like that scan, this does not migrate legacy entries.
     */
    public List<AccountEntry<V>> findAllAccountEntries(String key) {
        if (!ownersComplete) {
            startTrackingOwners();
        }
        List<AccountEntry<V>> result = new ArrayList<>();
        if (!hasAccountPrefix(key)) {
            delegate().get(key).ifPresent(value -> result.add(new AccountEntry<>(defaultAccountId, key, value)));
        }
        for (String account : ownerAccounts) {
            String rawKey = account + "/" + key;
            if (hasAccountPrefix(rawKey)) {
                delegate().get(rawKey).ifPresent(value -> result.add(new AccountEntry<>(account, key, value)));
            }
        }
        return result;
    }

    /** Indexes {@code accountId} as an owner once tracking has started; core calls it after every scoped write. */
    @Override
    protected void scopeWritten(String accountId) {
        if (trackingOwners && !ownerAccounts.contains(accountId)) {
            ownerAccounts.add(accountId);
        }
    }

    private void startTrackingOwners() {
        synchronized (ownerAccounts) {
            if (ownersComplete) {
                return;
            }
            // A write that reads the flag as unset stored its key before the flag was set, so the scan sees it
            trackingOwners = true;
            addOwnersFromKeys();
            ownersComplete = true;
        }
    }

    private void addOwnersFromKeys() {
        for (String rawKey : delegate().keys()) {
            int slash = rawKey.indexOf('/');
            if (slash > 0) {
                ownerAccounts.add(rawKey.substring(0, slash));
            }
        }
    }

    // ---

    /** Returns the account ID that keys are currently being prefixed with. */
    public String accountId() {
        return currentScope();
    }

    /** The configured owner of data written before account namespaces were introduced. */
    public String defaultAccountId() {
        return defaultAccountId;
    }

    /** The account owning {@code rawKey}: its account prefix, or the default account for an unprefixed key. */
    private String ownerOf(String rawKey) {
        return hasAccountPrefix(rawKey) ? rawKey.substring(0, 12) : defaultAccountId;
    }

    /** Whether {@code key} starts with a 12-digit account id and a slash, as account-scoped keys do. */
    public static boolean hasAccountPrefix(String key) {
        return AwsAccountKeys.hasAccountPrefix(key);
    }
}
