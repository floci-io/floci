package io.floci.aws.services.dynamodb;

import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

/** The rows of a page, their size, and the row after them, null at the end of the range. */
record DynamoDbPage(List<DynamoDbScanRows.Row> rows, int bytes, DynamoDbScanRows.Row next, boolean nextMatches) {

    /**
     * Reads a range in its order until the page holds {@code maxRows} rows, or rows of {@code maxBytes}. The rows
     * that match a key condition are the first ones of the range, so the first other row ends the read. Every key
     * of the range starts with the hash of its partition key.
     */
    static DynamoDbPage read(NavigableMap<String, JsonNode> range, Predicate<JsonNode> matches,
                             ToIntFunction<JsonNode> sizeOf, int maxRows, int maxBytes) {
        List<DynamoDbScanRows.Row> page = new ArrayList<>();
        int bytes = 0;
        for (Map.Entry<String, JsonNode> entry : range.entrySet()) {
            JsonNode item = entry.getValue();
            DynamoDbScanRows.Row row =
                    new DynamoDbScanRows.Row(entry.getKey().substring(0, DynamoDbKeyHash.HEX_LENGTH), item);
            boolean matched = matches.test(item);
            if (!matched || maxRows <= page.size() || maxBytes <= bytes) {
                return new DynamoDbPage(page, bytes, row, matched);
            }
            page.add(row);
            bytes += sizeOf.applyAsInt(item);
        }
        return new DynamoDbPage(page, bytes, null, false);
    }
}
