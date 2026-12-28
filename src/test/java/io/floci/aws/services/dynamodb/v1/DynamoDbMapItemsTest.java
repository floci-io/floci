package io.floci.aws.services.dynamodb.v1;

import io.floci.aws.services.dynamodb.DynamoDbAccessPath;
import io.floci.aws.services.dynamodb.model.LocalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.NavigableMap;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static io.floci.aws.services.dynamodb.DynamoDbIndexItemsFixture.index;
import static io.floci.aws.services.dynamodb.DynamoDbIndexItemsFixture.item;
import static io.floci.aws.services.dynamodb.DynamoDbIndexItemsFixture.partition;
import static io.floci.aws.services.dynamodb.DynamoDbIndexItemsFixture.requireRowsFollowUpdates;
import static io.floci.aws.services.dynamodb.DynamoDbIndexItemsFixture.sortKeys;
import static io.floci.aws.services.dynamodb.DynamoDbIndexItemsFixture.table;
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
    void anIndexFollowsTheUpdatesOfAnItem() {
        items.updateIndexes(table);

        requireRowsFollowUpdates(items, () -> rows().values());
    }

    @Test
    void anUpdatedItemKeepsItsRowWhileItsIndexKeyIsTheSame() {
        items.updateIndexes(table);
        items.put("a", item("s0", 1));
        String rowKey = rows().firstKey();

        ObjectNode renamed = item("s0", 1);
        renamed.putObject("name").put("S", "new");
        items.put("a", renamed);
        assertSame(renamed, rows().firstEntry().getValue());
        assertSame(rowKey, rows().firstKey(), "the row was added again");
    }

    private <T> T read(Function<DynamoDbIndexRows, T> read) {
        return items.readIndex(path.indexKey(), () -> fail("built by the first read"), read);
    }

    private NavigableMap<String, JsonNode> rows() {
        return read(index -> new TreeMap<>(index.range(partition(path))));
    }
}
