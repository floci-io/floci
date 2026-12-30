package io.floci.aws.services.dynamodb;

import io.floci.aws.services.dynamodb.model.PointInTimeChange;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PointInTimeHistoryTest {

    private static final Instant START = Instant.parse("2026-02-15T10:00:00Z");
    /** What a change that created its item counts for. */
    private static final long CREATED = PointInTimeHistory.CHANGE_OVERHEAD_BYTES;

    private final PointInTimeHistory history = new PointInTimeHistory("000000000000", "us-east-1::Items");

    @Test
    void theOldestChangesAreTrimmed() {
        record(1);
        record(2);
        record(3);
        assertEquals(List.of(), history.trimTo(3 * CREATED));
        assertNull(history.start());

        assertEquals(List.of(0L), sequences(history.trimTo(3 * CREATED - 1)));

        assertEquals(START.plusSeconds(1).plusMillis(1), history.start());
        assertFalse(history.covers(START));
        assertTrue(history.covers(START.plusSeconds(1)));
        assertEquals(List.of(1L), sequences(history.trimTo(1)));
        assertEquals(2, history.oldest().getSequence(), "the newest change stays");
    }

    @Test
    void nothingIsTrimmedDuringARead() {
        record(1);
        record(2);
        history.beginRead();
        history.beginRead();
        history.endRead();
        assertEquals(List.of(), history.trimTo(1));

        history.endRead();
        assertEquals(List.of(0L), sequences(history.trimTo(1)));
    }

    @Test
    void changesExpireWithoutMovingTheStart() {
        record(1);
        record(2);

        assertEquals(List.of(), history.removeExpired(START.plusSeconds(1)));
        assertEquals(List.of(0L), sequences(history.removeExpired(START.plusSeconds(2))));
        assertNull(history.start(), "only the size cap moves it");
        assertEquals(List.of(), history.removeExpired(START.plusSeconds(99)), "the newest change stays");
    }

    @Test
    void loadedChangesContinueTheHistory() {
        PointInTimeHistory loaded = new PointInTimeHistory("000000000000", "us-east-1::Items");
        loaded.load(record(1));
        PointInTimeChange newest = record(2);
        newest.setHistoryStartDateTime(START);
        loaded.load(newest);

        assertEquals(START, loaded.start());
        assertEquals(2, loaded.nextSequence());
        assertEquals(List.of(), loaded.trimTo(2 * CREATED));
        assertEquals(List.of(0L), sequences(loaded.trimTo(2 * CREATED - 1)));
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

    private static List<Long> sequences(List<PointInTimeChange> changes) {
        return changes.stream().map(PointInTimeChange::getSequence).toList();
    }
}
