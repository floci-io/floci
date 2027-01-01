package io.floci.aws.services.dynamodb;

import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.GlobalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.LocalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What every implementation of {@link DynamoDbTableItems} promises, compared with a sorted list. */
@ParameterizedClass
@EnumSource(DynamoDbNativeEngine.class)
class DynamoDbTableItemsTest {

    private static final String LOWEST = "0".repeat(DynamoDbKeyHash.HEX_LENGTH);
    private static final String HIGHEST = "f".repeat(DynamoDbKeyHash.HEX_LENGTH);
    // The keys of a table can continue with any character behind their hash.
    private static final List<String> PARTITIONS = List.of("a", "ab", "#", "\\", "\uffff", "\ud83d\ude00", "0", "f");

    private final TableDefinition table = table();
    private final DynamoDbTableItems items;
    private final List<JsonNode> stored = new ArrayList<>();

    DynamoDbTableItemsTest(DynamoDbNativeEngine engine) {
        this.items = engine.newTemporaryItems();
    }

    @BeforeEach
    void setUp() {
        Random random = new Random(11);
        for (int i = 0; i < 40; i++) {
            put(random, i);
        }
        // The rest finds the indexes in place, and so do the changes.
        items.updateIndexes(table);
        for (int i = 40; i < 160; i++) {
            put(random, i);
        }
        for (int i = 0; i < 40; i++) {
            JsonNode before = stored.remove(random.nextInt(stored.size()));
            if (i % 2 == 0) {
                items.remove(DynamoDbItemKey.of(table, before));
            } else {
                ObjectNode changed = before.deepCopy().asObject();
                changed.set("n", number(random.nextInt(5)));
                if (i % 3 == 0) {
                    changed.remove("group");
                }
                stored.add(changed);
                items.put(DynamoDbItemKey.of(table, changed), changed);
            }
        }
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"global", "local"})
    void aRangeOfHashesHoldsItsRowsInOrder(String indexName) {
        DynamoDbAccessPath path = DynamoDbAccessPath.resolve(table, indexName);
        List<JsonNode> expected = expected(path, item -> true);
        assertFalse(expected.isEmpty());
        assertEquals(expected, read(DynamoDbRange.ofHashes(path, LOWEST, HIGHEST, null)));

        for (JsonNode item : expected) {
            String hash = hash(path, item);
            assertEquals(expected(path, other -> hash(path, other).compareTo(hash) <= 0),
                    read(DynamoDbRange.ofHashes(path, LOWEST, hash, null)));
            assertEquals(expected(path, other -> hash.compareTo(hash(path, other)) <= 0),
                    read(DynamoDbRange.ofHashes(path, hash, HIGHEST, null)));
        }
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"global", "local"})
    void aStartKeyContinuesBehindItsRowEvenWhenTheRowIsGone(String indexName) {
        DynamoDbAccessPath path = DynamoDbAccessPath.resolve(table, indexName);
        List<JsonNode> all = expected(path, item -> true);
        for (boolean gone : List.of(false, true)) {
            for (JsonNode start : all) {
                List<JsonNode> partition = expected(path, item -> hash(path, item).equals(hash(path, start)));
                int at = partition.indexOf(start);
                if (gone) {
                    items.remove(DynamoDbItemKey.of(table, start));
                }
                assertEquals(all.subList(all.indexOf(start) + 1, all.size()),
                        read(DynamoDbRange.ofHashes(path, LOWEST, HIGHEST, start)));
                DynamoDbRange.Edge edge = new DynamoDbRange.StartKeyEdge(start);
                assertEquals(partition.subList(at + 1, partition.size()), read(new DynamoDbRange(
                        path, edge, new DynamoDbRange.KeyEdge(partitionKey(path, start), false), true)));
                assertEquals(partition.subList(0, at).reversed(), read(new DynamoDbRange(
                        path, edge, new DynamoDbRange.KeyEdge(partitionKey(path, start), true), false)));
                if (gone) {
                    items.put(DynamoDbItemKey.of(table, start), start);
                }
            }
        }
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"global", "local"})
    void aKeyIsAnEdgeBeforeOrAfterAllItsRows(String indexName) {
        DynamoDbAccessPath path = DynamoDbAccessPath.resolve(table, indexName);
        for (JsonNode item : expected(path, item -> true)) {
            ObjectNode partition = partitionKey(path, item);
            ObjectNode key = partition.deepCopy();
            key.set(path.sortKeyName(), item.get(path.sortKeyName()));
            for (boolean before : List.of(true, false)) {
                List<JsonNode> rest = expected(path, other -> hash(path, other).equals(hash(path, item))
                        && (before ? 0 : 1) <= compare(path, other, item));
                assertEquals(rest, read(new DynamoDbRange(path, new DynamoDbRange.KeyEdge(key, before),
                        new DynamoDbRange.KeyEdge(partition, false), true)));
                assertEquals(rest.reversed(), read(new DynamoDbRange(path, new DynamoDbRange.KeyEdge(partition, false),
                        new DynamoDbRange.KeyEdge(key, before), false)));
            }
        }
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"global", "local"})
    void aPageEndsAtItsLimitsAndKnowsWhetherThereIsMore(String indexName) {
        DynamoDbAccessPath path = DynamoDbAccessPath.resolve(table, indexName);
        DynamoDbRange all = DynamoDbRange.ofHashes(path, LOWEST, HIGHEST, null);
        List<JsonNode> expected = expected(path, item -> true);

        DynamoDbPage page = items.read(table, all, item -> true, item -> 10, 7, Integer.MAX_VALUE);
        assertEquals(expected.subList(0, 7), page.rows().stream().map(DynamoDbPage.Row::item).toList());
        assertEquals(70, page.bytes());
        assertTrue(page.hasNext());
        assertEquals(3, items.read(table, all, item -> true, item -> 10, Integer.MAX_VALUE, 21).rows().size());
        assertFalse(items.read(table, all, item -> true, item -> 10, expected.size(), Integer.MAX_VALUE).hasNext());
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"global", "local"})
    void aPageEndsBeforeTheFirstRowThatDoesNotMatch(String indexName) {
        DynamoDbAccessPath path = DynamoDbAccessPath.resolve(table, indexName);
        DynamoDbRange all = DynamoDbRange.ofHashes(path, LOWEST, HIGHEST, null);
        JsonNode fourth = expected(path, item -> true).get(3);

        for (int maxRows : List.of(3, 4)) {
            DynamoDbPage page = items.read(table, all, item -> !item.equals(fourth), item -> 1, maxRows, 100);
            assertEquals(3, page.rows().size());
            assertTrue(page.hasNext());
            assertFalse(page.nextMatches());
        }
        assertTrue(items.read(table, all, item -> true, item -> 1, 3, 100).nextMatches());
    }

    @ParameterizedTest
    @ValueSource(strings = {"global", "local"})
    void anIndexHoldsEveryItemWheneverItIsAdded(String indexName) {
        DynamoDbAccessPath path = DynamoDbAccessPath.resolve(table, indexName);
        DynamoDbRange all = DynamoDbRange.ofHashes(path, LOWEST, HIGHEST, null);
        TableDefinition withoutIndexes =
                new TableDefinition("Contract", table.getKeySchema(), table.getAttributeDefinitions());
        items.updateIndexes(withoutIndexes);
        put(new Random(5), 1_000);
        items.updateIndexes(table);
        assertEquals(expected(path, item -> true), read(all));

        items.updateIndexes(withoutIndexes);
        put(new Random(6), 1_001);
        assertEquals(expected(path, item -> true), read(all), "built by the first read");
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"global", "local"})
    void aPageStaysAsItWasRead(String indexName) {
        DynamoDbAccessPath path = DynamoDbAccessPath.resolve(table, indexName);
        List<JsonNode> expected = expected(path, item -> true);
        DynamoDbPage page = items.read(table, DynamoDbRange.ofHashes(path, LOWEST, HIGHEST, null), item -> true,
                item -> 1, Integer.MAX_VALUE, Integer.MAX_VALUE);
        for (int i = 0; i < stored.size(); i += 2) {
            items.remove(DynamoDbItemKey.of(table, stored.get(i)));
        }
        assertEquals(expected, page.rows().stream().map(DynamoDbPage.Row::item).toList());
        page.rows().forEach(row -> assertEquals(hash(path, row.item()), row.hash()));
    }

    @Test
    void aSnapshotStaysAsItWas() {
        Map<String, JsonNode> before = new HashMap<>(items);
        Map<String, JsonNode> snapshot = items.snapshot();
        items.keySet().stream().limit(5).toList().forEach(items::remove);
        put(new Random(9), 1_000);
        assertEquals(before, snapshot);
        assertEquals(before.size() - 4, items.size());
    }

    @Test
    void itemsComeInTheOrderOfTheirKeys() {
        List<JsonNode> ordered = stored.stream()
                .sorted(Comparator.comparing(item -> DynamoDbItemKey.of(table, item))).toList();
        assertEquals(ordered, List.copyOf(items.values()));
        assertEquals(ordered.stream().map(item -> DynamoDbItemKey.of(table, item)).toList(),
                List.copyOf(items.keySet()));
    }

    private List<JsonNode> read(DynamoDbRange range) {
        DynamoDbPage page = items.read(table, range, item -> true, item -> 1, Integer.MAX_VALUE, Integer.MAX_VALUE);
        page.rows().forEach(row -> assertEquals(hash(range.accessPath(), row.item()), row.hash()));
        return page.rows().stream().map(DynamoDbPage.Row::item).toList();
    }

    private List<JsonNode> expected(DynamoDbAccessPath path, Predicate<JsonNode> filter) {
        Comparator<JsonNode> order = Comparator.comparing((JsonNode item) -> hash(path, item))
                .thenComparing((a, b) -> compare(path, a, b));
        return stored.stream().filter(path::contains).filter(filter)
                .sorted(path.isIndex() ? order.thenComparing(DynamoDbIndexOrderFixture.tieOrder(table, path)) : order)
                .toList();
    }

    private static int compare(DynamoDbAccessPath path, JsonNode a, JsonNode b) {
        return ExpressionEvaluator.compareAttributeValues(a.get(path.sortKeyName()), b.get(path.sortKeyName()));
    }

    private static String hash(DynamoDbAccessPath path, JsonNode item) {
        return DynamoDbKeyHash.hex(item, path.partitionKeyNames());
    }

    private static ObjectNode partitionKey(DynamoDbAccessPath path, JsonNode item) {
        ObjectNode key = JsonNodeFactory.instance.objectNode();
        key.set(path.partitionKeyName(), item.get(path.partitionKeyName()));
        return key;
    }

    private void put(Random random, int number) {
        ObjectNode item = JsonNodeFactory.instance.objectNode();
        item.putObject("pk").put("S", PARTITIONS.get(random.nextInt(PARTITIONS.size())));
        item.putObject("sk").put("S", PARTITIONS.get(random.nextInt(PARTITIONS.size())) + number);
        if (random.nextInt(4) != 0) {
            item.putObject("group").put("S", PARTITIONS.get(random.nextInt(PARTITIONS.size())));
        }
        if (random.nextInt(4) != 0) {
            item.set("n", number(random.nextInt(5)));
        }
        stored.add(item);
        items.put(DynamoDbItemKey.of(table, item), item);
    }

    private static JsonNode number(int value) {
        return JsonNodeFactory.instance.objectNode().put("N", String.valueOf(value - 2));
    }

    private static TableDefinition table() {
        TableDefinition table = new TableDefinition("Contract",
                List.of(new KeySchemaElement("pk", "HASH"), new KeySchemaElement("sk", "RANGE")),
                List.of(new AttributeDefinition("pk", "S"), new AttributeDefinition("sk", "S"),
                        new AttributeDefinition("group", "S"), new AttributeDefinition("n", "N")));
        table.setGlobalSecondaryIndexes(List.of(new GlobalSecondaryIndex("global",
                List.of(new KeySchemaElement("group", "HASH"), new KeySchemaElement("n", "RANGE")),
                null, "ALL", List.of())));
        table.setLocalSecondaryIndexes(List.of(new LocalSecondaryIndex("local",
                List.of(new KeySchemaElement("pk", "HASH"), new KeySchemaElement("n", "RANGE")),
                null, "ALL", List.of())));
        return table;
    }
}
