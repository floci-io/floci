package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import tools.jackson.databind.JsonNode;

import java.util.List;

/** The text that names an item in its table and sorts it: the hash of the partition key, that key and the sort key. */
public final class DynamoDbItemKey {

    private DynamoDbItemKey() {
    }

    /** The key of an item, or of the item a request key names. Empty without a partition key. */
    public static String of(TableDefinition table, JsonNode item) {
        return item.get(table.getPartitionKeyName()) == null ? ""
                : of(item, table.getPartitionKeyName(), table.getSortKeyName());
    }

    static String of(JsonNode item, String pkName, String skName) {
        String key = partition(item, pkName);
        JsonNode skAttr = skName == null ? null : item.get(skName);
        if (skAttr == null) {
            return key;
        }
        DynamoDbSortableKey sortable = new DynamoDbSortableKey(key).add(skAttr);
        // Earlier versions stored B keys that are not base64. Their bytes can equal those of another key.
        return skAttr.has("B") ? sortable.textWith(scalar(skAttr)) : sortable.text();
    }

    /** What the keys of all items of a partition start with. */
    public static String partition(JsonNode item, String pkName) {
        return DynamoDbKeyHash.hex(item, List.of(pkName)) + encodeKeySegment(scalar(item.get(pkName)));
    }

    /** The position before or after the items of a partition that have the sort key this holds, or all of them. */
    public static String position(TableDefinition table, JsonNode key, boolean before) {
        String sortKeyName = table.getSortKeyName();
        DynamoDbSortableKey position = new DynamoDbSortableKey(partition(key, table.getPartitionKeyName()));
        if (sortKeyName != null && (before || key.has(sortKeyName))) {
            // Earlier versions stored items without a sort key. They come before this position, so no Query reads them.
            position.add(key.get(sortKeyName));
        }
        return position.position(before);
    }

    /** The key that versions before the hash gave an item. */
    static String older(JsonNode item, String pkName, String skName) {
        String key = encodeKeySegment(scalar(item.get(pkName)));
        return skName == null ? key : key + "#" + encodeKeySegment(scalar(item.get(skName)));
    }

    // '#' separates composite key segments in the in-memory map. Escape it and the escape
    // character inside each segment so legal string key values cannot produce the same map key.
    private static String encodeKeySegment(String value) {
        if (value == null) {
            return "";
        }
        if (value.indexOf('#') < 0 && value.indexOf('\\') < 0) {
            return value;
        }
        return value.replace("\\", "\\\\").replace("#", "\\#");
    }

    private static String scalar(JsonNode attrValue) {
        if (attrValue == null) {
            return null;
        }
        if (attrValue.has("S")) {
            return JsonNodes.asText(attrValue.get("S"));
        }
        if (attrValue.has("N")) {
            return DynamoDbNumberUtils.normalizedOrRaw(JsonNodes.asText(attrValue.get("N")));
        }
        if (attrValue.has("B")) {
            return JsonNodes.asText(attrValue.get("B"));
        }
        return JsonNodes.asText(attrValue.has("BOOL") ? attrValue.get("BOOL") : attrValue);
    }
}
