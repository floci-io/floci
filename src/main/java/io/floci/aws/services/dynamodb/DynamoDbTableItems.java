package io.floci.aws.services.dynamodb;

import io.floci.aws.services.dynamodb.model.GlobalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.LocalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.TableDefinition;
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
import java.util.stream.Stream;

/**
 * The items of one table by item key, and the rows of its secondary indexes. An index is built by
 * {@link #updateIndexes}, or when it is first read. {@link #put} and {@link #remove} are the only ways to change the
 * items, and they change the indexes under the same lock, so a read of an index sees every write that has returned
 * and each item once.
 */
final class DynamoDbTableItems extends AbstractMap<String, JsonNode> {

    private final ConcurrentSkipListMap<String, JsonNode> items = new ConcurrentSkipListMap<>();
    private final Map<DynamoDbIndexRows.Key, DynamoDbIndexRows> indexes = new HashMap<>();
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

    /** The items between two positions, in the read direction from the first to the second. */
    NavigableMap<String, JsonNode> range(String from, String to, boolean forward) {
        return DynamoDbSortableKey.range(items, from, to, forward);
    }

    /** Reads an index that no write can change meanwhile, building it with {@code newIndex} when it is not there. */
    <T> T readIndex(DynamoDbIndexRows.Key key, Supplier<DynamoDbIndexRows> newIndex,
                    Function<DynamoDbIndexRows, T> read) {
        lock.readLock().lock();
        try {
            DynamoDbIndexRows index = indexes.get(key);
            if (index != null) {
                return read.apply(index);
            }
        } finally {
            lock.readLock().unlock();
        }
        lock.writeLock().lock();
        try {
            return read.apply(index(key, newIndex));
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Drops the indexes the table no longer has and builds its new ones, so that each write from now on keeps them
     * sorted and the first read finds them.
     */
    void updateIndexes(TableDefinition table) {
        Map<DynamoDbIndexRows.Key, DynamoDbAccessPath> accessPaths = new HashMap<>();
        Stream.concat(table.getGlobalSecondaryIndexes().stream().map(GlobalSecondaryIndex::getKeySchema),
                table.getLocalSecondaryIndexes().stream().map(LocalSecondaryIndex::getKeySchema)).forEach(keySchema -> {
            DynamoDbAccessPath accessPath = DynamoDbAccessPath.ofKeySchema(table, keySchema);
            accessPaths.put(DynamoDbIndexRows.Key.of(accessPath), accessPath);
        });
        lock.writeLock().lock();
        try {
            indexes.keySet().retainAll(accessPaths.keySet());
            accessPaths.forEach((key, accessPath) -> index(key, () -> new DynamoDbIndexRows(table, accessPath)));
        } finally {
            lock.writeLock().unlock();
        }
    }

    private DynamoDbIndexRows index(DynamoDbIndexRows.Key key, Supplier<DynamoDbIndexRows> newIndex) {
        return indexes.computeIfAbsent(key, ignored -> {
            DynamoDbIndexRows index = newIndex.get();
            items.forEach(index::put);
            return index;
        });
    }
}
