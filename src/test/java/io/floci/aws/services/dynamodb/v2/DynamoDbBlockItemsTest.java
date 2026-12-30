package io.floci.aws.services.dynamodb.v2;

import io.floci.aws.services.dynamodb.DynamoDbAccessPath;
import io.floci.aws.services.dynamodb.DynamoDbKeyHash;
import io.floci.aws.services.dynamodb.DynamoDbPage;
import io.floci.aws.services.dynamodb.DynamoDbRange;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.GlobalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DynamoDbBlockItemsTest {

    @Test
    void itemsReadLikeASortedMap() {
        Random random = new Random(3);
        for (int round = 0; round < 3; round++) {
            DynamoDbBlockItems items = new DynamoDbBlockItems(DynamoDbItemBlocksTest.EAGER);
            TreeMap<String, JsonNode> expected = new TreeMap<>();
            for (int i = 0; i < 2_000; i++) {
                String key = itemKey(random.nextInt(500));
                if (random.nextInt(4) == 0) {
                    assertEquals(expected.remove(key), items.remove(key));
                } else {
                    expected.put(key, item(random.nextInt(500), i));
                    items.put(key, expected.get(key));
                }
            }
            // The key of an item without its partition key, which old versions stored.
            expected.put("", item(1, 1));
            items.put("", expected.get(""));

            assertEquals(expected.size(), items.size());
            assertEquals(List.copyOf(expected.keySet()), List.copyOf(items.keySet()));
            assertEquals(List.copyOf(expected.values()), List.copyOf(items.values()));
            assertEquals(expected, items.snapshot());
            expected.forEach((key, item) -> assertEquals(item, items.get(key)));
        }
    }

    @Test
    void parallelWritersKeepTheItemsAndTheIndexesTogether() throws Exception {
        TableDefinition table = table();
        DynamoDbAccessPath path =
                DynamoDbAccessPath.ofKeySchema(table, table.getGlobalSecondaryIndexes().getFirst().getKeySchema());
        DynamoDbBlockItems items = new DynamoDbBlockItems(DynamoDbItemBlocksTest.EAGER);
        items.updateIndexes(table);
        AtomicBoolean stop = new AtomicBoolean();
        try (ExecutorService executor = Executors.newFixedThreadPool(8)) {
            List<Future<?>> writers = new ArrayList<>();
            for (int w = 0; w < 6; w++) {
                int writer = w;
                writers.add(executor.submit(() -> {
                    Random random = new Random(writer);
                    for (int i = 0; i < 20_000; i++) {
                        // As in the service, one lock per item: each writer has items of its own.
                        int id = random.nextInt(100) * 6 + writer;
                        if (random.nextInt(5) == 0) {
                            items.remove(itemKey(id));
                        } else {
                            items.put(itemKey(id), item(id, i));
                        }
                    }
                }));
            }
            Future<?> indexes = executor.submit(() -> {
                while (!stop.get()) {
                    items.updateIndexes(new TableDefinition("T", table.getKeySchema(),
                            table.getAttributeDefinitions(), "us-east-1", "000000000000"));
                    items.updateIndexes(table);
                    // The lock is not fair, so a loop without a pause can keep all writers waiting.
                    LockSupport.parkNanos(100_000);
                }
            });
            try {
                for (Future<?> writer : writers) {
                    writer.get();
                }
            } finally {
                stop.set(true);
            }
            indexes.get();
        }

        DynamoDbBlockItems fresh = new DynamoDbBlockItems(DynamoDbItemBlocksTest.EAGER);
        fresh.updateIndexes(table);
        items.forEach(fresh::put);
        assertTrue(100 < items.size());
        assertEquals(rows(fresh, path), rows(items, path));
        assertEquals(fresh.usage().itemBytes(), items.usage().itemBytes());
    }

    @Test
    void aReaderSeesEveryItemOnceInTheTableAndTheIndex() throws Exception {
        TableDefinition table = table();
        DynamoDbAccessPath path =
                DynamoDbAccessPath.ofKeySchema(table, table.getGlobalSecondaryIndexes().getFirst().getKeySchema());
        DynamoDbBlockItems items = new DynamoDbBlockItems(DynamoDbItemBlocksTest.EAGER);
        items.updateIndexes(table);
        for (int id = 0; id < 300; id++) {
            items.put(itemKey(id), item(id, 0));
        }
        AtomicBoolean stop = new AtomicBoolean();
        try (ExecutorService executor = Executors.newFixedThreadPool(4)) {
            List<Future<?>> readers = new ArrayList<>();
            for (int r = 0; r < 3; r++) {
                readers.add(executor.submit(() -> {
                    while (!stop.get()) {
                        assertEquals(300, items.values().size());
                        assertEquals(300, items.values().stream().map(item -> item.path("id")).distinct().count());
                        List<JsonNode> ids = rows(items, path).stream().map(item -> item.path("id")).toList();
                        assertEquals(300, ids.size());
                        assertEquals(300, ids.stream().distinct().count());
                    }
                }));
            }
            Random random = new Random(5);
            try {
                for (int i = 0; i < 60_000; i++) {
                    int id = random.nextInt(300);
                    // Always in the index, but in another partition of it.
                    items.put(itemKey(id), item(id, 3 * random.nextInt(1_000)));
                }
            } finally {
                stop.set(true);
            }
            for (Future<?> reader : readers) {
                reader.get();
            }
        }
    }

    @Test
    void itemsWithTheSameIndexKeyStayApart() {
        TableDefinition table = table();
        DynamoDbAccessPath path =
                DynamoDbAccessPath.ofKeySchema(table, table.getGlobalSecondaryIndexes().getFirst().getKeySchema());
        for (boolean indexFirst : new boolean[] {true, false}) {
            DynamoDbBlockItems items = new DynamoDbBlockItems(DynamoDbItemBlocksTest.EAGER);
            if (indexFirst) {
                items.updateIndexes(table);
            }
            // As old versions stored them, without the key of the table. Two keys end with half a surrogate pair.
            List<String> keys = List.of("old", "old\ud800", "old\udc00");
            for (int i = 0; i < 3; i++) {
                ObjectNode item = item(i, 0);
                item.remove("id");
                items.put(keys.get(i), item);
                items.put(keys.get(i), item);
            }
            items.updateIndexes(table);
            assertEquals(3, rows(items, path).size());
            items.remove(keys.get(0));
            assertEquals(2, rows(items, path).size());
            items.remove(keys.get(1));
            items.remove(keys.get(2));
            assertEquals(List.of(), rows(items, path));
        }
    }

    @Test
    void newItemsMoveOldOnesOutOfABlockFullOfHoles() {
        DynamoDbBlockItems items = new DynamoDbBlockItems(DynamoDbItemBlocksTest.EAGER);
        for (int id = 0; id < 500; id++) {
            items.put(itemKey(id), item(id, 0));
        }
        for (int id = 1; id < 500; id++) {
            items.remove(itemKey(id));
        }
        // The newest block is never vacuumed, and no item is written twice after it was full.
        for (int id = 500; id < 1_500; id++) {
            items.put(itemKey(id), item(id, 0));
        }

        DynamoDbBlockItems fresh = new DynamoDbBlockItems(DynamoDbItemBlocksTest.EAGER);
        items.forEach(fresh::put);
        assertEquals(fresh.usage(), items.usage());
    }

    @Test
    void aDeletedIndexComesBackWithEveryItem() {
        TableDefinition table = table();
        TableDefinition without = new TableDefinition("T", table.getKeySchema(), table.getAttributeDefinitions(),
                "us-east-1", "000000000000");
        DynamoDbAccessPath path =
                DynamoDbAccessPath.ofKeySchema(table, table.getGlobalSecondaryIndexes().getFirst().getKeySchema());
        DynamoDbBlockItems items = new DynamoDbBlockItems(DynamoDbItemBlocksTest.EAGER);
        items.updateIndexes(table);
        items.put(itemKey(1), item(1, 0));
        items.updateIndexes(without);
        // Enough versions of an item to vacuum records with the slot of the deleted index.
        for (int i = 0; i < 1_000; i++) {
            items.put(itemKey(2), item(2, i));
        }
        items.updateIndexes(table);
        items.put(itemKey(3), item(3, 0));
        assertEquals(3, rows(items, path).size());
        assertEquals(3, items.size());
    }

    private static List<JsonNode> rows(DynamoDbBlockItems items, DynamoDbAccessPath path) {
        return items.read(table(), DynamoDbRange.ofHashes(path, "0".repeat(32), "f".repeat(32), null),
                item -> true, item -> 1, Integer.MAX_VALUE, Integer.MAX_VALUE).rows().stream()
                .map(DynamoDbPage.Row::item).toList();
    }

    private static TableDefinition table() {
        TableDefinition table = new TableDefinition("T", List.of(new KeySchemaElement("id", "HASH")),
                List.of(new AttributeDefinition("id", "S"), new AttributeDefinition("g", "S")),
                "us-east-1", "000000000000");
        GlobalSecondaryIndex index = new GlobalSecondaryIndex();
        index.setIndexName("sparse");
        index.setKeySchema(List.of(new KeySchemaElement("g", "HASH")));
        table.setGlobalSecondaryIndexes(List.of(index));
        return table;
    }

    private static String itemKey(int id) {
        return DynamoDbKeyHash.hex(item(id, 0), List.of("id")) + "#" + id;
    }

    /** Every third version is in the sparse index. */
    private static ObjectNode item(int id, int version) {
        ObjectNode item = JsonNodeFactory.instance.objectNode();
        item.putObject("id").put("S", "id" + id);
        item.putObject("version").put("N", String.valueOf(version));
        if (version % 3 == 0) {
            item.putObject("g").put("S", "g" + version % 7);
        }
        return item;
    }
}
