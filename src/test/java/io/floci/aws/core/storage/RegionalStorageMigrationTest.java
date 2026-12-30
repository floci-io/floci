package io.floci.aws.core.storage;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.testing.StorageFactories;
import io.floci.aws.testutil.LogCapture;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.PersistentStorage;
import io.floci.core.storage.StorageBatch;
import io.floci.core.storage.WalDialect;
import io.floci.core.storage.WalStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.type.TypeReference;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.LogRecord;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class RegionalStorageMigrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String FILE = "migration-records.json";
    private static final TypeReference<Map<String, String>> TYPE = new TypeReference<>() {};

    @TempDir
    Path directory;

    @ParameterizedTest
    @ValueSource(strings = {"memory", "persistent", "hybrid", "wal"})
    void customKnownAndDefaultRegionsStayIndependentThroughDeletionAndRestart(String mode) {
        StorageFactory factory = StorageFactories.open(directory, mode, ACCOUNT);
        try {
            AccountAwareStorageBackend<String> old = factory.create("appconfig", FILE, TYPE);
            old.put("old/path", "legacy");
            old.put("us-west-2/item", "west");
            old.putForAccount("111111111111", "lab-cd-1/item", "other-account");
            RegionScopedStorage<String> east = store(factory, "us-east-1");
            RegionScopedStorage<String> first = store(factory, "lab-cd-1");
            RegionScopedStorage<String> second = store(factory, "lab-cd-2");
            RegionScopedStorage<String> china = store(factory, "cn-north-1");
            first.put("item", "first");
            first.put("us-east-1/with/slash", "nested");
            second.put("item", "second");
            china.put("item", "china");
            east.put("item", "east");
            assertEquals(Set.of("item", "old/path"), east.keys());
            assertEquals(Set.of("item", "us-east-1/with/slash"), first.keys());
            assertTrue(store(factory, "lab-cd-3").isEmpty());
            assertEquals(Optional.of("other-account"), east.readInAccount("111111111111", "us-east-1", "lab-cd-1/item"));
            assertEquals(Optional.empty(), east.readInAccount("111111111111", "lab-cd-1", "item"));
            assertEquals(Set.of(
                    new RegionScopedStorage.RegionEntry<>("us-east-1", "old/path", "legacy"),
                    new RegionScopedStorage.RegionEntry<>("us-east-1", "item", "east"),
                    new RegionScopedStorage.RegionEntry<>("us-west-2", "item", "west"),
                    new RegionScopedStorage.RegionEntry<>("lab-cd-1", "item", "first"),
                    new RegionScopedStorage.RegionEntry<>("lab-cd-1", "us-east-1/with/slash", "nested"),
                    new RegionScopedStorage.RegionEntry<>("lab-cd-2", "item", "second"),
                    new RegionScopedStorage.RegionEntry<>("cn-north-1", "item", "china")), Set.copyOf(first.scanEveryRegion()));
            east.clear();
            assertEquals(Optional.of("first"), first.get("item"));
            first.apply(StorageBatch.of(Map.of("fresh", "new"), Set.of("us-east-1/with/slash")));
            StorageOperations.deleteMatchingAtomically(first, "first"::equals);
            assertEquals(Set.of("fresh"), first.keys());
            assertEquals(Optional.of("second"), second.get("item"));
            assertEquals(Optional.of("china"), china.get("item"));
            first.checkpoint();
            assertEquals(Optional.of("legacy"), old.get("old/path"), "legacy backup is retained");
        } finally {
            factory.shutdownAll();
        }
        StorageFactory restarted = StorageFactories.open(directory, mode, ACCOUNT);
        try {
            RegionScopedStorage<String> first = store(restarted, "lab-cd-1");
            assertTrue(store(restarted, "us-east-1").isEmpty());
            assertEquals("memory".equals(mode) ? Optional.empty() : Optional.of("new"), first.get("fresh"));
            if (!"memory".equals(mode)) {
                assertEquals(Optional.of("second"), store(restarted, "lab-cd-2").get("item"));
                assertEquals(Optional.of("west"), store(restarted, "us-west-2").get("item"));
            }
        } finally {
            restarted.shutdownAll();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"persistent", "hybrid", "wal"})
    void importsPreAccountDataWithoutGuessingMarkerLookingOrCustomKeys(String mode) throws IOException {
        PersistentStorage<String, String> legacy = new PersistentStorage<>(directory.resolve(FILE), TYPE);
        legacy.putAll(Map.of("oldest", "pre-account", "9:us-east-1/looks", "marker-looking",
                "lab-cd-1/item", "ambiguous", "shared", "unscoped-shadow", ACCOUNT + "/shared", "account-shadow",
                ACCOUNT + "/us-east-1/shared", "scoped-wins"));
        byte[] backup = Files.readAllBytes(directory.resolve(FILE));
        StorageFactory factory = StorageFactories.open(directory, mode, ACCOUNT);
        try {
            RegionScopedStorage<String> east = store(factory, "us-east-1");
            assertEquals(Optional.of("pre-account"), east.get("oldest"));
            assertEquals(Optional.of("marker-looking"), east.get("9:us-east-1/looks"));
            assertEquals(Optional.of("ambiguous"), east.get("lab-cd-1/item"));
            assertEquals(Optional.of("scoped-wins"), east.get("shared"));
            assertTrue(store(factory, "lab-cd-1").get("item").isEmpty());
            assertEquals(Optional.of("pre-account"), east.readInAccount(ACCOUNT, "us-east-1", "oldest"));
            assertTrue(east.readInAccount("111111111111", "us-east-1", "oldest").isEmpty());
        } finally {
            factory.shutdownAll();
        }
        assertArrayEquals(backup, Files.readAllBytes(directory.resolve(FILE)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"memory", "persistent", "hybrid", "wal"})
    void explicitMappingsMoveOnlyTheirNamedOwner(String mode) throws IOException {
        Path manifest = writeMappings(List.of(mapping("us-east-1", "lab-cd-1/item", "lab-cd-1", "item")));
        EmulatorConfig config = config(manifest);
        StorageFactory factory = StorageFactories.open(config, mode);
        try {
            AccountAwareStorageBackend<String> old = factory.create("appconfig", FILE, TYPE);
            old.put("lab-cd-1/item", "history");
            old.putForAccount("111111111111", "lab-cd-1/item", "other-account");
            assertEquals(Optional.of("history"), store(factory, "lab-cd-1").get("item"));
            assertTrue(store(factory, "us-east-1").get("lab-cd-1/item").isEmpty());
            assertEquals(Optional.of("other-account"), store(factory, "us-east-1")
                    .readInAccount("111111111111", "us-east-1", "lab-cd-1/item"));
        } finally {
            factory.shutdownAll();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"persistent", "hybrid", "wal"})
    void laterMappingsUseLiveV2DataAndRestartIdempotently(String mode) throws IOException {
        Path manifest = writeMappings(List.of());
        StorageFactory first = StorageFactories.open(config(manifest), mode);
        try {
            first.create("appconfig", FILE, TYPE).put("lab-cd-1/old", "legacy");
            RegionScopedStorage<String> custom = store(first, "lab-cd-1");
            custom.put("fresh", "newer");
            custom.checkpoint();
        } finally {
            first.shutdownAll();
        }
        writeMappings(List.of(mapping("us-east-1", "lab-cd-1/old", "lab-cd-1", "old"),
                mapping("lab-cd-1", "fresh", "lab-cd-2", "moved")));
        StorageFactory second = StorageFactories.open(config(manifest), mode);
        String generation;
        try {
            assertEquals(Optional.of("legacy"), store(second, "lab-cd-1").get("old"));
            assertTrue(store(second, "lab-cd-1").get("fresh").isEmpty());
            assertEquals(Optional.of("newer"), store(second, "lab-cd-2").get("moved"));
            generation = RegionalStorageDataset.readReceipt(dataset()).generation();
        } finally {
            second.shutdownAll();
        }
        StorageFactory restarted = StorageFactories.open(config(manifest), mode);
        try {
            assertEquals(Optional.of("newer"), store(restarted, "lab-cd-2").get("moved"));
            assertEquals(generation, RegionalStorageDataset.readReceipt(dataset()).generation());
        } finally {
            restarted.shutdownAll();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"persistent", "hybrid", "wal"})
    void anInterruptedReceiptPublicationRetainsTheSourceAndCanBeRetried(String mode) throws IOException {
        new PersistentStorage<>(directory.resolve(FILE), TYPE).put("lab-cd-1/item", "legacy");
        byte[] before = Files.readAllBytes(directory.resolve(FILE));
        ServiceConfigAccess access = mock(ServiceConfigAccess.class);
        when(access.storageMode(anyString())).thenReturn(mode);
        when(access.storageFlushInterval(anyString())).thenReturn(3_600_000L);
        StorageFactory failing = new StorageFactory(StorageFactories.config(directory, ACCOUNT), access,
                (path, receipt) -> { throw new IOException("injected before receipt publication"); });
        try {
            assertThrows(RuntimeException.class, () -> store(failing, "lab-cd-1"));
            assertFalse(Files.exists(dataset().resolve("ready.json")));
            assertArrayEquals(before, Files.readAllBytes(directory.resolve(FILE)));
        } finally {
            failing.shutdownAll();
        }
        StorageFactory retry = StorageFactories.open(directory, mode, ACCOUNT);
        try {
            assertEquals(Optional.of("legacy"), store(retry, "us-east-1").get("lab-cd-1/item"));
            store(retry, "lab-cd-1").put("item", "custom");
            assertEquals(Optional.of("custom"), store(retry, "lab-cd-1").get("item"));
        } finally {
            retry.shutdownAll();
        }
        assertArrayEquals(before, Files.readAllBytes(directory.resolve(FILE)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"memory", "persistent", "hybrid", "wal"})
    void aMappingConflictFailsBeforePublishingAnyGeneration(String mode) throws IOException {
        Path manifest = writeMappings(List.of(mapping("us-east-1", "lab-cd-1/item", "us-west-2", "item")));
        StorageFactory factory = StorageFactories.open(config(manifest), mode);
        try {
            AccountAwareStorageBackend<String> old = factory.create("appconfig", FILE, TYPE);
            old.put("lab-cd-1/item", "source");
            old.put("us-west-2/item", "destination");
            assertThrows(IllegalArgumentException.class, () -> store(factory, "lab-cd-1"));
            assertEquals(Optional.of("source"), old.get("lab-cd-1/item"));
            assertEquals(Optional.of("destination"), old.get("us-west-2/item"));
            assertFalse(Files.exists(dataset().resolve("ready.json")));
        } finally {
            factory.shutdownAll();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"persistent", "hybrid", "wal"})
    void aReadyGenerationWithMissingDataFailsInsteadOfReimportingTheBackup(String mode) throws IOException {
        StorageFactory first = StorageFactories.open(directory, mode, ACCOUNT);
        try {
            first.create("appconfig", FILE, TYPE).put("older", "backup");
            store(first, "lab-cd-1").put("item", "newer");
            store(first, "lab-cd-1").checkpoint();
        } finally {
            first.shutdownAll();
        }
        RegionalStorageDataset.Receipt ready = RegionalStorageDataset.readReceipt(dataset());
        Files.delete(RegionalStorageDataset.snapshot(dataset(), ready));
        StorageFactory restarted = StorageFactories.open(directory, mode, ACCOUNT);
        try {
            assertThrows(IllegalStateException.class, () -> store(restarted, "lab-cd-1"));
            assertEquals(ready, RegionalStorageDataset.readReceipt(dataset()));
        } finally {
            restarted.shutdownAll();
        }
    }

    @Test
    void aFailedCheckpointCannotPublishReadiness() {
        InMemoryStorage<String, String> raw = new InMemoryStorage<>() {
            @Override public void checkpoint() { throw new IllegalStateException("injected checkpoint failure"); }
        };
        AtomicBoolean published = new AtomicBoolean();
        RegionalStorageDataset.Plan plan = RegionalStorageDataset.plan(null, RegionalStorageDataset.Format.JSON,
                "us-east-1", ACCOUNT, List.of());
        RegionalStorageDataset<String> dataset = new RegionalStorageDataset<>(raw, null, ACCOUNT, dataset(), plan, true,
                () -> List.of(new AccountAwareStorageBackend.AccountEntry<>(ACCOUNT, "older", "source")),
                (path, receipt) -> published.set(true));
        assertThrows(IllegalStateException.class, dataset::load);
        assertFalse(published.get());
        assertFalse(Files.exists(dataset().resolve("ready.json")));
    }

    @Test
    void appendHeavyPersistentStoresKeepTheirJournalProfile() {
        StorageFactory factory = StorageFactories.open(directory, "persistent", ACCOUNT);
        try {
            new RegionScopedStorage<>(factory, RegionalStores.resolver("lab-cd-1"), "glue", FILE, TYPE, WriteProfile.APPEND_HEAVY)
                    .put("item", "budget");
            assertEquals(RegionalStorageDataset.Format.APPEND, RegionalStorageDataset.readReceipt(dataset()).format());
        } finally {
            factory.shutdownAll();
        }
        StorageFactory restarted = StorageFactories.open(directory, "persistent", ACCOUNT);
        try {
            assertEquals(Optional.of("budget"), new RegionScopedStorage<>(restarted, RegionalStores.resolver("lab-cd-1"), "glue",
                    FILE, TYPE, WriteProfile.APPEND_HEAVY).get("item"));
        } finally {
            restarted.shutdownAll();
        }
    }

    @ParameterizedTest
    @CsvSource({"persistent,persistent", "persistent,wal", "persistent,hybrid", "wal,persistent", "wal,hybrid",
            "wal,wal", "hybrid,persistent", "hybrid,wal", "hybrid,hybrid"})
    void changingDurableModesKeepsCurrentDataAndDeletions(String before, String after) {
        StorageFactory first = StorageFactories.open(directory, before, ACCOUNT);
        try {
            first.create("appconfig", FILE, TYPE).put("old", "backup");
            RegionScopedStorage<String> east = store(first, "us-east-1");
            east.delete("old");
            store(first, "lab-cd-1").put("fresh", "current");
        } finally {
            first.shutdownAll();
        }
        StorageFactory second = StorageFactories.open(directory, after, ACCOUNT);
        try {
            assertTrue(store(second, "us-east-1").isEmpty());
            assertEquals(Optional.of("current"), store(second, "lab-cd-1").get("fresh"));
        } finally {
            second.shutdownAll();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"persistent", "hybrid", "wal"})
    void corruptReadyDataIsRetainedAndCannotBeReplacedByTheLegacyBackup(String mode) throws IOException {
        StorageFactory first = StorageFactories.open(directory, mode, ACCOUNT);
        try {
            first.create("appconfig", FILE, TYPE).put("old", "backup");
            store(first, "lab-cd-1").put("fresh", "current");
        } finally {
            first.shutdownAll();
        }
        RegionalStorageDataset.Receipt ready = RegionalStorageDataset.readReceipt(dataset());
        Path snapshot = RegionalStorageDataset.snapshot(dataset(), ready);
        for (String corrupt : List.of("{broken", "null", "{\"unframed\":\"value\"}")) {
            Files.writeString(snapshot, corrupt);
            StorageFactory restarted = StorageFactories.open(directory, mode, ACCOUNT);
            try {
                assertThrows(IllegalStateException.class, () -> store(restarted, "lab-cd-1"));
                assertEquals(corrupt, Files.readString(snapshot), "validation must not quarantine the evidence");
                assertEquals(ready, RegionalStorageDataset.readReceipt(dataset()));
            } finally {
                restarted.shutdownAll();
            }
        }
        Files.writeString(dataset().resolve("ready.json"), "null");
        StorageFactory restarted = StorageFactories.open(directory, mode, ACCOUNT);
        try {
            assertThrows(IllegalStateException.class, () -> store(restarted, "lab-cd-1"));
            assertEquals("null", Files.readString(dataset().resolve("ready.json")));
        } finally {
            restarted.shutdownAll();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"persistent", "hybrid", "wal"})
    void resetAndAccountPurgeCannotResurrectRetainedLegacyData(String mode) {
        StorageFactory first = StorageFactories.open(directory, mode, ACCOUNT);
        try {
            AccountAwareStorageBackend<String> old = first.create("appconfig", FILE, TYPE);
            old.putForAccount("111111111111", "lab-cd-1/item", "closed");
            old.put("old", "backup");
            store(first, "lab-cd-1").put("fresh", "current");
        } finally {
            first.shutdownAll();
        }
        StorageFactory second = StorageFactories.open(directory, mode, ACCOUNT);
        try {
            second.purgeAccount("111111111111"); // the regional dataset is not open yet
            RegionScopedStorage<String> east = store(second, "us-east-1");
            assertTrue(east.readInAccount("111111111111", "us-east-1", "lab-cd-1/item").isEmpty());
            assertEquals(Optional.of("current"), store(second, "lab-cd-1").get("fresh"));
            second.clearAll();
            assertTrue(east.isEmpty());
            assertTrue(store(second, "lab-cd-1").isEmpty());
            store(second, "lab-cd-2").put("after-reset", "new");
        } finally {
            second.shutdownAll();
        }
        StorageFactory third = StorageFactories.open(directory, mode, ACCOUNT);
        try {
            assertTrue(store(third, "us-east-1").isEmpty());
            assertTrue(store(third, "lab-cd-1").isEmpty());
            assertEquals(Optional.of("new"), store(third, "lab-cd-2").get("after-reset"));
        } finally {
            third.shutdownAll();
        }
    }

    @Test
    void aCopyFailureCannotPublishReadinessOrModifyItsSource() {
        AtomicInteger batches = new AtomicInteger();
        InMemoryStorage<String, String> raw = new InMemoryStorage<>() {
            @Override
            public void apply(StorageBatch<String, String> batch) {
                if (batches.incrementAndGet() == 2) {
                    throw new IllegalStateException("injected second account copy failure");
                }
                super.apply(batch);
            }
        };
        List<AccountAwareStorageBackend.AccountEntry<String>> source = List.of(
                new AccountAwareStorageBackend.AccountEntry<>(ACCOUNT, "old", "first"),
                new AccountAwareStorageBackend.AccountEntry<>("111111111111", "old", "second"));
        AtomicBoolean published = new AtomicBoolean();
        RegionalStorageDataset.Plan plan = RegionalStorageDataset.plan(null, RegionalStorageDataset.Format.JSON,
                "us-east-1", ACCOUNT, List.of());
        RegionalStorageDataset<String> dataset = new RegionalStorageDataset<>(raw, null, ACCOUNT, dataset(), plan, true,
                () -> source, (path, receipt) -> published.set(true));
        assertThrows(IllegalStateException.class, dataset::load);
        assertEquals(2, batches.get());
        assertEquals("first", source.getFirst().value());
        assertFalse(published.get());
        assertFalse(Files.exists(dataset().resolve("ready.json")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"persistent", "hybrid", "wal"})
    void missingOrDuplicateMappingSourcesDoNotPublishReadiness(String mode) throws IOException {
        for (List<RegionalStorageDataset.Mapping> mappings : List.of(
                List.of(mapping("us-east-1", "absent", "lab-cd-1", "item")),
                List.of(mapping("us-east-1", "old", "lab-cd-1", "one"),
                        mapping("us-east-1", "old", "lab-cd-2", "two")))) {
            Path manifest = writeMappings(mappings);
            StorageFactory factory = StorageFactories.open(config(manifest), mode);
            try {
                AccountAwareStorageBackend<String> old = factory.create("appconfig", FILE, TYPE);
                old.put("old", "source");
                assertThrows(IllegalArgumentException.class, () -> store(factory, "lab-cd-1"));
                assertEquals(Optional.of("source"), old.get("old"));
                assertFalse(Files.exists(dataset().resolve("ready.json")));
            } finally {
                factory.shutdownAll();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"persistent", "hybrid", "wal"})
    void aMappingThatNamesNoStoredFileFailsInsteadOfBeingSkipped(String mode) throws IOException {
        Path manifest = writeMappings(List.of(new RegionalStorageDataset.Mapping("migration-record.json", ACCOUNT,
                "us-east-1", "old", "lab-cd-1", "item")));
        StorageFactory factory = StorageFactories.open(config(manifest), mode);
        try {
            factory.create("appconfig", FILE, TYPE).put("old", "source");
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> store(factory, "lab-cd-1"));
            assertTrue(failure.getMessage().contains("migration-record.json"), failure.getMessage());
            assertFalse(Files.exists(dataset().resolve("ready.json")));
        } finally {
            factory.shutdownAll();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"persistent", "hybrid", "wal"})
    void onlyTheReadyGenerationSurvivesAFailedImportAndALaterMapping(String mode) throws IOException {
        Path conflicting = writeMappings(List.of(mapping("us-east-1", "absent", "lab-cd-1", "item")));
        StorageFactory failing = StorageFactories.open(config(conflicting), mode);
        try {
            failing.create("appconfig", FILE, TYPE).put("old", "source");
            assertThrows(IllegalArgumentException.class, () -> store(failing, "lab-cd-1"));
        } finally {
            failing.shutdownAll();
        }
        StorageFactory first = StorageFactories.open(directory, mode, ACCOUNT);
        try {
            assertEquals(Optional.of("source"), store(first, "us-east-1").get("old"));
        } finally {
            first.shutdownAll();
        }
        assertEquals(List.of(readyGeneration()), generations());
        String imported = readyGeneration();

        StorageFactory moved = StorageFactories.open(config(writeMappings(
                List.of(mapping("us-east-1", "old", "lab-cd-1", "item")))), mode);
        try {
            assertEquals(Optional.of("source"), store(moved, "lab-cd-1").get("item"));
        } finally {
            moved.shutdownAll();
        }
        assertNotEquals(imported, readyGeneration());
        assertEquals(List.of(readyGeneration()), generations());
    }

    @ParameterizedTest
    @ValueSource(strings = {"persistent", "hybrid", "wal"})
    void aFirstOpenOfAnEmptyDataDirectoryLogsNoWarning(String mode) {
        StorageFactory factory = StorageFactories.open(directory, mode, ACCOUNT);
        try {
            List<LogRecord> logged = LogCapture.captureFromThisThread(RegionalStorageDataset.class,
                    () -> store(factory, "us-east-1").put("item", "value"));
            assertEquals(List.of(), LogCapture.warnings(logged));
            assertTrue(Files.exists(dataset().resolve("ready.json")));
        } finally {
            factory.shutdownAll();
        }
    }

    @Test
    void mappingsWithBlankKeysAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> mapping("us-east-1", " ", "lab-cd-1", "item"));
        assertThrows(IllegalArgumentException.class, () -> mapping("us-east-1", "old", "lab-cd-1", ""));
    }

    @Test
    void directoriesAreSyncedEverywhereButWindows() {
        assertFalse(RegionalStorageDataset.directorySyncSupported("Windows 11"));
        assertFalse(RegionalStorageDataset.directorySyncSupported("Windows Server 2022"));
        assertTrue(RegionalStorageDataset.directorySyncSupported("Mac OS X"));
        assertTrue(RegionalStorageDataset.directorySyncSupported("Linux"));
    }

    @ParameterizedTest
    @CsvSource({"persistent,false", "hybrid,false", "wal,false", "persistent,true", "hybrid,true", "wal,true"})
    void importsColdLegacySnapshotsAndUncompactedJournalsWithoutChangingThem(String mode, boolean appendProfile)
            throws IOException {
        Path producer = directory.resolve("producer");
        String snapshotName = appendProfile ? FILE : FILE.replace(".json", "-snapshot.json");
        String journalName = FILE.replace(".json", ".wal");
        byte[] snapshot;
        byte[] journal;
        WalStorage<String, String> old = new WalStorage<>(producer.resolve(snapshotName), producer.resolve(journalName),
                TYPE, 3_600_000, WalDialect.AWS_CBOR);
        try {
            old.load();
            old.put("deleted", "must-not-return");
            old.put(ACCOUNT + "/lab-cd-1/item", "ambiguous");
            old.checkpoint();
            old.delete("deleted");
            old.put(ACCOUNT + "/us-west-2/item", "journal-only");
            old.put("111111111111/lab-cd-1/item", "other-account");
            snapshot = Files.readAllBytes(producer.resolve(snapshotName));
            journal = Files.readAllBytes(producer.resolve(journalName));
        } finally {
            old.shutdown();
        }
        Path sourceSnapshot = directory.resolve(snapshotName);
        Path sourceJournal = directory.resolve(journalName);
        Files.write(sourceSnapshot, snapshot);
        Files.write(sourceJournal, journal);
        StorageFactory factory = StorageFactories.open(directory, mode, ACCOUNT);
        WriteProfile profile = appendProfile ? WriteProfile.APPEND_HEAVY : WriteProfile.DEFAULT;
        try {
            RegionScopedStorage<String> east = new RegionScopedStorage<>(factory, RegionalStores.resolver("us-east-1"),
                    "appconfig", FILE, TYPE, profile);
            RegionScopedStorage<String> west = new RegionScopedStorage<>(factory, RegionalStores.resolver("us-west-2"),
                    "appconfig", FILE, TYPE, profile);
            assertEquals(Optional.of("ambiguous"), east.get("lab-cd-1/item"));
            assertTrue(east.get("deleted").isEmpty());
            assertEquals(Optional.of("journal-only"), west.get("item"));
            assertTrue(store(factory, "lab-cd-1").get("item").isEmpty());
            assertEquals(Optional.of("other-account"), east.readInAccount("111111111111", "us-east-1", "lab-cd-1/item"));
        } finally {
            factory.shutdownAll();
        }
        assertArrayEquals(snapshot, Files.readAllBytes(sourceSnapshot));
        assertArrayEquals(journal, Files.readAllBytes(sourceJournal));
    }

    private Path dataset() {
        return directory.resolve("regional-v2").resolve(StorageFactory.regionalToken(FILE));
    }

    private EmulatorConfig config(Path manifest) {
        EmulatorConfig config = StorageFactories.config(directory, ACCOUNT);
        when(config.storage().regionMigrationFile()).thenReturn(Optional.of(manifest.toString()));
        return config;
    }

    private Path writeMappings(List<RegionalStorageDataset.Mapping> mappings) throws IOException {
        Path path = directory.resolve("mappings.json");
        Files.writeString(path, JacksonConfig.jsonMapper().writeValueAsString(mappings));
        return path;
    }

    private static RegionalStorageDataset.Mapping mapping(String sourceRegion, String sourceKey,
                                                          String targetRegion, String targetKey) {
        return new RegionalStorageDataset.Mapping(FILE, ACCOUNT, sourceRegion, sourceKey, targetRegion, targetKey);
    }

    private static RegionScopedStorage<String> store(StorageFactory factory, String region) {
        return RegionalStores.store(factory, region, FILE);
    }

    private String readyGeneration() {
        return RegionalStorageDataset.readReceipt(dataset()).generation();
    }

    private List<String> generations() throws IOException {
        try (Stream<Path> children = Files.list(dataset())) {
            return children.filter(Files::isDirectory).map(child -> child.getFileName().toString()).toList();
        }
    }
}
