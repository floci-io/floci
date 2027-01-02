package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.GlobalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.testing.StartGate;
import io.floci.aws.testing.TestTime;
import io.floci.core.storage.InMemoryStorage;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.Parameter;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ArgumentsSource;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * Rules that hold for every operation the limits reach. A new operation gets a line in {@link Operation}. The table has
 * no index, and all requests name the partition key "p", so the capacity of an answer is what its key has to pay.
 */
@ParameterizedClass
@ArgumentsSource(DynamoDbEveryEngine.class)
class DynamoDbPartitionLimitRulesTest {

    private static final String REGION = "us-east-1";
    private static final String TABLE = "Orders";

    /** Items "a", "b" and "c" are there, "new" is not. See {@link #json} for the quotes. */
    enum Operation {
        PUT_ITEM(true, "PutItem", "{'TableName':'Orders','Item':{'pk':{'S':'p'},'sk':{'S':'new'}}}"),
        UPDATE_ITEM(true, "UpdateItem", "{'TableName':'Orders','Key':{'pk':{'S':'p'},'sk':{'S':'a'}},"
                + "'UpdateExpression':'SET n = :n','ExpressionAttributeValues':{':n':{'N':'1'}}}"),
        DELETE_ITEM(true, "DeleteItem", "{'TableName':'Orders','Key':{'pk':{'S':'p'},'sk':{'S':'a'}}}"),
        BATCH_WRITE_ITEM(true, "BatchWriteItem", "{'RequestItems':{'Orders':["
                + "{'PutRequest':{'Item':{'pk':{'S':'p'},'sk':{'S':'new'}}}},"
                + "{'DeleteRequest':{'Key':{'pk':{'S':'p'},'sk':{'S':'a'}}}}]}}"),
        TRANSACT_WRITE_ITEMS(true, "TransactWriteItems", "{'TransactItems':["
                + "{'Put':{'TableName':'Orders','Item':{'pk':{'S':'p'},'sk':{'S':'new'}}}},"
                + "{'Delete':{'TableName':'Orders','Key':{'pk':{'S':'p'},'sk':{'S':'a'}}}},"
                + "{'ConditionCheck':{'TableName':'Orders','Key':{'pk':{'S':'p'},'sk':{'S':'b'}},"
                + "'ConditionExpression':'attribute_exists(pk)'}}]}"),
        INSERT(true, "ExecuteStatement", "{'Statement':'INSERT INTO `Orders` VALUE {~pk~:~p~,~sk~:~new~}'}"),
        UPDATE(true, "ExecuteStatement", "{'Statement':'UPDATE `Orders` SET n = 1 WHERE pk = ~p~ AND sk = ~a~'}"),
        DELETE(true, "ExecuteStatement", "{'Statement':'DELETE FROM `Orders` WHERE pk = ~p~ AND sk = ~a~'}"),
        BATCH_OF_WRITES(true, "BatchExecuteStatement", "{'Statements':["
                + "{'Statement':'UPDATE `Orders` SET n = 1 WHERE pk = ~p~ AND sk = ~a~'}]}"),
        TRANSACTION_OF_WRITES(true, "ExecuteTransaction", "{'TransactStatements':["
                + "{'Statement':'UPDATE `Orders` SET n = 1 WHERE pk = ~p~ AND sk = ~a~'},"
                + "{'Statement':'INSERT INTO `Orders` VALUE {~pk~:~p~,~sk~:~new~}'}]}"),
        GET_ITEM(false, "GetItem",
                "{'TableName':'Orders','ConsistentRead':true,'Key':{'pk':{'S':'p'},'sk':{'S':'a'}}}"),
        QUERY(false, "Query", "{'TableName':'Orders','ConsistentRead':true,'KeyConditionExpression':'pk = :p',"
                + "'ExpressionAttributeValues':{':p':{'S':'p'}}}"),
        BATCH_GET_ITEM(false, "BatchGetItem", "{'RequestItems':{'Orders':{'ConsistentRead':true,'Keys':["
                + "{'pk':{'S':'p'},'sk':{'S':'a'}},{'pk':{'S':'p'},'sk':{'S':'b'}},{'pk':{'S':'p'},'sk':{'S':'new'}}]}}}"),
        TRANSACT_GET_ITEMS(false, "TransactGetItems", "{'TransactItems':["
                + "{'Get':{'TableName':'Orders','Key':{'pk':{'S':'p'},'sk':{'S':'a'}}}},"
                + "{'Get':{'TableName':'Orders','Key':{'pk':{'S':'p'},'sk':{'S':'b'}}}}]}"),
        REPLAY(false, "TransactWriteItems", "{'ClientRequestToken':'replay','TransactItems':["
                + "{'Update':{'TableName':'Orders','Key':{'pk':{'S':'p'},'sk':{'S':'a'}},'UpdateExpression':'SET n = :n',"
                + "'ExpressionAttributeValues':{':n':{'N':'1'}}}}]}"),
        SELECT(false, "ExecuteStatement",
                "{'ConsistentRead':true,'Statement':'SELECT * FROM `Orders` WHERE pk = ~p~'}"),
        SELECT_OF_SEVERAL_KEYS(false, "ExecuteStatement",
                "{'ConsistentRead':true,'Statement':'SELECT * FROM `Orders` WHERE pk = ~p~ AND sk IN [~a~,~b~,~c~]'}"),
        SELECT_UP_TO_A_LIMIT(false, "ExecuteStatement", "{'ConsistentRead':true,'Limit':2,"
                + "'Statement':'SELECT * FROM `Orders` WHERE pk = ~p~ AND sk IN [~a~,~b~,~c~]'}"),
        BATCH_OF_READS(false, "BatchExecuteStatement", "{'Statements':[{'ConsistentRead':true,"
                + "'Statement':'SELECT * FROM `Orders` WHERE pk = ~p~ AND sk = ~a~'}]}"),
        TRANSACTION_OF_READS(false, "ExecuteTransaction", "{'TransactStatements':["
                + "{'Statement':'SELECT * FROM `Orders` WHERE pk = ~p~ AND sk = ~a~'},"
                + "{'Statement':'SELECT * FROM `Orders` WHERE pk = ~p~ AND sk = ~b~'}]}");

        private final boolean write;
        private final String action;
        private final String request;

        Operation(boolean write, String action, String request) {
            this.write = write;
            this.action = action;
            this.request = request;
        }
    }

    @Parameter
    private DynamoDbItemEngine engine;

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final TestTime time = TestTime.create();
    private final DynamoDbStreamService streams = mock(DynamoDbStreamService.class);
    private DynamoDbPartitionLimit writeLimit;
    private DynamoDbPartitionLimit readLimit;
    private DynamoDbService service;
    private NativeDynamoDbJsonHandler handler;

    @BeforeEach
    void createTableWithItems() {
        service = new DynamoDbService(engine, new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver(REGION, "000000000000"), streams);
        handler = new NativeDynamoDbJsonHandler(service, null, null, mapper);
        service.createTable(TABLE,
                List.of(new KeySchemaElement("pk", "HASH"), new KeySchemaElement("sk", "RANGE")),
                new ArrayList<>(List.of(new AttributeDefinition("pk", "S"), new AttributeDefinition("sk", "S"))),
                5L, 5L, List.of(), REGION);
        for (String sk : List.of("a", "b", "c")) {
            service.putItem(TABLE, json("{'pk':{'S':'p'},'sk':{'S':'" + sk + "'},'text':{'S':'" + "x".repeat(5000)
                    + "'}}"), REGION);
        }
    }

    @ParameterizedTest
    @EnumSource
    void anOperationTakesTheUnitsItReports(Operation operation) {
        prepare(operation);
        double sum = 0;
        for (JsonNode entry : each(succeed(operation).path("ConsumedCapacity"))) {
            sum += entry.path("CapacityUnits").asDouble();
        }
        int reported = (int) sum;
        assertTrue(reported > 0, "no capacity reported");
        assertEquals(reported, sum, "the limit is a whole number, so the operation has to report one");

        createTableWithItems();
        prepare(operation);
        limit(reported + 1);
        succeed(operation);
        assertDoesNotThrow(() -> {
            if (operation.write) {
                probe(true);
            } else {
                readHalfAUnit();
                readHalfAUnit();
            }
        }, "it took more than the " + reported + " units it reports");

        createTableWithItems();
        prepare(operation);
        limit(reported);
        succeed(operation);
        assertThrows(DynamoDbThrottledException.class, () -> probe(operation.write),
                "it took less than the " + reported + " units it reports");
    }

    // Catches: a request of several parts that uses up its own units, so that it fails on an idle key and no retry helps.
    @ParameterizedTest
    @EnumSource
    void anIdleKeyLetsEveryOperationThrough(Operation operation) {
        prepare(operation);
        limit(1);
        succeed(operation);
    }

    @ParameterizedTest
    @EnumSource
    void aHotKeyRefusesEveryOperationAndNothingChanges(Operation operation) {
        prepare(operation);
        limit(1);
        probe(operation.write);
        List<JsonNode> before = items();
        clearInvocations(streams);

        if (operation.action.equals("BatchExecuteStatement")) {
            assertEquals("ProvisionedThroughputExceeded",
                    entity(call(operation)).at("/Responses/0/Error/Code").asString());
        } else {
            assertThrows(DynamoDbThrottledException.class, () -> call(operation));
        }

        assertEquals(before, items());
        verify(streams, never()).captureEvent(any(), any(), any(), any(), any());
    }

    // Catches: a request that DynamoDB refuses for another reason using up units, so that the corrected one is throttled.
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            PutItem | {'TableName':'Orders','Item':{'pk':{'S':'p'}}}
            UpdateItem | {'TableName':'Orders','Key':{'pk':{'S':'p'},'sk':{'S':'a'}},'UpdateExpression':'SET sk = :s','ExpressionAttributeValues':{':s':{'S':'z'}}}
            UpdateItem | {'TableName':'Orders','Key':{'pk':{'S':'p'},'sk':{'S':'a'}},'UpdateExpression':'SET n = missing + :n','ExpressionAttributeValues':{':n':{'N':'1'}}}
            BatchWriteItem | {'RequestItems':{'Orders':[{'DeleteRequest':{'Key':{'pk':{'S':'p'},'sk':{'S':'a'}}}},{'DeleteRequest':{'Key':{'pk':{'S':'p'},'sk':{'S':'a'}}}}]}}
            BatchGetItem | {'RequestItems':{'Orders':{'Keys':[{'pk':{'S':'p'},'sk':{'S':'a'}},{'pk':{'S':'p'},'sk':{'S':'a'}}]}}}
            GetItem | {'TableName':'Orders','Key':{'pk':{'S':'p'}}}
            Query | {'TableName':'Orders','KeyConditionExpression':'pk = :p AND n = :p','ExpressionAttributeValues':{':p':{'S':'p'}}}
            TransactWriteItems | {'TransactItems':[{'Delete':{'TableName':'Orders','Key':{'pk':{'S':'p'},'sk':{'S':'a'}}}},{'Delete':{'TableName':'Orders','Key':{'pk':{'S':'p'},'sk':{'S':'a'}}}}]}
            TransactWriteItems | {'TransactItems':[{'Update':{'TableName':'Orders','Key':{'pk':{'S':'p'},'sk':{'S':'a'}},'UpdateExpression':'SET n = missing + :n','ExpressionAttributeValues':{':n':{'N':'1'}}}}]}
            TransactGetItems | {'TransactItems':[{'Get':{'TableName':'Orders','Key':{'pk':{'S':'p'},'sk':{'S':'a'}}}},{'Get':{'TableName':'Orders','Key':{'pk':{'S':'p'},'sk':{'S':'a'}}}}]}
            ExecuteStatement | {'Statement':'UPDATE `Orders` SET n = missing + 1 WHERE pk = ~p~ AND sk = ~a~'}
            ExecuteStatement | {'Statement':'SELECT * FROM `Orders` WHERE pk = ~p~ AND sk = 1'}
            ExecuteTransaction | {'TransactStatements':[{'Statement':'SELECT * FROM `Orders` WHERE pk = ~p~ AND sk = ~a~'},{'Statement':'SELECT * FROM `Orders` WHERE pk = ~p~ AND sk = ~a~'}]}
            """, quoteCharacter = '^')
    void anInvalidRequestTakesNoUnits(String action, String request) {
        limit(1);
        try {
            assertEquals(400, handle(action, request).getStatus());
        } catch (AwsException e) {
            assertEquals("ValidationException", e.getErrorCode());
        }
        assertEquals(0, writeLimit.trackedKeys(), "it took write units");
        assertEquals(0, readLimit.trackedKeys(), "it took read units");
    }

    // Catches: the limit walking through the indexes of a table while UpdateTable changes them, which failed a read with an
    // internal error. The index is on a key of the table, so the attribute definitions, which every request reads, stay.
    @Test
    void readsRunWhileIndexesComeAndGo() throws Exception {
        limit(Integer.MAX_VALUE);
        StartGate.Results<Boolean> results = StartGate.runConcurrently(4, thread -> {
            for (int i = 0; i < 400; i++) {
                if (thread == 0) {
                    GlobalSecondaryIndex index = new GlobalSecondaryIndex("BySort",
                            List.of(new KeySchemaElement("sk", "HASH")), null, "KEYS_ONLY", List.of());
                    service.updateTable(TABLE, null, null, List.of(index), List.of(), List.of(), REGION);
                    service.updateTable(TABLE, null, null, List.of(), List.of("BySort"), List.of(), REGION);
                } else {
                    call(Operation.GET_ITEM);
                    call(Operation.BATCH_GET_ITEM);
                }
            }
            return true;
        });
        assertEquals(List.of(), results.errors());
    }

    /** A replay needs the call it repeats. */
    private void prepare(Operation operation) {
        if (operation == Operation.REPLAY) {
            succeed(operation);
        }
    }

    private void limit(int unitsPerSecond) {
        writeLimit = new DynamoDbPartitionLimit(unitsPerSecond, time::nanoTime);
        readLimit = new DynamoDbPartitionLimit(unitsPerSecond, time::nanoTime);
        service.usePartitionLimits(writeLimit, readLimit);
    }

    /** A request of one unit on the partition key of all requests. */
    private void probe(boolean write) {
        String key = "{'pk':{'S':'p'},'sk':{'S':'probe'}}";
        handle(write ? "DeleteItem" : "GetItem",
                "{'TableName':'Orders','Key':" + key + (write ? "" : ",'ConsistentRead':true") + "}");
    }

    private void readHalfAUnit() {
        handle("GetItem", "{'TableName':'Orders','Key':{'pk':{'S':'p'},'sk':{'S':'probe'}}}");
    }

    private Response handle(String action, String request) {
        try {
            return handler.handle(action, json(request), REGION);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private Response call(Operation operation) {
        return handle(operation.action,
                operation.request.replaceFirst("\\{", "{'ReturnConsumedCapacity':'TOTAL',"));
    }

    private JsonNode succeed(Operation operation) {
        Response response = call(operation);
        assertEquals(200, response.getStatus());
        JsonNode answer = entity(response);
        answer.path("Responses").forEach(member -> assertTrue(member.path("Error").isMissingNode(), member.toString()));
        return answer;
    }

    private JsonNode entity(Response response) {
        return mapper.convertValue(response.getEntity(), JsonNode.class);
    }

    private static Iterable<JsonNode> each(JsonNode oneOrMany) {
        return oneOrMany.isArray() ? oneOrMany : List.of(oneOrMany);
    }

    private List<JsonNode> items() {
        List<JsonNode> items = new ArrayList<>();
        for (String sk : List.of("a", "b", "c", "new")) {
            items.add(service.getItem(TABLE, json("{'pk':{'S':'p'},'sk':{'S':'" + sk + "'}}"), REGION));
        }
        return items;
    }

    /** Written with ' for " in JSON, and in a PartiQL statement with ` for " and ~ for '. */
    private JsonNode json(String text) {
        return mapper.readTree(text.replace('\'', '"').replace("`", "\\\"").replace('~', '\''));
    }
}
