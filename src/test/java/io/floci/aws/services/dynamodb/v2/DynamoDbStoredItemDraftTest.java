package io.floci.aws.services.dynamodb.v2;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.dynamodb.DynamoDbItemDraft;
import io.floci.aws.services.dynamodb.DynamoDbItemSize;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A draft must end as the same bytes as a tree of the whole item with the same changes. */
class DynamoDbStoredItemDraftTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final List<String> KEYS = List.of("pk", "g");
    private static final List<String> NAMES = List.of("pk", "a", "b", "g", "\u017elu\u0165", "quo\"te", "m", "l", "new", "n");
    private static final List<String> TEXTS =
            List.of("", "a", "\"", "\\", "\"},\"b\":{\"S\":\"", "\u20ac", "\ud83d\ude00", "\n", "x".repeat(9_000));

    @Test
    void randomChangesEndAsTheBytesOfAChangedTree() {
        for (int seed = 0; seed < 20_000; seed++) {
            Random random = new Random(seed);
            ObjectNode tree = JsonNodeFactory.instance.objectNode();
            for (String name : NAMES) {
                if (random.nextInt(4) != 0) {
                    tree.set(name, value(random, 0));
                }
            }
            JsonNode stored = stored(tree);
            ObjectNode original = tree.deepCopy();
            ObjectNode draft = DynamoDbItemDraft.of(stored);
            for (int change = random.nextInt(6); change > 0; change--) {
                long same = random.nextLong();
                change(tree, new Random(same));
                change(draft, new Random(same));
                assertEquals(DynamoDbItemSize.calculateItemSize(tree), DynamoDbItemSize.calculateItemSize(draft),
                        "size, seed " + seed);
            }
            assertEquals(tree.size(), draft.size());

            DynamoDbItemFormat.Encoded expected = DynamoDbItemFormat.encode(tree, KEYS);
            DynamoDbItemFormat.Encoded actual = DynamoDbItemFormat.encode(draft, KEYS);
            assertArrayEquals(expected.bytes(), actual.bytes(), "seed " + seed);
            assertEquals(expected.size(), actual.size());
            assertEquals(tree, draft, "seed " + seed);
            assertEquals(tree, draft.deepCopy());
            assertEquals(original, stored, "the stored item has changed, seed " + seed);
        }
    }

    /** This is what makes a small change of a large item cheap. */
    @Test
    void anAttributeNobodyAsksForIsNeverRead() {
        ObjectNode tree = JsonNodeFactory.instance.objectNode();
        List.of("pk", "read", "set", "removed", "alone").forEach(name -> tree.putObject(name).put("S", name));
        DynamoDbStoredItemDraft draft = (DynamoDbStoredItemDraft) DynamoDbItemDraft.of(stored(tree));

        assertTrue(draft.has("alone"));
        draft.get("read");
        draft.putObject("set").put("S", "new");
        draft.remove("removed");
        draft.itemSize();
        DynamoDbItemFormat.encode(draft, KEYS);

        assertEquals(List.of("read", "set"), List.copyOf(draft.changed().propertyNames()));
        for (String name : List.of("pk", "alone")) {
            assertInstanceOf(DynamoDbStoredJson.class, draft.parts().get(name),
                    name + " was read, so an update costs as much as all of its item");
        }
    }

    private static JsonNode stored(ObjectNode tree) {
        DynamoDbBlockItems items = new DynamoDbBlockItems();
        items.put("before", MAPPER.readTree("{\"pk\":{\"S\":\"before\"}}"));
        items.put("k", tree);
        return items.get("k");
    }

    private static void change(ObjectNode item, Random random) {
        String name = NAMES.get(random.nextInt(NAMES.size()));
        JsonNode value = item.get(name);
        switch (random.nextInt(5)) {
            case 0 -> item.remove(name);
            case 1 -> {
                item.remove(name);
                item.set(name, value(random, 0));
            }
            case 2 -> {
                // An update changes maps and lists in place.
                if (value != null && value.get("M") instanceof ObjectNode map) {
                    map.set("in", value(random, 1));
                } else if (value != null && value.get("L") instanceof ArrayNode list) {
                    list.add(value(random, 1));
                }
            }
            case 3 -> item.has(name);
            default -> item.set(name, value(random, 0));
        }
    }

    private static JsonNode value(Random random, int depth) {
        ObjectNode value = JsonNodeFactory.instance.objectNode();
        switch (random.nextInt(depth < 3 ? 8 : 5)) {
            case 0 -> value.put("N", String.valueOf(random.nextInt(2_000) - 1_000));
            case 1 -> value.put("BOOL", random.nextBoolean());
            case 2 -> value.put("NULL", true);
            case 3 -> value.putArray("SS").add("a").add(text(random));
            case 5 -> value.putObject("M").set(text(random), value(random, depth + 1));
            case 6, 7 -> {
                List<JsonNode> elements = new ArrayList<>();
                for (int i = random.nextInt(3); i > 0; i--) {
                    elements.add(value(random, depth + 1));
                }
                value.putArray("L").addAll(elements);
            }
            default -> value.put("S", text(random));
        }
        return value;
    }

    private static String text(Random random) {
        // The long one crosses the end of a buffer of the writer, and is rare because it is slow.
        return TEXTS.get(random.nextInt(random.nextInt(50) == 0 ? TEXTS.size() : TEXTS.size() - 1));
    }
}
