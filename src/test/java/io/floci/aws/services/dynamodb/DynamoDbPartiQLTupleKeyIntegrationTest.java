package io.floci.aws.services.dynamodb;

import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.util.UUID;

import static io.floci.aws.testing.DynamoDbRequests.ddb;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;

@QuarkusTest
class DynamoDbPartiQLTupleKeyIntegrationTest {

    private static final String KEY_TYPE = "Tuple keys must be of type String. Actual type: ";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void refusesAWordAsAKeyAndStoresNothing() {
        String table = table();
        String statement = insert(table, "'sk': 'word', foo: 1");

        executeStatement(statement)
            .statusCode(400)
            .body("__type", endsWith("ValidationException"))
            .body("message", equalTo(KEY_TYPE + "Id under root at " + position(statement, "foo", 3)));
        getItem(table, "word").body("Item", nullValue());
    }

    @Test
    void refusesTheKeyAttributeWrittenAsAWord() {
        String table = table();
        String statement = "INSERT INTO \"" + table + "\" VALUE {pk: 'p', 'sk': 'first'}";

        executeStatement(statement)
            .statusCode(400)
            .body("__type", endsWith("ValidationException"))
            .body("message", equalTo(KEY_TYPE + "Id under root at " + position(statement, "pk", 2)));
        getItem(table, "first").body("Item", nullValue());
    }

    @Test
    void countsTheQuotesOfADoubleQuotedKey() {
        String table = table();
        String statement = insert(table, "'sk': 'quoted', \"value\": 1");

        executeStatement(statement)
            .statusCode(400)
            .body("message", equalTo(KEY_TYPE + "Id under root at " + position(statement, "\"value\"", 7)));
        getItem(table, "quoted").body("Item", nullValue());
    }

    @Test
    void refusesAWordAsAKeyOfANestedMap() {
        String table = table();
        String statement = insert(table, "'sk': 'nested', 'm': {foo: 1}");

        executeStatement(statement)
            .statusCode(400)
            .body("message", equalTo(KEY_TYPE + "Id under root at " + position(statement, "foo", 3)));
        getItem(table, "nested").body("Item", nullValue());
    }

    @Test
    void refusesARepeatedKeyAndStoresNothing() {
        String table = table();
        String statement = insert(table, "'sk': 'twice', 'a': 1, 'a': 2");

        executeStatement(statement)
            .statusCode(400)
            .body("message", equalTo("Duplicate keys in tuple. Key: a under root at "
                    + position(statement, "'a': 2", 3)));
        getItem(table, "twice").body("Item", nullValue());
    }

    @Test
    void storesKeysInSingleQuotesWhateverTheyAreCalled() {
        String table = table();

        executeStatement(insert(table, "'sk': 'quoted', 'value': 1, 'size': 2, 'select': 3")).statusCode(200);

        getItem(table, "quoted")
            .body("Item.value.N", equalTo("1"))
            .body("Item.size.N", equalTo("2"))
            .body("Item.select.N", equalTo("3"));
    }

    @Test
    void refusesAWordAsAKeyInABatch() {
        String table = table();
        String statement = insert(table, "'sk': 'batch', foo: 1");

        ddb("BatchExecuteStatement", "{\"Statements\":[{\"Statement\":\"" + escaped(statement) + "\"}]}")
            .statusCode(200)
            .body("Responses[0].Error.Code", equalTo("ValidationError"))
            .body("Responses[0].Error.Message",
                    equalTo(KEY_TYPE + "Id under root at " + position(statement, "foo", 3)));
        getItem(table, "batch").body("Item", nullValue());
    }

    @Test
    void refusesAWordAsAKeyInATransaction() {
        String table = table();
        String statement = insert(table, "'sk': 'transaction', foo: 1");

        ddb("ExecuteTransaction", "{\"TransactStatements\":[{\"Statement\":\"" + escaped(statement) + "\"}]}")
            .statusCode(400)
            .body("__type", endsWith("ValidationException"))
            .body("message", equalTo("Validation failed in TransactStatements[0]: " + KEY_TYPE
                    + "Id under root at " + position(statement, "foo", 3)));
        getItem(table, "transaction").body("Item", nullValue());
    }

    private static String insert(String table, String members) {
        return "INSERT INTO \"" + table + "\" VALUE {'pk': 'p', " + members + "}";
    }

    private static String position(String statement, String token, int length) {
        return "1:" + (statement.indexOf(token, statement.indexOf("VALUE")) + 1) + ":" + length;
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
        String table = "partiql-tuple-key-" + UUID.randomUUID().toString().substring(0, 8);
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
