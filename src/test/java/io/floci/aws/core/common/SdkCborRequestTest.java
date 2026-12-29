package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SdkCborRequestTest {

    private static final JsonNode MODEL = SdkModels.service("eventbridgev2").orElseThrow();

    private static SdkCborRequest request(String action, String input) {
        return SdkCborRequest.of(MODEL, action, JacksonConfig.jsonMapper().readTree(input));
    }

    @Test
    void theServiceAndTheOperationAreInThePath() {
        SdkCborRequest request = request("deleteEventBus", "{\"EventBusArn\":\"a\"}");

        assertEquals("/service/AWSEventsV2/operation/DeleteEventBus", request.target());
        assertEquals(Map.of("accept", List.of("application/cbor"), "content-type", List.of("application/cbor"),
                "smithy-protocol", List.of("rpc-v2-cbor")), request.headers());
        assertEquals("{\"EventBusArn\":\"a\"}", request.body().toString());
        assertEquals("events", request.signingName());
    }

    @Test
    void aBlobIsTheBytesOfItsText() {
        JsonNode entry = request("putRawEvents", "{\"Entries\":[{\"Data\":\"h\u00e9\",\"Metadata\":{\"k\":\"v\"}}]}")
                .body().path("Entries").path(0);

        assertTrue(entry.path("Data").isBinary());
        assertArrayEquals("h\u00e9".getBytes(StandardCharsets.UTF_8), entry.path("Data").binaryValue());
        assertEquals("v", entry.path("Metadata").path("k").stringValue());
    }

    @Test
    void aTimestampIsSecondsSinceTheEpoch() {
        JsonNode body = request("putEvents", "{\"Entries\":[{\"Time\":\"1970-01-01T00:01:00.5Z\"}]}").body();

        assertEquals("60.5", body.path("Entries").path(0).path("Time").toString());
    }

    @Test
    void onlyAnActionOfACborServiceIsWritten() {
        assertTrue(SdkCborRequest.writes(MODEL, "putEvents"));
        assertFalse(SdkCborRequest.writes(MODEL, "nope"));
        assertFalse(SdkCborRequest.writes(SdkModels.service("dynamodb").orElseThrow(), "putItem"));
    }
}
