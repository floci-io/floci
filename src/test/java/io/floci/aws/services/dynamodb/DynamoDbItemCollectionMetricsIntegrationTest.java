package io.floci.aws.services.dynamodb;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static io.floci.aws.testing.DynamoDbRequests.ddb;
import static org.hamcrest.Matchers.anEmptyMap;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;

@QuarkusTest
class DynamoDbItemCollectionMetricsIntegrationTest {

    private static final List<String> CREATED = new ArrayList<>();
    private static String lsi;
    private static String lsiArn;
    private static String plain;
    private static String numbers;

    @BeforeAll
    static void configureContentTypes() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void createTables() {
        if (lsi != null) {
            return;
        }
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        lsi = "icm-lsi-" + suffix;
        plain = "icm-plain-" + suffix;
        numbers = "icm-num-" + suffix;
        lsiArn = create(lsi, "S", true);
        create(plain, "S", false);
        create(numbers, "N", true);
    }

    @AfterAll
    static void deleteTables() {
        for (String name : CREATED) {
            ddb("DeleteTable", "{\"TableName\":\"" + name + "\"}");
        }
    }

    private static String create(String name, String pkType, boolean withLsi) {
        CREATED.add(name);
        String lsiBlock = withLsi
                ? ",\"LocalSecondaryIndexes\":[{\"IndexName\":\"lsi1\",\"KeySchema\":["
                        + "{\"AttributeName\":\"pk\",\"KeyType\":\"HASH\"},"
                        + "{\"AttributeName\":\"lsk\",\"KeyType\":\"RANGE\"}],"
                        + "\"Projection\":{\"ProjectionType\":\"KEYS_ONLY\"}}]"
                : "";
        String lskDefinition = withLsi ? ",{\"AttributeName\":\"lsk\",\"AttributeType\":\"S\"}" : "";
        return ddb("CreateTable", "{\"TableName\":\"" + name + "\",\"BillingMode\":\"PAY_PER_REQUEST\","
                + "\"AttributeDefinitions\":[{\"AttributeName\":\"pk\",\"AttributeType\":\"" + pkType + "\"},"
                + "{\"AttributeName\":\"sk\",\"AttributeType\":\"S\"}" + lskDefinition + "],"
                + "\"KeySchema\":[{\"AttributeName\":\"pk\",\"KeyType\":\"HASH\"},"
                + "{\"AttributeName\":\"sk\",\"KeyType\":\"RANGE\"}]" + lsiBlock + "}")
                .statusCode(200)
                .extract().path("TableDescription.TableArn");
    }

    private static String s(String value) {
        return "{\"S\":\"" + value + "\"}";
    }

    private static String n(String value) {
        return "{\"N\":\"" + value + "\"}";
    }

    private static String put(String pk, String sk) {
        return "{\"PutRequest\":{\"Item\":{\"pk\":" + pk + ",\"sk\":" + s(sk) + "}}}";
    }

    private static String delete(String pk, String sk) {
        return "{\"DeleteRequest\":{\"Key\":{\"pk\":" + pk + ",\"sk\":" + s(sk) + "}}}";
    }

    private static String batch(String returnMetrics, String... tableWrites) {
        String member = returnMetrics == null ? "" : ",\"ReturnItemCollectionMetrics\":\"" + returnMetrics + "\"";
        return "{\"RequestItems\":{" + String.join(",", tableWrites) + "}" + member + "}";
    }

    private static String writes(String table, String... requests) {
        return "\"" + table + "\":[" + String.join(",", requests) + "]";
    }

    private static String txPut(String table, String pk, String sk) {
        return "{\"Put\":{\"TableName\":\"" + table + "\",\"Item\":{\"pk\":" + pk + ",\"sk\":" + s(sk) + "}}}";
    }

    private static String txDelete(String table, String pk, String sk) {
        return "{\"Delete\":{\"TableName\":\"" + table + "\",\"Key\":{\"pk\":" + pk + ",\"sk\":" + s(sk) + "}}}";
    }

    private static String txUpdate(String table, String pk, String sk) {
        return "{\"Update\":{\"TableName\":\"" + table + "\",\"Key\":{\"pk\":" + pk + ",\"sk\":" + s(sk) + "},"
                + "\"UpdateExpression\":\"SET v = :v\",\"ExpressionAttributeValues\":{\":v\":" + n("1") + "}}}";
    }

    private static String txCheck(String table, String pk, String sk) {
        return "{\"ConditionCheck\":{\"TableName\":\"" + table + "\",\"Key\":{\"pk\":" + pk + ",\"sk\":" + s(sk) + "},"
                + "\"ConditionExpression\":\"attribute_not_exists(pk)\"}}";
    }

    private static String transact(String returnMetrics, String token, String... actions) {
        String member = returnMetrics == null ? "" : ",\"ReturnItemCollectionMetrics\":\"" + returnMetrics + "\"";
        String tokenMember = token == null ? "" : ",\"ClientRequestToken\":\"" + token + "\"";
        return "{\"TransactItems\":[" + String.join(",", actions) + "]" + member + tokenMember + "}";
    }

    private static String keyOf(String pk, String sk) {
        return "{\"pk\":" + pk + ",\"sk\":" + s(sk) + "}";
    }

    private static String sized(String table, String members) {
        return "{\"TableName\":\"" + table + "\"," + members + ",\"ReturnItemCollectionMetrics\":\"SIZE\"}";
    }

    private static String setV() {
        return ",\"UpdateExpression\":\"SET v = :v\",\"ExpressionAttributeValues\":{\":v\":" + n("1") + "}";
    }

    private static String entries(String key, String pkType) {
        return "ItemCollectionMetrics['" + key + "'].ItemCollectionKey.pk." + pkType;
    }

    @Test
    void batchWriteReportsEachPartitionKeyOnce() {
        ddb("BatchWriteItem", batch("SIZE", writes(lsi, put(s("a"), "1"), put(s("a"), "2"), put(s("b"), "1"))))
                .statusCode(200)
                .body(entries(lsi, "S"), contains("a", "b"))
                .body("ItemCollectionMetrics['" + lsi + "'].SizeEstimateRangeGB", contains(
                        contains(0.0f, 1.0f), contains(0.0f, 1.0f)));
    }

    @Test
    void batchWriteCountsDeletesOfExistingAndMissingItems() {
        ddb("PutItem", "{\"TableName\":\"" + lsi + "\",\"Item\":{\"pk\":" + s("d1") + ",\"sk\":" + s("1") + "}}")
                .statusCode(200);
        ddb("BatchWriteItem", batch("SIZE", writes(lsi, delete(s("d1"), "1"), delete(s("d2"), "1"))))
                .statusCode(200)
                .body(entries(lsi, "S"), contains("d1", "d2"));
    }

    @Test
    void batchWriteOmitsMetricsWithoutSize() {
        ddb("BatchWriteItem", batch("NONE", writes(lsi, put(s("c"), "1"))))
                .statusCode(200)
                .body("ItemCollectionMetrics", nullValue());
        ddb("BatchWriteItem", batch(null, writes(lsi, put(s("c"), "2"))))
                .statusCode(200)
                .body("ItemCollectionMetrics", nullValue());
    }

    @Test
    void batchWriteLeavesOutTablesWithoutLocalIndexes() {
        ddb("BatchWriteItem", batch("SIZE", writes(lsi, put(s("e"), "1")), writes(plain, put(s("e"), "1"))))
                .statusCode(200)
                .body("ItemCollectionMetrics", hasKey(lsi))
                .body("ItemCollectionMetrics", not(hasKey(plain)));
        ddb("BatchWriteItem", batch("SIZE", writes(plain, put(s("e"), "2"))))
                .statusCode(200)
                .body("ItemCollectionMetrics", anEmptyMap());
    }

    @Test
    void batchWriteKeysTheObjectByTheTableArnWhenSent() {
        ddb("BatchWriteItem", batch("SIZE", writes(lsiArn, put(s("f"), "1"))))
                .statusCode(200)
                .body(entries(lsiArn, "S"), contains("f"));
    }

    @Test
    void batchWriteSpellsNumberKeysInPlainForm() {
        String numberWrites = writes(numbers, put(n("1.0"), "1"), put(n("1"), "2"), put(n("0012.50"), "1"),
                put(n("-0.0"), "1"), put(n("4E2"), "1"));
        ddb("BatchWriteItem", batch("SIZE", numberWrites))
                .statusCode(200)
                .body(entries(numbers, "N"), contains("1.0", "12.50", "0.0", "400"));
    }

    @Test
    void transactWriteReportsPutUpdateAndDeleteButNotConditionCheck() {
        ddb("TransactWriteItems", transact("SIZE", null,
                txPut(lsi, s("t1"), "1"), txUpdate(lsi, s("t2"), "1"), txDelete(lsi, s("t3"), "1"),
                txCheck(lsi, s("t4"), "1")))
                .statusCode(200)
                .body(entries(lsi, "S"), contains("t1", "t2", "t3"));
    }

    @Test
    void transactWriteWithOnlyAConditionCheckOnTheIndexedTableGivesAnEmptyObject() {
        ddb("TransactWriteItems", transact("SIZE", null,
                txCheck(lsi, s("u1"), "1"), txPut(plain, s("u1"), "1")))
                .statusCode(200)
                .body("ItemCollectionMetrics", anEmptyMap());
    }

    @Test
    void transactWriteKeysTheObjectByTheArnWhenAnyActionNamesIt() {
        ddb("TransactWriteItems", transact("SIZE", null, txPut(lsi, s("v1"), "1"), txPut(lsiArn, s("v2"), "1")))
                .statusCode(200)
                .body("ItemCollectionMetrics", not(hasKey(lsi)))
                .body(entries(lsiArn, "S"), contains("v1", "v2"));
    }

    @Test
    void transactWriteNormalizesNumberKeys() {
        ddb("TransactWriteItems", transact("SIZE", null,
                txPut(numbers, n("3.000"), "1"), txPut(numbers, n("2.0"), "1"), txPut(numbers, n("2"), "2"),
                txDelete(numbers, n("4E2"), "1")))
                .statusCode(200)
                .body(entries(numbers, "N"), contains("3", "2", "400"));
    }

    @Test
    void transactWriteReplayReportsTheSameMetrics() {
        String body = transact("SIZE", UUID.randomUUID().toString(), txPut(lsi, s("w1"), "1"));
        ddb("TransactWriteItems", body).statusCode(200).body(entries(lsi, "S"), contains("w1"));
        ddb("TransactWriteItems", body).statusCode(200).body(entries(lsi, "S"), contains("w1"));
    }

    @Test
    void transactWriteOmitsMetricsWithoutSize() {
        ddb("TransactWriteItems", transact("NONE", null, txPut(lsi, s("x1"), "1")))
                .statusCode(200)
                .body("ItemCollectionMetrics", nullValue());
        ddb("TransactWriteItems", transact(null, null, txPut(lsi, s("x2"), "1")))
                .statusCode(200)
                .body("ItemCollectionMetrics", nullValue());
    }

    @Test
    void singleItemWritesLeaveOutMetricsOnTablesWithoutLocalIndexes() {
        ddb("PutItem", sized(plain, "\"Item\":" + keyOf(s("y1"), "1")))
                .statusCode(200)
                .body("ItemCollectionMetrics", nullValue());
        ddb("UpdateItem", sized(plain, "\"Key\":" + keyOf(s("y1"), "1") + setV()))
                .statusCode(200)
                .body("ItemCollectionMetrics", nullValue());
        ddb("DeleteItem", sized(plain, "\"Key\":" + keyOf(s("y1"), "1")))
                .statusCode(200)
                .body("ItemCollectionMetrics", nullValue());
    }

    @Test
    void singleItemWritesNormalizeNumberKeys() {
        ddb("PutItem", sized(numbers, "\"Item\":" + keyOf(n("5.10"), "1")))
                .statusCode(200)
                .body("ItemCollectionMetrics.ItemCollectionKey.pk.N", equalTo("5.1"));
        ddb("UpdateItem", sized(numbers, "\"Key\":" + keyOf(n("4E2"), "1") + setV()))
                .statusCode(200)
                .body("ItemCollectionMetrics.ItemCollectionKey.pk.N", equalTo("400"));
        ddb("DeleteItem", sized(numbers, "\"Key\":" + keyOf(n("1.50"), "1")))
                .statusCode(200)
                .body("ItemCollectionMetrics.ItemCollectionKey.pk.N", equalTo("1.5"));
    }
}
