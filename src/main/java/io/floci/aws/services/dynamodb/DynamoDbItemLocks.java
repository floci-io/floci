package io.floci.aws.services.dynamodb;

import io.floci.aws.services.dynamodb.DynamoDbTransactionConflicts.Item;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/** One reentrant lock per item, kept only while a thread holds it or waits for it. */
final class DynamoDbItemLocks {

    // Entries come and go, so the map never grows by itself. In a small map, threads on different items block each other.
    private final Map<Item, Entry> entries = new ConcurrentHashMap<>(1024);

    void lock(Item item) {
        entries.compute(item, (ignored, existing) -> {
            Entry entry = existing != null ? existing : new Entry();
            entry.users++;
            return entry;
        }).lock.lock();
    }

    void unlock(Item item) {
        entries.computeIfPresent(item, (ignored, entry) -> {
            entry.lock.unlock();
            entry.users--;
            return entry.users > 0 ? entry : null;
        });
    }

    int size() {
        return entries.size();
    }

    private static final class Entry {
        private final ReentrantLock lock = new ReentrantLock();
        private int users;
    }
}
