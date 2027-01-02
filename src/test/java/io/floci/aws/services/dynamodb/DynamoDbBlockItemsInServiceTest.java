package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.DynamoDbStreamRecord;
import io.floci.aws.services.dynamodb.model.GlobalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.PointInTimeChange;
import io.floci.aws.services.dynamodb.model.TableBackup;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.services.dynamodb.v2.DynamoDbBlockItems;
import io.floci.aws.services.dynamodb.v2.DynamoDbStoredItem;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.PersistentStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the service does with items that are bytes in the blocks of their table. */
class DynamoDbBlockItemsInServiceTest {

    private static final String REGION = "us-east-1";
    private static final List<String> TEXTS = List.of("plain", "\u00e9\u4e2d", "\ud83d\ude00 \"quoted\"");

    @Test
    void aStreamRecordHasBothImagesAsBytesOfTheirOwn() {
        JsonMapper mapper = JacksonConfig.jsonMapper();
        InMemoryStorage<String, TableDefinition> tables = new InMemoryStorage<>();
        DynamoDbStreamService streams = new DynamoDbStreamService(mapper, tables);
        DynamoDbService service = new DynamoDbService(DynamoDbNativeEngine.V2, tables, new InMemoryStorage<>(),
                new RegionResolver(REGION, "000000000000"), streams);
        service.createTable("Streamed", List.of(new KeySchemaElement("id", "HASH")),
                List.of(new AttributeDefinition("id", "S")), 5L, 5L, REGION);
        String arn = service.enableStream("Streamed", "NEW_AND_OLD_IMAGES", REGION).getStreamArn();
        List<ObjectNode> versions = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            ObjectNode item = item(TEXTS.get(i % 3) + i);
            item.putObject("id").put("S", "a");
            versions.add(item);
            write(service, i % 4, item);
        }

        List<DynamoDbStreamRecord> records = streams.getRecords(streams.getShardIterator(arn,
                DynamoDbStreamService.SHARD_ID, "TRIM_HORIZON", null), 100).records();

        assertEquals(40, records.size());
        for (int i = 1; i < 40; i++) {
            assertEquals(versions.get(i), records.get(i).getNewImage());
            assertEquals(versions.get(i - 1), records.get(i).getOldImage());
            for (JsonNode image : List.of(records.get(i).getNewImage(), records.get(i).getOldImage())) {
                assertInstanceOf(DynamoDbStoredItem.class, image, "the stream keeps a tree, which is much larger");
                assertTrue(((DynamoDbStoredItem) image).heldBytes() < 2_000, "the stream keeps a whole block");
            }
        }
    }

    /** Puts or updates the item, alone or in a transaction. */
    private static void write(DynamoDbService service, int way, ObjectNode item) {
        ObjectNode key = JsonNodeFactory.instance.objectNode();
        key.set("id", item.get("id"));
        ObjectNode values = JsonNodeFactory.instance.objectNode();
        values.set(":t", item.get("text"));
        ObjectNode transacted = JsonNodeFactory.instance.objectNode();
        switch (way) {
            case 0 -> service.putItem("Streamed", item, REGION);
            case 1 -> service.updateItem("Streamed", key, null, "SET #t = :t",
                    JsonNodeFactory.instance.objectNode().put("#t", "text"), values, "NONE", REGION);
            case 2 -> {
                transacted.putObject("Put").put("TableName", "Streamed").set("Item", item);
                service.transactWriteItems(List.of(transacted), REGION);
            }
            default -> {
                ObjectNode update = transacted.putObject("Update").put("TableName", "Streamed")
                        .put("UpdateExpression", "SET #t = :t");
                update.set("Key", key);
                update.putObject("ExpressionAttributeNames").put("#t", "text");
                update.set("ExpressionAttributeValues", values);
                service.transactWriteItems(List.of(transacted), REGION);
            }
        }
    }

    @Test
    void recoveryAndBackupsKeepTheBytesOfAnItemAndNotItsBlock() {
        JsonMapper mapper = JacksonConfig.jsonMapper();
        InMemoryStorage<String, PointInTimeChange> changes = new InMemoryStorage<>();
        InMemoryStorage<String, TableBackup> backups = new InMemoryStorage<>();
        DynamoDbService service = new DynamoDbService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), backups, changes,
                new RegionResolver(REGION, "000000000000"), null, null, null, mapper, 0, 0, 0, Clock.systemUTC(),
                Runnable::run, DynamoDbService.TableStateWindows.NONE, 0, DynamoDbNativeEngine.V2, false,
                DynamoDbPointInTimeRecovery.DEFAULT_MAX_HISTORY_BYTES);
        service.createTable("Recovered", List.of(new KeySchemaElement("text", "HASH")),
                List.of(new AttributeDefinition("text", "S")), 5L, 5L, REGION);
        service.updateContinuousBackups("Recovered", true, null, REGION);
        ObjectNode first = item("a");
        ObjectNode second = first.deepCopy();
        second.putObject("version").put("N", "2");
        ObjectNode third = first.deepCopy();
        third.putObject("version").put("N", "3");
        JsonNode key = JsonNodeFactory.instance.objectNode().set("text", first.get("text"));

        service.putItem("Recovered", first, REGION);
        service.putItem("Recovered", second, REGION);
        service.updateItem("Recovered", key, null, "SET version = :v", null,
                JsonNodeFactory.instance.objectNode().set(":v", third.get("version")), "ALL_OLD", REGION);
        service.createBackup("Recovered", "now", REGION);
        service.deleteItem("Recovered", key, REGION);

        List<JsonNode> kept = new ArrayList<>(changes.scan(sequence -> true).stream()
                .sorted(Comparator.comparingLong(PointInTimeChange::getSequence))
                .map(PointInTimeChange::getOldItem).filter(Objects::nonNull).toList());
        kept.addAll(backups.scan(arn -> true).getFirst().getItems());
        assertEquals(List.of(first, second, third, third), kept);
        for (JsonNode item : kept) {
            assertTrue(((DynamoDbStoredItem) item).heldBytes() < 2_000);
        }
    }

    @Test
    void aProjectionOfAStoredItemIsThatOfItsTree() {
        for (String text : TEXTS) {
            ObjectNode item = item(text);
            for (int i = 0; i < 8; i++) {
                item.putObject("a" + i).put("N", String.valueOf(i));
            }
            DynamoDbBlockItems items = new DynamoDbBlockItems();
            items.put("k", item);

            for (Set<String> names : List.of(Set.of("a7", "text", "missing"), Set.of("missing"), Set.<String>of(),
                    Set.of("a0"), Set.of("a0", "a1", "a2", "a3", "a4", "a5", "a6", "a7"))) {
                JsonNode stored = items.get("k");
                stored.get("a3");
                assertNull(stored.get((String) null));
                assertEquals(ProjectionEvaluator.trimToAttributes(item, names),
                        ProjectionEvaluator.trimToAttributes((ObjectNode) stored, names));
                assertEquals(item, stored);
            }
            for (String expression : List.of("a7, nope", "filler.nope, a0", "a1, a2, a3, a4, a5, a6")) {
                assertEquals(ProjectionEvaluator.project(item, expression, null),
                        ProjectionEvaluator.project(items.get("k"), expression, null));
            }
        }
    }

    /** A number that no write of today stores shows whether an update wrote it again. */
    @Test
    void anUpdateLeavesTheAttributesAloneThatItDoesNotName() {
        InMemoryStorage<String, TableDefinition> tables = new InMemoryStorage<>();
        InMemoryStorage<String, Map<String, JsonNode>> stored = new InMemoryStorage<>();
        RegionResolver resolver = new RegionResolver(REGION, "000000000000");
        new DynamoDbService(tables, resolver).createTable("Texts", List.of(new KeySchemaElement("text", "HASH")),
                List.of(new AttributeDefinition("text", "S")), 5L, 5L, REGION);
        ObjectNode item = item("a");
        item.putObject("old").put("N", "1.0");
        item.put("bare", "imported");
        stored.put(REGION + "::Texts", Map.of("a", item));
        DynamoDbService service = new DynamoDbService(DynamoDbNativeEngine.V2, tables, stored, resolver, null);
        JsonNode key = JsonNodeFactory.instance.objectNode().set("text", item.get("text"));

        service.updateItem("Texts", key, null, "SET filler = :n", null,
                JacksonConfig.jsonMapper().readTree("{\":n\":{\"N\":\"2.0\"}}"), "NONE", REGION);

        item.putObject("filler").put("N", "2");
        assertEquals(item, service.getItem("Texts", key, REGION),
                "the update normalized an attribute it does not name, so it cost as much as the whole item");
    }

    @Test
    void aStoreOfWholeTablesLetsTheOldBlocksGoWhenAnIndexIsAdded(@TempDir Path directory) {
        PersistentStorage<String, Map<String, JsonNode>> stored = store(directory);
        DynamoDbService service = new DynamoDbService(DynamoDbNativeEngine.V2, new InMemoryStorage<>(), stored,
                new RegionResolver(REGION, "000000000000"), null);
        service.createTable("Texts", new ArrayList<>(List.of(new KeySchemaElement("text", "HASH"))),
                new ArrayList<>(List.of(new AttributeDefinition("text", "S"))), 5L, 5L, REGION);
        ObjectNode item = item("a");
        service.putItem("Texts", item, REGION);
        JsonNode before = stored.scan(key -> true).getFirst().values().iterator().next();

        service.updateTable("Texts", null, null, List.of(new GlobalSecondaryIndex("ByFiller",
                List.of(new KeySchemaElement("filler", "HASH")), null, "KEYS_ONLY", List.of())), List.of(),
                List.of(new AttributeDefinition("filler", "S")), REGION);

        JsonNode after = stored.scan(key -> true).getFirst().values().iterator().next();
        assertEquals(item, after);
        assertNotSame(before, after, "the store still has the item in the old blocks");
    }

    @Test
    void aStoreOfWholeTablesHasNoTreesAfterARestart(@TempDir Path directory) {
        InMemoryStorage<String, TableDefinition> tables = new InMemoryStorage<>();
        DynamoDbService service = new DynamoDbService(DynamoDbNativeEngine.V2, tables, store(directory),
                new RegionResolver(REGION, "000000000000"), null);
        service.createTable("Texts", List.of(new KeySchemaElement("text", "HASH")),
                List.of(new AttributeDefinition("text", "S")), 5L, 5L, REGION);
        ObjectNode item = item("a");
        service.putItem("Texts", item, REGION);

        PersistentStorage<String, Map<String, JsonNode>> loaded = store(directory);
        loaded.load();
        new DynamoDbService(DynamoDbNativeEngine.V2, tables, loaded, new RegionResolver(REGION, "000000000000"), null);

        JsonNode kept = loaded.scan(key -> true).getFirst().values().iterator().next();
        assertEquals(item, kept);
        assertInstanceOf(DynamoDbStoredItem.class, kept);
    }

    @Test
    void aTableWithoutItemsHasItsIndexesAfterARestart() {
        InMemoryStorage<String, TableDefinition> tables = new InMemoryStorage<>();
        RegionResolver resolver = new RegionResolver(REGION, "000000000000");
        TableDefinition table = new DynamoDbService(tables, resolver).createTable("Texts",
                List.of(new KeySchemaElement("text", "HASH")),
                List.of(new AttributeDefinition("text", "S"), new AttributeDefinition("filler", "S")), 5L, 5L,
                List.of(new GlobalSecondaryIndex("ByFiller", List.of(new KeySchemaElement("filler", "HASH")), null,
                        "KEYS_ONLY", List.of())), REGION);
        InMemoryStorage<String, Map<String, JsonNode>> stored = new InMemoryStorage<>();
        DynamoDbService restarted = new DynamoDbService(DynamoDbNativeEngine.V2, tables, stored, resolver, null);

        restarted.putItem("Texts", item("a"), REGION);

        // A store in memory shares the items of the service.
        assertFalse(((DynamoDbBlockItems) stored.get(REGION + "::Texts").orElseThrow()).updateIndexes(table));
    }

    @Test
    void aTransactionDoesNotWriteWhatItOnlyChecks() {
        InMemoryStorage<String, Map<String, JsonNode>> stored = new InMemoryStorage<>();
        DynamoDbService service = new DynamoDbService(DynamoDbNativeEngine.V2, new InMemoryStorage<>(), stored,
                new RegionResolver(REGION, "000000000000"), null);
        for (String table : List.of("Checked", "Written")) {
            service.createTable(table, List.of(new KeySchemaElement("text", "HASH")),
                    List.of(new AttributeDefinition("text", "S")), 5L, 5L, REGION);
            service.putItem(table, item("a"), REGION);
        }
        DynamoDbBlockItems checked = (DynamoDbBlockItems) stored.get(REGION + "::Checked").orElseThrow();
        Map<String, JsonNode> before = checked.snapshot();
        ObjectNode check = JsonNodeFactory.instance.objectNode();
        check.putObject("ConditionCheck").put("TableName", "Checked")
                .put("ConditionExpression", "attribute_exists(filler)")
                .putObject("Key").set("text", item("a").get("text"));
        ObjectNode put = JsonNodeFactory.instance.objectNode();
        put.putObject("Put").put("TableName", "Written").set("Item", item("b"));

        service.transactWriteItems(List.of(check, put), REGION);

        assertSame(before, checked.snapshot());
        assertEquals(2, stored.get(REGION + "::Written").orElseThrow().size());
    }

    private static PersistentStorage<String, Map<String, JsonNode>> store(Path directory) {
        return new PersistentStorage<>(directory.resolve("items.json"),
                new TypeReference<Map<String, Map<String, JsonNode>>>() { });
    }

    private static ObjectNode item(String text) {
        ObjectNode item = JsonNodeFactory.instance.objectNode();
        item.putObject("text").put("S", text);
        item.putObject("filler").put("S", "x".repeat(1_000));
        return item;
    }
}
