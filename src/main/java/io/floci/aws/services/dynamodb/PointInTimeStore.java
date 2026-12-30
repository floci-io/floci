package io.floci.aws.services.dynamodb;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.dynamodb.model.PointInTimeChange;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageBatch;

import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Stores the point-in-time histories of all tables. Each change is stored on its own, under
 * {@code <storage key>#<sequence>}. Callers hold the lock of the history they pass.
 */
final class PointInTimeStore {

    private final StorageBackend<String, PointInTimeChange> backend;
    private final String defaultAccountId;
    /**
     * Whether the backend is in the persistent storage mode, the only mode where a trim of more than one change goes as
     * one batch: there each put or delete rewrites the history file. In the memory and hybrid modes a batch copies the
     * whole history store and in the wal mode it syncs the disk, so there a put and a delete per change cost less.
     */
    private final boolean persistent;

    PointInTimeStore(StorageBackend<String, PointInTimeChange> backend, String defaultAccountId, boolean persistent) {
        this.backend = backend;
        this.defaultAccountId = defaultAccountId;
        this.persistent = persistent;
    }

    Collection<PointInTimeHistory> load() {
        Map<String, PointInTimeChange> stored = new HashMap<>();
        if (backend instanceof AccountAwareStorageBackend<PointInTimeChange> aware) {
            stored.putAll(aware.scanAllAccountsRaw());
        } else {
            for (String key : backend.keys()) {
                backend.get(key).ifPresent(change -> stored.put(defaultAccountId + "/" + key, change));
            }
        }
        Map<String, PointInTimeHistory> histories = new LinkedHashMap<>();
        stored.entrySet().stream()
                .sorted(Comparator.comparingLong(entry -> entry.getValue().getSequence()))
                .forEach(entry -> histories
                        .computeIfAbsent(entry.getKey().substring(0, entry.getKey().lastIndexOf('#')),
                                scopedKey -> new PointInTimeHistory(
                                        scopedKey.substring(0, scopedKey.indexOf('/')),
                                        scopedKey.substring(scopedKey.indexOf('/') + 1)))
                        .load(entry.getValue()));
        return histories.values();
    }

    /**
     * Saves the newest change with the start of the history before the removed changes are deleted, so a reload never
     * advertises missing history. In the {@link #persistent} storage mode a trim of more than one change, such as the
     * startup trim of a history over the cap, goes as one batch, so the file is written once however many it drops.
     */
    void saveNewest(PointInTimeHistory history, List<PointInTimeChange> removed) {
        PointInTimeChange newest = history.newest();
        if (history.start() != null) {
            newest.setHistoryStartDateTime(history.start());
        }
        if (persistent && removed.size() > 1) {
            replace(history, removed, newest);
        } else {
            put(history, newest);
            delete(history, removed);
        }
    }

    void delete(PointInTimeHistory history, List<PointInTimeChange> removed) {
        for (PointInTimeChange change : removed) {
            AccountAwareStorageBackend.deleteInAccount(backend, history.accountId(), key(history, change));
        }
    }

    private void put(PointInTimeHistory history, PointInTimeChange change) {
        AccountAwareStorageBackend.putInAccount(backend, history.accountId(), key(history, change), change);
    }

    /** In one step, so a crash leaves the backend as it was before or after. */
    private void replace(PointInTimeHistory history, List<PointInTimeChange> removed, PointInTimeChange stored) {
        StorageBatch<String, PointInTimeChange> batch = StorageBatch.of(Map.of(key(history, stored), stored),
                removed.stream().map(change -> key(history, change)).toList());
        if (backend instanceof AccountAwareStorageBackend<PointInTimeChange> aware) {
            aware.applyIn(history.accountId(), batch);
        } else {
            backend.apply(batch);
        }
    }

    private static String key(PointInTimeHistory history, PointInTimeChange change) {
        return history.storageKey() + "#" + change.getSequence();
    }
}
