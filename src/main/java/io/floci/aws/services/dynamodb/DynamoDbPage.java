package io.floci.aws.services.dynamodb;

import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

/** The rows of a page, their size, whether the range has a row after them, and whether that one matches. */
public record DynamoDbPage(List<Row> rows, int bytes, boolean hasNext, boolean nextMatches) {

    /** An item by the key that sorted it, and its size in the page. */
    public record Row(Map.Entry<String, JsonNode> entry, int size) {

        public JsonNode item() {
            return entry.getValue();
        }

        /** The hash of the partition key of the table or index that was read. Only a Scan needs it. */
        String hash() {
            return entry.getKey().substring(0, DynamoDbKeyHash.HEX_LENGTH);
        }
    }

    /**
     * Reads a range in its order until the page holds {@code maxRows} rows, or rows of {@code maxBytes}. The rows
     * that match a key condition are the first ones of the range, so the first other row ends the read.
     *
     * @param range items by keys that start with the hash of their partition key, in the order of the read
     */
    public static DynamoDbPage read(Iterable<Map.Entry<String, JsonNode>> range, Predicate<JsonNode> matches,
                             ToIntFunction<JsonNode> sizeOf, int maxRows, int maxBytes) {
        List<Row> page = new ArrayList<>();
        int bytes = 0;
        for (Map.Entry<String, JsonNode> entry : range) {
            JsonNode item = entry.getValue();
            boolean matched = matches.test(item);
            if (!matched || maxRows <= page.size() || maxBytes <= bytes) {
                return new DynamoDbPage(page, bytes, true, matched);
            }
            int size = sizeOf.applyAsInt(item);
            page.add(new Row(entry, size));
            bytes += size;
        }
        return new DynamoDbPage(page, bytes, false, false);
    }

    /** This page with entries of its own, for a range whose map changes its entries later. */
    public DynamoDbPage withOwnEntries() {
        return new DynamoDbPage(rows.stream().map(row -> new Row(Map.Entry.copyOf(row.entry()), row.size())).toList(),
                bytes, hasNext, nextMatches);
    }
}
