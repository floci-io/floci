package io.floci.aws.services.dynamodb;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import io.restassured.config.EncoderConfig;
import io.restassured.http.ContentType;
import io.restassured.parsing.Parser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.Record;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;
import software.amazon.awssdk.services.dynamodb.model.Shard;
import software.amazon.awssdk.services.dynamodb.model.ShardIteratorType;
import software.amazon.awssdk.services.dynamodb.model.StreamViewType;
import software.amazon.awssdk.services.dynamodb.streams.DynamoDbStreamsClient;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class DynamoDbStreamsAtTimestampIntegrationTest {

    private static final String JSON_1_0 = "application/x-amz-json-1.0";

    private DynamoDbClient ddb;
    private DynamoDbStreamsClient streams;
    private String tableName;
    private String streamArn;

    @BeforeAll
    static void registerJsonParser() {
        RestAssured.registerParser(JSON_1_0, Parser.JSON);
    }

    @BeforeEach
    void createTableWithStream() {
        ddb = AwsTestClients.create(DynamoDbClient.builder(), "test", Region.US_EAST_1);
        streams = AwsTestClients.create(DynamoDbStreamsClient.builder(), "test", Region.US_EAST_1);
        tableName = "StreamAtTimestamp-" + UUID.randomUUID();
        streamArn = ddb.createTable(b -> b.tableName(tableName)
                        .keySchema(KeySchemaElement.builder().attributeName("pk").keyType(KeyType.HASH).build())
                        .attributeDefinitions(AttributeDefinition.builder()
                                .attributeName("pk").attributeType(ScalarAttributeType.S).build())
                        .billingMode(BillingMode.PAY_PER_REQUEST)
                        .streamSpecification(s -> s.streamEnabled(true)
                                .streamViewType(StreamViewType.KEYS_ONLY)))
                .tableDescription().latestStreamArn();
    }

    @AfterEach
    void deleteTableAndCloseClients() {
        try (DynamoDbStreamsClient streamsClient = streams; DynamoDbClient ddbClient = ddb) {
            ddbClient.deleteTable(b -> b.tableName(tableName));
        }
    }

    @Test
    void atTimestampReadsTheRecordsWrittenAtOrAfterTheTime() {
        Instant beforeWrites = Instant.now().minusSeconds(60);
        put("a");
        put("b");
        Instant afterWrites = Instant.now().plusMillis(1);

        assertEquals(2, recordsAt(beforeWrites).size());
        assertEquals(0, recordsAt(afterWrites).size());
    }

    @Test
    void aStringTimestampIsASerializationExceptionOverHttp() {
        String shardId = streams.describeStream(b -> b.streamArn(streamArn))
                .streamDescription().shards().getFirst().shardId();

        given()
                .config(RestAssured.config().encoderConfig(
                        EncoderConfig.encoderConfig().encodeContentTypeAs(JSON_1_0, ContentType.TEXT)))
                .header("X-Amz-Target", "DynamoDBStreams_20120810.GetShardIterator")
                .contentType(JSON_1_0)
                .header("Authorization",
                        "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/dynamodb/aws4_request")
                .body("{\"StreamArn\":\"" + streamArn + "\",\"ShardId\":\"" + shardId
                        + "\",\"ShardIteratorType\":\"AT_TIMESTAMP\",\"Timestamp\":\"yesterday\"}")
        .when().post("/")
        .then()
                .statusCode(400)
                .body("__type", equalTo("SerializationException"));
    }

    private void put(String pk) {
        ddb.putItem(b -> b.tableName(tableName).item(Map.of("pk", AttributeValue.fromS(pk))));
    }

    private List<Record> recordsAt(Instant timestamp) {
        List<Record> records = new ArrayList<>();
        for (Shard shard : streams.describeStream(b -> b.streamArn(streamArn)).streamDescription().shards()) {
            String iterator = streams.getShardIterator(b -> b.streamArn(streamArn)
                    .shardId(shard.shardId())
                    .shardIteratorType(ShardIteratorType.AT_TIMESTAMP)
                    .timestamp(timestamp)).shardIterator();
            records.addAll(streams.getRecords(b -> b.shardIterator(iterator)).records());
        }
        return records;
    }
}
