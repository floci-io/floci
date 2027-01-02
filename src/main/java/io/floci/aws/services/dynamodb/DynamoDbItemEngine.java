package io.floci.aws.services.dynamodb;

import io.floci.aws.services.dynamodb.model.TableDefinition;
import tools.jackson.databind.JsonNode;

/** How the native backend keeps the items of its tables. No request can tell the engines apart. */
interface DynamoDbItemEngine {

    /** For a table without items. An engine that saves items deletes what it has of this table. */
    DynamoDbTableItems newItems(TableDefinition table);

    /** In memory, and never saved. */
    DynamoDbTableItems newTemporaryItems();

    /**
     * For a table that was there before a restart. An engine that saves items itself returns them all, any other one
     * gets them from its store.
     */
    DynamoDbTableItems newItemsToLoad(TableDefinition table);

    /** The form in which an item waits for its table: one a store read from a file, or one of a transaction. */
    default JsonNode loadedItem(JsonNode item) {
        return item;
    }

    /** Whether a table has a copy of what it was given, so that a store which keeps the same item has it twice. */
    default boolean copiesItems() {
        return false;
    }

    /** Whether a write is saved when it returns, so that the items need no store. */
    default boolean savesItems() {
        return false;
    }

    /** Whether the items of the tables come from a store, also when their writes do not go there. */
    default boolean loadsFromStore() {
        return true;
    }

    /** All tables have their items. */
    default void loaded() {
    }

    /** The items of a new table are coming. Until {@link #filled}, the next start finds the table empty. */
    default void filling(TableDefinition table) {
    }

    default void filled(TableDefinition table) {
    }

    /** Removes what is saved of all tables. */
    default void clear() {
    }
}
