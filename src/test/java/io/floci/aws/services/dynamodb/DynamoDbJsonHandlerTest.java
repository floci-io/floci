package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Call;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Reply;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class DynamoDbJsonHandlerTest {
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    @Test
    void anotherAccountsTableArnIsDeniedBeforeTheBackendRuns() throws Exception {
        List<Call> calls = new ArrayList<>();
        DynamoDbJsonHandler handler = new DynamoDbJsonHandler(call -> {
            calls.add(call);
            return new Reply(200, MAPPER.createObjectNode(), Map.of());
        }, new RegionResolver("us-east-1", "000000000000"));

        AwsException denied = assertThrows(AwsException.class, () -> handler.handle("DescribeTable",
                json("{\"TableName\":\"arn:aws:dynamodb:us-east-1:111111111111:table/orders\"}"), null));
        assertEquals("AccessDeniedException", denied.getErrorCode());
        assertEquals("Access is denied", denied.getMessage());
        assertTrue(calls.isEmpty());

        handler.handle("DescribeTable",
                json("{\"TableName\":\"arn:aws:dynamodb:us-east-1:000000000000:table/orders\"}"), null);
        assertEquals(1, calls.size());
    }

    @Test
    void nullWritesToAnotherAccountAreDeniedBeforeTheBackendRuns() throws Exception {
        List<Call> calls = new ArrayList<>();
        DynamoDbJsonHandler handler = handlerRecording(calls);
        String other = "arn:aws:dynamodb:us-east-1:111111111111:table/orders";

        AwsException denied = assertThrows(AwsException.class, () -> handler.handle("BatchWriteItem",
                json("{\"RequestItems\":{\"" + other + "\":null},\"ReturnConsumedCapacity\":\"BOGUS\"}"), null));
        assertEquals("AccessDeniedException", denied.getErrorCode());
        assertEquals("Access is denied", denied.getMessage());
        assertTrue(calls.isEmpty());
    }

    @Test
    void nullWritesToTwoAccountsAreRefusedBeforeTheBackendRuns() throws Exception {
        List<Call> calls = new ArrayList<>();
        DynamoDbJsonHandler handler = handlerRecording(calls);

        AwsException refused = assertThrows(AwsException.class, () -> handler.handle("BatchWriteItem", json(
                "{\"RequestItems\":{\"orders\":[],\"arn:aws:dynamodb:us-east-1:111111111111:table/items\":null}}"),
                null));
        assertEquals("ValidationException", refused.getErrorCode());
        assertEquals("Invalid request! All tables in the request must be from a single account.",
                refused.getMessage());
        assertTrue(calls.isEmpty());
    }

    @Test
    void writesToAnotherAccountReachTheBackend() throws Exception {
        List<Call> calls = new ArrayList<>();
        DynamoDbJsonHandler handler = handlerRecording(calls);

        handler.handle("BatchWriteItem",
                json("{\"RequestItems\":{\"arn:aws:dynamodb:us-east-1:111111111111:table/orders\":[]}}"), null);
        assertEquals(1, calls.size());
    }

    @Test
    void batchWriteItemOfTheCallersTablesReachesTheBackend() throws Exception {
        List<Call> calls = new ArrayList<>();
        DynamoDbJsonHandler handler = handlerRecording(calls);

        handler.handle("BatchWriteItem", json("{\"RequestItems\":{\"orders\":[],\"items\":[]}}"), null);
        handler.handle("BatchWriteItem", json("{\"RequestItems\":{\"orders\":[],"
                + "\"arn:aws:dynamodb:us-east-1:000000000000:table/items\":[]}}"), null);
        assertEquals(2, calls.size());
    }

    @Test
    void anotherRegionsTableArnIsRefusedBeforeTheBackendRuns() throws Exception {
        List<Call> calls = new ArrayList<>();
        DynamoDbJsonHandler handler = handlerRecording(calls);
        String arn = "arn:aws:dynamodb:us-west-2:000000000000:table/orders";

        AwsException refused = assertThrows(AwsException.class,
                () -> handler.handle("DescribeTable", json("{\"TableName\":\"" + arn + "\"}"), null));
        assertEquals("ValidationException", refused.getErrorCode());
        assertEquals("1 validation error detected: Invalid AWS region in '" + arn + "'", refused.getMessage());
        assertTrue(calls.isEmpty());

        handler.handle("DescribeTable", json("{\"TableName\":\"orders\"}"), null);
        assertEquals(1, calls.size());
    }

    private static DynamoDbJsonHandler handlerRecording(List<Call> calls) {
        return new DynamoDbJsonHandler(call -> {
            calls.add(call);
            return new Reply(200, MAPPER.createObjectNode(), Map.of());
        }, new RegionResolver("us-east-1", "000000000000"));
    }

    private static JsonNode json(String body) throws Exception {
        return MAPPER.readTree(body);
    }
}
