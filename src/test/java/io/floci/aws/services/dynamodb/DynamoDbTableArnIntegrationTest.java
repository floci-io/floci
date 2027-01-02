package io.floci.aws.services.dynamodb;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.hamcrest.Matcher;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static io.floci.aws.services.dynamodb.DynamoDbPartiQLStatementFixture.executeStatement;
import static io.floci.aws.testing.DynamoDbRequests.ddb;
import static io.floci.aws.testing.DynamoDbRequests.ddbStreams;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class DynamoDbTableArnIntegrationTest {

    private static final String DYNAMODB_CONTENT_TYPE = "application/x-amz-json-1.0";
    private static final String SINGLE_ACCOUNT =
            "Invalid request! All tables in the request must be from a single account.";
    private static final String STATEMENT_NAME_RULE = "Table name should be within the length [3, 255] and only contain "
            + "'a-z', 'A-Z', '0-9', '-', '_', '.'.";
    private static final String KEY = "{\"pk\": {\"S\": \"a\"}}";
    private static final String CAPACITY_ENUM = "Value 'BAD' at 'returnConsumedCapacity' failed to satisfy "
            + "constraint: Member must satisfy enum value set: [INDEXES, TOTAL, NONE]";
    private static final String METRICS_ENUM = "Value 'BAD' at 'returnItemCollectionMetrics' failed to satisfy "
            + "constraint: Member must satisfy enum value set: [SIZE, NONE]";
    private static final String ODD_VALUE = "{\"S\": \"x\", \"X\": \"y\"}";
    private static final String ODD = "{\"pk\": " + ODD_VALUE + "}";
    private static final String KEY_NULL = "Value null at 'key' failed to satisfy constraint: "
            + "Member must not be null";
    private static final String KINESIS_CONTENT_TYPE = "application/x-amz-json-1.1";
    private static final String AUTH_DDB_EU_WEST_2 =
            "AWS4-HMAC-SHA256 Credential=AKID/20260215/eu-west-2/dynamodb/aws4_request, "
                    + "SignedHeaders=host;x-amz-date;x-amz-security-token, Signature=abc";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void describeAndGetItemAcceptTableArn() {
        String tableName = tableName("describe-get");
        String tableArn = createTable(tableName);

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "Item": {
                        "pk": {"S": "user-1"},
                        "name": {"S": "Alice"}
                    }
                }
                """.formatted(tableArn))
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DescribeTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "%s"}
                """.formatted(tableArn))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Table.TableName", equalTo(tableName))
            .body("Table.TableArn", equalTo(tableArn));

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.GetItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "Key": {"pk": {"S": "user-1"}}
                }
                """.formatted(tableArn))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Item.name.S", equalTo("Alice"));
    }

    @Test
    void batchAndTransactOperationsAcceptTableArn() {
        String tableName = tableName("batch-transact");
        String tableArn = createTable(tableName);

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.BatchWriteItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "RequestItems": {
                        "%s": [
                            {"PutRequest": {"Item": {"pk": {"S": "user-1"}, "name": {"S": "Alice"}}}}
                        ]
                    }
                }
                """.formatted(tableArn))
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.BatchGetItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "RequestItems": {
                        "%s": {
                            "Keys": [{"pk": {"S": "user-1"}}]
                        }
                    }
                }
                """.formatted(tableArn))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Responses.'%s'".formatted(tableArn), hasSize(1))
            .body("Responses.'%s'[0].name.S".formatted(tableArn), equalTo("Alice"));

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.TransactWriteItems")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TransactItems": [
                        {
                            "Update": {
                                "TableName": "%s",
                                "Key": {"pk": {"S": "user-1"}},
                                "ConditionExpression": "#n = :expected",
                                "UpdateExpression": "SET email = :email",
                                "ExpressionAttributeNames": {"#n": "name"},
                                "ExpressionAttributeValues": {
                                    ":expected": {"S": "Alice"},
                                    ":email": {"S": "alice@example.com"}
                                }
                            }
                        }
                    ]
                }
                """.formatted(tableArn))
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.TransactGetItems")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TransactItems": [
                        {
                            "Get": {
                                "TableName": "%s",
                                "Key": {"pk": {"S": "user-1"}}
                            }
                        }
                    ]
                }
                """.formatted(tableArn))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Responses[0].Item.email.S", equalTo("alice@example.com"));
    }

    @Test
    void ttlAndContinuousBackupsAcceptTableArn() {
        String tableName = tableName("ttl-backups");
        String tableArn = createTable(tableName);

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateTimeToLive")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "TimeToLiveSpecification": {
                        "AttributeName": "expiresAt",
                        "Enabled": true
                    }
                }
                """.formatted(tableArn))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("TimeToLiveSpecification.AttributeName", equalTo("expiresAt"))
            .body("TimeToLiveSpecification.Enabled", equalTo(true));

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DescribeTimeToLive")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "%s"}
                """.formatted(tableArn))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("TimeToLiveDescription.TimeToLiveStatus", equalTo("ENABLED"))
            .body("TimeToLiveDescription.AttributeName", equalTo("expiresAt"));

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateContinuousBackups")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "PointInTimeRecoverySpecification": {
                        "PointInTimeRecoveryEnabled": true
                    }
                }
                """.formatted(tableArn))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ContinuousBackupsDescription.PointInTimeRecoveryDescription.PointInTimeRecoveryStatus",
                    equalTo("ENABLED"));

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DescribeContinuousBackups")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "%s"}
                """.formatted(tableArn))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ContinuousBackupsDescription.PointInTimeRecoveryDescription.PointInTimeRecoveryStatus",
                    equalTo("ENABLED"));
    }

    @Test
    void describeTableRejectsRegionMismatchAndIndexArn() {
        String tableArn = createTable(tableName("invalid-arn"));

        String mismatchedRegionArn = tableArn.replace(":us-east-1:", ":eu-west-1:");
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DescribeTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "%s"}
                """.formatted(mismatchedRegionArn))
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("1 validation error detected: Invalid AWS region in '"
                    + mismatchedRegionArn + "'"));

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DescribeTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "%s/index/by-status"}
                """.formatted(tableArn))
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo(arnFormatMessage(tableArn + "/index/by-status")));
    }

    @Test
    void kinesisStreamingDestinationAcceptsTableArn() {
        String streamName = tableName("ddb-kinesis-stream");
        String tableName = tableName("ddb-kinesis-table");
        String tableArn = createTable(tableName);
        String streamArn = createKinesisStream(streamName);

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.EnableKinesisStreamingDestination")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "StreamArn": "%s"
                }
                """.formatted(tableArn, streamArn))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("TableName", equalTo(tableName))
            .body("StreamArn", equalTo(streamArn))
            .body("DestinationStatus", equalTo("ACTIVE"));

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DescribeKinesisStreamingDestination")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "%s"}
                """.formatted(tableArn))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("TableName", equalTo(tableName))
            .body("KinesisDataStreamDestinations", hasSize(1))
            .body("KinesisDataStreamDestinations[0].StreamArn", equalTo(streamArn));
    }

    @Test
    void signedBatchWriteItemAcceptsTemporaryCredentialsInAuthRegion() {
        String tableName = tableName("signed-batch");
        createTable(tableName, AUTH_DDB_EU_WEST_2);

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.BatchWriteItem")
            .header("Authorization", AUTH_DDB_EU_WEST_2)
            .header("X-Amz-Date", "20260215T120000Z")
            .header("X-Amz-Security-Token", "session-token")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "RequestItems": {
                        "%s": [
                            {"PutRequest": {"Item": {"pk": {"S": "user-1"}, "name": {"S": "Alice"}}}}
                        ]
                    }
                }
                """.formatted(tableName))
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.GetItem")
            .header("Authorization", AUTH_DDB_EU_WEST_2)
            .header("X-Amz-Date", "20260215T120000Z")
            .header("X-Amz-Security-Token", "session-token")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "Key": {"pk": {"S": "user-1"}}
                }
                """.formatted(tableName))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Item.name.S", equalTo("Alice"));
    }

    @Test
    void consumedCapacityNamesTheTableAsTheRequestDid() {
        String tableName = tableName("consumed-cap");
        String tableArn = createTable(tableName);

        ddb("PutItem", """
                {"TableName": "%s", "Item": {"pk": {"S": "user-1"}}, "ReturnConsumedCapacity": "TOTAL"}
                """.formatted(tableArn))
            .statusCode(200)
            .body("ConsumedCapacity.TableName", equalTo(tableArn));
        ddb("GetItem", """
                {"TableName": "%s", "Key": {"pk": {"S": "user-1"}}, "ReturnConsumedCapacity": "INDEXES"}
                """.formatted(tableName))
            .statusCode(200)
            .body("ConsumedCapacity.TableName", equalTo(tableName));
        ddb("Query", """
                {"TableName": "%s", "KeyConditionExpression": "pk = :p",
                 "ExpressionAttributeValues": {":p": {"S": "user-1"}}, "ReturnConsumedCapacity": "TOTAL"}
                """.formatted(tableArn))
            .statusCode(200)
            .body("ConsumedCapacity.TableName", equalTo(tableArn));
        ddb("BatchWriteItem", """
                {"RequestItems": {"%s": [{"PutRequest": {"Item": {"pk": {"S": "user-2"}}}}]},
                 "ReturnConsumedCapacity": "TOTAL"}
                """.formatted(tableArn))
            .statusCode(200)
            .body("ConsumedCapacity[0].TableName", equalTo(tableArn));
        ddb("BatchGetItem", """
                {"RequestItems": {"%s": {"Keys": [{"pk": {"S": "user-2"}}]}}, "ReturnConsumedCapacity": "TOTAL"}
                """.formatted(tableArn))
            .statusCode(200)
            .body("ConsumedCapacity[0].TableName", equalTo(tableArn));
        ddb("TransactWriteItems", """
                {"TransactItems": [{"Put": {"TableName": "%s", "Item": {"pk": {"S": "user-3"}}}},
                                   {"Put": {"TableName": "%s", "Item": {"pk": {"S": "user-4"}}}}],
                 "ReturnConsumedCapacity": "TOTAL"}
                """.formatted(tableName, tableArn))
            .statusCode(200)
            .body("ConsumedCapacity", hasSize(1))
            .body("ConsumedCapacity[0].TableName", equalTo(tableArn));
        ddb("TransactGetItems", """
                {"TransactItems": [{"Get": {"TableName": "%s", "Key": {"pk": {"S": "user-3"}}}}],
                 "ReturnConsumedCapacity": "TOTAL"}
                """.formatted(tableName))
            .statusCode(200)
            .body("ConsumedCapacity[0].TableName", equalTo(tableName));
    }

    @Test
    void consumedCapacityIgnoresTableArnsInUnknownMembers() {
        String tableName = tableName("ignored-arn");
        String tableArn = createTable(tableName);

        ddb("TransactWriteItems", """
                {"TransactItems": [{"Put": {"TableName": "%s", "Item": {"pk": {"S": "user-1"}}},
                                    "Foo": {"TableName": "%s"}}],
                 "ReturnConsumedCapacity": "TOTAL"}
                """.formatted(tableName, tableArn.replace(":table/", ":nottable/")))
            .statusCode(200)
            .body("ConsumedCapacity[0].TableName", equalTo(tableName));
        ddb("TransactGetItems", """
                {"TransactItems": [{"Get": {"TableName": "%s", "Key": {"pk": {"S": "user-1"}}},
                                    "Foo": {"TableName": "%s"}}],
                 "ReturnConsumedCapacity": "TOTAL"}
                """.formatted(tableName, tableArn))
            .statusCode(200)
            .body("ConsumedCapacity[0].TableName", equalTo(tableName));
        ddb("ExecuteTransaction", """
                {"TransactStatements": [{"Statement": "INSERT INTO \\"%s\\" VALUE {'pk': 'user-2'}"}],
                 "TransactItems": [{"Put": {"TableName": "%s"}}], "ReturnConsumedCapacity": "TOTAL"}
                """.formatted(tableName, tableArn))
            .statusCode(200)
            .body("ConsumedCapacity[0].TableName", equalTo(tableName));
    }

    @Test
    void statementsRefuseANameThatIsNoTableName() {
        String tableName = tableName("partiql-name");
        String tableArn = createTable(tableName);
        ddb("PutItem", "{\"TableName\": \"" + tableName + "\", \"Item\": " + KEY + "}").statusCode(200);

        for (String name : List.of(tableArn, "ab", "a".repeat(256), "ab$cd", "tabl\u00e9")) {
            for (String statement : List.of(
                    "SELECT * FROM \"%s\" WHERE pk = 'a'",
                    "SELECT * FROM \"%s\" WHERE pk = ?",
                    "INSERT INTO \"%s\" VALUE {'pk': 'b'}",
                    "UPDATE \"%s\" SET v = 'x' WHERE pk = 'a'",
                    "DELETE FROM \"%s\" WHERE pk = 'a'")) {
                refusedStatement(statement.formatted(name), STATEMENT_NAME_RULE);
            }
        }
        refusedStatement("INSERT INTO \"\" VALUE {'pk': 'b'}", STATEMENT_NAME_RULE);
        refusedStatement("SELECT * FROM \"" + tableName + "\".\"in$dex\" WHERE pk = 'a'", STATEMENT_NAME_RULE);
        refusedStatement("SELECT * FROM \"" + tableArn + "\" AS x WHERE pk = 'a'", "Aliasing is not supported");
        refusedStatement("SELECT * FROM \"" + tableArn + "\".\"\" WHERE pk = 'a'",
                "Path component cannot be an empty string");

        ddb("Scan", "{\"TableName\": \"" + tableName + "\"}")
            .statusCode(200)
            .body("Items", hasSize(1))
            .body("Items[0].v", nullValue());
    }

    @Test
    void batchesAndTransactionsOfStatementsRefuseATableArn() {
        String tableName = tableName("partiql-batch");
        String tableArn = createTable(tableName);
        String byName = "{\"Statement\": \"SELECT * FROM \\\"" + tableName + "\\\" WHERE pk = 'a'\"}";
        String byArn = byName.replace(tableName, tableArn);

        ddb("BatchExecuteStatement", "{\"Statements\": [" + byName + ", " + byArn + "]}")
            .statusCode(200)
            .body("Responses[0].Error", nullValue())
            .body("Responses[1].Error.Code", equalTo("ValidationError"))
            .body("Responses[1].Error.Message", equalTo(STATEMENT_NAME_RULE));
        refused("ExecuteTransaction", "{\"TransactStatements\": [" + byName.replace(tableName, "absent-table") + ", "
                + byArn + "]}", "Validation failed in TransactStatements[1]: " + STATEMENT_NAME_RULE);
    }

    @Test
    void listStreamsRefusesANameThatIsNoTableName() {
        String tableArn = createTable(tableName("list-streams"));

        for (String name : List.of(tableArn, "", "ab", "a".repeat(256), "ab$cd")) {
            listStreams("\"" + name + "\"")
                .statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo(
                        "TableName must be at least 3 characters long and at most 255 characters long"));
        }
        for (String name : List.of("null", "\"absent-table\"")) {
            listStreams(name).statusCode(200);
        }
    }

    private static ValidatableResponse listStreams(String tableName) {
        return ddbStreams("ListStreams", "{\"TableName\": " + tableName + "}");
    }

    private static void refusedStatement(String statement, String message) {
        executeStatement(statement)
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo(message));
    }

    @Test
    void createTableByArnCreatesTheTableTheArnNames() {
        String tableName = tableName("create-by-arn");
        String tableArn = "arn:aws:dynamodb:us-east-1:000000000000:table/" + tableName;

        assertEquals(tableArn, createTable(tableArn));
        ddb("DescribeTable", """
                {"TableName": "%s"}
                """.formatted(tableName))
            .statusCode(200)
            .body("Table.TableName", equalTo(tableName))
            .body("Table.TableArn", equalTo(tableArn));

        createTableRequest(tableArn)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ResourceInUseException"))
            .body("message", equalTo("Table already exists: " + tableName));

        ddb("DeleteTable", """
                {"TableName": "%s"}
                """.formatted(tableArn))
            .statusCode(200)
            .body("TableDescription.TableName", equalTo(tableName));
    }

    @Test
    void createTableByArnRefusesAnotherRegion() {
        String tableName = tableName("create-elsewhere");

        String elsewhere = "arn:aws:dynamodb:eu-west-1:000000000000:table/" + tableName;

        createTableRequest(elsewhere)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("1 validation error detected: Invalid AWS region in '" + elsewhere + "'"));
        ddb("DescribeTable", """
                {"TableName": "%s"}
                """.formatted(tableName))
            .statusCode(400)
            .body("__type", equalTo("ResourceNotFoundException"));
    }

    @Test
    void controlPlaneCallsRefuseAnotherAccountAheadOfEveryOtherCheckUnlessTheGuideGivesThemCrossAccountSupport() {
        String tableName = tableName("other-account");
        String tableArn = createTable(tableName);
        String streamArn = "arn:aws:kinesis:us-east-1:000000000000:stream/" + tableName;
        List<String> crossAccount = List.of(
                "DescribeTable|",
                "UpdateTable|",
                "UpdateTable|, \"BillingMode\": \"BOGUS\"",
                "DeleteTable|");
        List<String> calls = List.of(
                "CreateTable|, \"BillingMode\": \"PAY_PER_REQUEST\"",
                "DescribeTimeToLive|",
                "UpdateTimeToLive|, \"TimeToLiveSpecification\": {\"Enabled\": true, \"AttributeName\": \"\"}",
                "DescribeContinuousBackups|",
                "UpdateContinuousBackups|, \"PointInTimeRecoverySpecification\": {\"PointInTimeRecoveryEnabled\": true}",
                "DescribeContributorInsights|",
                "UpdateContributorInsights|, \"ContributorInsightsAction\": \"ENABLE\"",
                "ListContributorInsights|",
                "CreateBackup|, \"BackupName\": \"other-account\"",
                "ListBackups|",
                "DescribeKinesisStreamingDestination|",
                "EnableKinesisStreamingDestination|, \"StreamArn\": \"" + streamArn + "\"",
                "DisableKinesisStreamingDestination|, \"StreamArn\": \"" + streamArn + "\"",
                "UpdateKinesisStreamingDestination|, \"StreamArn\": \"" + streamArn + "\", "
                        + "\"UpdateKinesisStreamingConfiguration\": {\"ApproximateCreationDateTimePrecision\": \"MICROSECOND\"}");

        String other = tableArn.replace(":000000000000:", ":111111111111:");
        for (String table : List.of(
                other,
                tableArn.replace(":000000000000:", ":12345:"),
                tableArn.replace(":000000000000:", "::"),
                tableArn.replace(":us-east-1:000000000000:table/", ":eu-west-1:111111111111:dummy/"))) {
            // An account that is not one, and an ARN of another kind, are refused by the calls the guide gives
            // cross-account support too.
            for (String call : table.equals(other) ? calls : Stream.concat(calls.stream(), crossAccount.stream())
                    .toList()) {
                String[] parts = call.split("\\|", 2);
                denied(parts[0], "{\"TableName\": \"" + table + "\"" + parts[1] + "}");
            }
        }
        // Those the guide gives cross-account support look for the table in the account the ARN names, which has none
        // of the name, after the checks of the request.
        String notFound = "Requested resource not found: Table: " + tableName + " not found";
        for (String call : List.of("DescribeTable", "DeleteTable")) {
            txAnswers(call, "{\"TableName\": \"" + other + "\"}", "ResourceNotFoundException", equalTo(notFound));
        }
        txAnswers("UpdateTable", "{\"TableName\": \"" + other + "\"}", "ValidationException",
                startsWith("At least one of ProvisionedThroughput, BillingMode, "));
        refused("UpdateTable", "{\"TableName\": \"" + other + "\", \"BillingMode\": \"BOGUS\"}",
                errors("Value 'BOGUS' at 'billingMode' failed to satisfy constraint: Member must satisfy enum value "
                        + "set: [PROVISIONED, PAY_PER_REQUEST]"));
        ddb("DescribeTable", """
                {"TableName": "%s"}
                """.formatted(tableName))
            .statusCode(200)
            .body("Table.TableStatus", equalTo("ACTIVE"));
    }

    @Test
    void dataPlaneCallsLookForTheTableInTheAccountItsArnNames() {
        String tableName = tableName("data-other-account");
        String other = createTable(tableName).replace(":000000000000:", ":111111111111:");
        String key = ", \"Key\": {\"pk\": {\"S\": \"a\"}}";
        String values = ", \"ExpressionAttributeValues\": {\":v\": {\"S\": \"x\"}}";
        List<String> calls = List.of(
                "GetItem|" + key,
                "GetItem|, \"Key\": {}",
                "PutItem|, \"Item\": {\"pk\": {\"S\": \"a\"}}",
                "PutItem|, \"Item\": {\"nope\": {\"S\": \"x\"}}",
                "UpdateItem|" + key + ", \"UpdateExpression\": \"SET v = :v\"" + values,
                "UpdateItem|" + key + ", \"UpdateExpression\": \"SET pk = :v\"" + values,
                "DeleteItem|" + key,
                "Query|, \"KeyConditionExpression\": \"pk = :v\"" + values,
                "Query|, \"IndexName\": \"nope\", \"KeyConditionExpression\": \"pk = :v\"" + values,
                "Scan|");
        for (String call : calls) {
            String[] parts = call.split("\\|", 2);
            txAnswers(parts[0], "{\"TableName\": \"" + other + "\"" + parts[1] + "}", "ResourceNotFoundException",
                    equalTo("Requested resource not found"));
        }
        String item = "{\"TableName\": \"" + other + "\", \"%s\": {\"pk\": {\"S\": \"a\"}}}";
        for (String[] call : List.of(
                new String[] {"BatchGetItem", "{\"RequestItems\": {\"" + other + "\": {\"Keys\": [{\"pk\": {\"S\": \"a\"}}]}}}"},
                new String[] {"TransactWriteItems", "{\"TransactItems\": [{\"Put\": " + item.formatted("Item") + "}]}"},
                new String[] {"TransactGetItems", "{\"TransactItems\": [{\"Get\": " + item.formatted("Key") + "}]}"})) {
            txAnswers(call[0], call[1], "ResourceNotFoundException", equalTo("Requested resource not found"));
        }
        ddb("Scan", """
                {"TableName": "%s", "Select": "COUNT"}
                """.formatted(tableName))
            .statusCode(200)
            .body("Count", equalTo(0));
    }

    @Test
    void dataPlaneCallsReportAFaultOfTheRequestAheadOfAnotherAccount() {
        String other = createTable(tableName("data-other-account-fault")).replace(":000000000000:", ":111111111111:");
        String key = ", \"Key\": {\"pk\": {\"S\": \"a\"}}";
        for (String[] call : List.of(
                new String[] {"GetItem", key + ", \"ProjectionExpression\": \"a,,b\"",
                        "Invalid ProjectionExpression: Syntax error; token: \",\", near: \",,b\""},
                new String[] {"UpdateItem", key + ", \"UpdateExpression\": \"SET v = :missing\"",
                        "1 validation error detected: Invalid UpdateExpression: An expression attribute value used in "
                                + "expression is not defined; attribute value: :missing"},
                new String[] {"Query", "",
                        "Either the KeyConditions or KeyConditionExpression parameter must be specified in the request."},
                new String[] {"Scan", ", \"Segment\": 1",
                        "The TotalSegments parameter is required but was not present in the request when Segment "
                                + "parameter is present"})) {
            ddb(call[0], "{\"TableName\": \"" + other + "\"" + call[1] + "}")
                .statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo(call[2]));
        }
    }

    @Test
    void batchWriteItemLooksForAnotherAccountsTableAfterTheChecksOfTheRequest() {
        String tableName = tableName("bw-other-account");
        String other = "\"" + createTable(tableName).replace(":000000000000:", ":111111111111:") + "\": ";
        String put = "{\"PutRequest\": {\"Item\": {\"pk\": {\"S\": \"a\"}}}}";

        for (String writes : List.of(put, put + ", " + put, "{\"PutRequest\": {\"Item\": {}}}",
                "{\"PutRequest\": {\"Item\": {\"nope\": {\"S\": \"x\"}}}}")) {
            txAnswers("BatchWriteItem", batchWrite(other + "[" + writes + "]", ""), "ResourceNotFoundException",
                    equalTo("Requested resource not found"));
        }
        refused("BatchWriteItem", batchWrite(other + "[" + put + "]",
                ", \"ReturnConsumedCapacity\": \"BAD\", \"ReturnItemCollectionMetrics\": \"BAD\""),
                errors(CAPACITY_ENUM, METRICS_ENUM));
        refused("BatchWriteItem", batchWrite(other + "[{}]", ""), "Supplied AttributeValue has more than one "
                + "datatypes set, must contain exactly one of the supported datatypes");
        refused("BatchWriteItem", batchWrite(other + "[" + put.replace("\"S\"", "\"N\"") + "]", ""),
                "The parameter cannot be converted to a numeric value: a");
        assertTableEmpty(tableName);
    }

    @Test
    void batchWriteItemChecksNullWritesToAnotherAccountAsItsOwn() {
        String tableName = tableName("bw-null-writes");
        String arn = createTable(tableName).replace(":000000000000:", ":111111111111:");
        String other = "\"" + arn + "\": ";
        String bad = ", \"ReturnConsumedCapacity\": \"BAD\"";

        for (String writes : List.of("null", "[null]")) {
            refused("BatchWriteItem", batchWrite(other + writes, bad), errors(CAPACITY_ENUM));
        }
        refused("BatchWriteItem", batchWrite(other + "[{\"PutRequest\": {\"Item\": null}}]", bad),
                errors("Value null at 'requestItems." + arn + ".member.1.member.putRequest.item' failed to satisfy "
                        + "constraint: Member must not be null", CAPACITY_ENUM));
        refused("BatchWriteItem", batchWrite(other + "[{\"DeleteRequest\": {\"Key\": null}}]", bad),
                errors("Value null at 'requestItems." + arn + ".member.1.member.deleteRequest.key' failed to satisfy "
                        + "constraint: Member must not be null", CAPACITY_ENUM));
    }

    @Test
    void batchWriteItemRefusesTablesOfTwoAccounts() {
        String tableName = tableName("bw-two-accounts");
        String own = createTable(tableName);
        String other = own.replace(":000000000000:", ":111111111111:");
        String second = own.replace(":000000000000:", ":222222222222:");
        String put = "{\"PutRequest\": {\"Item\": {\"pk\": {\"S\": \"a\"}}}}";
        String thirteen = String.join(", ", Collections.nCopies(13, put));
        List<String> bodies = List.of(
                batchWrite("\"" + tableName + "\": [" + put + "], \"" + other + "\": [" + put + "]", ""),
                batchWrite("\"" + other + "\": [" + put + "], \"" + own + "\": [" + put + "]", ""),
                batchWrite("\"" + other + "\": [" + put + "], \"" + second + "\": [" + put + "]", ""),
                batchWrite("\"" + other + "\": [" + thirteen + "], \"" + second + "\": [" + thirteen + "]", ""),
                batchWrite("\"" + other + "\": null, \"" + second + "\": [" + put + "]", ""));
        for (String body : bodies) {
            refused("BatchWriteItem", body, SINGLE_ACCOUNT);
        }
        refused("BatchWriteItem", batchWrite("\"" + tableName + "\": [" + put + "], \"" + other + "\": [" + put + "]",
                ", \"ReturnConsumedCapacity\": \"BAD\""), errors(CAPACITY_ENUM));
        assertTableEmpty(tableName);
    }

    @Test
    void batchGetItemRefusesTablesOfTwoAccountsAfterTheChecksOfTheEntriesBefore() {
        String tableName = tableName("bg-two-accounts");
        String own = createTable(tableName);
        String other = own.replace(":000000000000:", ":111111111111:");
        String second = own.replace(":000000000000:", ":222222222222:");
        String key = "{\"pk\": {\"S\": \"a\"}}";
        String missing = tableName("bg-missing");
        List<String> bodies = List.of(
                batchGet(getEntry(tableName, key, "") + ", " + getEntry(other, key, "")),
                batchGet(getEntry(other, key, "") + ", " + getEntry(second, key, "")),
                batchGet(getEntry(own, key, "") + ", " + getEntry(other, key, "")),
                batchGet(getEntry(tableName, key, ", \"AttributesToGet\": [\"pk\"]") + ", "
                        + getEntry(other, key, ", \"ProjectionExpression\": \"pk\"")),
                batchGet(getEntry(missing, key, "") + ", " + getEntry(other, key, "")),
                batchGet(getEntry(tableName, key, "") + ", " + getEntry(other, "{}", "")),
                batchGet(getEntry(tableName, key, "") + ", " + getEntry(other, key + ", " + key, "")),
                batchGet(getEntry(tableName, key, "") + ", "
                        + getEntry(other, key, ", \"ProjectionExpression\": \"a,,b\"")));
        for (String body : bodies) {
            ddb("BatchGetItem", body)
                .statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo(SINGLE_ACCOUNT));
        }

        ddb("BatchGetItem", "{\"RequestItems\": {" + getEntry(tableName, key, "") + ", " + getEntry(other, key, "")
                + "}, \"ReturnConsumedCapacity\": \"BOGUS\"}")
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("1 validation error detected: Value 'BOGUS' at 'returnConsumedCapacity' "
                    + "failed to satisfy constraint: Member must satisfy enum value set: [INDEXES, TOTAL, NONE]"));
        for (String body : List.of(
                batchGet(getEntry(other, key + ", " + key, "") + ", " + getEntry(tableName, key, "")),
                batchGet(getEntry(tableName, key + ", " + key, "") + ", " + getEntry(other, key, "")))) {
            ddb("BatchGetItem", body)
                .statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("Provided list of item keys contains duplicates"));
        }
    }

    @Test
    void transactionsRefuseTablesOfTwoAccountsAfterTheRequestChecks() {
        String tableName = tableName("tx-two-accounts");
        String own = createTable(tableName);
        String other = own.replace(":000000000000:", ":111111111111:");
        String second = own.replace(":000000000000:", ":222222222222:");
        String malformed = "arn:aws:dynamodb:us-east-1:12345:table/" + tableName;
        String missing = tableName("tx-missing");
        String syntax = "Invalid ConditionExpression: Syntax error; token: \"=\", near: \"= = b\"";

        List<String> writes = List.of(
                transact(txPut(tableName, ""), txPut(other, "")),
                transact(txPut(other, ""), txPut(tableName, "")),
                transact(txPut(other, ""), txPut(second, "")),
                transact(txPut(own, ""), txPut(other, "")),
                transact(txPut(tableName, ", \"ExpressionAttributeValues\": {\":v\": {\"S\": \"x\"}}"),
                        txPut(other, "")),
                transact(txPut(tableName, ""), txPut(tableName, ""), txPut(other, "")),
                transact(txPut(missing, ""), txPut(other, "")),
                transact("{\"Put\": {\"TableName\": \"" + tableName + "\", \"Item\": {\"nope\": {\"S\": \"x\"}}}}",
                        txPut(other, "")));
        for (String body : writes) {
            txAnswers("TransactWriteItems", body, "ValidationException", equalTo(SINGLE_ACCOUNT));
        }
        String key = "{\"pk\": {\"S\": \"a\"}}";
        List<String> reads = List.of(
                transact(txGet(tableName, key, ""), txGet(other, key, "")),
                transact(txGet(tableName, key, ""), txGet(tableName, key, ""), txGet(other, key, "")),
                transact(txGet(tableName, "{}", ""), txGet(other, key, "")));
        for (String body : reads) {
            txAnswers("TransactGetItems", body, "ValidationException", equalTo(SINGLE_ACCOUNT));
        }

        String conditionFault = ", \"ConditionExpression\": \"a = = b\"";
        txAnswers("TransactWriteItems", transact(txPut(tableName, conditionFault), txPut(other, "")),
                "ValidationException", equalTo(syntax));
        txAnswers("TransactWriteItems", transact(txPut(tableName, ""), txPut(other, conditionFault)),
                "ValidationException", equalTo(syntax));
        txAnswers("TransactWriteItems", transact("{\"Update\": {\"TableName\": \"" + tableName
                        + "\", \"Key\": " + key + ", \"UpdateExpression\": \"SET v = :missing\"}}",
                        txPut(other, "")),
                "ValidationException", equalTo("Invalid UpdateExpression: An expression attribute value "
                        + "used in expression is not defined; attribute value: :missing"));
        txAnswers("TransactGetItems", transact(txGet(tableName, key, ", \"ProjectionExpression\": \"a,,b\""),
                        txGet(other, key, "")),
                "ValidationException",
                equalTo("Invalid ProjectionExpression: Syntax error; token: \",\", near: \",,b\""));
        txAnswers("TransactWriteItems", transact(txPut(tableName, ""), txPut(malformed, "")),
                "ValidationException", equalTo("1 validation error detected: Value '" + malformed
                        + "' at 'transactItems.2.member.put.tableName' failed to satisfy constraint: "
                        + "Invalid subscriber ID"));
        assertTableEmpty(tableName);
    }

    private static void txAnswers(String action, String body, String type, Matcher<String> message) {
        ddb(action, body)
            .statusCode(400)
            .body("__type", equalTo(type))
            .body("message", message);
    }

    private static String batchWrite(String tables, String extra) {
        return "{\"RequestItems\": {" + tables + "}" + extra + "}";
    }

    private static String batchGet(String entries) {
        return "{\"RequestItems\": {" + entries + "}}";
    }

    private static String getEntry(String table, String keys, String extra) {
        return "\"" + table + "\": {\"Keys\": [" + keys + "]" + extra + "}";
    }

    private static String transact(String... items) {
        return "{\"TransactItems\": [" + String.join(", ", items) + "]}";
    }

    private static String txPut(String table, String extra) {
        return "{\"Put\": {\"TableName\": \"" + table + "\", \"Item\": {\"pk\": {\"S\": \"a\"}}" + extra + "}}";
    }

    private static String txGet(String table, String key, String extra) {
        return "{\"Get\": {\"TableName\": \"" + table + "\", \"Key\": " + key + extra + "}}";
    }

    private static void assertTableEmpty(String tableName) {
        ddb("Scan", """
                {"TableName": "%s", "Select": "COUNT"}
                """.formatted(tableName))
            .statusCode(200)
            .body("Count", equalTo(0));
    }

    @Test
    void controlPlaneCallsRefuseAnotherRegionsArnAndLeaveTheTable() {
        String tableName = tableName("other-region");
        String elsewhere = createTable(tableName).replace(":us-east-1:", ":us-west-2:");
        String message = "1 validation error detected: Invalid AWS region in '" + elsewhere + "'";
        Map<String, String> otherMembers = Map.of(
                "DescribeTable", "",
                "UpdateTable", ", \"BillingMode\": \"PAY_PER_REQUEST\"",
                "DescribeTimeToLive", "",
                "UpdateTimeToLive", ", \"TimeToLiveSpecification\": {\"Enabled\": true, \"AttributeName\": \"ttl\"}",
                "DescribeContinuousBackups", "",
                "CreateBackup", ", \"BackupName\": \"other-region\"",
                "ListBackups", "",
                "DeleteTable", "");

        for (Map.Entry<String, String> call : otherMembers.entrySet()) {
            ddb(call.getKey(), "{\"TableName\": \"" + elsewhere + "\"" + call.getValue() + "}")
                .statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo(message));
        }
        ddb("DescribeTable", """
                {"TableName": "%s"}
                """.formatted(tableName))
            .statusCode(200)
            .body("Table.TableStatus", equalTo("ACTIVE"));
    }

    @Test
    void tableArnChecksComeBeforeTheOtherChecksOfTheCall() {
        String tableName = tableName("arn-first");
        String tableArn = createTable(tableName);
        String shortName = "arn:aws:dynamodb:us-east-1:000000000000:table/ab";

        ddb("UpdateTable", "{\"TableName\": \"" + shortName + "\", \"BillingMode\": \"BAD\"}")
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("1 validation error detected: Value '" + shortName
                    + "' at 'tableName' failed to satisfy constraint: "
                    + "Table name of ARN must have length greater than or equal to 3"));
        String elsewhere = tableArn.replace(":us-east-1:", ":us-west-2:");
        ddb("UpdateTimeToLive", "{\"TableName\": \"" + elsewhere + "\"}")
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("1 validation error detected: Invalid AWS region in '" + elsewhere + "'"));
    }

    @Test
    void tableArnFormatIsRefusedAheadOfAnotherAccount() {
        String malformed = "arn::dynamodb:us-east-1:111111111111:table/x";
        ddb("DescribeTable", "{\"TableName\": \"" + malformed + "\"}")
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo(arnFormatMessage(malformed)));

        ddb("DescribeTable", "{\"TableName\": \"arn:aws:dynamodb:us-east-1:111111111111:tablex\"}")
            .statusCode(400)
            .body("__type", equalTo("AccessDeniedException"))
            .body("message", equalTo("Access is denied"));
    }

    private static String arnFormatMessage(String arn) {
        return "1 validation error detected: Value '" + arn + "' at 'tableName' failed to satisfy constraint: "
                + DynamoDbTableNamesTest.ARN_FORMAT_CONSTRAINT;
    }

    @Test
    void itemCallsNameAFaultyTableArnAsAConstraintOnTableName() {
        String tableName = tableName("item-arn-fault");
        String elsewhere = createTable(tableName).replace(":us-east-1:", ":us-west-2:");
        String values = ", \"ExpressionAttributeValues\": {\":v\": {\"S\": \"x\"}}";
        Map<String, String> calls = Map.of(
                "GetItem", ", \"Key\": " + KEY,
                "PutItem", ", \"Item\": " + KEY,
                "UpdateItem", ", \"Key\": " + KEY + ", \"UpdateExpression\": \"SET v = :v\"" + values,
                "DeleteItem", ", \"Key\": " + KEY,
                "Query", ", \"KeyConditionExpression\": \"pk = :v\"" + values,
                "Scan", "");
        for (Map.Entry<String, String> call : calls.entrySet()) {
            refused(call.getKey(), "{\"TableName\": \"" + elsewhere + "\"" + call.getValue() + "}",
                    errors(regionFault(elsewhere, "tableName")));
        }

        Map<String, String> writes = Map.of(
                "put", txPut(elsewhere, ""),
                "update", txOperation("Update", elsewhere, ", \"UpdateExpression\": \"SET v = :v\"" + values),
                "delete", txOperation("Delete", elsewhere, ""),
                "conditionCheck", txOperation("ConditionCheck", elsewhere,
                        ", \"ConditionExpression\": \"attribute_exists(pk)\""));
        for (Map.Entry<String, String> write : writes.entrySet()) {
            refused("TransactWriteItems", transact(txPut(tableName, ""), write.getValue()),
                    errors(regionFault(elsewhere, "transactItems.2.member." + write.getKey() + ".tableName")));
        }
        refused("TransactGetItems", transact(txGet(tableName, KEY, ""), txGet(elsewhere, KEY, "")),
                errors(regionFault(elsewhere, "transactItems.2.member.get.tableName")));
        assertTableEmpty(tableName);
    }

    @Test
    void aFaultyTableArnIsListedFirstBesideAFaultOfAnEnum() {
        String tableName = tableName("item-arn-first");
        String elsewhere = createTable(tableName).replace(":us-east-1:", ":us-west-2:");
        String arnFault = regionFault(elsewhere, "tableName");
        String capacity = ", \"ReturnConsumedCapacity\": \"BAD\"";
        Map<String, String> calls = Map.of(
                "PutItem", ", \"Item\": " + KEY,
                "DeleteItem", ", \"Key\": " + KEY,
                "GetItem", ", \"Key\": " + KEY,
                "Query", ", \"KeyConditionExpression\": \"pk = :v\", \"ExpressionAttributeValues\": "
                        + "{\":v\": {\"S\": \"x\"}}",
                "Scan", "");
        for (Map.Entry<String, String> call : calls.entrySet()) {
            refused(call.getKey(), "{\"TableName\": \"" + elsewhere + "\"" + call.getValue() + capacity + "}",
                    errors(arnFault, CAPACITY_ENUM));
        }
        refused("TransactGetItems", "{\"TransactItems\": [" + txGet(elsewhere, KEY, "") + "]" + capacity + "}",
                errors(regionFault(elsewhere, "transactItems.1.member.get.tableName"), CAPACITY_ENUM));
        refused("TransactWriteItems", "{\"TransactItems\": [" + txPut(elsewhere, "")
                        + "], \"ReturnItemCollectionMetrics\": \"BAD\"}",
                errors(regionFault(elsewhere, "transactItems.1.member.put.tableName"), METRICS_ENUM));
        refused("TransactWriteItems", transact(txPut(elsewhere, ""), txOperation("Delete", elsewhere, "")),
                errors(regionFault(elsewhere, "transactItems.1.member.put.tableName"),
                        regionFault(elsewhere, "transactItems.2.member.delete.tableName")));
        refused("TransactWriteItems", transact(txPut("ab", ""), txPut(elsewhere, "")),
                errors("Value 'ab' at 'transactItems.1.member.put.tableName' failed to satisfy constraint: "
                                + "Member must have length greater than or equal to 3",
                        regionFault(elsewhere, "transactItems.2.member.put.tableName")));
        assertTableEmpty(tableName);
    }

    @Test
    void aFaultyTableArnIsTheOnlyErrorBesideAFaultOfAnotherKind() {
        String tableName = tableName("item-arn-alone");
        String elsewhere = createTable(tableName).replace(":us-east-1:", ":us-west-2:");
        String arnFault = errors(regionFault(elsewhere, "tableName"));
        String table = "{\"TableName\": \"" + elsewhere + "\"";
        refused("UpdateItem", table + ", \"Key\": " + KEY + ", \"UpdateExpression\": \"SET v = :v\", "
                + "\"ExpressionAttributeValues\": {\":v\": {\"S\": \"x\"}}, "
                + "\"ReturnConsumedCapacity\": \"BAD\"}", arnFault);
        refused("GetItem", table + ", \"Key\": " + KEY + ", \"ProjectionExpression\": \"a,,b\"}", arnFault);
        refused("GetItem", table + ", \"Key\": " + KEY + ", \"AttributesToGet\": [\"pk\"], "
                + "\"ProjectionExpression\": \"pk\"}", arnFault);
        refused("Query", table + ", \"Select\": \"BAD\"}", arnFault);
        refused("Query", table + "}", arnFault);
        refused("Scan", table + ", \"Select\": \"BAD\"}", arnFault);
        refused("Scan", table + ", \"Segment\": 1}", arnFault);
        refused("PutItem", table + ", \"Item\": " + KEY + ", \"ConditionExpression\": \"a = = b\"}", arnFault);
        String txFault = errors(regionFault(elsewhere, "transactItems.1.member.put.tableName"));
        refused("TransactWriteItems", transact(txPut(elsewhere, ", \"ReturnValuesOnConditionCheckFailure\": \"BAD\"")),
                txFault);
        refused("TransactWriteItems", transact(txPut(elsewhere, ", \"ConditionExpression\": \"a = = b\"")), txFault);
        assertTableEmpty(tableName);
    }

    @Test
    void anotherFaultOfTheRequestIsAnsweredAheadOfAFaultyTableArn() {
        String tableName = tableName("item-arn-loses");
        String elsewhere = createTable(tableName).replace(":us-east-1:", ":us-west-2:");
        String table = "{\"TableName\": \"" + elsewhere + "\"";
        String limit = errors("Value at 'Limit' failed to satisfy constraint: "
                + "Member must have value greater than or equal to 1");
        refused("Query", table + ", \"Limit\": 0}", limit);
        refused("Scan", table + ", \"Limit\": 0}", limit);
        refused("PutItem", table + "}",
                errors("Value null at 'item' failed to satisfy constraint: Member must not be null"));
        refused("TransactGetItems", "{\"TransactItems\": [{\"Get\": {\"TableName\": \"" + elsewhere + "\"}}]}",
                errors("Value null at 'transactItems.1.member.get.key' failed to satisfy constraint: "
                        + "Member must not be null"));
        refused("TransactWriteItems", "{\"TransactItems\": [" + txPut(elsewhere, "") + "], "
                        + "\"ClientRequestToken\": \"" + "t".repeat(37) + "\"}",
                errors("Value at 'ClientRequestToken' failed to satisfy constraint: "
                        + "Member must have length less than or equal to 36"));
        assertTableEmpty(tableName);
    }

    @Test
    void itemCallsRefuseAnInvalidSubscriberOfATableArn() {
        String tableName = tableName("item-arn-subscriber");
        String malformed = createTable(tableName).replace(":000000000000:", ":12345:");
        refused("GetItem", "{\"TableName\": \"" + malformed + "\", \"Key\": " + KEY + "}",
                errors("Value '" + malformed + "' at 'tableName' failed to satisfy constraint: "
                        + "Invalid subscriber ID"));
    }

    @Test
    void getItemWithoutKeyListsTheTableNameFaultThenTheMissingKey() {
        String tableName = tableName("get-nokey");
        String own = createTable(tableName);
        String elsewhere = own.replace(":us-east-1:", ":us-west-2:");
        String emptyRegion = own.replace(":us-east-1:", "::");
        String partition = own.replace("arn:aws:", "arn:aws-nowhere:");
        String dummy = own.replace(":table/", ":dummy/");
        String malformed = own.replace(":table/", ":table");
        String shortName = own.substring(0, own.indexOf(":table/")) + ":table/ab";
        Map<String, String> faults = Map.of(
                elsewhere, invalid("AWS region", elsewhere),
                emptyRegion, invalid("AWS region", emptyRegion),
                partition, invalid("AWS partition", partition),
                dummy, invalid("resource type", dummy),
                malformed, formatFault(malformed, "tableName"),
                shortName, constraintFault(shortName, "tableName",
                        "Table name of ARN must have length greater than or equal to 3"));
        for (Map.Entry<String, String> fault : faults.entrySet()) {
            refused("GetItem", "{\"TableName\": \"" + fault.getKey() + "\"}", errors(fault.getValue(), KEY_NULL));
        }
        String regionFault = invalid("AWS region", elsewhere);
        refused("GetItem", "{\"TableName\": \"" + elsewhere + "\", \"ReturnConsumedCapacity\": \"BAD\"}",
                errors(regionFault, KEY_NULL, CAPACITY_ENUM));
        refused("GetItem", "{\"TableName\": \"" + elsewhere + "\", \"ProjectionExpression\": \"a,,b\"}",
                errors(regionFault, KEY_NULL));
        refused("GetItem", "{\"TableName\": \"" + elsewhere + "\", \"AttributesToGet\": [\"a\"], "
                + "\"ProjectionExpression\": \"b\"}", errors(regionFault, KEY_NULL));
        refused("GetItem", "{\"TableName\": \"" + own + "\"}", errors(KEY_NULL));

        String length = "Member must have length greater than or equal to 3";
        String pattern = "Member must satisfy regular expression pattern: [a-zA-Z0-9_.-]+";
        Map<String, String[]> names = Map.of(
                "ab", new String[] {length},
                "a!", new String[] {length, pattern},
                "", new String[] {length, pattern},
                "abc!", new String[] {pattern});
        for (Map.Entry<String, String[]> name : names.entrySet()) {
            List<String> violations = new ArrayList<>();
            for (String rule : name.getValue()) {
                violations.add(constraintFault(name.getKey(), "tableName", rule));
            }
            violations.add(KEY_NULL);
            refused("GetItem", "{\"TableName\": \"" + name.getKey() + "\"}", errors(violations.toArray(new String[0])));
        }
        refused("GetItem", "{}", errors("Value null at 'tableName' failed to satisfy constraint: "
                + "Member must not be null", KEY_NULL));
        assertTableEmpty(tableName);
    }

    @Test
    void theOlderValidatorRefusesAnAccountThatIsNotOneFirst() {
        String tableName = tableName("older-account");
        String own = createTable(tableName);
        String subscriber = own.replace(":000000000000:", ":12345:");
        String other = own.replace(":000000000000:", ":111111111111:");
        for (String table : List.of(subscriber, subscriber.replace(":table/", ":table"))) {
            denied("GetItem", "{\"TableName\": \"" + table + "\"}");
        }
        denied("PutItem", "{\"TableName\": \"" + subscriber.replace(":table/", ":table") + "\"}");
        denied("GetItem", "{\"TableName\": \"" + subscriber + "\", \"ReturnConsumedCapacity\": \"BAD\"}");
        denied("TransactWriteItems", transact("{\"Put\": {\"TableName\": \"" + subscriber + "\"}}"));
        for (String extra : List.of("", ", \"ReturnConsumedCapacity\": \"BAD\"")) {
            for (Map.Entry<String, String> call : oddCalls(subscriber, extra).entrySet()) {
                denied(call.getKey(), call.getValue());
            }
        }
        // Another account's table is looked for in that account, after the checks of the request.
        String elsewhere = other.replace(":us-east-1:", ":us-west-2:");
        refused("GetItem", "{\"TableName\": \"" + other + "\"}", errors(KEY_NULL));
        refused("GetItem", "{\"TableName\": \"" + elsewhere + "\"}",
                errors(invalid("AWS region", elsewhere), KEY_NULL));
        refused("PutItem", "{\"TableName\": \"" + other + "\"}",
                errors("Value null at 'item' failed to satisfy constraint: Member must not be null"));
        refused("DeleteItem", "{\"TableName\": \"" + other + "\"}", errors(KEY_NULL));
        refused("UpdateItem", "{\"TableName\": \"" + other + "\"}", errors(KEY_NULL));
        refused("TransactGetItems", transact("{\"Get\": {\"TableName\": \"" + other + "\"}}"),
                errors("Value null at 'transactItems.1.member.get.key' failed to satisfy constraint: Member must not "
                        + "be null"));
        for (Map.Entry<String, String> call : oddCalls(other, "").entrySet()) {
            txAnswers(call.getKey(), call.getValue(), "ResourceNotFoundException",
                    equalTo("Requested resource not found"));
        }
        for (Map.Entry<String, String> call : oddCalls(other, ", \"ReturnConsumedCapacity\": \"BAD\"").entrySet()) {
            refused(call.getKey(), call.getValue(), errors(CAPACITY_ENUM));
        }
        refused("PutItem", "{\"TableName\": \"" + subscriber.replace("arn:aws:", "arn::") + "\"}",
                errors("Value null at 'item' failed to satisfy constraint: Member must not be null"));
        assertTableEmpty(tableName);
    }

    @Test
    void anUnknownAttributeValueMemberMakesEveryItemCallAnswerTheTableArnFaultAlone() {
        String tableName = tableName("odd-arn");
        String own = createTable(tableName);
        String elsewhere = own.replace(":us-east-1:", ":us-west-2:");
        String regionFault = errors(invalid("AWS region", elsewhere));
        for (Map.Entry<String, String> call : oddCalls(elsewhere, "").entrySet()) {
            refused(call.getKey(), call.getValue(), regionFault);
        }
        String values = ", \"ExpressionAttributeValues\": {\":v\": {\"S\": \"x\"}}";
        String query = "{\"TableName\": \"" + elsewhere + "\", \"KeyConditionExpression\": \"pk = :v\"";
        String filter = ", \"AttributeValueList\": [{\"S\": \"x\", \"X\": \"y\"}]";
        for (String body : List.of(
                query + values + ", \"ExclusiveStartKey\": " + ODD + "}",
                query + ", \"KeyConditions\": {\"pk\": {\"ComparisonOperator\": \"EQ\"" + filter + "}}}",
                query + values + ", \"QueryFilter\": {\"a\": {\"ComparisonOperator\": \"EQ\"" + filter + "}}}")) {
            refused("Query", body, regionFault);
        }
        refused("Scan", "{\"TableName\": \"" + elsewhere + "\", \"ScanFilter\": {\"a\": "
                + "{\"ComparisonOperator\": \"EQ\"" + filter + "}}}", regionFault);
        refused("Query", oddCalls(elsewhere, ", \"Segment\": -1, \"TotalSegments\": 0").get("Query"), regionFault);
        String newerRegionFault = errors(regionFault(elsewhere, "tableName"));
        refused("Query", query + values + ", \"ScanFilter\": {\"a\": {\"ComparisonOperator\": \"EQ\"" + filter + "}}}",
                newerRegionFault);
        for (String member : List.of("KeyConditions", "QueryFilter")) {
            refused("Scan", "{\"TableName\": \"" + elsewhere + "\", \"" + member + "\": {\"pk\": "
                    + "{\"ComparisonOperator\": \"EQ\"" + filter + "}}}", newerRegionFault);
        }
        String oddValues = ", \"ExpressionAttributeValues\": {\":v\": " + ODD_VALUE + "}";
        refused("GetItem", "{\"TableName\": \"" + elsewhere + "\", \"Key\": " + KEY + oddValues + "}",
                newerRegionFault);
        refused("TransactGetItems", transact(txGet(elsewhere, KEY, oddValues)),
                errors(regionFault(elsewhere, "transactItems.1.member.get.tableName")));
        refused("TransactWriteItems", transact(txPut(elsewhere, ", \"Key\": " + ODD)),
                errors(regionFault(elsewhere, "transactItems.1.member.put.tableName")));
        refused("TransactWriteItems", transact(txOperation("Delete", elsewhere, ", \"Item\": " + ODD)),
                errors(regionFault(elsewhere, "transactItems.1.member.delete.tableName")));

        String emptyRegion = own.replace(":us-east-1:", "::");
        String dummy = own.replace(":table/", ":dummy/");
        String partition = own.replace("arn:aws:", "arn:aws-nowhere:");
        for (String action : List.of("PutItem", "DeleteItem")) {
            refused(action, oddCalls(emptyRegion, "").get(action), errors(invalid("AWS region", emptyRegion)));
            refused(action, oddCalls(partition, "").get(action), errors(invalid("AWS partition", partition)));
            refused(action, oddCalls(dummy, "").get(action), errors(invalid("resource type", dummy)));
        }
        refused("GetItem", "{\"TableName\": \"" + elsewhere + "\", \"Key\": " + ODD
                + ", \"ReturnConsumedCapacity\": \"BAD\"}", errors(invalid("AWS region", elsewhere), CAPACITY_ENUM));

        String malformed = own.replace(":table/", ":table");
        String shortName = own.substring(0, own.indexOf(":table/")) + ":table/ab";
        String shortFault = "Table name of ARN must have length greater than or equal to 3";
        for (Map.Entry<String, String> call : oddCalls(malformed, "").entrySet()) {
            refused(call.getKey(), call.getValue(),
                    errors(formatFault(malformed, tableNameMember(call.getKey()))));
        }
        for (Map.Entry<String, String> call : oddCalls(shortName, "").entrySet()) {
            refused(call.getKey(), call.getValue(),
                    errors(constraintFault(shortName, tableNameMember(call.getKey()), shortFault)));
        }
        refused("GetItem", "{\"TableName\": \"ab\", \"Key\": " + ODD + "}", errors(constraintFault("ab", "tableName",
                "Member must have length greater than or equal to 3")));

        refused("TransactWriteItems", transact(txPut(tableName, ""), txOddPut(elsewhere)), regionFault);
        refused("TransactWriteItems", transact(txPut(elsewhere, ""), txOddPut(dummy)),
                errors(invalid("AWS region", elsewhere), invalid("resource type", dummy)));
        assertTableEmpty(tableName);
    }

    @Test
    void anUnknownAttributeValueMemberMakesATransactionCheckItsExpressionsBeforeItsItem() {
        String tableName = tableName("odd-tx-order");
        createTable(tableName);
        String condition = ", \"ConditionExpression\": \"a = = b\"}}";
        String syntax = "Invalid ConditionExpression: Syntax error; token: \"=\", near: \"= = b\"";
        for (String attribute : List.of("\"n\": {\"N\": \"abc\"}", "\"\": {\"S\": \"x\"}")) {
            refused("TransactWriteItems", transact("{\"Put\": {\"TableName\": \"" + tableName + "\", \"Item\": "
                    + "{\"pk\": " + ODD_VALUE + ", " + attribute + "}" + condition), syntax);
        }
        refused("TransactWriteItems", transact("{\"Put\": {\"TableName\": \"" + tableName + "\", \"Item\": "
                + "{\"pk\": {\"S\": \"x\"}, \"n\": {\"N\": \"abc\"}}" + condition),
                "The parameter cannot be converted to a numeric value: abc");
        assertTableEmpty(tableName);
    }

    @Test
    void anUnknownAttributeValueMemberLeavesOtherFaultsToAnswerFirstAndAlone() {
        String tableName = tableName("odd-arn-first");
        String elsewhere = createTable(tableName).replace(":us-east-1:", ":us-west-2:");
        String select = "Value 'BAD' at 'select' failed to satisfy constraint: Member must satisfy enum value set: "
                + "[SPECIFIC_ATTRIBUTES, COUNT, ALL_ATTRIBUTES, ALL_PROJECTED_ATTRIBUTES]";
        String limit = "Value '0' at 'limit' failed to satisfy constraint: "
                + "Member must have value greater than or equal to 1";
        String segments = "Value '0' at 'totalSegments' failed to satisfy constraint: "
                + "Member must have value greater than or equal to 1";
        String segment = "Value '-1' at 'segment' failed to satisfy constraint: "
                + "Member must have value greater than or equal to 0";
        String capacity = ", \"ReturnConsumedCapacity\": \"BAD\"";

        refused("Query", oddCalls(elsewhere, ", \"Select\": \"BAD\"").get("Query"), errors(select));
        refused("Query", oddCalls(elsewhere, ", \"Limit\": 0").get("Query"), errors(limit));
        refused("Query", oddCalls(elsewhere, ", \"Limit\": 0, \"Select\": \"BAD\"" + capacity).get("Query"),
                errors(select, CAPACITY_ENUM, limit));
        refused("Scan", oddCalls(elsewhere, ", \"Select\": \"BAD\"").get("Scan"), errors(select));
        refused("Scan", oddCalls(elsewhere, ", \"Limit\": 0").get("Scan"), errors(limit));
        refused("Scan", oddCalls(elsewhere, ", \"Segment\": -1, \"TotalSegments\": 0").get("Scan"),
                errors(segments, segment));
        refused("Scan", oddCalls(elsewhere, ", \"Segment\": -1, \"TotalSegments\": 0, \"Limit\": 0, "
                + "\"Select\": \"BAD\"" + capacity).get("Scan"),
                errors(select, segments, CAPACITY_ENUM, segment, limit));
        for (Map.Entry<String, String> call : oddCalls(elsewhere, capacity).entrySet()) {
            if (!"GetItem".equals(call.getKey())) {
                refused(call.getKey(), call.getValue(), errors(CAPACITY_ENUM));
            }
        }
        refused("TransactWriteItems", oddCalls(elsewhere, ", \"ClientRequestToken\": \"" + "t".repeat(37) + "\"")
                .get("TransactWriteItems"), errors("Value '" + "t".repeat(37) + "' at 'clientRequestToken' failed to "
                + "satisfy constraint: Member must have length less than or equal to 36"));
        refused("TransactWriteItems", transact(txOddPut(elsewhere), "{}"),
                "Invalid Request: TransactWriteRequest should contain Delete or Put or Update request");
        assertTableEmpty(tableName);
    }

    private static Map<String, String> oddCalls(String table, String extra) {
        String name = "{\"TableName\": \"" + table + "\"";
        String values = ", \"ExpressionAttributeValues\": {\":v\": " + ODD_VALUE + "}";
        return Map.of(
                "GetItem", name + ", \"Key\": " + ODD + extra + "}",
                "PutItem", name + ", \"Item\": " + ODD + extra + "}",
                "DeleteItem", name + ", \"Key\": " + ODD + extra + "}",
                "UpdateItem", name + ", \"Key\": " + ODD + extra + "}",
                "Query", name + ", \"KeyConditionExpression\": \"pk = :v\"" + values + extra + "}",
                "Scan", name + ", \"FilterExpression\": \"a = :v\"" + values + extra + "}",
                "TransactGetItems", "{\"TransactItems\": [{\"Get\": {\"TableName\": \"" + table + "\", \"Key\": "
                        + ODD + "}}]" + extra + "}",
                "TransactWriteItems", "{\"TransactItems\": [" + txOddPut(table) + "]" + extra + "}");
    }

    private static String txOddPut(String table) {
        return "{\"Put\": {\"TableName\": \"" + table + "\", \"Item\": " + ODD + "}}";
    }

    private static String tableNameMember(String action) {
        return switch (action) {
            case "TransactGetItems" -> "transactItems.1.member.get.tableName";
            case "TransactWriteItems" -> "transactItems.1.member.put.tableName";
            default -> "tableName";
        };
    }

    private static String invalid(String segment, String arn) {
        return "Invalid " + segment + " in '" + arn + "'";
    }

    private static String formatFault(String arn, String member) {
        return constraintFault(arn, member, DynamoDbTableNamesTest.ARN_FORMAT_CONSTRAINT);
    }

    private static String constraintFault(String value, String member, String constraint) {
        return "Value '" + value + "' at '" + member + "' failed to satisfy constraint: " + constraint;
    }

    private static void denied(String action, String body) {
        txAnswers(action, body, "AccessDeniedException", equalTo("Access is denied"));
    }

    private static void refused(String action, String body, String message) {
        txAnswers(action, body, "ValidationException", equalTo(message));
    }

    private static String regionFault(String arn, String member) {
        return "Value '" + arn + "' at '" + member + "' failed to satisfy constraint: Invalid AWS region";
    }

    private static String errors(String... violations) {
        return violations.length + (violations.length == 1 ? " validation error detected: "
                : " validation errors detected: ") + String.join("; ", violations);
    }

    private static String txOperation(String operation, String table, String extra) {
        return "{\"" + operation + "\": {\"TableName\": \"" + table + "\", \"Key\": " + KEY + extra + "}}";
    }

    @Test
    void createTableByArnOfAnotherAccountCreatesNothing() {
        String tableName = tableName("create-other-account");

        createTableRequest("arn:aws:dynamodb:us-east-1:111111111111:table/" + tableName)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("AccessDeniedException"))
            .body("message", equalTo("Access is denied"));
        ddb("DescribeTable", """
                {"TableName": "%s"}
                """.formatted(tableName))
            .statusCode(400)
            .body("__type", equalTo("ResourceNotFoundException"));
    }

    @Test
    void createTableByArnRefusesAnotherPartition() {
        String tableName = tableName("create-partition");
        String chinaArn = "arn:aws-cn:dynamodb:us-east-1:000000000000:table/" + tableName;

        createTableRequest(chinaArn)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("1 validation error detected: Invalid AWS partition in '" + chinaArn + "'"));
        createTableRequest("arn::dynamodb:us-east-1:000000000000:table/" + tableName)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"));
        ddb("DescribeTable", """
                {"TableName": "%s"}
                """.formatted(tableName))
            .statusCode(400)
            .body("__type", equalTo("ResourceNotFoundException"));
    }

    @Test
    void updateTableStreamToggleUsesCanonicalNameWhenCalledViaArn() {
        String tableName = tableName("update-stream");
        String tableArn = createTable(tableName);

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "StreamSpecification": {
                        "StreamEnabled": true,
                        "StreamViewType": "NEW_AND_OLD_IMAGES"
                    }
                }
                """.formatted(tableArn))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("TableDescription.TableName", equalTo(tableName))
            .body("TableDescription.StreamSpecification.StreamEnabled", equalTo(true));

        // Describe via short name must still see the stream state (i.e. state was
        // keyed under the canonical name, not the ARN used on UpdateTable).
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DescribeTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "%s"}
                """.formatted(tableName))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Table.StreamSpecification.StreamEnabled", equalTo(true))
            .body("Table.LatestStreamArn", containsString(":table/" + tableName + "/stream/"));
    }

    private static String createTable(String tableName) {
        return createTable(tableName, null);
    }

    private static String createTable(String tableName, String authorization) {
        RequestSpecification request = createTableRequest(tableName);
        if (authorization != null) {
            request.header("Authorization", authorization)
                    .header("X-Amz-Date", "20260215T120000Z")
                    .header("X-Amz-Security-Token", "session-token");
        }

        return request
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract()
            .jsonPath()
            .getString("TableDescription.TableArn");
    }

    private static RequestSpecification createTableRequest(String tableName) {
        return given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                    "BillingMode": "PAY_PER_REQUEST"
                }
                """.formatted(tableName));
    }

    private static String createKinesisStream(String streamName) {
        given()
            .header("X-Amz-Target", "Kinesis_20131202.CreateStream")
            .contentType(KINESIS_CONTENT_TYPE)
            .body("""
                {"StreamName": "%s", "ShardCount": 1}
                """.formatted(streamName))
        .when()
            .post("/")
        .then()
            .statusCode(200);

        return given()
            .header("X-Amz-Target", "Kinesis_20131202.DescribeStreamSummary")
            .contentType(KINESIS_CONTENT_TYPE)
            .body("""
                {"StreamName": "%s"}
                """.formatted(streamName))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract()
            .jsonPath()
            .getString("StreamDescriptionSummary.StreamARN");
    }

    private static String tableName(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
    }
}
