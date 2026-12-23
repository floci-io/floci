package io.floci.aws.services.dynamodb;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Base64;
import java.util.List;
import java.util.NavigableSet;
import java.util.Random;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DynamoDbSortableKeyTest {

    // Persistent stores save items under these keys, so the text of a value must never change.
    @ParameterizedTest
    @CsvSource({"N, -100, 3d6466", "N, -5, 3e6066", "N, 0, 80", "N, 0.5, c033", "N, 5, c106", "N, 42, c12b",
            "N, 42.0, c12b", "N, 100, c202", "S, a, 61", "S, ab, 6162", "S, a#b, 612362", "S, é, c3a9",
            "B, AP8=, 00ff"})
    void aValueIsTheHexOfItsSortableBytes(String type, String value, String hex) {
        assertEquals("p#" + hex, key("p", value(type, value)).text());
    }

    @ParameterizedTest
    @ValueSource(strings = {"S", "N", "B"})
    void keysSortLikeTheValuesInThem(String type) {
        Random random = new Random(1);
        for (int i = 0; i < 20_000; i++) {
            JsonNode a = randomValue(type, random);
            JsonNode b = randomValue(type, random);
            int first = Integer.signum(ExpressionEvaluator.compareAttributeValues(a, b));
            JsonNode c = randomValue(type, random);
            JsonNode d = randomValue(type, random);
            int expected = first != 0 ? first : Integer.signum(ExpressionEvaluator.compareAttributeValues(c, d));

            assertEquals(expected, Integer.signum(key("p", a, c).text().compareTo(key("p", b, d).text())),
                    () -> a + " " + c + " against " + b + " " + d);
        }
    }

    @Test
    void positionsEncloseExactlyTheKeysThatStartWithTheirValues() {
        List<String> values = List.of("a", "a#", "a#b", "a$", "ab", "b", "\u0000", "a\u0000", "\uD83D\uDE00");
        NavigableSet<String> keys = new TreeSet<>();
        for (String first : values) {
            for (String second : values) {
                keys.add(key("p", value("S", first), value("S", second)).text());
            }
        }
        for (String first : values) {
            DynamoDbSortableKey prefix = key("p", value("S", first));
            List<String> expected = values.stream()
                    .map(second -> key("p", value("S", first), value("S", second)).text()).sorted().toList();

            assertEquals(expected, List.copyOf(keys.subSet(prefix.position(true), prefix.position(false))));
        }
    }

    @Test
    void aPartitionEnclosesItsKeysAndNoOther() {
        NavigableSet<String> keys = new TreeSet<>(List.of(
                key("p", value("S", "a")).text(), key("p", value("N", "-1")).text(),
                key("p0", value("S", "a")).text(), key("o", value("S", "a")).text()));
        DynamoDbSortableKey partition = new DynamoDbSortableKey("p");

        assertEquals(2, keys.subSet(partition.position(true), partition.position(false)).size());
    }

    @Test
    void aMissingValueSortsFirst() {
        NavigableSet<String> keys = new TreeSet<>(List.of(
                key("p", value("S", "a")).text(), key("p", value("S", "\u0000")).text(),
                key("p", (JsonNode) null).text()));

        assertEquals(List.of("p#", "p#00", "p#61"), List.copyOf(keys));
    }

    private static DynamoDbSortableKey key(String partition, JsonNode... values) {
        DynamoDbSortableKey key = new DynamoDbSortableKey(partition);
        for (JsonNode value : values) {
            key.add(value);
        }
        return key;
    }

    private static JsonNode value(String type, String value) {
        return JsonNodeFactory.instance.objectNode().put(type, value);
    }

    // Short values from a small alphabet, so that equal values and prefixes of each other are common.
    private static JsonNode randomValue(String type, Random random) {
        int length = 1 + random.nextInt(3);
        return switch (type) {
            case "S" -> {
                int[] alphabet = {0, '#', '$', '0', 'a', 0xE9, 0xFFEE, 0x1F600};
                yield value("S", random.ints(length, 0, alphabet.length).map(i -> alphabet[i])
                        .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append).toString());
            }
            case "N" -> {
                int digits = random.nextInt(4) == 0 ? 38 : length;
                BigDecimal number = new BigDecimal(new BigInteger(digits * 3, random));
                int exponent = random.nextInt(3) == 0 ? random.nextInt(210) - 125 : random.nextInt(5) - 2;
                number = number.scaleByPowerOfTen(exponent);
                yield value("N", (random.nextBoolean() ? number : number.negate()).toString());
            }
            default -> {
                byte[] bytes = new byte[length];
                for (int i = 0; i < length; i++) {
                    bytes[i] = new byte[] {0, 1, 127, -128, -1}[random.nextInt(5)];
                }
                yield value("B", Base64.getEncoder().encodeToString(bytes));
            }
        };
    }
}
