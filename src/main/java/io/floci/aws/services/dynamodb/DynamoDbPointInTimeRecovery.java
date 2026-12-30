package io.floci.aws.services.dynamodb;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.dynamodb.model.PointInTimeChange;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageBatch;
import tools.jackson.databind.JsonNode;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * The change history behind point-in-time recovery. A change keeps what it replaced, so a table at
 * a time is the live table with every later change undone. Each change is stored on its own, under
 * {@code <storage key>#<sequence>}.
 */
final class DynamoDbPointInTimeRecovery {

    static final long DEFAULT_MAX_HISTORY_BYTES = 16L * 1024 * 1024;
    static final long CHANGE_OVERHEAD_BYTES = 1024;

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

    /** The changes of one table, oldest first. */
    private static final class Changes {
        private final ArrayDeque<PointInTimeChange> list = new ArrayDeque<>();
        private long nextSequence;
        private long bytes;
        // The history is complete from this time on: 1 ms after the last change the size cap dropped.
        private Instant historyStart;
        private int activeReaders;
        private boolean dropped;
        // itemsAt leaves out a change recorded after it read the list, so that change must fall after its time.
        private Instant notBefore = Instant.MIN;
    }

    private final StorageBackend<String, PointInTimeChange> store;
    private final Duration latestLag;
    private final long maxHistoryBytes;
    /**
     * Whether the store is in the persistent storage mode, the only mode where a trim of more than one change goes as
     * one batch: there each put or delete rewrites the history file. In the memory and hybrid modes a batch copies the
     * whole history store and in the wal mode it syncs the disk, so there a put and a delete per change cost less.
     */
    private final boolean persistentStore;
    private final Clock clock;
    // Keyed like DynamoDbService.itemsByTable: "<account>/<region>::<table>".
    private final ConcurrentHashMap<String, Changes> changesByTable = new ConcurrentHashMap<>();

    DynamoDbPointInTimeRecovery(StorageBackend<String, PointInTimeChange> store, String defaultAccountId,
                                Duration latestLag, boolean persistentStore, Clock clock) {
        this(store, defaultAccountId, latestLag, DEFAULT_MAX_HISTORY_BYTES, persistentStore, clock);
    }

    DynamoDbPointInTimeRecovery(StorageBackend<String, PointInTimeChange> store, String defaultAccountId,
                                Duration latestLag, long maxHistoryBytes, boolean persistentStore, Clock clock) {
        if (maxHistoryBytes < 1) {
            throw new IllegalArgumentException(
                    "Point-in-time recovery keeps at least one byte of history, not " + maxHistoryBytes);
        }
        this.store = store;
        this.latestLag = latestLag;
        this.maxHistoryBytes = maxHistoryBytes;
        this.persistentStore = persistentStore;
        this.clock = clock;
        Map<String, PointInTimeChange> stored = new HashMap<>();
        if (store instanceof AccountAwareStorageBackend<PointInTimeChange> aware) {
            stored.putAll(aware.scanAllAccountsRaw());
        } else {
            for (String key : store.keys()) {
                store.get(key).ifPresent(change -> stored.put(defaultAccountId + "/" + key, change));
            }
        }
        Map<String, List<PointInTimeChange>> changesByScopedTable = new HashMap<>();
        stored.entrySet().stream()
                .sorted(Comparator.comparingLong(entry -> entry.getValue().getSequence()))
                .forEach(entry -> changesByScopedTable
                        .computeIfAbsent(entry.getKey().substring(0, entry.getKey().lastIndexOf('#')),
                                ignored -> new ArrayList<>())
                        .add(entry.getValue()));
        for (Map.Entry<String, List<PointInTimeChange>> entry : changesByScopedTable.entrySet()) {
            String scopedKey = entry.getKey();
            Changes changes = new Changes();
            for (PointInTimeChange change : entry.getValue()) {
                changes.list.addLast(change);
                changes.bytes += changeSize(change);
                changes.historyStart = laterNullable(changes.historyStart, change.getHistoryStartDateTime());
            }
            changes.nextSequence = changes.list.getLast().getSequence() + 1;
            String accountId = accountOf(scopedKey);
            String storageKey = storageKeyOf(scopedKey);
            List<PointInTimeChange> trimmed = new ArrayList<>();
            collectTrimmed(changes, trimmed);
            if (!trimmed.isEmpty()) {
                persistTrimmed(accountId, storageKey, changes, trimmed);
            }
            changesByTable.put(scopedKey, changes);
        }
    }

    void clear() {
        changesByTable.clear();
    }

    /** Gives each change stored with an older item key form the current key of its item. */
    void rekey(String scopedKey, Collection<JsonNode> liveItems, Function<JsonNode, String> currentKeyOf,
               Function<JsonNode, String> oldKeyOf) {
        Changes changes = changesByTable.get(scopedKey);
        if (changes == null) {
            return;
        }
        synchronized (changes) {
            if (changes.list.stream().allMatch(change -> change.getItemKeyVersion() != 0)) {
                return;
            }
            Map<String, String> currentKeys = new HashMap<>();
            for (JsonNode item : liveItems) {
                currentKeys.put(oldKeyOf.apply(item), currentKeyOf.apply(item));
            }
            for (PointInTimeChange change : changes.list) {
                if (change.getOldItem() != null) {
                    currentKeys.put(oldKeyOf.apply(change.getOldItem()), currentKeyOf.apply(change.getOldItem()));
                }
            }
            for (PointInTimeChange change : changes.list) {
                String currentKey = change.getItemKeyVersion() == 0 ? currentKeys.get(change.getItemKey()) : null;
                if (currentKey != null) {
                    change.setItemKey(currentKey);
                    change.setItemKeyVersion(PointInTimeChange.CURRENT_ITEM_KEY_VERSION);
                }
            }
        }
    }

    /** Call after point-in-time recovery of the table is turned off, so no writer records again. */
    void drop(String accountId, String storageKey) {
        Changes changes = changesByTable.remove(key(accountId, storageKey));
        if (changes == null) {
            return;
        }
        synchronized (changes) {
            changes.dropped = true;
            for (PointInTimeChange change : changes.list) {
                delete(accountId, storageKey, change);
            }
        }
    }

    /** Call before the item is written. */
    void recordItem(String accountId, String storageKey, TableDefinition table, String itemKey, JsonNode oldItem) {
        if (!table.isPointInTimeRecoveryEnabled()) {
            return;
        }
        Changes changes = changesByTable.computeIfAbsent(key(accountId, storageKey), ignored -> new Changes());
        synchronized (changes) {
            if (changes.dropped || !table.isPointInTimeRecoveryEnabled()) {
                return;
            }
            Instant now = later(clock.instant().truncatedTo(ChronoUnit.MILLIS), changes.notBefore);
            PointInTimeChange change = new PointInTimeChange(changes.nextSequence++, now, itemKey,
                    oldItem != null ? DynamoDbHeldItem.copyOf(oldItem) : null);
            changes.list.addLast(change);
            changes.bytes += changeSize(change);
            Instant cutoff = now.minus(recoveryPeriod(table));
            List<PointInTimeChange> removed = new ArrayList<>();
            while (changes.list.size() > 1 && changes.list.getFirst().getTime().isBefore(cutoff)) {
                PointInTimeChange expired = changes.list.removeFirst();
                changes.bytes -= changeSize(expired);
                removed.add(expired);
            }
            if (changes.activeReaders == 0) {
                collectTrimmed(changes, removed);
            }
            persistTrimmed(accountId, storageKey, changes, removed);
        }
    }

    RestoreWindow window(String accountId, String storageKey, TableDefinition table) {
        Changes changes = changesByTable.get(key(accountId, storageKey));
        if (changes == null) {
            return window(table, null);
        }
        synchronized (changes) {
            return window(table, changes);
        }
    }

    /** Call it under the history lock of {@code changes}. */
    private RestoreWindow window(TableDefinition table, Changes changes) {
        Instant now = clock.instant();
        Instant earliest = later(table.getPointInTimeRecoveryStartDateTime(), now.minus(recoveryPeriod(table)));
        if (changes != null && changes.historyStart != null) {
            earliest = later(earliest, trimmedStart(changes, now));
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
    private static Instant trimmedStart(Changes changes, Instant now) {
        Instant second = wholeSecondFrom(changes.historyStart);
        return second.isAfter(now) ? changes.list.getFirst().getTime() : second;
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
        return itemsAt(accountId, storageKey, liveItems, changes -> time, underItemLock).items();
    }

    /**
     * The items at LatestRestorableDateTime, and that time. It is picked under the history lock, so a write
     * cannot trim the history past it before the items are read.
     */
    PointInTime itemsAtLatest(String accountId, String storageKey, TableDefinition table,
                              Map<String, JsonNode> liveItems,
                              BiFunction<String, Supplier<JsonNode>, JsonNode> underItemLock) {
        return itemsAt(accountId, storageKey, liveItems, changes -> window(table, changes).latest(), underItemLock);
    }

    /**
     * The items at {@code requestTime}, or at the current time when a write has trimmed the history past
     * {@code requestTime}, and that time. It is picked under the history lock, as in {@link #itemsAtLatest}.
     */
    PointInTime itemsAtRequestOrNow(String accountId, String storageKey, Map<String, JsonNode> liveItems,
                                    Instant requestTime,
                                    BiFunction<String, Supplier<JsonNode>, JsonNode> underItemLock) {
        return itemsAt(accountId, storageKey, liveItems, changes -> historyCovers(changes, requestTime)
                ? requestTime : clock.instant().truncatedTo(ChronoUnit.MILLIS), underItemLock);
    }

    /**
     * Whether the history holds every change after {@code time}. A restore needs only those, so it may start at the
     * time of the last change dropped, 1 ms before historyStart.
     */
    private static boolean historyCovers(Changes changes, Instant time) {
        return changes.historyStart == null || !time.isBefore(changes.historyStart.minusMillis(1));
    }

    private PointInTime itemsAt(String accountId, String storageKey, Map<String, JsonNode> liveItems,
                                Function<Changes, Instant> timeOf,
                                BiFunction<String, Supplier<JsonNode>, JsonNode> underItemLock) {
        Map<String, JsonNode> items = new HashMap<>(liveItems);
        Changes changes = changesByTable.computeIfAbsent(key(accountId, storageKey), ignored -> new Changes());
        Set<String> undone = new HashSet<>();
        Set<String> written = new HashSet<>();
        Instant time;
        long seen;
        boolean reading = false;
        try {
            synchronized (changes) {
                time = timeOf.apply(changes);
                if (!historyCovers(changes, time)) {
                    throw new HistoryUnavailableException(time, changes.historyStart);
                }
                changes.activeReaders++;
                reading = true;
                seen = changes.nextSequence;
                changes.notBefore = later(changes.notBefore, time.truncatedTo(ChronoUnit.MILLIS).plusMillis(1));
                for (PointInTimeChange change : changes.list) {
                    String itemKey = change.getItemKey();
                    if (!change.getTime().isAfter(time)) {
                        written.add(itemKey);
                        continue;
                    }
                    if (!undone.add(itemKey)) {
                        continue;
                    }
                    if (change.getOldItem() == null) {
                        items.remove(itemKey);
                    } else {
                        items.put(itemKey, change.getOldItem());
                    }
                }
            }
            written.removeAll(undone);
            ValuesBefore valuesBefore = new ValuesBefore(changes, seen, liveItems);
            for (String itemKey : written) {
                JsonNode item = underItemLock.apply(itemKey, () -> valuesBefore.of(itemKey));
                if (item == null) {
                    items.remove(itemKey);
                } else {
                    items.put(itemKey, item);
                }
            }
            return new PointInTime(time, new ArrayList<>(items.values()));
        } finally {
            if (reading) {
                endRead(accountId, storageKey, changes);
            }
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
        Changes changes = changesByTable.get(key(accountId, storageKey));
        if (changes == null) {
            return List.of();
        }
        Map<String, JsonNode> before = new LinkedHashMap<>();
        Map<String, Instant> lastWrites = new HashMap<>();
        Map<String, JsonNode> after = new HashMap<>();
        long seen;
        boolean reading = false;
        try {
            synchronized (changes) {
                if (changes.historyStart != null && from.isBefore(changes.historyStart)) {
                    throw new HistoryUnavailableException(from, changes.historyStart);
                }
                changes.activeReaders++;
                reading = true;
                seen = changes.nextSequence;
                for (PointInTimeChange change : changes.list) {
                    String itemKey = change.getItemKey();
                    if (change.getTime().isBefore(from)) {
                        continue;
                    }
                    if (change.getTime().isBefore(to)) {
                        if (!before.containsKey(itemKey)) {
                            before.put(itemKey, change.getOldItem());
                        }
                        lastWrites.put(itemKey, change.getTime());
                    } else if (before.containsKey(itemKey) && !after.containsKey(itemKey)) {
                        after.put(itemKey, change.getOldItem());
                    }
                }
            }
            List<ItemChange> result = new ArrayList<>();
            ValuesBefore valuesBefore = new ValuesBefore(changes, seen, liveItems);
            before.forEach((itemKey, oldItem) -> {
                JsonNode newItem = after.containsKey(itemKey) ? after.get(itemKey)
                        : underItemLock.apply(itemKey, () -> valuesBefore.of(itemKey));
                result.add(new ItemChange(oldItem, newItem, lastWrites.get(itemKey)));
            });
            return result;
        } finally {
            if (reading) {
                endRead(accountId, storageKey, changes);
            }
        }
    }

    /** The value that the first change of each item from sequence {@code since} replaced, or the live item. */
    private static final class ValuesBefore {
        private final Changes changes;
        private final Map<String, JsonNode> liveItems;
        private final Map<String, JsonNode> replaced = new HashMap<>();
        private long read;

        ValuesBefore(Changes changes, long since, Map<String, JsonNode> liveItems) {
            this.changes = changes;
            this.liveItems = liveItems;
            this.read = since;
        }

        JsonNode of(String itemKey) {
            synchronized (changes) {
                List<PointInTimeChange> unread = new ArrayList<>();
                Iterator<PointInTimeChange> newestFirst = changes.list.descendingIterator();
                while (newestFirst.hasNext()) {
                    PointInTimeChange change = newestFirst.next();
                    if (change.getSequence() < read) {
                        break;
                    }
                    unread.add(change);
                }
                for (PointInTimeChange change : unread.reversed()) {
                    if (!replaced.containsKey(change.getItemKey())) {
                        replaced.put(change.getItemKey(), change.getOldItem());
                    }
                }
                read = changes.nextSequence;
                return replaced.containsKey(itemKey) ? replaced.get(itemKey) : liveItems.get(itemKey);
            }
        }
    }

    private void put(String accountId, String storageKey, PointInTimeChange change) {
        String key = storageKey + "#" + change.getSequence();
        if (store instanceof AccountAwareStorageBackend<PointInTimeChange> aware) {
            aware.putForAccount(accountId, key, change);
        } else {
            store.put(key, change);
        }
    }

    private void delete(String accountId, String storageKey, PointInTimeChange change) {
        String key = storageKey + "#" + change.getSequence();
        if (store instanceof AccountAwareStorageBackend<PointInTimeChange> aware) {
            aware.deleteForAccount(accountId, key);
        } else {
            store.delete(key);
        }
    }

    private static Duration recoveryPeriod(TableDefinition table) {
        return Duration.ofDays(table.getPointInTimeRecoveryRecoveryPeriodInDays());
    }

    /** Collects the oldest changes until the history fits the cap, keeping at least one change. */
    private void collectTrimmed(Changes changes, List<PointInTimeChange> trimmed) {
        while (changes.bytes > maxHistoryBytes && changes.list.size() > 1) {
            PointInTimeChange oldest = changes.list.removeFirst();
            changes.bytes -= changeSize(oldest);
            changes.historyStart = laterNullable(changes.historyStart, oldest.getTime().plusMillis(1));
            trimmed.add(oldest);
        }
    }

    /**
     * Saves the newest change with the new bound before the trimmed changes are deleted, so a reload never advertises
     * missing history. In the {@link #persistentStore persistent} storage mode a trim of more than one change, such as
     * the startup trim of a history over the cap, goes as one batch, so the file is written once however many it drops.
     */
    private void persistTrimmed(String accountId, String storageKey, Changes changes,
                                List<PointInTimeChange> trimmed) {
        PointInTimeChange newest = changes.list.getLast();
        if (changes.historyStart != null) {
            newest.setHistoryStartDateTime(changes.historyStart);
        }
        if (!persistentStore || trimmed.size() <= 1) {
            put(accountId, storageKey, newest);
            for (PointInTimeChange dropped : trimmed) {
                delete(accountId, storageKey, dropped);
            }
            return;
        }
        StorageBatch<String, PointInTimeChange> batch = StorageBatch.of(
                Map.of(storageKey + "#" + newest.getSequence(), newest),
                trimmed.stream().map(dropped -> storageKey + "#" + dropped.getSequence()).toList());
        if (store instanceof AccountAwareStorageBackend<PointInTimeChange> aware) {
            aware.applyRemovingLegacy(accountId, batch, Set.of());
        } else {
            store.apply(batch);
        }
    }

    private void endRead(String accountId, String storageKey, Changes changes) {
        synchronized (changes) {
            if (--changes.activeReaders > 0 || changes.dropped) {
                return;
            }
            List<PointInTimeChange> trimmed = new ArrayList<>();
            collectTrimmed(changes, trimmed);
            if (!trimmed.isEmpty()) {
                persistTrimmed(accountId, storageKey, changes, trimmed);
            }
        }
    }

    private static long changeSize(PointInTimeChange change) {
        return DynamoDbItemSize.calculateItemSize(change.getOldItem()) + CHANGE_OVERHEAD_BYTES;
    }

    private static Instant laterNullable(Instant a, Instant b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        return later(a, b);
    }

    private static String accountOf(String scopedKey) {
        return scopedKey.substring(0, scopedKey.indexOf('/'));
    }

    private static String storageKeyOf(String scopedKey) {
        return scopedKey.substring(scopedKey.indexOf('/') + 1);
    }

    private static Instant later(Instant a, Instant b) {
        return a.isAfter(b) ? a : b;
    }

    private static String key(String accountId, String storageKey) {
        return accountId + "/" + storageKey;
    }
}
