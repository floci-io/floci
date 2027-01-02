package io.floci.aws.services.eventbridge;

import io.floci.aws.core.common.RequestShapeCheck;
import tools.jackson.databind.JsonNode;

import java.util.Set;

/**
 * Rejects a PutEvents request member of the wrong JSON type before the operation reads it, so an
 * entry's {@code Source} or {@code DetailType} given as a structure or a list fails the request where
 * the handler read it as an empty string and IAM gave its condition key no value. The input shapes
 * come from the vendored {@code aws/events-request-shapes.json}, generated from botocore's EventBridge
 * model by {@code tools/aws/regen_events_shapes.py}, and are walked by {@link RequestShapeCheck}.
 *
 * <p>EventBridge's own answers have not been measured. The SerializationException and its wording are
 * those DynamoDB's deserializer gives, as Organizations' are. Only strings are checked; the entry's
 * {@code Time} keeps its own reading.
 */
final class EventBridgeRequestShapes {

    private static final RequestShapeCheck.Operations OPERATIONS = new RequestShapeCheck.Operations(
            "aws/events-request-shapes.json", "EventBridge request shapes",
            RequestShapeCheck.Messages.dynamoDbWording(Set.of("string")));

    private EventBridgeRequestShapes() {
    }

    /** Checks an EventBridge request body against the body shape of {@code operation}. */
    static void check(String operation, JsonNode request) {
        OPERATIONS.check(operation, request);
    }
}
