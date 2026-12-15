package io.floci.aws.services.dynamodb.model;

import io.floci.aws.core.common.AwsException;
import tools.jackson.databind.JsonNode;


public class ConditionalCheckFailedException extends AwsException {

    private final JsonNode item;

    public ConditionalCheckFailedException(JsonNode Item) {
        super("ConditionalCheckFailedException", "The conditional request failed", 400);
        this.item = Item;
    }

    public JsonNode getItem() {
        return item;
    }
}
