package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.core.storage.InMemoryStorage;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * The metric filter operations through the Logs handler: request members in the JSON 1.1 form the
 * API takes, responses in the shape the API reference lists, and the real filter count on
 * DescribeLogGroups.
 */
class CloudWatchLogsMetricFilterHandlerTest {

    private static final String REGION = "us-east-1";
    private static final String GROUP = "/app/api";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private CloudWatchLogsHandler handler;

    @BeforeEach
    void setUp() {
        CloudWatchLogsService service = new CloudWatchLogsService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                10_000, new RegionResolver(REGION, "000000000000"));
        handler = new CloudWatchLogsHandler(service,
                new CloudWatchLogsCrossAccountService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                        new RegionResolver(REGION, "000000000000"), MAPPER),
                new CloudWatchLogsMetricFilterService(service,
                        mock(CloudWatchMetricsService.class), new RegionResolver(REGION, "000000000000")),
                MAPPER);
        service.createLogGroup(GROUP, null, null, REGION);
    }

    private JsonNode call(String action, String json) {
        try {
            Response response = handler.handle(action, MAPPER.readTree(json), REGION);
            assertEquals(200, response.getStatus());
            return MAPPER.valueToTree(response.getEntity());
        } catch (JacksonException e) {
            throw new IllegalArgumentException(e);
        }
    }

    private static final String PUT = """
            {"logGroupName": "/app/api", "filterName": "errors", "filterPattern": "[..., status_code, size]",
             "metricTransformations": [{"metricName": "Volume", "metricNamespace": "Web", "metricValue": "$size",
               "dimensions": {"Status": "$status_code"}, "unit": "Bytes"}],
             "applyOnTransformedLogs": false, "emitSystemFieldDimensions": ["@aws.region"]}
            """;

    @Test
    void putThenDescribeRoundTripsTheApiShape() {
        JsonNode putResponse = call("PutMetricFilter", PUT);
        assertTrue(putResponse.isObject() && putResponse.isEmpty(), "PutMetricFilter answers an empty object");

        JsonNode described = call("DescribeMetricFilters", "{\"logGroupName\": \"/app/api\"}");
        assertEquals(1, described.path("metricFilters").size());
        JsonNode filter = described.path("metricFilters").get(0);
        assertEquals("errors", filter.path("filterName").asString());
        assertEquals("/app/api", filter.path("logGroupName").asString());
        assertEquals("[..., status_code, size]", filter.path("filterPattern").asString());
        assertTrue(filter.path("creationTime").asLong() > 0);
        assertFalse(filter.path("applyOnTransformedLogs").asBoolean());
        assertEquals("@aws.region", filter.path("emitSystemFieldDimensions").get(0).asString());
        JsonNode t = filter.path("metricTransformations").get(0);
        assertEquals("Volume", t.path("metricName").asString());
        assertEquals("Web", t.path("metricNamespace").asString());
        assertEquals("$size", t.path("metricValue").asString());
        assertEquals("$status_code", t.path("dimensions").path("Status").asString());
        assertEquals("Bytes", t.path("unit").asString());
        assertFalse(t.has("defaultValue"), "an unset default value is left out");
        assertFalse(described.has("nextToken"));
    }

    @Test
    void defaultValueIsANumberOnTheWire() {
        call("PutMetricFilter", """
                {"logGroupName": "/app/api", "filterName": "errors", "filterPattern": "ERROR",
                 "metricTransformations": [{"metricName": "Errors", "metricNamespace": "App", "metricValue": "1",
                   "defaultValue": 0}]}
                """);

        JsonNode t = call("DescribeMetricFilters", "{\"logGroupName\": \"/app/api\"}")
                .path("metricFilters").get(0).path("metricTransformations").get(0);
        assertTrue(t.path("defaultValue").isNumber());
        assertEquals(0.0, t.path("defaultValue").asDouble());

        AwsException e = assertThrows(AwsException.class, () -> call("PutMetricFilter", """
                {"logGroupName": "/app/api", "filterName": "bad", "filterPattern": "ERROR",
                 "metricTransformations": [{"metricName": "Errors", "metricNamespace": "App", "metricValue": "1",
                   "defaultValue": "zero"}]}
                """));
        assertEquals("SerializationException", e.getErrorCode());
    }

    @Test
    void describeHonoursLimitAndNextToken() {
        for (int i = 0; i < 3; i++) {
            call("PutMetricFilter", PUT.replace("\"errors\"", "\"f" + i + "\""));
        }

        JsonNode first = call("DescribeMetricFilters", "{\"logGroupName\": \"/app/api\", \"limit\": 2}");
        assertEquals(2, first.path("metricFilters").size());
        String token = first.path("nextToken").asString();
        JsonNode second = call("DescribeMetricFilters",
                "{\"logGroupName\": \"/app/api\", \"limit\": 2, \"nextToken\": \"" + token + "\"}");
        assertEquals(1, second.path("metricFilters").size());
        assertFalse(second.has("nextToken"));
    }

    @Test
    void describeLimitUsesTheSharedSmithyRangeError() {
        for (int limit : new int[] {0, 51}) {
            String constraint = limit == 0 ? "greater than or equal to 1" : "less than or equal to 50";
            String expected = "1 validation error detected: Value '" + limit
                    + "' at 'limit' failed to satisfy constraint: Member must have value " + constraint;
            AwsException error = assertThrows(AwsException.class,
                    () -> call("DescribeMetricFilters", "{\"logGroupName\":\"/app/api\",\"limit\":" + limit + "}"));
            assertEquals("InvalidParameterException", error.getErrorCode());
            assertEquals(expected, error.getMessage());
        }
    }

    @Test
    void describeNullLimitUsesTheDefaultPageSize() {
        for (int i = 0; i < 51; i++) {
            call("PutMetricFilter", PUT.replace("\"errors\"", "\"f" + i + "\""));
        }
        JsonNode omitted = call("DescribeMetricFilters", "{\"logGroupName\":\"/app/api\"}");
        JsonNode explicitNull = call("DescribeMetricFilters", "{\"logGroupName\":\"/app/api\",\"limit\":null}");
        assertEquals(50, explicitNull.path("metricFilters").size());
        assertEquals(omitted, explicitNull);
    }

    @Test
    void describeRequiresMetricNameAndNamespaceTogether() {
        String message = "Describe Metric Filters request must contain both MetricName and MetricNamespace";

        AwsException namespaceOnly = assertThrows(AwsException.class,
                () -> call("DescribeMetricFilters", "{\"metricNamespace\": \"Web\"}"));
        assertEquals("InvalidParameterException", namespaceOnly.getErrorCode());
        assertEquals(message, namespaceOnly.getMessage());
        AwsException nameOnly = assertThrows(AwsException.class,
                () -> call("DescribeMetricFilters", "{\"metricName\": \"Volume\"}"));
        assertEquals("InvalidParameterException", nameOnly.getErrorCode());
        assertEquals(message, nameOnly.getMessage());
        assertEquals(0, call("DescribeMetricFilters", "{\"metricName\": \"Volume\", \"metricNamespace\": \"Web\"}")
                .path("metricFilters").size());
    }

    @Test
    void describeLogGroupsCountsTheFilters() {
        assertEquals(0, call("DescribeLogGroups", "{}").path("logGroups").get(0).path("metricFilterCount").asInt());
        call("PutMetricFilter", PUT);
        call("PutMetricFilter", PUT.replace("\"errors\"", "\"more\""));

        assertEquals(2, call("DescribeLogGroups", "{}").path("logGroups").get(0).path("metricFilterCount").asInt());
    }

    @Test
    void deleteRemovesTheFilter() {
        call("PutMetricFilter", PUT);

        JsonNode response = call("DeleteMetricFilter", "{\"logGroupName\": \"/app/api\", \"filterName\": \"errors\"}");

        assertTrue(response.isObject() && response.isEmpty());
        assertEquals(0, call("DescribeMetricFilters", "{\"logGroupName\": \"/app/api\"}").path("metricFilters").size());
        AwsException e = assertThrows(AwsException.class, () -> call("DeleteMetricFilter",
                "{\"logGroupName\": \"/app/api\", \"filterName\": \"errors\"}"));
        assertEquals("ResourceNotFoundException", e.getErrorCode());
    }

    @Test
    void testMetricFilterAnswersTheReferenceShape() {
        JsonNode response = call("TestMetricFilter", """
                {"filterPattern": "[..., status_code=200, size]",
                 "logEventMessages": [
                   "127.0.0.1 - frank [10/Oct/2000:13:25:15 -0700] \\"GET /apache_pb.gif HTTP/1.0\\" 200 1534",
                   "127.0.0.1 - frank [10/Oct/2000:13:35:22 -0700] \\"GET /apache_pb.gif HTTP/1.0\\" 500 5324"]}
                """);

        assertEquals(1, response.path("matches").size());
        JsonNode match = response.path("matches").get(0);
        assertEquals(1, match.path("eventNumber").asLong());
        assertTrue(match.path("eventMessage").asString().endsWith("200 1534"));
        assertEquals("1534", match.path("extractedValues").path("$size").asString());
        assertEquals("200", match.path("extractedValues").path("$status_code").asString());
        assertEquals("127.0.0.1", match.path("extractedValues").path("$1").asString());

        JsonNode terms = call("TestMetricFilter",
                "{\"filterPattern\": \"\\\"[ERROR]\\\"\", \"logEventMessages\": [\"[INFO] up\", \"[ERROR] down\"]}");
        assertEquals(2, terms.path("matches").get(0).path("eventNumber").asLong());
        assertTrue(terms.path("matches").get(0).path("extractedValues").isObject());
        assertTrue(terms.path("matches").get(0).path("extractedValues").isEmpty());
    }
}
