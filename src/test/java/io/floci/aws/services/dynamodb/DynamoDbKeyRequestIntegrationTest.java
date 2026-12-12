package io.floci.aws.services.dynamodb;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class DynamoDbKeyRequestIntegrationTest {

    private static final String CONTENT_TYPE = "application/x-amz-json-1.0";
    private static final String OK = "{\"B\":\"YQ==\"}";
    private static final String BAD = "{\"B\":\"!!!\"}";
    private static final String MESSAGE = "Base64 encoded length is expected a multiple of 4 bytes but found: 3";
    private static final String BINARY_TABLE = "binary-keys-" + UUID.randomUUID();
    private static final String TEXT_TABLE = "text-keys-" + UUID.randomUUID();
    private static final String PADDING_TABLE = "padding-keys-" + UUID.randomUUID();

    record Request(String name, String operation, String body) {
        @Override
        public String toString() {
            return name;
        }
    }

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aNullExclusiveStartKeyIsAbsent() {
        createTextTable();
        try {
            for (String pk : List.of("a", "b", "c", "d", "e", "f", "g", "h")) {
                call("PutItem", "{\"TableName\":\"%s\",\"Item\":{\"pk\":{\"S\":\"%s\"}}}".formatted(TEXT_TABLE, pk));
            }
            String scan = "{\"TableName\":\"%s\",\"ConsistentRead\":true%s}";
            String query = "{\"TableName\":\"%s\",\"ConsistentRead\":true%s,\"KeyConditionExpression\":\"pk = :p\","
                    + "\"ExpressionAttributeValues\":{\":p\":{\"S\":\"a\"}}}";
            String segment0 = "{\"TableName\":\"%s\",\"ConsistentRead\":true%s,\"Segment\":0,\"TotalSegments\":2}";
            String segment1 = "{\"TableName\":\"%s\",\"ConsistentRead\":true%s,\"Segment\":1,\"TotalSegments\":2}";

            for (String[] request : new String[][] {{"Scan", scan}, {"Scan", segment0}, {"Scan", segment1},
                    {"Query", query}}) {
                List<Object> without = call(request[0], request[1].formatted(TEXT_TABLE, "")).extract().path("Items");
                List<Object> withNull = call(request[0], request[1].formatted(TEXT_TABLE, ",\"ExclusiveStartKey\":null"))
                        .extract().path("Items");
                assertEquals(without, withNull, request[1]);
            }
        } finally {
            call("DeleteTable", "{\"TableName\":\"" + TEXT_TABLE + "\"}");
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("badKeys")
    void aBinaryKeyThatIsNotBase64IsASerializationError(Request request) {
        call("CreateTable", """
                {"TableName":"%s","BillingMode":"PAY_PER_REQUEST",
                 "KeySchema":[{"AttributeName":"pk","KeyType":"HASH"},{"AttributeName":"sk","KeyType":"RANGE"}],
                 "AttributeDefinitions":[{"AttributeName":"pk","AttributeType":"B"},
                                         {"AttributeName":"sk","AttributeType":"B"}]}
                """.formatted(BINARY_TABLE));
        try {
            given().header("X-Amz-Target", "DynamoDB_20120810." + request.operation())
                    .contentType(CONTENT_TYPE).body(request.body())
                    .when().post("/")
                    .then().statusCode(400)
                    .body("__type", containsString("SerializationException"))
                    .body("message", equalTo(MESSAGE));
        } finally {
            call("DeleteTable", "{\"TableName\":\"" + BINARY_TABLE + "\"}");
        }
    }

    @Test
    void aBinaryValueWithoutItsPaddingIsStoredPadded() {
        call("CreateTable", """
                {"TableName":"%s","BillingMode":"PAY_PER_REQUEST",
                 "KeySchema":[{"AttributeName":"pk","KeyType":"HASH"}],
                 "AttributeDefinitions":[{"AttributeName":"pk","AttributeType":"B"}]}
                """.formatted(PADDING_TABLE));
        try {
            call("PutItem", ("{\"TableName\":\"%s\",\"Item\":{\"pk\":{\"B\":\"YQ\"},\"a\":{\"B\":\"YQ=\"},"
                    + "\"s\":{\"BS\":[\"YWI\",\"AQ==\"]},\"l\":{\"L\":[{\"B\":\"YWJjZA\"}]}}}").formatted(PADDING_TABLE));
            call("GetItem", "{\"TableName\":\"%s\",\"Key\":{\"pk\":{\"B\":\"YQ==\"}}}".formatted(PADDING_TABLE))
                    .body("Item.pk.B", equalTo("YQ=="))
                    .body("Item.a.B", equalTo("YQ=="))
                    .body("Item.s.BS", equalTo(List.of("AQ==", "YWI=")))
                    .body("Item.l.L[0].B", equalTo("YWJjZA=="));
            call("Query", ("{\"TableName\":\"%s\",\"KeyConditionExpression\":\"pk = :p\",\"FilterExpression\":\"a = :a\","
                    + "\"ExpressionAttributeValues\":{\":p\":{\"B\":\"YQ\"},\":a\":{\"B\":\"YQ\"}}}").formatted(PADDING_TABLE))
                    .body("Count", equalTo(1));

            given().header("X-Amz-Target", "DynamoDB_20120810.PutItem")
                    .contentType(CONTENT_TYPE)
                    .body("{\"TableName\":\"%s\",\"Item\":{\"pk\":{\"B\":\"AQ==\"},\"s\":{\"BS\":[\"YQ\",\"YQ==\"]}}}"
                            .formatted(PADDING_TABLE))
                    .when().post("/")
                    .then().statusCode(400)
                    .body("__type", containsString("ValidationException"))
                    .body("message", equalTo("1 validation error detected: One or more parameter values were invalid: "
                            + "Input collection [\"YQ==\",\"YQ==\"]of type BS contains duplicates."));
            given().header("X-Amz-Target", "DynamoDB_20120810.BatchWriteItem")
                    .contentType(CONTENT_TYPE)
                    .body("{\"RequestItems\":{\"%s\":[{\"PutRequest\":{\"Item\":{\"pk\":{\"B\":\"YQ\"}}}}]}}"
                            .formatted(PADDING_TABLE))
                    .when().post("/")
                    .then().statusCode(400)
                    .body("__type", containsString("SerializationException"))
                    .body("message", equalTo("Base64 encoded length is expected a multiple of 4 bytes but found: 2"));
        } finally {
            call("DeleteTable", "{\"TableName\":\"" + PADDING_TABLE + "\"}");
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("unusedBitsWithAnotherProblem")
    void aBinaryValueWithUnusedBitsSetIsRefusedBeforeAnythingElse(Request request) {
        given().header("X-Amz-Target", "DynamoDB_20120810." + request.operation())
                .contentType(CONTENT_TYPE).body(request.body())
                .when().post("/")
                .then().statusCode(400)
                .body("__type", containsString("SerializationException"))
                .body("message", equalTo("Invalid last non-pad Base64 character dectected"));
    }

    static Stream<Request> unusedBitsWithAnotherProblem() {
        String missing = "\"TableName\":\"missing-" + UUID.randomUUID() + "\"";
        return Stream.of(
                new Request("missing table", "GetItem", "{" + missing + ",\"Key\":{\"pk\":{\"B\":\"AR==\"}}}"),
                new Request("Limit 0", "Query", "{" + missing + ",\"Limit\":0,\"KeyConditionExpression\":\"pk = :v\","
                        + "\"ExpressionAttributeValues\":{\":v\":{\"B\":\"AAB=\"}}}"),
                new Request("bad number", "PutItem", "{" + missing + ",\"Item\":{\"n\":{\"N\":\"abc\"},"
                        + "\"a\":{\"L\":[{\"B\":\"A/==\"}]}}}"));
    }

    static Stream<Request> badKeys() {
        return Stream.of("pk", "sk").flatMap(part -> {
            String key = "pk".equals(part) ? "{\"pk\":%s,\"sk\":%s}".formatted(BAD, OK)
                    : "{\"pk\":%s,\"sk\":%s}".formatted(OK, BAD);
            String table = "\"TableName\":\"" + BINARY_TABLE + "\"";
            return Stream.of(
                    new Request("GetItem " + part, "GetItem", "{" + table + ",\"Key\":" + key + "}"),
                    new Request("DeleteItem " + part, "DeleteItem", "{" + table + ",\"Key\":" + key + "}"),
                    new Request("UpdateItem " + part, "UpdateItem", "{" + table + ",\"Key\":" + key
                            + ",\"UpdateExpression\":\"SET v = :v\",\"ExpressionAttributeValues\":{\":v\":{\"S\":\"x\"}}}"),
                    new Request("BatchGetItem " + part, "BatchGetItem", "{\"RequestItems\":{\"" + BINARY_TABLE
                            + "\":{\"Keys\":[" + key + "]}}}"),
                    new Request("BatchWriteItem delete " + part, "BatchWriteItem", "{\"RequestItems\":{\""
                            + BINARY_TABLE + "\":[{\"DeleteRequest\":{\"Key\":" + key + "}}]}}"),
                    new Request("BatchWriteItem put " + part, "BatchWriteItem", "{\"RequestItems\":{\""
                            + BINARY_TABLE + "\":[{\"PutRequest\":{\"Item\":" + key + "}}]}}"),
                    new Request("TransactGetItems " + part, "TransactGetItems", "{\"TransactItems\":[{\"Get\":{"
                            + table + ",\"Key\":" + key + "}}]}"),
                    new Request("TransactWriteItems delete " + part, "TransactWriteItems",
                            "{\"TransactItems\":[{\"Delete\":{" + table + ",\"Key\":" + key + "}}]}"),
                    new Request("TransactWriteItems update " + part, "TransactWriteItems",
                            "{\"TransactItems\":[{\"Update\":{" + table + ",\"Key\":" + key
                            + ",\"UpdateExpression\":\"REMOVE v\"}}]}"),
                    new Request("TransactWriteItems check " + part, "TransactWriteItems",
                            "{\"TransactItems\":[{\"ConditionCheck\":{" + table + ",\"Key\":" + key
                            + ",\"ConditionExpression\":\"attribute_not_exists(pk)\"}}]}"));
        });
    }

    private static void createTextTable() {
        call("CreateTable", """
                {"TableName":"%s","BillingMode":"PAY_PER_REQUEST",
                 "KeySchema":[{"AttributeName":"pk","KeyType":"HASH"}],
                 "AttributeDefinitions":[{"AttributeName":"pk","AttributeType":"S"}]}
                """.formatted(TEXT_TABLE));
    }

    private static ValidatableResponse call(String operation, String body) {
        return given().header("X-Amz-Target", "DynamoDB_20120810." + operation)
                .contentType(CONTENT_TYPE).body(body)
                .when().post("/")
                .then().statusCode(200);
    }
}
