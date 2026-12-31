package io.floci.aws.services.dynamodb.v2;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.dynamodb.DynamoDbItemSize;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class DynamoDbItemFormatTest {

    private static final JsonMapper MAPPER = JacksonConfig.jsonMapper();
    private static final List<String> NAMES = List.of("pk", "sk", "missing", "\u017elu\u0165 \"\ud83d\ude00");
    // What JSON escapes, what looks like the end of a value, and one to four bytes of UTF-8 with halves of a pair.
    private static final String[] PIECES = {"a", "7", " ", "\"", "\\", "\"}", "{\"S\":\"", ",", "\n", "\u0000", "\u007f",
            "\u0165", "\u20ac", "\uffff", "\ud83d\ude00", "\ud800", "\udc00"};

    @Test
    void keysReadLikeTheTreeOfTheItem() {
        Random random = new Random(11);
        for (int i = 0; i < 20_000; i++) {
            ObjectNode item = JsonNodeFactory.instance.objectNode();
            for (String name : List.of("before", NAMES.get(3), "sk", "between", "pk")) {
                if (random.nextInt(5) != 0) {
                    item.set(name, randomValue(random));
                }
            }
            assertReadsBack(item, random.nextInt(50));
        }
    }

    @Test
    void positionsAreRightWhereTheBufferOfTheWriterEnds() {
        for (int length = 7_800; length < 8_200; length++) {
            ObjectNode item = JsonNodeFactory.instance.objectNode();
            item.putObject("before").put("S", "x".repeat(length));
            item.putObject("pk").put("S", "\u017elu\u0165");
            item.putObject("sk").put("N", "42");
            assertReadsBack(item, 3);
        }
    }

    @Test
    void anItemWithoutAttributesHasNoKeys() {
        assertReadsBack(JsonNodeFactory.instance.objectNode(), 0);
    }

    @Test
    void charactersAboveTheBasicPlaneAreWrittenAsTheyAre() {
        ObjectNode item = JsonNodeFactory.instance.objectNode();
        item.putObject("pk").put("S", "\ud83d\ude00");
        DynamoDbItemFormat.Encoded encoded = DynamoDbItemFormat.encode(item, List.of());

        assertEquals("{\"pk\":{\"S\":\"\ud83d\ude00\"}}", new String(encoded.bytes(), StandardCharsets.UTF_8));
    }

    /** Reads the item from the middle of an array, as a block holds it. */
    private static void assertReadsBack(ObjectNode item, int offset) {
        DynamoDbItemFormat.Encoded encoded = DynamoDbItemFormat.encode(item, NAMES);
        int length = encoded.length();
        assertEquals(encoded.bytes().length, DynamoDbItemFormat.lengthWithKeys(length, NAMES.size()));
        assertEquals(DynamoDbItemSize.calculateItemSize(item), encoded.size());

        byte[] block = new byte[offset + encoded.bytes().length + 10];
        Arrays.fill(block, (byte) '"');
        System.arraycopy(encoded.bytes(), 0, block, offset, encoded.bytes().length);

        assertEquals(item, MAPPER.readTree(block, offset, length));
        Map<String, JsonNode> attributes = new LinkedHashMap<>();
        item.forEachEntry(attributes::put);
        assertEquals(attributes, DynamoDbItemFormat.attributes(block, offset, length));
        for (int key = 0; key < NAMES.size(); key++) {
            assertEquals(item.get(NAMES.get(key)), DynamoDbItemFormat.key(block, offset, length, key), item::toString);
        }
        assertNull(DynamoDbItemFormat.key(block, offset, length, NAMES.indexOf("missing")));
    }

    private static JsonNode randomValue(Random random) {
        ObjectNode value = JsonNodeFactory.instance.objectNode();
        switch (random.nextInt(8)) {
            case 0 -> value.put("N", String.valueOf(random.nextInt()));
            case 1 -> value.put("B", "AAEC");
            case 2 -> value.put("BOOL", random.nextBoolean());
            case 3 -> value.put("NULL", true);
            case 4 -> value.putArray("SS").add(randomText(random)).add("b");
            case 5 -> value.putObject("M").set(randomText(random).replaceAll("[\ud800-\udfff]", ""), randomValue(random));
            default -> value.put("S", randomText(random));
        }
        return value;
    }

    private static String randomText(Random random) {
        StringBuilder text = new StringBuilder();
        for (int i = random.nextInt(6); i > 0; i--) {
            text.append(PIECES[random.nextInt(PIECES.length)]);
        }
        return text.toString();
    }
}
