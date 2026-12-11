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

    private static JsonNode json(String body) throws Exception {
        return MAPPER.readTree(body);
    }
}
