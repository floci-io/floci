package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.GlobalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.PersistentStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Index reads answer what sorting the matching items of the whole table would. */
class DynamoDbGsiRowsTest {

    private static final String REGION = "us-east-1";
    private static final String TABLE = "Orders";
    private static final String INDEX = "ByGroup";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private DynamoDbService service;

    @BeforeEach
    void setUp() {
        service = new DynamoDbService(new InMemoryStorage<>());
        createTable();
    }

    private void createTable() {
        service.createTable(TABLE,
                List.of(new KeySchemaElement("pk", "HASH"), new KeySchemaElement("sk", "RANGE")),
                new ArrayList<>(List.of(new AttributeDefinition("pk", "S"), new AttributeDefinition("sk", "S"),
                        new AttributeDefinition("g", "S"), new AttributeDefinition("n", "N"))), 5L, 5L,
                List.of(new GlobalSecondaryIndex(INDEX,
                        List.of(new KeySchemaElement("g", "HASH"), new KeySchemaElement("n", "RANGE")),
                        null, "ALL", List.of())), REGION);
    }

    @Test
    void readsMatchTheSortedTableAfterRandomWrites() {
        Random random = new Random(42);
        for (int round = 0; round < 60; round++) {
            for (int write = 0; write < 25; write++) {
                randomWrite(random);
            }
            String group = "g" + random.nextInt(4);
            int limit = 1 + random.nextInt(7);
            for (boolean forward : List.of(true, false)) {
                assertEquals(expected(group, forward, 0, 9), pages(group, "g = :g", forward, limit));
                assertEquals(expected(group, forward, 3, 6),
                        pages(group, "g = :g AND n BETWEEN :lo AND :hi", forward, limit));
            }
            assertEquals(expectedScan(), scanPages(limit));
        }
    }

    @Test
    void aCursorOfADeletedItemResumesAtItsPosition() {
        for (int i = 0; i < 6; i++) {
            service.putItem(TABLE, item("p" + i, "s", "g0", i), REGION);
        }
        DynamoDbService.QueryResult first = query("g0", "g = :g", true, 3, null);
        service.deleteItem(TABLE, key("p2", "s"), REGION);
        assertEquals(List.of("p3/s", "p4/s", "p5/s"),
                names(query("g0", "g = :g", true, 5, first.lastEvaluatedKey()).items()));
        assertEquals(List.of("p1/s", "p0/s"),
                names(query("g0", "g = :g", false, 5, first.lastEvaluatedKey()).items()));
    }

    @Test
    void aPageHasNoCursorWhenOnlyRowsOutsideTheConditionFollow() {
        for (int i = 0; i < 6; i++) {
            service.putItem(TABLE, item("p" + i, "s", "g0", i), REGION);
        }
        // A Query left the cursor out here before it read from an index too.
        // n BETWEEN 3 AND 6 matches 3, 4 and 5, and backward the rows 2, 1 and 0 follow the last match.
        assertNull(query("g0", "g = :g AND n BETWEEN :lo AND :hi", false, 3, null).lastEvaluatedKey());
        assertEquals("5", query("g0", "g = :g AND n BETWEEN :lo AND :hi", true, 3, null)
                .lastEvaluatedKey().path("n").path("N").asString());
    }

    @Test
    void aRecreatedIndexWithAnotherKeyReadsItsOwnRows() {
        service.putItem(TABLE, item("p0", "s", "g0", 1), REGION);
        assertEquals(1, query("g0", "g = :g", true, 5, null).items().size());
        service.updateTable(TABLE, null, null, List.of(), List.of(INDEX), List.of(), REGION);
        service.updateTable(TABLE, null, null, List.of(new GlobalSecondaryIndex(INDEX,
                List.of(new KeySchemaElement("g", "HASH"), new KeySchemaElement("sk", "RANGE")),
                null, "ALL", List.of())), List.of(), List.of(
                        new AttributeDefinition("g", "S"), new AttributeDefinition("sk", "S")), REGION);
        service.putItem(TABLE, item("p1", "a", "g0", 9), REGION);
        assertEquals(List.of("p1/a", "p0/s"), names(query("g0", "g = :g", true, 5, null).items()));
    }

    @Test
    void anIndexIsBuiltOnceBeforeItsFirstReadAndDroppedAlone() throws Exception {
        assertEquals(1, builtIndexes().size());
        service.putItem(TABLE, item("p0", "s", "g0", 1), REGION);
        service.updateTable(TABLE, null, null, List.of(new GlobalSecondaryIndex("ByNew",
                List.of(new KeySchemaElement("new", "HASH")), null, "ALL", List.of())), List.of(),
                List.of(new AttributeDefinition("new", "S")), REGION);
        Map<DynamoDbIndexRows.Key, DynamoDbIndexRows> built = builtIndexes();
        assertEquals(2, built.size());

        JsonNode values = mapper.readTree("{\":v\": {\"S\": \"x\"}}");
        service.query(TABLE, null, values, "new = :v", null, null, null, "ByNew", null, null, REGION);
        query("g0", "g = :g", true, null, null);
        assertEquals(built, builtIndexes());

        service.updateTable(TABLE, null, null, List.of(), List.of("ByNew"), List.of(), REGION);
        assertEquals(1, builtIndexes().size());
        assertTrue(built.entrySet().containsAll(builtIndexes().entrySet()));
    }

    @Test
    void anItemWithABrokenNumberIsInANewIndex() {
        service.putItem(TABLE, mapper.readTree("""
                {"pk": {"S": "p0"}, "sk": {"S": "s"}, "v": {"N": "bad", "BOOL": true}}"""), REGION);
        service.updateTable(TABLE, null, null, List.of(new GlobalSecondaryIndex("ByV",
                List.of(new KeySchemaElement("pk", "HASH"), new KeySchemaElement("v", "RANGE")), null, "ALL", List.of())),
                List.of(), List.of(new AttributeDefinition("pk", "S"), new AttributeDefinition("v", "N")), REGION);

        JsonNode values = mapper.readTree("{\":pk\": {\"S\": \"p0\"}}");
        assertEquals(List.of("p0/s"), names(service.query(
                TABLE, null, values, "pk = :pk", null, null, null, "ByV", null, null, REGION).items()));
    }

    @Test
    void aReadNeverSeesAnItemOfACanceledTransaction() throws Exception {
        AtomicBoolean done = new AtomicBoolean();
        try (ExecutorService pool = Executors.newFixedThreadPool(4)) {
            List<Future<?>> writers = new ArrayList<>();
            for (String writer : List.of("a", "b")) {
                writers.add(pool.submit(() -> {
                    for (int i = 0; i < 1000; i++) {
                        ObjectNode canceled = put(item(writer + i, "s", "g0", 999));
                        ObjectNode refused = put(item("missing", "s", "g0", 999));
                        refused.withObject("/Put").put("ConditionExpression", "attribute_exists(pk)");
                        assertThrows(AwsException.class,
                                () -> service.transactWriteItems(List.of(canceled, refused), REGION));
                        service.transactWriteItems(List.of(put(item(writer + i % 50, "s", "g0", i % 9)),
                                put(item(writer + i % 50, "t", "g0", i % 9))), REGION);
                    }
                }));
            }
            List<Future<?>> readers = new ArrayList<>();
            for (boolean forward : List.of(true, false)) {
                readers.add(pool.submit(() -> {
                    while (!done.get()) {
                        for (JsonNode item : query("g0", "g = :g", forward, null, null).items()) {
                            assertTrue(number(item) < 999);
                        }
                    }
                }));
            }
            try {
                for (Future<?> writer : writers) {
                    writer.get();
                }
            } finally {
                done.set(true);
            }
            for (Future<?> reader : readers) {
                reader.get();
            }
        }
        assertEquals(200, query("g0", "g = :g", true, null, null).items().size());
    }

    @Test
    void aReadSeesAnItemThatMovesExactlyOnce() throws Exception {
        int items = 200;
        for (int i = 0; i < items; i++) {
            service.putItem(TABLE, item("p" + i, "s", "g0", i), REGION);
        }
        AtomicBoolean done = new AtomicBoolean();
        try (ExecutorService pool = Executors.newFixedThreadPool(6)) {
            List<Future<?>> writers = new ArrayList<>();
            for (int w = 0; w < 3; w++) {
                Random random = new Random(w);
                writers.add(pool.submit(() -> {
                    for (int i = 0; i < 4000; i++) {
                        service.putItem(TABLE, item("p" + random.nextInt(items), "s", "g0", random.nextInt(1000)), REGION);
                    }
                }));
            }
            List<Future<?>> readers = new ArrayList<>();
            for (int r = 0; r < 3; r++) {
                boolean forward = r != 1;
                readers.add(pool.submit(() -> {
                    while (!done.get()) {
                        List<String> names = names(query("g0", "g = :g", forward, null, null).items());
                        assertEquals(items, names.size());
                        assertEquals(items, new HashSet<>(names).size());
                    }
                }));
            }
            try {
                for (Future<?> writer : writers) {
                    writer.get();
                }
            } finally {
                done.set(true);
            }
            for (Future<?> reader : readers) {
                reader.get();
            }
        }
    }

    @Test
    void anExpiredItemLeavesTheIndexWhenTheSweepDeletesIt() {
        service.updateTimeToLive(TABLE, "expires", true, REGION);
        ObjectNode expired = item("p0", "s", "g0", 1);
        expired.putObject("expires").put("N", "1");
        service.putItem(TABLE, expired, REGION);
        service.putItem(TABLE, item("p1", "s", "g0", 2), REGION);
        assertEquals(List.of("p0/s", "p1/s"), pages("g0", "g = :g", true, 1));

        service.deleteExpiredItems();

        assertEquals(List.of("p1/s"), pages("g0", "g = :g", true, 1));
        assertEquals(List.of("p1/s"), scanPages(1));
    }

    @Test
    void anIndexReadsTheItemsLoadedAfterARestart(@TempDir Path directory) {
        service = restarted(directory);
        createTable();
        for (int i = 0; i < 5; i++) {
            service.putItem(TABLE, item("p" + i, "s", "g" + i % 2, i), REGION);
        }
        List<String> scanned = scanPages(2);

        service = restarted(directory);

        assertEquals(List.of("p0/s", "p2/s", "p4/s"), pages("g0", "g = :g", true, 2));
        assertEquals(scanned, scanPages(2));
        service.putItem(TABLE, item("p2", "s", "g1", 9), REGION);
        assertEquals(List.of("p4/s", "p0/s"), pages("g0", "g = :g", false, 1));
        assertEquals(List.of("p2/s", "p3/s", "p1/s"), pages("g1", "g = :g", false, 1));
    }

    @Test
    void storedKeysThatAreNoLongerValidKeepTheIndexInStep() {
        InMemoryStorage<String, TableDefinition> tables = new InMemoryStorage<>();
        RegionResolver resolver = new RegionResolver(REGION, "000000000000");
        new DynamoDbService(tables, resolver).createTable("Blobs", List.of(new KeySchemaElement("id", "HASH")),
                List.of(new AttributeDefinition("id", "B"), new AttributeDefinition("g", "S"),
                        new AttributeDefinition("b", "B")), 5L, 5L,
                List.of(new GlobalSecondaryIndex(INDEX,
                        List.of(new KeySchemaElement("g", "HASH"), new KeySchemaElement("b", "RANGE")),
                        null, "ALL", List.of())), REGION);
        Map<String, JsonNode> stored = new HashMap<>();
        // "!!!" is hashed by its text, which is what "ISEh" decodes to.
        for (String id : List.of("!!!", "ISEh", "AAAA")) {
            ObjectNode item = mapper.createObjectNode();
            item.putObject("id").put("B", id);
            item.putObject("g").put("S", "g0");
            item.putObject("b").put("B", "!!!");
            item.putObject("expires").put("N", "1");
            stored.put(id, item);
        }
        ObjectNode withoutTableKey = stored.get("AAAA").deepCopy().asObject();
        withoutTableKey.remove("id");
        stored.put("none", withoutTableKey);
        InMemoryStorage<String, Map<String, JsonNode>> items = new InMemoryStorage<>();
        items.put(REGION + "::Blobs", stored);
        DynamoDbService loaded = new DynamoDbService(tables, items, resolver);
        JsonNode group = mapper.readTree("{\":g\": {\"S\": \"g0\"}}");

        assertEquals(4, loaded.query("Blobs", null, group, "g = :g", null, null, null, INDEX, null, null, REGION)
                .items().size());
        loaded.updateTimeToLive("Blobs", "expires", true, REGION);
        loaded.deleteExpiredItems();

        assertEquals(0, loaded.query("Blobs", null, group, "g = :g", null, null, null, INDEX, null, null, REGION)
                .items().size());
        assertEquals(0, loaded.scan("Blobs", null, null, null, null, null, null, INDEX, REGION).items().size());
    }

    @Test
    void keysWithTheSameHashDoNotHideEachOther() {
        InMemoryStorage<String, TableDefinition> tables = new InMemoryStorage<>();
        RegionResolver resolver = new RegionResolver(REGION, "000000000000");
        new DynamoDbService(tables, resolver).createTable("Blobs", List.of(new KeySchemaElement("id", "HASH")),
                List.of(new AttributeDefinition("id", "S"), new AttributeDefinition("g", "B"),
                        new AttributeDefinition("b", "B")), 5L, 5L,
                List.of(new GlobalSecondaryIndex(INDEX,
                        List.of(new KeySchemaElement("g", "HASH"), new KeySchemaElement("b", "RANGE")),
                        null, "ALL", List.of())), REGION);
        Map<String, JsonNode> stored = new HashMap<>();
        // "!!!" is hashed by its text, which is what "ISEh" decodes to. Six rows of each value tie on a hash.
        for (String group : List.of("!!!", "ISEh")) {
            for (String sortKey : List.of("AAAA", "!!!", "ISEh", "ZZZZ")) {
                for (int i = 0; i < 6; i++) {
                    ObjectNode item = mapper.createObjectNode();
                    String id = group + sortKey + i;
                    item.putObject("id").put("S", id);
                    item.putObject("g").put("B", group);
                    item.putObject("b").put("B", sortKey);
                    stored.put(id, item);
                }
            }
        }
        InMemoryStorage<String, Map<String, JsonNode>> items = new InMemoryStorage<>();
        items.put(REGION + "::Blobs", stored);
        DynamoDbService loaded = new DynamoDbService(tables, items, resolver);
        JsonNode values = mapper.readTree("{\":g\": {\"B\": \"ISEh\"}, \":b\": {\"B\": \"ISEh\"}}");

        for (boolean forward : List.of(true, false)) {
            // Without a limit, because a start key has to be base64.
            assertEquals(24, count(loaded, "g = :g", values, forward, null));
            for (Integer limit : Arrays.asList(null, 1, 5)) {
                assertEquals(6, count(loaded, "g = :g AND b = :b", values, forward, limit));
            }
        }
        assertEquals(48, loaded.scan("Blobs", null, null, null, null, null, null, INDEX, REGION).items().size());
    }

    private static int count(DynamoDbService service, String condition, JsonNode values, boolean forward,
                             Integer limit) {
        int count = 0;
        JsonNode cursor = null;
        do {
            DynamoDbService.QueryResult page = service.query("Blobs", null, values, condition, null, limit, forward,
                    INDEX, cursor, null, REGION);
            count += page.items().size();
            cursor = page.lastEvaluatedKey();
        } while (cursor != null);
        return count;
    }

    @Test
    void segmentsOfARandomlyWrittenIndexCoverItOnce() {
        Random random = new Random(7);
        for (int round = 0; round < 20; round++) {
            for (int write = 0; write < 25; write++) {
                randomWrite(random);
            }
            for (int segments : new int[] {1, 2, 3, 7, 16}) {
                List<String> read = new ArrayList<>();
                for (int segment = 0; segment < segments; segment++) {
                    read.addAll(scanPages(1 + random.nextInt(4), segment, segments));
                }
                assertEquals(expectedScan(), read, segments + " segments");
            }
        }
    }

    // An index that is built twice gives the right rows, so only a look at the built ones can tell.
    @SuppressWarnings("unchecked")
    private Map<DynamoDbIndexRows.Key, DynamoDbIndexRows> builtIndexes() throws ReflectiveOperationException {
        Field itemsByTable = DynamoDbService.class.getDeclaredField("itemsByTable");
        itemsByTable.setAccessible(true);
        Field indexes = DynamoDbTableItems.class.getDeclaredField("indexes");
        indexes.setAccessible(true);
        Object items = ((Map<String, DynamoDbTableItems>) itemsByTable.get(service)).values().iterator().next();
        return Map.copyOf((Map<DynamoDbIndexRows.Key, DynamoDbIndexRows>) indexes.get(items));
    }

    private DynamoDbService restarted(Path directory) {
        PersistentStorage<String, TableDefinition> tables = new PersistentStorage<>(directory.resolve("tables.json"),
                new TypeReference<Map<String, TableDefinition>>() { });
        PersistentStorage<String, Map<String, JsonNode>> items = new PersistentStorage<>(
                directory.resolve("items.json"), new TypeReference<Map<String, Map<String, JsonNode>>>() { });
        tables.load();
        items.load();
        return new DynamoDbService(tables, items, new RegionResolver(REGION, "000000000000"));
    }

    private void randomWrite(Random random) {
        String pk = "p" + random.nextInt(12);
        String sk = "s" + random.nextInt(6);
        ObjectNode item = item(pk, sk, "g" + random.nextInt(4), random.nextInt(10));
        switch (random.nextInt(6)) {
            case 0 -> service.deleteItem(TABLE, key(pk, sk), REGION);
            case 1 -> {
                item.remove(random.nextBoolean() ? "g" : "n");
                service.putItem(TABLE, item, REGION);
            }
            case 2 -> {
                ObjectNode values = mapper.createObjectNode();
                values.set(":g", item.get("g"));
                values.set(":n", item.get("n"));
                service.updateItem(TABLE, key(pk, sk), null, "SET g = :g, n = :n", null, values, "NONE", REGION);
            }
            case 3 -> {
                ObjectNode put = mapper.createObjectNode();
                put.putObject("Put").put("TableName", TABLE).set("Item", item);
                ObjectNode delete = mapper.createObjectNode();
                delete.putObject("Delete").put("TableName", TABLE).set("Key", key(pk, sk + "x"));
                service.transactWriteItems(List.of(put, delete), REGION);
            }
            default -> service.putItem(TABLE, item, REGION);
        }
    }

    private List<String> expected(String group, boolean forward, int low, int high) {
        Comparator<JsonNode> order = order();
        return names(service.scan(TABLE, null, null, null, null, null, null, REGION).items().stream()
                .filter(item -> item.has("g") && item.has("n")
                        && group.equals(item.path("g").path("S").asString())
                        && low <= number(item) && number(item) <= high)
                .sorted(forward ? order : order.reversed()).toList());
    }

    private List<String> expectedScan() {
        return names(service.scan(TABLE, null, null, null, null, null, null, REGION).items().stream()
                .filter(item -> item.has("g") && item.has("n"))
                .sorted(Comparator.comparing((JsonNode item) -> DynamoDbKeyHash.hex(item, List.of("g")))
                        .thenComparing(order())).toList());
    }

    private Comparator<JsonNode> order() {
        TableDefinition table = service.describeTable(TABLE, REGION);
        return Comparator.comparingInt(DynamoDbGsiRowsTest::number)
                .thenComparing(DynamoDbKeyHash.indexTieOrder(table, DynamoDbAccessPath.resolve(table, INDEX)));
    }

    private List<String> pages(String group, String condition, boolean forward, int limit) {
        List<JsonNode> items = new ArrayList<>();
        JsonNode cursor = null;
        do {
            DynamoDbService.QueryResult page = query(group, condition, forward, limit, cursor);
            items.addAll(page.items());
            cursor = page.lastEvaluatedKey();
        } while (cursor != null);
        return names(items);
    }

    private List<String> scanPages(int limit) {
        return scanPages(limit, null, null);
    }

    private List<String> scanPages(int limit, Integer segment, Integer totalSegments) {
        List<JsonNode> items = new ArrayList<>();
        JsonNode cursor = null;
        do {
            DynamoDbService.ScanResult page = service.scan(TABLE, null, null, null, null, limit, cursor, INDEX,
                    segment, totalSegments, REGION);
            items.addAll(page.items());
            cursor = page.lastEvaluatedKey();
        } while (cursor != null);
        return names(items);
    }

    private DynamoDbService.QueryResult query(String group, String condition, boolean forward, Integer limit,
                                              JsonNode cursor) {
        ObjectNode values = mapper.createObjectNode();
        values.putObject(":g").put("S", group);
        if (condition.contains(":lo")) {
            values.putObject(":lo").put("N", "3");
            values.putObject(":hi").put("N", "6");
        }
        return service.query(TABLE, null, values, condition, null, limit, forward, INDEX, cursor, null, REGION);
    }

    private static int number(JsonNode item) {
        return Integer.parseInt(item.path("n").path("N").asString());
    }

    private static List<String> names(List<JsonNode> items) {
        return items.stream().map(item -> item.path("pk").path("S").asString() + "/"
                + item.path("sk").path("S").asString()).toList();
    }

    private ObjectNode key(String pk, String sk) {
        ObjectNode key = mapper.createObjectNode();
        key.putObject("pk").put("S", pk);
        key.putObject("sk").put("S", sk);
        return key;
    }

    private ObjectNode put(ObjectNode item) {
        ObjectNode write = mapper.createObjectNode();
        write.putObject("Put").put("TableName", TABLE).set("Item", item);
        return write;
    }

    private ObjectNode item(String pk, String sk, String group, int number) {
        ObjectNode item = key(pk, sk);
        item.putObject("g").put("S", group);
        item.putObject("n").put("N", String.valueOf(number));
        return item;
    }
}
