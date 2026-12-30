package io.floci.aws.services.dynamodb;

import io.floci.aws.services.dynamodb.model.PointInTimeChange;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/** The changes of one table, oldest first. Callers hold the lock of this object. */
final class PointInTimeHistory {

    /** What a change counts for besides its item. */
    static final long CHANGE_OVERHEAD_BYTES = 1024;

    private final String accountId;
    private final String storageKey;
    private final ArrayDeque<PointInTimeChange> changes = new ArrayDeque<>();
    private long bytes;
    private long nextSequence;
    // The history is complete from this time on: 1 ms after the last change the size cap dropped.
    private Instant start;
    // itemsAt leaves out a change recorded after it read the changes, so that change must fall after its time.
    private Instant notBefore = Instant.MIN;
    private int activeReaders;
    private boolean dropped;

    PointInTimeHistory(String accountId, String storageKey) {
        this.accountId = accountId;
        this.storageKey = storageKey;
    }

    String accountId() {
        return accountId;
    }

    String storageKey() {
        return storageKey;
    }

    /** Adds a stored change. Call in the order of the sequence. */
    void load(PointInTimeChange change) {
        add(change);
        nextSequence = change.getSequence() + 1;
        if (change.getHistoryStartDateTime() != null) {
            startFrom(change.getHistoryStartDateTime());
        }
    }

    PointInTimeChange record(Instant now, String itemKey, JsonNode oldItem) {
        PointInTimeChange change = new PointInTimeChange(nextSequence++, now.isAfter(notBefore) ? now : notBefore,
                itemKey, oldItem);
        add(change);
        return change;
    }

    /** Gives each later change at least this time. */
    void recordNotBefore(Instant time) {
        if (time.isAfter(notBefore)) {
            notBefore = time;
        }
    }

    long nextSequence() {
        return nextSequence;
    }

    /** The time from which the history is complete, null while the size cap has dropped nothing. */
    Instant start() {
        return start;
    }

    /**
     * Whether the history holds every change after {@code time}. A restore needs only those, so it may start at the
     * time of the last change dropped, 1 ms before {@link #start()}.
     */
    boolean covers(Instant time) {
        return start == null || !time.isBefore(start.minusMillis(1));
    }

    PointInTimeChange oldest() {
        return changes.getFirst();
    }

    PointInTimeChange newest() {
        return changes.getLast();
    }

    Iterable<PointInTimeChange> changes() {
        return changes;
    }

    /** The changes from {@code sequence} on. */
    List<PointInTimeChange> changesFrom(long sequence) {
        List<PointInTimeChange> newestFirst = new ArrayList<>();
        Iterator<PointInTimeChange> older = changes.descendingIterator();
        while (older.hasNext()) {
            PointInTimeChange change = older.next();
            if (change.getSequence() < sequence) {
                break;
            }
            newestFirst.add(change);
        }
        return newestFirst.reversed();
    }

    /** Removes the oldest changes from before {@code cutoff}. The newest change stays. */
    List<PointInTimeChange> removeExpired(Instant cutoff) {
        List<PointInTimeChange> removed = new ArrayList<>();
        while (changes.size() > 1 && oldest().getTime().isBefore(cutoff)) {
            removed.add(removeOldest());
        }
        return removed;
    }

    /** Removes the oldest changes until the history fits {@code maxBytes}. The newest change stays. */
    List<PointInTimeChange> trimTo(long maxBytes) {
        List<PointInTimeChange> removed = new ArrayList<>();
        while (activeReaders == 0 && bytes > maxBytes && changes.size() > 1) {
            PointInTimeChange oldest = removeOldest();
            startFrom(oldest.getTime().plusMillis(1));
            removed.add(oldest);
        }
        return removed;
    }

    /** Nothing is trimmed until {@link #endRead}. */
    void beginRead() {
        activeReaders++;
    }

    void endRead() {
        activeReaders--;
    }

    /** Nothing may be recorded or stored any more. */
    void drop() {
        dropped = true;
    }

    boolean isDropped() {
        return dropped;
    }

    private void startFrom(Instant time) {
        if (start == null || time.isAfter(start)) {
            start = time;
        }
    }

    private void add(PointInTimeChange change) {
        changes.addLast(change);
        bytes += bytes(change);
    }

    private PointInTimeChange removeOldest() {
        PointInTimeChange oldest = changes.removeFirst();
        bytes -= bytes(oldest);
        return oldest;
    }

    private static long bytes(PointInTimeChange change) {
        return DynamoDbItemSize.calculateItemSize(change.getOldItem()) + CHANGE_OVERHEAD_BYTES;
    }
}
