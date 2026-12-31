package io.floci.aws.services.dynamodb;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.DynamoDbTableFixtures;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.Record;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;
import software.amazon.awssdk.services.dynamodb.model.StreamViewType;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;
import software.amazon.awssdk.services.dynamodb.streams.DynamoDbStreamsClient;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@QuarkusTest
class DynamoDbStreamsUpdateItemEventNameIntegrationTest {

    private static final String SET_NAME = "SET #name = :name";
    private static final Map<String, String> NAME = Map.of("#name", "name");

    private DynamoDbClient ddb;
    private DynamoDbStreamsClient streams;
    private String tableName;
    private String streamArn;

    @BeforeEach
    void createTableWithStream() {
        ddb = AwsTestClients.create(DynamoDbClient.builder(), "test", Region.US_EAST_1);
        streams = AwsTestClients.create(DynamoDbStreamsClient.builder(), "test", Region.US_EAST_1);
        tableName = "StreamEventName-" + UUID.randomUUID();
        streamArn = DynamoDbTableFixtures.createTableWithStream(ddb, tableName, StreamViewType.NEW_AND_OLD_IMAGES,
                ScalarAttributeType.S, "pk");
    }

    @AfterEach
    void deleteTableAndCloseClients() {
        try (DynamoDbStreamsClient streamsClient = streams; DynamoDbClient ddbClient = ddb) {
            ddbClient.deleteTable(b -> b.tableName(tableName));
        }
    }

    @Test
    void updateItemThatCreatesTheItemIsAnInsertAndASecondUpdateIsAModify() {
        update("vehicle-1", "added");
        update("vehicle-1", "renamed");

        List<Record> records = recordsFor("vehicle-1");

        assertEquals(List.of("INSERT", "MODIFY"), records.stream().map(Record::eventNameAsString).toList());
        Record insert = records.get(0);
        assertFalse(insert.dynamodb().hasOldImage(), insert.toString());
        assertEquals("added", insert.dynamodb().newImage().get("name").s());
        Record modify = records.get(1);
        assertEquals("added", modify.dynamodb().oldImage().get("name").s());
        assertEquals("renamed", modify.dynamodb().newImage().get("name").s());
    }

    @Test
    void transactionalUpdateThatCreatesTheItemIsAnInsert() {
        ddb.transactWriteItems(b -> b.transactItems(TransactWriteItem.builder()
                .update(u -> u.tableName(tableName)
                        .key(key("vehicle-2"))
                        .updateExpression(SET_NAME)
                        .expressionAttributeNames(NAME)
                        .expressionAttributeValues(nameValue("added")))
                .build()));

        List<Record> records = recordsFor("vehicle-2");

        assertEquals(List.of("INSERT"), records.stream().map(Record::eventNameAsString).toList());
        assertFalse(records.get(0).dynamodb().hasOldImage(), records.get(0).toString());
    }

    private void update(String pk, String name) {
        ddb.updateItem(b -> b.tableName(tableName)
                .key(key(pk))
                .updateExpression(SET_NAME)
                .expressionAttributeNames(NAME)
                .expressionAttributeValues(nameValue(name)));
    }

    private static Map<String, AttributeValue> key(String pk) {
        return Map.of("pk", AttributeValue.fromS(pk));
    }

    private static Map<String, AttributeValue> nameValue(String name) {
        return Map.of(":name", AttributeValue.fromS(name));
    }

    private List<Record> recordsFor(String pk) {
        return DynamoDbTableFixtures.readStream(streams, streamArn).stream()
                .filter(record -> pk.equals(record.dynamodb().keys().get("pk").s())).toList();
    }
}
