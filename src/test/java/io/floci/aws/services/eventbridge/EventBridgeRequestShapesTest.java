package io.floci.aws.services.eventbridge;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A PutEvents body walked against the vendored EventBridge model, with the wording DynamoDB's
 * deserializer gives.
 */
class EventBridgeRequestShapesTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String STRUCTURE = "Start of structure or map found where not expected";

    @Test
    void anEntrysSourceAndDetailTypeTakeOnlyAString() {
        assertRejected("{\"Entries\":[{\"Source\":{\"a\":1},\"DetailType\":\"d\"}]}", STRUCTURE);
        assertRejected("{\"Entries\":[{\"Source\":\"s\",\"DetailType\":[\"d\"]}]}", "UnknownError");
        assertRejected("{\"Entries\":[{\"Source\":5,\"DetailType\":\"d\"}]}",
                "NUMBER_VALUE cannot be converted to String");
        assertRejected("{\"Entries\":[{\"Source\":\"s\",\"DetailType\":true}]}",
                "TRUE_VALUE cannot be converted to String");
    }

    @Test
    void theEntriesTakeOnlyAListOfStructures() {
        assertRejected("{\"Entries\":\"x\"}", "Unexpected field type");
        assertRejected("{\"Entries\":{\"Source\":\"s\"}}", STRUCTURE);
        assertRejected("{\"Entries\":[\"x\"]}", "Unexpected value type in payload");
        assertRejected("{\"Entries\":[{\"Source\":\"s\",\"Resources\":[{\"a\":1}]}]}", STRUCTURE);
    }

    @Test
    void aWellTypedBodyPassesAndTheTimeKeepsItsOwnReading() {
        assertDoesNotThrow(() -> check("{\"Entries\":[{\"Source\":\"s\",\"DetailType\":\"d\",\"Detail\":\"{}\","
                + "\"Resources\":[\"arn:aws:s3:::b\"],\"EventBusName\":\"default\",\"Time\":\"yesterday\"}],"
                + "\"EndpointId\":null}"));
    }

    private static void assertRejected(String body, String message) {
        AwsException refused = assertThrows(AwsException.class, () -> check(body));
        assertEquals("SerializationException", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        assertEquals(message, refused.getMessage());
    }

    private static void check(String body) {
        EventBridgeRequestShapes.check("PutEvents", MAPPER.readTree(body));
    }
}
