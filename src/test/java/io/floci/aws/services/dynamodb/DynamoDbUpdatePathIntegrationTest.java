package io.floci.aws.services.dynamodb;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.DynamoDbException;
import software.amazon.awssdk.services.dynamodb.model.ReturnValue;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.DynamoDbTableFixtures.createKeyedTable;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class DynamoDbUpdatePathIntegrationTest {

    private DynamoDbClient ddb;
    private String tableName;

    @BeforeEach
    void createTable() {
        ddb = AwsTestClients.create(DynamoDbClient.builder(), "test", Region.US_EAST_1);
        tableName = "update-path-" + UUID.randomUUID();
        createKeyedTable(ddb, tableName);
    }

    @AfterEach
    void deleteTableAndCloseClient() {
        try (DynamoDbClient client = ddb) {
            client.deleteTable(b -> b.tableName(tableName));
        }
    }

    @Test
    void everyListIndexAddressesTheListAsItWas() {
        putList("lists-1", "a", "b", "c");

        ddb.updateItem(b -> b.tableName(tableName).key(key("lists-1"))
                .updateExpression("REMOVE l[0] SET l[1] = :x")
                .expressionAttributeValues(Map.of(":x", AttributeValue.fromS("X"))));

        assertEquals(List.of("X", "c"), listOf("lists-1"));
    }

    @Test
    void appendsLandInIndexOrderAfterTheRemovals() {
        putList("lists-2", "a", "b", "c", "d", "e");

        ddb.updateItem(b -> b.tableName(tableName).key(key("lists-2"))
                .updateExpression("SET l[7] = :x, l[5] = :y REMOVE l[1], l[3]")
                .expressionAttributeValues(Map.of(":x", AttributeValue.fromS("X"), ":y", AttributeValue.fromS("Y"))));

        assertEquals(List.of("a", "c", "e", "Y", "X"), listOf("lists-2"));
    }

    @Test
    void updatedNewReadsTheTouchedIndexesOfTheNewList() {
        putList("lists-3", "a", "b", "c", "d", "e");

        Map<String, AttributeValue> updated = ddb.updateItem(b -> b.tableName(tableName).key(key("lists-3"))
                .updateExpression("REMOVE l[0] SET l[1] = :x")
                .expressionAttributeValues(Map.of(":x", AttributeValue.fromS("X")))
                .returnValues(ReturnValue.UPDATED_NEW)).attributes();

        assertEquals(List.of("X", "c"), updated.get("l").l().stream().map(AttributeValue::s).toList());
    }

    @Test
    void removeThroughAMissingParentIsRefusedWhenTheItemExists() {
        putList("paths-1", "a");

        DynamoDbException refusal = assertThrows(DynamoDbException.class,
                () -> ddb.updateItem(b -> b.tableName(tableName).key(key("paths-1")).updateExpression("REMOVE m.a")));

        assertEquals("ValidationException", refusal.awsErrorDetails().errorCode());
        assertEquals("The document path provided in the update expression is invalid for update",
                refusal.awsErrorDetails().errorMessage());
    }

    @Test
    void removeThroughAMissingParentDoesNothingWhenTheKeyHoldsNoItem() {
        ddb.updateItem(b -> b.tableName(tableName).key(key("paths-2")).updateExpression("REMOVE m.a"));

        assertFalse(ddb.getItem(b -> b.tableName(tableName).key(key("paths-2"))).hasItem());
    }

    @Test
    void anInvalidPathCancelsTheTransaction() {
        putList("paths-3", "a");

        TransactionCanceledException refusal = assertThrows(TransactionCanceledException.class,
                () -> ddb.transactWriteItems(b -> b.transactItems(TransactWriteItem.builder()
                        .update(u -> u.tableName(tableName).key(key("paths-3")).updateExpression("REMOVE m.a"))
                        .build())));

        assertEquals("ValidationError", refusal.cancellationReasons().get(0).code());
        assertEquals("The document path provided in the update expression is invalid for update",
                refusal.cancellationReasons().get(0).message());
    }

    private void putList(String pk, String... elements) {
        List<AttributeValue> list = Arrays.stream(elements).map(AttributeValue::fromS).toList();
        ddb.putItem(b -> b.tableName(tableName)
                .item(Map.of("pk", AttributeValue.fromS(pk), "l", AttributeValue.fromL(list))));
    }

    private List<String> listOf(String pk) {
        return ddb.getItem(b -> b.tableName(tableName).key(key(pk))).item().get("l").l().stream()
                .map(AttributeValue::s)
                .toList();
    }

    private static Map<String, AttributeValue> key(String key) {
        return Map.of("pk", AttributeValue.fromS(key));
    }
}
