package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.core.common.AwsException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CloudWatchLogsDescribeLimitModelTest {

    private static final String REGION = CloudWatchLogsHandlerTestSupport.REGION;
    private static final String GROUP = "/describe-limit-model";
    private CloudWatchLogsHandler handler;
    private CloudWatchLogsService service;

    @BeforeEach
    void setUp() {
        CloudWatchLogsHandlerTestSupport.Fixture fixture = CloudWatchLogsHandlerTestSupport.create();
        service = fixture.service();
        handler = fixture.handler();
        service.createLogGroup(GROUP, null, null, REGION);
    }

    @ParameterizedTest
    @ValueSource(strings = {"DescribeLogGroups", "DescribeLogStreams", "DescribeDestinations",
            "DescribeMetricFilters"})
    void describeLimitUsesTheModeledRange(String operation) {
        for (int limit : new int[] {1, 50}) {
            assertEquals(200, handler.handle(operation, request(operation, Integer.toString(limit)),
                    REGION).getStatus());
        }
        for (String limit : new String[] {"0", "51", "2147483648", "-2147483649"}) {
            AwsException error = assertThrows(AwsException.class,
                    () -> handler.handle(operation, request(operation, limit), REGION));
            assertEquals("InvalidParameterException", error.getErrorCode());
            assertEquals(400, error.getHttpStatus());
            assertTrue(error.getMessage().contains(limit), operation + " rejected " + limit);
            String bound = limit.startsWith("-") || "0".equals(limit)
                    ? "greater than or equal to 1" : "less than or equal to 50";
            assertTrue(error.getMessage().contains(bound), operation + " rejected " + limit);
        }
        AwsException wrongType = assertThrows(AwsException.class,
                () -> handler.handle(operation, request(operation, "\"5\""), REGION));
        assertEquals("InvalidParameterException", wrongType.getErrorCode());
        assertEquals(400, wrongType.getHttpStatus());
        assertTrue(wrongType.getMessage().contains("integer"));
        assertEquals(200, handler.handle(operation, request(operation, null), REGION).getStatus());
        assertEquals(200, handler.handle(operation, request(operation, "null"),
                REGION).getStatus());
    }

    @Test
    void describeLogStreamsStillDefaultsToFiftyWhenLimitIsOmittedOrNull() {
        for (int i = 0; i < 51; i++) {
            service.createLogStream(GROUP, "stream-" + i, REGION);
        }
        for (String limit : new String[] {null, "null"}) {
            JsonNode response = (JsonNode) handler.handle("DescribeLogStreams",
                    request("DescribeLogStreams", limit), REGION).getEntity();
            assertEquals(50, response.path("logStreams").size());
            assertTrue(response.has("nextToken"));
        }
    }

    @Test
    void describeLogGroupsIdentifierCountKeepsTheModeledRange() {
        for (int count : new int[] {1, 50}) {
            assertEquals(200, handler.handle("DescribeLogGroups", identifiers(count), REGION).getStatus());
        }
        for (int count : new int[] {0, 51}) {
            AwsException error = assertThrows(AwsException.class,
                    () -> handler.handle("DescribeLogGroups", identifiers(count), REGION));
            assertEquals("InvalidParameterException", error.getErrorCode());
            assertEquals(400, error.getHttpStatus());
            String bound = count == 0 ? "greater than or equal to 1" : "less than or equal to 50";
            assertTrue(error.getMessage().contains(bound));
        }
    }

    private static JsonNode identifiers(int count) {
        ObjectNode request = CloudWatchLogsHandlerTestSupport.MAPPER.createObjectNode();
        ArrayNode identifiers = request.putArray("logGroupIdentifiers");
        for (int i = 0; i < count; i++) {
            identifiers.add(GROUP);
        }
        return request;
    }

    private static JsonNode request(String operation, String limit) {
        String group = "DescribeLogStreams".equals(operation) ? "\"logGroupName\":\"" + GROUP + "\"" : "";
        String member = limit == null ? "" : (group.isEmpty() ? "" : ",") + "\"limit\":" + limit;
        return CloudWatchLogsHandlerTestSupport.MAPPER.readTree("{" + group + member + "}");
    }
}
