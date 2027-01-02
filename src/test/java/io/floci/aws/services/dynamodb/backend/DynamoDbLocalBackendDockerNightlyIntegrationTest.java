package io.floci.aws.services.dynamodb.backend;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.dynamodb.DynamoDbFacade;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Scope;
import io.floci.aws.services.dynamodb.backend.DynamoDbStreamReader.CheckpointLifetime;
import io.floci.aws.services.dynamodb.backend.DynamoDbStreamReader.Cursor;
import io.floci.aws.services.dynamodb.backend.DynamoDbStreamReader.Position;
import io.floci.aws.services.dynamodb.backend.DynamoDbStreamReader.RecordsPage;
import io.floci.aws.services.dynamodb.backend.DynamoDbStreamReader.Shard;
import io.floci.aws.services.dynamodb.backend.DynamoDbStreamReader.Stream;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.TestAccounts;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The DynamoDB API served by an external DynamoDB Local, reached at FLOCI_SERVICES_DYNAMODB_LOCAL_ENDPOINT. */
@QuarkusTest
@TestProfile(DynamoDbLocalBackendDockerNightlyIntegrationTest.LocalProfile.class)
@EnabledIfEnvironmentVariable(named = DynamoDbLocalBackendDockerNightlyIntegrationTest.ENDPOINT_VARIABLE, matches = ".+")
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class DynamoDbLocalBackendDockerNightlyIntegrationTest {

    static final String ENDPOINT_VARIABLE = "FLOCI_SERVICES_DYNAMODB_LOCAL_ENDPOINT";

    public static final class LocalProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            String endpoint = System.getenv(ENDPOINT_VARIABLE);
            return Map.of("floci.services.dynamodb.backend", "local",
                    "floci.services.dynamodb.local-endpoint", endpoint == null ? "" : endpoint);
        }
    }

    private record Caller(String account, String region) {
        String authorization() {
            return authorization("dynamodb");
        }

        String authorization(String service) {
            return "AWS4-HMAC-SHA256 Credential=" + account + "/20260215/" + region
                    + "/" + service + "/aws4_request, SignedHeaders=host, Signature=abc";
        }
    }

    private record CreatedTable(Caller caller, String name) {}

    private static final String CONTENT_TYPE = "application/x-amz-json-1.0";
    private static final String ACCOUNT_A = TestAccounts.randomId();
    private static final String ACCOUNT_B = otherAccountThan(ACCOUNT_A);
    private static final Caller A_EAST = new Caller(ACCOUNT_A, "us-east-1");
    private static final Caller A_WEST = new Caller(ACCOUNT_A, "eu-west-1");
    private static final Caller B_EAST = new Caller(ACCOUNT_B, "us-east-1");
    private static final String STREAMED = ", \"StreamSpecification\": {\"StreamEnabled\": true, "
            + "\"StreamViewType\": \"NEW_AND_OLD_IMAGES\"}";

    @Inject
    DynamoDbStreamReader streamReader;

    @Inject
    DynamoDbFacade dynamoDbFacade;

    private final List<CreatedTable> created = new ArrayList<>();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @AfterEach
    void deleteCreatedTables() {
        for (CreatedTable table : created) {
            dynamoDb(table.caller(), "DeleteTable", "{\"TableName\": \"" + table.name() + "\"}").statusCode(200);
        }
        created.clear();
    }

    @Test
    void theSameTableNameIsIsolatedAcrossAccountsAndRegions() {
        String table = tableName("isolation");
        for (Caller caller : List.of(A_EAST, B_EAST, A_WEST)) {
            createTable(caller, table, "").statusCode(200);
        }
        putItem(A_EAST, table, "only-in-a-east");

        scanCount(A_EAST, table).body("Count", equalTo(1));
        scanCount(B_EAST, table).body("Count", equalTo(0));
        scanCount(A_WEST, table).body("Count", equalTo(0));
        dynamoDb(B_EAST, "GetItem", "{\"TableName\": \"" + table + "\", \"Key\": {\"pk\": {\"S\": \"only-in-a-east\"}}}")
            .statusCode(200)
            .body("Item", nullValue());
    }

    @Test
    void tableArnsArePublicAndAcceptedAsTableNames() {
        String table = tableName("arn");
        String arn = tableArn(A_WEST, table);

        createTable(A_WEST, table, "").statusCode(200).body("TableDescription.TableArn", equalTo(arn));

        dynamoDb(A_WEST, "DescribeTable", "{\"TableName\": \"" + arn + "\"}")
            .statusCode(200)
            .body("Table.TableName", equalTo(table))
            .body("Table.TableArn", equalTo(arn));
    }

    @Test
    void tagsRoundTripAlongsideCreateTableTags() {
        String table = tableName("tags");
        String arn = tableArn(B_EAST, table);
        createTable(B_EAST, table, ", \"Tags\": [{\"Key\": \"env\", \"Value\": \"test\"}]").statusCode(200);

        dynamoDb(B_EAST, "TagResource",
                "{\"ResourceArn\": \"" + arn + "\", \"Tags\": [{\"Key\": \"team\", \"Value\": \"data\"}]}")
            .statusCode(200);
        dynamoDb(B_EAST, "ListTagsOfResource", "{\"ResourceArn\": \"" + arn + "\"}")
            .statusCode(200)
            .body("Tags.Key", containsInAnyOrder("env", "team"));

        dynamoDb(B_EAST, "UntagResource", "{\"ResourceArn\": \"" + arn + "\", \"TagKeys\": [\"env\"]}")
            .statusCode(200);
        dynamoDb(B_EAST, "ListTagsOfResource", "{\"ResourceArn\": \"" + arn + "\"}")
            .statusCode(200)
            .body("Tags.Key", contains("team"))
            .body("Tags.Value", contains("data"));
    }

    @Test
    void listingTagsOfAMissingTableIsAccessDenied() {
        dynamoDb(B_EAST, "ListTagsOfResource", "{\"ResourceArn\": \"" + tableArn(B_EAST, tableName("absent")) + "\"}")
            .statusCode(400)
            .body("__type", endsWith("AccessDeniedException"));
    }

    @Test
    void streamRecordsCarryPublicArnsAndTheCallerRegion() {
        String table = tableName("stream");
        String streamArn = streamedTableWithOneItem(A_WEST, table);
        assertTrue(streamArn.startsWith(tableArn(A_WEST, table) + "/stream/"), streamArn);

        streams(A_WEST, "ListStreams", "{\"TableName\": \"" + table + "\"}")
            .statusCode(200)
            .body("Streams.StreamArn", contains(streamArn));
        String shardId = streams(A_WEST, "DescribeStream", "{\"StreamArn\": \"" + streamArn + "\"}")
            .statusCode(200)
            .body("StreamDescription.StreamArn", equalTo(streamArn))
            .extract().path("StreamDescription.Shards[0].ShardId");
        String iterator = streams(A_WEST, "GetShardIterator", "{\"StreamArn\": \"" + streamArn
                + "\", \"ShardId\": \"" + shardId + "\", \"ShardIteratorType\": \"TRIM_HORIZON\"}")
            .statusCode(200)
            .extract().path("ShardIterator");

        streams(A_WEST, "GetRecords", "{\"ShardIterator\": \"" + iterator + "\"}")
            .statusCode(200)
            .body("Records", hasSize(1))
            .body("Records[0].eventName", equalTo("INSERT"))
            .body("Records[0].awsRegion", equalTo("eu-west-1"))
            .body("Records[0].dynamodb.Keys.pk.S", equalTo("streamed"));
    }

    @Test
    void aStreamArnOfAnotherAccountNamesThatAccountsStream() {
        String table = tableName("foreign-stream");
        String streamArn = streamedTableWithOneItem(A_EAST, table);

        // The DynamoDB guide gives DescribeStream cross-account support, so it acts on the stream the ARN names.
        streams(B_EAST, "DescribeStream", "{\"StreamArn\": \"" + streamArn + "\"}")
            .statusCode(200)
            .body("StreamDescription.StreamArn", equalTo(streamArn));
    }

    @Test
    void aTableArnOfAnotherAccountNamesThatAccountsTable() {
        String table = tableName("foreign-arn");
        createTable(A_EAST, table, "").statusCode(200);

        // The DynamoDB guide gives these operations cross-account support, so they act on the table the ARN names.
        dynamoDb(B_EAST, "DescribeTable", "{\"TableName\": \"" + tableArn(A_EAST, table) + "\"}")
            .statusCode(200)
            .body("Table.TableArn", equalTo(tableArn(A_EAST, table)));
        dynamoDb(B_EAST, "BatchWriteItem", "{\"RequestItems\": {\"" + tableArn(A_EAST, table)
                + "\": [{\"PutRequest\": {\"Item\": {\"pk\": {\"S\": \"a\"}}}}]}}")
            .statusCode(200);
        dynamoDb(B_EAST, "GetItem", "{\"TableName\": \"" + tableArn(A_EAST, table) + "\", "
                + "\"Key\": {\"pk\": {\"S\": \"a\"}}}")
            .statusCode(200)
            .body("Item.pk.S", equalTo("a"));
        dynamoDb(A_EAST, "GetItem", "{\"TableName\": \"" + table + "\", \"Key\": {\"pk\": {\"S\": \"a\"}}}")
            .statusCode(200)
            .body("Item.pk.S", equalTo("a"));
        dynamoDb(B_EAST, "BatchGetItem", "{\"RequestItems\": {\"" + table + "\": {\"Keys\": [{\"pk\": {\"S\": \"a\"}}]}, "
                + "\"" + tableArn(A_EAST, table) + "\": {\"Keys\": [{\"pk\": {\"S\": \"a\"}}]}}}")
            .statusCode(400)
            .body("__type", endsWith("ValidationException"))
            .body("message", equalTo("Invalid request! All tables in the request must be from a single account."));
        // One the guide gives no cross-account support is still refused.
        dynamoDb(B_EAST, "DescribeTimeToLive", "{\"TableName\": \"" + tableArn(A_EAST, table) + "\"}")
            .statusCode(400)
            .body("__type", endsWith("AccessDeniedException"))
            .body("message", equalTo("Access is denied"));
    }

    @Test
    void aFaultyRequestItemsKeyGetsTheMapKeysConstraint() {
        dynamoDb(B_EAST, "BatchGetItem", "{\"RequestItems\": {\"ab\": {\"Keys\": [{\"pk\": {\"S\": \"a\"}}]}}}")
            .statusCode(400)
            .body("__type", endsWith("ValidationException"))
            .body("message", equalTo("1 validation error detected: Value '{\"ab\":{\"Keys\":[{\"pk\":{\"S\":\"a\"}}]}}' "
                    + "at 'requestItems' failed to satisfy constraint: Map keys must satisfy constraint: [Member must "
                    + "have length less than or equal to 255, Member must have length greater than or equal to 3, "
                    + "Member must satisfy regular expression pattern: [a-zA-Z0-9_.-]+]"));
    }

    @Test
    void aBatchWriteWithoutAnItemGetsTheNotNullConstraint() {
        dynamoDb(B_EAST, "BatchWriteItem", "{\"RequestItems\": {\"orders\": [{\"PutRequest\": {}}]}}")
            .statusCode(400)
            .body("__type", endsWith("ValidationException"))
            .body("message", equalTo("1 validation error detected: Value null at "
                    + "'requestItems.orders.member.1.member.putRequest.item' failed to satisfy constraint: Member must "
                    + "not be null"));
    }

    @Test
    void theStreamReaderReadsTheSameRecordsWithStreamCheckpoints() {
        String table = tableName("reader");
        String streamArn = streamedTableWithOneItem(A_WEST, table);

        Stream stream = Stream.of(streamArn);
        List<Shard> shards = streamReader.shards(stream);
        Cursor cursor = streamReader.getShardIterator(stream, shards.get(0).shardId(), Position.TRIM_HORIZON, null);
        RecordsPage page = streamReader.getRecords(cursor, 10);

        assertEquals(1, page.records().size());
        JsonNode record = page.records().get(0).awsRecord();
        assertEquals("INSERT", record.path("eventName").asString());
        assertEquals("eu-west-1", record.path("awsRegion").asString());
        assertEquals("streamed", record.path("dynamodb").path("Keys").path("pk").path("S").asString());
        assertEquals(CheckpointLifetime.STREAM, streamReader.checkpointLifetime());
    }

    @Test
    void aTtlDeletionReadsAsRemoveByTheDynamoDbService() {
        String table = tableName("ttl");
        String streamArn = createTable(A_WEST, table, STREAMED)
            .statusCode(200)
            .extract().path("TableDescription.LatestStreamArn");
        dynamoDb(A_WEST, "UpdateTimeToLive", "{\"TableName\": \"" + table
                + "\", \"TimeToLiveSpecification\": {\"Enabled\": true, \"AttributeName\": \"expireAt\"}}")
            .statusCode(200);
        long past = Instant.now().getEpochSecond() - 3600;
        dynamoDb(A_WEST, "PutItem", "{\"TableName\": \"" + table + "\", \"Item\": {\"pk\": {\"S\": \"expired\"}, "
                + "\"expireAt\": {\"N\": \"" + past + "\"}}}")
            .statusCode(200);
        String shardId = streams(A_WEST, "DescribeStream", "{\"StreamArn\": \"" + streamArn + "\"}")
            .statusCode(200)
            .extract().path("StreamDescription.Shards[0].ShardId");

        // DynamoDB Local deleted an expired item within about 15 seconds when measured.
        await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofSeconds(1)).untilAsserted(() -> {
            String iterator = streams(A_WEST, "GetShardIterator", "{\"StreamArn\": \"" + streamArn
                    + "\", \"ShardId\": \"" + shardId + "\", \"ShardIteratorType\": \"TRIM_HORIZON\"}")
                .statusCode(200)
                .extract().path("ShardIterator");
            streams(A_WEST, "GetRecords", "{\"ShardIterator\": \"" + iterator + "\"}")
                .statusCode(200)
                .body("Records.eventName", contains("INSERT", "REMOVE"))
                .body("Records[1].dynamodb.Keys.pk.S", equalTo("expired"))
                .body("Records[1].userIdentity.Type", equalTo("Service"))
                .body("Records[1].userIdentity.PrincipalId", equalTo("dynamodb.amazonaws.com"));
        });
    }

    @Test
    void theTypedDeleteHonoursDeletionProtection() {
        String table = tableName("protected");
        createTable(A_WEST, table, ", \"DeletionProtectionEnabled\": true").statusCode(200);
        dynamoDb(A_WEST, "DeleteTable", "{\"TableName\": \"" + table + "\"}").statusCode(400);
        Scope scope = new Scope(A_WEST.account(), A_WEST.region());
        assertThrows(AwsException.class, () -> dynamoDbFacade.tables().deleteTable(scope, table));

        dynamoDbFacade.tables().setDeletionProtection(scope, table, false);
        dynamoDbFacade.tables().deleteTable(scope, table);
        created.clear();

        dynamoDb(A_WEST, "DescribeTable", "{\"TableName\": \"" + table + "\"}")
            .statusCode(400)
            .body("__type", endsWith("ResourceNotFoundException"));
    }

    @Test
    void theTimeToLiveAStackEnablesIsWhatLocalReports() {
        String table = tableName("ttl");
        String stack = "local-it-ttl-" + UUID.randomUUID();
        String template = """
            {
                "Resources": {
                    "Orders": {
                        "Type": "AWS::DynamoDB::Table",
                        "Properties": {
                            "TableName": "%s",
                            "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                            "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                            "BillingMode": "PAY_PER_REQUEST",
                            "TimeToLiveSpecification": {"AttributeName": "expiresAt", "Enabled": true}
                        }
                    }
                }
            }
            """.formatted(table);

        cloudFormation(A_EAST, "CreateStack", stack, template);
        // The stack stays in Floci; its table is removed from Local with the others.
        created.add(new CreatedTable(A_EAST, table));
        CfnStackWaits.awaitStatus(stack, "CREATE_COMPLETE", A_EAST.authorization("cloudformation"));
        cloudFormation(A_EAST, "DescribeStacks", stack, null)
            .body(containsString("<StackStatus>CREATE_COMPLETE</StackStatus>"));

        dynamoDb(A_EAST, "DescribeTimeToLive", "{\"TableName\": \"" + table + "\"}")
            .statusCode(200)
            .body("TimeToLiveDescription.TimeToLiveStatus", equalTo("ENABLED"))
            .body("TimeToLiveDescription.AttributeName", equalTo("expiresAt"));
    }

    @Test
    void aStackDeclaringEncryptionCreatesItsTableOnLocal() {
        String table = tableName("sse");
        String stack = "local-it-sse-" + UUID.randomUUID();
        String template = """
            {
                "Resources": {
                    "Orders": {
                        "Type": "AWS::DynamoDB::Table",
                        "Properties": {
                            "TableName": "%s",
                            "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                            "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                            "BillingMode": "PAY_PER_REQUEST",
                            "SSESpecification": {"SSEEnabled": true}
                        }
                    }
                }
            }
            """.formatted(table);

        cloudFormation(A_EAST, "CreateStack", stack, template);
        created.add(new CreatedTable(A_EAST, table));
        CfnStackWaits.awaitStatus(stack, "CREATE_COMPLETE", A_EAST.authorization("cloudformation"));

        dynamoDb(A_EAST, "DescribeTable", "{\"TableName\": \"" + table + "\"}").statusCode(200);
    }

    @Test
    void aStackDeclaringAnUnknownSseTypeRollsBackOnLocal() {
        String table = tableName("sse-des");
        String stack = "local-it-sse-des-" + UUID.randomUUID();
        String template = """
            {
                "Resources": {
                    "Orders": {
                        "Type": "AWS::DynamoDB::Table",
                        "Properties": {
                            "TableName": "%s",
                            "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                            "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                            "BillingMode": "PAY_PER_REQUEST",
                            "SSESpecification": {"SSEEnabled": true, "SSEType": "DES"}
                        }
                    }
                }
            }
            """.formatted(table);

        cloudFormation(A_EAST, "CreateStack", stack, template);
        CfnStackWaits.awaitStatus(stack, "ROLLBACK_COMPLETE", A_EAST.authorization("cloudformation"));

        dynamoDb(A_EAST, "DescribeTable", "{\"TableName\": \"" + table + "\"}").statusCode(400);
    }

    @Test
    void resetIsRefused() {
        given().when().post("/_floci/state/reset").then().statusCode(409);
    }

    @Test
    void infoReportsTheLocalBackend() {
        given()
            .when().get("/_floci/info")
            .then()
                .statusCode(200)
                .body("dynamodb_backend", equalTo("local"));
    }

    private String streamedTableWithOneItem(Caller caller, String table) {
        String streamArn = createTable(caller, table, STREAMED)
            .statusCode(200)
            .extract().path("TableDescription.LatestStreamArn");
        putItem(caller, table, "streamed");
        return streamArn;
    }

    private ValidatableResponse createTable(Caller caller, String table, String extraFields) {
        ValidatableResponse response = dynamoDb(caller, "CreateTable", """
            {
                "TableName": "%s",
                "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                "BillingMode": "PAY_PER_REQUEST"%s
            }
            """.formatted(table, extraFields));
        created.add(new CreatedTable(caller, table));
        return response;
    }

    private static void putItem(Caller caller, String table, String pk) {
        dynamoDb(caller, "PutItem", "{\"TableName\": \"" + table + "\", \"Item\": {\"pk\": {\"S\": \"" + pk + "\"}}}")
            .statusCode(200);
    }

    private static ValidatableResponse scanCount(Caller caller, String table) {
        return dynamoDb(caller, "Scan", "{\"TableName\": \"" + table + "\"}").statusCode(200);
    }

    private static ValidatableResponse cloudFormation(Caller caller, String action, String stack, String template) {
        RequestSpecification request = given()
            .header("Authorization", caller.authorization("cloudformation"))
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", action)
            .formParam("StackName", stack);
        if (template != null) {
            request.formParam("TemplateBody", template);
        }
        return request.when().post("/").then().statusCode(200);
    }

    private static ValidatableResponse dynamoDb(Caller caller, String action, String body) {
        return send(caller, "DynamoDB_20120810." + action, body);
    }

    private static ValidatableResponse streams(Caller caller, String action, String body) {
        return send(caller, "DynamoDBStreams_20120810." + action, body);
    }

    private static ValidatableResponse send(Caller caller, String target, String body) {
        return given()
            .header("X-Amz-Target", target)
            .header("Authorization", caller.authorization())
            .contentType(CONTENT_TYPE)
            .body(body)
        .when()
            .post("/")
        .then();
    }

    private static String tableArn(Caller caller, String table) {
        return "arn:aws:dynamodb:" + caller.region() + ":" + caller.account() + ":table/" + table;
    }

    private static String tableName(String purpose) {
        return "local-it-" + purpose + "-" + UUID.randomUUID();
    }

    private static String otherAccountThan(String account) {
        String other = TestAccounts.randomId();
        while (other.equals(account)) {
            other = TestAccounts.randomId();
        }
        return other;
    }
}
