package io.floci.aws.services.dynamodb;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Set;

/**
 * An item read from a table whose engine keeps items in a form of its own. It is read only: a caller that wants to
 * change it takes a {@code deepCopy}.
 */
public interface DynamoDbHeldItem {

    /** The size DynamoDB counts for the item, known since it was stored. */
    int storedSize();

    /** Those of these attributes that the item has. The others are not read. */
    ObjectNode only(Set<String> names);

    /** A copy for an update to change, which is a {@link DynamoDbItemDraft}. */
    ObjectNode draft();

    /** The same item without the memory it shares with other items of its table. */
    JsonNode apart();

    /** What to keep of an item once its request is done, for example in a stream. */
    static JsonNode toKeep(JsonNode item) {
        return item instanceof DynamoDbHeldItem held ? held.apart() : item;
    }

    /** A copy of an item that shares nothing with it. */
    static JsonNode copyOf(JsonNode item) {
        return item instanceof DynamoDbHeldItem held ? held.apart() : item.deepCopy();
    }
}
