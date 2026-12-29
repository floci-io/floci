package io.floci.aws.services.dynamodb.v2;

import io.floci.aws.services.dynamodb.DynamoDbAccessPath;
import io.floci.aws.services.dynamodb.DynamoDbPage;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.List;

import static io.floci.aws.services.dynamodb.DynamoDbIndexItemsFixture.index;
import static io.floci.aws.services.dynamodb.DynamoDbIndexItemsFixture.item;
import static io.floci.aws.services.dynamodb.DynamoDbIndexItemsFixture.partition;
import static io.floci.aws.services.dynamodb.DynamoDbIndexItemsFixture.requireRowsFollowUpdates;
import static io.floci.aws.services.dynamodb.DynamoDbIndexItemsFixture.sortKeys;
import static io.floci.aws.services.dynamodb.DynamoDbIndexItemsFixture.table;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** How an index follows the items of its table in the blocks. */
class DynamoDbBlockIndexRowsTest {

    private final TableDefinition table = table(index("ByNumber", "n"));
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
    void anIndexFollowsTheUpdatesOfAnItem() {
        requireRowsFollowUpdates(items, this::rows);
    }

    private List<JsonNode> rows() {
        return items.read(table, partition(path), item -> true, item -> 1, Integer.MAX_VALUE,
                Integer.MAX_VALUE).rows().stream().map(DynamoDbPage.Row::item).toList();
    }
}
