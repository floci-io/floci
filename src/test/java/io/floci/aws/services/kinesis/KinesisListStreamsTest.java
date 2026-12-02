package io.floci.aws.services.kinesis;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KinesisListStreamsTest {

    private static final String REGION = "us-east-1";
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final KinesisService service = new KinesisService(new InMemoryStorage<>(), new InMemoryStorage<>(),
            new RegionResolver(REGION, "000000000000"));
    private final KinesisJsonHandler handler = new KinesisJsonHandler(service, mapper, 300_000);

    @Test
    void pagesSortedNamesUsingAnExclusiveStartName() throws Exception {
        create("zeta", REGION);
        create("alpha", REGION);
        create("mu", REGION);
        create("other-region", "eu-west-1");

        ObjectNode first = list(Map.of("Limit", 1));
        assertEquals(List.of("alpha"), names(first));
        assertTrue(first.path("HasMoreStreams").asBoolean());
        ObjectNode second = list(Map.of("Limit", 1, "ExclusiveStartStreamName", "alpha"));
        assertEquals(List.of("mu"), names(second));
        assertTrue(second.path("HasMoreStreams").asBoolean());
        ObjectNode last = list(Map.of("Limit", 1, "ExclusiveStartStreamName", "mu"));
        assertEquals(List.of("zeta"), names(last));
        assertFalse(last.path("HasMoreStreams").asBoolean());
        ObjectNode empty = list(Map.of("ExclusiveStartStreamName", "zeta"));
        assertEquals(List.of(), names(empty));
        assertFalse(empty.path("HasMoreStreams").asBoolean());
        assertEquals(List.of("alpha", "mu", "zeta"), names(list(Map.of("Limit", 3))));
        assertFalse(list(Map.of("Limit", 3)).path("HasMoreStreams").asBoolean());
    }

    @Test
    void returnsAStreamSummaryForEveryNameOnThePage() {
        create("alpha", REGION);
        create("mu", REGION);

        ObjectNode page = list(Map.of("Limit", 1));

        assertEquals(1, page.path("StreamSummaries").size());
        JsonNode summary = page.path("StreamSummaries").get(0);
        assertEquals("alpha", summary.path("StreamName").asString());
        assertEquals("arn:aws:kinesis:us-east-1:000000000000:stream/alpha", summary.path("StreamARN").asString());
        assertTrue(summary.path("StreamStatus").isString());
        assertEquals("PROVISIONED", summary.path("StreamModeDetails").path("StreamMode").asString());
        assertTrue(summary.path("StreamCreationTimestamp").isNumber());
    }

    // AWS sends StreamSummaries even when there are no streams. The CLI's text output writes a
    // None line for each paginator result key missing from the page.
    @Test
    void returnsEmptyStreamSummariesForAnEmptyRegion() {
        ObjectNode page = list(Map.of());

        assertTrue(page.path("StreamSummaries").isArray());
        assertTrue(page.path("StreamSummaries").isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"Limit\":101}", "{\"Limit\":10000}"})
    void defaultsAndLargeLimitsStillCapEachPageAtOneHundred(String request) throws Exception {
        for (int i = 0; i < 101; i++) {
            create(String.format("stream-%03d", i), REGION);
        }
        ObjectNode first = list(mapper.readTree(request));
        assertEquals(100, names(first).size());
        assertTrue(first.path("HasMoreStreams").asBoolean());
        ObjectNode last = list(Map.of("ExclusiveStartStreamName", "stream-099"));
        assertEquals(List.of("stream-100"), names(last));
        assertFalse(last.path("HasMoreStreams").asBoolean());
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "10001"})
    void rejectsLimitsOutsideModeledBoundsEvenForAnEmptyRegion(String limit) throws Exception {
        ObjectNode request = (ObjectNode) mapper.readTree("{\"Limit\":" + limit + "}");
        AwsException error = assertThrows(AwsException.class, () -> list(request));
        assertEquals("InvalidArgumentException", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
    }

    @ParameterizedTest
    @ValueSource(strings = {"1.5", "\"one\"", "999999999999999999999"})
    void rejectsNonIntegerLimitsAsModeledTypeErrors(String limit) throws Exception {
        ObjectNode request = (ObjectNode) mapper.readTree("{\"Limit\":" + limit + "}");
        AwsException error = assertThrows(AwsException.class, () -> list(request));
        assertEquals("SerializationException", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"\"", "\"invalid/name\""})
    void rejectsInvalidExclusiveStartNames(String name) throws Exception {
        ObjectNode request = (ObjectNode) mapper.readTree("{\"ExclusiveStartStreamName\":" + name + "}");
        AwsException error = assertThrows(AwsException.class, () -> list(request));
        assertEquals("InvalidArgumentException", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
    }

    @Test
    void nonStringListStreamsMembersUseModeledTypeErrors() {
        ObjectNode limit = mapper.createObjectNode().put("Limit", "one");
        AwsException invalidLimit = assertThrows(AwsException.class, () -> list(limit));
        assertEquals("SerializationException", invalidLimit.getErrorCode());
        assertEquals("ListStreams.Limit must be a integer.", invalidLimit.getMessage());

        ObjectNode start = mapper.createObjectNode().put("ExclusiveStartStreamName", 123);
        AwsException invalidStart = assertThrows(AwsException.class, () -> list(start));
        assertEquals("SerializationException", invalidStart.getErrorCode());
        assertEquals("ListStreams.ExclusiveStartStreamName must be a string.", invalidStart.getMessage());

        ObjectNode token = mapper.createObjectNode().put("NextToken", false);
        AwsException invalidToken = assertThrows(AwsException.class, () -> list(token));
        assertEquals("SerializationException", invalidToken.getErrorCode());
        assertEquals("ListStreams.NextToken must be a string.", invalidToken.getMessage());
    }

    @Test
    void rejectsModeledNextTokenLengthBeforeDecoding() {
        for (String token : List.of("", "x".repeat(1_048_577))) {
            ObjectNode request = mapper.createObjectNode().put("NextToken", token);
            AwsException error = assertThrows(AwsException.class, () -> list(request));
            assertEquals("InvalidArgumentException", error.getErrorCode());
            assertEquals("ListStreams.NextToken is outside the modeled bounds.", error.getMessage());
        }
    }

    private void create(String name, String region) {
        try (Response response = handler.handle("CreateStream",
                mapper.valueToTree(Map.of("StreamName", name, "ShardCount", 1)), region)) {
            assertEquals(200, response.getStatus());
        }
    }

    private ObjectNode list(Object request) {
        try (Response response = handler.handle("ListStreams", mapper.valueToTree(request), REGION)) {
            assertEquals(200, response.getStatus());
            return (ObjectNode) response.getEntity();
        }
    }

    private List<String> names(ObjectNode response) {
        return mapper.convertValue(response.path("StreamNames"),
                mapper.getTypeFactory().constructCollectionType(List.class, String.class));
    }
}
