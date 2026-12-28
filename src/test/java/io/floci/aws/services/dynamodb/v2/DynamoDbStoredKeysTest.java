package io.floci.aws.services.dynamodb.v2;

import io.floci.aws.services.dynamodb.DynamoDbSortableKey;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

import java.util.Arrays;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The keys in the blocks sort like the texts floci saves and compares. */
class DynamoDbStoredKeysTest {

    private static final char[] CHARS =
            {0, '#', '$', '0', '9', 'a', 'f', '\\', 0x7f, 0x80, 0x7ff, 0x800, 0xd83d, 0xde00, 0xd800, 0xe000, 0xffff};

    @Test
    void itemKeysGiveTheirTextBackAndSortLikeIt() {
        Random random = new Random(1);
        for (int i = 0; i < 200_000; i++) {
            String a = hash(random) + text(random);
            String b = random.nextInt(4) == 0 ? a + text(random) : hash(random) + text(random);

            assertEquals(a, DynamoDbItemKeyBytes.text(DynamoDbItemKeyBytes.of(a)));
            assertEquals(Integer.signum(a.compareTo(b)), Integer.signum(Arrays.compareUnsigned(
                    DynamoDbItemKeyBytes.of(a), DynamoDbItemKeyBytes.of(b))));
        }
        for (String old : List.of("", "User#1", "0123456789abcdef0123456789abcdeF", "\ud800")) {
            assertEquals(old, DynamoDbItemKeyBytes.text(DynamoDbItemKeyBytes.of(old)));
        }
    }

    @Test
    void rowKeysAndTheirPositionsSortLikeTheTextOfTheSameValues() {
        Random random = new Random(2);
        for (int i = 0; i < 200_000; i++) {
            String hash = hash(random);
            String otherHash = random.nextInt(4) == 0 ? hash(random) : hash;
            JsonNode[] a = values(random);
            JsonNode[] b = random.nextInt(3) == 0 ? Arrays.copyOf(a, 1 + random.nextInt(a.length)) : values(random);
            int positionA = random.nextInt(3);
            int positionB = random.nextInt(3);

            int expected = text(hash, a, positionA).compareTo(text(otherHash, b, positionB));

            assertEquals(Integer.signum(expected), Integer.signum(Arrays.compareUnsigned(
                    bytes(hash, a, positionA), bytes(otherHash, b, positionB))));
            assertEquals(hash, DynamoDbRowKey.hash(bytes(hash, a, positionA)));
        }
    }

    private static String text(String hash, JsonNode[] values, int position) {
        DynamoDbSortableKey key = new DynamoDbSortableKey(hash);
        Arrays.stream(values).forEach(key::add);
        return position == 0 ? key.text() : key.position(position == 1);
    }

    private static byte[] bytes(String hash, JsonNode[] values, int position) {
        DynamoDbRowKey key = new DynamoDbRowKey(hash);
        Arrays.stream(values).forEach(key::add);
        return key.position(position < 2);
    }

    private static JsonNode[] values(Random random) {
        JsonNode[] values = new JsonNode[1 + random.nextInt(3)];
        Arrays.setAll(values, i -> switch (random.nextInt(4)) {
            case 0 -> null;
            case 1 -> JsonNodeFactory.instance.objectNode().put("N", String.valueOf(random.nextInt(200) - 100));
            default -> JsonNodeFactory.instance.objectNode().put("S", text(random));
        });
        return values;
    }

    private static String hash(Random random) {
        return "%s%030x".formatted(random.nextBoolean() ? "0f" : "f0", random.nextInt(3));
    }

    private static String text(Random random) {
        StringBuilder text = new StringBuilder();
        for (int i = random.nextInt(4); i > 0; i--) {
            text.append(CHARS[random.nextInt(CHARS.length)]);
        }
        return text.toString();
    }
}
