package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.dynamodb.DynamoDbPointInTimeRecovery.ItemChange;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.PointInTimeChange;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.testing.MutableClock;
import io.floci.aws.testing.RandomText;
import io.floci.aws.testing.StorageFactories;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageBatch;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.Deflater;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DynamoDbPointInTimeRecoveryTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String ACCOUNT = "000000000000";
    private static final String TABLE_KEY = "us-east-1::Items";

    private final MutableClock clock = new MutableClock();
    private final StorageBackend<String, PointInTimeChange> store = new InMemoryStorage<>();
    private final DynamoDbPointInTimeRecovery recovery =
            new DynamoDbPointInTimeRecovery(store, ACCOUNT, Duration.ofMinutes(5),
                    DynamoDbPointInTimeRecovery.DEFAULT_MAX_HISTORY_BYTES, false, clock);
    private final TableDefinition table = new TableDefinition("Items",
            List.of(new KeySchemaElement("pk", "HASH")), List.of(new AttributeDefinition("pk", "S")));
    private final Map<String, JsonNode> live = new ConcurrentHashMap<>();

    @Test
    void recordItemCapsTheDefaultHistory() {
        table.setPointInTimeRecoveryEnabled(true);
        table.setPointInTimeRecoveryStartDateTime(clock.instant());
        JsonNode large = largeItem();
        for (int i = 0; i < 100; i++) {
            recovery.recordItem(ACCOUNT, TABLE_KEY, table, "k", large);
        }

        assertTrue(store.keys().size() < 100, "stored changes: " + store.keys().size());
    }

    @Test
    void recordItemDropsChangesWhoseHistoryExceedsTheConfiguredSize() {
        table.setPointInTimeRecoveryEnabled(true);
        table.setPointInTimeRecoveryStartDateTime(clock.instant());
        DynamoDbPointInTimeRecovery capped = cappedRecovery(store, 2);
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));
        Instant firstWrite = store.get(TABLE_KEY + "#0").orElseThrow().getTime();
        clock.advance(Duration.ofSeconds(1));
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));
        clock.advance(Duration.ofSeconds(1));
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));

        assertEquals(Set.of(TABLE_KEY + "#1", TABLE_KEY + "#2"), store.keys());
        assertEquals(secondAfter(firstWrite), capped.window(ACCOUNT, TABLE_KEY, table).earliest());
    }

    @Test
    void itemsAtRestoresFromTheEarliestTimeLeftAfterHistoryWasDropped() {
        table.setPointInTimeRecoveryEnabled(true);
        table.setPointInTimeRecoveryStartDateTime(clock.instant());
        DynamoDbPointInTimeRecovery capped = cappedRecovery(store, 2);
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", null);
        Instant firstWrite = store.get(TABLE_KEY + "#0").orElseThrow().getTime();
        live.put("k", item("A"));
        clock.advance(Duration.ofSeconds(1));
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));
        live.put("k", item("B"));
        clock.advance(Duration.ofSeconds(1));
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("B"));
        live.put("k", item("C"));

        Instant earliest = secondAfter(firstWrite);
        assertEquals(earliest, capped.window(ACCOUNT, TABLE_KEY, table).earliest());
        assertEquals(List.of(item("A")), capped.itemsAt(ACCOUNT, TABLE_KEY, live, earliest,
                (itemKey, read) -> read.get()));
    }

    @Test
    void droppedHistoryEarliestTimeSurvivesAReload() {
        table.setPointInTimeRecoveryEnabled(true);
        table.setPointInTimeRecoveryStartDateTime(clock.instant());
        DynamoDbPointInTimeRecovery capped = cappedRecovery(store, 2);
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", null);
        Instant firstWrite = store.get(TABLE_KEY + "#0").orElseThrow().getTime();
        clock.advance(Duration.ofSeconds(1));
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));
        clock.advance(Duration.ofSeconds(1));
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("B"));

        DynamoDbPointInTimeRecovery reloaded = cappedRecovery(store, 2);

        assertEquals(Set.of(TABLE_KEY + "#1", TABLE_KEY + "#2"), store.keys());
        assertEquals(secondAfter(firstWrite), reloaded.window(ACCOUNT, TABLE_KEY, table).earliest());
    }

    @Test
    void reloadingHistoryOverTheConfiguredSizeDropsTheOldestChanges() {
        table.setPointInTimeRecoveryEnabled(true);
        table.setPointInTimeRecoveryStartDateTime(clock.instant());
        for (int i = 0; i < 5; i++) {
            recovery.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));
            clock.advance(Duration.ofSeconds(1));
        }
        Instant thirdWrite = store.get(TABLE_KEY + "#2").orElseThrow().getTime();
        clock.advance(Duration.ofSeconds(1));

        DynamoDbPointInTimeRecovery capped = cappedRecovery(store, 2);

        assertEquals(Set.of(TABLE_KEY + "#3", TABLE_KEY + "#4"), store.keys());
        assertEquals(secondAfter(thirdWrite), capped.window(ACCOUNT, TABLE_KEY, table).earliest());
    }

    @Test
    void recordItemDropsTheChangesThatLeftTheRecoveryPeriod() {
        table.setPointInTimeRecoveryEnabled(true);
        table.setPointInTimeRecoveryRecoveryPeriodInDays(1);
        for (String value : List.of("A", "B", "C")) {
            recovery.recordItem(ACCOUNT, TABLE_KEY, table, "k", item(value));
            clock.advance(Duration.ofHours(12));
        }

        assertEquals(Set.of(TABLE_KEY + "#1", TABLE_KEY + "#2"), store.keys());
    }

    @Test
    void changesBetweenWaitsForAWriteThatIsRecordedButNotYetWritten() {
        table.setPointInTimeRecoveryEnabled(true);
        Instant from = clock.instant();
        live.put("k", item("A"));
        recovery.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));

        List<ItemChange> changes = recovery.changesBetween(ACCOUNT, TABLE_KEY, live, from, from.plusSeconds(60),
                (itemKey, read) -> {
                    live.put(itemKey, item("B"));
                    return read.get();
                });

        assertEquals(1, changes.size());
        assertEquals(item("A"), changes.getFirst().oldItem());
        assertEquals(item("B"), changes.getFirst().newItem());
    }

    @Test
    void changesBetweenLeavesOutAWriteAfterTheEndThatFinishesBeforeTheItemIsRead() {
        table.setPointInTimeRecoveryEnabled(true);
        Instant from = clock.instant();
        recovery.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));
        live.put("k", item("B"));

        List<ItemChange> changes = recovery.changesBetween(ACCOUNT, TABLE_KEY, live, from, from.plusSeconds(60),
                (itemKey, read) -> {
                    clock.advance(Duration.ofMinutes(2));
                    recovery.recordItem(ACCOUNT, TABLE_KEY, table, itemKey, live.get(itemKey));
                    live.put(itemKey, item("C"));
                    return read.get();
                });

        assertEquals(1, changes.size());
        assertEquals(item("B"), changes.getFirst().newItem());
    }

    @Test
    void itemsAtWaitsForAWriteThatIsRecordedButNotYetWritten() {
        table.setPointInTimeRecoveryEnabled(true);
        live.put("k", item("A"));
        recovery.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));

        List<JsonNode> items = recovery.itemsAt(ACCOUNT, TABLE_KEY, live, clock.instant(),
                (itemKey, read) -> {
                    live.put(itemKey, item("B"));
                    return read.get();
                });

        assertEquals(List.of(item("B")), items);
    }

    @Test
    void itemsAtWaitsForADeleteThatIsRecordedButNotYetDone() {
        table.setPointInTimeRecoveryEnabled(true);
        live.put("k", item("A"));
        recovery.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));

        List<JsonNode> items = recovery.itemsAt(ACCOUNT, TABLE_KEY, live, clock.instant(),
                (itemKey, read) -> {
                    live.remove(itemKey);
                    return read.get();
                });

        assertEquals(List.of(), items);
    }

    @Test
    void itemsAtLeavesOutAWriteAfterTheTimeThatFinishesBeforeTheItemIsRead() {
        table.setPointInTimeRecoveryEnabled(true);
        recovery.recordItem(ACCOUNT, TABLE_KEY, table, "k", null);
        live.put("k", item("A"));
        Instant time = clock.instant();

        List<JsonNode> items = recovery.itemsAt(ACCOUNT, TABLE_KEY, live, time,
                (itemKey, read) -> {
                    clock.advance(Duration.ofSeconds(1));
                    recovery.recordItem(ACCOUNT, TABLE_KEY, table, itemKey, live.get(itemKey));
                    live.put(itemKey, item("B"));
                    return read.get();
                });

        assertEquals(List.of(item("A")), items);
    }

    @Test
    void itemsAtLeavesOutAWriteAfterTheTimeToAnItemThatItReadsLater() {
        table.setPointInTimeRecoveryEnabled(true);
        for (String itemKey : List.of("k1", "k2")) {
            recovery.recordItem(ACCOUNT, TABLE_KEY, table, itemKey, null);
            live.put(itemKey, item("A" + itemKey));
        }
        Instant time = clock.instant();
        Set<String> reads = new HashSet<>();

        List<JsonNode> items = recovery.itemsAt(ACCOUNT, TABLE_KEY, live, time,
                (itemKey, read) -> {
                    if (reads.isEmpty()) {
                        String other = "k1".equals(itemKey) ? "k2" : "k1";
                        clock.advance(Duration.ofSeconds(1));
                        recovery.recordItem(ACCOUNT, TABLE_KEY, table, other, live.get(other));
                        live.put(other, item("B"));
                    }
                    reads.add(itemKey);
                    return read.get();
                });

        assertEquals(Set.of("k1", "k2"), reads);
        assertEquals(Set.of(item("Ak1"), item("Ak2")), Set.copyOf(items));
    }

    @Test
    void itemsAtGivesTheSameItemsLaterWhenAWriteFollowsInTheSameMillisecond() {
        table.setPointInTimeRecoveryEnabled(true);
        // MutableClock moves on 1 ms at each read, so the write below reads this time.
        Instant time = clock.instant().plusMillis(1);

        List<JsonNode> first = recovery.itemsAt(ACCOUNT, TABLE_KEY, live, time, (itemKey, read) -> read.get());
        recovery.recordItem(ACCOUNT, TABLE_KEY, table, "k", null);
        live.put("k", item("A"));
        List<JsonNode> later = recovery.itemsAt(ACCOUNT, TABLE_KEY, live, time, (itemKey, read) -> read.get());

        assertEquals(List.of(), first);
        assertEquals(first, later);
    }

    @Test
    void changesBetweenAcceptsTheEarliestTimeAfterHistoryWasDropped() {
        table.setPointInTimeRecoveryEnabled(true);
        table.setPointInTimeRecoveryStartDateTime(clock.instant());
        DynamoDbPointInTimeRecovery capped = cappedRecovery(store, 2);
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", null);
        Instant boundary = store.get(TABLE_KEY + "#0").orElseThrow().getTime();
        clock.advance(Duration.ofSeconds(1));
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));
        clock.advance(Duration.ofSeconds(1));
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("B"));

        Instant earliest = capped.window(ACCOUNT, TABLE_KEY, table).earliest();
        assertEquals(secondAfter(boundary), earliest);
        assertThrows(DynamoDbPointInTimeRecovery.HistoryUnavailableException.class,
                () -> capped.changesBetween(ACCOUNT, TABLE_KEY, live, boundary,
                        earliest.plusSeconds(60), (itemKey, read) -> read.get()));
        assertEquals(1, capped.changesBetween(ACCOUNT, TABLE_KEY, live, boundary.plusMillis(1),
                earliest.plusSeconds(60), (itemKey, read) -> read.get()).size());
        assertEquals(1, capped.changesBetween(ACCOUNT, TABLE_KEY, live, earliest,
                earliest.plusSeconds(60), (itemKey, read) -> read.get()).size());
    }

    @Test
    void windowRoundsTheTrimmedBoundUpToTheNextWholeSecond() {
        table.setPointInTimeRecoveryEnabled(true);
        table.setPointInTimeRecoveryStartDateTime(Instant.parse("2026-01-01T00:00:00Z"));
        clock.advance(Duration.ofMinutes(1));
        for (String lastDropped : List.of("00:00:05Z", "00:00:05.001Z", "00:00:05.500Z", "00:00:05.999Z")) {
            StorageBackend<String, PointInTimeChange> history = new InMemoryStorage<>();
            Instant dropped = Instant.parse("2026-01-01T" + lastDropped);
            history.put(TABLE_KEY + "#0", new PointInTimeChange(0, dropped, "k", item("A")));
            history.put(TABLE_KEY + "#1", new PointInTimeChange(1, dropped.plusSeconds(10), "k", item("A")));
            history.put(TABLE_KEY + "#2", new PointInTimeChange(2, dropped.plusSeconds(20), "k", item("A")));

            DynamoDbPointInTimeRecovery reloaded = cappedRecovery(history, 2);

            assertEquals(Set.of(TABLE_KEY + "#1", TABLE_KEY + "#2"), history.keys(), lastDropped);
            assertEquals(dropped.plusMillis(1),
                    history.get(TABLE_KEY + "#2").orElseThrow().getHistoryStartDateTime(), lastDropped);
            assertEquals(Instant.parse("2026-01-01T00:00:06Z"),
                    reloaded.window(ACCOUNT, TABLE_KEY, table).earliest(), lastDropped);
        }
    }

    @Test
    void itemsAtRejectsATimeBelowTheAdvancedTrimBoundary() {
        table.setPointInTimeRecoveryEnabled(true);
        table.setPointInTimeRecoveryStartDateTime(clock.instant());
        DynamoDbPointInTimeRecovery capped = cappedRecovery(store, 2);
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", null);
        clock.advance(Duration.ofSeconds(1));
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));
        clock.advance(Duration.ofSeconds(1));
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("B"));
        Instant oldEarliest = capped.window(ACCOUNT, TABLE_KEY, table).earliest();
        clock.advance(Duration.ofSeconds(1));
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("C"));

        assertTrue(capped.window(ACCOUNT, TABLE_KEY, table).earliest().isAfter(oldEarliest));
        assertThrows(DynamoDbPointInTimeRecovery.HistoryUnavailableException.class,
                () -> capped.itemsAt(ACCOUNT, TABLE_KEY, live, oldEarliest, (itemKey, read) -> read.get()));
    }

    @Test
    void itemsAtLatestPicksItsTimeAfterAWriteThatTrimmedTheHistoryPastAnEarlierLatest() {
        table.setPointInTimeRecoveryEnabled(true);
        table.setPointInTimeRecoveryStartDateTime(clock.instant());
        DynamoDbPointInTimeRecovery capped = cappedRecovery(store, 2);
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", null);
        live.put("k", item("A"));
        clock.advance(Duration.ofSeconds(1));
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));
        Instant secondWrite = store.get(TABLE_KEY + "#1").orElseThrow().getTime();
        live.put("k", item("B"));
        clock.advance(Duration.ofSeconds(1));
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("B"));
        live.put("k", item("C"));
        clock.advance(Duration.ofSeconds(1));
        DynamoDbPointInTimeRecovery.RestoreWindow before = capped.window(ACCOUNT, TABLE_KEY, table);
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("C"));
        live.put("k", item("D"));

        assertEquals(before.earliest(), before.latest());
        assertThrows(DynamoDbPointInTimeRecovery.HistoryUnavailableException.class,
                () -> capped.itemsAt(ACCOUNT, TABLE_KEY, live, before.latest(), (itemKey, read) -> read.get()));
        DynamoDbPointInTimeRecovery.PointInTime latest =
                capped.itemsAtLatest(ACCOUNT, TABLE_KEY, table, live, (itemKey, read) -> read.get());
        assertEquals(secondAfter(secondWrite), latest.time());
        assertEquals(capped.window(ACCOUNT, TABLE_KEY, table).latest(), latest.time());
        assertEquals(List.of(item("B")), latest.items());
    }

    @Test
    void itemsAtLatestKeepsItsTimeWhenAWriteComesWhileTheLiveItemsAreCopied() {
        table.setPointInTimeRecoveryEnabled(true);
        table.setPointInTimeRecoveryStartDateTime(clock.instant());
        DynamoDbPointInTimeRecovery capped = cappedRecovery(store, 2);
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", null);
        clock.advance(Duration.ofSeconds(1));
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));
        clock.advance(Duration.ofSeconds(1));
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("B"));
        clock.advance(Duration.ofSeconds(1));
        live.put("k", item("C"));
        Instant before = capped.window(ACCOUNT, TABLE_KEY, table).latest();
        // This write takes the history over the limit, which waits until the items are read.
        Map<String, JsonNode> liveWithAWrite = liveWithWritesDuringTheCopy(() ->
                capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("C")));

        DynamoDbPointInTimeRecovery.PointInTime latest =
                capped.itemsAtLatest(ACCOUNT, TABLE_KEY, table, liveWithAWrite, (itemKey, read) -> read.get());

        assertEquals(before, latest.time());
        assertEquals(List.of(item("A")), latest.items());
        assertTrue(capped.window(ACCOUNT, TABLE_KEY, table).earliest().isAfter(before));
    }

    @Test
    void itemsAtRequestOrNowMissesNoWriteThatComesWhileTheLiveItemsAreCopied() {
        table.setPointInTimeRecoveryEnabled(true);
        table.setPointInTimeRecoveryStartDateTime(clock.instant());
        DynamoDbPointInTimeRecovery capped = cappedRecovery(store, 1);
        live.put("k", item("A"));
        // The second write takes the history over the limit.
        Map<String, JsonNode> liveWithTwoWrites = liveWithWritesDuringTheCopy(() -> {
            clock.advance(Duration.ofSeconds(1));
            capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));
            live.put("k", item("B"));
            clock.advance(Duration.ofSeconds(1));
            capped.recordItem(ACCOUNT, TABLE_KEY, table, "other", null);
            live.put("other", item("C"));
        });
        Instant requestTime = clock.instant().truncatedTo(ChronoUnit.MILLIS);

        DynamoDbPointInTimeRecovery.PointInTime exported = capped.itemsAtRequestOrNow(ACCOUNT, TABLE_KEY,
                liveWithTwoWrites, requestTime, (itemKey, read) -> read.get());

        assertEquals(new DynamoDbPointInTimeRecovery.PointInTime(requestTime, List.of(item("A"))), exported);
    }

    @Test
    void itemsAtLatestRestoresTheOldestChangeKeptWhenTheHistoryHoldsLessThanASecond() {
        table.setPointInTimeRecoveryEnabled(true);
        table.setPointInTimeRecoveryStartDateTime(clock.instant());
        DynamoDbPointInTimeRecovery capped = cappedRecovery(store, 1);
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", null);
        live.put("k", item("A"));
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));
        Instant oldestKept = store.get(TABLE_KEY + "#1").orElseThrow().getTime();
        live.put("k", item("B"));

        DynamoDbPointInTimeRecovery.PointInTime latest =
                capped.itemsAtLatest(ACCOUNT, TABLE_KEY, table, live, (itemKey, read) -> read.get());
        Instant after = clock.instant();
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("B"));
        live.put("k", item("C"));

        assertEquals(oldestKept, latest.time());
        assertTrue(latest.time().isBefore(after));
        assertEquals(List.of(item("B")), latest.items());
        assertTrue(store.get(TABLE_KEY + "#2").orElseThrow().getTime().isAfter(latest.time()));
        assertEquals(latest.items(), capped.itemsAt(ACCOUNT, TABLE_KEY, live, latest.time(),
                (itemKey, read) -> read.get()));
    }

    @Test
    void itemsAtLatestNeverPassesTheClockWhileWritesKeepTrimmingTheHistory() {
        table.setPointInTimeRecoveryEnabled(true);
        table.setPointInTimeRecoveryStartDateTime(clock.instant());
        DynamoDbPointInTimeRecovery capped = cappedRecovery(store, 2);
        for (int round = 0; round < 50; round++) {
            for (int i = 0; i < 3; i++) {
                capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));
            }

            DynamoDbPointInTimeRecovery.PointInTime latest =
                    capped.itemsAtLatest(ACCOUNT, TABLE_KEY, table, live, (itemKey, read) -> read.get());
            Instant now = clock.instant();
            DynamoDbPointInTimeRecovery.RestoreWindow window = capped.window(ACCOUNT, TABLE_KEY, table);

            assertTrue(latest.time().isBefore(now), "round " + round + ": " + latest.time() + " at " + now);
            assertTrue(window.latest().isBefore(clock.instant()), "round " + round + ": " + window);
        }
    }

    @Test
    void itemsAtKeepsHistoryForAnActiveRestoreWhileTheHistoryIsTrimmed() {
        table.setPointInTimeRecoveryEnabled(true);
        table.setPointInTimeRecoveryStartDateTime(clock.instant());
        DynamoDbPointInTimeRecovery capped = cappedRecovery(store, 1);
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", null);
        live.put("k", item("A"));
        Instant time = clock.instant();

        List<JsonNode> items = capped.itemsAt(ACCOUNT, TABLE_KEY, live, time, (itemKey, read) -> {
            clock.advance(Duration.ofSeconds(1));
            capped.recordItem(ACCOUNT, TABLE_KEY, table, itemKey, live.get(itemKey));
            live.put(itemKey, item("B"));
            clock.advance(Duration.ofSeconds(1));
            capped.recordItem(ACCOUNT, TABLE_KEY, table, itemKey, live.get(itemKey));
            live.put(itemKey, item("C"));
            return read.get();
        });

        assertEquals(List.of(item("A")), items);
        assertEquals(Set.of(TABLE_KEY + "#2"), store.keys());
    }

    @Test
    void endReadDoesNotRestoreDroppedHistoryWhenItWasOverTheCap() {
        table.setPointInTimeRecoveryEnabled(true);
        DynamoDbPointInTimeRecovery capped = cappedRecovery(store, 2);
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", null);
        clock.advance(Duration.ofSeconds(1));
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));
        live.put("k", item("B"));
        Instant time = clock.instant();

        capped.itemsAt(ACCOUNT, TABLE_KEY, live, time, (itemKey, read) -> {
            clock.advance(Duration.ofSeconds(1));
            capped.recordItem(ACCOUNT, TABLE_KEY, table, itemKey, live.get(itemKey));
            capped.drop(ACCOUNT, TABLE_KEY);
            return read.get();
        });

        assertEquals(Set.of(), store.keys());
    }

    @Test
    void changesBetweenLeavesNoHistoryBehindWhenTheTableIsDroppedDuringTheExport() {
        table.setPointInTimeRecoveryEnabled(true);
        DynamoDbPointInTimeRecovery capped = cappedRecovery(store, 2);
        Instant from = clock.instant();
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", null);
        live.put("k", item("A"));
        clock.advance(Duration.ofSeconds(1));
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));
        live.put("k", item("B"));

        List<ItemChange> changes = capped.changesBetween(ACCOUNT, TABLE_KEY, live, from, from.plusSeconds(60),
                (itemKey, read) -> {
                    clock.advance(Duration.ofSeconds(1));
                    capped.recordItem(ACCOUNT, TABLE_KEY, table, itemKey, live.get(itemKey));
                    capped.drop(ACCOUNT, TABLE_KEY);
                    return read.get();
                });

        assertEquals(1, changes.size());
        assertNull(changes.getFirst().oldItem());
        assertEquals(item("B"), changes.getFirst().newItem());
        assertEquals(Set.of(), store.keys());
    }

    @Test
    void itemsAtTheCurrentTimeRightAfterATrimInTheSameSecond() {
        table.setPointInTimeRecoveryEnabled(true);
        table.setPointInTimeRecoveryStartDateTime(clock.instant());
        DynamoDbPointInTimeRecovery capped = cappedRecovery(store, 1);
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", null);
        live.put("k", item("A"));
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));
        Instant oldestKept = store.get(TABLE_KEY + "#1").orElseThrow().getTime();
        live.put("k", item("B"));
        Instant now = clock.instant();

        assertEquals(oldestKept, capped.window(ACCOUNT, TABLE_KEY, table).earliest());
        assertTrue(oldestKept.isBefore(now));
        assertEquals(List.of(item("B")), capped.itemsAt(ACCOUNT, TABLE_KEY, live, now, (itemKey, read) -> read.get()));
    }

    @Test
    void historyStaysUnderTheCapHoweverManyWritesArrive() {
        table.setPointInTimeRecoveryEnabled(true);
        table.setPointInTimeRecoveryStartDateTime(clock.instant());
        long cap = 20 * oneChangeBytes();
        DynamoDbPointInTimeRecovery capped =
                new DynamoDbPointInTimeRecovery(store, ACCOUNT, Duration.ofMinutes(5), cap, false, clock);
        JsonNode medium = item("x".repeat(3_000));
        for (int i = 0; i < 5_000; i++) {
            JsonNode oldItem = switch (i % 3) {
                case 0 -> null;
                case 1 -> item("A");
                default -> medium;
            };
            capped.recordItem(ACCOUNT, TABLE_KEY, table, "k" + i % 7, oldItem);

            long bytes = store.keys().stream()
                    .map(key -> store.get(key).orElseThrow())
                    .mapToLong(change -> DynamoDbItemSize.calculateItemSize(change.getOldItem())
                            + PointInTimeHistory.CHANGE_OVERHEAD_BYTES)
                    .sum();
            assertTrue(bytes <= cap, "after write " + i + ": " + bytes + " bytes");
        }
        assertTrue(store.keys().size() < 20, "stored changes: " + store.keys().size());
        assertTrue(store.keys().contains(TABLE_KEY + "#4999"));
    }

    @Test
    void historyStartedAgainAfterADropForgetsTheTrimmedBound() {
        table.setPointInTimeRecoveryEnabled(true);
        table.setPointInTimeRecoveryStartDateTime(clock.instant());
        DynamoDbPointInTimeRecovery capped = cappedRecovery(store, 1);
        clock.advance(Duration.ofSeconds(5));
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", null);
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));
        Instant trimmedEarliest = capped.window(ACCOUNT, TABLE_KEY, table).earliest();
        assertEquals(store.get(TABLE_KEY + "#1").orElseThrow().getTime(), trimmedEarliest);

        capped.drop(ACCOUNT, TABLE_KEY);
        Instant enabledAgain = clock.instant().truncatedTo(ChronoUnit.SECONDS);
        table.setPointInTimeRecoveryStartDateTime(enabledAgain);
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("B"));

        assertTrue(enabledAgain.isBefore(trimmedEarliest));
        assertEquals(enabledAgain, capped.window(ACCOUNT, TABLE_KEY, table).earliest());
        assertEquals(Set.of(TABLE_KEY + "#0"), store.keys());
    }

    @Test
    void cappedHistorySavesTheNewBoundBeforeDeletingOldChanges() {
        table.setPointInTimeRecoveryEnabled(true);
        table.setPointInTimeRecoveryStartDateTime(clock.instant());
        RecordingStorage recording = new RecordingStorage();
        DynamoDbPointInTimeRecovery capped = cappedRecovery(recording, 2);
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", null);
        Instant firstWrite = recording.get(TABLE_KEY + "#0").orElseThrow().getTime();
        clock.advance(Duration.ofSeconds(1));
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));
        clock.advance(Duration.ofSeconds(1));
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("B"));

        assertNotNull(recording.newestSavedByFirstDelete);
        assertEquals(firstWrite.plusMillis(1), recording.newestSavedByFirstDelete.getHistoryStartDateTime());
    }

    @Test
    void startupTrimmingSavesTheNewBoundBeforeDeletingOldChanges() {
        table.setPointInTimeRecoveryEnabled(true);
        table.setPointInTimeRecoveryStartDateTime(clock.instant());
        RecordingStorage recording = new RecordingStorage();
        for (int i = 0; i < 5; i++) {
            recording.put(TABLE_KEY + "#" + i,
                    new PointInTimeChange(i, clock.instant(), "k", item("A")));
            clock.advance(Duration.ofSeconds(1));
        }
        Instant lastDropped = recording.get(TABLE_KEY + "#2").orElseThrow().getTime();

        DynamoDbPointInTimeRecovery reloaded = cappedRecovery(recording, 2);

        assertEquals(secondAfter(lastDropped), reloaded.window(ACCOUNT, TABLE_KEY, table).earliest());
        assertNotNull(recording.newestSavedByFirstDelete);
        assertEquals(lastDropped.plusMillis(1), recording.newestSavedByFirstDelete.getHistoryStartDateTime());
    }

    @Test
    void inThePersistentModeOnlyATrimOfMoreThanOneChangeGoesAsOneBatch() {
        table.setPointInTimeRecoveryEnabled(true);
        table.setPointInTimeRecoveryStartDateTime(clock.instant());
        RecordingStorage recording = new RecordingStorage();
        for (int i = 0; i < 50; i++) {
            recording.put(TABLE_KEY + "#" + i, new PointInTimeChange(i, clock.instant(), "k", item("A")));
        }
        int seeded = recording.writes;

        DynamoDbPointInTimeRecovery reloaded = cappedRecovery(recording, 2, true);
        int afterStartup = recording.writes;
        reloaded.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));
        int afterOneDropped = recording.writes;
        reloaded.recordItem(ACCOUNT, "us-east-1::Other", table, "k", null);

        assertEquals(Set.of(TABLE_KEY + "#49", TABLE_KEY + "#50", "us-east-1::Other#0"), recording.keys());
        assertEquals(1, afterStartup - seeded, "writes of the startup trim that dropped 48 changes");
        assertEquals(1, recording.batches, "batches: the startup trim's, none for a change dropping one or none");
        assertEquals(2, afterOneDropped - afterStartup, "writes of a change at the cap, which drops one");
        assertEquals(1, recording.writes - afterOneDropped, "writes of a change that drops none");
    }

    @ParameterizedTest
    @ValueSource(strings = {"memory", "persistent", "hybrid", "wal"})
    void aWriteTrimOfMoreThanOneChangeGoesAsOneBatchOnlyInThePersistentMode(String mode, @TempDir Path directory) {
        table.setPointInTimeRecoveryEnabled(true);
        table.setPointInTimeRecoveryStartDateTime(clock.instant());
        StorageFactory factory = StorageFactories.open(directory, mode, ACCOUNT);
        boolean persistentStore;
        try {
            persistentStore = DynamoDbService.persistentPointInTimeStore(factory);
        } finally {
            factory.shutdownAll();
        }
        List<Integer> batches = new ArrayList<>();
        List<Integer> writes = new ArrayList<>();
        for (int dropped : List.of(2, 16, 17, 250)) {
            RecordingStorage recording = new RecordingStorage();
            int atTheCap = dropped + 4;
            DynamoDbPointInTimeRecovery capped = cappedRecovery(recording, atTheCap, persistentStore);
            for (int i = 0; i < atTheCap; i++) {
                capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));
            }
            int seeded = recording.writes;

            JsonNode asLargeAsTheDroppedChanges = item("A" + "A".repeat((dropped - 1) * (int) oneChangeBytes()));
            capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", asLargeAsTheDroppedChanges);

            assertEquals(5, recording.keys().size(), "changes kept after a trim of " + dropped);
            batches.add(recording.batches);
            writes.add(recording.writes - seeded);
        }

        boolean persistentMode = "persistent".equals(mode);
        assertEquals(persistentMode, persistentStore, "the flag DynamoDbService passes in the " + mode + " mode");
        assertEquals(persistentMode ? List.of(1, 1, 1, 1) : List.of(0, 0, 0, 0), batches,
                "batches of the write trims of 2, 16, 17 and 250 changes");
        assertEquals(persistentMode ? List.of(1, 1, 1, 1) : List.of(3, 17, 18, 251), writes,
                "store writes of the write trims of 2, 16, 17 and 250 changes");
    }

    @ParameterizedTest
    @ValueSource(strings = {"memory", "persistent", "hybrid", "wal"})
    void trimmingKeepsTheSameHistoryInEveryStorageMode(String mode, @TempDir Path directory) {
        table.setPointInTimeRecoveryEnabled(true);
        table.setPointInTimeRecoveryStartDateTime(clock.instant());
        StorageFactory factory = StorageFactories.open(directory, mode, ACCOUNT);
        boolean persistentStore = DynamoDbService.persistentPointInTimeStore(factory);
        Instant lastDropped;
        try {
            AccountAwareStorageBackend<PointInTimeChange> history = openHistory(factory);
            DynamoDbPointInTimeRecovery uncapped =
                    new DynamoDbPointInTimeRecovery(history, ACCOUNT, Duration.ofMinutes(5),
                            DynamoDbPointInTimeRecovery.DEFAULT_MAX_HISTORY_BYTES, persistentStore, clock);
            for (int i = 0; i < 20; i++) {
                uncapped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));
                clock.advance(Duration.ofSeconds(1));
            }
            lastDropped = history.getForAccount(ACCOUNT, TABLE_KEY + "#18").orElseThrow().getTime();

            DynamoDbPointInTimeRecovery capped = cappedRecovery(history, 2, persistentStore);
            capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));

            assertTrimmedHistory(history, capped, lastDropped);
        } finally {
            factory.shutdownAll();
        }
        if (!"memory".equals(mode)) {
            StorageFactory reopened = StorageFactories.open(directory, mode, ACCOUNT);
            try {
                AccountAwareStorageBackend<PointInTimeChange> history = openHistory(reopened);
                assertTrimmedHistory(history, cappedRecovery(history, 2, persistentStore), lastDropped);
            } finally {
                reopened.shutdownAll();
            }
        }
    }

    /**
     * The history of twenty changes trimmed on load to #18 and #19, in one batch in the persistent mode and with a put
     * and deletes in the others, and then to #19 and #20 by a twenty-first change, with a put and a delete.
     */
    private void assertTrimmedHistory(AccountAwareStorageBackend<PointInTimeChange> history,
                                      DynamoDbPointInTimeRecovery recovery, Instant lastDropped) {
        assertEquals(Set.of(ACCOUNT + "/" + TABLE_KEY + "#19", ACCOUNT + "/" + TABLE_KEY + "#20"),
                history.scanAllAccountsRaw().keySet());
        assertEquals(lastDropped.plusMillis(1),
                history.getForAccount(ACCOUNT, TABLE_KEY + "#20").orElseThrow().getHistoryStartDateTime());
        assertEquals(secondAfter(lastDropped), recovery.window(ACCOUNT, TABLE_KEY, table).earliest());
    }

    private static AccountAwareStorageBackend<PointInTimeChange> openHistory(StorageFactory factory) {
        AccountAwareStorageBackend<PointInTimeChange> history = factory.create("dynamodb",
                "dynamodb-point-in-time.json", new TypeReference<Map<String, PointInTimeChange>>() {});
        factory.loadAll();
        return history;
    }

    /**
     * {@code live} for one read, with {@code writes} made while it is copied: the copy has the items from before them, and
     * an item read after it is the live one.
     */
    private Map<String, JsonNode> liveWithWritesDuringTheCopy(Runnable writes) {
        return new HashMap<>(live) {
            @Override
            public Set<Map.Entry<String, JsonNode>> entrySet() {
                writes.run();
                return super.entrySet();
            }

            @Override
            public JsonNode get(Object itemKey) {
                return live.get(itemKey);
            }
        };
    }

    /** The EarliestRestorableDateTime once the change at {@code lastDropped} has been dropped. */
    private static Instant secondAfter(Instant lastDropped) {
        return lastDropped.truncatedTo(ChronoUnit.SECONDS).plusSeconds(1);
    }

    private long oneChangeBytes() {
        return DynamoDbItemSize.calculateItemSize(item("A"))
                + PointInTimeHistory.CHANGE_OVERHEAD_BYTES;
    }

    private DynamoDbPointInTimeRecovery cappedRecovery(StorageBackend<String, PointInTimeChange> storage,
                                                       int retainedChanges) {
        return cappedRecovery(storage, retainedChanges, false);
    }

    /** Packs nothing, so each change is an entry of the store. */
    private DynamoDbPointInTimeRecovery cappedRecovery(StorageBackend<String, PointInTimeChange> storage,
                                                       int retainedChanges, boolean persistentStore) {
        PointInTimeStore withoutPacking = new PointInTimeStore(storage, ACCOUNT, persistentStore,
                BlockCompression.gzip(Deflater.BEST_SPEED), Integer.MAX_VALUE);
        return new DynamoDbPointInTimeRecovery(withoutPacking, Duration.ofMinutes(5),
                oneChangeBytes() * retainedChanges, clock);
    }

    /**
     * Counts its writes, each of which rewrites a persistent store's file, and its batches, and keeps the newest change
     * saved by the first delete: stored before it, or put in the batch that carries it.
     */
    private static final class RecordingStorage extends InMemoryStorage<String, PointInTimeChange> {
        private int writes;
        private int batches;
        private PointInTimeChange newestSavedByFirstDelete;

        @Override
        public synchronized void put(String key, PointInTimeChange value) {
            writes++;
            super.put(key, value);
        }

        @Override
        public synchronized void delete(String key) {
            writes++;
            if (newestSavedByFirstDelete == null) {
                newestSavedByFirstDelete = newest(keys().stream().map(stored -> get(stored).orElseThrow()).toList());
            }
            super.delete(key);
        }

        @Override
        public synchronized void apply(StorageBatch<String, PointInTimeChange> batch) {
            writes++;
            batches++;
            if (newestSavedByFirstDelete == null && !batch.deletes().isEmpty()) {
                newestSavedByFirstDelete = newest(batch.puts().values());
            }
            super.apply(batch);
        }

        private static PointInTimeChange newest(Collection<PointInTimeChange> changes) {
            return changes.stream().max(Comparator.comparingLong(PointInTimeChange::getSequence)).orElse(null);
        }
    }

    private static JsonNode item(String value) {
        ObjectNode item = MAPPER.createObjectNode();
        item.putObject("pk").put("S", "k");
        item.putObject("v").put("S", value);
        return item;
    }

    /** Its text is random, so that it does not pack to nothing. */
    private static JsonNode largeItem() {
        ObjectNode item = MAPPER.createObjectNode();
        item.putObject("pk").put("S", "k");
        item.putObject("v").put("S", RandomText.of(1, 400_000));
        return item;
    }
}
