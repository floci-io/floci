package io.floci.aws.services.dynamodb;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.TableDefinition;

public final class DynamoDbKeyAttributes {

    private DynamoDbKeyAttributes() {}

    /** The table's key attributes that the item holds, in key schema order; empty for a null item. */
    public static ObjectNode of(JsonNode item, TableDefinition table) {
        ObjectNode keys = JsonNodeFactory.instance.objectNode();
        if (item == null) {
            return keys;
        }
        for (KeySchemaElement element : table.getKeySchema()) {
            String name = element.getAttributeName();
            if (item.has(name)) {
                keys.set(name, item.get(name));
            }
        }
        return keys;
    }
}
