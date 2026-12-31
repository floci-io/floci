package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.dynamodb.model.PointInTimeBlock;
import io.floci.aws.services.dynamodb.model.PointInTimeChange;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PointInTimeHistoryTest {

    private static final Instant START = Instant.parse("2026-02-15T10:00:00Z");
    /** Two changes without an old item fill a block. */
    private static final int BLOCK_BYTES = 200;
    private static final int PACKED_BYTES = 10;
    private static final long BLOCK = PointInTimeHistory.CHANGE_OVERHEAD_BYTES + PACKED_BYTES;
    private static final long CREATED = PointInTimeHistory.CHANGE_OVERHEAD_BYTES;

    private final PointInTimeHistory history = new PointInTimeHistory("000000000000", "us-east-1::Items");

    @Test
    void theOldestChangesFillABlock() {
        record(1);
        assertEquals(List.of(), history.selectFullBlock(BLOCK_BYTES));
        record(2);
        record(3);

        List<PointInTimeChange> selected = history.selectFullBlock(BLOCK_BYTES);

        assertEquals(List.of(0L, 1L), sequences(selected));
        assertEquals(List.of(0L, 1L, 2L), sequences(history.entriesFrom(0)));
        assertEquals(List.of(), history.selectFullBlock(BLOCK_BYTES), "one block at a time");
    }

    @Test
    void aBlockTakesThePlaceOfItsChanges() {
        recordPacked(1, 2);
        record(3);

        assertEquals(List.of(0L, 2L), sequences(history.entriesFrom(0)));
        assertEquals(START.plusSeconds(1), history.oldest().getTime());
        assertEquals(1, history.oldest().getBlock().lastSequence());
        assertEquals(List.of(0L, 2L), sequences(history.entriesFrom(1)), "the block holds change 1");
        assertEquals(List.of(2L), sequences(history.entriesFrom(2)));
        assertEquals(List.of(), history.entriesFrom(3));
    }

    @Test
    void theCurrentKeyOfAChangeCountsForABlock() {
        PointInTimeChange change = history.record(START, "k", null);

        history.rekey(change, "k".repeat(150));
        assertEquals(List.of(change), history.selectFullBlock(BLOCK_BYTES));
        history.endPacking();
        history.rekey(change, "k");

        assertEquals(List.of(), history.selectFullBlock(BLOCK_BYTES));
    }

    @Test
    void anItemCountsForABlock() {
        JsonNode large = JacksonConfig.jsonMapper().readTree("{\"text\": {\"S\": \"" + "x".repeat(200) + "\"}}");

        history.record(START, "k", large);

        assertEquals(1, history.selectFullBlock(BLOCK_BYTES).size());
    }

    @Test
    void theOldestEntriesAreTrimmedAWholeBlockAtATime() {
        recordPacked(1, 2);
        recordPacked(3, 4);
        record(5);
        assertEquals(List.of(), history.trimTo(2 * BLOCK + CREATED));
        assertNull(history.start());

        assertEquals(List.of(0L), sequences(history.trimTo(2 * BLOCK + CREATED - 1)));

        assertEquals(START.plusSeconds(2).plusMillis(1), history.start());
        assertFalse(history.covers(START.plusSeconds(1)));
        assertTrue(history.covers(START.plusSeconds(2)));
        assertEquals(List.of(2L), sequences(history.trimTo(1)));
        assertEquals(List.of(4L), sequences(history.entriesFrom(0)), "the newest entry stays");
    }

    @Test
    void aBlockThatPacksToAlmostNothingCountsForATenthOfItsItems() {
        JsonNode large = JacksonConfig.jsonMapper().readTree("{\"v\": {\"S\": \"" + "x".repeat(49_999) + "\"}}");
        history.record(START, "k", large);
        pack();
        record(1);

        assertEquals(List.of(), history.trimTo(CREATED + 5_000 + CREATED));
        assertEquals(List.of(0L), sequences(history.trimTo(CREATED + 5_000 + CREATED - 1)));
    }

    @Test
    void nothingIsTrimmedDuringARead() {
        recordPacked(1, 2);
        record(3);
        history.beginRead();
        history.beginRead();
        history.endRead();
        assertEquals(List.of(), history.trimTo(1));

        history.endRead();
        assertEquals(List.of(0L), sequences(history.trimTo(1)));
    }

    @Test
    void aBlockExpiresWithTheLatestTimeOfItsChanges() {
        // The clock goes back between the two.
        recordPacked(10, 5);
        record(20);

        assertEquals(List.of(), history.removeExpired(START.plusSeconds(10)));
        assertEquals(List.of(0L), sequences(history.removeExpired(START.plusSeconds(11))));
        assertNull(history.start(), "only the size cap moves the start");
        assertEquals(List.of(), history.removeExpired(START.plusSeconds(99)), "the newest entry stays");
    }

    @Test
    void changesTrimmedWhileTheyArePackedAreNotReplaced() {
        record(1);
        record(2);
        List<PointInTimeChange> selected = history.selectFullBlock(BLOCK_BYTES);
        assertTrue(history.stillHolds(selected));
        record(3);

        history.trimTo(CREATED);

        assertFalse(history.stillHolds(selected));
        history.endPacking();
        record(4);
        assertEquals(List.of(2L, 3L), sequences(history.selectFullBlock(BLOCK_BYTES)));
    }

    @Test
    void aDroppedHistoryHoldsNoSelectedChanges() {
        record(1);
        record(2);
        List<PointInTimeChange> selected = history.selectFullBlock(BLOCK_BYTES);

        history.drop();

        assertFalse(history.stillHolds(selected));
    }

    @Test
    void loadedEntriesContinueTheHistory() {
        recordPacked(1, 2);
        record(3).setHistoryStartDateTime(START);
        PointInTimeHistory loaded = new PointInTimeHistory("000000000000", "us-east-1::Items");

        history.entriesFrom(0).forEach(loaded::load);

        assertEquals(START, loaded.start());
        assertEquals(3, loaded.nextSequence());
        assertEquals(List.of(), loaded.trimTo(BLOCK + CREATED));
        assertEquals(List.of(0L), sequences(loaded.trimTo(BLOCK + CREATED - 1)));
    }

    @Test
    void aLaterChangeFallsAfterTheTimeOfARead() {
        history.recordNotBefore(START.plusSeconds(5));
        history.recordNotBefore(START.plusSeconds(4));

        assertEquals(START.plusSeconds(5), record(1).getTime());
        assertEquals(START.plusSeconds(6), record(6).getTime());
    }

    private PointInTimeChange record(int second) {
        return history.record(START.plusSeconds(second), "k", null);
    }

    private void recordPacked(int... seconds) {
        for (int second : seconds) {
            record(second);
        }
        pack();
    }

    private void pack() {
        List<PointInTimeChange> selected = history.selectFullBlock(BLOCK_BYTES);
        Instant lastTime = selected.stream().map(PointInTimeChange::getTime).max(Comparator.naturalOrder()).orElseThrow();
        long itemBytes = selected.stream().mapToLong(PointInTimeHistory::itemBytes).sum();
        history.replaceByBlock(selected, PointInTimeChange.ofBlock(selected.getFirst().getSequence(),
                selected.getFirst().getTime(), new PointInTimeBlock(selected.getLast().getSequence(), lastTime, itemBytes,
                        new byte[PACKED_BYTES - 1], new byte[1])));
        history.endPacking();
    }

    private static List<Long> sequences(List<PointInTimeChange> entries) {
        return entries.stream().map(PointInTimeChange::getSequence).toList();
    }
}
