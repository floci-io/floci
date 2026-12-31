package io.floci.aws.core.common;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.testing.StorageFactories;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The order of a purge, and what a service that cannot purge the account leaves behind. */
class AccountPurgeTest {

    private static final String CLOSED = "111111111111";
    private static final String OPEN = "222222222222";

    @TempDir
    Path directory;

    private StorageFactory storageFactory;
    private AccountAwareStorageBackend<String> records;

    @BeforeEach
    void storeARecordInEachAccount() {
        storageFactory = StorageFactories.open(directory, "memory", OPEN);
        records = storageFactory.create("svc", "svc-records.json", new TypeReference<>() {});
        records.putForAccount(CLOSED, "record", "of the closed account");
        records.putForAccount(OPEN, "record", "of the open account");
    }

    @Test
    void aServicePurgesTheAccountWhileItsRecordsAreStillThere() {
        List<String> seen = new ArrayList<>();

        accountPurge(account -> seen.add(records.getForAccount(account, "record").orElse("<deleted>"))).purge(CLOSED);

        assertEquals(List.of("of the closed account"), seen);
        assertEquals(Set.of(), records.keysIn(CLOSED));
        assertTrue(storageFactory.isPurged(CLOSED));
        assertEquals(Optional.of("of the open account"), records.getForAccount(OPEN, "record"));
    }

    @Test
    void aServiceThatFailsKeepsTheRecordsUntilALaterPurgeSucceeds() {
        IllegalStateException inUse = new IllegalStateException("file in use");
        AtomicBoolean failing = new AtomicBoolean(true);
        List<String> purgedByTheNextService = new ArrayList<>();
        AccountPurge purge = accountPurge(account -> {
            if (failing.get()) {
                throw inUse;
            }
        }, purgedByTheNextService::add);

        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> purge.purge(CLOSED));

        assertArrayEquals(new Throwable[] {inUse}, failure.getSuppressed());
        assertEquals(List.of(CLOSED), purgedByTheNextService);
        assertEquals(Set.of("record"), records.keysIn(CLOSED));
        assertFalse(storageFactory.isPurged(CLOSED));

        failing.set(false);
        purge.purge(CLOSED);

        assertEquals(Set.of(), records.keysIn(CLOSED));
        assertTrue(storageFactory.isPurged(CLOSED));
    }

    @SuppressWarnings("unchecked")
    private AccountPurge accountPurge(AccountPurgeable... services) {
        Instance<AccountPurgeable> purgeables = mock(Instance.class);
        when(purgeables.iterator()).thenAnswer(invocation -> List.of(services).iterator());
        return new AccountPurge(purgeables, storageFactory);
    }
}
