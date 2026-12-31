package io.floci.aws.core.storage;

import io.floci.aws.core.common.RequestContext;
import io.floci.aws.testing.StorageFactories;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageBatch;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.type.TypeReference;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RegionScopedStorageTest {
    @TempDir
    Path directory;

    @ParameterizedTest
    @ValueSource(strings = {"memory", "persistent", "hybrid", "wal"})
    void legacyKeysAndScopedKeysCannotEscapeTheirRegion(String mode) {
        StorageFactory factory = StorageFactories.open(directory, mode, "000000000000");
        try {
            StorageBackend<String, String> legacy = factory.create(
                    "appconfig", "records.json", new TypeReference<>() {});
            legacy.put("existing", "legacy");
            legacy.put("untouched", "older-record");
            RegionScopedStorage<String> east = store(factory, "us-east-1");
            RegionScopedStorage<String> west = store(factory, "us-west-2");
            assertEquals(Optional.of("legacy"), east.get("existing"));
            assertEquals(Optional.empty(), west.get("existing"));
            east.put("existing", "east");
            west.put("existing", "west");

            assertEquals(Optional.of("legacy"), legacy.get("existing"));
            assertEquals(Optional.of("east"), east.get("existing"));
            assertEquals(Optional.of("west"), west.get("existing"));
            assertEquals(Set.of("existing", "untouched"), east.keys());
            assertEquals(Set.of("existing"), west.keys());
            assertEquals(List.of("west"), west.scan(key -> key.equals("existing")));
            List<String> selected = west.scan(key -> true);
            selected.clear();
            assertEquals(List.of("west"), west.scan(key -> true));

            // A key naming another Region is a key of this one: it never reaches that Region's record.
            assertEquals(Optional.empty(), east.get("us-west-2/existing"));
            east.delete("us-west-2/existing");
            east.put("us-west-2/existing", "east-named-west");
            assertEquals(Optional.of("east-named-west"), east.get("us-west-2/existing"));
            assertEquals(Set.of("existing", "untouched", "us-west-2/existing"), east.keys());
            assertEquals(Optional.of("west"), west.get("existing"));
            assertEquals(Set.of("existing"), west.keys());
            east.clear();
            assertEquals(Set.of(), east.keys());
            assertEquals(Optional.of("west"), west.get("existing"));
        } finally {
            factory.shutdownAll();
        }
    }

    /**
     * A key may hold a slash, as a Glue name may, a Region and a slash at its start included. A label shaped
     * like a Region that no partition admits ({@code my-cd-1}) is part of the key.
     */
    @ParameterizedTest
    @ValueSource(strings = {"memory", "persistent", "hybrid", "wal"})
    void aKeyWithASlashThatIsNotARegionStaysInItsRegion(String mode) {
        StorageFactory factory = StorageFactories.open(directory, mode, "000000000000");
        try {
            StorageBackend<String, String> legacy = factory.create(
                    "appconfig", "records.json", new TypeReference<>() {});
            legacy.put("older/record", "legacy");
            RegionScopedStorage<String> east = store(factory, "us-east-1");
            RegionScopedStorage<String> west = store(factory, "us-west-2");

            west.put("sales/2024:orders", "west");
            west.put("my-cd-1/plan", "west-plan");

            assertEquals(Optional.of("west"), west.get("sales/2024:orders"));
            assertEquals(Optional.of("west-plan"), west.get("my-cd-1/plan"));
            assertEquals(Optional.empty(), east.get("sales/2024:orders"));
            assertEquals(Set.of("sales/2024:orders", "my-cd-1/plan"), west.keys());
            assertEquals(Optional.of("legacy"), east.get("older/record"));
            assertEquals(Set.of("older/record"), east.keys());
            assertEquals(Optional.empty(), west.get("older/record"));

            west.put("eu-west-1/plan", "west-named-eu");
            east.put("us-east-1/plan", "east-named-east");
            assertEquals(Optional.of("west-named-eu"), west.get("eu-west-1/plan"));
            assertEquals(Optional.of("east-named-east"), east.get("us-east-1/plan"));
            assertEquals(Optional.empty(), east.get("eu-west-1/plan"));
            assertEquals(Optional.empty(), west.get("us-east-1/plan"));
            assertEquals(Set.of("sales/2024:orders", "my-cd-1/plan", "eu-west-1/plan"), west.keys());
            assertEquals(Set.of("older/record", "us-east-1/plan"), east.keys());
            east.delete("us-east-1/plan");
            assertEquals(Optional.empty(), east.get("us-east-1/plan"));
            assertEquals(Optional.of("legacy"), east.get("older/record"));
        } finally {
            factory.shutdownAll();
        }
    }

    /**
     * A matching deletion acts in the request's Region only, in one commit; in the default Region it takes
     * the regionless keys too.
     */
    @ParameterizedTest
    @ValueSource(strings = {"memory", "persistent", "hybrid", "wal"})
    void matchingDeletionsStayInTheirRegion(String mode) {
        StorageFactory factory = StorageFactories.open(directory, mode, "000000000000");
        try {
            StorageBackend<String, String> legacy = factory.create(
                    "appconfig", "records.json", new TypeReference<>() {});
            legacy.put("older", "db");
            RegionScopedStorage<String> east = store(factory, "us-east-1");
            RegionScopedStorage<String> west = store(factory, "us-west-2");
            east.put("a", "db");
            east.put("kept", "other");
            west.put("a", "db");

            StorageOperations.deleteMatchingAtomically(west, "db"::equals);

            assertEquals(Set.of(), west.keys());
            assertEquals(Set.of("a", "kept", "older"), east.keys());

            StorageOperations.deleteMatchingAtomically(east, "db"::equals);

            assertEquals(Set.of("kept"), east.keys());
            assertEquals(Set.of("older"), legacy.keys(), "the migration input is retained as a backup");
        } finally {
            factory.shutdownAll();
        }
    }

    /**
     * A scan of every Region gives each of the request's account's values with the Region whose view holds it and its
     * key there, a regionless one the default Region's, whatever the request's Region, and no other account's.
     */
    @ParameterizedTest
    @ValueSource(strings = {"memory", "persistent", "hybrid", "wal"})
    void aScanOfEveryRegionGivesEachValueTheRegionHoldingIt(String mode) {
        StorageFactory factory = StorageFactories.open(directory, mode, "000000000000");
        try {
            AccountAwareStorageBackend<String> legacy = factory.create(
                    "appconfig", "records.json", new TypeReference<>() {});
            legacy.put("older", "regionless");
            legacy.putForAccount("111111111111", "us-west-2/app", "another-account");
            store(factory, "us-west-2").put("app", "west");
            store(factory, "eu-west-1").put("app", "eu");
            store(factory, "eu-west-1").put("my-cd-1/plan", "eu-plan");

            assertEquals(Set.of(
                    new RegionScopedStorage.RegionEntry<>("us-east-1", "older", "regionless"),
                    new RegionScopedStorage.RegionEntry<>("us-west-2", "app", "west"),
                    new RegionScopedStorage.RegionEntry<>("eu-west-1", "app", "eu"),
                    new RegionScopedStorage.RegionEntry<>("eu-west-1", "my-cd-1/plan", "eu-plan")),
                    Set.copyOf(store(factory, "us-west-2").scanEveryRegion()));
        } finally {
            factory.shutdownAll();
        }
    }

    @Test
    void aReadInAnAccountAndRegionFindsItsKeyInPlace() {
        InMemoryStorage<String, String> raw = new InMemoryStorage<>();
        raw.put("111111111111/" + key("us-west-2", "app"), "west");
        raw.put("111111111111/" + key("us-east-1", "older"), "imported-legacy");
        Set<String> before = Set.copyOf(raw.keys());
        RegionScopedStorage<String> east = RegionScopedStorage.versioned(
                new AccountAwareStorageBackend<>(raw, null, "000000000000"), RegionalStores.resolver("us-east-1"));
        assertEquals(Optional.of("west"), east.readInAccount("111111111111", "us-west-2", "app"));
        assertEquals(Optional.empty(), east.readInAccount("222222222222", "us-west-2", "app"));
        assertEquals(Optional.empty(), east.readInAccount("111111111111", "us-east-1", "app"));
        assertEquals(Optional.of("imported-legacy"), east.readInAccount("111111111111", "us-east-1", "older"));
        assertEquals(before, raw.keys());
    }

    @Test
    void aRejectedBatchChangesNoVersionedEntry() {
        InMemoryStorage<String, String> raw = new InMemoryStorage<>() {
            @Override
            public synchronized void apply(StorageBatch<String, String> batch) {
                if (!batch.puts().isEmpty() && !batch.deletes().isEmpty()) {
                    throw new UnsupportedOperationException("puts and deletes together");
                }
                super.apply(batch);
            }
        };
        raw.put(key("us-east-1", "oldest"), "original");
        RegionScopedStorage<String> east = RegionScopedStorage.versioned(raw, RegionalStores.resolver("us-east-1"));
        assertThrows(UnsupportedOperationException.class,
                () -> east.apply(StorageBatch.of(Map.of("fresh", "new"), Set.of("oldest"))));
        assertEquals(Set.of(key("us-east-1", "oldest")), raw.keys());
        assertEquals(Optional.of("original"), east.get("oldest"));
    }

    @Test
    void aDeleteOfAnImportedRecordCannotResurrectItAfterRestart() {
        StorageFactory factory = StorageFactories.open(directory, "persistent", "000000000000");
        try {
            AccountAwareStorageBackend<String> legacy = factory.create(
                    "appconfig", "records.json", new TypeReference<>() {});
            legacy.put("oldest", "before-regions");
            RegionScopedStorage<String> east = store(factory, "us-east-1");
            assertEquals(Optional.of("before-regions"), east.get("oldest"));
            east.delete("oldest");
            assertEquals(Optional.of("before-regions"), legacy.get("oldest"));
        } finally {
            factory.shutdownAll();
        }
        StorageFactory restarted = StorageFactories.open(directory, "persistent", "000000000000");
        try {
            assertEquals(Optional.empty(), store(restarted, "us-east-1").get("oldest"));
        } finally {
            restarted.shutdownAll();
        }
    }

    @Test
    void aDeleteInOneAccountAndRegionLeavesTheOtherOwners() {
        InMemoryStorage<String, String> raw = new InMemoryStorage<>();
        raw.put("000000000000/" + key("us-east-1", "oldest"), "default");
        raw.put("111111111111/" + key("us-east-1", "oldest"), "other-account");
        AccountAwareStorageBackend<String> accounts = new AccountAwareStorageBackend<>(raw, null, "000000000000");
        RegionScopedStorage.versioned(accounts, RegionalStores.resolver("us-west-2")).delete("oldest");
        assertEquals(2, raw.keys().size());
        RequestContext request = new RequestContext();
        request.setAccountId("111111111111");
        @SuppressWarnings("unchecked")
        Instance<RequestContext> context = mock(Instance.class);
        when(context.get()).thenReturn(request);
        RegionScopedStorage.versioned(new AccountAwareStorageBackend<>(raw, context, "000000000000"),
                RegionalStores.resolver("us-east-1")).delete("oldest");
        assertEquals(Set.of("000000000000/" + key("us-east-1", "oldest")), raw.keys());
        RegionScopedStorage.versioned(accounts, RegionalStores.resolver("us-east-1")).delete("oldest");
        assertEquals(Set.of(), raw.keys());
    }

    private static String key(String region, String key) {
        return VersionedRegionKeys.INSTANCE.prefix(region) + key;
    }

    private static RegionScopedStorage<String> store(StorageFactory factory, String region) {
        return RegionalStores.store(factory, region, "records.json");
    }


}
