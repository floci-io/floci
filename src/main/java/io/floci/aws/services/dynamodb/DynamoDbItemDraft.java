package io.floci.aws.services.dynamodb;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * An item while an update changes it, made from the item of an engine that keeps items in a form of its own. The
 * update reads and sets attributes as in any tree. Those it leaves alone stay in the stored form, so that nobody has
 * to read, check or write them again.
 */
public interface DynamoDbItemDraft {

    /** The attributes that were read or set. All others are as they were stored. */
    ObjectNode changed();

    /** The size DynamoDB counts for the item as it is now. */
    int itemSize();

    /** A copy of an item for an update to change. */
    static ObjectNode of(JsonNode item) {
        return item instanceof DynamoDbHeldItem held ? held.draft() : (ObjectNode) item.deepCopy();
    }

    /** The attributes to check after an update: those it can have changed, or all of an item that is a plain tree. */
    static ObjectNode changedIn(ObjectNode item) {
        return item instanceof DynamoDbItemDraft draft ? draft.changed() : item;
    }
}
