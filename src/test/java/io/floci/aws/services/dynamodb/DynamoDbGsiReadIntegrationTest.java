package io.floci.aws.services.dynamodb;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeAction;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.AttributeValueUpdate;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.ComparisonOperator;
import software.amazon.awssdk.services.dynamodb.model.Condition;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.DynamoDbException;
import software.amazon.awssdk.services.dynamodb.model.GlobalSecondaryIndex;
import software.amazon.awssdk.services.dynamodb.model.GlobalSecondaryIndexDescription;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ProjectionType;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryResponse;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;
import software.amazon.awssdk.services.dynamodb.model.ScanResponse;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;
import software.amazon.awssdk.services.dynamodb.model.UpdateTableRequest;
import software.amazon.awssdk.services.dynamodb.model.WriteRequest;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A global secondary index follows the writes to its table. A test about writes reads the index first, so that they
 * reach an index that is already in use. The others let their first read build it.
 */
@QuarkusTest
class DynamoDbGsiReadIntegrationTest {

    private static final String INDEX = "byGroup";

    private final String table = "gsi-read-" + UUID.randomUUID();
    private DynamoDbClient client;

    @BeforeEach
    void createTable() {
        client = AwsTestClients.create(DynamoDbClient.builder(), "test", Region.US_EAST_1);
        createTable(index(INDEX, "g", "n"));
    }

    @AfterEach
    void deleteTable() {
        try {
            client.deleteTable(r -> r.tableName(table));
        } finally {
            client.close();
        }
    }

    @Test
    void anItemMovesWithItsIndexKeyAndLeavesTheIndexWithoutIt() {
        put("a", "g1", 1);
        put("b", "g1", 2);
        assertEquals(List.of("a", "b"), query("g1"));

        update("a", "SET n = :v", Map.of(":v", n("3")));
        assertEquals(List.of("b", "a"), query("g1"));
        update("a", "SET g = :v", Map.of(":v", s("g2")));
        assertEquals(List.of("b"), query("g1"));
        assertEquals(List.of("a"), query("g2"));

        // The index holds only items that have every index key attribute.
        client.updateItem(r -> r.tableName(table).key(Map.of("id", s("a"))).updateExpression("REMOVE n"));
        assertEquals(List.of(), query("g2"));
        assertEquals(List.of("b"), scan(null, null));
        update("a", "SET n = :v", Map.of(":v", n("0")));
        assertEquals(List.of("a"), query("g2"));

        client.deleteItem(r -> r.tableName(table).key(Map.of("id", s("b"))));
        assertEquals(List.of(), query("g1"));
        assertEquals(List.of("a"), scan(null, null));
    }

    @Test
    void aReadReturnsTheCurrentAttributesOfAnItemWhoseIndexKeyStays() {
        put("a", "g1", 1);
        assertEquals(List.of("a"), query("g1"));

        update("a", "SET color = :v", Map.of(":v", s("red")));

        assertEquals("red", client.query(request("g1", null, null)).items().getFirst().get("color").s());
    }

    @Test
    void aRefusedWriteLeavesTheIndexAsItWas() {
        put("a", "g1", 1);
        put("b", "g1", 2);
        assertEquals(List.of("a", "b"), query("g1"));

        assertThrows(ConditionalCheckFailedException.class, () -> client.putItem(r -> r.tableName(table)
                .item(item("a", "g2", 9)).conditionExpression("attribute_not_exists(id)")));
        assertThrows(TransactionCanceledException.class, () -> client.transactWriteItems(r -> r.transactItems(
                t -> t.put(p -> p.tableName(table).item(item("a", "g2", 9))),
                t -> t.delete(d -> d.tableName(table).key(Map.of("id", s("b")))
                        .conditionExpression("attribute_not_exists(id)")))));

        assertEquals(List.of("a", "b"), query("g1"));
        assertEquals(List.of(), query("g2"));
    }

    @Test
    void batchAndTransactionWritesReachTheIndex() {
        put("a", "g1", 1);
        put("b", "g1", 2);
        assertEquals(List.of("a", "b"), query("g1"));

        client.batchWriteItem(r -> r.requestItems(Map.of(table, List.of(
                WriteRequest.builder().putRequest(p -> p.item(item("c", "g1", 0))).build(),
                WriteRequest.builder().deleteRequest(d -> d.key(Map.of("id", s("a")))).build()))));
        assertEquals(List.of("c", "b"), query("g1"));

        client.transactWriteItems(r -> r.transactItems(
                t -> t.put(p -> p.tableName(table).item(item("d", "g1", 5))),
                t -> t.update(u -> u.tableName(table).key(Map.of("id", s("c"))).updateExpression("SET n = :v")
                        .expressionAttributeValues(Map.of(":v", n("9")))),
                t -> t.delete(d -> d.tableName(table).key(Map.of("id", s("b"))))));
        assertEquals(List.of("d", "c"), query("g1"));
    }

    @Test
    void parallelSegmentsReadEveryItemOnceWhileTheirCursorsStayInTheirSegment() {
        for (int i = 0; i < 40; i++) {
            put("i" + i, "g" + i, i);
        }
        assertEquals(40, scan(null, null).size());
        for (int i = 0; i < 40; i += 2) {
            put("i" + i, "moved" + i, i);
        }

        for (int segments : new int[] {1, 2, 4, 9}) {
            List<String> read = new ArrayList<>();
            for (int segment = 0; segment < segments; segment++) {
                read.addAll(scan(segment, segments));
            }
            assertEquals(40, read.size(), segments + " segments");
            assertEquals(40, new HashSet<>(read).size(), segments + " segments");
        }
    }

    @Test
    void legacyKeyConditionsPageThroughTheIndexInBothDirections() {
        for (int i = 0; i < 7; i++) {
            put("i" + i, "g1", i);
        }
        Map<String, Condition> conditions = Map.of(
                "g", Condition.builder().comparisonOperator(ComparisonOperator.EQ)
                        .attributeValueList(s("g1")).build(),
                "n", Condition.builder().comparisonOperator(ComparisonOperator.BETWEEN)
                        .attributeValueList(n("1"), n("5")).build());

        assertEquals(List.of("i1", "i2", "i3", "i4", "i5"), pages(r -> r.keyConditions(conditions), true, 2));
        assertEquals(List.of("i5", "i4", "i3", "i2", "i1"), pages(r -> r.keyConditions(conditions), false, 2));
    }

    @Test
    void aFilterAppliesAfterThePageIsRead() {
        for (int i = 0; i < 6; i++) {
            put("i" + i, "g1", i);
        }

        QueryResponse page = client.query(request("g1", 3, null).toBuilder().filterExpression("odd = :odd")
                .expressionAttributeValues(Map.of(":g", s("g1"), ":odd", n("1"))).build());

        assertEquals(1, page.count());
        assertEquals(3, page.scannedCount());
        assertEquals(Map.of("id", s("i2"), "g", s("g1"), "n", n("2")), page.lastEvaluatedKey());
    }

    @Test
    void anIndexAddedToATableReadsTheItemsThatWereThere() {
        put("a", "g1", 2);
        put("b", "g1", 1);
        assertEquals(List.of("b", "a"), query("g1"));

        client.updateTable(r -> r.tableName(table)
                .attributeDefinitions(definition("g", ScalarAttributeType.S), definition("id", ScalarAttributeType.S))
                .globalSecondaryIndexUpdates(u -> u.create(c -> c.indexName("byId")
                        .keySchema(element("g", KeyType.HASH), element("id", KeyType.RANGE))
                        .projection(p -> p.projectionType(ProjectionType.ALL)))));
        assertEquals(List.of("a", "b"), queryIndex("byId"));

        client.updateTable(r -> r.tableName(table)
                .globalSecondaryIndexUpdates(u -> u.delete(d -> d.indexName("byId"))));
        put("c", "g1", 0);
        assertEquals(List.of("c", "b", "a"), query("g1"));
    }

    @Test
    void aFaultyNewIndexIsRefusedAndNotAdded() {
        assertRefused("Attribute Name is duplicated: g", u -> u
                .attributeDefinitions(definition("g", ScalarAttributeType.S), definition("g", ScalarAttributeType.S))
                .globalSecondaryIndexUpdates(g -> g.create(c -> c.indexName("byId")
                        .keySchema(element("g", KeyType.HASH))
                        .projection(p -> p.projectionType(ProjectionType.ALL)))));
        assertRefused("One or more parameter values were invalid: Neither ReadCapacityUnits nor WriteCapacityUnits "
                + "can be specified for index: byId when BillingMode is PAY_PER_REQUEST", u -> u
                .attributeDefinitions(definition("g", ScalarAttributeType.S))
                .globalSecondaryIndexUpdates(g -> g.create(c -> c.indexName("byId")
                        .keySchema(element("g", KeyType.HASH))
                        .projection(p -> p.projectionType(ProjectionType.ALL))
                        .provisionedThroughput(t -> t.readCapacityUnits(1L).writeCapacityUnits(1L)))));
        assertEquals(List.of(INDEX), indexNames());

        client.deleteTable(r -> r.tableName(table));
        client.createTable(r -> r.tableName(table)
                .attributeDefinitions(definition("id", ScalarAttributeType.S))
                .keySchema(element("id", KeyType.HASH))
                .provisionedThroughput(t -> t.readCapacityUnits(1L).writeCapacityUnits(1L)));
        assertRefused("One or more parameter values were invalid: Both ReadCapacityUnits and WriteCapacityUnits "
                + "must be specified for index: byId", u -> u
                .attributeDefinitions(definition("g", ScalarAttributeType.S))
                .globalSecondaryIndexUpdates(g -> g.create(c -> c.indexName("byId")
                        .keySchema(element("g", KeyType.HASH))
                        .projection(p -> p.projectionType(ProjectionType.ALL)))));
        assertEquals(List.of(), indexNames());
    }

    private void assertRefused(String message, Consumer<UpdateTableRequest.Builder> change) {
        DynamoDbException refused = assertThrows(DynamoDbException.class,
                () -> client.updateTable(change.andThen(r -> r.tableName(table))));
        assertEquals("ValidationException", refused.awsErrorDetails().errorCode());
        assertEquals(message, refused.awsErrorDetails().errorMessage());
    }

    private List<String> indexNames() {
        return client.describeTable(r -> r.tableName(table)).table().globalSecondaryIndexes().stream()
                .map(GlobalSecondaryIndexDescription::indexName).toList();
    }

    @Test
    void aRecreatedTableStartsWithAnEmptyIndex() {
        put("a", "g1", 1);
        assertEquals(List.of("a"), query("g1"));

        client.deleteTable(r -> r.tableName(table));
        createTable(index(INDEX, "g", "n"));

        assertEquals(List.of(), query("g1"));
        put("b", "g1", 1);
        assertEquals(List.of("b"), query("g1"));
    }

    @Test
    void numbersWithOtherZeroesAreOnePartitionAndBinaryKeysAreOrderedByUnsignedBytes() {
        client.deleteTable(r -> r.tableName(table));
        client.createTable(r -> r.tableName(table).billingMode(BillingMode.PAY_PER_REQUEST)
                .attributeDefinitions(definition("id", ScalarAttributeType.S), definition("g", ScalarAttributeType.N),
                        definition("n", ScalarAttributeType.B))
                .keySchema(element("id", KeyType.HASH)).globalSecondaryIndexes(index(INDEX, "g", "n")));
        int[] bytes = {0x80, 0x00, 0xff, 0x7f};
        String[] sevens = {"7", "7.0", "07", "0.7E1"};
        for (int i = 0; i < bytes.length; i++) {
            String id = "i" + i;
            Map<String, AttributeValue> item = Map.of("id", s(id), "g", n(sevens[i]),
                    "n", AttributeValue.builder().b(SdkBytes.fromByteArray(new byte[] {(byte) bytes[i]})).build());
            client.putItem(r -> r.tableName(table).item(item));
        }

        for (String seven : sevens) {
            assertEquals(List.of("i1", "i3", "i0", "i2"), pages(r -> r.keyConditionExpression("g = :g")
                    .expressionAttributeValues(Map.of(":g", n(seven))), true, 1), seven);
        }
    }

    @Test
    void aWriteToOneAttributeOfAMultiAttributeKeyMovesTheItem() {
        client.deleteTable(r -> r.tableName(table));
        client.createTable(r -> r.tableName(table).billingMode(BillingMode.PAY_PER_REQUEST)
                .attributeDefinitions(definition("id", ScalarAttributeType.S), definition("g", ScalarAttributeType.S),
                        definition("h", ScalarAttributeType.S), definition("n", ScalarAttributeType.N),
                        definition("m", ScalarAttributeType.N))
                .keySchema(element("id", KeyType.HASH))
                .globalSecondaryIndexes(GlobalSecondaryIndex.builder().indexName(INDEX)
                        .keySchema(element("g", KeyType.HASH), element("h", KeyType.HASH),
                                element("n", KeyType.RANGE), element("m", KeyType.RANGE))
                        .projection(p -> p.projectionType(ProjectionType.ALL)).build()));
        for (int i = 0; i < 4; i++) {
            Map<String, AttributeValue> item = Map.of("id", s("i" + i), "g", s("g"), "h", s("h"),
                    "n", n("1"), "m", n(String.valueOf(i)));
            client.putItem(r -> r.tableName(table).item(item));
        }
        assertEquals(List.of("i0", "i1", "i2", "i3"), queryMultiAttributeKey("h"));

        update("i0", "SET m = :v", Map.of(":v", n("9")));
        update("i1", "SET h = :v", Map.of(":v", s("other")));
        update("i3", "SET n = :v", Map.of(":v", n("0")));
        client.updateItem(r -> r.tableName(table).key(Map.of("id", s("i2"))).updateExpression("REMOVE m"));

        assertEquals(List.of("i3", "i0"), queryMultiAttributeKey("h"));
        assertEquals(List.of("i1"), queryMultiAttributeKey("other"));
    }

    @Test
    void aReadPastOneMegabyteContinuesFromItsCursor() {
        String large = "x".repeat(300_000);
        List<String> all = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            Map<String, AttributeValue> item = new HashMap<>(item("i" + i, "g1", i));
            item.put("data", s(large));
            client.putItem(r -> r.tableName(table).item(item));
            all.add("i" + i);
        }

        QueryResponse query = client.query(request("g1", null, null));
        assertTrue(query.hasLastEvaluatedKey());
        assertTrue(query.count() < all.size());
        assertEquals(all, pages(r -> r.keyConditionExpression("g = :g")
                .expressionAttributeValues(Map.of(":g", s("g1"))), true, null));
        assertTrue(client.scan(r -> r.tableName(table).indexName(INDEX)).hasLastEvaluatedKey());
        assertEquals(all, scan(null, null, null));
    }

    @Test
    void keyConditionsWithNamePlaceholdersStartAtTheirBound() {
        for (int i = 0; i < 6; i++) {
            put("i" + i, "g1", i);
        }
        Map<String, List<String>> expected = Map.of(
                "#g = :g AND #n > :v", List.of("i4", "i5"),
                ":v >= #n AND :g = #g", List.of("i0", "i1", "i2", "i3"),
                "#g = :g AND #n BETWEEN :v AND :v", List.of("i3"));

        expected.forEach((condition, ids) -> {
            Consumer<QueryRequest.Builder> request = r -> r.keyConditionExpression(condition)
                    .expressionAttributeNames(Map.of("#g", "g", "#n", "n"))
                    .expressionAttributeValues(Map.of(":g", s("g1"), ":v", n("3")));
            assertEquals(ids, pages(request, true, 2), condition);
            assertEquals(ids.reversed(), pages(request, false, 2), condition);
        });
    }

    @Test
    void legacyAttributeUpdatesMoveTheItem() {
        put("a", "g1", 1);
        put("b", "g1", 2);
        assertEquals(List.of("a", "b"), query("g1"));

        updateLegacy("a", Map.of("n", AttributeValueUpdate.builder().action(AttributeAction.ADD).value(n("5")).build()));
        assertEquals(List.of("b", "a"), query("g1"));
        updateLegacy("a", Map.of("g", AttributeValueUpdate.builder().action(AttributeAction.PUT).value(s("g2")).build()));
        assertEquals(List.of("b"), query("g1"));
        assertEquals(List.of("a"), query("g2"));
        updateLegacy("b", Map.of("n", AttributeValueUpdate.builder().action(AttributeAction.DELETE).build()));
        assertEquals(List.of(), query("g1"));
        assertEquals(List.of("a"), scan(null, null));
    }

    @Test
    void aRestoredTableReadsTheBackedUpItemsApartFromItsSource() {
        put("a", "g1", 2);
        put("b", "g1", 1);
        assertEquals(List.of("b", "a"), query("g1"));
        String backup = client.createBackup(r -> r.tableName(table).backupName("gsi-read")).backupDetails().backupArn();
        put("a", "g2", 2);
        String target = table + "-restored";
        try {
            client.restoreTableFromBackup(r -> r.backupArn(backup).targetTableName(target));
            client.waiter().waitUntilTableExists(r -> r.tableName(target));

            QueryRequest restored = request("g1", null, null).toBuilder().tableName(target).build();
            assertEquals(List.of("b", "a"), ids(client.query(restored).items()));
            client.putItem(r -> r.tableName(target).item(item("c", "g1", 0)));
            assertEquals(List.of("c", "b", "a"), ids(client.query(restored).items()));
            assertEquals(List.of("b"), query("g1"));
        } finally {
            client.deleteBackup(r -> r.backupArn(backup));
            client.deleteTable(r -> r.tableName(target));
        }
    }

    @Test
    void indexesWithTheSameKeyReturnTheirOwnProjection() {
        client.deleteTable(r -> r.tableName(table));
        GlobalSecondaryIndex keysOnly = index("keysOnly", "g", "n").toBuilder()
                .projection(p -> p.projectionType(ProjectionType.KEYS_ONLY)).build();
        GlobalSecondaryIndex included = index("included", "g", "n").toBuilder()
                .projection(p -> p.projectionType(ProjectionType.INCLUDE).nonKeyAttributes("odd")).build();
        createTable(index(INDEX, "g", "n"), keysOnly, included);
        Map<String, AttributeValue> item = new HashMap<>(item("a", "g1", 1));
        item.put("color", s("red"));
        client.putItem(r -> r.tableName(table).item(item));

        Map<String, AttributeValue> key = Map.of("id", s("a"), "g", s("g1"), "n", n("1"));
        for (int read = 0; read < 2; read++) {
            assertEquals(item, client.query(request("g1", null, null)).items().getFirst());
            assertEquals(item("a", "g1", 1), client.query(request("g1", null, null).toBuilder()
                    .indexName("included").build()).items().getFirst());
            assertEquals(key, client.query(request("g1", null, null).toBuilder().indexName("keysOnly").build())
                    .items().getFirst());
        }
    }

    private void createTable(GlobalSecondaryIndex... indexes) {
        client.createTable(r -> r.tableName(table).billingMode(BillingMode.PAY_PER_REQUEST)
                .attributeDefinitions(definition("id", ScalarAttributeType.S), definition("g", ScalarAttributeType.S),
                        definition("n", ScalarAttributeType.N))
                .keySchema(element("id", KeyType.HASH)).globalSecondaryIndexes(indexes));
    }

    private void put(String id, String group, int number) {
        client.putItem(r -> r.tableName(table).item(item(id, group, number)));
    }

    private void update(String id, String expression, Map<String, AttributeValue> values) {
        client.updateItem(r -> r.tableName(table).key(Map.of("id", s(id))).updateExpression(expression)
                .expressionAttributeValues(values));
    }

    private void updateLegacy(String id, Map<String, AttributeValueUpdate> updates) {
        client.updateItem(r -> r.tableName(table).key(Map.of("id", s(id))).attributeUpdates(updates));
    }

    private QueryRequest request(String group, Integer limit, Map<String, AttributeValue> start) {
        return QueryRequest.builder().tableName(table).indexName(INDEX).keyConditionExpression("g = :g")
                .expressionAttributeValues(Map.of(":g", s(group))).limit(limit).exclusiveStartKey(start).build();
    }

    /** The items of a group, after checking that every page size and direction reads the same ones. */
    private List<String> query(String group) {
        List<String> all = ids(client.query(request(group, null, null)).items());
        Consumer<QueryRequest.Builder> condition = r -> r.keyConditionExpression("g = :g")
                .expressionAttributeValues(Map.of(":g", s(group)));
        for (Integer limit : Arrays.asList(null, 1, 2)) {
            assertEquals(all, pages(condition, true, limit));
            assertEquals(all.reversed(), pages(condition, false, limit));
        }
        return all;
    }

    private List<String> queryIndex(String index) {
        return ids(client.query(request("g1", null, null).toBuilder().indexName(index).build()).items());
    }

    private List<String> queryMultiAttributeKey(String second) {
        return pages(r -> r.keyConditionExpression("g = :g AND h = :h")
                .expressionAttributeValues(Map.of(":g", s("g"), ":h", s(second))), true, 1);
    }

    private List<String> pages(Consumer<QueryRequest.Builder> condition, boolean forward, Integer limit) {
        List<String> ids = new ArrayList<>();
        Map<String, AttributeValue> start = null;
        do {
            QueryRequest.Builder request = QueryRequest.builder().tableName(table).indexName(INDEX)
                    .scanIndexForward(forward).limit(limit).exclusiveStartKey(start);
            condition.accept(request);
            QueryResponse page = client.query(request.build());
            ids.addAll(ids(page.items()));
            start = page.hasLastEvaluatedKey() ? page.lastEvaluatedKey() : null;
        } while (start != null);
        return ids;
    }

    private List<String> scan(Integer segment, Integer totalSegments) {
        return scan(segment, totalSegments, 3);
    }

    private List<String> scan(Integer segment, Integer totalSegments, Integer limit) {
        List<String> ids = new ArrayList<>();
        Map<String, AttributeValue> start = null;
        do {
            Map<String, AttributeValue> from = start;
            ScanResponse page = client.scan(r -> r.tableName(table).indexName(INDEX).limit(limit)
                    .segment(segment).totalSegments(totalSegments).exclusiveStartKey(from));
            ids.addAll(ids(page.items()));
            start = page.hasLastEvaluatedKey() ? page.lastEvaluatedKey() : null;
        } while (start != null);
        return ids;
    }

    private static List<String> ids(List<Map<String, AttributeValue>> items) {
        return items.stream().map(item -> item.get("id").s()).toList();
    }

    private static Map<String, AttributeValue> item(String id, String group, int number) {
        return Map.of("id", s(id), "g", s(group), "n", n(String.valueOf(number)), "odd", n(String.valueOf(number % 2)));
    }

    private static GlobalSecondaryIndex index(String name, String partitionKey, String sortKey) {
        return GlobalSecondaryIndex.builder().indexName(name)
                .keySchema(element(partitionKey, KeyType.HASH), element(sortKey, KeyType.RANGE))
                .projection(p -> p.projectionType(ProjectionType.ALL)).build();
    }

    private static AttributeDefinition definition(String name, ScalarAttributeType type) {
        return AttributeDefinition.builder().attributeName(name).attributeType(type).build();
    }

    private static KeySchemaElement element(String name, KeyType type) {
        return KeySchemaElement.builder().attributeName(name).keyType(type).build();
    }

    private static AttributeValue s(String value) {
        return AttributeValue.builder().s(value).build();
    }

    private static AttributeValue n(String value) {
        return AttributeValue.builder().n(value).build();
    }
}
