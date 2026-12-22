package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.*;

@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class DynamoDbKinesisStreamingIntegrationTest {

    private static final String DYNAMODB_CONTENT_TYPE = "application/x-amz-json-1.0";
    private static final String KINESIS_CONTENT_TYPE = "application/x-amz-json-1.1";
    private static String kinesisStreamArn;

    // CDC forwarding is asynchronous (bounded best-effort retry queue): after a write enqueues, the send
    // happens on a background drain. Await it before reading the stream so these assertions are deterministic.
    @Inject
    KinesisStreamingForwarder forwarder;

    @Inject
    DynamoDbService dynamoDbService;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    private void awaitCdcDelivery() {
        forwarder.awaitIdle(Duration.ofSeconds(5));
    }

    @Test
    @Order(1)
    void setupKinesisStream() {
        given()
            .header("X-Amz-Target", "Kinesis_20131202.CreateStream")
            .contentType(KINESIS_CONTENT_TYPE)
            .body("""
                {"StreamName": "ddb-streaming-test", "ShardCount": 1}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        kinesisStreamArn = given()
            .header("X-Amz-Target", "Kinesis_20131202.DescribeStreamSummary")
            .contentType(KINESIS_CONTENT_TYPE)
            .body("""
                {"StreamName": "ddb-streaming-test"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().jsonPath().getString("StreamDescriptionSummary.StreamARN");

        assertNotNull(kinesisStreamArn);
    }

    @Test
    @Order(2)
    void setupDynamoDbTable() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "StreamingTable",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                    "BillingMode": "PAY_PER_REQUEST",
                    "StreamSpecification": {"StreamEnabled": true, "StreamViewType": "NEW_AND_OLD_IMAGES"}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("TableDescription.TableName", equalTo("StreamingTable"));
    }

    @Test
    @Order(3)
    void enableKinesisStreamingDestination() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.EnableKinesisStreamingDestination")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("{\"TableName\": \"StreamingTable\", \"StreamArn\": \"" + kinesisStreamArn + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("TableName", equalTo("StreamingTable"))
            .body("StreamArn", equalTo(kinesisStreamArn))
            .body("DestinationStatus", equalTo("ACTIVE"))
            .body("EnableKinesisStreamingConfiguration.ApproximateCreationDateTimePrecision",
                    equalTo("MILLISECOND"))
            // AWS carries DestinationStatusDescription on Describe only, not on Enable.
            .body("$", not(hasKey("DestinationStatusDescription")));
    }

    @Test
    @Order(4)
    void describeKinesisStreamingDestination() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DescribeKinesisStreamingDestination")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "StreamingTable"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("TableName", equalTo("StreamingTable"))
            .body("KinesisDataStreamDestinations.size()", equalTo(1))
            .body("KinesisDataStreamDestinations[0].StreamArn", equalTo(kinesisStreamArn))
            .body("KinesisDataStreamDestinations[0].DestinationStatus", equalTo("ACTIVE"))
            .body("KinesisDataStreamDestinations[0].ApproximateCreationDateTimePrecision", equalTo("MILLISECOND"));
    }

    @Test
    @Order(5)
    void enableDuplicateDestinationFails() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.EnableKinesisStreamingDestination")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("{\"TableName\": \"StreamingTable\", \"StreamArn\": \"" + kinesisStreamArn + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("Table is not in a valid state to enable Kinesis Streaming Destination: "
                + "EnableKinesisStreamingDestination must be DISABLED or ENABLE_FAILED to perform ENABLE operation."));
    }

    @Test
    @Order(6)
    void enableAnotherStreamWhileOneIsActiveFails() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.EnableKinesisStreamingDestination")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "StreamingTable", "StreamArn": "arn:aws:kinesis:us-east-1:000000000000:stream/no-such-stream"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("Table is not in a valid state to enable Kinesis Streaming Destination: "
                + "EnableKinesisStreamingDestination must be DISABLED or ENABLE_FAILED to perform ENABLE operation."));
    }

    @Test
    @Order(7)
    void enableWithNonExistentTableFails() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.EnableKinesisStreamingDestination")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("{\"TableName\": \"NoSuchTable\", \"StreamArn\": \"" + kinesisStreamArn + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(400);
    }

    @Test
    @Order(10)
    void putItemForwardsToKinesis() throws Exception {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "StreamingTable",
                    "Item": {"pk": {"S": "k1"}, "data": {"S": "hello"}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        awaitCdcDelivery();
        String shardIterator = given()
            .header("X-Amz-Target", "Kinesis_20131202.GetShardIterator")
            .contentType(KINESIS_CONTENT_TYPE)
            .body("""
                {"StreamName": "ddb-streaming-test", "ShardId": "shardId-000000000000", "ShardIteratorType": "TRIM_HORIZON"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().jsonPath().getString("ShardIterator");

        Response recordsResponse = given()
            .header("X-Amz-Target", "Kinesis_20131202.GetRecords")
            .contentType(KINESIS_CONTENT_TYPE)
            .body("{\"ShardIterator\": \"" + shardIterator + "\", \"Limit\": 10}")
        .when()
            .post("/");

        recordsResponse.then().statusCode(200);

        int recordCount = recordsResponse.jsonPath().getInt("Records.size()");
        assertTrue(recordCount >= 1, "Expected at least 1 Kinesis record, got " + recordCount);

        String encodedData = recordsResponse.jsonPath().getString("Records[0].Data");
        String decoded = new String(Base64.getDecoder().decode(encodedData));

        ObjectMapper mapper = JacksonConfig.jsonMapper();
        JsonNode payload = mapper.readTree(decoded);
        assertEquals("INSERT", payload.get("eventName").asString());
        assertEquals("StreamingTable", payload.get("tableName").asString());
        assertEquals("aws:dynamodb", payload.get("eventSource").asString());

        JsonNode dynamodb = payload.get("dynamodb");
        assertNotNull(dynamodb, "dynamodb node must be present");
        assertNotNull(dynamodb.get("Keys"), "Keys must be present");
        assertNotNull(dynamodb.get("NewImage"), "NewImage must be present");
        assertNotNull(dynamodb.get("SizeBytes"), "SizeBytes must be present");
        assertNotNull(dynamodb.get("ApproximateCreationDateTimePrecision"),
                "ApproximateCreationDateTimePrecision must be present in dynamodb node");

        long timestamp = dynamodb.get("ApproximateCreationDateTime").asLong();
        long nowMillis = System.currentTimeMillis();
        assertTrue(timestamp > nowMillis - 60_000 && timestamp <= nowMillis + 5_000,
                "ApproximateCreationDateTime should be in milliseconds (recent), got: " + timestamp);

        assertFalse(dynamodb.has("SequenceNumber"), "SequenceNumber should not be in Kinesis payload");
        assertFalse(dynamodb.has("StreamViewType"), "StreamViewType should not be in Kinesis payload");
    }

    @Test
    @Order(11)
    void updateItemForwardsModifyEvent() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "StreamingTable",
                    "Key": {"pk": {"S": "k1"}},
                    "UpdateExpression": "SET #d = :v",
                    "ExpressionAttributeNames": {"#d": "data"},
                    "ExpressionAttributeValues": {":v": {"S": "updated"}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        awaitCdcDelivery();
        String shardIterator = given()
            .header("X-Amz-Target", "Kinesis_20131202.GetShardIterator")
            .contentType(KINESIS_CONTENT_TYPE)
            .body("""
                {"StreamName": "ddb-streaming-test", "ShardId": "shardId-000000000000", "ShardIteratorType": "TRIM_HORIZON"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().jsonPath().getString("ShardIterator");

        Response recordsResponse = given()
            .header("X-Amz-Target", "Kinesis_20131202.GetRecords")
            .contentType(KINESIS_CONTENT_TYPE)
            .body("{\"ShardIterator\": \"" + shardIterator + "\", \"Limit\": 10}")
        .when()
            .post("/");

        int recordCount = recordsResponse.jsonPath().getInt("Records.size()");
        assertTrue(recordCount >= 2, "Expected at least 2 records (INSERT + MODIFY), got " + recordCount);

        String lastEncoded = recordsResponse.jsonPath().getString("Records[" + (recordCount - 1) + "].Data");
        String lastDecoded = new String(Base64.getDecoder().decode(lastEncoded));
        assertTrue(lastDecoded.contains("\"eventName\":\"MODIFY\""), "Expected MODIFY event, got: " + lastDecoded);
    }

    @Test
    @Order(12)
    void deleteItemForwardsRemoveEvent() throws Exception {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DeleteItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "StreamingTable",
                    "Key": {"pk": {"S": "k1"}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        awaitCdcDelivery();
        String shardIterator = given()
            .header("X-Amz-Target", "Kinesis_20131202.GetShardIterator")
            .contentType(KINESIS_CONTENT_TYPE)
            .body("""
                {"StreamName": "ddb-streaming-test", "ShardId": "shardId-000000000000", "ShardIteratorType": "TRIM_HORIZON"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().jsonPath().getString("ShardIterator");

        Response recordsResponse = given()
            .header("X-Amz-Target", "Kinesis_20131202.GetRecords")
            .contentType(KINESIS_CONTENT_TYPE)
            .body("{\"ShardIterator\": \"" + shardIterator + "\", \"Limit\": 10}")
        .when()
            .post("/");

        int recordCount = recordsResponse.jsonPath().getInt("Records.size()");
        assertTrue(recordCount >= 3, "Expected at least 3 records (INSERT + MODIFY + REMOVE), got " + recordCount);

        String lastEncoded = recordsResponse.jsonPath().getString("Records[" + (recordCount - 1) + "].Data");
        String lastDecoded = new String(Base64.getDecoder().decode(lastEncoded));
        assertTrue(lastDecoded.contains("\"eventName\":\"REMOVE\""), "Expected REMOVE event, got: " + lastDecoded);
        assertTrue(JacksonConfig.jsonMapper().readTree(lastDecoded).get("userIdentity").isNull(),
                "a DeleteItem removal is not made by the DynamoDB service: " + lastDecoded);
    }

    @Test
    @Order(20)
    void disableKinesisStreamingDestination() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DisableKinesisStreamingDestination")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("{\"TableName\": \"StreamingTable\", \"StreamArn\": \"" + kinesisStreamArn + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("TableName", equalTo("StreamingTable"))
            .body("StreamArn", equalTo(kinesisStreamArn))
            .body("DestinationStatus", equalTo("DISABLED"))
            // AWS answers Disable with the destination's configuration too.
            .body("EnableKinesisStreamingConfiguration.ApproximateCreationDateTimePrecision",
                    equalTo("MILLISECOND"))
            .body("$", not(hasKey("DestinationStatusDescription")));
    }

    @Test
    @Order(21)
    void describeAfterDisable() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DescribeKinesisStreamingDestination")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "StreamingTable"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("KinesisDataStreamDestinations[0].DestinationStatus", equalTo("DISABLED"));
    }

    @Test
    @Order(22)
    void putItemAfterDisableDoesNotForward() {
        String beforeIterator = given()
            .header("X-Amz-Target", "Kinesis_20131202.GetShardIterator")
            .contentType(KINESIS_CONTENT_TYPE)
            .body("""
                {"StreamName": "ddb-streaming-test", "ShardId": "shardId-000000000000", "ShardIteratorType": "TRIM_HORIZON"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().jsonPath().getString("ShardIterator");

        int beforeCount = given()
            .header("X-Amz-Target", "Kinesis_20131202.GetRecords")
            .contentType(KINESIS_CONTENT_TYPE)
            .body("{\"ShardIterator\": \"" + beforeIterator + "\", \"Limit\": 100}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().jsonPath().getInt("Records.size()");

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "StreamingTable",
                    "Item": {"pk": {"S": "k-after-disable"}, "data": {"S": "should not appear"}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        String afterIterator = given()
            .header("X-Amz-Target", "Kinesis_20131202.GetShardIterator")
            .contentType(KINESIS_CONTENT_TYPE)
            .body("""
                {"StreamName": "ddb-streaming-test", "ShardId": "shardId-000000000000", "ShardIteratorType": "TRIM_HORIZON"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().jsonPath().getString("ShardIterator");

        int afterCount = given()
            .header("X-Amz-Target", "Kinesis_20131202.GetRecords")
            .contentType(KINESIS_CONTENT_TYPE)
            .body("{\"ShardIterator\": \"" + afterIterator + "\", \"Limit\": 100}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().jsonPath().getInt("Records.size()");

        assertEquals(beforeCount, afterCount,
                "No new Kinesis records should be added after destination is disabled");
    }

    @Test
    @Order(23)
    void disableAlreadyDisabledFails() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DisableKinesisStreamingDestination")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("{\"TableName\": \"StreamingTable\", \"StreamArn\": \"" + kinesisStreamArn + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("Table is not in a valid state to enable Kinesis Streaming Destination: "
                + "KinesisStreamingDestination must be ACTIVE to perform DISABLE operation."));
    }

    @Test
    @Order(24)
    void disableNonExistentDestinationFails() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DisableKinesisStreamingDestination")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "StreamingTable", "StreamArn": "arn:aws:kinesis:us-east-1:000000000000:stream/no-such"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("Table is not in a valid state to enable Kinesis Streaming Destination: "
                + "KinesisStreamingDestination must be ACTIVE to perform DISABLE operation."));
    }

    @Test
    @Order(25)
    void enableWithNonExistentStreamFails() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.EnableKinesisStreamingDestination")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "StreamingTable", "StreamArn": "arn:aws:kinesis:us-east-1:000000000000:stream/no-such-stream"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ResourceNotFoundException"));
    }

    @Test
    @Order(30)
    void reEnableAfterDisable() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.EnableKinesisStreamingDestination")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("{\"TableName\": \"StreamingTable\", \"StreamArn\": \"" + kinesisStreamArn + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DestinationStatus", equalTo("ACTIVE"));
    }

    @Test
    @Order(31)
    void ttlDeletionForwardsTheDynamoDbServiceIdentity() throws Exception {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateTimeToLive")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "StreamingTable",
                    "TimeToLiveSpecification": {"Enabled": true, "AttributeName": "expireAt"}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);
        long past = Instant.now().getEpochSecond() - 3600;
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("{\"TableName\": \"StreamingTable\", \"Item\": {\"pk\": {\"S\": \"expired\"}, "
                    + "\"expireAt\": {\"N\": \"" + past + "\"}}}")
        .when()
            .post("/")
        .then()
            .statusCode(200);

        dynamoDbService.deleteExpiredItems();
        awaitCdcDelivery();

        JsonNode removal = null;
        for (JsonNode payload : kinesisPayloads()) {
            if ("REMOVE".equals(payload.path("eventName").asString())
                    && "expired".equals(payload.path("dynamodb").path("Keys").path("pk").path("S").asString())) {
                removal = payload;
            }
        }
        assertNotNull(removal, "the TTL deletion must be forwarded to Kinesis");
        assertEquals(JacksonConfig.jsonMapper().readTree("{\"type\":\"Service\",\"principalId\":\"dynamodb.amazonaws.com\"}"),
                removal.get("userIdentity"));
    }

    private List<JsonNode> kinesisPayloads() throws Exception {
        String shardIterator = given()
            .header("X-Amz-Target", "Kinesis_20131202.GetShardIterator")
            .contentType(KINESIS_CONTENT_TYPE)
            .body("""
                {"StreamName": "ddb-streaming-test", "ShardId": "shardId-000000000000", "ShardIteratorType": "TRIM_HORIZON"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().jsonPath().getString("ShardIterator");
        List<String> encoded = given()
            .header("X-Amz-Target", "Kinesis_20131202.GetRecords")
            .contentType(KINESIS_CONTENT_TYPE)
            .body("{\"ShardIterator\": \"" + shardIterator + "\", \"Limit\": 100}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().jsonPath().getList("Records.Data", String.class);
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        List<JsonNode> payloads = new ArrayList<>();
        for (String data : encoded) {
            payloads.add(mapper.readTree(Base64.getDecoder().decode(data)));
        }
        return payloads;
    }

    @Test
    @Order(40)
    void enableLeavesDynamoDbStreamsDisabled() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "NoStreamTable",
                    "KeySchema": [{"AttributeName": "id", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "id", "AttributeType": "S"}],
                    "BillingMode": "PAY_PER_REQUEST"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.EnableKinesisStreamingDestination")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("{\"TableName\": \"NoStreamTable\", \"StreamArn\": \"" + kinesisStreamArn + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DestinationStatus", equalTo("ACTIVE"));

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DescribeTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "NoStreamTable"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Table.StreamSpecification.StreamEnabled", not(equalTo(true)))
            .body("Table.LatestStreamArn", nullValue());
    }

    @Test
    @Order(50)
    void enableWithInvalidPrecisionFails() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.EnableKinesisStreamingDestination")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("{\"TableName\": \"StreamingTable\", \"StreamArn\": \"" + kinesisStreamArn + "\","
                    + " \"EnableKinesisStreamingConfiguration\": {\"ApproximateCreationDateTimePrecision\": \"NANOSECOND\"}}")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"));
    }

    @Test
    @Order(51)
    void microsecondPrecisionIsStoredReportedAndApplied() throws Exception {
        given()
            .header("X-Amz-Target", "Kinesis_20131202.CreateStream")
            .contentType(KINESIS_CONTENT_TYPE)
            .body("""
                {"StreamName": "ddb-streaming-micro", "ShardCount": 1}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);
        String microStreamArn = given()
            .header("X-Amz-Target", "Kinesis_20131202.DescribeStreamSummary")
            .contentType(KINESIS_CONTENT_TYPE)
            .body("""
                {"StreamName": "ddb-streaming-micro"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().jsonPath().getString("StreamDescriptionSummary.StreamARN");

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "MicroTable",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                    "BillingMode": "PAY_PER_REQUEST"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.EnableKinesisStreamingDestination")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("{\"TableName\": \"MicroTable\", \"StreamArn\": \"" + microStreamArn + "\","
                    + " \"EnableKinesisStreamingConfiguration\": {\"ApproximateCreationDateTimePrecision\": \"MICROSECOND\"}}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DestinationStatus", equalTo("ACTIVE"))
            .body("EnableKinesisStreamingConfiguration.ApproximateCreationDateTimePrecision", equalTo("MICROSECOND"));

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DescribeKinesisStreamingDestination")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "MicroTable"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("KinesisDataStreamDestinations[0].ApproximateCreationDateTimePrecision", equalTo("MICROSECOND"));

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "MicroTable", "Item": {"pk": {"S": "m1"}}}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        awaitCdcDelivery();
        String shardIterator = given()
            .header("X-Amz-Target", "Kinesis_20131202.GetShardIterator")
            .contentType(KINESIS_CONTENT_TYPE)
            .body("""
                {"StreamName": "ddb-streaming-micro", "ShardId": "shardId-000000000000", "ShardIteratorType": "TRIM_HORIZON"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().jsonPath().getString("ShardIterator");
        Response recordsResponse = given()
            .header("X-Amz-Target", "Kinesis_20131202.GetRecords")
            .contentType(KINESIS_CONTENT_TYPE)
            .body("{\"ShardIterator\": \"" + shardIterator + "\", \"Limit\": 10}")
        .when()
            .post("/");
        recordsResponse.then().statusCode(200);

        String decoded = new String(Base64.getDecoder().decode(recordsResponse.jsonPath().getString("Records[0].Data")));
        JsonNode dynamodb = JacksonConfig.jsonMapper().readTree(decoded).get("dynamodb");
        assertEquals("MICROSECOND", dynamodb.get("ApproximateCreationDateTimePrecision").asString());
        long timestamp = dynamodb.get("ApproximateCreationDateTime").asLong();
        long nowMicros = System.currentTimeMillis() * 1_000L;
        assertTrue(timestamp > nowMicros - 60_000_000L && timestamp <= nowMicros + 5_000_000L,
                "ApproximateCreationDateTime should be in microseconds (recent), got: " + timestamp);
    }

    @Test
    @Order(52)
    void reEnableReplacesTheStoredPrecision() {
        String microStreamArn = given()
            .header("X-Amz-Target", "Kinesis_20131202.DescribeStreamSummary")
            .contentType(KINESIS_CONTENT_TYPE)
            .body("""
                {"StreamName": "ddb-streaming-micro"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().jsonPath().getString("StreamDescriptionSummary.StreamARN");

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DisableKinesisStreamingDestination")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("{\"TableName\": \"MicroTable\", \"StreamArn\": \"" + microStreamArn + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            // Disable reports the precision the destination still carries, not the default.
            .body("EnableKinesisStreamingConfiguration.ApproximateCreationDateTimePrecision",
                    equalTo("MICROSECOND"));

        // No configuration on re-enable means the AWS default, not the previously stored MICROSECOND.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.EnableKinesisStreamingDestination")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("{\"TableName\": \"MicroTable\", \"StreamArn\": \"" + microStreamArn + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("EnableKinesisStreamingConfiguration.ApproximateCreationDateTimePrecision", equalTo("MILLISECOND"));

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DescribeKinesisStreamingDestination")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "MicroTable"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("KinesisDataStreamDestinations.size()", equalTo(1))
            .body("KinesisDataStreamDestinations[0].DestinationStatus", equalTo("ACTIVE"))
            .body("KinesisDataStreamDestinations[0].ApproximateCreationDateTimePrecision", equalTo("MILLISECOND"));
    }
}
