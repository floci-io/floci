package io.floci.aws.services.dynamodb;

import io.floci.aws.services.dynamodb.model.PointInTimeChange;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.core.storage.StorageBackend;
import tools.jackson.databind.JsonNode;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * The change history behind point-in-time recovery. A change keeps what it replaced, so a table at
 * a time is the live table with every later change undone. {@link PointInTimeHistory} holds the
 * changes of a table, {@link PointInTimeStore} stores them.
 */
final class DynamoDbPointInTimeRecovery {

    static final long DEFAULT_MAX_HISTORY_BYTES = 16L * 1024 * 1024;

    record RestoreWindow(Instant earliest, Instant latest) {}

    /** The requested time needs history that the history size cap already dropped. */
    static final class HistoryUnavailableException extends RuntimeException {
        private final Instant time;

        HistoryUnavailableException(Instant time, Instant historyStart) {
            super("point-in-time history at " + time + " is only available from " + historyStart);
            this.time = time;
        }

        /** The time asked for, which is the time picked for LatestRestorableDateTime when it was not given. */
        Instant time() {
            return time;
        }
    }

    /** {@code oldItem} or {@code newItem} is null when the item did not exist then. */
    record ItemChange(JsonNode oldItem, JsonNode newItem, Instant lastWrite) {}

    /** The items of a table at {@code time}. */
    record PointInTime(Instant time, List<JsonNode> items) {}

    private final PointInTimeStore store;
    private final Duration latestLag;
    private final long maxHistoryBytes;
    private final Clock clock;
    // Keyed like DynamoDbService.itemsByTable: "<account>/<region>::<table>".
    private final ConcurrentHashMap<String, PointInTimeHistory> historyByTable = new ConcurrentHashMap<>();

    DynamoDbPointInTimeRecovery(StorageBackend<String, PointInTimeChange> store, String defaultAccountId,
                                Duration latestLag, long maxHistoryBytes, boolean persistentStore, Clock clock) {
        this(new PointInTimeStore(store, defaultAccountId, persistentStore), latestLag, maxHistoryBytes, clock);
    }

    DynamoDbPointInTimeRecovery(PointInTimeStore store, Duration latestLag, long maxHistoryBytes, Clock clock) {
        if (maxHistoryBytes < 1) {
            throw new IllegalArgumentException(
                    "Point-in-time recovery keeps at least one byte of history, not " + maxHistoryBytes);
        }
        this.store = store;
        this.latestLag = latestLag;
        this.maxHistoryBytes = maxHistoryBytes;
        this.clock = clock;
        for (PointInTimeHistory history : store.load()) {
            trim(history);
            historyByTable.put(key(history.accountId(), history.storageKey()), history);
        }
    }

    /** Call it before a reset wipes the storage. See {@link PointInTimeStore#suspendPacking}. */
    void suspendPacking() {
        store.suspendPacking();
    }

    void resumePacking() {
        store.resumePacking();
    }

    void clear() {
        historyByTable.values().removeIf(history -> {
            synchronized (history) {
                history.drop();
                return true;
            }
        });
    }

    private PointInTimeHistory history(String accountId, String storageKey) {
        return historyByTable.computeIfAbsent(key(accountId, storageKey),
                ignored -> new PointInTimeHistory(accountId, storageKey));
    }

    /** Gives each change stored with an older item key form the current key of its item. Packed changes have it. */
    void rekey(String scopedKey, Collection<JsonNode> liveItems, Function<JsonNode, String> currentKeyOf,
               Function<JsonNode, String> oldKeyOf) {
        PointInTimeHistory history = historyByTable.get(scopedKey);
        if (history == null) {
            return;
        }
        synchronized (history) {
            List<PointInTimeChange> outdated = new ArrayList<>();
            history.openChanges().forEach(change -> {
                if (change.getItemKeyVersion() == 0) {
                    outdated.add(change);
                }
            });
            if (outdated.isEmpty()) {
                return;
            }
            Map<String, String> currentKeys = new HashMap<>();
            for (JsonNode item : liveItems) {
                currentKeys.put(oldKeyOf.apply(item), currentKeyOf.apply(item));
            }
            for (PointInTimeChange change : history.openChanges()) {
                if (change.getOldItem() != null) {
                    currentKeys.put(oldKeyOf.apply(change.getOldItem()), currentKeyOf.apply(change.getOldItem()));
                }
            }
            for (PointInTimeChange change : outdated) {
                String currentKey = currentKeys.get(change.getItemKey());
                if (currentKey != null) {
                    history.rekey(change, currentKey);
                }
            }
        }
    }

    /** Call after point-in-time recovery of the table is turned off, so no writer records again. */
    void drop(String accountId, String storageKey) {
        PointInTimeHistory history = historyByTable.remove(key(accountId, storageKey));
        if (history == null) {
            return;
        }
        synchronized (history) {
            history.drop();
            store.delete(history, history.entriesFrom(0));
        }
    }

    /** Call before the item is written. */
    void recordItem(String accountId, String storageKey, TableDefinition table, String itemKey, JsonNode oldItem) {
        record(accountId, storageKey, table, itemKey, oldItem);
        pack(accountId, storageKey, table);
    }

    /**
     * Records an item of a transaction. {@link #pack} follows once all its items are written: packing in between would
     * give a restore more time to see only a part of them.
     */
    void record(String accountId, String storageKey, TableDefinition table, String itemKey, JsonNode oldItem) {
        if (!table.isPointInTimeRecoveryEnabled()) {
            return;
        }
        PointInTimeHistory history = history(accountId, storageKey);
        synchronized (history) {
            if (history.isDropped() || !table.isPointInTimeRecoveryEnabled()) {
                return;
            }
            PointInTimeChange change = history.record(clock.instant().truncatedTo(ChronoUnit.MILLIS), itemKey,
                    oldItem != null ? DynamoDbHeldItem.copyOf(oldItem) : null);
            List<PointInTimeChange> removed = history.removeExpired(change.getTime().minus(recoveryPeriod(table)));
            removed.addAll(history.trimTo(maxHistoryBytes));
            store.saveNewest(history, removed);
        }
    }

    void pack(String accountId, String storageKey, TableDefinition table) {
        PointInTimeHistory history = table.isPointInTimeRecoveryEnabled()
                ? historyByTable.get(key(accountId, storageKey)) : null;
        if (history != null) {
            store.packFullBlock(history);
            synchronized (history) {
                // Binary data can count more packed than it did before.
                if (!history.isDropped()) {
                    trim(history);
                }
            }
        }
    }

    RestoreWindow window(String accountId, String storageKey, TableDefinition table) {
        PointInTimeHistory history = historyByTable.get(key(accountId, storageKey));
        if (history == null) {
            return window(table, null);
        }
        synchronized (history) {
            return window(table, history);
        }
    }

    /** Call it under the lock of {@code history}. */
    private RestoreWindow window(TableDefinition table, PointInTimeHistory history) {
        Instant now = clock.instant();
        Instant earliest = later(table.getPointInTimeRecoveryStartDateTime(), now.minus(recoveryPeriod(table)));
        if (history != null && history.start() != null) {
            earliest = later(earliest, trimmedStart(history, now));
        }
        // Never after the clock: the writes after a restore are recorded after its time, so a restore ahead of the
        // clock would move the history, and with it this window, further ahead.
        if (earliest.isAfter(now)) {
            earliest = now;
        }
        return new RestoreWindow(earliest, later(earliest, now.minus(latestLag)));
    }

    /**
     * When a trimmed history is restorable from. AWS gives EarliestRestorableDateTime in whole seconds, so it is the
     * next whole second, unless that is still ahead of the clock: then it is the time of the oldest change kept.
     */
    private static Instant trimmedStart(PointInTimeHistory history, Instant now) {
        Instant second = wholeSecondFrom(history.start());
        return second.isAfter(now) ? history.oldest().getTime() : second;
    }

    private static Instant wholeSecondFrom(Instant time) {
        Instant second = time.truncatedTo(ChronoUnit.SECONDS);
        return second.equals(time) ? time : second.plusSeconds(1);
    }

    /**
     * An item changed after {@code time} takes the value that its first change after it replaced.
     * Writers record a change before they write the item. So the live items are copied first, and an
     * item with no change after {@code time} is read again under {@code underItemLock}, as in
     * {@link #changesBetween}.
     */
    List<JsonNode> itemsAt(String accountId, String storageKey, Map<String, JsonNode> liveItems, Instant time,
                           BiFunction<String, Supplier<JsonNode>, JsonNode> underItemLock) {
        return itemsAt(accountId, storageKey, liveItems, history -> time, underItemLock).items();
    }

    /**
     * The items at LatestRestorableDateTime, and that time. It is picked under the history lock, so a write
     * cannot trim the history past it before the items are read.
     */
    PointInTime itemsAtLatest(String accountId, String storageKey, TableDefinition table,
                              Map<String, JsonNode> liveItems,
                              BiFunction<String, Supplier<JsonNode>, JsonNode> underItemLock) {
        return itemsAt(accountId, storageKey, liveItems, history -> window(table, history).latest(), underItemLock);
    }

    /**
     * The items at {@code requestTime}, or at the current time when a write has trimmed the history past
     * {@code requestTime}, and that time. It is picked under the history lock, as in {@link #itemsAtLatest}.
     */
    PointInTime itemsAtRequestOrNow(String accountId, String storageKey, Map<String, JsonNode> liveItems,
                                    Instant requestTime,
                                    BiFunction<String, Supplier<JsonNode>, JsonNode> underItemLock) {
        return itemsAt(accountId, storageKey, liveItems, history -> history.covers(requestTime)
                ? requestTime : clock.instant().truncatedTo(ChronoUnit.MILLIS), underItemLock);
    }

    private PointInTime itemsAt(String accountId, String storageKey, Map<String, JsonNode> liveItems,
                                Function<PointInTimeHistory, Instant> timeOf,
                                BiFunction<String, Supplier<JsonNode>, JsonNode> underItemLock) {
        PointInTimeHistory history = history(accountId, storageKey);
        // Before the live items are copied, so no write trims a change of an item that the copy has read already.
        synchronized (history) {
            history.beginRead();
        }
        Instant time;
        long seen;
        List<PointInTimeChange> entries;
        try {
            Map<String, JsonNode> items = new HashMap<>(liveItems);
            synchronized (history) {
                time = timeOf.apply(history);
                if (!history.covers(time)) {
                    throw new HistoryUnavailableException(time, history.start());
                }
                seen = history.nextSequence();
                history.recordNotBefore(time.truncatedTo(ChronoUnit.MILLIS).plusMillis(1));
                entries = history.entriesFrom(0);
            }
            PointInTimeStore.FirstChanges changes = store.firstChangesAfter(time, entries);
            changes.firstAfter().forEach((itemKey, change) -> {
                if (change.getOldItem() == null) {
                    items.remove(itemKey);
                } else {
                    items.put(itemKey, change.getOldItem());
                }
            });
            ValuesBefore valuesBefore = new ValuesBefore(history, seen, liveItems);
            for (String itemKey : changes.unchangedSince()) {
                JsonNode item = underItemLock.apply(itemKey, () -> valuesBefore.of(itemKey));
                if (item == null) {
                    items.remove(itemKey);
                } else {
                    items.put(itemKey, item);
                }
            }
            return new PointInTime(time, new ArrayList<>(items.values()));
        } finally {
            endRead(history);
        }
    }

    /**
     * Each item written from {@code from} until before {@code to}, in the order of its first write
     * there, with its values before and after those writes. {@code underItemLock} runs a read under
     * the lock that a writer of the item holds from recording its change until the item is written.
     */
    List<ItemChange> changesBetween(String accountId, String storageKey, Map<String, JsonNode> liveItems,
                                    Instant from, Instant to,
                                    BiFunction<String, Supplier<JsonNode>, JsonNode> underItemLock) {
        PointInTimeHistory history = historyByTable.get(key(accountId, storageKey));
        if (history == null) {
            return List.of();
        }
        Map<String, JsonNode> before = new LinkedHashMap<>();
        Map<String, Instant> lastWrites = new HashMap<>();
        Map<String, JsonNode> after = new HashMap<>();
        long seen;
        List<PointInTimeChange> entries;
        boolean reading = false;
        try {
            synchronized (history) {
                if (history.start() != null && from.isBefore(history.start())) {
                    throw new HistoryUnavailableException(from, history.start());
                }
                history.beginRead();
                reading = true;
                seen = history.nextSequence();
                entries = history.entriesFrom(0);
            }
            for (PointInTimeChange change : store.changesFrom(from, entries)) {
                String itemKey = change.getItemKey();
                if (change.getTime().isBefore(to)) {
                    if (!before.containsKey(itemKey)) {
                        before.put(itemKey, change.getOldItem());
                    }
                    lastWrites.put(itemKey, change.getTime());
                } else if (before.containsKey(itemKey) && !after.containsKey(itemKey)) {
                    after.put(itemKey, change.getOldItem());
                }
            }
            List<ItemChange> result = new ArrayList<>();
            ValuesBefore valuesBefore = new ValuesBefore(history, seen, liveItems);
            before.forEach((itemKey, oldItem) -> {
                JsonNode newItem = after.containsKey(itemKey) ? after.get(itemKey)
                        : underItemLock.apply(itemKey, () -> valuesBefore.of(itemKey));
                result.add(new ItemChange(oldItem, newItem, lastWrites.get(itemKey)));
            });
            return result;
        } finally {
            if (reading) {
                endRead(history);
            }
        }
    }

    /** The value that the first change of each item from sequence {@code since} replaced, or the live item. */
    private final class ValuesBefore {
        private final PointInTimeHistory history;
        private final Map<String, JsonNode> liveItems;
        private final Map<String, JsonNode> replaced = new HashMap<>();
        private long read;

        ValuesBefore(PointInTimeHistory history, long since, Map<String, JsonNode> liveItems) {
            this.history = history;
            this.liveItems = liveItems;
            this.read = since;
        }

        JsonNode of(String itemKey) {
            synchronized (history) {
                for (PointInTimeChange change : store.changesFrom(read, history)) {
                    if (!replaced.containsKey(change.getItemKey())) {
                        replaced.put(change.getItemKey(), change.getOldItem());
                    }
                }
                read = history.nextSequence();
                return replaced.containsKey(itemKey) ? replaced.get(itemKey) : liveItems.get(itemKey);
            }
        }
    }

    private static Duration recoveryPeriod(TableDefinition table) {
        return Duration.ofDays(table.getPointInTimeRecoveryRecoveryPeriodInDays());
    }

    private void trim(PointInTimeHistory history) {
        List<PointInTimeChange> trimmed = history.trimTo(maxHistoryBytes);
        if (!trimmed.isEmpty()) {
            store.saveNewest(history, trimmed);
        }
    }

    private void endRead(PointInTimeHistory history) {
        synchronized (history) {
            history.endRead();
            if (!history.isDropped()) {
                trim(history);
            }
        }
    }

    private static Instant later(Instant a, Instant b) {
        return a.isAfter(b) ? a : b;
    }

    private static String key(String accountId, String storageKey) {
        return accountId + "/" + storageKey;
    }
}
