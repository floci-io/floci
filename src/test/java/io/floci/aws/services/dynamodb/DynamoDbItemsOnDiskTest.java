package io.floci.aws.services.dynamodb;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.core.storage.PersistentStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.AdditionalAnswers;
import org.mockito.Answers;
import org.mockito.Mockito;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

class DynamoDbItemsOnDiskTest {

    private static final String REGION = "us-east-1";

    @TempDir
    Path directory;

    private DynamoDbService onDisk() {
        return DynamoDbSavedServiceFixture.opened(new DynamoDbItemsOnDisk(blocks()), directory);
    }

    private Path blocks() {
        return directory.resolve("dynamodb-items-v2");
    }

    private static ObjectNode item(String id, String text) {
        ObjectNode item = JsonNodeFactory.instance.objectNode();
        item.putObject("id").put("S", id);
        item.putObject("text").put("S", text);
        return item;
    }

    private static void createTable(DynamoDbService service, String name) {
        service.createTable(name, List.of(new KeySchemaElement("id", "HASH")),
                List.of(new AttributeDefinition("id", "S")), 5L, 5L, REGION);
    }

    private static JsonNode get(DynamoDbService service, String table, String id) {
        ObjectNode key = JsonNodeFactory.instance.objectNode();
        key.putObject("id").put("S", id);
        return service.getItem(table, key, REGION);
    }

    private long directories() throws IOException {
        try (Stream<Path> tables = Files.list(blocks())) {
            return tables.filter(Files::isDirectory).count();
        }
    }

    @ParameterizedTest
    @CsvSource({"V2,persistent,true", "V2,memory,false", "V2,hybrid,false", "V2,wal,false", "V1,persistent,false"})
    void theItemsAreOnDiskWithV2InThePersistentMode(String engine, String mode, boolean onDisk) {
        EmulatorConfig config = Mockito.mock(EmulatorConfig.class, Answers.RETURNS_DEEP_STUBS);
        when(config.services().dynamodb().nativeEngine())
                .thenReturn(EmulatorConfig.DynamoDbServiceConfig.NativeEngine.valueOf(engine));
        when(config.storage().persistentPath()).thenReturn(directory.toString());
        StorageFactory storage = Mockito.mock(StorageFactory.class);
        when(storage.mode("dynamodb")).thenReturn(mode);
        assertEquals(onDisk, DynamoDbService.engine(storage, config) instanceof DynamoDbItemsOnDisk);
    }

    @Test
    void itemsAreThereAfterARestartWithoutTheStore() throws IOException {
        DynamoDbService service = onDisk();
        createTable(service, "Things");
        service.putItem("Things", item("a", "first"), REGION);
        service.putItem("Things", item("a", "second"), REGION);
        service.putItem("Things", item("b", "other"), REGION);
        ObjectNode key = JsonNodeFactory.instance.objectNode();
        key.putObject("id").put("S", "b");
        service.deleteItem("Things", key, REGION);

        DynamoDbService again = onDisk();
        assertEquals(item("a", "second"), get(again, "Things", "a"));
        assertNull(get(again, "Things", "b"));
        assertTrue(Files.notExists(directory.resolve("items.json")), "the items are in the store too");
    }

    @Test
    void aDeletedTableLeavesNothingForTheNextOneWithItsName() throws IOException {
        DynamoDbService service = onDisk();
        createTable(service, "Things");
        service.putItem("Things", item("a", "first"), REGION);
        assertEquals(1, directories());
        service.deleteTable("Things", REGION);
        assertEquals(0, directories());
        createTable(service, "Things");
        assertNull(get(service, "Things", "a"));
        assertNull(get(onDisk(), "Things", "a"));
    }

    @Test
    void aResetDeletesAllItems() throws IOException {
        DynamoDbService service = onDisk();
        createTable(service, "Things");
        service.putItem("Things", item("a", "first"), REGION);
        service.clearProcessState();
        assertEquals(0, directories());
    }

    @Test
    void aWriteDuringAResetDoesNotBringTheDirectoryBack() throws IOException {
        List<DynamoDbTableItems> tables = new ArrayList<>();
        DynamoDbItemsOnDisk onDisk = new DynamoDbItemsOnDisk(blocks());
        DynamoDbItemEngine engine = Mockito.mock(DynamoDbItemEngine.class, AdditionalAnswers.delegatesTo(onDisk));
        Mockito.doAnswer(call -> {
            tables.add(onDisk.newItems(call.getArgument(0)));
            return tables.getLast();
        }).when(engine).newItems(Mockito.any());
        DynamoDbService service = DynamoDbSavedServiceFixture.opened(engine, directory);
        createTable(service, "Things");
        service.clearProcessState();
        assertThrows(UncheckedIOException.class, () -> tables.getFirst().put("a", item("a", "late")));
        assertEquals(0, directories());
    }

    @Test
    void aResetThatCannotDeleteTheItemsClearsTheRest() throws IOException {
        DynamoDbService service = onDisk();
        createTable(service, "Things");
        service.putItem("Things", item("a", "first"), REGION);
        service.updateContributorInsights("Things", null, true, "ACCESSED_AND_THROTTLED_KEYS", REGION);
        assertTrue(service.keyUsage().isOn());
        letDeletesFail();
        assertThrows(UncheckedIOException.class, service::clearProcessState);
        assertFalse(service.keyUsage().isOn());
    }

    /** Each of them would be the mark of this directory or of one above it. */
    @ParameterizedTest
    @ValueSource(strings = {".gone", "..gone", "...gone"})
    void aMarkWithoutANameDeletesNothing(String mark) throws IOException {
        DynamoDbService service = onDisk();
        createTable(service, "Things");
        service.putItem("Things", item("a", "first"), REGION);
        Files.writeString(blocks().resolve(mark), "");
        assertEquals(item("a", "first"), get(onDisk(), "Things", "a"));
    }

    @Test
    void theFirstStartTakesOverTheItemsOfTheStoreAndNoLaterOne() {
        for (DynamoDbNativeEngine engine : DynamoDbNativeEngine.values()) {
            DynamoDbService before = DynamoDbSavedServiceFixture.opened(engine, directory);
            createTable(before, "Things" + engine);
            before.putItem("Things" + engine, item("a", "from the store"), REGION);
        }
        DynamoDbService service = onDisk();
        for (DynamoDbNativeEngine engine : DynamoDbNativeEngine.values()) {
            assertEquals(item("a", "from the store"), get(service, "Things" + engine, "a"));
        }
        service.putItem("ThingsV1", item("a", "changed"), REGION);
        ObjectNode key = JsonNodeFactory.instance.objectNode();
        key.putObject("id").put("S", "a");
        service.deleteItem("ThingsV2", key, REGION);

        DynamoDbService again = onDisk();
        assertEquals(item("a", "changed"), get(again, "ThingsV1", "a"));
        assertNull(get(again, "ThingsV2", "a"), "a deleted item came back from the store");
    }

    /** The store is written again when Floci stops. V1 has to find the same items in it. */
    @Test
    void theFirstStartDoesNotChangeTheItemsOfTheStore() throws IOException {
        DynamoDbService before = DynamoDbSavedServiceFixture.opened(DynamoDbNativeEngine.V1, directory);
        createTable(before, "Things");
        before.putItem("Things", item("a", "first"), REGION);
        before.putItem("Things", item("b", "first"), REGION);
        PersistentStorage<String, TableDefinition> tables = new PersistentStorage<>(directory.resolve("tables.json"),
                new TypeReference<Map<String, TableDefinition>>() { });
        PersistentStorage<String, Map<String, JsonNode>> items = new PersistentStorage<>(
                directory.resolve("items.json"), new TypeReference<Map<String, Map<String, JsonNode>>>() { });
        tables.load();
        items.load();
        DynamoDbService service = new DynamoDbService(new DynamoDbItemsOnDisk(blocks()), tables, items,
                new RegionResolver(REGION, "000000000000"), null);
        service.putItem("Things", item("a", "changed"), REGION);
        service.putItem("Things", item("c", "new"), REGION);
        items.flush();

        DynamoDbService after = DynamoDbSavedServiceFixture.opened(DynamoDbNativeEngine.V1, directory);
        assertEquals(item("a", "first"), get(after, "Things", "a"));
        assertEquals(item("b", "first"), get(after, "Things", "b"));
        assertNull(get(after, "Things", "c"));
    }

    @Test
    void aFirstStartThatDidNotFinishBeginsAgain() throws IOException {
        DynamoDbService before = DynamoDbSavedServiceFixture.opened(DynamoDbNativeEngine.V1, directory);
        createTable(before, "Things");
        before.putItem("Things", item("a", "from the store"), REGION);
        onDisk();
        Files.delete(blocks().resolve("complete"));
        assertEquals(item("a", "from the store"), get(onDisk(), "Things", "a"));
        assertEquals(1, directories());
    }

    /** The sweep asks each item for its expiry. It must not read them all from the disk. */
    @Test
    void theSweepFindsExpiredItems() {
        DynamoDbService service = onDisk();
        createTable(service, "Things");
        ObjectNode old = item("old", "x");
        old.putObject("expires").put("N", String.valueOf(Instant.now().getEpochSecond() - 1_000));
        ObjectNode fresh = item("fresh", "x");
        fresh.putObject("expires").put("N", String.valueOf(Instant.now().getEpochSecond() + 100_000));
        service.putItem("Things", old, REGION);
        service.putItem("Things", fresh, REGION);
        service.updateTimeToLive("Things", "expires", true, REGION);
        service.deleteExpiredItems();
        assertNull(get(service, "Things", "old"));
        assertEquals(fresh, get(onDisk(), "Things", "fresh"));
        assertNull(get(onDisk(), "Things", "old"));
    }

    /** Tables from before TableId have none, and get one when somebody asks for it. */
    @Test
    void aTableWithoutAnIdKeepsItsItems() throws IOException {
        DynamoDbService before = DynamoDbSavedServiceFixture.opened(DynamoDbNativeEngine.V1, directory);
        createTable(before, "Things");
        before.putItem("Things", item("a", "first"), REGION);
        Path tables = directory.resolve("tables.json");
        String saved = Files.readString(tables);
        String without = saved.replaceAll("\"tableId\"\\s*:\\s*\"[^\"]*\"\\s*,", "");
        assertTrue(without.length() < saved.length(), saved);
        Files.writeString(tables, without);

        assertEquals(item("a", "first"), get(onDisk(), "Things", "a"));
        assertEquals(item("a", "first"), get(onDisk(), "Things", "a"), "the second start looks somewhere else");
    }

    @Test
    void itemsOfAnUnknownTableDoNotStopTheFirstStart() throws IOException {
        DynamoDbService before = DynamoDbSavedServiceFixture.opened(DynamoDbNativeEngine.V1, directory);
        createTable(before, "Things");
        before.putItem("Things", item("a", "first"), REGION);
        Files.writeString(directory.resolve("tables.json"), "{}");

        createTable(onDisk(), "Others");
    }

    @Test
    void aPurgedAccountLeavesNoItems() throws IOException {
        DynamoDbService service = onDisk();
        createTable(service, "Things");
        service.putItem("Things", item("a", "first"), REGION);
        service.purgeAccount("000000000000");
        assertEquals(0, directories());
    }

    /** The records of the account stay when a service fails, so that the purge can run again. */
    @Test
    void aPurgeThatCannotDeleteTheItemsFailsAndCanRunAgain() throws IOException {
        DynamoDbService service = onDisk();
        createTable(service, "Things");
        service.putItem("Things", item("a", "first"), REGION);
        Path inTheWay = letDeletesFail();
        assertThrows(UncheckedIOException.class, () -> service.purgeAccount("000000000000"));
        assertEquals(item("a", "first"), get(service, "Things", "a"));
        Files.delete(inTheWay);
        service.purgeAccount("000000000000");
        assertEquals(0, directories());
    }

    @Test
    void aTableIsGoneAlsoWhenItsFilesCannotBeDeleted() throws IOException {
        DynamoDbService service = onDisk();
        createTable(service, "Things");
        service.putItem("Things", item("a", "first"), REGION);
        letDeletesFail();
        service.deleteTable("Things", REGION);
        createTable(service, "Things");
        assertNull(get(service, "Things", "a"));
    }

    /** @return the directory that is in the way of the mark for the only table */
    private Path letDeletesFail() throws IOException {
        try (Stream<Path> tables = Files.list(blocks())) {
            Path table = tables.filter(Files::isDirectory).findFirst().orElseThrow();
            return Files.createDirectory(table.resolveSibling(table.getFileName() + ".gone"));
        }
    }

    /** As with the other engines, whose store gets the items of a restore at its end. */
    @Test
    void aRestoreThatDidNotFinishLeavesAnEmptyTable() throws IOException {
        DynamoDbService service = onDisk();
        createTable(service, "Things");
        List<JsonNode> items = Mockito.spy(new ArrayList<>(List.of(item("a", "first"))));
        Mockito.doAnswer(call -> Stream.concat(Stream.of(item("a", "first")), Stream.generate(() -> {
            throw new IllegalStateException("killed");
        })).iterator()).when(items).iterator();
        assertThrows(IllegalStateException.class, () -> service.finishRestore("Things", items, REGION));
        assertEquals(1, directories());
        assertNull(get(onDisk(), "Things", "a"));
        assertEquals(0, directories());
    }

    @Test
    void aRestoredTableKeepsItsItems() {
        DynamoDbService service = onDisk();
        createTable(service, "Things");
        service.finishRestore("Things", List.of(item("a", "first")), REGION);
        assertEquals(item("a", "first"), get(service, "Things", "a"));
        assertEquals(item("a", "first"), get(onDisk(), "Things", "a"));
    }

    /** The other process holds the lock of the data directory, and has not finished its first start. */
    @Test
    void theFilesOfAnotherProcessStay() throws IOException {
        Path file = Files.createDirectories(blocks().resolve("a table")).resolve("0.items");
        Files.writeString(file, "of the other process");
        EmulatorConfig config = Mockito.mock(EmulatorConfig.class, Answers.RETURNS_DEEP_STUBS);
        when(config.services().dynamodb().nativeEngine())
                .thenReturn(EmulatorConfig.DynamoDbServiceConfig.NativeEngine.V2);
        when(config.storage().persistentPath()).thenReturn(directory.toString());
        StorageFactory storage = Mockito.mock(StorageFactory.class);
        when(storage.mode("dynamodb")).thenReturn("persistent");
        when(storage.create(anyString(), anyString(), any())).thenThrow(new IllegalStateException("locked"));
        assertThrows(IllegalStateException.class, () -> DynamoDbService.engine(storage, config));
        assertEquals("of the other process", Files.readString(file));
    }

    /** After a kill in the middle of DeleteTable, or on a system that does not delete open files. */
    @Test
    void theNextStartDeletesWhatIsLeftOfADeletedTable() throws IOException {
        DynamoDbService service = onDisk();
        createTable(service, "Things");
        service.putItem("Things", item("a", "first"), REGION);
        Path left = Files.createDirectories(blocks().resolve("left"));
        Files.writeString(left.resolve("0.items"), "of a deleted table");
        Files.writeString(blocks().resolve("left.gone"), "");
        Files.writeString(blocks().resolve("done.gone"), "");
        Path unknown = Files.createDirectories(blocks().resolve("unknown"));

        assertEquals(item("a", "first"), get(onDisk(), "Things", "a"));
        assertTrue(Files.notExists(left));
        assertTrue(Files.exists(unknown), "only a mark says that a table is gone");
        try (Stream<Path> all = Files.list(blocks())) {
            assertEquals(List.of(), all.filter(path -> path.toString().endsWith(".gone")).toList());
        }
    }
}
