package io.floci.aws.services.dynamodb;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

import java.util.List;
import java.util.NavigableMap;
import java.util.TreeMap;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DynamoDbPageTest {

    private static final int NO_LIMIT = Integer.MAX_VALUE;
    private static final String HASH = "0123456789abcdef0123456789abcdef";

    private final NavigableMap<String, JsonNode> rows = new TreeMap<>();

    @BeforeEach
    void setUp() {
        for (int i = 1; i <= 5; i++) {
            rows.put(HASH + "#" + i, JsonNodeFactory.instance.numberNode(i));
        }
    }

    @Test
    void aFullPageTellsThatThereIsMore() {
        DynamoDbPage page = read(rows, item -> true, 2, NO_LIMIT);

        assertEquals(List.of(1, 2), values(page));
        assertEquals(20, page.bytes());
        assertEquals(HASH, page.rows().getFirst().hash());
        assertEquals(10, page.rows().getFirst().size());
        assertTrue(page.hasNext());
        assertTrue(page.nextMatches());
    }

    @Test
    void theRowThatReachesTheByteLimitIsTheLastOne() {
        assertEquals(List.of(1, 2), values(read(rows, item -> true, NO_LIMIT, 20)));
        assertEquals(List.of(1, 2, 3), values(read(rows, item -> true, NO_LIMIT, 21)));
    }

    @Test
    void theFirstRowThatDoesNotMatchEndsThePage() {
        DynamoDbPage page = read(rows, item -> item.intValue() != 3, NO_LIMIT, NO_LIMIT);

        assertEquals(List.of(1, 2), values(page));
        assertTrue(page.hasNext());
        assertFalse(page.nextMatches());
    }

    @Test
    void aFullPageTellsWhetherTheNextRowMatches() {
        assertFalse(read(rows, item -> item.intValue() < 3, 2, NO_LIMIT).nextMatches());
        assertTrue(read(rows, item -> item.intValue() < 4, 2, NO_LIMIT).nextMatches());
    }

    @Test
    void thereIsNoNextRowAtTheEndOfTheRange() {
        DynamoDbPage page = read(rows, item -> true, 5, NO_LIMIT);

        assertEquals(List.of(1, 2, 3, 4, 5), values(page));
        assertFalse(page.hasNext());
        assertFalse(page.nextMatches());
        assertEquals(List.of(), values(read(new TreeMap<>(), item -> true, 5, NO_LIMIT)));
    }

    @Test
    void aDescendingRangeIsReadBackward() {
        assertEquals(List.of(5, 4), values(read(rows.descendingMap(), item -> true, 2, NO_LIMIT)));
    }

    private static DynamoDbPage read(NavigableMap<String, JsonNode> range, Predicate<JsonNode> matches,
                                     int maxRows, int maxBytes) {
        return DynamoDbPage.read(range.entrySet(), matches, item -> 10, maxRows, maxBytes);
    }

    private static List<Integer> values(DynamoDbPage page) {
        return page.rows().stream().map(row -> row.item().intValue()).toList();
    }
}
