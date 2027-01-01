package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.GlobalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.testing.TestTime;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.Parameter;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.provider.ArgumentsSource;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;

import static io.floci.aws.services.dynamodb.ContributorInsightsRequests.countedUnits;
import static io.floci.aws.services.dynamodb.ContributorInsightsRequests.json;
import static io.floci.aws.services.dynamodb.ContributorInsightsRequests.refusals;
import static io.floci.aws.testing.DynamoDbRequests.handle;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * What the report of throttled keys counts, for each kind of request. See {@code throttleCount} and the rules after it in
 * {@code tools/aws/sources/dynamodb-throttling.json}. The rest was measured on AWS on 2027-01-01. Each key has one unit, and the clock stands still, so a key is hot after its first request.
 */
@ParameterizedClass
@ArgumentsSource(DynamoDbEveryEngine.class)
class DynamoDbThrottledKeysTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String TABLE_ARN = "arn:aws:dynamodb:us-east-1:000000000000:table/Orders";
    private static final String INDEX_ARN = TABLE_ARN + "/index/ByGroup";
    private static final String BOTH = "ACCESSED_AND_THROTTLED_KEYS";

    @Parameter
    private DynamoDbItemEngine engine;

    private final TestTime time = TestTime.create();
    private final InMemoryStorage<String, TableDefinition> tables = new InMemoryStorage<>();
    private DynamoDbService service;
    private NativeDynamoDbJsonHandler handler;

    @BeforeEach
    void setUp() {
        start();
        service.createTable("Orders", List.of(new KeySchemaElement("pk", "HASH")),
                List.of(new AttributeDefinition("pk", "S"), new AttributeDefinition("g", "S")), 5L, 5L,
                List.of(new GlobalSecondaryIndex("ByGroup", List.of(new KeySchemaElement("g", "HASH")), null, "ALL",
                        List.of())), REGION);
        insights(null, true, BOTH);
        insights("ByGroup", true, BOTH);
    }

    private void start() {
        service = new DynamoDbService(engine, tables, new InMemoryStorage<>(), new RegionResolver(REGION, ACCOUNT), null);
        service.usePartitionLimits(limit(), limit());
        handler = new NativeDynamoDbJsonHandler(service, null, null, JacksonConfig.jsonMapper());
    }

    private DynamoDbPartitionLimit limit() {
        return new DynamoDbPartitionLimit(1, time::nanoTime);
    }

    private void insights(String indexName, boolean enable, String mode) {
        service.updateContributorInsights("Orders", indexName, enable, mode, REGION);
    }

    @Test
    void aRefusedWriteCountsOnceForItsKeyWhateverItCosts() {
        put("hot");
        put("cold");

        refused("PutItem", "'TableName':'Orders','Item':{'pk':{'S':'hot'},'big':{'S':'" + "x".repeat(50_000) + "'}}");
        refused("UpdateItem", "'TableName':'Orders','Key':{'pk':{'S':'hot'}},'UpdateExpression':'REMOVE a'");
        refused("DeleteItem", "'TableName':'Orders','Key':{'pk':{'S':'hot'}}");
        refused("PutItem", item("hot") + ",'ConditionExpression':'attribute_not_exists(pk)'");

        assertEquals(Map.of(List.of("hot"), 4.0), refusals(service, TABLE_ARN));
        assertEquals(Map.of(List.of("hot"), 3.0, List.of("cold"), 3.0), countedUnits(service, TABLE_ARN));
    }

    @Test
    void aBatchCountsEachItemThatItDoesNotWrite() {
        put("hot");
        put("hot2");
        send("BatchWriteItem", "'RequestItems':{'Orders':[" + write("hot") + "," + write("hot2") + "," + write("cold") + "]}");
        assertEquals(Map.of(List.of("hot"), 1.0, List.of("hot2"), 1.0), refusals(service, TABLE_ARN));

        refused("BatchWriteItem", "'RequestItems':{'Orders':[" + write("hot") + "," + write("hot2") + "]}");
        assertEquals(Map.of(List.of("hot"), 2.0, List.of("hot2"), 2.0), refusals(service, TABLE_ARN));
    }

    @Test
    void aBatchCountsEachItemThatItDoesNotRead() {
        send("GetItem", "'TableName':'Orders','ConsistentRead':true,'Key':{'pk':{'S':'hot'}}");

        JsonNode answer = send("BatchGetItem",
                "'RequestItems':{'Orders':{'Keys':[{'pk':{'S':'hot'}},{'pk':{'S':'cold'}}]}}");

        assertEquals(1, answer.at("/UnprocessedKeys/Orders/Keys").size());
        assertEquals(Map.of(List.of("hot"), 1.0), refusals(service, TABLE_ARN));
    }

    @Test
    void aRefusedTransactionCountsAllItsItems() {
        put("hot");

        refused("TransactWriteItems", "'TransactItems':[" + transactPut("hot", "") + "," + transactPut("cold", "") + "]");

        assertEquals(Map.of(List.of("hot"), 1.0, List.of("cold"), 1.0), refusals(service, TABLE_ARN));
    }

    @Test
    void aTransactionThatAnotherItemCancelsCountsNothing() {
        put("hot");

        JsonNode answer = send("TransactWriteItems", "'TransactItems':[" + transactPut("hot", "") + ","
                + transactPut("cold", ",'ConditionExpression':'attribute_exists(pk)'") + "]");

        assertEquals(2, answer.path("CancellationReasons").size());
        assertEquals(Map.of(), refusals(service, TABLE_ARN));
    }

    @Test
    void aHotIndexCountsForTheKeysOfTheTable() {
        send("PutItem", "'TableName':'Orders','Item':{'pk':{'S':'a'},'g':{'S':'hot'}}");

        refused("PutItem", "'TableName':'Orders','Item':{'pk':{'S':'b'},'g':{'S':'hot'}}");

        assertEquals(Map.of(List.of("b"), 1.0), refusals(service, TABLE_ARN));
        assertEquals(Map.of(), refusals(service, INDEX_ARN));
    }

    @Test
    void aRefusedReadCountsForTheKeysItReads() {
        String get = "'TableName':'Orders','ConsistentRead':true,'Key':{'pk':{'S':'hot'}}";
        send("GetItem", get);
        refused("GetItem", get);
        refused("Query", "'TableName':'Orders'," + where("pk"));
        refused("BatchGetItem", "'RequestItems':{'Orders':{'Keys':[{'pk':{'S':'hot'}}]}}");
        refused("TransactGetItems", "'TransactItems':[" + transactGet("hot") + "," + transactGet("cold") + "]");

        assertEquals(Map.of(List.of("hot"), 4.0, List.of("cold"), 1.0), refusals(service, TABLE_ARN));
    }

    @Test
    void aRefusedQueryOfAnIndexCountsForTheIndex() {
        refuseAQueryOfTheIndex();

        assertEquals(Map.of(List.of("hot"), 1.0), refusals(service, INDEX_ARN));
        assertEquals(Map.of(), refusals(service, TABLE_ARN));
    }

    @Test
    void aPartiQlStatementCountsNothing() {
        put("hot");
        String get = "'TableName':'Orders','ConsistentRead':true,'Key':{'pk':{'S':'hot'}}";
        send("GetItem", get);

        refused("ExecuteStatement", "'Statement':'DELETE FROM Orders WHERE pk=?','Parameters':[{'S':'hot'}]");
        refused("ExecuteStatement", "'Statement':'SELECT * FROM Orders WHERE pk=?','Parameters':[{'S':'hot'}]");
        refused("ExecuteTransaction",
                "'TransactStatements':[{'Statement':'DELETE FROM Orders WHERE pk=?','Parameters':[{'S':'hot'}]}]");
        JsonNode batch = send("BatchExecuteStatement",
                "'Statements':[{'Statement':'DELETE FROM Orders WHERE pk=?','Parameters':[{'S':'hot'}]}]");

        assertEquals("ProvisionedThroughputExceeded", batch.at("/Responses/0/Error/Code").asString());
        assertEquals(Map.of(), refusals(service, TABLE_ARN));
    }

    @Test
    void aChangeOfTheModeKeepsTheCounts() {
        put("hot");
        refused("PutItem", item("hot"));

        insights(null, true, "THROTTLED_KEYS");
        insights(null, true, BOTH);

        assertEquals(Map.of(List.of("hot"), 1.0), refusals(service, TABLE_ARN));
    }

    @Test
    void aDeletedIndexTakesItsCountsWithIt() {
        refuseAQueryOfTheIndex();
        put("hot");
        refused("PutItem", item("hot"));

        send("UpdateTable", "'TableName':'Orders','GlobalSecondaryIndexUpdates':[{'Delete':{'IndexName':'ByGroup'}}]");

        assertEquals(Map.of(), refusals(service, INDEX_ARN));
        assertEquals(Map.of(List.of("hot"), 1.0), refusals(service, TABLE_ARN));
    }

    @Test
    void aPurgedAccountTakesItsCountsWithIt() {
        refuseAQueryOfTheIndex();

        service.purgeAccount("111111111111");
        assertEquals(Map.of(List.of("hot"), 1.0), refusals(service, INDEX_ARN));
        service.purgeAccount(ACCOUNT);
        assertEquals(Map.of(), refusals(service, INDEX_ARN));
    }

    @Test
    void aResetForgetsTheCounts() {
        refuseAQueryOfTheIndex();

        service.clearProcessState();

        assertEquals(Map.of(), refusals(service, INDEX_ARN));
    }

    @Test
    void aRestartCountsAgainFromZeroAlsoInTheModeForThrottledKeys() {
        insights(null, true, "THROTTLED_KEYS");
        put("hot");
        refused("PutItem", item("hot"));

        start();

        assertEquals(Map.of(), refusals(service, TABLE_ARN));
        put("hot");
        refused("PutItem", item("hot"));
        assertEquals(Map.of(List.of("hot"), 1.0), refusals(service, TABLE_ARN));
    }

    @Test
    void theModeForThrottledKeysCountsOnlyThem() {
        insights(null, true, "THROTTLED_KEYS");
        put("hot");
        refused("PutItem", item("hot"));

        assertEquals(Map.of(List.of("hot"), 1.0), refusals(service, TABLE_ARN));
        assertEquals(Map.of(), countedUnits(service, TABLE_ARN));

        insights(null, false, null);
        refused("PutItem", item("hot"));
        assertEquals(Map.of(), refusals(service, TABLE_ARN));
    }

    /** Counts one refusal for the index key "hot". */
    private void refuseAQueryOfTheIndex() {
        String query = "'TableName':'Orders','IndexName':'ByGroup'," + where("g");
        send("Query", query);
        send("Query", query);
        refused("Query", query);
    }

    private void put(String pk) {
        send("PutItem", item(pk));
    }

    private static String item(String pk) {
        return "'TableName':'Orders','Item':{'pk':{'S':'" + pk + "'}}";
    }

    private static String write(String pk) {
        return "{'PutRequest':{'Item':{'pk':{'S':'" + pk + "'}}}}";
    }

    private static String transactPut(String pk, String more) {
        return "{'Put':{" + item(pk) + more + "}}";
    }

    private static String transactGet(String pk) {
        return "{'Get':{'TableName':'Orders','Key':{'pk':{'S':'" + pk + "'}}}}";
    }

    private static String where(String attribute) {
        return "'KeyConditionExpression':'" + attribute + " = :v','ExpressionAttributeValues':{':v':{'S':'hot'}}";
    }

    private JsonNode send(String action, String members) {
        return handle(handler, action, json("{" + members + "}"), REGION);
    }

    private void refused(String action, String members) {
        assertThrows(DynamoDbThrottledException.class, () -> send(action, members), action);
    }
}
