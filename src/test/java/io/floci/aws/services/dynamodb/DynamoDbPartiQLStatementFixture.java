package io.floci.aws.services.dynamodb;

import io.floci.aws.testing.PartitionCleanup;
import io.restassured.response.ValidatableResponse;

import java.util.UUID;

import static io.floci.aws.testing.DynamoDbRequests.ddb;
import static org.hamcrest.Matchers.notNullValue;

final class DynamoDbPartiQLStatementFixture {

    private DynamoDbPartiQLStatementFixture() {
    }

    static String insert(String table, String members) {
        return "INSERT INTO \"" + table + "\" VALUE {'pk': 'p', " + members + "}";
    }

    static String escaped(String statement) {
        return statement.replace("\"", "\\\"");
    }

    static ValidatableResponse executeStatement(String statement) {
        return ddb("ExecuteStatement", "{\"Statement\":\"" + escaped(statement) + "\"}");
    }

    static ValidatableResponse getItem(String table, String sortKey) {
        return ddb("GetItem", """
                {"TableName":"%s","Key":{"pk":{"S":"p"},"sk":{"S":"%s"}}}
                """.formatted(table, sortKey))
            .statusCode(200);
    }

    static String createTable(PartitionCleanup cleanup, String prefix) {
        String table = prefix + UUID.randomUUID().toString().substring(0, 8);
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
