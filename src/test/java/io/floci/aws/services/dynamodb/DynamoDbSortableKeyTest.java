package io.floci.aws.services.dynamodb;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.util.List;
import java.util.NavigableSet;
import java.util.Random;
import java.util.TreeSet;

import static io.floci.aws.services.dynamodb.DynamoDbKeyValueFixture.randomValue;
import static io.floci.aws.services.dynamodb.DynamoDbKeyValueFixture.value;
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
            JsonNode a = anyText(randomValue(type, random), random);
            JsonNode b = anyText(randomValue(type, random), random);
            int first = Integer.signum(ExpressionEvaluator.compareAttributeValues(a, b));
            JsonNode c = anyText(randomValue(type, random), random);
            JsonNode d = anyText(randomValue(type, random), random);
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

    // A number can be written in many ways, such as 10, 10.00 and 1E+1.
    private static JsonNode anyText(JsonNode value, Random random) {
        if (!value.has("N")) {
            return value;
        }
        BigDecimal number = new BigDecimal(value.get("N").asString());
        return value("N", (random.nextBoolean() ? number.stripTrailingZeros()
                : number.setScale(number.scale() + random.nextInt(3))).toString());
    }
}
