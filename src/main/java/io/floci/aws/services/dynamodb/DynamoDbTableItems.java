package io.floci.aws.services.dynamodb;

import tools.jackson.databind.JsonNode;

import java.util.AbstractMap;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * The items of one table by item key, and the rows of its global secondary indexes. An index is built when it is
 * first read. {@link #put} and {@link #remove} are the only ways to change the items, and they change the indexes
 * under the same lock, so a read of an index sees every write that has returned and each item once.
 */
final class DynamoDbTableItems extends AbstractMap<String, JsonNode> {

    private final ConcurrentSkipListMap<String, JsonNode> items = new ConcurrentSkipListMap<>();
    private final Map<DynamoDbGsiRows.Key, DynamoDbGsiRows> indexes = new HashMap<>();
    // Taken last: no code that runs under it takes an item or table lock.
    private final ReadWriteLock lock = new ReentrantReadWriteLock();

    DynamoDbTableItems() {
    }

    DynamoDbTableItems(Map<String, JsonNode> items) {
        this.items.putAll(items);
    }

    @Override
    public JsonNode get(Object itemKey) {
        return items.get(itemKey);
    }

    @Override
    public boolean containsKey(Object itemKey) {
        return items.containsKey(itemKey);
    }

    @Override
    public int size() {
        return items.size();
    }

    @Override
    public JsonNode put(String itemKey, JsonNode item) {
        lock.writeLock().lock();
        try {
            indexes.values().forEach(index -> index.put(itemKey, item));
            return items.put(itemKey, item);
        } finally {
            lock.writeLock().unlock();
        }
    }

    @Override
    public JsonNode remove(Object itemKey) {
        lock.writeLock().lock();
        try {
            indexes.values().forEach(index -> index.remove((String) itemKey));
            return items.remove(itemKey);
        } finally {
            lock.writeLock().unlock();
        }
    }

    @Override
    public Set<Entry<String, JsonNode>> entrySet() {
        return Collections.unmodifiableMap(items).entrySet();
    }

    @Override
    public Set<String> keySet() {
        return Collections.unmodifiableSet(items.keySet());
    }

    @Override
    public Collection<JsonNode> values() {
        return Collections.unmodifiableCollection(items.values());
    }

    NavigableMap<String, JsonNode> tailMap(String from, boolean inclusive) {
        return Collections.unmodifiableNavigableMap(items.tailMap(from, inclusive));
    }

    NavigableMap<String, JsonNode> subMap(String from, boolean fromInclusive, String to, boolean toInclusive) {
        return Collections.unmodifiableNavigableMap(items.subMap(from, fromInclusive, to, toInclusive));
    }

    /** Reads an index that no write can change meanwhile, building it with {@code newIndex} when it is not there. */
    <T> T readIndex(DynamoDbGsiRows.Key key, Supplier<DynamoDbGsiRows> newIndex, Function<DynamoDbGsiRows, T> read) {
        lock.readLock().lock();
        try {
            DynamoDbGsiRows index = indexes.get(key);
            if (index != null) {
                return read.apply(index);
            }
        } finally {
            lock.readLock().unlock();
        }
        lock.writeLock().lock();
        try {
            return read.apply(indexes.computeIfAbsent(key, ignored -> {
                DynamoDbGsiRows index = newIndex.get();
                items.forEach(index::put);
                return index;
            }));
        } finally {
            lock.writeLock().unlock();
        }
    }

    /** Drops every index, so that one of a deleted index costs no more writes. Those still in use are built again. */
    void dropIndexes() {
        lock.writeLock().lock();
        try {
            indexes.clear();
        } finally {
            lock.writeLock().unlock();
        }
    }
}
