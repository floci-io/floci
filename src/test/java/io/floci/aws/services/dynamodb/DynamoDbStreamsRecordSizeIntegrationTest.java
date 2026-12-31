package io.floci.aws.services.dynamodb;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;
import software.amazon.awssdk.services.dynamodb.model.ShardIteratorType;
import software.amazon.awssdk.services.dynamodb.model.StreamViewType;
import software.amazon.awssdk.services.dynamodb.streams.DynamoDbStreamsClient;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@code SizeBytes} of a stream record: the size of its keys and images. The items and sizes are those of the sample
 * records in the AWS documentation.
 */
@QuarkusTest
class DynamoDbStreamsRecordSizeIntegrationTest {

    private DynamoDbClient ddb;
    private DynamoDbStreamsClient streams;
    private String tableName;
    private String streamArn;

    @BeforeEach
    void openClients() {
        ddb = AwsTestClients.create(DynamoDbClient.builder(), "test", Region.US_EAST_1);
        streams = AwsTestClients.create(DynamoDbStreamsClient.builder(), "test", Region.US_EAST_1);
        tableName = "StreamRecordSize-" + UUID.randomUUID();
    }

    @AfterEach
    void deleteTableAndCloseClients() {
        try (DynamoDbStreamsClient streamsClient = streams; DynamoDbClient ddbClient = ddb) {
            ddbClient.deleteTable(b -> b.tableName(tableName));
        }
    }

    /** The insert, modify and remove records of the Lambda developer guide's "Using AWS Lambda with DynamoDB". */
    @Test
    void sizeCountsTheKeysAndBothImages() {
        assertSizesOfInsertModifyAndRemove(StreamViewType.NEW_AND_OLD_IMAGES, 26L, 59L, 38L);
    }

    /** The insert, modify and remove above, counted with the one image each of these view types includes. */
    @Test
    void sizeCountsOnlyTheNewImageOfANewImageStream() {
        assertSizesOfInsertModifyAndRemove(StreamViewType.NEW_IMAGE, 26L, 38L, 5L);
    }

    @Test
    void sizeCountsOnlyTheOldImageOfAnOldImageStream() {
        assertSizesOfInsertModifyAndRemove(StreamViewType.OLD_IMAGE, 5L, 26L, 38L);
    }

    /** The sample response of the GetRecords API reference. */
    @Test
    void sizeOfAKeysOnlyRecordCountsTheKeys() {
        createTable(StreamViewType.KEYS_ONLY, ScalarAttributeType.S, "ForumName", "Subject");
        Map<String, AttributeValue> key = Map.of("ForumName", AttributeValue.fromS("DynamoDB"),
                "Subject", AttributeValue.fromS("DynamoDB Thread 1"));
        put(key);
        put(Map.of("ForumName", key.get("ForumName"), "Subject", key.get("Subject"),
                "Message", AttributeValue.fromS("not in the record")));
        delete(key);

        assertEquals(List.of(41L, 41L, 41L), recordSizes());
    }

    /** The example event of the DynamoDB developer guide's second Streams and Lambda tutorial. */
    @Test
    void sizeOfANewItemWithSeveralAttributes() {
        createTable(StreamViewType.NEW_AND_OLD_IMAGES, ScalarAttributeType.S, "PK", "SK");
        put(Map.of("PK", AttributeValue.fromS("COMPANY#1000"),
                "SK", AttributeValue.fromS("PRODUCT#CHOCOLATE#DARK#1000"),
                "company_id", AttributeValue.fromS("1000"),
                "product_id", AttributeValue.fromS("1000"),
                "fabric", AttributeValue.fromS("Florida Chocolates"),
                "state", AttributeValue.fromS("FL"),
                "type", AttributeValue.fromS(""),
                "quantity", AttributeValue.fromN("50"),
                "price", AttributeValue.fromN("15"),
                "stores", AttributeValue.fromN("5")));

        assertEquals(List.of(174L), recordSizes());
    }

    private void assertSizesOfInsertModifyAndRemove(StreamViewType viewType, Long insert, Long modify, Long remove) {
        createTable(viewType, ScalarAttributeType.N, "Id");
        AttributeValue id = AttributeValue.fromN("101");
        put(Map.of("Id", id, "Message", AttributeValue.fromS("New item!")));
        put(Map.of("Id", id, "Message", AttributeValue.fromS("This item has changed")));
        delete(Map.of("Id", id));

        assertEquals(List.of(insert, modify, remove), recordSizes());
    }

    private void createTable(StreamViewType viewType, ScalarAttributeType keyAttributeType, String... keys) {
        List<KeySchemaElement> schema = new ArrayList<>();
        List<AttributeDefinition> definitions = new ArrayList<>();
        for (String key : keys) {
            schema.add(KeySchemaElement.builder().attributeName(key)
                    .keyType(schema.isEmpty() ? KeyType.HASH : KeyType.RANGE).build());
            definitions.add(AttributeDefinition.builder().attributeName(key).attributeType(keyAttributeType).build());
        }
        streamArn = ddb.createTable(b -> b.tableName(tableName).keySchema(schema).attributeDefinitions(definitions)
                        .billingMode(BillingMode.PAY_PER_REQUEST)
                        .streamSpecification(s -> s.streamEnabled(true).streamViewType(viewType)))
                .tableDescription().latestStreamArn();
    }

    private void put(Map<String, AttributeValue> item) {
        ddb.putItem(b -> b.tableName(tableName).item(item));
    }

    private void delete(Map<String, AttributeValue> key) {
        ddb.deleteItem(b -> b.tableName(tableName).key(key));
    }

    private List<Long> recordSizes() {
        String shardId = streams.describeStream(b -> b.streamArn(streamArn))
                .streamDescription().shards().getFirst().shardId();
        String iterator = streams.getShardIterator(b -> b.streamArn(streamArn).shardId(shardId)
                .shardIteratorType(ShardIteratorType.TRIM_HORIZON)).shardIterator();
        return streams.getRecords(b -> b.shardIterator(iterator)).records().stream()
                .map(record -> record.dynamodb().sizeBytes()).toList();
    }
}
