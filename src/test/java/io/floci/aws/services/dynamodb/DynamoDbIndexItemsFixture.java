package io.floci.aws.services.dynamodb;

import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.LocalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.Collection;
import java.util.List;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** A table with one partition and local indexes, for the tests that look inside the items of an engine. */
public final class DynamoDbIndexItemsFixture {

    private DynamoDbIndexItemsFixture() {
    }

    public static TableDefinition table(LocalSecondaryIndex... indexes) {
        TableDefinition table = new TableDefinition("Files",
                List.of(new KeySchemaElement("pk", "HASH"), new KeySchemaElement("sk", "RANGE")),
                List.of(new AttributeDefinition("pk", "S"), new AttributeDefinition("sk", "S"),
                        new AttributeDefinition("n", "N"), new AttributeDefinition("name", "S")),
                "us-east-1", "000000000000");
        table.setLocalSecondaryIndexes(List.of(indexes));
        return table;
    }

    public static LocalSecondaryIndex index(String name, String sortKey) {
        return new LocalSecondaryIndex(name,
                List.of(new KeySchemaElement("pk", "HASH"), new KeySchemaElement(sortKey, "RANGE")), null, "KEYS_ONLY");
    }

    public static ObjectNode item(String sk, int number) {
        ObjectNode item = JsonNodeFactory.instance.objectNode();
        item.putObject("pk").put("S", "p0");
        item.putObject("sk").put("S", sk);
        item.putObject("n").put("N", String.valueOf(number));
        return item;
    }

    /** All rows an index has for the items of the table. */
    public static DynamoDbRange partition(DynamoDbAccessPath path) {
        ObjectNode partition = JsonNodeFactory.instance.objectNode();
        partition.putObject("pk").put("S", "p0");
        return new DynamoDbRange(path, new DynamoDbRange.KeyEdge(partition, true),
                new DynamoDbRange.KeyEdge(partition, false), true);
    }

    public static List<String> sortKeys(Collection<JsonNode> items) {
        return items.stream().map(item -> item.path("sk").path("S").asString()).toList();
    }

    /** @param rows the items of the index on {@code n}, in its order */
    public static void requireRowsFollowUpdates(DynamoDbTableItems items, Supplier<? extends Collection<JsonNode>> rows) {
        items.put("a", item("s0", 1));
        items.put("b", item("s1", 2));

        ObjectNode renamed = item("s0", 1);
        renamed.putObject("name").put("S", "new");
        items.put("a", renamed);
        assertEquals(List.of("s0", "s1"), sortKeys(rows.get()));
        assertEquals(renamed, rows.get().iterator().next());

        items.put("a", item("s0", 3));
        assertEquals(List.of("s1", "s0"), sortKeys(rows.get()));

        ObjectNode withoutNumber = item("s0", 3);
        withoutNumber.remove("n");
        items.put("a", withoutNumber);
        assertEquals(List.of("s1"), sortKeys(rows.get()));
    }
}
