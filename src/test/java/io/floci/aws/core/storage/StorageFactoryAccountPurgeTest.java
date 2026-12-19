package io.floci.aws.core.storage;

import io.floci.aws.testing.StorageFactories;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.type.TypeReference;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link StorageFactory#purgeAccount} takes one account out of every store and leaves the others, in every storage
 * mode and across restarts: a store that is open loses the account at once, and a store that is not loses it when it
 * opens. The account stays purged until a reset.
 */
class StorageFactoryAccountPurgeTest {

    private static final TypeReference<Map<String, String>> TYPE = new TypeReference<>() {};
    private static final TypeReference<Map<String, Map<String, String>>> PARTITIONED_TYPE = new TypeReference<>() {};
    private static final String DEFAULT_ACCOUNT = "000000000000";
    private static final String CLOSED = "111111111111";
    private static final String OPEN = "222222222222";

    @TempDir
    Path directory;

    @ParameterizedTest
    @ValueSource(strings = {"memory", "persistent", "hybrid", "wal"})
    void anOpenStoreLosesThePurgedAccountAndKeepsTheOthers(String mode) {
        StorageFactory factory = StorageFactories.open(directory, mode, DEFAULT_ACCOUNT);
        AccountAwareStorageBackend<String> queues = seeded(factory, "queues.json");
        AccountAwareStorageBackend<String> topics = seeded(factory, "topics.json");

        factory.purgeAccount(CLOSED);

        for (AccountAwareStorageBackend<String> store : Set.of(queues, topics)) {
            assertEquals(Set.of(), store.keysIn(CLOSED));
            assertEquals(Optional.of("open"), store.getForAccount(OPEN, "first"));
            assertEquals(Optional.of("open"), store.getForAccount(OPEN, "second"));
            assertEquals(Optional.of("default"), store.getForAccount(DEFAULT_ACCOUNT, "first"));
        }
        factory.shutdownAll();
    }

    @ParameterizedTest
    @ValueSource(strings = {"persistent", "hybrid", "wal"})
    void theOtherAccountsAreStillThereAfterARestart(String mode) {
        StorageFactory first = StorageFactories.open(directory, mode, DEFAULT_ACCOUNT);
        seeded(first, "queues.json");
        first.purgeAccount(CLOSED);
        first.shutdownAll();

        StorageFactory second = StorageFactories.open(directory, mode, DEFAULT_ACCOUNT);
        AccountAwareStorageBackend<String> queues = second.create("svc", "queues.json", TYPE);

        assertEquals(Set.of(), queues.keysIn(CLOSED));
        assertEquals(Set.of("first", "second"), queues.keysIn(OPEN));
        assertEquals(Set.of("first"), queues.keysIn(DEFAULT_ACCOUNT));
        assertTrue(second.isPurged(CLOSED));
        assertFalse(second.isPurged(OPEN));
        second.shutdownAll();
    }

    /** Services open their stores on first use, so most stores are closed when an account is purged after a restart. */
    @ParameterizedTest
    @ValueSource(strings = {"persistent", "hybrid", "wal"})
    void aStoreThatWasNotOpenLosesThePurgedAccountWhenItOpens(String mode) {
        StorageFactory first = StorageFactories.open(directory, mode, DEFAULT_ACCOUNT);
        seeded(first, "queues.json");
        seeded(first, "topics.json");
        first.shutdownAll();

        StorageFactory second = StorageFactories.open(directory, mode, DEFAULT_ACCOUNT);
        second.purgeAccount(CLOSED);
        AccountAwareStorageBackend<String> queues = second.create("svc", "queues.json", TYPE);
        assertEquals(Set.of(), queues.keysIn(CLOSED), "opened later in the run that purged the account");
        assertEquals(Set.of("first", "second"), queues.keysIn(OPEN));
        second.shutdownAll();

        StorageFactory third = StorageFactories.open(directory, mode, DEFAULT_ACCOUNT);
        AccountAwareStorageBackend<String> topics = third.create("svc", "topics.json", TYPE);
        assertEquals(Set.of(), topics.keysIn(CLOSED), "first opened in a later run");
        assertEquals(Set.of("first", "second"), topics.keysIn(OPEN));
        third.shutdownAll();
    }

    /** The purge is recorded on disk before anything is deleted, so the stores finish it as they open again. */
    @ParameterizedTest
    @ValueSource(strings = {"persistent", "hybrid", "wal"})
    void aPurgeThatAKillInterruptsIsFinishedAfterTheRestart(String mode) {
        StorageFactory first = StorageFactories.open(directory, mode, DEFAULT_ACCOUNT);
        seeded(first, "queues.json");
        first.flushAll();
        first.purgeAccount(CLOSED);
        first.releaseDataDirectory();

        StorageFactory second = StorageFactories.open(directory, mode, DEFAULT_ACCOUNT);
        AccountAwareStorageBackend<String> queues = second.create("svc", "queues.json", TYPE);

        assertEquals(Set.of(), queues.keysIn(CLOSED));
        assertEquals(Set.of("first", "second"), queues.keysIn(OPEN));
        second.shutdownAll();
    }

    /** One store is open when the account is purged and the other is not, each in the way its mode writes. */
    @ParameterizedTest
    @ValueSource(strings = {"persistent", "hybrid", "wal"})
    void journaledAndPartitionedStoresLoseThePurgedAccountToo(String mode) {
        StorageFactory first = StorageFactories.open(directory, mode, DEFAULT_ACCOUNT);
        AccountAwareStorageBackend<String> journaled =
                first.create("svc", "journaled.json", TYPE, WriteProfile.APPEND_HEAVY);
        AccountAwareStorageBackend<Map<String, String>> partitioned =
                first.createPartitioned("svc", "partitioned.json", PARTITIONED_TYPE, String.class, 4);
        for (String account : Set.of(CLOSED, OPEN)) {
            journaled.putForAccount(account, "object", account);
            partitioned.putForAccount(account, "table", new HashMap<>(Map.of("item", account)));
        }
        first.shutdownAll();

        StorageFactory second = StorageFactories.open(directory, mode, DEFAULT_ACCOUNT);
        journaled = second.create("svc", "journaled.json", TYPE, WriteProfile.APPEND_HEAVY);
        second.purgeAccount(CLOSED);
        partitioned = second.createPartitioned("svc", "partitioned.json", PARTITIONED_TYPE, String.class, 4);
        assertEquals(Set.of(), journaled.keysIn(CLOSED), "open when the account was purged");
        assertEquals(Set.of(), partitioned.keysIn(CLOSED), "opened after the account was purged");
        second.shutdownAll();

        StorageFactory third = StorageFactories.open(directory, mode, DEFAULT_ACCOUNT);
        journaled = third.create("svc", "journaled.json", TYPE, WriteProfile.APPEND_HEAVY);
        partitioned = third.createPartitioned("svc", "partitioned.json", PARTITIONED_TYPE, String.class, 4);
        assertEquals(Set.of(), journaled.keysIn(CLOSED));
        assertEquals(Optional.of(OPEN), journaled.getForAccount(OPEN, "object"));
        assertEquals(Set.of(), partitioned.keysIn(CLOSED));
        assertEquals(Optional.of(Map.of("item", OPEN)), partitioned.getForAccount(OPEN, "table"));
        third.shutdownAll();
    }

    /** An entry saved before stores kept accounts apart has no account in its key and belongs to the default account. */
    @Test
    void entriesFromBeforeAccountsGoWithTheDefaultAccountOnly() throws IOException {
        Files.writeString(directory.resolve("queues.json"),
                "{\"legacy\":\"default\",\"" + OPEN + "/first\":\"open\",\"" + CLOSED + "/first\":\"closed\"}");
        StorageFactory factory = StorageFactories.open(directory, "persistent", DEFAULT_ACCOUNT);
        AccountAwareStorageBackend<String> queues = factory.create("svc", "queues.json", TYPE);

        factory.purgeAccount(CLOSED);
        assertEquals(Optional.of("default"), queues.getLegacyForAccount(DEFAULT_ACCOUNT, "legacy"));

        factory.purgeAccount(DEFAULT_ACCOUNT);
        assertEquals(Optional.empty(), queues.getLegacyForAccount(DEFAULT_ACCOUNT, "legacy"));
        assertEquals(Optional.of("open"), queues.getForAccount(OPEN, "first"));
        factory.shutdownAll();
    }

    @Test
    void aResetForgetsThePurgedAccounts() {
        StorageFactory first = StorageFactories.open(directory, "persistent", DEFAULT_ACCOUNT);
        AccountAwareStorageBackend<String> queues = first.create("svc", "queues.json", TYPE);
        first.purgeAccount(CLOSED);
        assertTrue(first.isPurged(CLOSED));
        first.clearAll();
        assertFalse(first.isPurged(CLOSED));
        queues.putForAccount(CLOSED, "first", "an account created again after the reset");
        first.shutdownAll();

        StorageFactory second = StorageFactories.open(directory, "persistent", DEFAULT_ACCOUNT);

        assertEquals(Set.of("first"), second.create("svc", "queues.json", TYPE).keysIn(CLOSED));
        second.shutdownAll();
    }

    @Test
    void noRecordIsWrittenUntilAnAccountIsPurged() {
        StorageFactory factory = StorageFactories.open(directory, "persistent", DEFAULT_ACCOUNT);
        seeded(factory, "queues.json");
        factory.shutdownAll();

        assertFalse(Files.exists(directory.resolve("organizations-purged-accounts.json")));
    }

    private static AccountAwareStorageBackend<String> seeded(StorageFactory factory, String fileName) {
        AccountAwareStorageBackend<String> store = factory.create("svc", fileName, TYPE);
        store.putForAccount(CLOSED, "first", "closed");
        store.putForAccount(CLOSED, "second", "closed");
        store.putForAccount(OPEN, "first", "open");
        store.putForAccount(OPEN, "second", "open");
        store.putForAccount(DEFAULT_ACCOUNT, "first", "default");
        return store;
    }
}
