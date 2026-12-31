package io.floci.aws.services.sqs;

import io.floci.aws.core.common.RequestShapeCheck;
import io.floci.aws.core.common.RequestShapeCheck.ByPosition;
import tools.jackson.databind.JsonNode;

import java.util.Set;

/** SQS JSON deserialization using botocore shapes and the service's string-member error wording. */
final class SqsRequestShapes {

    static final String RESOURCE_NAME = "aws/sqs-request-shapes.json";

    private static final RequestShapeCheck.Messages MESSAGES = new RequestShapeCheck.Messages(
            "com.amazon.coral.service#SerializationException",
            "Start of structure or map found where not expected",
            "Start of list found where not expected",
            ByPosition.same("Expected null"),
            ByPosition.same("Expected list or null"),
            ByPosition.same("Expected map or null"),
            "%s cannot be converted to %s",
            false,
            null,
            null,
            Set.of("string"));

    private static final RequestShapeCheck.Operations OPERATIONS =
            new RequestShapeCheck.Operations(RESOURCE_NAME, "SQS request shapes", MESSAGES);

    private SqsRequestShapes() {
    }

    /** Checks an SQS request body against the body shape of {@code operation}. */
    static void check(String operation, JsonNode request) {
        OPERATIONS.check(operation, request);
    }
}
