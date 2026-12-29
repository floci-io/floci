package io.floci.aws.services.dynamodb;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.services.dynamodb.ContributorInsightsRequests.countedUnits;
import static io.floci.aws.services.dynamodb.ContributorInsightsRequests.createIndexedTable;
import static io.floci.aws.services.dynamodb.ContributorInsightsRequests.enableInsights;
import static io.floci.aws.services.dynamodb.ContributorInsightsRequests.send;
import static io.floci.aws.testing.DynamoDbRequests.ddb;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Sends each operation to a table counted by Contributor Insights and reads the counters. Every request asks for
 * its ConsumedCapacity too, which the counted units have to add up to. A write transaction drops the rest of its split.
 */
@QuarkusTest
class DynamoDbKeyUsageIntegrationTest {

    private static final int READ = 1;
    private static final int WRITE = 3;

    @Inject
    DynamoDbService service;

    private String table;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    /** p1 is stored before the counters start, so a test sees only its own requests. */
    @BeforeEach
    void createCountedTable(TestInfo test) {
        table = "KeyUsage-" + test.getTestMethod().orElseThrow().getName();
        createIndexedTable(table);
        send("PutItem", "{'TableName':'%s','Item':%s}".formatted(table, item("p1", "g1")));
        enableInsights(table);
    }

    private static String item(String pk, String g) {
        return "{'pk':{'S':'%s'},'sk':{'N':'1'},'g':{'S':'%s'},'l':{'S':'l'},'n':{'N':'0'}}".formatted(pk, g);
    }

    private static String key(String pk) {
        return "{'pk':{'S':'%s'},'sk':{'N':'1'}}".formatted(pk);
    }

    private Map<List<String>, Double> tableUnits() {
        return countedUnits(service, tableArn());
    }

    private Map<List<String>, Double> indexUnits() {
        return countedUnits(service, tableArn() + "/index/byG");
    }

    private String tableArn() {
        return arn(table);
    }

    private static String arn(String tableName) {
        return "arn:aws:dynamodb:us-east-1:000000000000:table/" + tableName;
    }

    private double counted() {
        return tableUnits().values().stream().mapToDouble(Double::doubleValue).sum()
                + indexUnits().values().stream().mapToDouble(Double::doubleValue).sum();
    }

    /** Sends a request and checks that it counted as many units as its answer reports. */
    private void count(int weight, String action, String members) {
        double before = counted();
        JsonNode capacity = send(action, "{'ReturnConsumedCapacity':'TOTAL'," + members + "}").path("ConsumedCapacity");
        double reported = capacity.isArray() ? capacity.get(0).path("CapacityUnits").asDouble()
                : capacity.path("CapacityUnits").asDouble();
        assertEquals(weight * reported, counted() - before, action + " " + capacity);
    }

    private String named() {
        return "'TableName':'" + table + "',";
    }

    @Test
    void putItemCountsTheTableKeyAndTheIndexKey() {
        count(WRITE, "PutItem", named() + "'Item':" + item("p2", "g2"));

        assertEquals(Map.of(List.of("p2"), 6.0), tableUnits(), "the local index belongs to the table key");
        assertEquals(Map.of(List.of("g2"), 3.0), indexUnits());
    }

    @Test
    void aPutThatMovesAnItemCountsBothIndexKeys() {
        count(WRITE, "PutItem", named() + "'Item':" + item("p1", "g2"));

        assertEquals(Map.of(List.of("p1"), 3.0), tableUnits());
        assertEquals(Map.of(List.of("g1"), 3.0, List.of("g2"), 3.0), indexUnits());
    }

    @Test
    void updateItemCountsAMoveAndAnUnindexedChange() {
        count(WRITE, "UpdateItem", named() + "'Key':" + key("p1")
                + ",'UpdateExpression':'SET n = :n','ExpressionAttributeValues':{':n':{'N':'1'}}");
        assertEquals(Map.of(), indexUnits());
        count(WRITE, "UpdateItem", named() + "'Key':" + key("p1")
                + ",'UpdateExpression':'SET g = :g','ExpressionAttributeValues':{':g':{'S':'g3'}}");

        assertEquals(Map.of(List.of("p1"), 6.0), tableUnits());
        assertEquals(Map.of(List.of("g1"), 3.0, List.of("g3"), 3.0), indexUnits());
    }

    @Test
    void deleteItemCountsAMissingItemToo() {
        count(WRITE, "DeleteItem", named() + "'Key':" + key("p1"));
        count(WRITE, "DeleteItem", named() + "'Key':" + key("missing"));

        assertEquals(Map.of(List.of("p1"), 6.0, List.of("missing"), 3.0), tableUnits());
        assertEquals(Map.of(List.of("g1"), 3.0), indexUnits());
    }

    @Test
    void getItemCountsHalfUnitsAndAMissingItem() {
        count(READ, "GetItem", named() + "'Key':" + key("p1"));
        count(READ, "GetItem", named() + "'ConsistentRead':true,'Key':" + key("p1"));
        count(READ, "GetItem", named() + "'Key':" + key("missing"));

        assertEquals(Map.of(List.of("p1"), 1.5, List.of("missing"), 0.5), tableUnits());
        assertEquals(Map.of(), indexUnits());
    }

    @Test
    void queryCountsItsPartitionKeyWhereItReads() {
        count(READ, "Query", named() + "'KeyConditionExpression':'pk = :k','ExpressionAttributeValues':{':k':{'S':'p1'}}");
        assertEquals(Map.of(List.of("p1"), 0.5), tableUnits());

        count(READ, "Query", named() + "'IndexName':'byG','KeyConditionExpression':'g = :k',"
                + "'ExpressionAttributeValues':{':k':{'S':'nothing here'}}");
        assertEquals(Map.of(List.of("nothing here"), 0.5), indexUnits());

        count(READ, "Query", named() + "'IndexName':'byL','Select':'ALL_ATTRIBUTES','KeyConditions':{'pk':"
                + "{'ComparisonOperator':'EQ','AttributeValueList':[{'S':'p1'}]}}");
        assertEquals(Map.of(List.of("p1"), 1.5), tableUnits(), "the index read and the fetched item");
    }

    @Test
    void batchGetItemCountsEachRequestedKey() {
        count(READ, "BatchGetItem", "'RequestItems':{'" + table + "':{'Keys':[" + key("p1") + "," + key("missing") + "]}}");

        assertEquals(Map.of(List.of("p1"), 0.5, List.of("missing"), 0.5), tableUnits());
    }

    @Test
    void batchWriteItemCountsEachWrite() {
        count(WRITE, "BatchWriteItem", "'RequestItems':{'" + table + "':[{'DeleteRequest':{'Key':" + key("p1")
                + "}},{'PutRequest':{'Item':" + item("p2", "g2") + "}}]}");

        assertEquals(Map.of(List.of("p1"), 6.0, List.of("p2"), 6.0), tableUnits());
        assertEquals(Map.of(List.of("g1"), 3.0, List.of("g2"), 3.0), indexUnits());
    }

    @Test
    void aBatchOverTwoTablesCountsOnlyTheOneWithInsights() {
        String second = createSecondTable();
        send("BatchWriteItem", "{'RequestItems':{'" + second + "':[{'PutRequest':{'Item':" + item("b1", "g2") + "}}],'"
                + table + "':[{'PutRequest':{'Item':" + item("a1", "g2") + "}}]}}");

        assertEquals(Map.of(List.of("a1"), 6.0), tableUnits());
        assertEquals(Map.of(List.of("g2"), 3.0), indexUnits());
        assertEquals(Map.of(), countedUnits(service, arn(second)));
    }

    @Test
    void aWriteTransactionSplitsTheTableUnitsAndCountsItsReplayAsReads() {
        String transaction = "'ClientRequestToken':'" + UUID.randomUUID() + "','TransactItems':["
                + "{'Put':{" + named() + "'Item':" + item("p2", "g2") + "}},"
                + "{'ConditionCheck':{" + named() + "'Key':" + key("p1") + ",'ConditionExpression':'attribute_exists(pk)'}}]";
        send("TransactWriteItems", "{'ReturnConsumedCapacity':'TOTAL'," + transaction + "}");
        assertEquals(Map.of(List.of("p2"), 6.0, List.of("p1"), 6.0), tableUnits(), "5 units, 2 for each member");
        assertEquals(Map.of(List.of("g2"), 3.0), indexUnits());

        count(READ, "TransactWriteItems", transaction);
        assertEquals(Map.of(List.of("p2"), 8.0, List.of("p1"), 8.0), tableUnits());
        assertEquals(Map.of(List.of("g2"), 3.0), indexUnits());
    }

    private static final String LARGE = ",'blob':{'S':'" + "x".repeat(2_500) + "'}";

    private static String put(String tableName, String pk, String attributes, String condition) {
        return "{'Put':{'TableName':'" + tableName + "','Item':{'pk':{'S':'" + pk + "'},'sk':{'N':'1'}" + attributes + "}"
                + condition + "}}";
    }

    private JsonNode transact(String... members) {
        return send("TransactWriteItems", "{'ReturnConsumedCapacity':'INDEXES','TransactItems':["
                + String.join(",", members) + "]}").path("ConsumedCapacity");
    }

    private static void failTransaction(String reasons, String... members) {
        ddb("TransactWriteItems", ("{'TransactItems':[" + String.join(",", members) + "]}").replace('\'', '"'))
                .statusCode(400)
                .body("__type", endsWith("TransactionCanceledException"))
                .body("message", endsWith(reasons))
                .body("ConsumedCapacity", nullValue());
    }

    /** The transactions of a run on AWS on 2026-12-27, adapted to this table, with the numbers AWS answered. */
    @Test
    void writeTransactionsHaveTheNumbersOfAws() {
        JsonNode capacity = transact(put(table, "ts1", LARGE, ""), put(table, "ts2", "", ""));
        assertEquals(8, capacity.at("/0/Table/CapacityUnits").asDouble());
        assertEquals(8, capacity.at("/0/CapacityUnits").asDouble());
        assertEquals(Map.of(List.of("ts1"), 12.0, List.of("ts2"), 12.0), tableUnits());

        send("PutItem", "{" + named() + "'Item':{'pk':{'S':'big'},'sk':{'N':'1'}" + LARGE + "}}");
        assertEquals(9.0, tableUnits().get(List.of("big")));
        capacity = transact(put(table, "tu1", "", ""), put(table, "tu2", ",'l':{'S':'l'},'g':{'S':'g2'}", ""),
                "{'ConditionCheck':{" + named() + "'Key':" + key("big") + ",'ConditionExpression':'attribute_exists(pk)'}}");
        assertEquals(10, capacity.at("/0/Table/CapacityUnits").asDouble());
        assertEquals(1, capacity.at("/0/LocalSecondaryIndexes/byL/CapacityUnits").asDouble());
        assertEquals(1, capacity.at("/0/GlobalSecondaryIndexes/byG/CapacityUnits").asDouble());
        assertEquals(12, capacity.at("/0/CapacityUnits").asDouble());
        assertEquals(Map.of(List.of("ts1"), 12.0, List.of("ts2"), 12.0, List.of("tu1"), 9.0, List.of("tu2"), 9.0,
                List.of("big"), 18.0), tableUnits());
        assertEquals(Map.of(List.of("g2"), 3.0), indexUnits());

        failTransaction("[ConditionalCheckFailed, None]",
                put(table, "big", ",'g':{'S':'g3'}", ",'ConditionExpression':'attribute_not_exists(pk)'"),
                put(table, "new", ",'g':{'S':'g3'}", ""));
        assertEquals(30.0, tableUnits().get(List.of("big")));
        assertEquals(12.0, tableUnits().get(List.of("new")));
        assertEquals(Map.of(List.of("g2"), 3.0), indexUnits(), "no index is written");
    }

    @Test
    void aTransactionOverTwoTablesSplitsEachTableOnItsOwn() {
        String second = createSecondTable();
        String mustBeNew = ",'ConditionExpression':'attribute_not_exists(pk)'";
        String[] members = {put(table, "a1", LARGE, mustBeNew), put(second, "b1", "", ""), put(table, "a2", "", "")};

        transact(members);
        assertEquals(Map.of(List.of("a1"), 12.0, List.of("a2"), 12.0), tableUnits());
        assertEquals(Map.of(), countedUnits(service, arn(second)), "Insights is off there");

        send("UpdateContributorInsights", "{'TableName':'" + second + "','ContributorInsightsAction':'ENABLE'}");
        failTransaction("[ConditionalCheckFailed, None, None]", members);
        assertEquals(Map.of(List.of("a1"), 24.0, List.of("a2"), 24.0), tableUnits());
        assertEquals(Map.of(List.of("b1"), 6.0), countedUnits(service, arn(second)));
    }

    private String createSecondTable() {
        String second = table + "-2";
        send("CreateTable", """
                {'TableName':'%s','BillingMode':'PAY_PER_REQUEST',
                 'KeySchema':[{'AttributeName':'pk','KeyType':'HASH'},{'AttributeName':'sk','KeyType':'RANGE'}],
                 'AttributeDefinitions':[{'AttributeName':'pk','AttributeType':'S'},
                     {'AttributeName':'sk','AttributeType':'N'}]}
                """.formatted(second));
        return second;
    }

    @Test
    void aCancelledPutCountsTheSizeOfALargerNewItem() {
        failTransaction("[ConditionalCheckFailed]",
                put(table, "missing", LARGE, ",'ConditionExpression':'attribute_exists(pk)'"));

        assertEquals(Map.of(List.of("missing"), 18.0), tableUnits());
        assertEquals(Map.of(), indexUnits());
    }

    @Test
    void aTransactionCancelledWithoutAFailedConditionIsNotCounted() {
        failTransaction("[ValidationError, None]", "{'Update':{" + named() + "'Key':" + key("p1")
                + ",'UpdateExpression':'SET n = g + :n','ExpressionAttributeValues':{':n':{'N':'1'}}}}",
                put(table, "p2", "", ""));

        assertEquals(Map.of(), tableUnits());
    }

    @Test
    void transactGetItemsCountsEachMember() {
        count(READ, "TransactGetItems", "'TransactItems':[{'Get':{" + named() + "'Key':" + key("p1") + "}},"
                + "{'Get':{" + named() + "'Key':" + key("missing") + "}}]");

        assertEquals(Map.of(List.of("p1"), 2.0, List.of("missing"), 2.0), tableUnits());
    }

    @Test
    void aRequestIsCountedWithoutAskingForItsCapacity() {
        send("PutItem", "{" + named() + "'Item':" + item("p2", "g2") + "}");
        send("BatchWriteItem", "{'RequestItems':{'" + table + "':[{'DeleteRequest':{'Key':" + key("p2") + "}}]}}");

        assertEquals(Map.of(List.of("p2"), 12.0), tableUnits());
        assertEquals(Map.of(List.of("g2"), 6.0), indexUnits());
    }

    @Test
    void aFailedConditionCountsTheSizeOfTheExistingItemForTheTableKey() {
        String big = "{'pk':{'S':'big'},'sk':{'N':'1'},'g':{'S':'g1'},'l':{'S':'l'},'blob':{'S':'%s'}}"
                .formatted("x".repeat(2_500));
        send("PutItem", "{" + named() + "'Item':" + big + "}");
        assertEquals(Map.of(List.of("big"), 12.0), tableUnits());

        String mustBeNew = ",'ConditionExpression':'attribute_not_exists(pk)'}";
        fail("PutItem", "'Item':" + item("big", "g2") + mustBeNew);
        assertEquals(Map.of(List.of("big"), 21.0), tableUnits());
        fail("DeleteItem", "'Key':" + key("big") + mustBeNew);
        assertEquals(Map.of(List.of("big"), 30.0), tableUnits());
        fail("UpdateItem", "'Key':" + key("big") + ",'Expected':{'n':{'Value':{'N':'7'}}},"
                + "'ReturnValuesOnConditionCheckFailure':'ALL_OLD'}");
        fail("PutItem", "'Item':" + big.replace("'big'", "'p1'") + mustBeNew);
        fail("UpdateItem", "'Key':" + key("missing") + ",'UpdateExpression':'SET n = pk',"
                + "'ConditionExpression':'attribute_exists(pk)'}");

        assertEquals(Map.of(List.of("big"), 39.0, List.of("p1"), 3.0, List.of("missing"), 3.0), tableUnits());
        assertEquals(Map.of(List.of("g1"), 3.0), indexUnits());
    }

    private void fail(String action, String members) {
        ddb(action, ("{" + named() + members).replace('\'', '"')).statusCode(400)
                .body("__type", endsWith("ConditionalCheckFailedException"));
    }

    @Test
    void scanAndPartiQLAreNotCounted() {
        send("Scan", "{'TableName':'" + table + "'}");
        send("ExecuteStatement", "{'Statement':'DELETE FROM \\'%s\\' WHERE pk = ? AND sk = ?',".formatted(table)
                + "'Parameters':[{'S':'p1'},{'N':'1'}]}");
        String statement = "{'TransactStatements':[{'Statement':'UPDATE \\'%s\\' SET n = 1 WHERE pk = ? AND sk = ?".formatted(table);
        String parameters = "','Parameters':[{'S':'p2'},{'N':'1'}]}]}";
        send("PutItem", "{" + named() + "'Item':" + item("p2", "g2") + "}");
        Map<List<String>, Double> counted = tableUnits();
        send("ExecuteTransaction", statement + parameters);
        ddb("ExecuteTransaction", (statement + " AND n = 7" + parameters).replace('\'', '"'))
                .statusCode(400).body("__type", endsWith("TransactionCanceledException"));

        assertEquals(Map.of(List.of("p2"), 6.0), counted);
        assertEquals(counted, tableUnits());
        assertEquals(Map.of(List.of("g2"), 3.0), indexUnits());
    }
}
