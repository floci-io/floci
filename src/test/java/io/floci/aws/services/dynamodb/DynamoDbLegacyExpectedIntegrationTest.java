package io.floci.aws.services.dynamodb;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.StartGate;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.IntFunction;

import static io.floci.aws.testing.DynamoDbRequests.ddb;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Writes carrying a legacy {@code Expected} condition, sent over HTTP so the condition goes through
 * the request handler. Concurrent writers of one version: exactly one may win, as on DynamoDB.
 */
@QuarkusTest
class DynamoDbLegacyExpectedIntegrationTest {

    private static final int REPEATS = 3;
    private static final int WRITERS = 16;
    private static final int ROUNDS = 5;
    private static final String VALUE_MISSING = "1 validation error detected: One or more parameter values were "
            + "invalid: Value must be provided when Exists is null for Attribute: version";

    private String table;

    @BeforeAll
    static void configureJson() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void createTable() {
        table = "legacy-expected-" + UUID.randomUUID();
        ddb("CreateTable", """
                {"TableName":"%s","KeySchema":[{"AttributeName":"pk","KeyType":"HASH"}],
                 "AttributeDefinitions":[{"AttributeName":"pk","AttributeType":"S"}],
                 "BillingMode":"PAY_PER_REQUEST"}
                """.formatted(table)).statusCode(200);
    }

    @AfterEach
    void deleteTable() {
        ddb("DeleteTable", "{\"TableName\":\"" + table + "\"}").statusCode(200);
    }

    @RepeatedTest(REPEATS)
    void updateItem_concurrentWritersOfOneVersion_acceptsExactlyOne() throws InterruptedException {
        assertOneWriterWinsEachRound("update", (pk, writer) -> ddb("UpdateItem", """
                {"TableName":"%s","Key":{"pk":{"S":"%s"}},
                 "AttributeUpdates":{"version":{"Action":"PUT","Value":{"N":"1"}},
                                     "writer":{"Action":"PUT","Value":{"S":"%d"}}},
                 "Expected":{"version":{"Value":{"N":"0"}}}}
                """.formatted(table, pk, writer)));
    }

    @RepeatedTest(REPEATS)
    void putItem_concurrentWritersOfOneVersion_acceptsExactlyOne() throws InterruptedException {
        assertOneWriterWinsEachRound("put", (pk, writer) -> ddb("PutItem", """
                {"TableName":"%s",
                 "Item":{"pk":{"S":"%s"},"version":{"N":"1"},"writer":{"S":"%d"}},
                 "Expected":{"version":{"Value":{"N":"0"}}}}
                """.formatted(table, pk, writer)));
    }

    @RepeatedTest(REPEATS)
    void deleteItem_concurrentDeletesOfOneVersion_acceptsExactlyOne() throws InterruptedException {
        assertOneWriterWinsEachRound("delete", (pk, writer) -> ddb("DeleteItem", """
                {"TableName":"%s","Key":{"pk":{"S":"%s"}},
                 "Expected":{"version":{"Value":{"N":"0"}}}}
                """.formatted(table, pk)));
    }

    @RepeatedTest(REPEATS)
    void putItem_concurrentAllOld_returnsTheItemEachPutReplaced() throws InterruptedException {
        String pk = "all-old";
        ddb("PutItem", """
                {"TableName":"%s","Item":{"pk":{"S":"%s"},"writer":{"S":"seed"}}}
                """.formatted(table, pk)).statusCode(200);

        List<ValidatableResponse> responses = runConcurrently(writer -> ddb("PutItem", """
                {"TableName":"%s","Item":{"pk":{"S":"%s"},"writer":{"S":"%d"}},
                 "ReturnValues":"ALL_OLD"}
                """.formatted(table, pk, writer)));

        List<String> replaced = new ArrayList<>();
        for (ValidatableResponse response : responses) {
            replaced.add(response.statusCode(200).extract().jsonPath().getString("Attributes.writer.S"));
        }
        replaced.add(ddb("GetItem", """
                {"TableName":"%s","Key":{"pk":{"S":"%s"}},"ConsistentRead":true}
                """.formatted(table, pk)).extract().jsonPath().getString("Item.writer.S"));

        List<String> everyValue = new ArrayList<>();
        everyValue.add("seed");
        for (int writer = 0; writer < WRITERS; writer++) {
            everyValue.add(String.valueOf(writer));
        }
        Collections.sort(replaced);
        Collections.sort(everyValue);
        assertEquals(everyValue, replaced,
                "every value but the last must be replaced by exactly one put, and the last must be stored");
    }

    @Test
    void updateItem_staleExpectedVersion_isRejected() {
        seed("stale");
        String update = """
                {"TableName":"%s","Key":{"pk":{"S":"stale"}},
                 "AttributeUpdates":{"version":{"Action":"PUT","Value":{"N":"1"}}},
                 "Expected":{"version":{"Value":{"N":"0"}}}}
                """.formatted(table);
        ddb("UpdateItem", update).statusCode(200);
        ddb("UpdateItem", update).statusCode(400)
                .body("__type", equalTo("ConditionalCheckFailedException"));
    }

    @Test
    void updateAndDelete_malformedKeyAndInvalidExpected_reportTheExpectedError() {
        ddb("UpdateItem", """
                {"TableName":"%s","Key":{"other":{"S":"a"}},
                 "AttributeUpdates":{"version":{"Action":"PUT","Value":{"N":"1"}}},
                 "Expected":{"version":{}}}
                """.formatted(table)).statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo(VALUE_MISSING));
        ddb("DeleteItem", """
                {"TableName":"%s","Key":{"other":{"S":"a"}},"Expected":{"version":{}}}
                """.formatted(table)).statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo(VALUE_MISSING));
    }

    @Test
    void putItem_itemWithoutItsKey_reportsTheItemKeyErrorAfterTheExpectedError() {
        for (String extra : List.of("", ",\"ReturnValues\":\"ALL_OLD\"", ",\"Expected\":{\"version\":{\"Exists\":false}}")) {
            ddb("PutItem", """
                    {"TableName":"%s","Item":{"other":{"S":"a"}}%s}
                    """.formatted(table, extra)).statusCode(400)
                    .body("__type", equalTo("ValidationException"))
                    .body("message", equalTo("One of the required keys was not given a value"));
        }
        ddb("PutItem", """
                {"TableName":"%s","Item":{"other":{"S":"a"}},"Expected":{"version":{}}}
                """.formatted(table)).statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo(VALUE_MISSING));
    }

    @ParameterizedTest
    @CsvSource({
            "NOT_CONTAINS, absent,  false",
            "NOT_CONTAINS, version, true",
            "CONTAINS,     absent,  false",
            "NE,           absent,  true",
    })
    void anOperatorOnAMissingAttributeHoldsOnlyForNe(String operator, String attribute, boolean holds) {
        String condition = """
                {"%s":{"ComparisonOperator":"%s","AttributeValueList":[{"S":"x"}]}}
                """.formatted(attribute, operator);
        int status = holds ? 200 : 400;
        String fault = holds ? null : "ConditionalCheckFailedException";
        seed("a");

        ddb("Scan", "{\"TableName\":\"%s\",\"ScanFilter\":%s}".formatted(table, condition)).statusCode(200)
                .body("Count", equalTo(holds ? 1 : 0));
        ddb("Query", """
                {"TableName":"%s","QueryFilter":%s,
                 "KeyConditions":{"pk":{"ComparisonOperator":"EQ","AttributeValueList":[{"S":"a"}]}}}
                """.formatted(table, condition)).statusCode(200).body("Count", equalTo(holds ? 1 : 0));
        ddb("PutItem", """
                {"TableName":"%s","Item":{"pk":{"S":"a"},"version":{"N":"0"}},"Expected":%s}
                """.formatted(table, condition)).statusCode(status).body("__type", equalTo(fault));
        ddb("UpdateItem", """
                {"TableName":"%s","Key":{"pk":{"S":"a"}},"Expected":%s,
                 "AttributeUpdates":{"b":{"Action":"PUT","Value":{"S":"b"}}}}
                """.formatted(table, condition)).statusCode(status).body("__type", equalTo(fault));
        ddb("DeleteItem", """
                {"TableName":"%s","Key":{"pk":{"S":"a"}},"Expected":%s}
                """.formatted(table, condition)).statusCode(status).body("__type", equalTo(fault));
    }

    @Test
    void notContainsRefusesAWriteToAKeyWithNoItem() {
        ddb("PutItem", """
                {"TableName":"%s","Item":{"pk":{"S":"none"}},
                 "Expected":{"a":{"ComparisonOperator":"NOT_CONTAINS","AttributeValueList":[{"S":"x"}]}}}
                """.formatted(table)).statusCode(400)
                .body("__type", equalTo("ConditionalCheckFailedException"));
        ddb("Scan", "{\"TableName\":\"" + table + "\"}").body("Count", equalTo(0));
    }

    private void seed(String pk) {
        ddb("PutItem", """
                {"TableName":"%s","Item":{"pk":{"S":"%s"},"version":{"N":"0"}}}
                """.formatted(table, pk)).statusCode(200);
    }

    /** Seeds a fresh item at version 0 each round and races every writer at it. */
    private void assertOneWriterWinsEachRound(String keyPrefix, BiFunction<String, Integer, ValidatableResponse> request)
            throws InterruptedException {
        for (int round = 0; round < ROUNDS; round++) {
            String pk = keyPrefix + "-" + round;
            seed(pk);
            List<ValidatableResponse> responses = runConcurrently(writer -> request.apply(pk, writer));
            int accepted = 0;
            for (ValidatableResponse response : responses) {
                if (response.extract().statusCode() == 200) {
                    accepted++;
                } else {
                    response.statusCode(400)
                            .body("__type", equalTo("ConditionalCheckFailedException"));
                }
            }
            assertEquals(1, accepted, "exactly one writer of a version may be accepted");
        }
    }

    /** Sends one request per writer, all released together. */
    private static List<ValidatableResponse> runConcurrently(IntFunction<ValidatableResponse> request)
            throws InterruptedException {
        StartGate.Results<ValidatableResponse> results = StartGate.runConcurrently(WRITERS, request);
        assertTrue(results.errors().isEmpty(), () -> "unexpected errors: " + results.errors());
        return results.values();
    }
}
