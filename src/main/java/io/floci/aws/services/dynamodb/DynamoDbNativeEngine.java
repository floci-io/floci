package io.floci.aws.services.dynamodb;

import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.services.dynamodb.v1.DynamoDbMapItems;
import io.floci.aws.services.dynamodb.v2.DynamoDbBlockItems;
import tools.jackson.databind.JsonNode;

import java.util.function.Supplier;

/**
 * How the native backend keeps the items of its tables. Both answer the same, and each opens what the other saved.
 * {@link DynamoDbItemsOnDisk} takes the place of {@link #V2} in the persistent mode.
 */
enum DynamoDbNativeEngine implements DynamoDbItemEngine {

    /** Every item is a tree of objects in a sorted map, and every index is a map of its own. */
    V1(DynamoDbMapItems::new),
    /** Experimental. Items are bytes in large blocks, the table and its indexes are sorted pages of places in them. */
    V2(DynamoDbBlockItems::new) {
        /** An index added later would write all items again. */
        @Override
        public DynamoDbTableItems newItemsToLoad(TableDefinition table) {
            DynamoDbTableItems items = newItems(table);
            items.updateIndexes(table);
            return items;
        }

        @Override
        public boolean copiesItems() {
            return true;
        }

        /** The trees of all items of a large table would fill the heap before the first one is in a block. */
        @Override
        public JsonNode loadedItem(JsonNode item) {
            return DynamoDbBlockItems.apart(item);
        }
    };

    static final DynamoDbNativeEngine DEFAULT = V1;

    private final Supplier<DynamoDbTableItems> newItems;

    DynamoDbNativeEngine(Supplier<DynamoDbTableItems> newItems) {
        this.newItems = newItems;
    }

    @Override
    public DynamoDbTableItems newItems(TableDefinition table) {
        return newItems.get();
    }

    @Override
    public DynamoDbTableItems newTemporaryItems() {
        return newItems.get();
    }

    /** An index not built here is built by its first read. */
    @Override
    public DynamoDbTableItems newItemsToLoad(TableDefinition table) {
        return newItems(table);
    }
}
