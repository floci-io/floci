package io.floci.aws.services.dynamodb;

import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.UUID;

import static io.floci.aws.testing.DynamoDbRequests.ddb;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;

@QuarkusTest
class DynamoDbPartiQLKeywordIntegrationTest {

    private static final String NOT_WELL_FORMED = "Statement wasn't well formed, can't be processed: ";
    private static final String ROW_VALUE = NOT_WELL_FORMED + "Expected LEFT_PAREN for row value constructor";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            size   | Unexpected keyword
            values | Expected LEFT_PAREN for row value constructor
            delete | Expected FROM after DELETE
            date   | Expected date string followed by the keyword DATE, found SYMBOL
            time   | Expected time string followed by the keyword TIME OR TIME WITH TIME ZONE, found SYMBOL
            cast   | Missing left parenthesis after cast
            """)
    void refusesAKeywordAsAKeyAndStoresNothing(String word, String message) {
        String table = table();

        executeStatement(insert(table, "'sk': 'word', " + word + ": 1"))
            .statusCode(400)
            .body("__type", endsWith("ValidationException"))
            .body("message", equalTo(NOT_WELL_FORMED + message));
        getItem(table, "word").body("Item", nullValue());
    }

    @Test
    void refusesAKeywordInAConditionAndInUpdateTargetsAndValues() {
        String table = table();

        executeStatement("SELECT * FROM \"" + table + "\" WHERE pk = 'p' AND v = key")
            .statusCode(400)
            .body("message", equalTo(NOT_WELL_FORMED + "Unexpected keyword"));
        executeStatement("UPDATE \"" + table + "\" SET count = 1 WHERE pk = 'p' AND sk = 'u'")
            .statusCode(400)
            .body("message", equalTo(NOT_WELL_FORMED + "Expected identifier for simple path"));
        executeStatement("UPDATE \"" + table + "\" SET v = values WHERE pk = 'p' AND sk = 'u'")
            .statusCode(400)
            .body("message", equalTo(ROW_VALUE));
    }

    @Test
    void refusesInsertWithoutIntoAndDeleteWithoutFrom() {
        String table = table();

        executeStatement("INSERT \"" + table + "\" VALUE {'pk': 'p', 'sk': 'u'}")
            .statusCode(400)
            .body("message", equalTo(NOT_WELL_FORMED + "Unexpected keyword"));
        executeStatement("DELETE \"" + table + "\" WHERE pk = 'p' AND sk = 'u'")
            .statusCode(400)
            .body("message", equalTo(NOT_WELL_FORMED + "Expected FROM after DELETE"));
    }

    @Test
    void refusesAKeywordAsAKeyInABatch() {
        String table = table();
        String statement = insert(table, "'sk': 'batch', values: 1");

        ddb("BatchExecuteStatement", "{\"Statements\":[{\"Statement\":\"" + escaped(statement) + "\"}]}")
            .statusCode(200)
            .body("Responses[0].Error.Code", equalTo("ValidationError"))
            .body("Responses[0].Error.Message", equalTo(ROW_VALUE));
        getItem(table, "batch").body("Item", nullValue());
    }

    @Test
    void refusesAKeywordAsAKeyInATransaction() {
        String table = table();
        String statement = insert(table, "'sk': 'transaction', values: 1");

        ddb("ExecuteTransaction", "{\"TransactStatements\":[{\"Statement\":\"" + escaped(statement) + "\"}]}")
            .statusCode(400)
            .body("__type", endsWith("ValidationException"))
            .body("message", equalTo("Validation failed in TransactStatements[0]: " + ROW_VALUE));
        getItem(table, "transaction").body("Item", nullValue());
    }

    private static String insert(String table, String members) {
        return "INSERT INTO \"" + table + "\" VALUE {'pk': 'p', " + members + "}";
    }

    private static String escaped(String statement) {
        return statement.replace("\"", "\\\"");
    }

    private static ValidatableResponse executeStatement(String statement) {
        return ddb("ExecuteStatement", "{\"Statement\":\"" + escaped(statement) + "\"}");
    }

    private static ValidatableResponse getItem(String table, String sortKey) {
        return ddb("GetItem", """
                {"TableName":"%s","Key":{"pk":{"S":"p"},"sk":{"S":"%s"}}}
                """.formatted(table, sortKey))
            .statusCode(200);
    }

    private String table() {
        String table = "partiql-keyword-" + UUID.randomUUID().toString().substring(0, 8);
        ddb("CreateTable", """
                {
                  "TableName": "%s",
                  "AttributeDefinitions": [
                    {"AttributeName":"pk","AttributeType":"S"},
                    {"AttributeName":"sk","AttributeType":"S"}
                  ],
                  "KeySchema": [
                    {"AttributeName":"pk","KeyType":"HASH"},
                    {"AttributeName":"sk","KeyType":"RANGE"}
                  ],
                  "BillingMode": "PAY_PER_REQUEST"
                }
                """.formatted(table))
            .statusCode(200)
            .body("TableDescription.TableName", notNullValue());
        cleanup.register(() -> ddb("DeleteTable", "{\"TableName\":\"" + table + "\"}").statusCode(200));
        return table;
    }
}
