package io.floci.aws.services.dynamodb.v2;

import io.floci.aws.services.dynamodb.DynamoDbAccessPath;
import io.floci.aws.services.dynamodb.DynamoDbHeldItem;
import io.floci.aws.services.dynamodb.DynamoDbItemKey;
import io.floci.aws.services.dynamodb.DynamoDbPage;
import io.floci.aws.services.dynamodb.DynamoDbRange;
import io.floci.aws.services.dynamodb.DynamoDbTableItems;
import io.floci.aws.services.dynamodb.model.GlobalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.LocalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import tools.jackson.databind.JsonNode;

import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.ToIntFunction;
import java.util.stream.Stream;

/**
 * The items of one table by item key, and the rows of its secondary indexes. An index is built by
 * {@link #updateIndexes}, or when it is first read.
 *
 * <p>{@link #put} and {@link #remove} are the only ways to change the items. A write appends to the blocks, changes the
 * sorted keys of the table and its indexes, and then publishes all of it as one {@link State}. So a read needs no lock,
 * sees every write that has returned, and each item once. A write that leaves too many holes behind
 * ({@link DynamoDbVacuumPolicy}) vacuums the blocks with the most holes, one after the other.
 */
public final class DynamoDbBlockItems extends AbstractMap<String, JsonNode> implements DynamoDbTableItems {

    // So that no write waits for all of a large vacuum. The next write goes on with it.
    private static final int MOST_BLOCKS_PER_WRITE = 8;

    /** Everything a reader needs. It never changes. */
    private record State(DynamoDbItemsSnapshot table,
                         Map<DynamoDbAccessPath.IndexKey, DynamoDbBlockIndexRows.Rows> indexes) {
    }

    /** An index and its sorted keys. Its slot is where the records of the items have its key. */
    private record Index(DynamoDbAccessPath.IndexKey id, DynamoDbBlockIndexRows rows, int slot,
                         DynamoDbSortedPages<DynamoDbItemBlocks.Block[]> pages) {
    }

    /** What the records of the items hold. A write calculates it before the lock and compares this object under it. */
    private record Layout(List<String> keyNames, List<Index> indexes, int slots) {
    }

    /** An item as it goes into the blocks. */
    private record Prepared(Layout layout, DynamoDbItemFormat.Encoded item, byte[][] indexKeys) {
    }

    private final DynamoDbItemBlocks blocks = new DynamoDbItemBlocks();
    private final DynamoDbSortedPages<DynamoDbItemBlocks.Block[]> table = pages(0);
    private volatile Layout layout = new Layout(List.of(), List.of(), 0);
    private volatile State state;
    // Only for writers. Taken last: no code that runs under it takes an item or table lock.
    private final ReentrantLock lock = new ReentrantLock();

    private final DynamoDbVacuumPolicy vacuumPolicy;

    public DynamoDbBlockItems() {
        this(DynamoDbVacuumPolicy.USUAL);
    }

    DynamoDbBlockItems(DynamoDbVacuumPolicy vacuumPolicy) {
        this.vacuumPolicy = vacuumPolicy;
        publish();
    }

    /** @param key which key of a record sorts the pages: 0 for the one of the table, or an index slot from 1 */
    private static DynamoDbSortedPages<DynamoDbItemBlocks.Block[]> pages(int key) {
        return new DynamoDbSortedPages<>((searched, blocks, position) ->
                DynamoDbItemBlocks.compare(searched, blocks, position, key));
    }

    private void publish() {
        DynamoDbItemBlocks.Block[] all = blocks.all();
        Map<DynamoDbAccessPath.IndexKey, DynamoDbBlockIndexRows.Rows> indexes =
                HashMap.newHashMap(layout.indexes.size());
        for (Index index : layout.indexes) {
            indexes.put(index.id, new DynamoDbBlockIndexRows.Rows(index.rows, index.slot, index.pages.version(all)));
        }
        state = new State(new DynamoDbItemsSnapshot(table.version(all)), indexes);
    }

    @Override
    public JsonNode get(Object itemKey) {
        return snapshot().get(itemKey);
    }

    @Override
    public boolean containsKey(Object itemKey) {
        return snapshot().containsKey(itemKey);
    }

    @Override
    public int size() {
        return snapshot().size();
    }

    @Override
    public DynamoDbItemsSnapshot snapshot() {
        return state.table;
    }

    @Override
    public Map<String, JsonNode> snapshotToKeep() {
        DynamoDbItemsSnapshot now = snapshot();
        Map<String, JsonNode> kept = HashMap.newHashMap(now.size());
        now.forEach((itemKey, item) -> kept.put(itemKey, DynamoDbHeldItem.toKeep(item)));
        return kept;
    }

    /** The item before is read when the caller asks for its attributes. */
    @Override
    public JsonNode put(String itemKey, JsonNode item) {
        byte[] key = DynamoDbItemKeyBytes.of(itemKey);
        Prepared early = prepared(item);
        lock.lock();
        try {
            // The indexes can change between the preparation and the lock.
            Prepared prepared = early.layout == layout ? early : prepared(item);
            long before = table.get(key, blocks.all());
            byte[][] keysBefore = indexKeys(before);
            long position = blocks.add(prepared.item, key, prepared.indexKeys);
            table.put(key, position, blocks.all());
            for (Index index : layout.indexes) {
                byte[] rowKey = prepared.indexKeys[index.slot];
                byte[] rowKeyBefore = keysBefore[index.slot];
                if (rowKeyBefore != null && !Arrays.equals(rowKeyBefore, rowKey)) {
                    index.pages.remove(DynamoDbRowKey.whole(rowKeyBefore, key), blocks.all());
                }
                if (rowKey != null) {
                    index.pages.put(DynamoDbRowKey.whole(rowKey, key), position, blocks.all());
                }
            }
            DynamoDbItemBlocks.Item left = left(before);
            vacuum();
            return read(left);
        } finally {
            publish();
            lock.unlock();
        }
    }

    private Prepared prepared(JsonNode item) {
        Layout current = layout;
        byte[][] indexKeys = new byte[current.slots][];
        for (Index index : current.indexes) {
            indexKeys[index.slot] = index.rows.keyOf(item);
        }
        return new Prepared(current, DynamoDbItemFormat.encode(item, current.keyNames), indexKeys);
    }

    /** The keys an item has in the indexes, by slot. */
    private byte[][] indexKeys(long position) {
        byte[][] keys = new byte[layout.slots][];
        if (position != DynamoDbSortedPages.NONE) {
            for (Index index : layout.indexes) {
                keys[index.slot] = DynamoDbItemBlocks.key(blocks.all(), position, 1 + index.slot);
            }
        }
        return keys;
    }

    /** Leaves the old version of an item behind, if there is one. */
    private DynamoDbItemBlocks.Item left(long position) {
        if (position == DynamoDbSortedPages.NONE) {
            return null;
        }
        DynamoDbItemBlocks.Item item = DynamoDbItemBlocks.item(blocks.all(), position);
        blocks.leave(position);
        return item;
    }

    /** Vacuums a few blocks when there are too many holes. */
    private void vacuum() {
        for (int vacuumed = 0; vacuumed < MOST_BLOCKS_PER_WRITE
                && vacuumPolicy.tooManyHoles(blocks.holeBytes(), blocks.livingBytes()); vacuumed++) {
            int emptiest = blocks.emptiest();
            if (emptiest < 0) {
                break;
            }
            vacuum(emptiest);
        }
    }

    /** Moves the items that are still in a block to the newest one. The block goes with the last of them. */
    private void vacuum(int block) {
        DynamoDbItemBlocks.Block[] source = blocks.all();
        int end = blocks.end(block);
        int length;
        for (int offset = 0; offset < end; offset += length) {
            long position = DynamoDbSortedPages.position(block, offset);
            length = DynamoDbItemBlocks.recordLength(source, position);
            byte[] key = DynamoDbItemBlocks.key(source, position, 0);
            if (table.get(key, blocks.all()) != position) {
                continue;
            }
            byte[][] indexKeys = indexKeys(position);
            long moved = blocks.copy(position);
            table.put(key, moved, blocks.all());
            for (Index index : layout.indexes) {
                if (indexKeys[index.slot] != null) {
                    index.pages.put(DynamoDbRowKey.whole(indexKeys[index.slot], key), moved, blocks.all());
                }
            }
            blocks.leave(position);
        }
    }

    @Override
    public JsonNode remove(Object itemKey) {
        byte[] key = DynamoDbItemKeyBytes.of((String) itemKey);
        lock.lock();
        try {
            long before = table.remove(key, blocks.all());
            byte[][] keysBefore = indexKeys(before);
            for (Index index : layout.indexes) {
                if (keysBefore[index.slot] != null) {
                    index.pages.remove(DynamoDbRowKey.whole(keysBefore[index.slot], key), blocks.all());
                }
            }
            DynamoDbItemBlocks.Item left = left(before);
            vacuum();
            return read(left);
        } finally {
            publish();
            lock.unlock();
        }
    }

    @Override
    public Set<Entry<String, JsonNode>> entrySet() {
        return snapshot().entrySet();
    }

    /** The key itself, or the next possible one. */
    private static byte[] first(String key, boolean inclusive) {
        byte[] bytes = DynamoDbItemKeyBytes.of(key);
        return inclusive ? bytes : Arrays.copyOf(bytes, bytes.length + 1);
    }

    @Override
    public DynamoDbPage read(TableDefinition table, DynamoDbRange range, Predicate<JsonNode> matches,
                             ToIntFunction<JsonNode> sizeOf, int maxRows, int maxBytes) {
        DynamoDbAccessPath accessPath = range.accessPath();
        Iterable<Entry<String, JsonNode>> rows;
        if (accessPath.isIndex()) {
            rows = index(accessPath.indexKey(), () -> new DynamoDbBlockIndexRows(table, accessPath))
                    .range(table, range);
        } else {
            rows = snapshot().range(position(table, range.from(), range.forward()),
                    position(table, range.to(), range.forward()), range.forward());
        }
        return DynamoDbPage.read(rows, matches, sizeOf, maxRows, maxBytes);
    }

    private static byte[] position(TableDefinition table, DynamoDbRange.Edge edge, boolean forward) {
        return switch (edge) {
            case DynamoDbRange.HashEdge hash -> DynamoDbItemKeyBytes.position(hash.hash(), hash.before());
            case DynamoDbRange.StartKeyEdge start -> first(DynamoDbItemKey.of(table, start.startKey()), !forward);
            case DynamoDbRange.KeyEdge key ->
                    DynamoDbItemKeyBytes.of(DynamoDbItemKey.position(table, key.key(), key.before()));
        };
    }

    /** The rows of an index at one point in time. It is built with {@code newIndex} when it is not there. */
    private DynamoDbBlockIndexRows.Rows index(DynamoDbAccessPath.IndexKey key,
                                              Supplier<DynamoDbBlockIndexRows> newIndex) {
        DynamoDbBlockIndexRows.Rows rows = state.indexes.get(key);
        if (rows != null) {
            return rows;
        }
        lock.lock();
        try {
            if (!state.indexes.containsKey(key)) {
                rebuild(layout.keyNames, List.of(Map.entry(key, newIndex.get())));
                publish();
            }
            return state.indexes.get(key);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean updateIndexes(TableDefinition table) {
        Map<DynamoDbAccessPath.IndexKey, DynamoDbBlockIndexRows> wanted = new LinkedHashMap<>();
        Stream.concat(table.getGlobalSecondaryIndexes().stream().map(GlobalSecondaryIndex::getKeySchema),
                table.getLocalSecondaryIndexes().stream().map(LocalSecondaryIndex::getKeySchema)).forEach(keySchema -> {
            DynamoDbAccessPath accessPath = DynamoDbAccessPath.ofKeySchema(table, keySchema);
            wanted.put(accessPath.indexKey(), new DynamoDbBlockIndexRows(table, accessPath));
        });
        lock.lock();
        try {
            // The slot of a deleted index stays until the table gets a new one.
            List<Index> kept = layout.indexes.stream().filter(index -> wanted.containsKey(index.id)).toList();
            if (kept.size() < layout.indexes.size()) {
                layout = new Layout(layout.keyNames, kept, layout.slots);
            }
            kept.forEach(index -> wanted.remove(index.id));
            List<String> names = keyNames(table);
            if (wanted.isEmpty() && layout.keyNames.containsAll(names)) {
                return false;
            }
            rebuild(layout.keyNames.containsAll(names) ? layout.keyNames : names, List.copyOf(wanted.entrySet()));
            return true;
        } finally {
            publish();
            lock.unlock();
        }
    }

    private static List<String> keyNames(TableDefinition table) {
        return Stream.of(Stream.of(table.getKeySchema()),
                        table.getGlobalSecondaryIndexes().stream().map(GlobalSecondaryIndex::getKeySchema),
                        table.getLocalSecondaryIndexes().stream().map(LocalSecondaryIndex::getKeySchema))
                .flatMap(schemas -> schemas).flatMap(List::stream)
                .map(KeySchemaElement::getAttributeName).distinct().toList();
    }

    /**
     * Writes all items to new blocks in the order of their keys, with the positions of these attributes and the keys
     * of the indexes there are and the new ones. Readers go on with the old blocks until it is published.
     */
    private void rebuild(List<String> keyNames,
                         List<Entry<DynamoDbAccessPath.IndexKey, DynamoDbBlockIndexRows>> newIndexes) {
        Layout old = layout;
        DynamoDbItemBlocks.Block[] source = blocks.all();
        List<Index> indexes = new ArrayList<>();
        for (Index index : old.indexes) {
            indexes.add(new Index(index.id, index.rows, indexes.size(), pages(1 + indexes.size())));
        }
        for (Entry<DynamoDbAccessPath.IndexKey, DynamoDbBlockIndexRows> index : newIndexes) {
            indexes.add(new Index(index.getKey(), index.getValue(), indexes.size(), pages(1 + indexes.size())));
        }
        layout = new Layout(keyNames, List.copyOf(indexes), indexes.size());
        blocks.startAgain(keyNames, indexes.size());
        table.moveAll(position -> {
            DynamoDbItemBlocks.Item item = DynamoDbItemBlocks.item(source, position);
            byte[] key = DynamoDbItemBlocks.key(source, position, 0);
            byte[][] indexKeys = new byte[indexes.size()][];
            for (Index index : indexes) {
                indexKeys[index.slot] = index.slot < old.indexes.size()
                        ? DynamoDbItemBlocks.key(source, position, 1 + old.indexes.get(index.slot).slot)
                        : index.rows.keyOf(item.read());
            }
            long moved = blocks.add(DynamoDbItemFormat.encode(item.read(), keyNames), key, indexKeys);
            for (Index index : indexes) {
                if (indexKeys[index.slot] != null) {
                    index.pages.put(DynamoDbRowKey.whole(indexKeys[index.slot], key), moved, blocks.all());
                }
            }
            return moved;
        });
    }

    /** What the items of a table need, and the blocks that hold them with their holes. */
    record Usage(int items, long itemBytes, int blocks, long blockBytes) {
    }

    Usage usage() {
        lock.lock();
        try {
            List<DynamoDbItemBlocks.Block> held = Arrays.stream(blocks.all()).filter(Objects::nonNull).toList();
            return new Usage(table.size(), blocks.livingBytes(), held.size(),
                    held.stream().mapToLong(DynamoDbItemBlocks.Block::length).sum());
        } finally {
            lock.unlock();
        }
    }

    private static JsonNode read(DynamoDbItemBlocks.Item item) {
        return item == null ? null : item.read();
    }
}
