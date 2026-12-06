package io.floci.aws.core.storage;

import io.floci.aws.core.common.RegionResolver;
import io.floci.core.storage.HybridStorage;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.PersistentStorage;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageBatch;
import io.floci.core.storage.WalDialect;
import io.floci.core.storage.WalStorage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import tools.jackson.core.type.TypeReference;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** {@link StorageBackend#apply} as every core backend and scoping decorator implements it. */
class StorageBackendApplyContractTest {

    private static final TypeReference<Map<String, Integer>> TYPE = new TypeReference<>() {};
    private static final String ACCOUNT = "111111111111";

    /** A backend under test: the raw store it writes to, and the view the test applies batches through. */
    enum Kind {
        MEMORY(false, true), PERSISTENT(true, true), HYBRID(true, true), WAL(true, true),
        ACCOUNT_OVER_MEMORY(false, true), ACCOUNT_OVER_WAL(true, true),
        REGION_OVER_ACCOUNT_OVER_PERSISTENT(true, true);

        final boolean persistent;
        final boolean combinedBatches;

        Kind(boolean persistent, boolean combinedBatches) {
            this.persistent = persistent;
            this.combinedBatches = combinedBatches;
        }
    }

    @TempDir
    Path directory;

    private final List<StorageBackend<String, Integer>> opened = new ArrayList<>();

    @AfterEach
    void close() {
        opened.forEach(StorageBackendApplyContractTest::shutdown);
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void putsAndDeletesAreVisibleTogether(Kind kind) {
        StorageBackend<String, Integer> store = open(kind);
        store.putAllAtomically(Map.of("a", 1, "b", 2, "c", 3));
        if (kind.combinedBatches) {
            store.apply(StorageBatch.of(Map.of("d", 4, "a", 10), Set.of("b", "c")));
            assertEquals(Map.of("a", 10, "d", 4), contents(store));
        } else {
            // The WAL has no record holding both halves, so the batch is refused before anything changes.
            assertThrows(UnsupportedOperationException.class,
                    () -> store.apply(StorageBatch.of(Map.of("d", 4), Set.of("b"))));
            assertEquals(Map.of("a", 1, "b", 2, "c", 3), contents(store));
        }
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void deletesRunBeforePuts(Kind kind) {
        StorageBackend<String, Integer> store = open(kind);
        store.putAllAtomically(Map.of("a", 1));
        if (kind.combinedBatches) {
            store.apply(StorageBatch.of(Map.of("a", 2), Set.of("a")));
            assertEquals(Map.of("a", 2), contents(store));
        } else {
            assertThrows(UnsupportedOperationException.class,
                    () -> store.apply(StorageBatch.of(Map.of("a", 2), Set.of("a"))));
            assertEquals(Map.of("a", 1), contents(store));
        }
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void anEmptyBatchChangesNothing(Kind kind) throws Exception {
        StorageBackend<String, Integer> store = open(kind);
        store.putAllAtomically(Map.of("a", 1));
        Map<Path, byte[]> files = files();

        store.apply(StorageBatch.of(Map.of(), Set.of()));
        store.putAllAtomically(Map.of());
        store.deleteAllAtomically(Set.of());

        assertEquals(Map.of("a", 1), contents(store));
        Map<Path, byte[]> after = files();
        assertEquals(files.keySet(), after.keySet());
        files.forEach((file, bytes) -> assertArrayEquals(bytes, after.get(file), file.toString()));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aReloadSeesWhatApplyCommitted(Kind kind) {
        StorageBackend<String, Integer> store = open(kind);
        store.apply(StorageBatch.puts(Map.of("a", 1, "b", 2, "c", 3)));
        store.apply(StorageBatch.deletes(Set.of("b")));
        if (kind.combinedBatches) {
            store.apply(StorageBatch.of(Map.of("d", 4), Set.of("c")));
        }
        Map<String, Integer> expected = kind.combinedBatches ? Map.of("a", 1, "d", 4) : Map.of("a", 1, "c", 3);
        assertEquals(expected, contents(store));
        if (!kind.persistent) {
            return;
        }
        if (kind == Kind.HYBRID) {
            // Hybrid keeps its asynchronous durability: the batch reaches disk on the next flush.
            store.flush();
        }
        // Persistent and WAL commit before apply returns, so a reader of the files needs no flush.
        assertEquals(expected, reopenedContents(kind));
    }

    /** The legacy names reach the raw backend's {@code apply}, through every view, prefixed as the view stores. */
    @ParameterizedTest
    @EnumSource(Kind.class)
    void legacyNamesReachApply(Kind kind) {
        StorageBackend<String, Integer> loaded = raw(kind);
        loaded.load();
        opened.add(loaded);
        StorageBackend<String, Integer> raw = spy(loaded);
        StorageBackend<String, Integer> store = view(kind, raw);
        Map<String, Integer> puts = Map.of("a", 1, "b", 2);

        store.putAllAtomically(puts);
        store.deleteAllAtomically(Set.of("a"));

        String prefix = switch (kind) {
            case ACCOUNT_OVER_MEMORY, ACCOUNT_OVER_WAL -> ACCOUNT + "/";
            case REGION_OVER_ACCOUNT_OVER_PERSISTENT -> ACCOUNT + "/us-east-1/";
            default -> "";
        };
        verify(raw).apply(StorageBatch.puts(Map.of(prefix + "a", 1, prefix + "b", 2)));
        // In the default Region a Region view also drops the key's regionless copy, as delete does.
        Set<String> deletes = kind == Kind.REGION_OVER_ACCOUNT_OVER_PERSISTENT
                ? Set.of(prefix + "a", ACCOUNT + "/a") : Set.of(prefix + "a");
        verify(raw).apply(StorageBatch.deletes(deletes));
        assertEquals(Map.of("b", 2), contents(store));
    }

    @Test
    void decoratorsPrefixBothHalvesIntoOneDelegateBatch() {
        InMemoryStorage<String, Integer> raw = spy(new InMemoryStorage<>());
        raw.put(ACCOUNT + "/us-east-1/gone", 1);
        RegionScopedStorage<Integer> store = new RegionScopedStorage<>(
                new AccountAwareStorageBackend<>(raw, null, ACCOUNT), regions("us-east-1"));

        store.apply(StorageBatch.of(Map.of("kept", 2), Set.of("gone")));

        verify(raw).apply(StorageBatch.of(Map.of(ACCOUNT + "/us-east-1/kept", 2),
                Set.of(ACCOUNT + "/us-east-1/gone", ACCOUNT + "/gone")));
        assertEquals(Set.of(ACCOUNT + "/us-east-1/kept"), raw.keys());
    }

    @Test
    void aRegionBatchDropsRegionlessCopiesAsPutAndDeleteDo() {
        InMemoryStorage<String, Integer> raw = new InMemoryStorage<>();
        raw.put("legacy", 1);
        raw.put("legacy-deleted", 2);
        raw.put("us-west-2/elsewhere", 3);
        RegionScopedStorage<Integer> east = new RegionScopedStorage<>(raw, regions("us-east-1"));

        east.apply(StorageBatch.of(Map.of("legacy", 10, "fresh", 4), Set.of("legacy-deleted")));

        assertEquals(Map.of("us-east-1/legacy", 10, "us-east-1/fresh", 4, "us-west-2/elsewhere", 3),
                contents(raw));
        assertEquals(Optional.of(10), east.get("legacy"));
        assertTrue(east.get("legacy-deleted").isEmpty());

        // Outside the default Region a regionless key is not this Region's, so it stays.
        raw.put("legacy", 1);
        RegionScopedStorage<Integer> west = new RegionScopedStorage<>(raw, regions("us-west-2"));
        west.apply(StorageBatch.of(Map.of("legacy", 20), Set.of("elsewhere")));
        assertEquals(Optional.of(1), raw.get("legacy"));
        assertEquals(Optional.of(20), raw.get("us-west-2/legacy"));
        assertFalse(raw.get("us-west-2/elsewhere").isPresent());
    }

    @Test
    void theBatchCopiesItsHalvesAndRejectsNulls() {
        Map<String, Integer> puts = new HashMap<>(Map.of("a", 1));
        Set<String> deletes = new HashSet<>(Set.of("b"));
        StorageBatch<String, Integer> batch = StorageBatch.of(puts, deletes);
        puts.put("c", 3);
        deletes.add("d");

        assertEquals(Map.of("a", 1), batch.puts());
        assertEquals(Set.of("b"), batch.deletes());
        assertThrows(UnsupportedOperationException.class, () -> batch.puts().put("e", 5));
        assertThrows(UnsupportedOperationException.class, () -> batch.deletes().add("e"));
        LinkedHashMap<String, Integer> ordered = new LinkedHashMap<>();
        for (int i = 20; i > 0; i--) {
            ordered.put("k" + i, i);
        }
        assertEquals(List.copyOf(ordered.keySet()), List.copyOf(StorageBatch.puts(ordered).puts().keySet()));
        List<String> deleteOrder = List.of("z", "a", "m", "b");
        assertEquals(deleteOrder, List.copyOf(StorageBatch.<String, Integer>deletes(deleteOrder).deletes()));
        assertFalse(batch.isEmpty());
        assertTrue(StorageBatch.<String, Integer>deletes(List.of()).isEmpty());
        assertEquals(Set.of("x"), StorageBatch.<String, Integer>deletes(List.of("x", "x")).deletes());
        HashMap<String, Integer> withNull = new HashMap<>();
        withNull.put("a", null);
        assertThrows(NullPointerException.class, () -> StorageBatch.puts(withNull));
        assertThrows(NullPointerException.class, () -> StorageBatch.of(null, Set.of()));
        assertThrows(NullPointerException.class, () -> StorageBatch.of(Map.of(), null));
        HashSet<String> nullKey = new HashSet<>();
        nullKey.add(null);
        assertThrows(NullPointerException.class, () -> StorageBatch.<String, Integer>deletes(nullKey));
    }

    @Test
    void aBackendWithoutBatchesRefusesTheLegacyNamesToo() {
        StorageBackend<String, Integer> plain = new StorageBackend<>() {
            @Override public void put(String key, Integer value) { }
            @Override public Optional<Integer> get(String key) { return Optional.empty(); }
            @Override public void delete(String key) { }
            @Override public List<Integer> scan(Predicate<String> keyFilter) { return new ArrayList<>(); }
            @Override public Set<String> keys() { return Set.of(); }
            @Override public void flush() { }
            @Override public void load() { }
            @Override public void clear() { }
        };

        assertEquals("Atomic batches are not supported by this backend", assertThrows(
                UnsupportedOperationException.class, () -> plain.putAllAtomically(Map.of("a", 1))).getMessage());
        assertEquals("Atomic deletions are not supported by this backend", assertThrows(
                UnsupportedOperationException.class, () -> plain.deleteAllAtomically(Set.of("a"))).getMessage());
    }

    private StorageBackend<String, Integer> open(Kind kind) {
        StorageBackend<String, Integer> raw = raw(kind);
        raw.load();
        opened.add(raw);
        return view(kind, raw);
    }

    private static StorageBackend<String, Integer> view(Kind kind, StorageBackend<String, Integer> raw) {
        return switch (kind) {
            case ACCOUNT_OVER_MEMORY, ACCOUNT_OVER_WAL -> new AccountAwareStorageBackend<>(raw, null, ACCOUNT);
            case REGION_OVER_ACCOUNT_OVER_PERSISTENT -> new RegionScopedStorage<>(
                    new AccountAwareStorageBackend<>(raw, null, ACCOUNT), regions("us-east-1"));
            default -> raw;
        };
    }

    private StorageBackend<String, Integer> raw(Kind kind) {
        Path json = directory.resolve("data.json");
        return switch (kind) {
            case MEMORY, ACCOUNT_OVER_MEMORY -> new InMemoryStorage<>();
            case PERSISTENT, REGION_OVER_ACCOUNT_OVER_PERSISTENT -> new PersistentStorage<>(json, TYPE);
            case HYBRID -> new HybridStorage<>(json, TYPE, Long.MAX_VALUE);
            case WAL, ACCOUNT_OVER_WAL -> new WalStorage<>(json, directory.resolve("data.wal"), TYPE, Long.MAX_VALUE, WalDialect.AWS_CBOR);
        };
    }

    /**
     * The contents the files hold, read without writing to them and seen through the same view as
     * {@code kind}'s: the WAL's snapshot with its log replayed, or the JSON file the others write.
     */
    private Map<String, Integer> reopenedContents(Kind kind) {
        Path json = directory.resolve("data.json");
        Map<String, Integer> stored;
        if (kind == Kind.WAL || kind == Kind.ACCOUNT_OVER_WAL) {
            stored = WalStorage.readContents(json, directory.resolve("data.wal"), TYPE, WalDialect.AWS_CBOR);
        } else {
            PersistentStorage<String, Integer> reader = new PersistentStorage<>(json, TYPE);
            reader.load();
            stored = contents(reader);
        }
        InMemoryStorage<String, Integer> raw = new InMemoryStorage<>();
        raw.putAll(stored);
        return contents(view(kind, raw));
    }

    private static Map<String, Integer> contents(StorageBackend<String, Integer> store) {
        Map<String, Integer> contents = new HashMap<>();
        for (String key : store.keys()) {
            store.get(key).ifPresent(value -> contents.put(key, value));
        }
        return contents;
    }

    private Map<Path, byte[]> files() throws Exception {
        Map<Path, byte[]> files = new HashMap<>();
        try (Stream<Path> paths = Files.list(directory)) {
            for (Path file : paths.toList()) {
                files.put(file.getFileName(), Files.readAllBytes(file));
            }
        }
        return files;
    }

    private static RegionResolver regions(String region) {
        RegionResolver regions = mock(RegionResolver.class);
        when(regions.getDefaultRegion()).thenReturn("us-east-1");
        when(regions.getRegion()).thenReturn(region);
        return regions;
    }

    private static void shutdown(StorageBackend<String, Integer> store) {
        if (store instanceof WalStorage<String, Integer> wal) {
            wal.shutdown();
        } else if (store instanceof HybridStorage<String, Integer> hybrid) {
            hybrid.shutdown();
        }
    }
}
