package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * The rows of one secondary index, stored like the items of a table: in a map sorted by a
 * {@link DynamoDbSortableKey}, which holds the hash of the partition key, the index key, the hash that orders its
 * ties and the table key. That is the order DynamoDB reads in.
 * {@link DynamoDbTableItems} guards every call with its lock.
 */
final class DynamoDbIndexRows {

    /** What decides which items the index holds and their order. A recreated index with the same key shares it. */
    record Key(List<String> partitionKeyNames, List<String> sortKeyNames, Map<String, String> keyTypes) {

        static Key of(DynamoDbAccessPath accessPath) {
            return new Key(accessPath.partitionKeyNames(), accessPath.sortKeyNames(), accessPath.keyTypes());
        }
    }

    private final DynamoDbAccessPath accessPath;
    private final List<String> partitionKeyNames;
    private final List<String> indexKeyNames;
    private final List<String> tieKeyNames;
    private final List<String> tableKeyNames;
    private final NavigableMap<String, JsonNode> rows = new TreeMap<>();
    private final Map<String, String> rowKeysByItemKey = new HashMap<>();

    DynamoDbIndexRows(TableDefinition table, DynamoDbAccessPath accessPath) {
        this.accessPath = accessPath;
        this.partitionKeyNames = accessPath.partitionKeyNames();
        this.indexKeyNames = Stream.concat(partitionKeyNames.stream(), accessPath.sortKeyNames().stream()).toList();
        this.tieKeyNames = DynamoDbKeyHash.indexTieKeyNames(table, accessPath);
        this.tableKeyNames = table.getKeySchema().stream().map(KeySchemaElement::getAttributeName).toList();
    }

    void put(String itemKey, JsonNode item) {
        String rowKeyBefore = rowKeysByItemKey.get(itemKey);
        if (rowKeyBefore != null) {
            // Most updates leave the keys alone. The row then stays where it is, and one search replaces its item.
            if (rows.computeIfPresent(rowKeyBefore, (key, before) -> hasSameKeys(before, item) ? item : null) != null) {
                return;
            }
            rowKeysByItemKey.remove(itemKey);
        }
        if (accessPath.contains(item)) {
            DynamoDbSortableKey key = rowKey(item);
            String rowKey = key.text();
            // Earlier versions stored items without a table key attribute, so two of them can have the same key.
            if (rows.putIfAbsent(rowKey, item) != null) {
                rowKey = key.textWith(itemKey);
                rows.put(rowKey, item);
            }
            rowKeysByItemKey.put(itemKey, rowKey);
        }
    }

    private boolean hasSameKeys(JsonNode before, JsonNode item) {
        return Stream.concat(indexKeyNames.stream(), tableKeyNames.stream())
                .allMatch(name -> Objects.equals(before.get(name), item.get(name)));
    }

    void remove(String itemKey) {
        String rowKey = rowKeysByItemKey.remove(itemKey);
        if (rowKey != null) {
            rows.remove(rowKey);
        }
    }

    /** The position before or after every row whose partition key has this hash. */
    static String position(String hash, boolean before) {
        return new DynamoDbSortableKey(hash).position(before);
    }

    /** The position before or after every row that has the index key attributes the key holds. */
    String position(JsonNode key, boolean before) {
        DynamoDbSortableKey prefix = new DynamoDbSortableKey(DynamoDbKeyHash.hex(key, partitionKeyNames));
        for (String name : indexKeyNames) {
            if (!key.has(name)) {
                break;
            }
            addExact(prefix, key.get(name));
        }
        return prefix.position(before);
    }

    /** The position right after the row a start key names in the read direction, whether or not it still exists. */
    String after(JsonNode exclusiveStartKey, boolean forward) {
        return rowKey(exclusiveStartKey).position(!forward);
    }

    /** The rows between two positions, in the read direction from the first to the second. */
    NavigableMap<String, JsonNode> range(String from, String to, boolean forward) {
        return DynamoDbSortableKey.range(rows, from, to, forward);
    }

    private DynamoDbSortableKey rowKey(JsonNode item) {
        DynamoDbSortableKey key = new DynamoDbSortableKey(DynamoDbKeyHash.hex(item, partitionKeyNames));
        indexKeyNames.forEach(name -> addExact(key, item.get(name)));
        key.add(DynamoDbKeyHash.of(item, tieKeyNames));
        tableKeyNames.forEach(name -> addExact(key, item.get(name)));
        return key;
    }

    // Earlier versions stored B keys that are not base64. Their bytes can equal those of another key.
    private static void addExact(DynamoDbSortableKey key, JsonNode value) {
        key.add(value);
        if (value != null && value.has("B")) {
            key.add(JsonNodes.asText(value.get("B")).getBytes(StandardCharsets.UTF_8));
        }
    }
}
