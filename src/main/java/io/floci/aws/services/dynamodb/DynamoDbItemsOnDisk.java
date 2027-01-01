package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.FileTrees;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.services.dynamodb.v2.DynamoDbBlockItems;
import io.floci.aws.services.dynamodb.v2.DynamoDbDeletedTables;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;

/**
 * {@link DynamoDbNativeEngine#V2} in the persistent mode: the items are only in files, and their keys are in memory.
 * Each table has a directory with the name of its id, so a new table never finds the items of a deleted one.
 *
 * <p>The first start takes over what the store of the other engines has, and does not change its items. A file marks
 * the end of it. Without the mark a start begins again. With it the store is not read any more, also when another
 * engine has changed it since.
 */
final class DynamoDbItemsOnDisk implements DynamoDbItemEngine {

    private static final String COMPLETE = "complete";

    private final Path directory;
    private final boolean first;

    DynamoDbItemsOnDisk(Path directory) {
        this.directory = directory;
        this.first = !Files.exists(directory.resolve(COMPLETE));
        if (first) {
            empty(directory);
        } else {
            DynamoDbDeletedTables.finish(directory);
        }
    }

    private static void empty(Path directory) {
        try {
            FileTrees.delete(directory);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to start without items in " + directory, e);
        }
    }

    @Override
    public boolean loadsFromStore() {
        return first;
    }

    @Override
    public void loaded() {
        try {
            Files.createDirectories(directory);
            Files.writeString(directory.resolve(COMPLETE), "");
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to open the items in " + directory, e);
        }
    }

    @Override
    public DynamoDbTableItems newItems(TableDefinition table) {
        Path items = directory.resolve(table.getTableId());
        empty(items);
        return DynamoDbBlockItems.onDisk(items);
    }

    @Override
    public DynamoDbTableItems newTemporaryItems() {
        return DynamoDbNativeEngine.V2.newTemporaryItems();
    }

    @Override
    public DynamoDbTableItems newItemsToLoad(TableDefinition table) {
        DynamoDbBlockItems items = DynamoDbBlockItems.onDisk(directory.resolve(table.getTableId()));
        items.updateIndexes(table);
        items.load();
        return items;
    }

    @Override
    public JsonNode loadedItem(JsonNode item) {
        return DynamoDbBlockItems.apart(item);
    }

    @Override
    public boolean copiesItems() {
        return true;
    }

    @Override
    public boolean savesItems() {
        return true;
    }

    @Override
    public void filling(TableDefinition table) {
        DynamoDbDeletedTables.mark(directory.resolve(table.getTableId()));
    }

    @Override
    public void filled(TableDefinition table) {
        DynamoDbDeletedTables.unmark(directory.resolve(table.getTableId()));
    }

    @Override
    public void clear() {
        if (!Files.isDirectory(directory)) {
            return;
        }
        try (Stream<Path> tables = Files.list(directory)) {
            tables.filter(Files::isDirectory).toList().forEach(DynamoDbDeletedTables::delete);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to delete the items in " + directory, e);
        }
    }
}
