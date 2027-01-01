package io.floci.aws.services.dynamodb.v2;

import tools.jackson.core.JsonParser;
import tools.jackson.databind.JsonNode;

import java.util.Map;

/** The bytes of a stored item, wherever they are. They never change. */
interface DynamoDbItemBytes {

    /** The size DynamoDB counts for the item. */
    int size();

    boolean isEmpty();

    /** Whether {@link #key} can answer for this attribute. */
    boolean knowsKey(String name);

    /** The value of a key attribute, or null when the item does not have it. The rest of the item is not read. */
    JsonNode key(String name);

    DynamoDbStoredJson json();

    /** The same bytes in memory of their own. */
    DynamoDbItemBytes apart();

    /** How many bytes stay in memory as long as this does. */
    int heldBytes();

    default JsonNode read() {
        return new DynamoDbStoredItem(this);
    }

    default JsonParser parser() {
        DynamoDbStoredJson json = json();
        return DynamoDbItemFormat.parser(json.block(), json.offset(), json.length());
    }

    default Map<String, Object> parts() {
        DynamoDbStoredJson json = json();
        return DynamoDbItemFormat.parts(json.block(), json.offset(), json.length());
    }

    default Map<String, JsonNode> attributes() {
        DynamoDbStoredJson json = json();
        return DynamoDbItemFormat.attributes(json.block(), json.offset(), json.length());
    }
}
