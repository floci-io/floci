package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.LocalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.NavigableMap;
import java.util.Random;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.fail;

/** A Query of a local secondary index answers what sorting the matching items of the partition would. */
class DynamoDbLocalIndexRowsTest {

    private static final String REGION = "us-east-1";
    private static final String TABLE = "Files";
    private static final String INDEX = "ByNumber";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private DynamoDbService service;
    private TableDefinition table;

    @BeforeEach
    void setUp() {
        service = new DynamoDbService(new InMemoryStorage<>());
        table = service.createTable(TABLE,
                List.of(new KeySchemaElement("pk", "HASH"), new KeySchemaElement("sk", "RANGE")),
                List.of(new AttributeDefinition("pk", "S"), new AttributeDefinition("sk", "S"),
                        new AttributeDefinition("n", "N")), 5L, 5L, List.of(),
                List.of(new LocalSecondaryIndex(INDEX,
                        List.of(new KeySchemaElement("pk", "HASH"), new KeySchemaElement("n", "RANGE")),
                        null, "KEYS_ONLY")), REGION);
    }

    @Test
    void pagesMatchTheSortedPartitionAfterRandomWrites() {
        Random random = new Random(7);
        for (int round = 0; round < 60; round++) {
            for (int write = 0; write < 25; write++) {
                randomWrite(random);
            }
            String pk = "p" + random.nextInt(3);
            int limit = 1 + random.nextInt(7);
            for (boolean forward : List.of(true, false)) {
                assertEquals(expected(pk, forward, 0, 9), pages(pk, "pk = :pk", forward, limit));
                assertEquals(expected(pk, forward, 3, 6),
                        pages(pk, "pk = :pk AND n BETWEEN :lo AND :hi", forward, limit));
            }
        }
    }

    @Test
    void theIndexIsThereBeforeItsFirstRead() {
        DynamoDbTableItems items = new DynamoDbTableItems();
        items.updateIndexes(table);
        items.put("a", item("p0", "s0", 1));

        assertEquals(List.of("s0"), sortKeys(rows(items).values()));
    }

    @Test
    void anUpdatedItemKeepsItsRowUntilAnIndexKeyChanges() {
        DynamoDbTableItems items = new DynamoDbTableItems();
        items.updateIndexes(table);
        items.put("a", item("p0", "s0", 1));
        items.put("b", item("p0", "s1", 2));

        String rowKey = rows(items).firstKey();

        ObjectNode renamed = item("p0", "s0", 1);
        renamed.putObject("name").put("S", "new");
        items.put("a", renamed);
        assertEquals(List.of("s0", "s1"), sortKeys(rows(items).values()));
        assertSame(renamed, rows(items).firstEntry().getValue());
        assertSame(rowKey, rows(items).firstKey(), "the row was added again");

        items.put("a", item("p0", "s0", 3));
        assertEquals(List.of("s1", "s0"), sortKeys(rows(items).values()));

        ObjectNode withoutNumber = item("p0", "s0", 3);
        withoutNumber.remove("n");
        items.put("a", withoutNumber);
        assertEquals(List.of("s1"), sortKeys(rows(items).values()));
    }

    private NavigableMap<String, JsonNode> rows(DynamoDbTableItems items) {
        DynamoDbAccessPath path = DynamoDbAccessPath.resolve(table, INDEX);
        return items.readIndex(DynamoDbIndexRows.Key.of(path), () -> fail("built by the first read"),
                index -> new TreeMap<>(index.range(index.position(partition("p0"), true),
                        index.position(partition("p0"), false), true)));
    }

    private void randomWrite(Random random) {
        String pk = "p" + random.nextInt(3);
        String sk = "s" + random.nextInt(20);
        ObjectNode item = item(pk, sk, random.nextInt(10));
        switch (random.nextInt(4)) {
            case 0 -> service.deleteItem(TABLE, key(pk, sk), REGION);
            case 1 -> {
                item.remove("n");
                service.putItem(TABLE, item, REGION);
            }
            default -> service.putItem(TABLE, item, REGION);
        }
    }

    private List<String> expected(String pk, boolean forward, int low, int high) {
        Comparator<JsonNode> order = Comparator.comparingInt(DynamoDbLocalIndexRowsTest::number)
                .thenComparing(DynamoDbKeyHash.indexTieOrder(table, DynamoDbAccessPath.resolve(table, INDEX)));
        return sortKeys(service.scan(TABLE, null, null, null, null, null, null, REGION).items().stream()
                .filter(item -> item.has("n") && pk.equals(item.path("pk").path("S").asString())
                        && low <= number(item) && number(item) <= high)
                .sorted(forward ? order : order.reversed()).toList());
    }

    private List<String> pages(String pk, String condition, boolean forward, int limit) {
        ObjectNode values = mapper.createObjectNode();
        values.putObject(":pk").put("S", pk);
        if (condition.contains(":lo")) {
            values.putObject(":lo").put("N", "3");
            values.putObject(":hi").put("N", "6");
        }
        List<JsonNode> items = new ArrayList<>();
        JsonNode cursor = null;
        do {
            DynamoDbService.QueryResult page = service.query(TABLE, null, values, condition, null, limit, forward,
                    INDEX, cursor, null, REGION);
            items.addAll(page.items());
            cursor = page.lastEvaluatedKey();
        } while (cursor != null);
        return sortKeys(items);
    }

    private static int number(JsonNode item) {
        return Integer.parseInt(item.path("n").path("N").asString());
    }

    private static List<String> sortKeys(Collection<JsonNode> items) {
        return items.stream().map(item -> item.path("sk").path("S").asString()).toList();
    }

    private ObjectNode partition(String pk) {
        ObjectNode key = mapper.createObjectNode();
        key.putObject("pk").put("S", pk);
        return key;
    }

    private ObjectNode key(String pk, String sk) {
        ObjectNode key = partition(pk);
        key.putObject("sk").put("S", sk);
        return key;
    }

    private ObjectNode item(String pk, String sk, int number) {
        ObjectNode item = key(pk, sk);
        item.putObject("n").put("N", String.valueOf(number));
        return item;
    }
}
