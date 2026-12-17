package io.floci.aws.core.storage;

import io.floci.aws.core.common.RequestContext;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageBatch;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class AccountAwareStorageBackendTest {

    @Test
    void keysIncludingLegacyFiltersOwnershipWithoutReadingOrMigratingValues() {
        InMemoryStorage<String, String> raw = spy(new InMemoryStorage<>());
        String account = "000000000000";
        String other = "111111111111";
        String shared = "rule:us-east-1:default/old/name";
        raw.put(shared, "legacy");
        raw.put(account + "/" + shared, "explicit");
        raw.put(other + "/rule:us-east-1:default/foreign", "foreign");
        raw.put("unrelated", "unrelated");
        Set<String> before = raw.keys();
        clearInvocations(raw);
        AccountAwareStorageBackend<String> storage = new AccountAwareStorageBackend<>(raw, null, account);

        assertEquals(Set.of(shared), storage.keysIncludingLegacyForAccount(account, key -> key.startsWith("rule:")));
        assertEquals(Set.of("rule:us-east-1:default/foreign"),
                storage.keysIncludingLegacyForAccount(other, key -> key.startsWith("rule:")));
        verify(raw, times(2)).keys();
        verifyNoMoreInteractions(raw);
        assertEquals(before, raw.keys());
    }

    @Test
    void getInAccountReadsTheNamedAccountOutsideAnyRequest() {
        InMemoryStorage<String, String> raw = new InMemoryStorage<>();
        AccountAwareStorageBackend<String> storage = new AccountAwareStorageBackend<>(raw, null, "000000000000");
        raw.put("000000000000/resource", "default");
        raw.put("111111111111/resource", "owned");

        assertEquals(Optional.of("owned"), AccountAwareStorageBackend.getInAccount(storage, "111111111111", "resource"));
        assertEquals(Optional.empty(), AccountAwareStorageBackend.getInAccount(storage, "222222222222", "resource"));
    }

    @Test
    void readInAccountReadsTheStoreOrTheMapAServiceKeepsWithoutStorage() {
        InMemoryStorage<String, String> raw = new InMemoryStorage<>();
        AccountAwareStorageBackend<String> storage = new AccountAwareStorageBackend<>(raw, null, "000000000000");
        raw.put("111111111111/resource", "owned");
        raw.put("resource", "legacy");
        Map<String, String> unstored = Map.of("resource", "unstored");

        assertEquals(Optional.of("owned"),
                AccountAwareStorageBackend.readInAccount(storage, unstored, "111111111111", "resource"));
        assertEquals(Optional.of("legacy"),
                AccountAwareStorageBackend.readInAccount(storage, unstored, "000000000000", "resource"));
        assertEquals(Optional.of("legacy"), raw.get("resource"));
        assertEquals(Optional.of("unstored"),
                AccountAwareStorageBackend.readInAccount(null, unstored, "111111111111", "resource"));
        assertEquals(Optional.empty(),
                AccountAwareStorageBackend.readInAccount(null, unstored, "111111111111", "other"));
    }

    @Test
    void putInAccountWritesTheNamedAccountOutsideAnyRequest() {
        InMemoryStorage<String, String> raw = new InMemoryStorage<>();
        AccountAwareStorageBackend<String> storage = new AccountAwareStorageBackend<>(raw, null, "000000000000");

        AccountAwareStorageBackend.putInAccount(storage, "111111111111", "resource", "owned");

        assertEquals(Optional.of("owned"), raw.get("111111111111/resource"));
        assertEquals(Optional.empty(), raw.get("000000000000/resource"));
    }

    @Test
    void deleteInAccountDeletesOnlyTheNamedAccountsEntry() {
        InMemoryStorage<String, String> raw = new InMemoryStorage<>();
        AccountAwareStorageBackend<String> storage = new AccountAwareStorageBackend<>(raw, null, "000000000000");
        raw.put("000000000000/resource", "default");
        raw.put("111111111111/resource", "owned");

        AccountAwareStorageBackend.deleteInAccount(storage, "111111111111", "resource");

        assertEquals(Set.of("000000000000/resource"), raw.keys());
        InMemoryStorage<String, String> plain = new InMemoryStorage<>();
        plain.put("resource", "value");
        AccountAwareStorageBackend.deleteInAccount(plain, "111111111111", "resource");
        assertTrue(plain.keys().isEmpty());
    }

    @Test
    void scanInAccountScansOnlyTheNamedAccount() {
        InMemoryStorage<String, String> raw = new InMemoryStorage<>();
        AccountAwareStorageBackend<String> storage = new AccountAwareStorageBackend<>(raw, null, "000000000000");
        raw.put("000000000000/rule:a", "default");
        raw.put("111111111111/rule:a", "owned");
        raw.put("111111111111/archive:a", "other-kind");

        assertEquals(List.of("owned"),
                AccountAwareStorageBackend.scanInAccount(storage, "111111111111", k -> k.startsWith("rule:")));
        assertEquals(List.of(),
                AccountAwareStorageBackend.scanInAccount(storage, "222222222222", k -> k.startsWith("rule:")));
        InMemoryStorage<String, String> plain = new InMemoryStorage<>();
        plain.put("rule:a", "value");
        assertEquals(List.of("value"),
                AccountAwareStorageBackend.scanInAccount(plain, "111111111111", k -> k.startsWith("rule:")));
    }

    @Test
    void readAllInAccountAlsoFindsTheDefaultAccountsLegacyEntriesReadInPlace() {
        InMemoryStorage<String, String> raw = new InMemoryStorage<>();
        AccountAwareStorageBackend<String> storage = new AccountAwareStorageBackend<>(raw, null, "000000000000");
        raw.put("rule:old", "legacy");
        raw.put("rule:both", "legacy-shadowed");
        raw.put("000000000000/rule:both", "explicit");
        raw.put("000000000000/archive:a", "other-kind");
        raw.put("111111111111/rule:a", "owned");
        Set<String> before = raw.keys();

        assertEquals(Set.of("legacy", "explicit"), Set.copyOf(
                AccountAwareStorageBackend.readAllInAccount(storage, "000000000000", k -> k.startsWith("rule:"))));
        assertEquals(List.of("owned"),
                AccountAwareStorageBackend.readAllInAccount(storage, "111111111111", k -> k.startsWith("rule:")));
        assertEquals(before, raw.keys());
        assertEquals(Optional.of("legacy"), raw.get("rule:old"));
        InMemoryStorage<String, String> plain = new InMemoryStorage<>();
        plain.put("rule:a", "value");
        assertEquals(List.of("value"),
                AccountAwareStorageBackend.readAllInAccount(plain, "111111111111", k -> k.startsWith("rule:")));
    }

    @Test
    void inAccountHelpersUseTheAmbientAccountWithoutAnAccountId() {
        InMemoryStorage<String, String> raw = new InMemoryStorage<>();
        AccountAwareStorageBackend<String> storage = new AccountAwareStorageBackend<>(raw, null, "000000000000");

        AccountAwareStorageBackend.putInAccount(storage, null, "resource", "ambient");

        assertEquals(Optional.of("ambient"), raw.get("000000000000/resource"));
        assertEquals(Optional.of("ambient"), AccountAwareStorageBackend.getInAccount(storage, null, "resource"));
    }

    @Test
    void inAccountHelpersUseAPlainStoreAsIs() {
        InMemoryStorage<String, String> plain = new InMemoryStorage<>();

        AccountAwareStorageBackend.putInAccount(plain, "111111111111", "resource", "value");

        assertEquals(Set.of("resource"), plain.keys());
        assertEquals(Optional.of("value"), AccountAwareStorageBackend.getInAccount(plain, "111111111111", "resource"));
    }

    @Test
    void accountIdReturnsDefaultOutsideRequestScope() {
        AccountAwareStorageBackend<String> storage =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, "111111111111");

        assertEquals("111111111111", storage.accountId());
    }

    @Test
    void isEmptyLooksOnlyAtTheCurrentAccount() {
        InMemoryStorage<String, String> raw = new InMemoryStorage<>();
        AccountAwareStorageBackend<String> first =
                new AccountAwareStorageBackend<>(raw, null, "111111111111");
        AccountAwareStorageBackend<String> second =
                new AccountAwareStorageBackend<>(raw, null, "222222222222");

        assertTrue(first.isEmpty());
        assertTrue(second.isEmpty());

        first.put("resource", "value");

        assertFalse(first.isEmpty());
        assertTrue(second.isEmpty());
    }

    @Test
    void isEmptyInAllAccountsSeesEveryAccount() {
        InMemoryStorage<String, String> raw = new InMemoryStorage<>();
        AccountAwareStorageBackend<String> first =
                new AccountAwareStorageBackend<>(raw, null, "111111111111");
        AccountAwareStorageBackend<String> second =
                new AccountAwareStorageBackend<>(raw, null, "222222222222");

        assertTrue(second.isEmptyInAllAccounts());

        first.put("resource", "value");

        assertTrue(second.isEmpty());
        assertFalse(second.isEmptyInAllAccounts());
    }

    @Test
    void putAllPrefixesEveryEntryWithTheRequestScope() {
        InMemoryStorage<String, String> raw = new InMemoryStorage<>();
        AccountAwareStorageBackend<String> storage =
                new AccountAwareStorageBackend<>(raw, null, "111111111111");

        storage.putAll(Map.of("key1", "value1", "key2", "value2"));

        assertEquals("value1", raw.get("111111111111/key1").orElseThrow());
        assertEquals("value2", raw.get("111111111111/key2").orElseThrow());
        assertTrue(raw.get("key1").isEmpty());
        assertTrue(raw.get("key2").isEmpty());
    }

    @Test
    void guardedLegacyLookupMigratesMatchingRawValue() {
        InMemoryStorage<String, String> raw = new InMemoryStorage<>();
        raw.put("resource", "owned");
        AccountAwareStorageBackend<String> storage =
                new AccountAwareStorageBackend<>(raw, null, "111111111111");

        assertEquals("owned", storage.getForAccountMigratingLegacy(
                "111111111111", "resource", "owned"::equals).orElseThrow());
        assertTrue(raw.get("resource").isEmpty());
        assertEquals("owned", raw.get("111111111111/resource").orElseThrow());
    }

    @Test
    void legacyLookupReadsUnprefixedKeyInPlaceOnlyForDefaultAccount() {
        InMemoryStorage<String, String> raw = new InMemoryStorage<>();
        raw.put("resource", "legacy");
        AccountAwareStorageBackend<String> storage =
                new AccountAwareStorageBackend<>(raw, null, "111111111111");

        assertEquals("legacy", storage.getLegacyForAccount("111111111111", "resource").orElseThrow());
        assertTrue(storage.getLegacyForAccount("222222222222", "resource").isEmpty());
        assertEquals("legacy", raw.get("resource").orElseThrow());
        assertTrue(raw.get("111111111111/resource").isEmpty());
    }

    @Test
    void guardedLegacyLookupLeavesRejectedRawValueUntouched() {
        InMemoryStorage<String, String> raw = new InMemoryStorage<>();
        raw.put("resource", "foreign");
        AccountAwareStorageBackend<String> storage =
                new AccountAwareStorageBackend<>(raw, null, "111111111111");

        assertTrue(storage.getForAccountMigratingLegacy(
                "111111111111", "resource", "owned"::equals).isEmpty());
        assertEquals("foreign", raw.get("resource").orElseThrow());
        assertTrue(raw.get("111111111111/resource").isEmpty());
    }

    @Test
    void guardedLegacyLookupPrefersExistingScopedValue() {
        InMemoryStorage<String, String> raw = new InMemoryStorage<>();
        raw.put("resource", "legacy");
        raw.put("111111111111/resource", "scoped");
        AccountAwareStorageBackend<String> storage =
                new AccountAwareStorageBackend<>(raw, null, "111111111111");

        assertEquals("scoped", storage.getForAccountMigratingLegacy(
                "111111111111", "resource", value -> true).orElseThrow());
        assertEquals("legacy", raw.get("resource").orElseThrow());
        assertEquals("scoped", raw.get("111111111111/resource").orElseThrow());
    }

    @Test
    void guardedLegacyLookupCanMigrateToExplicitNonDefaultAccount() {
        InMemoryStorage<String, String> raw = new InMemoryStorage<>();
        raw.put("resource", "owned");
        AccountAwareStorageBackend<String> storage =
                new AccountAwareStorageBackend<>(raw, null, "111111111111");

        assertEquals("owned", storage.getForAccountMigratingLegacy(
                "222222222222", "resource", value -> true).orElseThrow());
        assertTrue(raw.get("resource").isEmpty());
        assertEquals("owned", raw.get("222222222222/resource").orElseThrow());
    }

    @Test
    void guardedLegacyKeyLookupMigratesOlderAccountScopedKey() {
        InMemoryStorage<String, String> raw = new InMemoryStorage<>();
        raw.put("111111111111/resource", "owned");
        AccountAwareStorageBackend<String> storage =
                new AccountAwareStorageBackend<>(raw, null, "111111111111");

        assertEquals("owned", storage.getForAccountMigratingLegacyKeys(
                "111111111111", "us-west-2::resource", List.of("resource"),
                "owned"::equals).orElseThrow());
        assertTrue(raw.get("111111111111/resource").isEmpty());
        assertEquals("owned",
                raw.get("111111111111/us-west-2::resource").orElseThrow());
    }

    /**
     * The in-place lookup finds what the migrating one would, under every older key shape and only for its owner, and
     * leaves each value where it was.
     */
    @Test
    void legacyKeyLookupInPlaceFindsWhatTheMigratingOneWouldAndMovesNothing() {
        InMemoryStorage<String, String> raw = new InMemoryStorage<>();
        raw.put("111111111111/account-scoped", "owned");
        raw.put("unprefixed", "owned");
        raw.put("us-west-2::unprefixed-scoped", "owned");
        raw.put("111111111111/us-west-2::current", "owned");
        raw.put("111111111111/us-west-2::foreign", "other");
        raw.put("111111111111/foreign", "owned");
        AccountAwareStorageBackend<String> storage =
                new AccountAwareStorageBackend<>(raw, null, "111111111111");
        Set<String> before = Set.copyOf(raw.keys());

        for (String name : List.of("account-scoped", "unprefixed", "unprefixed-scoped", "current")) {
            assertEquals("owned", storage.getForAccountWithLegacyKeys("111111111111", "us-west-2::" + name,
                    List.of(name), "owned"::equals).orElseThrow(), name);
        }
        assertTrue(storage.getForAccountWithLegacyKeys("111111111111", "us-west-2::foreign", List.of("foreign"),
                "owned"::equals).isEmpty());
        assertTrue(storage.getForAccountWithLegacyKeys("111111111111", "us-west-2::missing", List.of("missing"),
                "owned"::equals).isEmpty());
        assertEquals(before, Set.copyOf(raw.keys()));
    }

    @Test
    void guardedLegacyKeyLookupDoesNotClaimWrongScope() {
        InMemoryStorage<String, String> raw = new InMemoryStorage<>();
        raw.put("111111111111/resource", "us-east-1");
        AccountAwareStorageBackend<String> storage =
                new AccountAwareStorageBackend<>(raw, null, "111111111111");

        assertTrue(storage.getForAccountMigratingLegacyKeys(
                "111111111111", "us-west-2::resource", List.of("resource"),
                "us-west-2"::equals).isEmpty());
        assertEquals("us-east-1", raw.get("111111111111/resource").orElseThrow());
        assertTrue(raw.get("111111111111/us-west-2::resource").isEmpty());
    }

    @Test
    void guardedLegacyKeyLookupPreservesOwnedLegacyWhenCanonicalHasWrongOwner() {
        InMemoryStorage<String, String> raw = new InMemoryStorage<>();
        raw.put("111111111111/us-west-2::resource", "us-east-1");
        raw.put("111111111111/resource", "us-west-2");
        AccountAwareStorageBackend<String> storage =
                new AccountAwareStorageBackend<>(raw, null, "111111111111");

        assertTrue(storage.getForAccountMigratingLegacyKeys(
                "111111111111", "us-west-2::resource", List.of("resource"),
                "us-west-2"::equals).isEmpty());
        assertEquals("us-east-1",
                raw.get("111111111111/us-west-2::resource").orElseThrow());
        assertEquals("us-west-2", raw.get("111111111111/resource").orElseThrow());
    }

    @Test
    void scanAllAccountsRawAttributesLegacyUnprefixedKeysToDefaultAccount() {
        InMemoryStorage<String, String> raw = new InMemoryStorage<>();
        // Simulates data persisted before multi-account support existed: no account
        // segment at all, unlike every key AccountAwareStorageBackend itself writes.
        raw.put("us-east-1::LegacyTable", "legacy-value");
        raw.put("111111111111/us-east-1::NewTable", "new-value");

        AccountAwareStorageBackend<String> aware = new AccountAwareStorageBackend<>(raw, null, "000000000000");

        Map<String, String> result = aware.scanAllAccountsRaw();

        assertEquals(2, result.size());
        assertEquals("legacy-value", result.get("000000000000/us-east-1::LegacyTable"),
                "a pre-multi-account key must be attributed to the default account, not dropped");
        assertEquals("new-value", result.get("111111111111/us-east-1::NewTable"));
        assertTrue(result.keySet().stream().allMatch(k -> k.indexOf('/') >= 0),
                "every returned key must carry an account segment");
    }

    @Test
    void scanAllAccountsRawMigratesLegacyKeyIntoUnderlyingStorage() {
        InMemoryStorage<String, String> raw = new InMemoryStorage<>();
        raw.put("us-east-1::LegacyTable", "legacy-value");

        AccountAwareStorageBackend<String> aware = new AccountAwareStorageBackend<>(raw, null, "000000000000");
        aware.scanAllAccountsRaw();

        assertEquals(Optional.empty(), raw.get("us-east-1::LegacyTable"),
                "the bare legacy key must not be left sitting in storage after being migrated");
        assertEquals(Optional.of("legacy-value"), raw.get("000000000000/us-east-1::LegacyTable"));
    }

    @Test
    void scanAllAccountsRawPrefersAlreadyPrefixedEntryOverStaleLegacyKeyAndDeletesTheStaleOne() {
        InMemoryStorage<String, String> raw = new InMemoryStorage<>();
        // A legacy key already superseded by a real write under its proper prefix.
        raw.put("us-east-1::Orders", "stale-legacy-value");
        raw.put("000000000000/us-east-1::Orders", "current-value");

        AccountAwareStorageBackend<String> aware = new AccountAwareStorageBackend<>(raw, null, "000000000000");
        Map<String, String> result = aware.scanAllAccountsRaw();

        assertEquals(1, result.size());
        assertEquals("current-value", result.get("000000000000/us-east-1::Orders"),
                "the already-prefixed, current entry must win over a stale legacy duplicate");
        assertEquals(Optional.empty(), raw.get("us-east-1::Orders"),
                "the superseded legacy key must be deleted, not left to collide again later");
    }

    @Test
    void scanAllAccountEntriesPreservesOwnersAndTreatsNonAwsPrefixesAsLegacy() {
        InMemoryStorage<String, String> raw = new InMemoryStorage<>();
        raw.put("123456789012/us-east-1::api-a", "account-a");
        raw.put("210987654321/us-east-1::api-b", "account-b");
        raw.put("legacy/path", "legacy");
        raw.put("12345678901/short", "short-prefix");
        raw.put("1234567890123/long", "long-prefix");
        raw.put("１２３４５６７８９０１２/unicode", "unicode-prefix");

        AccountAwareStorageBackend<String> storage =
                new AccountAwareStorageBackend<>(raw, null, "000000000000");

        List<AccountAwareStorageBackend.AccountEntry<String>> entries =
                storage.scanAllAccountEntries(key -> true);

        assertEquals(Set.of(
                new AccountAwareStorageBackend.AccountEntry<>("123456789012", "us-east-1::api-a", "account-a"),
                new AccountAwareStorageBackend.AccountEntry<>("210987654321", "us-east-1::api-b", "account-b"),
                new AccountAwareStorageBackend.AccountEntry<>("000000000000", "legacy/path", "legacy"),
                new AccountAwareStorageBackend.AccountEntry<>("000000000000", "12345678901/short", "short-prefix"),
                new AccountAwareStorageBackend.AccountEntry<>("000000000000", "1234567890123/long", "long-prefix"),
                new AccountAwareStorageBackend.AccountEntry<>(
                        "000000000000", "１２３４５６７８９０１２/unicode", "unicode-prefix")),
                Set.copyOf(entries));
    }

    @Test
    void scanAllAccountEntriesFiltersAccountRelativeKeys() {
        InMemoryStorage<String, String> raw = new InMemoryStorage<>();
        raw.put("123456789012/us-east-1::api-a", "account-a");
        raw.put("210987654321/eu-west-1::api-b", "account-b");
        raw.put("us-east-1::legacy", "legacy");

        AccountAwareStorageBackend<String> storage =
                new AccountAwareStorageBackend<>(raw, null, "000000000000");

        assertEquals(Set.of(
                new AccountAwareStorageBackend.AccountEntry<>("123456789012", "us-east-1::api-a", "account-a"),
                new AccountAwareStorageBackend.AccountEntry<>("000000000000", "us-east-1::legacy", "legacy")),
                Set.copyOf(storage.scanAllAccountEntries(key -> key.startsWith("us-east-1::"))));
    }

    @Test
    void migrateLegacyEntriesMovesGen0KeyAndDeletesExactSource() {
        InMemoryStorage<String, String> raw = new InMemoryStorage<>();
        raw.put("legacy", "owned");
        AccountAwareStorageBackend<String> storage =
                new AccountAwareStorageBackend<>(raw, null, "111111111111");

        storage.migrateLegacyEntries("111111111111", "legacy"::equals,
                value -> "us-east-1/" + value, "owned"::equals);

        assertEquals("owned", raw.get("111111111111/us-east-1/owned").orElseThrow());
        assertFalse(raw.get("legacy").isPresent());
    }

    @Test
    void migrateLegacyEntriesMovesGen1KeyAndDeletesExactSource() {
        InMemoryStorage<String, String> raw = new InMemoryStorage<>();
        raw.put("111111111111/legacy", "owned");
        AccountAwareStorageBackend<String> storage =
                new AccountAwareStorageBackend<>(raw, null, "000000000000");

        storage.migrateLegacyEntries("111111111111", "legacy"::equals,
                value -> "us-east-1/" + value, "owned"::equals);

        assertEquals("owned", raw.get("111111111111/us-east-1/owned").orElseThrow());
        assertFalse(raw.get("111111111111/legacy").isPresent());
    }

    @Test
    void migrateLegacyEntriesIsIdempotent() {
        InMemoryStorage<String, String> raw = new InMemoryStorage<>();
        raw.put("legacy", "owned");
        AccountAwareStorageBackend<String> storage =
                new AccountAwareStorageBackend<>(raw, null, "111111111111");

        storage.migrateLegacyEntries("111111111111", "legacy"::equals,
                value -> "us-east-1/" + value, "owned"::equals);
        storage.migrateLegacyEntries("111111111111", "legacy"::equals,
                value -> "us-east-1/" + value, "owned"::equals);

        assertEquals(Set.of("111111111111/us-east-1/owned"), raw.keys());
    }

    @Test
    void migrateLegacyEntriesLeavesNonOwnerUntouched() {
        InMemoryStorage<String, String> raw = new InMemoryStorage<>();
        raw.put("legacy", "foreign");
        AccountAwareStorageBackend<String> storage =
                new AccountAwareStorageBackend<>(raw, null, "111111111111");

        storage.migrateLegacyEntries("111111111111", "legacy"::equals,
                value -> "us-east-1/" + value, "owned"::equals);

        assertEquals("foreign", raw.get("legacy").orElseThrow());
        assertTrue(raw.get("111111111111/us-east-1/foreign").isEmpty());
    }

    @Test
    void migrateLegacyEntriesDeletesSourceWhenDestinationAlreadyExists() {
        InMemoryStorage<String, String> raw = new InMemoryStorage<>();
        raw.put("111111111111/legacy", "stale");
        raw.put("111111111111/us-east-1/current", "current");
        AccountAwareStorageBackend<String> storage =
                new AccountAwareStorageBackend<>(raw, null, "000000000000");

        storage.migrateLegacyEntries("111111111111", "legacy"::equals,
                value -> "us-east-1/current", "stale"::equals);

        assertEquals("current", raw.get("111111111111/us-east-1/current").orElseThrow());
        assertFalse(raw.get("111111111111/legacy").isPresent());
    }

    /**
     * Every account's legacy entries move within that account, an unprefixed one counting as the default's,
     * and the owner check is handed the account holding each legacy entry.
     */
    @Test
    void migrateLegacyEntriesInAllAccountsMovesEachWithinItsOwnAccount() {
        InMemoryStorage<String, String> raw = new InMemoryStorage<>();
        raw.put("gen0", "default-owned");
        raw.put("123456789012/gen1", "account-owned");
        raw.put("123456789012/kept", "not-owned");
        raw.put("123456789012/us-east-1::current", "current");
        AccountAwareStorageBackend<String> storage =
                new AccountAwareStorageBackend<>(raw, null, "000000000000");
        List<String> ownerChecks = new ArrayList<>();

        storage.migrateLegacyEntriesInAllAccounts(key -> !key.contains("::"), value -> "us-east-1::" + value,
                (account, value) -> {
                    ownerChecks.add(account + " " + value);
                    return !value.equals("not-owned");
                });

        assertEquals(List.of("000000000000 default-owned", "123456789012 account-owned", "123456789012 not-owned"),
                ownerChecks.stream().sorted().toList());
        assertEquals(Set.of("000000000000/us-east-1::default-owned", "123456789012/us-east-1::account-owned",
                "123456789012/kept", "123456789012/us-east-1::current"), Set.copyOf(raw.keys()));
    }

    /** Without an owner check, every account's legacy entries move. */
    @Test
    void migrateLegacyEntriesInAllAccountsWithoutAnOwnerCheckMovesEveryLegacyEntry() {
        InMemoryStorage<String, String> raw = new InMemoryStorage<>();
        raw.put("gen0", "default");
        raw.put("123456789012/gen1", "account");
        AccountAwareStorageBackend<String> storage =
                new AccountAwareStorageBackend<>(raw, null, "000000000000");

        storage.migrateLegacyEntriesInAllAccounts(key -> !key.contains("::"), value -> "us-east-1::" + value);

        assertEquals(Set.of("000000000000/us-east-1::default", "123456789012/us-east-1::account"),
                Set.copyOf(raw.keys()));
    }

    /**
     * A legacy entry is copied to each other Region its account's resources name it in, keeping a record already
     * there, and then moves to the default Region; one no resource names moves only. The default Region named too
     * gets the moved entry, not a copy.
     */
    @Test
    void migrateLegacyEntriesToRegionsCopiesEachToTheRegionsUsingItThenMovesItToTheDefaultRegion() {
        InMemoryStorage<String, String> raw = new InMemoryStorage<>();
        raw.put("123456789012/used", "used");
        raw.put("123456789012/unused", "unused");
        raw.put("123456789012/eu-west-1::used", "already there");
        raw.put("gen0", "default-account");
        AccountAwareStorageBackend<String> storage =
                new AccountAwareStorageBackend<>(raw, null, "000000000000");
        List<String> asked = new ArrayList<>();

        storage.migrateLegacyEntriesToRegions(key -> !key.contains("::"), "us-east-1",
                (account, value) -> {
                    asked.add(account + " " + value);
                    return value.equals("used") ? Set.of("us-east-1", "eu-central-1", "eu-west-1") : Set.of();
                },
                (region, value) -> region + "::" + value, value -> value + " (copy)");

        assertEquals(List.of("000000000000 default-account", "123456789012 unused", "123456789012 used"),
                asked.stream().sorted().toList());
        assertEquals(Map.of(
                        "123456789012/us-east-1::used", "used",
                        "123456789012/eu-central-1::used", "used (copy)",
                        "123456789012/eu-west-1::used", "already there",
                        "123456789012/us-east-1::unused", "unused",
                        "000000000000/us-east-1::default-account", "default-account"),
                raw.keys().stream().collect(Collectors.toMap(key -> key, key -> raw.get(key).orElseThrow())));
    }

    /**
     * {@code get} and {@code getForAccountMigratingLegacy} both migrate a pre-multi-account entry, and
     * both delete the legacy key once they have copied it. Unless they hold the same monitor, two readers
     * resolving that key from different account contexts each copy it into their own partition and the two
     * copies then diverge. Made deterministic by parking the first reader inside its legacy read, at the
     * exact point where the unsynchronized version let the second reader in.
     */
    @Test
    void concurrentLegacyMigrationsDoNotForkTheEntryAcrossAccounts() throws Exception {
        InMemoryStorage<String, String> raw = new InMemoryStorage<>();
        raw.put("resource", "v");

        CountDownLatch parked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        StorageBackend<String, String> parking = new StorageBackend<>() {
            @Override public void put(String k, String v) { raw.put(k, v); }
            @Override public void delete(String k) { raw.delete(k); }
            @Override public List<String> scan(Predicate<String> f) { return raw.scan(f); }
            @Override public Set<String> keys() { return raw.keys(); }
            @Override public void flush() { raw.flush(); }
            @Override public void load() { raw.load(); }
            @Override public void clear() { raw.clear(); }
            @Override public Optional<String> get(String k) {
                if ("resource".equals(k) && parked.getCount() > 0) {
                    parked.countDown();
                    try {
                        release.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                return raw.get(k);
            }
        };
        AccountAwareStorageBackend<String> storage =
                new AccountAwareStorageBackend<>(parking, null, "111111111111");

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> ambient = pool.submit(() -> storage.get("resource"));
            assertTrue(parked.await(2, TimeUnit.SECONDS), "the ambient reader reached its legacy read");

            Future<?> owner = pool.submit(
                    () -> storage.getForAccountMigratingLegacy("222222222222", "resource", v -> true));
            // The owner must be unable to proceed: without a shared monitor it would migrate a second copy.
            assertThrows(TimeoutException.class, () -> owner.get(300, TimeUnit.MILLISECONDS),
                    "the second migration ran concurrently with the first");

            release.countDown();
            ambient.get(2, TimeUnit.SECONDS);
            owner.get(2, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        assertTrue(raw.get("resource").isEmpty(), "the legacy key is consumed exactly once");
        long copies = List.of("111111111111/resource", "222222222222/resource").stream()
                .filter(k -> raw.get(k).isPresent())
                .count();
        assertEquals(1, copies, "the entry landed in exactly one account partition, not forked into both");
    }

    @Test
    void findAnyAccountEntryUsesTrackedAccountsWithoutScanning() {
        InMemoryStorage<String, String> raw = spy(new InMemoryStorage<String, String>());
        AccountAwareStorageBackend<String> storage =
                new AccountAwareStorageBackend<>(raw, null, "111111111111");
        storage.findAnyAccountEntry("MISSING");
        clearInvocations(raw);
        storage.putForAccount("222222222222", "ASIAKEY", "session");

        for (int i = 0; i < 2; i++) {
            AccountAwareStorageBackend.OwnedEntry<String> entry = storage.findAnyAccountEntry("ASIAKEY").orElseThrow();
            assertEquals("222222222222", entry.account());
            assertEquals("session", entry.value());
        }
        assertTrue(storage.findAnyAccountEntry("MISSING").isEmpty());

        verify(raw, never()).keys();
    }

    @Test
    void findAnyAccountEntryScansOnceForLoadedData() {
        InMemoryStorage<String, String> raw = spy(new InMemoryStorage<String, String>());
        raw.put("222222222222/ASIAKEY", "session");
        AccountAwareStorageBackend<String> storage =
                new AccountAwareStorageBackend<>(raw, null, "111111111111");

        assertEquals("222222222222", storage.findAnyAccountEntry("ASIAKEY").orElseThrow().account());
        assertEquals("222222222222", storage.findAnyAccountEntry("ASIAKEY").orElseThrow().account());

        verify(raw, times(1)).keys();
    }

    @Test
    void writesBeforeTheFirstCrossAccountLookupAreFoundByTheInitialScan() {
        InMemoryStorage<String, String> raw = spy(new InMemoryStorage<String, String>());
        AccountAwareStorageBackend<String> storage =
                new AccountAwareStorageBackend<>(raw, null, "111111111111");
        storage.putForAccount("222222222222", "ASIAKEY", "session");

        assertEquals("222222222222", storage.findAnyAccountEntry("ASIAKEY").orElseThrow().account());
        assertEquals("222222222222", storage.findAnyAccountEntry("ASIAKEY").orElseThrow().account());

        verify(raw, times(1)).keys();
    }

    @Test
    void findAllAccountEntriesReturnsWhatTheScanReturns() {
        InMemoryStorage<String, String> raw = new InMemoryStorage<>();
        raw.put("111111111111/AKIAKEY", "first");
        raw.put("222222222222/AKIAKEY", "second");
        raw.put("AKIAKEY", "legacy");
        raw.put("333333333333/OTHER", "other");
        raw.put("notanaccount/AKIAKEY", "malformed");
        AccountAwareStorageBackend<String> storage =
                new AccountAwareStorageBackend<>(raw, null, "000000000000");

        List<AccountAwareStorageBackend.AccountEntry<String>> found = storage.findAllAccountEntries("AKIAKEY");

        assertEquals(Set.of("111111111111", "222222222222", "000000000000"),
                found.stream().map(AccountAwareStorageBackend.AccountEntry::accountId).collect(Collectors.toSet()));
        assertEquals(3, found.size());
        assertEquals(Set.copyOf(storage.scanAllAccountEntries("AKIAKEY"::equals)), Set.copyOf(found));
    }

    @Test
    void findAllAccountEntriesDoesNotReadAnAccountPrefixedIdAsALegacyKey() {
        InMemoryStorage<String, String> raw = new InMemoryStorage<>();
        raw.put("222222222222/AKIAKEY", "owned");
        AccountAwareStorageBackend<String> storage =
                new AccountAwareStorageBackend<>(raw, null, "000000000000");

        assertTrue(storage.findAllAccountEntries("222222222222/AKIAKEY").isEmpty());
        assertTrue(storage.scanAllAccountEntries("222222222222/AKIAKEY"::equals).isEmpty());
    }

    @Test
    void findAllAccountEntriesDoesNotMigrateLegacyEntries() {
        InMemoryStorage<String, String> raw = new InMemoryStorage<>();
        raw.put("AKIAKEY", "legacy");
        AccountAwareStorageBackend<String> storage =
                new AccountAwareStorageBackend<>(raw, null, "000000000000");

        assertEquals(1, storage.findAllAccountEntries("AKIAKEY").size());

        assertTrue(raw.get("AKIAKEY").isPresent());
        assertEquals(Set.of("AKIAKEY"), raw.keys());
    }

    @Test
    void findAllAccountEntriesScansOnceAndSeesLaterWrites() {
        InMemoryStorage<String, String> raw = spy(new InMemoryStorage<String, String>());
        AccountAwareStorageBackend<String> storage =
                new AccountAwareStorageBackend<>(raw, null, "000000000000");

        assertTrue(storage.findAllAccountEntries("AKIAKEY").isEmpty());
        storage.putForAccount("222222222222", "AKIAKEY", "value");

        assertEquals("222222222222", storage.findAllAccountEntries("AKIAKEY").get(0).accountId());
        verify(raw, times(1)).keys();
    }

    @Test
    void writeDuringTheInitialScanIsStillTracked() {
        InMemoryStorage<String, String> raw = spy(new InMemoryStorage<String, String>());
        AccountAwareStorageBackend<String> storage =
                new AccountAwareStorageBackend<>(raw, null, "111111111111");
        doAnswer(invocation -> {
            Set<?> seenByScan = Set.copyOf((Set<?>) invocation.callRealMethod());
            storage.putForAccount("333333333333", "LATE", "value");
            return seenByScan;
        }).when(raw).keys();

        assertTrue(storage.findAnyAccountEntry("MISSING").isEmpty());

        assertEquals("333333333333", storage.findAnyAccountEntry("LATE").orElseThrow().account());
    }

    @Test
    void loadAfterTheFirstCrossAccountLookupTracksLoadedAccounts() {
        InMemoryStorage<String, String> raw = spy(new InMemoryStorage<String, String>());
        AccountAwareStorageBackend<String> storage =
                new AccountAwareStorageBackend<>(raw, null, "111111111111");
        doAnswer(invocation -> {
            raw.put("333333333333/LOADED", "value");
            return null;
        }).when(raw).load();
        storage.findAnyAccountEntry("MISSING");

        storage.load();

        assertEquals("333333333333", storage.findAnyAccountEntry("LOADED").orElseThrow().account());
    }

    @Test
    void putAllForAccountIntoAnotherAccountIsTracked() {
        AccountAwareStorageBackend<String> storage =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, "111111111111");
        storage.findAnyAccountEntry("MISSING");

        storage.putAllForAccount("222222222222", Map.of("ASIAKEY", "session"));

        assertEquals("222222222222", storage.findAnyAccountEntry("ASIAKEY").orElseThrow().account());
    }

    @Test
    void putAllFromAnotherRequestAccountIsTracked() {
        RequestContext request = new RequestContext();
        @SuppressWarnings("unchecked")
        Instance<RequestContext> context = mock(Instance.class);
        when(context.get()).thenReturn(request);
        AccountAwareStorageBackend<String> storage =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), context, "111111111111");
        storage.findAnyAccountEntry("MISSING");

        request.setAccountId("222222222222");
        storage.putAll(Map.of("ASIAKEY", "session"));
        request.setAccountId("111111111111");

        assertEquals("222222222222", storage.findAnyAccountEntry("ASIAKEY").orElseThrow().account());
    }

    @Test
    void legacyMigrationIntoAnotherAccountIsTracked() {
        InMemoryStorage<String, String> raw = new InMemoryStorage<>();
        AccountAwareStorageBackend<String> storage =
                new AccountAwareStorageBackend<>(raw, null, "111111111111");
        storage.findAnyAccountEntry("MISSING");
        raw.put("LEGACY", "value");

        storage.getForAccountMigratingLegacy("222222222222", "LEGACY", value -> true);

        assertEquals("222222222222", storage.findAnyAccountEntry("LEGACY").orElseThrow().account());
    }

    @Test
    void deleteAndClearHideEntriesFromCrossAccountLookup() {
        InMemoryStorage<String, String> raw = new InMemoryStorage<>();
        AccountAwareStorageBackend<String> storage =
                new AccountAwareStorageBackend<>(raw, null, "111111111111");
        storage.findAnyAccountEntry("MISSING");
        storage.putForAccount("222222222222", "ASIAKEY", "session");
        storage.deleteForAccount("222222222222", "ASIAKEY");
        assertTrue(storage.findAnyAccountEntry("ASIAKEY").isEmpty());

        storage.putForAccount("222222222222", "ASIAKEY", "session");
        storage.clear();
        assertTrue(storage.findAnyAccountEntry("ASIAKEY").isEmpty());
        storage.putForAccount("333333333333", "ASIAKEY", "fresh");
        assertEquals("333333333333", storage.findAnyAccountEntry("ASIAKEY").orElseThrow().account());
    }

    @Test
    void findAnyAccountEntryMigratesUnprefixedDataIntoTheCallerAccount() {
        InMemoryStorage<String, String> raw = new InMemoryStorage<>();
        raw.put("LEGACY", "value");
        AccountAwareStorageBackend<String> storage =
                new AccountAwareStorageBackend<>(raw, null, "111111111111");

        AccountAwareStorageBackend.OwnedEntry<String> entry = storage.findAnyAccountEntry("LEGACY").orElseThrow();

        assertEquals("111111111111", entry.account());
        assertEquals("value", entry.value());
        assertEquals(Optional.of("value"), raw.get("111111111111/LEGACY"));
        assertTrue(raw.get("LEGACY").isEmpty());
    }

    @Test
    void crossAccountLookupDoesNotWaitForTheStoreMonitor() throws Exception {
        AccountAwareStorageBackend<String> storage = AccountAwareStorageBackend.inMemory("111111111111");
        storage.putForAccount("222222222222", "ASIAKEY", "session");
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            synchronized (storage) {
                Future<Optional<String>> lookup = pool.submit(() -> storage.findAnyAccount("ASIAKEY"));
                assertEquals(Optional.of("session"), lookup.get(5, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void entriesInEveryAccountReadsEachAccountOfAnAccountAwareStore() {
        AccountAwareStorageBackend<String> storage = AccountAwareStorageBackend.inMemory("111111111111");
        storage.putForAccount("111111111111", "keep:a", "first");
        storage.putForAccount("222222222222", "keep:b", "second");
        storage.putForAccount("222222222222", "skip:c", "third");

        List<AccountAwareStorageBackend.AccountEntry<String>> entries =
                AccountAwareStorageBackend.entriesInEveryAccount(storage, "999999999999", key -> key.startsWith("keep:"));

        assertEquals(Set.of(new AccountAwareStorageBackend.AccountEntry<>("111111111111", "keep:a", "first"),
                new AccountAwareStorageBackend.AccountEntry<>("222222222222", "keep:b", "second")), Set.copyOf(entries));
        assertEquals(Set.of("first", "second"), Set.copyOf(
                AccountAwareStorageBackend.valuesInEveryAccount(storage, key -> key.startsWith("keep:"))));
    }

    @Test
    void entriesInEveryAccountReportsAPlainStoreAsTheDefaultAccounts() {
        InMemoryStorage<String, String> storage = new InMemoryStorage<>();
        storage.put("keep:a", "first");
        storage.put("skip:b", "second");

        assertEquals(List.of(new AccountAwareStorageBackend.AccountEntry<>("111111111111", "keep:a", "first")),
                AccountAwareStorageBackend.entriesInEveryAccount(storage, "111111111111", key -> key.startsWith("keep:")));
        assertEquals(List.of("first"),
                AccountAwareStorageBackend.valuesInEveryAccount(storage, key -> key.startsWith("keep:")));
    }

    /**
     * Found in any account, or in a scan of every account, an entry is read once, as its account reads it: its
     * account-scoped entry over an unmigrated copy under the key from before accounts, whichever the store lists first.
     */
    @Test
    void anEntryFoundInAnyAccountIsItsAccountScopedEntry() {
        String account = "000000000000";
        String key = "us-east-1::resource";
        for (boolean legacyFirst : List.of(true, false)) {
            List<String> listed = legacyFirst ? List.of(key, account + "/" + key) : List.of(account + "/" + key, key);
            InMemoryStorage<String, String> raw = listingIn(listed);
            raw.put(key, "legacy");
            raw.put(account + "/" + key, "scoped");
            AccountAwareStorageBackend<String> store = new AccountAwareStorageBackend<>(raw, null, account);

            AccountAwareStorageBackend.AccountEntry<String> found = AccountAwareStorageBackend.entryInAnyAccount(
                    store, account, key, value -> true).orElseThrow();
            List<AccountAwareStorageBackend.AccountEntry<String>> scanned =
                    AccountAwareStorageBackend.entriesOnceInEveryAccount(store, account, key::equals);

            assertEquals(account, found.accountId());
            assertEquals("scoped", found.value(), "legacy listed first: " + legacyFirst);
            assertEquals(List.of(new AccountAwareStorageBackend.AccountEntry<>(account, key, "scoped")), scanned,
                    "legacy listed first: " + legacyFirst);
        }
    }

    @Test
    void entryInAnyAccountReturnsTheFirstAcceptedEntry() {
        AccountAwareStorageBackend<String> store = AccountAwareStorageBackend.inMemory("000000000000");
        store.putForAccount("111111111111", "resource", "first");
        store.putForAccount("222222222222", "resource", "second");

        assertEquals(Optional.of(new AccountAwareStorageBackend.AccountEntry<>("222222222222", "resource", "second")),
                AccountAwareStorageBackend.entryInAnyAccount(store, "000000000000", "resource", "second"::equals));
        assertEquals(Optional.empty(),
                AccountAwareStorageBackend.entryInAnyAccount(store, "000000000000", "resource", "third"::equals));
    }

    @Test
    void onceInEveryAccountHelpersReadAPlainStoreAsTheDefaultAccounts() {
        InMemoryStorage<String, String> plain = new InMemoryStorage<>();
        plain.put("keep:a", "first");
        plain.put("skip:b", "second");

        assertEquals(List.of(new AccountAwareStorageBackend.AccountEntry<>("111111111111", "keep:a", "first")),
                AccountAwareStorageBackend.entriesOnceInEveryAccount(plain, "111111111111",
                        key -> key.startsWith("keep:")));
        assertEquals(Optional.of(new AccountAwareStorageBackend.AccountEntry<>("111111111111", "keep:a", "first")),
                AccountAwareStorageBackend.entryInAnyAccount(plain, "111111111111", "keep:a", value -> true));
    }

    @Test
    void putInRecordAccountDropsTheCopyFromBeforeAccounts() {
        InMemoryStorage<String, String> raw = new InMemoryStorage<>();
        AccountAwareStorageBackend<String> storage = new AccountAwareStorageBackend<>(raw, null, "000000000000");
        raw.put("resource", "legacy");

        AccountAwareStorageBackend.putInRecordAccount(storage, "000000000000", "resource", "written");

        assertEquals(Optional.of("written"), raw.get("000000000000/resource"));
        assertEquals(Set.of("000000000000/resource"), raw.keys());
    }

    @Test
    void putInRecordAccountWithoutALegacyCopyWritesTheNamedAccount() {
        InMemoryStorage<String, String> raw = new InMemoryStorage<>();
        AccountAwareStorageBackend<String> storage = new AccountAwareStorageBackend<>(raw, null, "000000000000");
        // The default account's copy from before accounts is not another account's to drop.
        raw.put("resource", "legacy");

        AccountAwareStorageBackend.putInRecordAccount(storage, "111111111111", "resource", "owned");

        assertEquals(Optional.of("owned"), raw.get("111111111111/resource"));
        assertEquals(Optional.of("legacy"), raw.get("resource"));
        InMemoryStorage<String, String> plain = new InMemoryStorage<>();
        AccountAwareStorageBackend.putInRecordAccount(plain, "111111111111", "resource", "value");
        assertEquals(Optional.of("value"), plain.get("resource"));
    }

    @Test
    void deleteInRecordAccountDeletesTheCopyFromBeforeAccountsToo() {
        InMemoryStorage<String, String> raw = new InMemoryStorage<>();
        AccountAwareStorageBackend<String> storage = new AccountAwareStorageBackend<>(raw, null, "000000000000");
        raw.put("resource", "legacy");
        raw.put("000000000000/resource", "scoped");
        raw.put("111111111111/resource", "other");

        AccountAwareStorageBackend.deleteInRecordAccount(storage, "000000000000", "resource");

        assertEquals(Set.of("111111111111/resource"), raw.keys());
        InMemoryStorage<String, String> plain = new InMemoryStorage<>();
        plain.put("resource", "value");
        AccountAwareStorageBackend.deleteInRecordAccount(plain, "111111111111", "resource");
        assertTrue(plain.keys().isEmpty());
    }

    /** A batch the store refuses leaves a record and its copy from before accounts both in place. */
    @Test
    void aRefusedRecordDeleteLeavesTheRecordAndItsOldCopy() {
        InMemoryStorage<String, String> raw = new InMemoryStorage<>() {
            @Override
            public synchronized void apply(StorageBatch<String, String> batch) {
                throw new IllegalStateException("batch refused");
            }
        };
        AccountAwareStorageBackend<String> storage = new AccountAwareStorageBackend<>(raw, null, "000000000000");
        raw.put("resource", "legacy");
        raw.put("000000000000/resource", "scoped");

        assertThrows(IllegalStateException.class,
                () -> AccountAwareStorageBackend.deleteInRecordAccount(storage, "000000000000", "resource"));
        assertThrows(IllegalStateException.class,
                () -> AccountAwareStorageBackend.putInRecordAccount(storage, "000000000000", "resource", "new"));

        assertEquals(Set.of("resource", "000000000000/resource"), Set.copyOf(raw.keys()));
        assertEquals(Optional.of("scoped"), raw.get("000000000000/resource"));
    }

    /** An in-memory store listing its keys in the order given, whichever order it holds them in. */
    private static <V> InMemoryStorage<String, V> listingIn(List<String> order) {
        return new OrderedListing<>(order);
    }

    private static final class OrderedListing<V> extends InMemoryStorage<String, V> {

        private final List<String> order;

        private OrderedListing(List<String> order) {
            this.order = order;
        }

        @Override
        public Set<String> keys() {
            Set<String> held = super.keys();
            Set<String> listed = new LinkedHashSet<>(order);
            listed.retainAll(held);
            listed.addAll(held);
            return listed;
        }
    }
}
