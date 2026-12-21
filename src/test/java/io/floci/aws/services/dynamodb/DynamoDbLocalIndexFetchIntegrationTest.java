package io.floci.aws.services.dynamodb;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.ComparisonOperator;
import software.amazon.awssdk.services.dynamodb.model.Condition;
import software.amazon.awssdk.services.dynamodb.model.ConsumedCapacity;
import software.amazon.awssdk.services.dynamodb.model.CreateTableRequest;
import software.amazon.awssdk.services.dynamodb.model.DynamoDbException;
import software.amazon.awssdk.services.dynamodb.model.ExecuteStatementRequest;
import software.amazon.awssdk.services.dynamodb.model.ExecuteStatementResponse;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.LocalSecondaryIndex;
import software.amazon.awssdk.services.dynamodb.model.Projection;
import software.amazon.awssdk.services.dynamodb.model.ProjectionType;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryResponse;
import software.amazon.awssdk.services.dynamodb.model.ReturnConsumedCapacity;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;
import software.amazon.awssdk.services.dynamodb.model.ScanRequest;
import software.amazon.awssdk.services.dynamodb.model.ScanResponse;
import software.amazon.awssdk.services.dynamodb.model.Select;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class DynamoDbLocalIndexFetchIntegrationTest {

    private record Units(double table, double index) {}

    private static final List<String> CREATED = new ArrayList<>();
    private static DynamoDbClient client;
    private static String table;
    private static String pages;

    @BeforeEach
    void createTables() {
        if (client != null) {
            return;
        }
        client = AwsTestClients.create(DynamoDbClient.builder(), "test", Region.US_EAST_1);
        table = createTable();
        pages = createTable();
        put(table, "p9", 1024, 5120, 9216);
        put(table, "p22", 4096);
        put(table, "p1", 4097, 300);
        put(table, "p0", 12289);
        put(pages, "q", IntStream.generate(() -> 77824).limit(16).toArray());
    }

    @AfterAll
    static void close() {
        try {
            for (String name : CREATED) {
                client.deleteTable(r -> r.tableName(name));
            }
        } finally {
            client.close();
        }
    }

    @ParameterizedTest
    @CsvSource({"sk,0", "small,6", "'sk, small',6", "nope,6", "small.x,6"})
    void queryOnKeysOnlyFetchesForAnUnprojectedRoot(String projection, double expected) {
        assertEquals(new Units(expected, 1), query("keys", "p9", true, r -> r.projectionExpression(projection)));
    }

    @Test
    void queryFiguresOfTheOtherShapes() {
        assertEquals(new Units(0, 1), query("keys", "p9", true, r -> { }));
        assertEquals(new Units(0, 1), query("keys", "p9", true, r -> r.select(Select.COUNT)));
        assertEquals(new Units(0, 1), query("keys", "p9", true, r -> r.select(Select.ALL_PROJECTED_ATTRIBUTES)));
        assertEquals(new Units(6, 1), query("keys", "p9", true, r -> r.select(Select.ALL_ATTRIBUTES)));
        assertEquals(new Units(3, 0.5), query("keys", "p9", false, r -> r.projectionExpression("small")));
        assertEquals(new Units(0, 1), query("incl", "p9", true, r -> r.projectionExpression("inc")));
        assertEquals(new Units(0, 1), query("incl", "p9", true, r -> r.projectionExpression("inc.x")));
        assertEquals(new Units(6, 1), query("incl", "p9", true, r -> r.projectionExpression("small")));
        assertEquals(new Units(1, 1), query("keys", "missing", true, r -> r.projectionExpression("small")));
        assertEquals(new Units(6, 1), query("keys", "p9", true, r -> r.filterExpression("sk > :z")
                .projectionExpression("d").expressionAttributeValues(Map.of(":p", text("p9"), ":z", text("0")))));
        QueryResponse legacy = client.query(r -> r.tableName(table).indexName("keys").consistentRead(true)
                .keyConditions(Map.of("pk", Condition.builder().comparisonOperator(ComparisonOperator.EQ)
                        .attributeValueList(text("p9")).build()))
                .attributesToGet("d").returnConsumedCapacity(ReturnConsumedCapacity.INDEXES));
        assertEquals(new Units(6, 1), units(legacy.consumedCapacity(), "keys"));
    }

    @Test
    void readsOfATableWithoutItemsChargeTheTable() {
        String empty = createTable();

        assertEquals(new Units(1, 1), query("keys", "p9", true, r -> r.tableName(empty).projectionExpression("small")));
        assertEquals(new Units(4, 4), scan("keys", true, r -> r.tableName(empty).projectionExpression("small")));
    }

    @Test
    void queryFilterOnAnUnprojectedAttributeIsRefused() {
        assertThrows(DynamoDbException.class, () -> query("keys", "p9", true, r -> r.projectionExpression("d")
                .filterExpression("small = :g").expressionAttributeValues(
                        Map.of(":p", text("p9"), ":g", text("g1")))));
    }

    @Test
    void scanChargesEveryRowAndEveryPartitionWithoutRows() {
        assertEquals(new Units(15, 4), scan("keys", true, r -> r.projectionExpression("small")));
        assertEquals(new Units(1, 1), scan("keys", true, r -> r.projectionExpression("small").segment(2).totalSegments(4)));
        List<Units> walked = new ArrayList<>();
        Map<String, AttributeValue> cursor = null;
        do {
            ScanResponse response = client.scan(ScanRequest.builder().tableName(table).indexName("keys")
                    .projectionExpression("small").limit(1).exclusiveStartKey(cursor).consistentRead(true)
                    .returnConsumedCapacity(ReturnConsumedCapacity.INDEXES).build());
            walked.add(units(response.consumedCapacity(), "keys"));
            cursor = response.hasLastEvaluatedKey() ? response.lastEvaluatedKey() : null;
        } while (cursor != null);
        assertEquals(List.of(1.0, 1.0, 2.0, 3.0, 3.0, 1.0, 6.0, 1.0), walked.stream().map(Units::table).toList());
        assertEquals(List.of(1.0, 1.0, 1.0, 1.0, 2.0, 1.0, 3.0, 1.0), walked.stream().map(Units::index).toList());
    }

    @ParameterizedTest
    @CsvSource({"small = :g,0,7", "attribute_not_exists(d),7,0"})
    void scanFilterSeesTheWholeItemOnlyWithAFetch(String filter, int withoutFetch, int withFetch) {
        Map<String, AttributeValue> values = filter.contains(":g") ? Map.of(":g", text("g1")) : null;
        Consumer<ScanRequest.Builder> base = r -> r.filterExpression(filter).expressionAttributeValues(values);
        assertEquals(withoutFetch, rows("keys", base));
        assertEquals(withFetch, rows("keys", base.andThen(r -> r.projectionExpression("d"))));
    }

    @Test
    void scanFilterOfTheLegacyApiSeesTheWholeItemOnlyWithAFetch() {
        Map<String, Condition> filter = Map.of("small", Condition.builder().comparisonOperator(ComparisonOperator.EQ)
                .attributeValueList(text("g1")).build());
        assertEquals(0, rows("keys", r -> r.scanFilter(filter).attributesToGet("sk")));
        assertEquals(7, rows("keys", r -> r.scanFilter(filter).attributesToGet("d")));
    }

    @Test
    void statementFetchesForAnUnprojectedColumn() {
        String keys = "SELECT %s FROM \"" + table + "\".\"keys\"";
        assertEquals(new Units(15, 4), statement(keys.formatted("small"), true));
        assertEquals(7, statementRows(keys.formatted("small") + " WHERE small = 'g1'"));
        assertEquals(0, statementRows(keys.formatted("sk") + " WHERE small = 'g1'"));
        assertEquals(new Units(10, 3), statement(keys.formatted("small") + " WHERE pk IN ['p9', 'p1', 'zz']", true));
    }

    @ParameterizedTest
    @ValueSource(strings = {"d", "ALL_ATTRIBUTES"})
    void pageCountsTheIndexEntryWithItsRow(String request) {
        boolean projection = "d".equals(request);
        assertEquals(List.of(14, 2), queryPages(pages, "keys",
                r -> r.projectionExpression(projection ? "d" : null).select(projection ? null : Select.ALL_ATTRIBUTES)));
        assertEquals(List.of(14, 2), scanPages("keys",
                r -> r.projectionExpression(projection ? "d" : null).select(projection ? null : Select.ALL_ATTRIBUTES)));
        assertEquals(List.of(16), queryPages(pages, "keys", r -> { }));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " WHERE pk = 'q'", " WHERE pk IN ['zz', 'q']"})
    void statementPageCountsTheIndexEntryWithItsRow(String where) {
        String statement = "SELECT d FROM \"" + pages + "\".\"keys\"" + where;
        List<Integer> sizes = new ArrayList<>();
        String token = null;
        do {
            ExecuteStatementResponse response = client.executeStatement(
                    ExecuteStatementRequest.builder().statement(statement).nextToken(token).build());
            sizes.add(response.items().size());
            token = response.nextToken();
        } while (token != null);
        assertEquals(List.of(14, 2), sizes);
    }

    @Test
    void pageCountsTheProjectedAttributeOfAnIncludeIndex() {
        String name = createTable();
        for (int i = 0; i < 15; i++) {
            put(name, item("q", String.valueOf(i), "i" + "x".repeat(49999), 100000));
        }
        assertEquals(List.of(7, 7, 1), queryPages(name, "incl", r -> r.projectionExpression("small")));
    }

    private static String createTable() {
        String name = "lsi-fetch-" + UUID.randomUUID();
        Projection keys = Projection.builder().projectionType(ProjectionType.KEYS_ONLY).build();
        Projection include = Projection.builder().projectionType(ProjectionType.INCLUDE).nonKeyAttributes("inc").build();
        client.createTable(CreateTableRequest.builder().tableName(name).billingMode(BillingMode.PAY_PER_REQUEST)
                .keySchema(element("pk", KeyType.HASH), element("sk", KeyType.RANGE))
                .attributeDefinitions(definition("pk"), definition("sk"), definition("l"))
                .localSecondaryIndexes(lsi("keys", keys), lsi("incl", include)).build());
        CREATED.add(name);
        return name;
    }

    private static LocalSecondaryIndex lsi(String name, Projection projection) {
        return LocalSecondaryIndex.builder().indexName(name).projection(projection)
                .keySchema(element("pk", KeyType.HASH), element("l", KeyType.RANGE)).build();
    }

    private static void put(String name, String pk, int... sizes) {
        for (int i = 0; i < sizes.length; i++) {
            put(name, item(pk, String.valueOf(i), "i" + i, sizes[i]));
        }
    }

    private static void put(String name, Map<String, AttributeValue> item) {
        client.putItem(r -> r.tableName(name).item(item));
    }

    private static Map<String, AttributeValue> item(String pk, String sk, String inc, int size) {
        int fixed = 2 + pk.length() + 2 + sk.length() + 1 + sk.length() + 7 + 3 + inc.length() + 1;
        Map<String, AttributeValue> item = new HashMap<>();
        item.put("pk", text(pk));
        item.put("sk", text(sk));
        item.put("l", text(sk));
        item.put("small", text("g1"));
        item.put("inc", text(inc));
        item.put("d", text("x".repeat(size - fixed)));
        return item;
    }

    private static Units query(String index, String pk, boolean consistent, Consumer<QueryRequest.Builder> options) {
        QueryRequest.Builder request = QueryRequest.builder().tableName(table).indexName(index)
                .keyConditionExpression("pk = :p").expressionAttributeValues(Map.of(":p", text(pk)))
                .consistentRead(consistent).returnConsumedCapacity(ReturnConsumedCapacity.INDEXES);
        options.accept(request);
        return units(client.query(request.build()).consumedCapacity(), index);
    }

    private static Units scan(String index, boolean consistent, Consumer<ScanRequest.Builder> options) {
        ScanRequest.Builder request = ScanRequest.builder().tableName(table).indexName(index)
                .consistentRead(consistent).returnConsumedCapacity(ReturnConsumedCapacity.INDEXES);
        options.accept(request);
        return units(client.scan(request.build()).consumedCapacity(), index);
    }

    private static int rows(String index, Consumer<ScanRequest.Builder> options) {
        ScanRequest.Builder request = ScanRequest.builder().tableName(table).indexName(index);
        options.accept(request);
        return client.scan(request.build()).count();
    }

    private static Units statement(String statement, boolean consistent) {
        return units(client.executeStatement(r -> r.statement(statement).consistentRead(consistent)
                .returnConsumedCapacity(ReturnConsumedCapacity.INDEXES)).consumedCapacity(), "keys");
    }

    private static int statementRows(String statement) {
        return client.executeStatement(r -> r.statement(statement)).items().size();
    }

    private static List<Integer> queryPages(String name, String index, Consumer<QueryRequest.Builder> options) {
        List<Integer> sizes = new ArrayList<>();
        Map<String, AttributeValue> cursor = null;
        do {
            QueryRequest.Builder request = QueryRequest.builder().tableName(name).indexName(index)
                    .keyConditionExpression("pk = :p").expressionAttributeValues(Map.of(":p", text("q")))
                    .exclusiveStartKey(cursor);
            options.accept(request);
            QueryResponse response = client.query(request.build());
            sizes.add(response.count());
            cursor = response.hasLastEvaluatedKey() ? response.lastEvaluatedKey() : null;
        } while (cursor != null);
        return sizes;
    }

    private static List<Integer> scanPages(String index, Consumer<ScanRequest.Builder> options) {
        List<Integer> sizes = new ArrayList<>();
        Map<String, AttributeValue> cursor = null;
        do {
            ScanRequest.Builder request = ScanRequest.builder().tableName(pages).indexName(index)
                    .exclusiveStartKey(cursor);
            options.accept(request);
            ScanResponse response = client.scan(request.build());
            sizes.add(response.count());
            cursor = response.hasLastEvaluatedKey() ? response.lastEvaluatedKey() : null;
        } while (cursor != null);
        return sizes;
    }

    private static Units units(ConsumedCapacity capacity, String index) {
        return new Units(capacity.table().capacityUnits(),
                capacity.localSecondaryIndexes().get(index).capacityUnits());
    }

    private static AttributeDefinition definition(String name) {
        return AttributeDefinition.builder().attributeName(name).attributeType(ScalarAttributeType.S).build();
    }

    private static KeySchemaElement element(String name, KeyType type) {
        return KeySchemaElement.builder().attributeName(name).keyType(type).build();
    }

    private static AttributeValue text(String value) {
        return AttributeValue.builder().s(value).build();
    }
}
