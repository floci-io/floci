package io.floci.aws.services.dynamodb.v2;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.dynamodb.DynamoDbAccessPath;
import io.floci.aws.services.dynamodb.DynamoDbItemKey;
import io.floci.aws.services.dynamodb.DynamoDbKeyHash;
import io.floci.aws.services.dynamodb.DynamoDbRange;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * One secondary index of a table, global or local: which items it holds, the key that sorts the row of each, and how a
 * range is read. A row is only a key and the position of its item.
 */
final class DynamoDbBlockIndexRows {

    private final DynamoDbAccessPath accessPath;
    private final List<String> partitionKeyNames;
    private final List<String> sortKeyNames;
    private final List<String> tieKeyNames;

    DynamoDbBlockIndexRows(TableDefinition table, DynamoDbAccessPath accessPath) {
        this.accessPath = accessPath;
        this.partitionKeyNames = accessPath.partitionKeyNames();
        this.sortKeyNames = accessPath.sortKeyNames();
        this.tieKeyNames = DynamoDbKeyHash.indexTieKeyNames(table, accessPath);
    }

    /** The key of the row an item gets, or null when the index does not hold it. */
    byte[] keyOf(JsonNode item) {
        return accessPath.contains(item) ? rowKey(item) : null;
    }

    private byte[] rowKey(JsonNode item) {
        DynamoDbRowKey key = partition(item);
        sortKeyNames.forEach(name -> addExact(key, item.get(name)));
        byte[] hash = DynamoDbKeyHash.of(item, tieKeyNames);
        if (tieKeyNames.size() == 1) {
            return key.withTie(hash);
        }
        // The hash is the same for "a" and "bc" as for "ab" and "c". The shorter partition key comes first.
        JsonNode first = tieKeyNames.isEmpty() ? null : item.get(tieKeyNames.getFirst());
        int length = first == null ? 0 : DynamoDbKeyHash.bytesOf(first).length;
        byte[] tie = Arrays.copyOf(hash, hash.length + 2);
        tie[hash.length] = (byte) (length >> 8);
        tie[hash.length + 1] = (byte) length;
        return key.withTie(tie);
    }

    // The hash stands for the values of the partition key.
    private DynamoDbRowKey partition(JsonNode item) {
        DynamoDbRowKey key = new DynamoDbRowKey(DynamoDbKeyHash.hex(item, partitionKeyNames));
        partitionKeyNames.forEach(name -> addText(key, item.get(name)));
        return key;
    }

    private static void addExact(DynamoDbRowKey key, JsonNode value) {
        key.add(value);
        addText(key, value);
    }

    // Earlier versions stored B keys that are not base64. Their bytes can equal those of another key.
    private static void addText(DynamoDbRowKey key, JsonNode value) {
        if (value != null && value.has("B")) {
            key.add(JsonNodes.asText(value.get("B")).getBytes(StandardCharsets.UTF_8));
        }
    }

    /** The rows of the index as they were at one point in time. */
    record Rows(DynamoDbBlockIndexRows index, int slot, DynamoDbSortedPages<DynamoDbItemBlocks.Block[]>.Version pages,
                DynamoDbItemHome.Reader reader) {

        /** The items of a range in its read direction, each by the hash of its partition key. */
        Iterable<Map.Entry<String, JsonNode>> range(TableDefinition table, DynamoDbRange range) {
            DynamoDbItemHome.Reader ofPage = reader.ofPage();
            return pages.rows(index.position(table, range.from(), range.forward()),
                    index.position(table, range.to(), range.forward()), range.forward(),
                    position -> row(ofPage, position));
        }

        private Map.Entry<String, JsonNode> row(DynamoDbItemHome.Reader reader, long position) {
            return new DynamoDbItemsSnapshot.Row(reader.read(pages.blocks(), position).read(),
                    () -> DynamoDbRowKey.hash(DynamoDbItemBlocks.key(pages.blocks(), position, 1 + slot)));
        }
    }

    private byte[] position(TableDefinition table, DynamoDbRange.Edge edge, boolean forward) {
        return switch (edge) {
            case DynamoDbRange.HashEdge(String hash, boolean before) -> new DynamoDbRowKey(hash).position(before);
            case DynamoDbRange.KeyEdge(JsonNode key, boolean before) -> position(key, before);
            case DynamoDbRange.StartKeyEdge(JsonNode startKey) -> {
                byte[] key = DynamoDbRowKey.whole(
                        rowKey(startKey), DynamoDbItemKeyBytes.of(DynamoDbItemKey.of(table, startKey)));
                // Forward, the next possible key.
                yield forward ? Arrays.copyOf(key, key.length + 1) : key;
            }
        };
    }

    /** The position before or after every row that has the index key attributes the key holds. */
    private byte[] position(JsonNode key, boolean before) {
        DynamoDbRowKey prefix = partition(key);
        for (String name : sortKeyNames) {
            if (!key.has(name)) {
                break;
            }
            addExact(prefix, key.get(name));
        }
        return prefix.position(before);
    }
}
