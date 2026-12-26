package io.floci.aws.services.dynamodb.v1;

import io.floci.aws.services.dynamodb.DynamoDbAccessPath;
import io.floci.aws.services.dynamodb.DynamoDbItemKey;
import io.floci.aws.services.dynamodb.DynamoDbPage;
import io.floci.aws.services.dynamodb.DynamoDbRange;
import io.floci.aws.services.dynamodb.DynamoDbSortableKey;
import io.floci.aws.services.dynamodb.DynamoDbTableItems;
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
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.ToIntFunction;
import java.util.stream.Stream;

/**
 * The items of one table by item key, and the rows of its secondary indexes. An index is built by
 * {@link #updateIndexes}, or when it is first read. {@link #put} and {@link #remove} are the only ways to change the
 * items, and they change the indexes under the same lock, so a read of an index sees every write that has returned
 * and each item once.
 */
public final class DynamoDbMapItems extends AbstractMap<String, JsonNode> implements DynamoDbTableItems {

    private final ConcurrentSkipListMap<String, JsonNode> items = new ConcurrentSkipListMap<>();
    private final Map<DynamoDbAccessPath.IndexKey, DynamoDbIndexRows> indexes = new HashMap<>();
    // Taken last: no code that runs under it takes an item or table lock.
    private final ReadWriteLock lock = new ReentrantReadWriteLock();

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

    @Override
    public Map<String, JsonNode> snapshot() {
        return new HashMap<>(items);
    }

    @Override
    public DynamoDbPage read(TableDefinition table, DynamoDbRange range, Predicate<JsonNode> matches,
                             ToIntFunction<JsonNode> sizeOf, int maxRows, int maxBytes) {
        DynamoDbAccessPath accessPath = range.accessPath();
        if (accessPath.isIndex()) {
            return readIndex(accessPath.indexKey(), () -> new DynamoDbIndexRows(table, accessPath),
                    index -> DynamoDbPage.read(index.range(range).entrySet(), matches, sizeOf, maxRows, maxBytes)
                            .withOwnEntries());
        }
        NavigableMap<String, JsonNode> rows = DynamoDbSortableKey.range(items,
                position(table, range.from(), range.forward()), position(table, range.to(), range.forward()),
                range.forward());
        return DynamoDbPage.read(rows.entrySet(), matches, sizeOf, maxRows, maxBytes);
    }

    private static String position(TableDefinition table, DynamoDbRange.Edge edge, boolean forward) {
        return switch (edge) {
            case DynamoDbRange.HashEdge(String hash, boolean before) -> before ? hash : after(hash);
            case DynamoDbRange.StartKeyEdge(JsonNode startKey) -> {
                String itemKey = DynamoDbItemKey.of(table, startKey);
                // The next possible key.
                yield forward ? itemKey + '\0' : itemKey;
            }
            case DynamoDbRange.KeyEdge(JsonNode key, boolean before) -> DynamoDbItemKey.position(table, key, before);
        };
    }

    // Any character can follow the hash in an item key, so the position is behind the last digit of the hash.
    private static String after(String hash) {
        int last = hash.length() - 1;
        return hash.substring(0, last) + (char) (hash.charAt(last) + 1);
    }

    /** Reads an index that no write can change meanwhile, building it with {@code newIndex} when it is not there. */
    <T> T readIndex(DynamoDbAccessPath.IndexKey key, Supplier<DynamoDbIndexRows> newIndex,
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

    @Override
    public boolean updateIndexes(TableDefinition table) {
        Map<DynamoDbAccessPath.IndexKey, DynamoDbAccessPath> accessPaths = new HashMap<>();
        Stream.concat(table.getGlobalSecondaryIndexes().stream().map(GlobalSecondaryIndex::getKeySchema),
                table.getLocalSecondaryIndexes().stream().map(LocalSecondaryIndex::getKeySchema)).forEach(keySchema -> {
            DynamoDbAccessPath accessPath = DynamoDbAccessPath.ofKeySchema(table, keySchema);
            accessPaths.put(accessPath.indexKey(), accessPath);
        });
        lock.writeLock().lock();
        try {
            indexes.keySet().retainAll(accessPaths.keySet());
            accessPaths.forEach((key, accessPath) -> index(key, () -> new DynamoDbIndexRows(table, accessPath)));
        } finally {
            lock.writeLock().unlock();
        }
        return false;
    }

    private DynamoDbIndexRows index(DynamoDbAccessPath.IndexKey key, Supplier<DynamoDbIndexRows> newIndex) {
        return indexes.computeIfAbsent(key, ignored -> {
            DynamoDbIndexRows index = newIndex.get();
            items.forEach(index::put);
            return index;
        });
    }
}
