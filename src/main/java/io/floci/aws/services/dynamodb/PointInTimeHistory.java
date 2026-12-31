package io.floci.aws.services.dynamodb;

import io.floci.aws.services.dynamodb.model.PointInTimeBlock;
import io.floci.aws.services.dynamodb.model.PointInTimeChange;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * The changes of one table, oldest first. The oldest are packed in blocks, the newest are open. An entry is a block or
 * an open change. Callers hold the lock of this object.
 *
 * <p>A block is packed without the lock: {@link #selectFullBlock} names the changes, which stay open until
 * {@link #replaceByBlock}. One block is packed at a time.
 */
final class PointInTimeHistory {

    /** What an entry counts for besides its item or its packed changes. */
    static final long CHANGE_OVERHEAD_BYTES = 1024;

    /**
     * A block counts for at least its item data divided by this. A restore can have to unpack the whole history, so
     * without it the history of items that pack to almost nothing would fit the size cap and take many seconds to read.
     */
    static final int MAX_PACKING = 10;

    /** What a change adds to a block besides its item and key, so that changes without an item fill a block too. */
    private static final int CHANGE_BYTES = 100;

    private final String accountId;
    private final String storageKey;
    private final ArrayDeque<PointInTimeChange> blocks = new ArrayDeque<>();
    private final ArrayDeque<PointInTimeChange> open = new ArrayDeque<>();
    private long bytes;
    private long openBlockBytes;
    private long nextSequence;
    // The history is complete from this time on: 1 ms after the last change the size cap dropped.
    private Instant start;
    // itemsAt leaves out a change recorded after it read the entries, so that change must fall after its time.
    private Instant notBefore = Instant.MIN;
    private int activeReaders;
    private boolean packing;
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

    /** Adds a stored entry. Call in the order of the sequence. */
    void load(PointInTimeChange entry) {
        if (entry.getBlock() != null) {
            addBlock(entry);
        } else {
            addOpen(entry);
        }
        nextSequence = lastSequence(entry) + 1;
        Instant storedStart = entry.getHistoryStartDateTime();
        if (storedStart != null) {
            startFrom(storedStart);
        }
    }

    PointInTimeChange record(Instant now, String itemKey, JsonNode oldItem) {
        PointInTimeChange change = new PointInTimeChange(nextSequence++, now.isAfter(notBefore) ? now : notBefore,
                itemKey, oldItem);
        addOpen(change);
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
        return blocks.isEmpty() ? open.getFirst() : blocks.getFirst();
    }

    PointInTimeChange newest() {
        return open.isEmpty() ? blocks.getLast() : open.getLast();
    }

    /** The entries with a change from {@code sequence} on. A block can hold earlier changes too. */
    List<PointInTimeChange> entriesFrom(long sequence) {
        List<PointInTimeChange> newestFirst = new ArrayList<>();
        for (ArrayDeque<PointInTimeChange> entries : List.of(open, blocks)) {
            Iterator<PointInTimeChange> older = entries.descendingIterator();
            while (older.hasNext()) {
                PointInTimeChange entry = older.next();
                if (lastSequence(entry) < sequence) {
                    return newestFirst.reversed();
                }
                newestFirst.add(entry);
            }
        }
        return newestFirst.reversed();
    }

    Iterable<PointInTimeChange> openChanges() {
        return open;
    }

    /** Gives an open change the current key of its item. Its length counts for the next block. */
    void rekey(PointInTimeChange change, String itemKey) {
        openBlockBytes -= blockBytes(change);
        change.setItemKey(itemKey);
        change.setItemKeyVersion(PointInTimeChange.CURRENT_ITEM_KEY_VERSION);
        openBlockBytes += blockBytes(change);
    }

    /** Removes the oldest entries whose changes are all from before {@code cutoff}. The newest entry stays. */
    List<PointInTimeChange> removeExpired(Instant cutoff) {
        List<PointInTimeChange> removed = new ArrayList<>();
        while (entryCount() > 1 && lastTime(oldest()).isBefore(cutoff)) {
            removed.add(removeOldest());
        }
        return removed;
    }

    /** Removes the oldest entries until the history fits {@code maxBytes}. The newest entry stays. */
    List<PointInTimeChange> trimTo(long maxBytes) {
        List<PointInTimeChange> removed = new ArrayList<>();
        while (activeReaders == 0 && bytes > maxBytes && entryCount() > 1) {
            PointInTimeChange oldest = removeOldest();
            startFrom(lastTime(oldest).plusMillis(1));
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

    /**
     * The oldest open changes, if they fill a block and none is being packed. Otherwise empty.
     *
     * @param blockBytes the item data that fills a block
     */
    List<PointInTimeChange> selectFullBlock(int blockBytes) {
        List<PointInTimeChange> selected = new ArrayList<>();
        if (packing || openBlockBytes < blockBytes) {
            return selected;
        }
        long selectedBytes = 0;
        Iterator<PointInTimeChange> oldest = open.iterator();
        while (selectedBytes < blockBytes) {
            PointInTimeChange change = oldest.next();
            selected.add(change);
            selectedBytes += blockBytes(change);
        }
        packing = true;
        return selected;
    }

    /** Whether the selected changes are still here. They go when they expire, are trimmed or the history is dropped. */
    boolean stillHolds(List<PointInTimeChange> selected) {
        return !dropped && open.peekFirst() == selected.getFirst();
    }

    void replaceByBlock(List<PointInTimeChange> selected, PointInTimeChange block) {
        selected.forEach(change -> removeFirstOpen());
        addBlock(block);
    }

    /** Call after each {@link #selectFullBlock} that selected changes, also when they were not packed. */
    void endPacking() {
        packing = false;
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

    private int entryCount() {
        return blocks.size() + open.size();
    }

    private void addBlock(PointInTimeChange block) {
        blocks.add(block);
        bytes += bytes(block);
    }

    private void addOpen(PointInTimeChange change) {
        open.add(change);
        bytes += bytes(change);
        openBlockBytes += blockBytes(change);
    }

    private PointInTimeChange removeOldest() {
        if (blocks.isEmpty()) {
            return removeFirstOpen();
        }
        PointInTimeChange block = blocks.removeFirst();
        bytes -= bytes(block);
        return block;
    }

    private PointInTimeChange removeFirstOpen() {
        PointInTimeChange first = open.removeFirst();
        bytes -= bytes(first);
        openBlockBytes -= blockBytes(first);
        return first;
    }

    private static long lastSequence(PointInTimeChange entry) {
        return entry.getBlock() != null ? entry.getBlock().lastSequence() : entry.getSequence();
    }

    private static Instant lastTime(PointInTimeChange entry) {
        return entry.getBlock() != null ? entry.getBlock().lastTime() : entry.getTime();
    }

    private static long bytes(PointInTimeChange entry) {
        PointInTimeBlock block = entry.getBlock();
        if (block == null) {
            return CHANGE_OVERHEAD_BYTES + itemBytes(entry);
        }
        return CHANGE_OVERHEAD_BYTES
                + Math.max(block.packed().length + block.packedKeys().length, block.itemBytes() / MAX_PACKING);
    }

    /** How much of a block the change fills. */
    private static long blockBytes(PointInTimeChange change) {
        return CHANGE_BYTES + change.getItemKey().length() + itemBytes(change);
    }

    /** The size DynamoDB counts for the item that the change replaced. */
    static long itemBytes(PointInTimeChange change) {
        return DynamoDbItemSize.calculateItemSize(change.getOldItem());
    }
}
