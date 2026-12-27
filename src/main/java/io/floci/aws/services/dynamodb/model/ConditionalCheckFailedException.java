package io.floci.aws.services.dynamodb.model;

import io.floci.aws.core.common.AwsException;
import tools.jackson.databind.JsonNode;


public class ConditionalCheckFailedException extends AwsException {

    private final JsonNode item;
    private final JsonNode existingItem;

    /**
     * {@code item} is what the answer shows, null unless the request asks for it. {@code existingItem} is the item
     * the condition did not match, null when there is none.
     */
    public ConditionalCheckFailedException(JsonNode item, JsonNode existingItem) {
        super("ConditionalCheckFailedException", "The conditional request failed", 400);
        this.item = item;
        this.existingItem = existingItem;
    }

    public JsonNode getExistingItem() {
        return existingItem;
    }

    public JsonNode getItem() {
        return item;
    }
}
