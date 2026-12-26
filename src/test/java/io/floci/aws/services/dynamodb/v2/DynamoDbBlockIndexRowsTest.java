package io.floci.aws.services.dynamodb.v2;

import io.floci.aws.services.dynamodb.DynamoDbAccessPath;
import io.floci.aws.services.dynamodb.DynamoDbPage;
import io.floci.aws.services.dynamodb.DynamoDbRange;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.LocalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** How an index follows the items of its table in the blocks. */
class DynamoDbBlockIndexRowsTest {

    private final TableDefinition table = table();
    private final DynamoDbAccessPath path =
            DynamoDbAccessPath.ofKeySchema(table, table.getLocalSecondaryIndexes().getFirst().getKeySchema());
    private final DynamoDbBlockItems items = new DynamoDbBlockItems();

    @BeforeEach
    void setUp() {
        items.updateIndexes(table);
    }

    @Test
    void theIndexIsThereBeforeItsFirstRead() {
        items.put("a", item("s0", 1));
        long withIndexKeys = items.usage().itemBytes();

        assertEquals(List.of("s0"), sortKeys(rows()));
        assertEquals(withIndexKeys, items.usage().itemBytes(), "the read built the index");
    }

    @Test
    void anUpdatedItemMovesOnlyWhenAnIndexKeyChanges() {
        items.put("a", item("s0", 1));
        items.put("b", item("s1", 2));

        ObjectNode renamed = item("s0", 1);
        renamed.putObject("name").put("S", "new");
        items.put("a", renamed);
        assertEquals(List.of("s0", "s1"), sortKeys(rows()));
        assertEquals(renamed, rows().getFirst());

        items.put("a", item("s0", 3));
        assertEquals(List.of("s1", "s0"), sortKeys(rows()));

        ObjectNode withoutNumber = item("s0", 3);
        withoutNumber.remove("n");
        items.put("a", withoutNumber);
        assertEquals(List.of("s1"), sortKeys(rows()));
    }

    private List<JsonNode> rows() {
        ObjectNode partition = JsonNodeFactory.instance.objectNode();
        partition.putObject("pk").put("S", "p0");
        return items.read(table, new DynamoDbRange(path, new DynamoDbRange.KeyEdge(partition, true),
                new DynamoDbRange.KeyEdge(partition, false), true), item -> true, item -> 1, Integer.MAX_VALUE,
                Integer.MAX_VALUE).rows().stream().map(DynamoDbPage.Row::item).toList();
    }

    private static TableDefinition table() {
        TableDefinition table = new TableDefinition("Files",
                List.of(new KeySchemaElement("pk", "HASH"), new KeySchemaElement("sk", "RANGE")),
                List.of(new AttributeDefinition("pk", "S"), new AttributeDefinition("sk", "S"),
                        new AttributeDefinition("n", "N")), "us-east-1", "000000000000");
        table.setLocalSecondaryIndexes(List.of(new LocalSecondaryIndex("ByNumber",
                List.of(new KeySchemaElement("pk", "HASH"), new KeySchemaElement("n", "RANGE")), null, "KEYS_ONLY")));
        return table;
    }

    private static ObjectNode item(String sk, int number) {
        ObjectNode item = JsonNodeFactory.instance.objectNode();
        item.putObject("pk").put("S", "p0");
        item.putObject("sk").put("S", sk);
        item.putObject("n").put("N", String.valueOf(number));
        return item;
    }

    private static List<String> sortKeys(List<JsonNode> items) {
        return items.stream().map(item -> item.path("sk").path("S").asString()).toList();
    }
}
