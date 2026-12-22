package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableSet;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;
import java.util.stream.Stream;

/**
 * The rows of one global secondary index in the order DynamoDB reads them: by the hash of the index partition
 * key, then by the order of a Query. Partition keys that share a hash stay apart.
 * {@link DynamoDbTableItems} guards every call with its lock.
 */
final class DynamoDbGsiRows {

    /** What decides which items the index holds and their order. A recreated index with the same key shares it. */
    record Key(List<String> partitionKeyNames, List<String> sortKeyNames, Map<String, String> keyTypes) {

        static Key of(DynamoDbAccessPath accessPath) {
            return new Key(accessPath.partitionKeyNames(), accessPath.sortKeyNames(), accessPath.keyTypes());
        }
    }

    /**
     * An item of the index, or a position to read from or to, which has no item key. A position lies before
     * (side -1) or after (side 1) every item that has its hash and the key attributes it holds, so one without
     * any spans every partition with its hash.
     */
    record Row(String hash, JsonNode item, byte[] tieHash, String itemKey, int side) {

        static Row position(String hash, JsonNode key, boolean before) {
            return new Row(hash, key, null, null, before ? -1 : 1);
        }
    }

    /** The rows of a page, their size, and the row after them, null at the end of the range. */
    record Page(List<Row> rows, int bytes, Row next, boolean nextMatches) {
    }

    private final DynamoDbAccessPath accessPath;
    private final List<String> partitionKeyNames;
    private final List<String> indexKeyNames;
    private final List<String> tieKeyNames;
    private final List<String> tableKeyNames;
    private final NavigableSet<Row> rows = new TreeSet<>(this::compare);
    private final Map<String, Row> rowsByItemKey = new HashMap<>();

    DynamoDbGsiRows(TableDefinition table, DynamoDbAccessPath accessPath) {
        this.accessPath = accessPath;
        this.partitionKeyNames = accessPath.partitionKeyNames();
        this.indexKeyNames = Stream.concat(partitionKeyNames.stream(), accessPath.sortKeyNames().stream()).toList();
        this.tieKeyNames = DynamoDbKeyHash.indexTieKeyNames(table, accessPath);
        this.tableKeyNames = table.getKeySchema().stream().map(KeySchemaElement::getAttributeName).toList();
    }

    void put(String itemKey, JsonNode item) {
        remove(itemKey);
        if (accessPath.contains(item)) {
            Row row = row(item, itemKey, 0);
            rows.add(row);
            rowsByItemKey.put(itemKey, row);
        }
    }

    void remove(String itemKey) {
        Row row = rowsByItemKey.remove(itemKey);
        if (row != null) {
            rows.remove(row);
        }
    }

    /** The position right after the row a start key names in the read direction, whether or not it still exists. */
    Row after(JsonNode exclusiveStartKey, boolean forward) {
        return row(exclusiveStartKey, null, forward ? 1 : -1);
    }

    /**
     * Reads from one position towards another until the page holds {@code maxRows} rows, or rows of {@code maxBytes}.
     * The rows that match a key condition follow {@code from} without a gap, so the first other row ends the read.
     */
    Page read(Row from, Row to, boolean forward, Predicate<JsonNode> matches, ToIntFunction<JsonNode> sizeOf,
              int maxRows, int maxBytes) {
        List<Row> page = new ArrayList<>();
        int bytes = 0;
        NavigableSet<Row> range = forward ? rows.subSet(from, false, to, false)
                : rows.subSet(to, false, from, false).descendingSet();
        for (Row row : range) {
            boolean matched = matches.test(row.item());
            if (!matched || maxRows <= page.size() || maxBytes <= bytes) {
                return new Page(page, bytes, row, matched);
            }
            page.add(row);
            bytes += sizeOf.applyAsInt(row.item());
        }
        return new Page(page, bytes, null, false);
    }

    private Row row(JsonNode item, String itemKey, int side) {
        return new Row(DynamoDbKeyHash.hex(item, partitionKeyNames), item,
                DynamoDbKeyHash.of(item, tieKeyNames), itemKey, side);
    }

    private int compare(Row a, Row b) {
        int order = a.hash().compareTo(b.hash());
        if (order != 0) {
            return order;
        }
        for (String name : indexKeyNames) {
            JsonNode aValue = a.item().get(name);
            JsonNode bValue = b.item().get(name);
            if (aValue == null || bValue == null) {
                return compareSides(a, aValue == null, b, bValue == null);
            }
            order = compareValues(aValue, bValue);
            if (order != 0) {
                return order;
            }
        }
        if (a.tieHash() == null || b.tieHash() == null) {
            return compareSides(a, a.tieHash() == null, b, b.tieHash() == null);
        }
        order = Arrays.compareUnsigned(a.tieHash(), b.tieHash());
        for (int i = 0; order == 0 && i < tableKeyNames.size(); i++) {
            order = compareValues(a.item().get(tableKeyNames.get(i)), b.item().get(tableKeyNames.get(i)));
        }
        if (order != 0) {
            return order;
        }
        return a.itemKey() == null || b.itemKey() == null
                ? Integer.compare(a.side(), b.side()) : a.itemKey().compareTo(b.itemKey());
    }

    // Earlier versions stored B keys that are not base64, and items without a table key attribute. The order must
    // hold for them too, or a write fails halfway. Two such keys can have the same bytes, and a condition tells
    // them apart by their text.
    private static int compareValues(JsonNode a, JsonNode b) {
        if (a == null || b == null) {
            return Boolean.compare(a != null, b != null);
        }
        if (!a.has("B") || !b.has("B")) {
            return ExpressionEvaluator.compareAttributeValues(a, b);
        }
        int order = Arrays.compareUnsigned(DynamoDbKeyHash.bytesOf(a), DynamoDbKeyHash.bytesOf(b));
        return order != 0 ? order : JsonNodes.asText(a.get("B")).compareTo(JsonNodes.asText(b.get("B")));
    }

    /** Orders rows that share every key attribute both hold. The position that holds fewer spans the other row. */
    private static int compareSides(Row a, boolean aSpans, Row b, boolean bSpans) {
        if (aSpans && bSpans) {
            return Integer.compare(a.side(), b.side());
        }
        return aSpans ? a.side() : -b.side();
    }
}
