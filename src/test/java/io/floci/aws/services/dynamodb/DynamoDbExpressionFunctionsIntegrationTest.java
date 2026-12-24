package io.floci.aws.services.dynamodb;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Collections;
import java.util.List;
import java.util.UUID;

import static io.floci.aws.testing.DynamoDbRequests.ddb;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;

/** Functions and operands of filter and condition expressions. */
@QuarkusTest
class DynamoDbExpressionFunctionsIntegrationTest {

    private String table;

    @BeforeAll
    static void configureJson() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void createTableWithMixedTypes() {
        table = "expression-functions-" + UUID.randomUUID();
        ddb("CreateTable", """
                {"TableName":"%s","BillingMode":"PAY_PER_REQUEST",
                 "KeySchema":[{"AttributeName":"pk","KeyType":"HASH"}],
                 "AttributeDefinitions":[{"AttributeName":"pk","AttributeType":"S"}]}
                """.formatted(table)).statusCode(200);
        put("str", "{\"S\":\"x\"}");
        put("num", "{\"N\":\"5\"}");
        put("bool", "{\"BOOL\":true}");
        put("null", "{\"NULL\":true}");
        put("bin", "{\"B\":\"AQID\"}");
        put("list", "{\"L\":[{\"S\":\"x\"}]}");
    }

    @AfterEach
    void deleteTable() {
        ddb("DeleteTable", "{\"TableName\":\"" + table + "\"}").statusCode(200);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "contains(a, :v)     | {\"B\":\"Ag==\"}     | bin",
            "contains(a, :v)     | {\"B\":\"AQID\"}     | bin",
            "contains(a, :v)     | {\"B\":\"AwI=\"}     | ''",
            "contains(a, :v)     | {\"B\":\"AQIDBA==\"} | ''",
            "size(a) = :v        | {\"N\":\"1\"}        | str list",
            "size(a) >= :v       | {\"N\":\"0\"}        | str bin list"
    })
    void filterExpressionMatches(String expression, String value, String matches) {
        assertScan("\"FilterExpression\":\"" + expression + "\",\"ExpressionAttributeValues\":{\":v\":" + value + "}",
                matches.isEmpty() ? List.of() : List.of(matches.split(" ")));
    }

    @Test
    void legacyContainsFindsBinarySubsequence() {
        String condition = "{\"a\":{\"ComparisonOperator\":\"%s\",\"AttributeValueList\":[{\"B\":\"Ag==\"}]}}";

        assertScan("\"ScanFilter\":" + condition.formatted("CONTAINS"), List.of("bin"));
        assertScan("\"ScanFilter\":" + condition.formatted("NOT_CONTAINS"), List.of("str", "num", "bool", "null", "list"));
        ddb("DeleteItem", """
                {"TableName":"%s","Key":{"pk":{"S":"bin"}},"Expected":%s}
                """.formatted(table, condition.formatted("CONTAINS"))).statusCode(200);
    }

    @ParameterizedTest
    @ValueSource(strings = {"num", "bool", "null"})
    void conditionOnTheSizeOfAnUnsizedAttributeFails(String item) {
        ddb("DeleteItem", """
                {"TableName":"%s","Key":{"pk":{"S":"%s"}},
                 "ConditionExpression":"size(a) >= :v","ExpressionAttributeValues":{":v":{"N":"0"}}}
                """.formatted(table, item))
                .statusCode(400)
                .body("__type", endsWith("ConditionalCheckFailedException"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"2147483648", "99999999999999999999"})
    void listIndexBeyondTheAllowableRangeIsRefused(String index) {
        assertRefused("attribute_exists(a[" + index + "])", "",
                "Invalid FilterExpression: List index is not within the allowable range; index: [" + index + "]");
        assertRefused("size(a[" + index + "]) = :v", "\":v\":{\"N\":\"1\"}",
                "List index is not within the allowable range");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "NOT begins_with(a)       | ''                        | operator or function: begins_with, number of operands: 1",
            "NOT contains(a)          | ''                        | operator or function: contains, number of operands: 1",
            "NOT attribute_type(a)    | ''                        | operator or function: attribute_type, number of operands: 1",
            "begins_with(a, :v, a)    | \":v\":{\"S\":\"x\"}      | operator or function: begins_with, number of operands: 3",
            "size(a, a) = :v          | \":v\":{\"N\":\"1\"}      | operator or function: size, number of operands: 2",
            "NOT size(a)              | ''                        | not allowed to be used this way in an expression; function: size",
            "size(:v) = :v            | \":v\":{\"N\":\"1\"}      | operator or function: size, operand type: N",
            "NOT attribute_type(a, :v) | \":v\":{\"S\":\"number\"} | Invalid attribute type name found; type: number",
            "attribute_type(a, :v)    | \":v\":{\"N\":\"1\"}      | operator or function: attribute_type, operand type: N",
            "contains(a) <> :v        | \":v\":{\"BOOL\":false}   | not allowed to be used this way in an expression; function: contains",
            "attribute_type(a) = :v   | \":v\":{\"S\":\"S\"}       | not allowed to be used this way in an expression; function: attribute_type",
            "begins_with(a, :v) <> :v | \":v\":{\"S\":\"x\"}       | not allowed to be used this way in an expression; function: begins_with",
            "size(size(a)) = :v       | \":v\":{\"N\":\"1\"}       | operator or function: size, operand type: N",
            "begins_with(a, size(a))  | ''                        | operator or function: begins_with, operand type: N",
            "attribute_type(a, size(a)) | ''                      | operator or function: attribute_type, operand type: N"
    })
    void malformedExpressionIsRefused(String expression, String values, String message) {
        assertRefused(expression, values, message);
        ddb("PutItem", """
                {"TableName":"%s","Item":{"pk":{"S":"str"}},"ConditionExpression":"%s"%s}
                """.formatted(table, expression,
                        values.isEmpty() ? "" : ",\"ExpressionAttributeValues\":{" + values + "}"))
                .statusCode(400)
                .body("__type", endsWith("ValidationException"))
                .body("message", containsString(message));
        ddb("GetItem", """
                {"TableName":"%s","Key":{"pk":{"S":"str"}}}
                """.formatted(table))
                .statusCode(200)
                .body("Item.a.S", equalTo("x"));
    }

    @Test
    void inListIsLimitedToOneHundredOperands() {
        String value = "\":v\":{\"S\":\"x\"}";

        assertScan("\"FilterExpression\":\"a IN (" + operands(100) + ")\",\"ExpressionAttributeValues\":{" + value + "}",
                List.of("str"));
        assertRefused("a IN (" + operands(101) + ")", value, "too many operands; number of operands: 101");
    }

    private static String operands(int count) {
        return String.join(",", Collections.nCopies(count, ":v"));
    }

    private void put(String key, String value) {
        ddb("PutItem", """
                {"TableName":"%s","Item":{"pk":{"S":"%s"},"a":%s}}
                """.formatted(table, key, value)).statusCode(200);
    }

    private void assertScan(String members, List<String> expected) {
        ddb("Scan", "{\"TableName\":\"" + table + "\"," + members + "}")
                .statusCode(200)
                .body("Items.pk.S", expected.isEmpty()
                        ? hasSize(0) : containsInAnyOrder(expected.toArray(String[]::new)));
    }

    private void assertRefused(String expression, String values, String message) {
        ddb("Scan", "{\"TableName\":\"" + table + "\",\"FilterExpression\":\"" + expression + "\""
                + (values.isEmpty() ? "" : ",\"ExpressionAttributeValues\":{" + values + "}") + "}")
                .statusCode(400)
                .body("__type", endsWith("ValidationException"))
                .body("message", containsString(message));
    }
}
