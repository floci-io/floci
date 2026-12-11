package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression tests for DynamoDB ProjectionExpression with nested map paths.
 * <p>
 * Covers <a href="https://github.com/floci-io/floci/issues/852">#852</a>:
 * multiple nested paths sharing the same parent map must all be returned,
 * not just the last one.
 */
@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class DynamoDbProjectionIntegrationTest {

    private static final String CT = "application/x-amz-json-1.0";
    private static final String TABLE = "ProjectionBugTable";
    private static int testPort;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    @Order(1)
    void createTable() {
        testPort = RestAssured.port;
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(CT)
            .body("""
                {
                    "TableName": "%s",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                    "BillingMode": "PAY_PER_REQUEST"
                }
                """.formatted(TABLE))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("TableDescription.TableName", equalTo(TABLE));
    }

    @Test
    @Order(2)
    void putItemWithNestedMap() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
            .contentType(CT)
            .body("""
                {
                    "TableName": "%s",
                    "Item": {
                        "pk": {"S": "item1"},
                        "data": {"M": {
                            "title": {"S": "Hello"},
                            "answer": {"S": "World"},
                            "sources": {"L": [{"M": {"id": {"S": "1"}}}]}
                        }}
                    }
                }
                """.formatted(TABLE))
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    /**
     * Regression test for #852 — Query with multiple nested paths on the same map.
     * Before the fix, only "sources" (the last path) was returned;
     * "title" and "answer" were silently dropped.
     */
    @Test
    @Order(3)
    void queryWithMultipleNestedPathsReturnAllProjected() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.Query")
            .contentType(CT)
            .body("""
                {
                    "TableName": "%s",
                    "KeyConditionExpression": "pk = :pk",
                    "ExpressionAttributeValues": {":pk": {"S": "item1"}},
                    "ExpressionAttributeNames": {"#d": "data"},
                    "ProjectionExpression": "pk, #d.title, #d.answer, #d.sources"
                }
                """.formatted(TABLE))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Count", equalTo(1))
            .body("Items[0].pk.S", equalTo("item1"))
            .body("Items[0].data.M.title.S", equalTo("Hello"))
            .body("Items[0].data.M.answer.S", equalTo("World"))
            .body("Items[0].data.M.sources.L[0].M.id.S", equalTo("1"));
    }

    /**
     * Same regression test via Scan to verify both code paths.
     */
    @Test
    @Order(4)
    void scanWithMultipleNestedPathsReturnAllProjected() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.Scan")
            .contentType(CT)
            .body("""
                {
                    "TableName": "%s",
                    "ExpressionAttributeNames": {"#d": "data"},
                    "ProjectionExpression": "pk, #d.title, #d.answer, #d.sources"
                }
                """.formatted(TABLE))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Count", equalTo(1))
            .body("Items[0].pk.S", equalTo("item1"))
            .body("Items[0].data.M.title.S", equalTo("Hello"))
            .body("Items[0].data.M.answer.S", equalTo("World"))
            .body("Items[0].data.M.sources.L[0].M.id.S", equalTo("1"));
    }

    /**
     * Verify that projecting a single nested path (no merge needed) still works.
     */
    @Test
    @Order(5)
    void queryWithSingleNestedPathStillWorks() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.Query")
            .contentType(CT)
            .body("""
                {
                    "TableName": "%s",
                    "KeyConditionExpression": "pk = :pk",
                    "ExpressionAttributeValues": {":pk": {"S": "item1"}},
                    "ExpressionAttributeNames": {"#d": "data"},
                    "ProjectionExpression": "pk, #d.title"
                }
                """.formatted(TABLE))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Count", equalTo(1))
            .body("Items[0].pk.S", equalTo("item1"))
            .body("Items[0].data.M.title.S", equalTo("Hello"))
            .body("Items[0].data.M.answer", nullValue())
            .body("Items[0].data.M.sources", nullValue());
    }

    @Test
    @Order(6)
    void putItemWithBracketedMapKey() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
            .contentType(CT)
            .body("""
                {
                    "TableName": "%s",
                    "Item": {
                        "pk": {"S": "item2"},
                        "data": {"M": {
                            "settings": {"M": {
                                "[alpha]": {"L": [{"S": "one"}]},
                                "[beta]": {"L": [{"S": "three"}]}
                            }}
                        }}
                    }
                }
                """.formatted(TABLE))
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    /**
     * An alias that resolves to a bracketed map key such as "[alpha]" is a literal
     * attribute name, not a list index. Before the fix this failed with a 500 because
     * the bracket was parsed as an index.
     */
    @Test
    @Order(7)
    void getItemWithAliasResolvingToBracketedKeyProjectsThatKey() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.GetItem")
            .contentType(CT)
            .body("""
                {
                    "TableName": "%s",
                    "Key": {"pk": {"S": "item2"}},
                    "ExpressionAttributeNames": {"#data": "data", "#key": "[alpha]"},
                    "ProjectionExpression": "#data.settings.#key"
                }
                """.formatted(TABLE))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Item.data.M.settings.M.'[alpha]'.L[0].S", equalTo("one"))
            .body("Item.data.M.settings.M.'[beta]'", nullValue());
    }

    @Test
    @Order(8)
    void queryWithAliasResolvingToBracketedKeyProjectsThatKey() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.Query")
            .contentType(CT)
            .body("""
                {
                    "TableName": "%s",
                    "KeyConditionExpression": "pk = :pk",
                    "ExpressionAttributeValues": {":pk": {"S": "item2"}},
                    "ExpressionAttributeNames": {"#data": "data", "#key": "[alpha]"},
                    "ProjectionExpression": "#data.settings.#key"
                }
                """.formatted(TABLE))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Count", equalTo(1))
            .body("Items[0].data.M.settings.M.'[alpha]'.L[0].S", equalTo("one"))
            .body("Items[0].data.M.settings.M.'[beta]'", nullValue());
    }

    @Test
    @Order(9)
    void getItemRejectsOverlappingPathsBeforeReadingTheItem() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.GetItem")
            .contentType(CT)
            .body("""
                {
                    "TableName": "%s",
                    "Key": {"pk": {"S": "no-such-item"}},
                    "ProjectionExpression": "a, a.b"
                }
                """.formatted(TABLE))
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("Invalid ProjectionExpression: Two document paths overlap with each other; "
                    + "must remove or rewrite one of these paths; path one: [a], path two: [a, b]"));
    }

    @Test
    @Order(11)
    void otherReadsRejectOverlappingPathsWhenNothingMatches() {
        String missingKey = "{\"pk\": {\"S\": \"no-such-item\"}}";
        Map<String, String> requests = Map.of(
                "Query", """
                    {"TableName": "%s", "KeyConditionExpression": "pk = :p",
                     "ExpressionAttributeValues": {":p": {"S": "no-such-item"}}, "ProjectionExpression": "a, a.b"}
                    """.formatted(TABLE),
                "Scan", """
                    {"TableName": "%s", "FilterExpression": "pk = :p",
                     "ExpressionAttributeValues": {":p": {"S": "no-such-item"}}, "ProjectionExpression": "a, a.b"}
                    """.formatted(TABLE),
                "BatchGetItem", """
                    {"RequestItems": {"%s": {"Keys": [%s], "ProjectionExpression": "a, a.b"}}}
                    """.formatted(TABLE, missingKey),
                "TransactGetItems", """
                    {"TransactItems": [
                        {"Get": {"TableName": "%1$s", "Key": {"pk": {"S": "other"}}}},
                        {"Get": {"TableName": "%1$s", "Key": %2$s, "ProjectionExpression": "a, a.b"}}]}
                    """.formatted(TABLE, missingKey));
        requests.forEach((action, body) -> given()
            .header("X-Amz-Target", "DynamoDB_20120810." + action)
            .contentType(CT)
            .body(body)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("Invalid ProjectionExpression: Two document paths overlap with each other; "
                    + "must remove or rewrite one of these paths; path one: [a], path two: [a, b]")));
    }

    @AfterAll
    static void cleanup() {
        given()
                .port(testPort)
                .header("X-Amz-Target", "DynamoDB_20120810.DeleteTable")
                .contentType(CT)
                .body("""
                    {"TableName": "%s"}
                    """.formatted(TABLE))
            .when()
                .post("/")
            .then()
                .statusCode(200);
    }

    /**
     * Unit test for the child.isObject() branch — plain (non-DynamoDB-typed) ObjectNode.
     * Verifies that multiple sibling paths sharing the same plain object parent
     * are merged rather than overwritten.
     */
    @Test
    @Order(10)
    void projectPlainObjectBranchMergesMultipleSiblingPaths() throws Exception {
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        // Simulate an item where a nested value is a plain ObjectNode (not DynamoDB-typed).
        // In normal DynamoDB this would use {"M":{...}}, but the isObject() branch
        // handles non-typed internal objects as a defensive fallback.
        ObjectNode item = (ObjectNode) mapper.readTree("""
            {
              "plain": {
                "alpha": "A",
                "beta":  "B",
                "gamma": "C"
              }
            }
            """);

        ObjectNode result = ProjectionEvaluator.project(item, "plain.alpha, plain.beta", null);

        // Both sibling fields must be present — overwrite bug would leave only "beta".
        assertNotNull(result.at("/plain/alpha"), "plain.alpha must be projected");
        assertNotNull(result.at("/plain/beta"),  "plain.beta must be projected");
        assertFalse(result.at("/plain/gamma").isString(), "plain.gamma must not be projected");
        assertEquals("A", result.at("/plain/alpha").asString());
        assertEquals("B", result.at("/plain/beta").asString());
    }
}
