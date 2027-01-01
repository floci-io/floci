package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Wire-protocol regression for floci-io/floci#2383: when a Query or Scan stops because it
 * reached {@code Limit}, DynamoDB returns a {@code LastEvaluatedKey} even if the stop position
 * happens to be the last item of the partition or table, so the client discovers the end on the
 * follow-up request, which returns an empty page with no LastEvaluatedKey. A Query that stops
 * where its key condition ends leaves the cursor out.
 *
 * <p>Covers the exact-Limit boundary for ascending Query, descending Query
 * ({@code ScanIndexForward=false}), GSI Query (cursor must carry index + table keys), and Scan,
 * each followed by the cursor round-trip proving the follow-up page is empty and final.
 * Verified against {@code amazon/dynamodb-local} and LocalStack, which both behave this way.
 */
@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class DynamoDbLimitBoundaryPaginationIntegrationTest {

    private static final String DYNAMODB_CONTENT_TYPE = "application/x-amz-json-1.0";
    private static final String TABLE = "LimitBoundaryPagination";
    private static final String INDEX = "categoryIndex";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    @Order(1)
    void createTableAndItems() throws Exception {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "KeySchema": [
                        {"AttributeName": "pk", "KeyType": "HASH"},
                        {"AttributeName": "sk", "KeyType": "RANGE"}
                    ],
                    "AttributeDefinitions": [
                        {"AttributeName": "pk", "AttributeType": "N"},
                        {"AttributeName": "sk", "AttributeType": "N"},
                        {"AttributeName": "category", "AttributeType": "S"}
                    ],
                    "GlobalSecondaryIndexes": [
                        {
                            "IndexName": "%s",
                            "KeySchema": [
                                {"AttributeName": "category", "KeyType": "HASH"},
                                {"AttributeName": "sk", "KeyType": "RANGE"}
                            ],
                            "Projection": {"ProjectionType": "ALL"}
                        }
                    ],
                    "BillingMode": "PAY_PER_REQUEST"
                }
                """.formatted(TABLE, INDEX))
        .when().post("/")
        .then().statusCode(200);

        for (int i = 1; i <= 3; i++) {
            given()
                .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
                .contentType(DYNAMODB_CONTENT_TYPE)
                .body("""
                    {
                        "TableName": "%s",
                        "Item": {
                            "pk": {"N": "1"},
                            "sk": {"N": "%d"},
                            "category": {"S": "a"}
                        }
                    }
                    """.formatted(TABLE, i))
            .when().post("/")
            .then().statusCode(200);
        }
    }

    @Test
    @Order(2)
    void queryLimitAtEndReturnsLastEvaluatedKeyAndFollowUpPageIsEmpty() throws Exception {
        // 3 items, Limit=3: the read stops at the Limit boundary, so a cursor must be surfaced.
        JsonNode first = query("""
            {
                "TableName": "%s",
                "KeyConditionExpression": "pk = :p",
                "ExpressionAttributeValues": {":p": {"N": "1"}},
                "Limit": 3
            }
            """.formatted(TABLE));
        assertEquals(3, first.path("Count").asInt());
        JsonNode lek = first.path("LastEvaluatedKey");
        assertTrue(lek.isObject(), "LastEvaluatedKey must be present when Limit stops the read: " + first);
        assertEquals("3", lek.path("sk").path("N").asString(), "cursor must point at the last returned item");

        // The follow-up request is how the client learns it reached the end: empty page, no cursor.
        JsonNode second = query("""
            {
                "TableName": "%s",
                "KeyConditionExpression": "pk = :p",
                "ExpressionAttributeValues": {":p": {"N": "1"}},
                "Limit": 3,
                "ExclusiveStartKey": %s
            }
            """.formatted(TABLE, lek.toString()));
        assertEquals(0, second.path("Count").asInt());
        assertTrue(second.path("LastEvaluatedKey").isMissingNode() || second.path("LastEvaluatedKey").isNull(),
                "follow-up page past the end must not carry a cursor: " + second);
    }

    @Test
    @Order(3)
    void queryLimitBelowEndStillReturnsLastEvaluatedKey() throws Exception {
        // Guard against regressing the mid-result-set case: Limit=2 of 3 must keep its cursor.
        JsonNode first = query("""
            {
                "TableName": "%s",
                "KeyConditionExpression": "pk = :p",
                "ExpressionAttributeValues": {":p": {"N": "1"}},
                "Limit": 2
            }
            """.formatted(TABLE));
        assertEquals(2, first.path("Count").asInt());
        assertEquals("2", first.path("LastEvaluatedKey").path("sk").path("N").asString());

        // And the no-Limit read of the full set must stay cursor-free.
        JsonNode all = query("""
            {
                "TableName": "%s",
                "KeyConditionExpression": "pk = :p",
                "ExpressionAttributeValues": {":p": {"N": "1"}}
            }
            """.formatted(TABLE));
        assertEquals(3, all.path("Count").asInt());
        assertTrue(all.path("LastEvaluatedKey").isMissingNode() || all.path("LastEvaluatedKey").isNull(),
                "a read that exhausts the result set without hitting Limit must not carry a cursor: " + all);
    }

    @Test
    @Order(4)
    void descendingQueryLimitAtEndReturnsLastEvaluatedKey() throws Exception {
        JsonNode first = query("""
            {
                "TableName": "%s",
                "KeyConditionExpression": "pk = :p",
                "ExpressionAttributeValues": {":p": {"N": "1"}},
                "Limit": 3,
                "ScanIndexForward": false
            }
            """.formatted(TABLE));
        assertEquals(3, first.path("Count").asInt());
        JsonNode lek = first.path("LastEvaluatedKey");
        assertTrue(lek.isObject(), "descending Query must also surface a cursor at the Limit boundary: " + first);
        assertEquals("1", lek.path("sk").path("N").asString(),
                "descending cursor must point at the last returned (lowest) item");

        JsonNode second = query("""
            {
                "TableName": "%s",
                "KeyConditionExpression": "pk = :p",
                "ExpressionAttributeValues": {":p": {"N": "1"}},
                "Limit": 3,
                "ScanIndexForward": false,
                "ExclusiveStartKey": %s
            }
            """.formatted(TABLE, lek.toString()));
        assertEquals(0, second.path("Count").asInt());
        assertTrue(second.path("LastEvaluatedKey").isMissingNode() || second.path("LastEvaluatedKey").isNull());
    }

    @Test
    @Order(5)
    void gsiQueryLimitAtEndReturnsLastEvaluatedKeyWithIndexAndTableKeys() throws Exception {
        JsonNode first = query("""
            {
                "TableName": "%s",
                "IndexName": "%s",
                "KeyConditionExpression": "category = :c",
                "ExpressionAttributeValues": {":c": {"S": "a"}},
                "Limit": 3
            }
            """.formatted(TABLE, INDEX));
        assertEquals(3, first.path("Count").asInt());
        JsonNode lek = first.path("LastEvaluatedKey");
        assertTrue(lek.isObject(), "GSI Query must surface a cursor at the Limit boundary: " + first);
        // The index cursor must carry both the index key and the table key.
        assertNotNull(lek.get("category"), "LastEvaluatedKey missing index partition key: " + lek);
        assertNotNull(lek.get("pk"), "LastEvaluatedKey missing table partition key: " + lek);
        assertNotNull(lek.get("sk"), "LastEvaluatedKey missing sort key: " + lek);

        JsonNode second = query("""
            {
                "TableName": "%s",
                "IndexName": "%s",
                "KeyConditionExpression": "category = :c",
                "ExpressionAttributeValues": {":c": {"S": "a"}},
                "Limit": 3,
                "ExclusiveStartKey": %s
            }
            """.formatted(TABLE, INDEX, lek.toString()));
        assertEquals(0, second.path("Count").asInt());
        assertTrue(second.path("LastEvaluatedKey").isMissingNode() || second.path("LastEvaluatedKey").isNull());
    }

    @Test
    @Order(6)
    void scanLimitAtEndReturnsLastEvaluatedKeyAndFollowUpPageIsEmpty() throws Exception {
        JsonNode first = scan("""
            {
                "TableName": "%s",
                "Limit": 3
            }
            """.formatted(TABLE));
        assertEquals(3, first.path("Count").asInt());
        JsonNode lek = first.path("LastEvaluatedKey");
        assertTrue(lek.isObject(), "Scan must surface a cursor at the Limit boundary: " + first);

        JsonNode second = scan("""
            {
                "TableName": "%s",
                "Limit": 3,
                "ExclusiveStartKey": %s
            }
            """.formatted(TABLE, lek.toString()));
        assertEquals(0, second.path("Count").asInt());
        assertTrue(second.path("LastEvaluatedKey").isMissingNode() || second.path("LastEvaluatedKey").isNull(),
                "follow-up Scan page past the end must not carry a cursor: " + second);
    }

    // DynamoDB returns the item that takes the page to 1 MB, counts and charges it, and ends the page
    // after it. Limit on that same item changes nothing. Neither amazon/dynamodb-local nor LocalStack
    // implements the page cap, so these expectations come from measurements on AWS.

    private static final String BIG_TABLE = "LimitBoundarySizeCap";
    private static final String BIG_PAYLOAD = "x".repeat(360_000);

    @Test
    @Order(7)
    void createBigTableAndItems() throws Exception {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "KeySchema": [
                        {"AttributeName": "pk", "KeyType": "HASH"},
                        {"AttributeName": "sk", "KeyType": "RANGE"}
                    ],
                    "AttributeDefinitions": [
                        {"AttributeName": "pk", "AttributeType": "N"},
                        {"AttributeName": "sk", "AttributeType": "N"}
                    ],
                    "BillingMode": "PAY_PER_REQUEST"
                }
                """.formatted(BIG_TABLE))
        .when().post("/")
        .then().statusCode(200);
        for (int i = 1; i <= 4; i++) {
            given()
                .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
                .contentType(DYNAMODB_CONTENT_TYPE)
                .body("""
                    {
                        "TableName": "%s",
                        "Item": {
                            "pk": {"N": "1"},
                            "sk": {"N": "%d"},
                            "data": {"S": "%s"}
                        }
                    }
                    """.formatted(BIG_TABLE, i, BIG_PAYLOAD))
            .when().post("/")
            .then().statusCode(200);
        }
    }

    @ParameterizedTest
    @Order(8)
    @ValueSource(ints = {3, 4})
    void queryPageIncludesTheItemThatTakesItToOneMegabyte(int limit) throws Exception {
        JsonNode first = query("""
            {
                "TableName": "%s",
                "KeyConditionExpression": "pk = :p",
                "ExpressionAttributeValues": {":p": {"N": "1"}},
                "Limit": %d
            }
            """.formatted(BIG_TABLE, limit));
        assertEquals(List.of("1", "2", "3"), sortKeys(first), summary(first));
        assertEquals(3, first.path("ScannedCount").asInt());
        assertEquals("3", first.path("LastEvaluatedKey").path("sk").path("N").asString());

        JsonNode second = query("""
            {
                "TableName": "%s",
                "KeyConditionExpression": "pk = :p",
                "ExpressionAttributeValues": {":p": {"N": "1"}},
                "Limit": %d,
                "ExclusiveStartKey": %s
            }
            """.formatted(BIG_TABLE, limit, first.path("LastEvaluatedKey").toString()));
        assertEquals(List.of("4"), sortKeys(second));
        assertTrue(second.path("LastEvaluatedKey").isMissingNode() || second.path("LastEvaluatedKey").isNull());
    }

    @ParameterizedTest
    @Order(9)
    @ValueSource(ints = {3, 4})
    void scanPageIncludesTheItemThatTakesItToOneMegabyte(int limit) throws Exception {
        JsonNode first = scan("""
            {
                "TableName": "%s",
                "Limit": %d
            }
            """.formatted(BIG_TABLE, limit));
        assertEquals(List.of("1", "2", "3"), sortKeys(first), summary(first));
        assertEquals(3, first.path("ScannedCount").asInt());
        assertEquals("3", first.path("LastEvaluatedKey").path("sk").path("N").asString());

        JsonNode second = scan("""
            {
                "TableName": "%s",
                "Limit": %d,
                "ExclusiveStartKey": %s
            }
            """.formatted(BIG_TABLE, limit, first.path("LastEvaluatedKey").toString()));
        assertEquals(List.of("4"), sortKeys(second));
        assertTrue(second.path("LastEvaluatedKey").isMissingNode() || second.path("LastEvaluatedKey").isNull());
    }

    @Test
    @Order(10)
    void scanWithFilterCountsScannedBytesAndEndsThePageAfterTheCrossingItem() throws Exception {
        // A page can return no match and still carry a cursor on an item it did not return.
        String table = "LimitBoundaryFilterSizeCap";
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "KeySchema": [
                        {"AttributeName": "pk", "KeyType": "HASH"},
                        {"AttributeName": "sk", "KeyType": "RANGE"}
                    ],
                    "AttributeDefinitions": [
                        {"AttributeName": "pk", "AttributeType": "N"},
                        {"AttributeName": "sk", "AttributeType": "N"}
                    ],
                    "BillingMode": "PAY_PER_REQUEST"
                }
                """.formatted(table))
        .when().post("/")
        .then().statusCode(200);
        // Five ~300 KB items; only sk=5 matches the filter.
        String payload = "y".repeat(300_000);
        for (int i = 1; i <= 5; i++) {
            given()
                .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
                .contentType(DYNAMODB_CONTENT_TYPE)
                .body("""
                    {
                        "TableName": "%s",
                        "Item": {
                            "pk": {"N": "1"},
                            "sk": {"N": "%d"},
                            "wanted": {"N": "%d"},
                            "data": {"S": "%s"}
                        }
                    }
                    """.formatted(table, i, i == 5 ? 1 : 0, payload))
            .when().post("/")
            .then().statusCode(200);
        }

        // Item 4 takes the read to 1.2 MB, so the page ends after it with no match.
        JsonNode first = scan("""
            {
                "TableName": "%s",
                "FilterExpression": "wanted = :w",
                "ExpressionAttributeValues": {":w": {"N": "1"}}
            }
            """.formatted(table));
        assertEquals(0, first.path("Count").asInt(), summary(first));
        assertEquals(4, first.path("ScannedCount").asInt(), "the cap counts scanned (pre-filter) bytes");
        assertEquals("4", first.path("LastEvaluatedKey").path("sk").path("N").asString(),
                "cursor must anchor to the read position, not the last matched item");

        JsonNode second = scan("""
            {
                "TableName": "%s",
                "FilterExpression": "wanted = :w",
                "ExpressionAttributeValues": {":w": {"N": "1"}},
                "ExclusiveStartKey": %s
            }
            """.formatted(table, first.path("LastEvaluatedKey").toString()));
        assertEquals(1, second.path("Count").asInt(), summary(second));
        assertEquals(1, second.path("ScannedCount").asInt());
        assertTrue(second.path("LastEvaluatedKey").isMissingNode() || second.path("LastEvaluatedKey").isNull());
    }

    // --- Sparse index scans (floci-io/floci#2389 review): items missing any index key
    // attribute do not exist in the index, so an index Scan never reads them, never
    // counts them, and never anchors a cursor to them. Expectations verified against
    // amazon/dynamodb-local (Count/ScannedCount exclude sparse items; the exact-Limit
    // cursor carries the full index + table key set).

    private static final String SPARSE_TABLE = "LimitBoundarySparseIndex";
    private static final String SPARSE_INDEX = "cat-idx";

    @Test
    @Order(11)
    void indexScanExcludesSparseItemsFromResultsAndScannedCount() throws Exception {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "KeySchema": [
                        {"AttributeName": "pk", "KeyType": "HASH"}
                    ],
                    "AttributeDefinitions": [
                        {"AttributeName": "pk", "AttributeType": "N"},
                        {"AttributeName": "category", "AttributeType": "S"},
                        {"AttributeName": "gsisort", "AttributeType": "N"}
                    ],
                    "GlobalSecondaryIndexes": [
                        {
                            "IndexName": "%s",
                            "KeySchema": [
                                {"AttributeName": "category", "KeyType": "HASH"},
                                {"AttributeName": "gsisort", "KeyType": "RANGE"}
                            ],
                            "Projection": {"ProjectionType": "ALL"}
                        }
                    ],
                    "BillingMode": "PAY_PER_REQUEST"
                }
                """.formatted(SPARSE_TABLE, SPARSE_INDEX))
        .when().post("/")
        .then().statusCode(200);
        // pk=1: full index keys. pk=2: index HASH only (missing the index RANGE —
        // the case a partition-key-only sparse check would miss). pk=3: no index
        // keys at all. pk=4: full index keys. pk=5: index RANGE only (floci-io/floci#2275).
        String[] items = {
            "{\"pk\": {\"N\": \"1\"}, \"category\": {\"S\": \"a\"}, \"gsisort\": {\"N\": \"10\"}}",
            "{\"pk\": {\"N\": \"2\"}, \"category\": {\"S\": \"a\"}}",
            "{\"pk\": {\"N\": \"3\"}}",
            "{\"pk\": {\"N\": \"4\"}, \"category\": {\"S\": \"a\"}, \"gsisort\": {\"N\": \"20\"}}",
            "{\"pk\": {\"N\": \"5\"}, \"gsisort\": {\"N\": \"30\"}}"
        };
        for (String item : items) {
            given()
                .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
                .contentType(DYNAMODB_CONTENT_TYPE)
                .body("{\"TableName\": \"%s\", \"Item\": %s}".formatted(SPARSE_TABLE, item))
            .when().post("/")
            .then().statusCode(200);
        }

        JsonNode full = scan("""
            {
                "TableName": "%s",
                "IndexName": "%s"
            }
            """.formatted(SPARSE_TABLE, SPARSE_INDEX));
        assertEquals(2, full.path("Count").asInt(), "sparse items must not appear in an index Scan: " + summary(full));
        assertEquals(2, full.path("ScannedCount").asInt(), "sparse items are never read, so they must not be counted");
        assertTrue(full.path("LastEvaluatedKey").isMissingNode() || full.path("LastEvaluatedKey").isNull());
    }

    @Test
    @Order(12)
    void indexScanLimitAtEndReturnsCursorWithFullIndexAndTableKeys() throws Exception {
        // Limit=2 stops exactly at the last index entry (pk=4); the sparse items in
        // between must neither absorb the Limit nor corrupt the cursor.
        JsonNode first = scan("""
            {
                "TableName": "%s",
                "IndexName": "%s",
                "Limit": 2
            }
            """.formatted(SPARSE_TABLE, SPARSE_INDEX));
        assertEquals(2, first.path("Count").asInt(), summary(first));
        JsonNode lek = first.path("LastEvaluatedKey");
        assertTrue(lek.isObject(), "index Scan must surface a cursor at the Limit boundary: " + summary(first));
        assertNotNull(lek.get("category"), "cursor missing index partition key: " + lek);
        assertNotNull(lek.get("gsisort"), "cursor missing index sort key: " + lek);
        assertNotNull(lek.get("pk"), "cursor missing table key: " + lek);

        JsonNode second = scan("""
            {
                "TableName": "%s",
                "IndexName": "%s",
                "Limit": 2,
                "ExclusiveStartKey": %s
            }
            """.formatted(SPARSE_TABLE, SPARSE_INDEX, lek.toString()));
        assertEquals(0, second.path("Count").asInt());
        assertTrue(second.path("LastEvaluatedKey").isMissingNode() || second.path("LastEvaluatedKey").isNull());
    }

    @Test
    @Order(13)
    void scanLimitAboveRemainingItemsReturnsNoCursor() throws Exception {
        // Scan-side counterpart of the Order(3) Query guard: a Limit larger than the
        // result set must not fabricate a cursor.
        JsonNode result = scan("""
            {
                "TableName": "%s",
                "Limit": 5
            }
            """.formatted(TABLE));
        assertEquals(3, result.path("Count").asInt());
        assertTrue(result.path("LastEvaluatedKey").isMissingNode() || result.path("LastEvaluatedKey").isNull(),
                "a Scan that exhausts the table below Limit must not carry a cursor: " + summary(result));
    }

    @ParameterizedTest(name = "{0} from {1} to {2}, forward {3}, Limit {4}")
    @Order(14)
    @CsvSource(delimiter = '|', textBlock = """
        pk = :p AND sk = :a               | 1 |   | true  | 1 | 1     | false
        pk = :p AND sk BETWEEN :a AND :b  | 1 | 2 | true  | 2 | 1;2   | false
        pk = :p AND sk <= :a              | 2 |   | true  | 2 | 1;2   | false
        pk = :p AND sk < :a               | 2 |   | true  | 1 | 1     | false
        pk = :p AND sk >= :a              | 2 |   | false | 2 | 3;2   | false
        pk = :p AND sk BETWEEN :a AND :b  | 2 | 3 | true  | 2 | 2;3   | false
        pk = :p AND sk BETWEEN :a AND :b  | 1 | 5 | true  | 3 | 1;2;3 | true
        pk = :p AND sk > :a               | 1 |   | true  | 1 | 2     | true
        """)
    void queryLimitAtTheEndOfTheKeyRangeLeavesOutTheCursor(String condition, String a, String b, boolean forward,
                                                           int limit, String keys, boolean cursor) throws Exception {
        String values = "\":p\": {\"N\": \"1\"}, \":a\": {\"N\": \"%s\"}".formatted(a)
                + (b == null ? "" : ", \":b\": {\"N\": \"%s\"}".formatted(b));
        JsonNode page = query("""
            {
                "TableName": "%s",
                "KeyConditionExpression": "%s",
                "ExpressionAttributeValues": {%s},
                "ScanIndexForward": %s,
                "Limit": %d
            }
            """.formatted(TABLE, condition, values, forward, limit));
        assertEquals(List.of(keys.split(";")), sortKeys(page));
        assertEquals(cursor, page.path("LastEvaluatedKey").isObject(), summary(page));
    }

    @Test
    @Order(15)
    void gsiQueryLimitBeforeAnExcludedItemLeavesOutTheCursor() throws Exception {
        JsonNode page = query("""
            {
                "TableName": "%s",
                "IndexName": "%s",
                "KeyConditionExpression": "category = :c AND sk = :a",
                "ExpressionAttributeValues": {":c": {"S": "a"}, ":a": {"N": "1"}},
                "Limit": 1
            }
            """.formatted(TABLE, INDEX));
        assertEquals(List.of("1"), sortKeys(page));
        assertTrue(page.path("LastEvaluatedKey").isMissingNode(), summary(page));
    }

    @Test
    @Order(16)
    void keyConditionsLimitOnTheInclusiveBoundLeavesOutTheCursor() throws Exception {
        JsonNode page = query("""
            {
                "TableName": "%s",
                "KeyConditions": {
                    "pk": {"ComparisonOperator": "EQ", "AttributeValueList": [{"N": "1"}]},
                    "sk": {"ComparisonOperator": "BETWEEN", "AttributeValueList": [{"N": "2"}, {"N": "3"}]}
                },
                "Limit": 2
            }
            """.formatted(TABLE));
        assertEquals(List.of("2", "3"), sortKeys(page));
        assertTrue(page.path("LastEvaluatedKey").isMissingNode(), summary(page));
    }

    @Test
    @Order(17)
    void queryEndingOnTheCrossingItemAtTheUpperBoundLeavesOutTheCursor() throws Exception {
        JsonNode page = bigQuery("sk <= :a", ", \":a\": {\"N\": \"3\"}", true, null);
        assertEquals(List.of("1", "2", "3"), sortKeys(page));
        assertTrue(page.path("LastEvaluatedKey").isMissingNode(), summary(page));
    }

    @Test
    @Order(18)
    void queryEndingOnTheCrossingItemEqualToTheInclusiveBoundLeavesOutTheCursor() throws Exception {
        JsonNode page = bigQuery("sk BETWEEN :a AND :b", ", \":a\": {\"N\": \"2\"}, \":b\": {\"N\": \"4\"}", true, null);
        assertEquals(List.of("2", "3", "4"), sortKeys(page));
        assertTrue(page.path("LastEvaluatedKey").isMissingNode(), summary(page));
    }

    @Test
    @Order(19)
    void queryEndingOnTheCrossingItemThatIsTheLastOfThePartitionReturnsTheCursor() throws Exception {
        JsonNode first = bigQuery("sk >= :a", ", \":a\": {\"N\": \"2\"}", true, null);
        assertEquals(List.of("2", "3", "4"), sortKeys(first));
        assertEquals("4", first.path("LastEvaluatedKey").path("sk").path("N").asString(), summary(first));

        JsonNode second = bigQuery("sk >= :a", ", \":a\": {\"N\": \"2\"}", true, first.path("LastEvaluatedKey"));
        assertEquals(List.of(), sortKeys(second));
        assertTrue(second.path("LastEvaluatedKey").isMissingNode(), summary(second));
    }

    @Test
    @Order(20)
    void descendingQueryEndsAfterTheCrossingItemAndResumesBelowIt() throws Exception {
        JsonNode first = bigQuery(null, "", false, null);
        assertEquals(List.of("4", "3", "2"), sortKeys(first));
        assertEquals("2", first.path("LastEvaluatedKey").path("sk").path("N").asString(), summary(first));

        JsonNode second = bigQuery(null, "", false, first.path("LastEvaluatedKey"));
        assertEquals(List.of("1"), sortKeys(second));
        assertTrue(second.path("LastEvaluatedKey").isMissingNode(), summary(second));
    }

    @Test
    @Order(21)
    void scanEndingOnTheCrossingItemThatIsTheLastOfTheTableReturnsTheCursor() throws Exception {
        String start = "{\"pk\": {\"N\": \"1\"}, \"sk\": {\"N\": \"1\"}}";
        JsonNode first = scan("""
            {
                "TableName": "%s",
                "ExclusiveStartKey": %s
            }
            """.formatted(BIG_TABLE, start));
        assertEquals(List.of("2", "3", "4"), sortKeys(first));
        assertEquals("4", first.path("LastEvaluatedKey").path("sk").path("N").asString(), summary(first));

        JsonNode second = scan("""
            {
                "TableName": "%s",
                "ExclusiveStartKey": %s
            }
            """.formatted(BIG_TABLE, first.path("LastEvaluatedKey").toString()));
        assertEquals(List.of(), sortKeys(second));
        assertTrue(second.path("LastEvaluatedKey").isMissingNode(), summary(second));
    }

    // An int wraps 4294967297 around to 1, and a double rounds the last of these up to 3.
    @ParameterizedTest
    @Order(22)
    @CsvSource({"2147483648, 3, ''", "4294967297, 3, ''", "1e400, 3, ''", "2.9, 2, 2", "2.99999999999999999999, 2, 2"})
    void aLimitIsHeldToItsRangeAndLosesItsFraction(String limit, int count, String cursor) throws Exception {
        JsonNode queried = query("""
            {
                "TableName": "%s",
                "KeyConditionExpression": "pk = :p",
                "ExpressionAttributeValues": {":p": {"N": "1"}},
                "Limit": %s
            }
            """.formatted(TABLE, limit));
        JsonNode scanned = scan("{\"TableName\": \"%s\", \"Limit\": %s}".formatted(TABLE, limit));

        for (JsonNode page : List.of(queried, scanned)) {
            assertEquals(count, page.path("Count").asInt(), summary(page));
            assertEquals(cursor, page.path("LastEvaluatedKey").path("sk").path("N").asString(""), summary(page));
        }
    }

    private JsonNode bigQuery(String sortCondition, String extraValues, boolean forward, JsonNode startKey)
            throws Exception {
        String values = "{\":p\": {\"N\": \"1\"}" + extraValues + "}";
        return query("""
            {
                "TableName": "%s",
                "KeyConditionExpression": "%s",
                "ExpressionAttributeValues": %s,
                "ScanIndexForward": %s%s
            }
            """.formatted(BIG_TABLE, sortCondition == null ? "pk = :p" : "pk = :p AND " + sortCondition, values, forward,
                startKey == null ? "" : ",\n    \"ExclusiveStartKey\": " + startKey));
    }

    private static List<String> sortKeys(JsonNode page) {
        List<String> keys = new ArrayList<>();
        page.path("Items").forEach(item -> keys.add(item.path("sk").path("N").asString()));
        return keys;
    }

    /** Response summary without the bulky Items array, for assertion messages. */
    private static String summary(JsonNode response) {
        return "{Count=" + response.path("Count") + ", ScannedCount=" + response.path("ScannedCount")
                + ", LastEvaluatedKey=" + response.path("LastEvaluatedKey") + "}";
    }

    private JsonNode query(String body) throws Exception {
        return call("DynamoDB_20120810.Query", body);
    }

    private JsonNode scan(String body) throws Exception {
        return call("DynamoDB_20120810.Scan", body);
    }

    private JsonNode call(String target, String body) throws Exception {
        String response = given()
            .header("X-Amz-Target", target)
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body(body)
        .when().post("/")
        .then().statusCode(200)
        .extract().body().asString();
        return MAPPER.readTree(response);
    }
}
