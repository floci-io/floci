package io.floci.aws.services.dynamodb.v2;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.dynamodb.DynamoDbHeldItem;
import io.floci.aws.services.dynamodb.DynamoDbItemSize;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DynamoDbItemBlocksTest {

    /** Vacuums whenever the holes take more than a quarter of the space of the items. */
    static final DynamoDbVacuumPolicy EAGER = new DynamoDbVacuumPolicy(0, () -> true);
    private static final DynamoDbVacuumPolicy NEVER = new DynamoDbVacuumPolicy(Long.MAX_VALUE, () -> false);
    private static final String REGION = "us-east-1";
    private static final String[] TEXTS =
            {"plain", "\u017elu\u0165", "\ud83d\ude00", "a\ud800b", "\udc00", "\"}{\\\n\u0000"};

    @Test
    void randomWritesReadBackAsTheyWereWritten() {
        for (DynamoDbVacuumPolicy policy : List.of(EAGER, DynamoDbVacuumPolicy.USUAL, NEVER)) {
            randomWritesReadBackAsTheyWereWritten(new DynamoDbBlockItems(policy));
        }
    }

    private static void randomWritesReadBackAsTheyWereWritten(DynamoDbBlockItems items) {
        Random random = new Random(7);
        Map<String, JsonNode> expected = new TreeMap<>();
        for (int i = 0; i < 40_000; i++) {
            String key = "k" + random.nextInt(random.nextInt(10) == 0 ? 2_000 : 50);
            if (random.nextInt(10) == 0) {
                assertEquals(expected.remove(key), items.remove(key));
            } else {
                int length = random.nextInt(500) == 0 ? random.nextInt(600_000) : random.nextInt(2_000);
                ObjectNode item = item(TEXTS[random.nextInt(TEXTS.length)], length);
                assertEquals(expected.put(key, item), items.put(key, item));
            }
            if (i % 5_000 == 0) {
                assertEquals(expected, new TreeMap<>(items));
            }
        }
        assertEquals(expected, new TreeMap<>(items));
        assertEquals(new ArrayList<>(expected.values()), new ArrayList<>(items.values()));
        assertNull(items.get("none"));
    }

    @Test
    void aBlockWithoutItemsIsNotHeld() {
        DynamoDbBlockItems items = new DynamoDbBlockItems();
        for (int i = 0; i < 20_000; i++) {
            items.put("hot" + i % 10, item("hot", 1_000));
        }
        DynamoDbBlockItems.Usage usage = items.usage();
        assertEquals(10, usage.items());
        assertTrue(usage.blocks() <= 2, usage::toString);
    }

    @Test
    void aFewItemsDoNotKeepManyBlocks() {
        DynamoDbBlockItems usual = new DynamoDbBlockItems();
        DynamoDbBlockItems never = new DynamoDbBlockItems(NEVER);
        Map<String, JsonNode> expected = new TreeMap<>();
        for (int i = 0; i < 200; i++) {
            ObjectNode log = item(TEXTS[i % TEXTS.length], 1_000);
            expected.put("log" + i, log);
            for (DynamoDbBlockItems items : List.of(usual, never)) {
                items.put("log" + i, log);
                for (int j = 0; j < 10; j++) {
                    items.put("counter", item("counter", 100_000));
                }
            }
        }
        expected.put("counter", item("counter", 100_000));
        JsonNode readBefore = usual.get("log7");
        assertEquals(expected, new TreeMap<>(never));
        assertEquals(expected, new TreeMap<>(usual));
        for (int i = 0; i < 100; i++) {
            usual.put("counter", item("counter", 100_000));
        }
        assertEquals(expected.get("log7"), readBefore);

        assertTrue(20_000_000 < never.usage().blockBytes(), () -> never.usage().toString());
        assertTrue(usual.usage().blockBytes() < 2_000_000, () -> usual.usage().toString());
    }

    @Test
    void aHalfFullHeapKeepsTheHolesSmall() {
        DynamoDbBlockItems items = new DynamoDbBlockItems(new DynamoDbVacuumPolicy(64 * 1024, () -> true));
        Random random = new Random(11);
        for (int i = 0; i < 100_000; i++) {
            items.put("k" + (i < 10_000 ? i : random.nextInt(10_000)), item("v" + i, 1_000));
        }
        DynamoDbBlockItems.Usage usage = items.usage();
        assertEquals(10_000, usage.items());
        assertTrue(usage.blockBytes() < 1.5 * usage.itemBytes(), usage::toString);
    }

    @Test
    void aTableThatShrinksGivesItsBlocksBack() {
        DynamoDbBlockItems items = new DynamoDbBlockItems();
        for (int i = 0; i < 20_000; i++) {
            items.put("k" + i, item("v" + i, 1_000));
        }
        for (int i = 0; i < 20_000; i++) {
            if (i % 100 != 0) {
                items.remove("k" + i);
            }
        }
        DynamoDbBlockItems.Usage usage = items.usage();
        assertEquals(200, usage.items());
        assertTrue(usage.blockBytes() < 2_500_000, usage::toString);
        assertEquals(item("v19900", 1_000), items.get("k19900"));
    }

    @Test
    void anEmptiedTableKeepsNoBlock() {
        DynamoDbBlockItems items = new DynamoDbBlockItems();
        for (int i = 0; i < 1_000; i++) {
            items.put("k" + i, item("v" + i, 1_000));
        }
        for (int i = 0; i < 1_000; i++) {
            items.remove("k" + i);
        }
        assertEquals(new DynamoDbBlockItems.Usage(0, 0, 0, 0), items.usage());

        items.put("again", item("v", 10));
        assertEquals(item("v", 10), items.get("again"));
        assertEquals(1, items.usage().blocks());
    }

    @Test
    void theItemsAreCountedThroughEveryChange() {
        DynamoDbBlockItems items = new DynamoDbBlockItems(EAGER);
        Random random = new Random(5);
        for (int i = 0; i < 5_000; i++) {
            String key = "k" + random.nextInt(100);
            if (random.nextInt(4) == 0) {
                items.remove(key);
            } else {
                items.put(key, item("counted", random.nextInt(100_000)));
            }
        }

        DynamoDbBlockItems fresh = new DynamoDbBlockItems();
        items.forEach(fresh::put);
        assertEquals(fresh.usage().itemBytes(), items.usage().itemBytes());
    }

    @Test
    void aStoredItemAnswersLikeItsTree() {
        JsonMapper mapper = JacksonConfig.jsonMapper();
        for (String text : TEXTS) {
            ObjectNode item = item(text, 10_000);
            for (int i = 0; i < 8; i++) {
                item.putObject("a" + i).put("N", String.valueOf(i));
            }
            DynamoDbBlockItems items = new DynamoDbBlockItems();
            items.put("k", item);

            JsonNode untouched = mapper.readTree(mapper.writeValueAsBytes(List.of(items.get("k"), items.get("k"))));
            assertEquals(item, untouched.get(0));
            assertEquals(item, untouched.get(1));
            assertEquals(item, JacksonConfig.cborMapper().valueToTree(items.get("k")));
            assertEquals(DynamoDbItemSize.calculateItemSize(item), DynamoDbItemSize.calculateItemSize(items.get("k")));

            JsonNode stored = items.get("k");
            assertNull(stored.get("missing"));
            for (String name : item.propertyNames()) {
                assertEquals(item.get(name), stored.get(name));
            }
            ObjectNode copy = (ObjectNode) items.get("k").deepCopy();
            ((ObjectNode) copy.get("a0")).put("N", "42");
            assertEquals("42", mapper.readTree(mapper.writeValueAsBytes(copy)).path("a0").path("N").asString());
            assertEquals("42", copy.deepCopy().path("a0").path("N").asString());
            assertEquals(item, DynamoDbHeldItem.toKeep(items.get("k")));
            ObjectNode readOnly = (ObjectNode) items.get("k");
            assertThrows(UnsupportedOperationException.class, () -> readOnly.remove("filler"));
            assertThrows(UnsupportedOperationException.class, () -> readOnly.put("filler", "y"));
            assertEquals(item, readOnly);
        }
    }

    @Test
    void severalThreadsCanReadTheSameStoredItem() throws Exception {
        ObjectNode item = item("shared", 100);
        for (int i = 0; i < 12; i++) {
            item.putObject("a" + i).put("N", String.valueOf(i));
        }
        DynamoDbBlockItems items = new DynamoDbBlockItems();
        items.put("k", item);
        try (ExecutorService executor = Executors.newFixedThreadPool(4)) {
            for (int round = 0; round < 3_000; round++) {
                JsonNode shared = DynamoDbHeldItem.toKeep(items.get("k"));
                CyclicBarrier start = new CyclicBarrier(4);
                List<Future<JsonNode>> readers = new ArrayList<>();
                for (int reader = 0; reader < 4; reader++) {
                    int first = reader;
                    readers.add(executor.submit(() -> {
                        start.await();
                        for (int i = 0; i < 12; i++) {
                            String name = "a" + (first + i) % 12;
                            assertEquals(item.get(name), shared.get(name));
                        }
                        return shared.deepCopy();
                    }));
                }
                for (Future<JsonNode> reader : readers) {
                    assertEquals(item, reader.get());
                }
            }
        }
    }

    @Test
    void keysAreReadFromTheirPositions() {
        DynamoDbItemBlocks blocks = new DynamoDbItemBlocks();
        byte[] tableKey = {1, 2, 3};
        byte[][] indexKeys = {{4}, null, {5, 6}};
        List<String> names = List.of("last", "text", "filler", "missing", "k\u0065y \"\ud83d\ude00", "list");
        blocks.startAgain(names, 3);
        for (String text : TEXTS) {
            for (int length : new int[] {0, 1, 3_900, 7_900, 7_990, 8_000, 30_000, 300_000}) {
                ObjectNode item = item(text, length);
                item.putObject("k\u0065y \"\ud83d\ude00").put("B", "AAEC");
                item.putObject("last").put("N", "7");
                long first = blocks.add(DynamoDbItemFormat.encode(item, names), tableKey, indexKeys);
                blocks.add(DynamoDbItemFormat.encode(item, names), new byte[0], indexKeys);
                long second = blocks.copy(first);
                DynamoDbItemBlocks.Item stored = DynamoDbItemBlocks.item(blocks.all(), first);
                DynamoDbItemBlocks.Item moved = DynamoDbItemBlocks.item(blocks.all(), second);
                assertEquals(DynamoDbItemBlocks.recordLength(blocks.all(), first),
                        DynamoDbItemBlocks.recordLength(blocks.all(), second));
                assertArrayEquals(tableKey, DynamoDbItemBlocks.key(blocks.all(), second, 0));
                for (int slot = 0; slot < 3; slot++) {
                    assertArrayEquals(indexKeys[slot], DynamoDbItemBlocks.key(blocks.all(), second, 1 + slot));
                }
                names.forEach(name -> assertEquals(item.get(name), stored.key(name), name));
                names.forEach(name -> assertEquals(item.get(name), moved.read().get(name), name));
                assertEquals(item, stored.read());
                assertEquals(item, moved.read());
            }
        }
    }

    private static ObjectNode item(String text, int length) {
        ObjectNode item = JsonNodeFactory.instance.objectNode();
        item.putObject("text").put("S", text);
        item.putObject("filler").put("S", "x".repeat(length));
        item.putObject("list").putArray("L").addObject().put("N", "42");
        return item;
    }
}
