package io.floci.aws.services.dynamodb;

import io.floci.aws.services.dynamodb.model.TableDefinition;
import tools.jackson.databind.JsonNode;

import java.io.UncheckedIOException;
import java.util.Map;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

/**
 * The items of one table by their {@link DynamoDbItemKey}, in the order of these keys, and what a request can ask of
 * them. How they are stored is up to the implementation, and no caller depends on it. A read of the table or an index
 * sees all writes that have returned.
 */
public interface DynamoDbTableItems extends Map<String, JsonNode> {

    /** Reads a page of the table or of one of its indexes. See {@link DynamoDbPage#read}. */
    DynamoDbPage read(TableDefinition table, DynamoDbRange range, Predicate<JsonNode> matches,
                      ToIntFunction<JsonNode> sizeOf, int maxRows, int maxBytes);

    /** The items as they are now. Later writes do not change it. */
    Map<String, JsonNode> snapshot();

    /**
     * Drops the indexes the table no longer has and prepares those it has now, so that each write from now on keeps
     * them up to date.
     *
     * @return whether the items were written anew, so that a store which holds them should get them again
     */
    boolean updateIndexes(TableDefinition table);

    /**
     * Deletes what is saved of the items, because the table is gone.
     *
     * @throws UncheckedIOException when it stays, also after the next start
     */
    default void drop() {
    }
}
