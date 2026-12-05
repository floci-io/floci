package io.floci.aws.services.dynamodb;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import static io.floci.aws.testing.DynamoDbRequests.ddb;
import static org.hamcrest.Matchers.equalTo;

@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class DynamoDbClientRequestTokenIntegrationTest {

    private static final String TABLE = "client-request-token";
    private static final String TOKEN_MISMATCH =
            "Specified idempotent token was used with different request parameters within the idempotency window";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    @Order(1)
    void createTable() {
        ddb("CreateTable", """
                {
                  "TableName": "%s",
                  "AttributeDefinitions": [{"AttributeName":"pk","AttributeType":"S"}],
                  "KeySchema": [{"AttributeName":"pk","KeyType":"HASH"}],
                  "BillingMode": "PAY_PER_REQUEST"
                }
                """.formatted(TABLE))
            .statusCode(200);
    }

    @Test
    @Order(2)
    void aTransactWriteTokenIgnoresHowANumberIsSpelt() {
        putItem("tok-number");

        transactAdd("tok-number-token", "tok-number", "1", "", TABLE).statusCode(200);
        transactAdd("tok-number-token", "tok-number", "1.0", "", TABLE).statusCode(200);

        assertCounter("tok-number", "1");
    }

    @Test
    @Order(3)
    void aTransactWriteTokenTiesTheReturnSettingsToTheRequest() {
        putItem("tok-capacity");
        String token = "tok-capacity-token";

        transactAdd(token, "tok-capacity", "1", "", TABLE).statusCode(200);
        transactAdd(token, "tok-capacity", "1", "\"ReturnConsumedCapacity\":\"NONE\",", TABLE).statusCode(200);
        transactAdd(token, "tok-capacity", "1", "\"ReturnConsumedCapacity\":\"TOTAL\",", TABLE)
            .statusCode(400)
            .body("__type", equalTo("IdempotentParameterMismatchException"))
            .body("message", equalTo(TOKEN_MISMATCH));
        transactAdd(token, "tok-capacity", "1", "", TABLE).statusCode(200);

        assertCounter("tok-capacity", "1");
    }

    @Test
    @Order(4)
    void aTransactWriteTokenIgnoresWhetherTheTableIsNamedOrGivenByArn() {
        putItem("tok-arn");
        String arn = ddb("DescribeTable", "{\"TableName\":\"" + TABLE + "\"}")
                .statusCode(200)
                .extract().path("Table.TableArn");

        transactAdd("tok-arn-token", "tok-arn", "1", "", TABLE).statusCode(200);
        transactAdd("tok-arn-token", "tok-arn", "1", "", arn).statusCode(200);

        assertCounter("tok-arn", "1");
    }

    @Test
    @Order(5)
    void anExecuteTransactionTokenIgnoresSpacingAndKeywordCase() {
        putItem("tok-spacing");
        String token = "tok-spacing-token";

        transactStatement(token, "UPDATE \"" + TABLE + "\" SET n = n + 1 WHERE pk = 'tok-spacing'").statusCode(200);
        transactStatement(token, "UPDATE \"" + TABLE + "\"  SET n = n + 1 WHERE pk = 'tok-spacing'")
            .statusCode(200);
        transactStatement(token, "update \"" + TABLE + "\" set n = n + 1 where pk = 'tok-spacing'")
            .statusCode(200);

        assertCounter("tok-spacing", "1");
    }

    @Test
    @Order(6)
    void anExecuteTransactionTokenIgnoresHowALiteralIsSpelt() {
        putItem("tok-literal");
        String token = "tok-literal-token";

        transactStatement(token, "UPDATE \"" + TABLE + "\" SET n = n + 1 WHERE pk = 'tok-literal'").statusCode(200);
        transactStatement(token, "UPDATE \"" + TABLE + "\" SET n = n + 1.0 WHERE pk = 'tok-literal'")
            .statusCode(200);
        transactStatement(token, "UPDATE \"" + TABLE + "\" SET n = n + 2 WHERE pk = 'tok-literal'")
            .statusCode(400)
            .body("__type", equalTo("IdempotentParameterMismatchException"))
            .body("message", equalTo(TOKEN_MISMATCH));

        assertCounter("tok-literal", "1");
    }

    @Test
    @Order(7)
    void anInsertStatementAndATransactWritePutShareAToken() {
        String token = "tok-insert-token";

        transactStatement(token, "INSERT INTO \"" + TABLE + "\" VALUE {'pk': 'tok-insert', 'a': 1}")
            .statusCode(200);
        transactPut(token, "1").statusCode(200);
        transactPut(token, "2")
            .statusCode(400)
            .body("__type", equalTo("IdempotentParameterMismatchException"))
            .body("message", equalTo(TOKEN_MISMATCH));
    }

    private static ValidatableResponse transactPut(String token, String a) {
        return ddb("TransactWriteItems", """
                {"ClientRequestToken":"%s","TransactItems":[
                  {"Put":{"TableName":"%s","Item":{"pk":{"S":"tok-insert"},"a":{"N":"%s"}},
                    "ConditionExpression":"attribute_not_exists(pk)"}}]}
                """.formatted(token, TABLE, a));
    }

    private static ValidatableResponse transactAdd(String token, String pk, String amount, String settings,
                                                   String table) {
        return ddb("TransactWriteItems", """
                {"ClientRequestToken":"%s",%s"TransactItems":[
                  {"Update":{"TableName":"%s","Key":{"pk":{"S":"%s"}},
                    "UpdateExpression":"ADD n :amount","ExpressionAttributeValues":{":amount":{"N":"%s"}}}}]}
                """.formatted(token, settings, table, pk, amount));
    }

    private static ValidatableResponse transactStatement(String token, String partiql) {
        return ddb("ExecuteTransaction",
                "{\"ClientRequestToken\":\"" + token + "\",\"TransactStatements\":[{\"Statement\":\""
                        + partiql.replace("\"", "\\\"") + "\"}]}");
    }

    private static void assertCounter(String pk, String expected) {
        ddb("GetItem", """
                {"TableName":"%s","Key":{"pk":{"S":"%s"}}}
                """.formatted(TABLE, pk))
            .statusCode(200)
            .body("Item.n.N", equalTo(expected));
    }

    private static void putItem(String pk) {
        ddb("PutItem", """
                {"TableName":"%s","Item":{"pk":{"S":"%s"},"n":{"N":"0"}}}
                """.formatted(TABLE, pk))
            .statusCode(200);
    }
}
