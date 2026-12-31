package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.dynamodb.DynamoDbPointInTimeRecovery.ItemChange;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.PointInTimeChange;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.testing.ManualClock;
import io.floci.aws.testing.MutableClock;
import io.floci.aws.testing.StartGate;
import io.floci.aws.testing.StorageTestBackends;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageBatch;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.zip.Deflater;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the history gives back once its changes are packed, and what happens to it while they are being packed. */
class DynamoDbPointInTimePackingTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String ACCOUNT = "000000000000";
    private static final String TABLE_KEY = "us-east-1::Items";
    private static final long NO_LIMIT = Long.MAX_VALUE;
    private static final BlockCompression GZIP = BlockCompression.gzip(Deflater.BEST_SPEED);

    private final MutableClock clock = new MutableClock();
    private final FailingStorage store = new FailingStorage();
    private final TableDefinition table = new TableDefinition("Items",
            List.of(new KeySchemaElement("pk", "HASH")), List.of(new AttributeDefinition("pk", "S")));
    private final Map<String, JsonNode> live = new ConcurrentHashMap<>();
    /** Runs on another thread while a block is packed, once. */
    private Runnable whilePacking;
    private int unpacked;
    /** Packs every change at once. */
    private final DynamoDbPointInTimeRecovery recovery = recovery(NO_LIMIT, 1);

    @BeforeEach
    void enable() {
        table.setPointInTimeRecoveryEnabled(true);
        table.setPointInTimeRecoveryStartDateTime(clock.instant());
    }

    @Test
    void writesOfOneMillisecondStayTogetherAcrossBlocks() {
        ManualClock oneTime = new ManualClock(Instant.parse("2026-02-15T10:00:00.123Z"));
        Instant time = oneTime.instant();
        // Two or three changes fill a block, so its end falls between writes to the same item.
        DynamoDbPointInTimeRecovery small = recovery(NO_LIMIT, 250, oneTime);
        JsonNode before = item("before");
        live.put("k", before);
        for (int i = 0; i < 9; i++) {
            small.recordItem(ACCOUNT, TABLE_KEY, table, "k", live.get("k"));
            live.put("k", item("write " + i));
        }

        assertTrue(1 < store.keys().size() && store.keys().size() < 9, () -> "entries: " + store.keys());
        assertEquals(List.of(before), itemsAt(small, time.minusMillis(1)));
        assertEquals(List.of(item("write 8")), itemsAt(small, time));
        assertEquals(List.of(new ItemChange(before, item("write 8"), time)), small.changesBetween(ACCOUNT, TABLE_KEY,
                live, time, time.plusMillis(1), (itemKey, read) -> read.get()));
    }

    @Test
    void writesAndRestoresGoOnWhileABlockIsPacked() {
        Instant start = clock.instant();
        clock.advance(Duration.ofSeconds(1));
        live.put("k", item("C"));
        List<List<JsonNode>> restored = new ArrayList<>();
        whilePacking = () -> {
            recovery.recordItem(ACCOUNT, TABLE_KEY, table, "other", null);
            restored.add(itemsAt(recovery, start));
        };

        recovery.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));
        restored.add(itemsAt(recovery, start));

        assertEquals(List.of(List.of(item("A")), List.of(item("A"))), restored);
        assertEquals(1, blocks());
        // Each write packs one block, also what the write in between left.
        recovery.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("C"));
        recovery.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("D"));
        assertEquals(3, blocks());
        assertEquals(List.of(item("A")), itemsAt(recovery, start));
    }

    @Test
    void aHistoryDroppedWhileABlockIsPackedStaysEmpty() {
        whilePacking = () -> recovery.drop(ACCOUNT, TABLE_KEY);

        recovery.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));

        assertEquals(Set.of(), store.keys());
    }

    /** The order of a reset: the store is wiped before the histories are cleared. */
    @Test
    void aBlockPackedDuringAResetIsNotStored() {
        whilePacking = () -> {
            recovery.suspendPacking();
            store.clear();
        };

        recovery.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));
        assertEquals(Set.of(), store.keys());
        recovery.clear();
        recovery.resumePacking();

        recovery.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("B"));
        assertEquals(1, blocks());
    }

    @Test
    void aBlockWhoseChangesExpireWhileItIsPackedIsNotStored() {
        table.setPointInTimeRecoveryRecoveryPeriodInDays(1);
        whilePacking = () -> {
            clock.advance(Duration.ofDays(2));
            recovery.recordItem(ACCOUNT, TABLE_KEY, table, "other", item("B"));
        };

        recovery.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));

        assertEquals(Set.of(TABLE_KEY + "#1"), store.keys());
        assertEquals(0, blocks());
        recovery.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("C"));
        assertEquals(1, blocks());
    }

    @Test
    void aWriteSucceedsWhenItsBlockCannotBePackedOrStored() {
        Instant start = clock.instant();
        clock.advance(Duration.ofSeconds(1));
        live.put("k", item("C"));
        whilePacking = () -> {
            throw new IllegalStateException("packing fails, as the test wants");
        };
        recovery.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));
        store.failBatches = true;
        recovery.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("B"));

        assertEquals(0, blocks());
        assertEquals(Set.of(TABLE_KEY + "#0", TABLE_KEY + "#1"), store.keys());
        assertEquals(List.of(item("A")), itemsAt(recovery, start));

        store.failBatches = false;
        recovery.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("C"));
        assertEquals(1, blocks());
        assertEquals(List.of(item("A")), itemsAt(recovery, start));
    }

    @Test
    void aBlockThatCannotBeSelectedFailsNoWriteAndIsPackedLater() {
        PointInTimeStore packing = new PointInTimeStore(store, ACCOUNT, false, GZIP, 1_000);
        PointInTimeHistory history = new PointInTimeHistory(ACCOUNT, TABLE_KEY);
        PointInTimeChange change = history.record(clock.instant(), "k".repeat(1_000), null);
        // Behind the back of the history, which still counts the long key.
        change.setItemKey("k");

        packing.packFullBlock(history);
        assertEquals(0, blocks());

        history.record(clock.instant(), "k".repeat(1_000), null);
        packing.packFullBlock(history);
        assertEquals(1, blocks());
    }

    @Test
    void theStartOfATrimmedHistorySurvivesItsPackingAndARestart() {
        long limit = 3 * PointInTimeHistory.CHANGE_OVERHEAD_BYTES;
        DynamoDbPointInTimeRecovery capped = recovery(limit, 1);
        for (int i = 0; i < 10; i++) {
            capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));
            clock.advance(Duration.ofSeconds(10));
        }
        assertEquals(store.keys().size(), blocks());

        Instant earliest = capped.window(ACCOUNT, TABLE_KEY, table).earliest();

        assertTrue(earliest.isAfter(table.getPointInTimeRecoveryStartDateTime()));
        assertEquals(earliest, recovery(limit, 1).window(ACCOUNT, TABLE_KEY, table).earliest());
    }

    /** Random writes under a limit that drops most of them, and a restart now and then. */
    @Test
    void everyTimeInTheWindowIsRestoredWhileOldBlocksAreDropped() {
        Random random = new Random(11);
        long limit = 40_000;
        DynamoDbPointInTimeRecovery capped = recovery(limit, 3000);
        TreeMap<Instant, Map<String, JsonNode>> states = new TreeMap<>();
        boolean trimmed = false;
        for (int i = 0; i < 1500; i++) {
            clock.advance(Duration.ofMillis(random.nextInt(3) * 700L));
            String key = "k" + random.nextInt(12);
            capped.recordItem(ACCOUNT, TABLE_KEY, table, key, live.get(key));
            if (random.nextInt(4) == 0) {
                live.remove(key);
            } else {
                live.put(key, item(key + Long.toHexString(random.nextLong()).repeat(random.nextInt(40))));
            }
            states.put(clock.instant(), new HashMap<>(live));
            if (i % 50 == 0) {
                if (i % 200 == 0) {
                    capped = recovery(limit, 3000);
                }
                Instant earliest = capped.window(ACCOUNT, TABLE_KEY, table).earliest();
                trimmed |= earliest.isAfter(table.getPointInTimeRecoveryStartDateTime());
                for (Map.Entry<Instant, Map<String, JsonNode>> state : states.tailMap(earliest, true).entrySet()) {
                    assertEquals(Set.copyOf(state.getValue().values()), Set.copyOf(itemsAt(capped, state.getKey())),
                            "write " + i + ", restored to " + state.getKey());
                }
            }
        }
        assertTrue(trimmed);
        assertTrue(0 < blocks());
    }

    @Test
    void aRestoreUnpacksOnlyTheBlocksItNeeds() {
        Instant start = clock.instant();
        for (int i = 0; i < 10; i++) {
            clock.advance(Duration.ofSeconds(1));
            recovery.recordItem(ACCOUNT, TABLE_KEY, table, "k" + i % 2, live.get("k" + i % 2));
            live.put("k" + i % 2, item("write " + i));
        }
        Instant end = clock.instant();

        unpacked = 0;
        assertEquals(List.of(), itemsAt(recovery, start));
        assertEquals(2, unpacked, "the first change of each item");
        unpacked = 0;
        assertEquals(Set.of(item("write 8"), item("write 9")), Set.copyOf(itemsAt(recovery, end)));
        assertEquals(0, unpacked, "no change after the end");
        assertEquals(List.of(), recovery.changesBetween(ACCOUNT, TABLE_KEY, live, end, end.plusSeconds(1),
                (itemKey, read) -> read.get()));
        assertEquals(0, unpacked, "no change from the end on");
    }

    @Test
    void writersOfOneTableLoseNoChanges() throws InterruptedException {
        int writes = 500;
        StartGate.Results<Map<Instant, JsonNode>> notes = StartGate.runConcurrently(8, writer -> {
            String key = "k" + writer;
            Map<Instant, JsonNode> own = new HashMap<>();
            for (int i = 0; i < writes; i++) {
                recovery.recordItem(ACCOUNT, TABLE_KEY, table, key, live.get(key));
                live.put(key, item(key + " write " + i));
                if (i % 50 == 0) {
                    own.put(clock.instant(), live.get(key));
                }
            }
            return own;
        });
        assertEquals(List.of(), notes.errors());

        DynamoDbPointInTimeRecovery restarted = recovery(NO_LIMIT, 1);
        assertTrue(0 < blocks());
        for (Map<Instant, JsonNode> own : notes.values()) {
            own.forEach((time, item) -> {
                assertTrue(itemsAt(recovery, time).contains(item));
                assertTrue(itemsAt(restarted, time).contains(item));
            });
        }
        assertEquals(List.of(), itemsAt(restarted, table.getPointInTimeRecoveryStartDateTime().minusMillis(1)));
    }

    @Test
    void theItemsOfATransactionArePackedOnceAllAreWritten() {
        for (String key : List.of("a", "b", "c")) {
            recovery.record(ACCOUNT, TABLE_KEY, table, key, null);
            live.put(key, item(key));
        }
        assertEquals(0, blocks());

        recovery.pack(ACCOUNT, TABLE_KEY, table);

        assertEquals(1, blocks());
    }

    @Test
    void aBlockLargerThanItsChangesIsTrimmedToo() {
        // Random binary data: DynamoDB counts its bytes, the packed Base64 text takes about 3% more.
        byte[] binary = new byte[340_000];
        new Random(17).nextBytes(binary);
        ObjectNode old = (ObjectNode) item("");
        old.putObject("value").put("B", Base64.getEncoder().encodeToString(binary));
        long limit = 1024 * 1024;
        assertTrue(3 * (PointInTimeHistory.CHANGE_OVERHEAD_BYTES + DynamoDbItemSize.calculateItemSize(old)) < limit);
        DynamoDbPointInTimeRecovery capped = recovery(limit, PackedJson.BLOCK_BYTES);

        for (int i = 0; i < 3; i++) {
            capped.recordItem(ACCOUNT, TABLE_KEY, table, "k" + i, old);
        }

        assertEquals(2, blocks(), "three blocks are over the limit");
    }

    @Test
    void theKeysOfNewItemsFillABlock() {
        DynamoDbPointInTimeRecovery large = recovery(NO_LIMIT, 3000);
        String longKey = "k".repeat(1500);

        large.recordItem(ACCOUNT, TABLE_KEY, table, longKey + 1, null);
        assertEquals(0, blocks());
        large.recordItem(ACCOUNT, TABLE_KEY, table, longKey + 2, null);

        assertEquals(1, blocks());
    }

    @ParameterizedTest
    @ValueSource(strings = {"memory", "persistent", "hybrid", "wal"})
    void aPackedHistoryIsReadBackInEveryStorageMode(String mode, @TempDir Path folder) {
        StorageBackend<String, PointInTimeChange> written = backend(mode, folder);
        DynamoDbPointInTimeRecovery writer = recovery(written, mode.equals("persistent"), 250);
        Map<Instant, JsonNode> notes = new HashMap<>();
        for (int i = 0; i < 20; i++) {
            writer.recordItem(ACCOUNT, TABLE_KEY, table, "k", live.get("k"));
            live.put("k", item("write " + i));
            notes.put(clock.instant(), live.get("k"));
        }
        assertTrue(written.keys().size() < 10, () -> "entries: " + written.keys());
        StorageTestBackends.close(written);

        StorageBackend<String, PointInTimeChange> read = mode.equals("memory") ? written : backend(mode, folder);
        DynamoDbPointInTimeRecovery restarted = recovery(read, mode.equals("persistent"), 250);

        assertEquals(20, notes.size());
        notes.forEach((time, item) -> assertEquals(List.of(item), itemsAt(restarted, time)));
        StorageTestBackends.close(read);
    }

    private static StorageBackend<String, PointInTimeChange> backend(String mode, Path folder) {
        StorageBackend<String, PointInTimeChange> backend = StorageTestBackends.create(mode,
                folder.resolve("history.json"), folder.resolve("history.wal"), new TypeReference<>() {}, 60_000);
        backend.load();
        return backend;
    }

    private DynamoDbPointInTimeRecovery recovery(StorageBackend<String, PointInTimeChange> backend,
                                                 boolean persistent, int blockBytes) {
        return new DynamoDbPointInTimeRecovery(new PointInTimeStore(backend, ACCOUNT, persistent, GZIP, blockBytes),
                Duration.ofMinutes(5), NO_LIMIT, clock);
    }

    private DynamoDbPointInTimeRecovery recovery(long maxHistoryBytes, int blockBytes) {
        return recovery(maxHistoryBytes, blockBytes, clock);
    }

    private DynamoDbPointInTimeRecovery recovery(long maxHistoryBytes, int blockBytes, Clock clock) {
        PointInTimeStore packing = new PointInTimeStore(store, ACCOUNT, false,
                new BlockCompression() {
                    @Override
                    public OutputStream compress(OutputStream block) throws IOException {
                        Runnable meanwhile = whilePacking;
                        whilePacking = null;
                        if (meanwhile != null) {
                            CompletableFuture.runAsync(meanwhile).orTimeout(10, TimeUnit.SECONDS).join();
                        }
                        return GZIP.compress(block);
                    }

                    @Override
                    public InputStream decompress(InputStream block) throws IOException {
                        byte[] json = GZIP.decompress(block).readAllBytes();
                        // Changes are objects, the item keys that a block keeps apart are strings.
                        if (json[0] == '{') {
                            unpacked++;
                        }
                        return new ByteArrayInputStream(json);
                    }
                }, blockBytes);
        return new DynamoDbPointInTimeRecovery(packing, Duration.ofMinutes(5), maxHistoryBytes, clock);
    }

    private List<JsonNode> itemsAt(DynamoDbPointInTimeRecovery from, Instant time) {
        return from.itemsAt(ACCOUNT, TABLE_KEY, live, time, (itemKey, read) -> read.get());
    }

    private long blocks() {
        return store.keys().stream().filter(key -> store.get(key).orElseThrow().getBlock() != null).count();
    }

    private static JsonNode item(String value) {
        ObjectNode item = MAPPER.createObjectNode();
        item.putObject("pk").put("S", "k");
        item.putObject("v").put("S", value);
        return item;
    }

    private static final class FailingStorage extends InMemoryStorage<String, PointInTimeChange> {
        private boolean failBatches;

        @Override
        public synchronized void apply(StorageBatch<String, PointInTimeChange> batch) {
            if (failBatches) {
                throw new IllegalStateException("the store fails, as the test wants");
            }
            super.apply(batch);
        }
    }
}
