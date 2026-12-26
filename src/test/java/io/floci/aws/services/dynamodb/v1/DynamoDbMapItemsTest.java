package io.floci.aws.services.dynamodb.v1;

import io.floci.aws.services.dynamodb.DynamoDbAccessPath;
import io.floci.aws.services.dynamodb.DynamoDbRange;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.LocalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.Collection;
import java.util.List;
import java.util.NavigableMap;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.fail;

/** What only a look inside {@link DynamoDbMapItems} can tell. */
class DynamoDbMapItemsTest {

    private final LocalSecondaryIndex byNumber = index("ByNumber", "n");
    private final TableDefinition table = table(byNumber);
    private final DynamoDbAccessPath path = DynamoDbAccessPath.ofKeySchema(table, byNumber.getKeySchema());
    private final DynamoDbMapItems items = new DynamoDbMapItems();

    @Test
    void anIndexIsThereBeforeItsFirstRead() {
        items.updateIndexes(table);
        items.put("a", item("s0", 1));

        assertEquals(List.of("s0"), sortKeys(rows().values()));
    }

    @Test
    void anIndexNobodyPreparedIsBuiltByItsFirstRead() {
        items.put("a", item("s0", 1));
        AtomicInteger built = new AtomicInteger();

        for (int read = 0; read < 2; read++) {
            items.readIndex(path.indexKey(), () -> {
                built.incrementAndGet();
                return new DynamoDbIndexRows(table, path);
            }, Function.identity());
        }
        assertEquals(1, built.get());
    }

    @Test
    void anIndexIsBuiltOnceAndDroppedAlone() {
        items.put("a", item("s0", 1));
        items.updateIndexes(table);
        DynamoDbIndexRows built = read(Function.identity());

        items.updateIndexes(table(byNumber, index("ByName", "name")));
        assertSame(built, read(Function.identity()));

        items.updateIndexes(table);
        assertSame(built, read(Function.identity()));
    }

    @Test
    void anUpdatedItemKeepsItsRowUntilAnIndexKeyChanges() {
        items.updateIndexes(table);
        items.put("a", item("s0", 1));
        items.put("b", item("s1", 2));
        String rowKey = rows().firstKey();

        ObjectNode renamed = item("s0", 1);
        renamed.putObject("name").put("S", "new");
        items.put("a", renamed);
        assertEquals(List.of("s0", "s1"), sortKeys(rows().values()));
        assertSame(renamed, rows().firstEntry().getValue());
        assertSame(rowKey, rows().firstKey(), "the row was added again");

        items.put("a", item("s0", 3));
        assertEquals(List.of("s1", "s0"), sortKeys(rows().values()));

        ObjectNode withoutNumber = item("s0", 3);
        withoutNumber.remove("n");
        items.put("a", withoutNumber);
        assertEquals(List.of("s1"), sortKeys(rows().values()));
    }

    private <T> T read(Function<DynamoDbIndexRows, T> read) {
        return items.readIndex(path.indexKey(), () -> fail("built by the first read"), read);
    }

    private NavigableMap<String, JsonNode> rows() {
        ObjectNode partition = JsonNodeFactory.instance.objectNode();
        partition.putObject("pk").put("S", "p0");
        return read(index -> new TreeMap<>(index.range(new DynamoDbRange(path,
                new DynamoDbRange.KeyEdge(partition, true), new DynamoDbRange.KeyEdge(partition, false), true))));
    }

    private static TableDefinition table(LocalSecondaryIndex... indexes) {
        TableDefinition table = new TableDefinition("Files",
                List.of(new KeySchemaElement("pk", "HASH"), new KeySchemaElement("sk", "RANGE")),
                List.of(new AttributeDefinition("pk", "S"), new AttributeDefinition("sk", "S"),
                        new AttributeDefinition("n", "N"), new AttributeDefinition("name", "S")),
                "us-east-1", "000000000000");
        table.setLocalSecondaryIndexes(List.of(indexes));
        return table;
    }

    private static LocalSecondaryIndex index(String name, String sortKey) {
        return new LocalSecondaryIndex(name,
                List.of(new KeySchemaElement("pk", "HASH"), new KeySchemaElement(sortKey, "RANGE")), null, "KEYS_ONLY");
    }

    private static ObjectNode item(String sk, int number) {
        ObjectNode item = JsonNodeFactory.instance.objectNode();
        item.putObject("pk").put("S", "p0");
        item.putObject("sk").put("S", sk);
        item.putObject("n").put("N", String.valueOf(number));
        return item;
    }

    private static List<String> sortKeys(Collection<JsonNode> items) {
        return items.stream().map(item -> item.path("sk").path("S").asString()).toList();
    }
}
