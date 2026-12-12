package io.floci.aws.services.dynamodb;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static io.floci.aws.testing.DynamoDbRequests.ddb;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class DynamoDbTableArnIntegrationTest {

    private static final String DYNAMODB_CONTENT_TYPE = "application/x-amz-json-1.0";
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
            .body("message", containsString("does not match request region"));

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
            .body("message", containsString("does not accept index or stream ARNs"));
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

        createTableRequest("arn:aws:dynamodb:eu-west-1:000000000000:table/" + tableName)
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
    void controlPlaneCallsRefuseAnotherAccountAheadOfEveryOtherCheck() {
        String tableName = tableName("other-account");
        String tableArn = createTable(tableName);
        String streamArn = "arn:aws:kinesis:us-east-1:000000000000:stream/" + tableName;
        List<String> calls = List.of(
                "CreateTable|, \"BillingMode\": \"PAY_PER_REQUEST\"",
                "DescribeTable|",
                "UpdateTable|",
                "UpdateTable|, \"BillingMode\": \"BOGUS\"",
                "DeleteTable|",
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

        for (String other : List.of(
                tableArn.replace(":000000000000:", ":111111111111:"),
                tableArn.replace(":000000000000:", ":12345:"),
                tableArn.replace(":000000000000:", "::"),
                tableArn.replace(":us-east-1:000000000000:table/", ":eu-west-1:111111111111:dummy/"))) {
            for (String call : calls) {
                String[] parts = call.split("\\|", 2);
                ddb(parts[0], "{\"TableName\": \"" + other + "\"" + parts[1] + "}")
                    .statusCode(400)
                    .body("__type", equalTo("AccessDeniedException"))
                    .body("message", equalTo("Access is denied"));
            }
        }
        ddb("DescribeTable", """
                {"TableName": "%s"}
                """.formatted(tableName))
            .statusCode(200)
            .body("Table.TableStatus", equalTo("ACTIVE"));
    }

    @Test
    void dataPlaneCallsRefuseAnotherAccountAtTheTableLookup() {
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
            ddb(parts[0], "{\"TableName\": \"" + other + "\"" + parts[1] + "}")
                .statusCode(400)
                .body("__type", equalTo("AccessDeniedException"))
                .body("message", equalTo("The caller is not authorized to access the specified resource."));
        }
        String item = "{\"TableName\": \"" + other + "\", \"%s\": {\"pk\": {\"S\": \"a\"}}}";
        for (String[] call : List.of(
                new String[] {"BatchGetItem", "{\"RequestItems\": {\"" + other + "\": {\"Keys\": [{\"pk\": {\"S\": \"a\"}}]}}}"},
                new String[] {"TransactWriteItems", "{\"TransactItems\": [{\"Put\": " + item.formatted("Item") + "}]}"},
                new String[] {"TransactGetItems", "{\"TransactItems\": [{\"Get\": " + item.formatted("Key") + "}]}"})) {
            ddb(call[0], call[1])
                .statusCode(400)
                .body("__type", equalTo("AccessDeniedException"))
                .body("message", equalTo("The caller is not authorized to access the specified resource."));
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
