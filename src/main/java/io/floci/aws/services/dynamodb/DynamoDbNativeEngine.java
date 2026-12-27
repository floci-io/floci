package io.floci.aws.services.dynamodb;

import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.services.dynamodb.v1.DynamoDbMapItems;
import io.floci.aws.services.dynamodb.v2.DynamoDbBlockItems;

import java.util.function.Supplier;

/** How the native backend keeps the items of its tables. Both answer the same, and each opens what the other saved. */
enum DynamoDbNativeEngine {

    /** Every item is a tree of objects in a sorted map, and every index is a map of its own. */
    V1(DynamoDbMapItems::new),
    /** Experimental. Items are bytes in large blocks, the table and its indexes are sorted pages of places in them. */
    V2(DynamoDbBlockItems::new) {
        /** An index added later would write all items again. */
        @Override
        DynamoDbTableItems newItemsToLoad(TableDefinition table) {
            DynamoDbTableItems items = newItems();
            items.updateIndexes(table);
            return items;
        }

        @Override
        boolean copiesItems() {
            return true;
        }
    };

    static final DynamoDbNativeEngine DEFAULT = V1;

    private final Supplier<DynamoDbTableItems> newItems;

    DynamoDbNativeEngine(Supplier<DynamoDbTableItems> newItems) {
        this.newItems = newItems;
    }

    DynamoDbTableItems newItems() {
        return newItems.get();
    }

    /** For the items a store has of this table. An index not built here is built by its first read. */
    DynamoDbTableItems newItemsToLoad(TableDefinition table) {
        return newItems();
    }

    /** Whether a table has a copy of what it was given, so that a store which keeps the same item has it twice. */
    boolean copiesItems() {
        return false;
    }
}
