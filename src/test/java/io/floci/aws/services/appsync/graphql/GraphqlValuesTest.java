package io.floci.aws.services.appsync.graphql;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GraphqlValuesTest {

    @Test
    void aMapCopyKeepsANullValueAndIsUnmodifiable() {
        Map<String, Object> values = new HashMap<>();
        values.put("limit", null);
        values.put("after", "x");

        Map<String, Object> copy = GraphqlValues.copyOf(values);
        values.put("limit", 5);

        assertTrue(copy.containsKey("limit"));
        assertEquals(Arrays.asList(null, "x"), Arrays.asList(copy.get("limit"), copy.get("after")));
        assertThrows(UnsupportedOperationException.class, () -> copy.put("other", 1));
    }

    @Test
    void aListCopyKeepsANullElementAndIsUnmodifiable() {
        List<Object> values = new ArrayList<>(Arrays.asList("a", null));

        List<Object> copy = GraphqlValues.copyOf(values);
        values.clear();

        assertEquals(Arrays.asList("a", null), copy);
        assertThrows(UnsupportedOperationException.class, () -> copy.add("b"));
    }

    @Test
    void nullBecomesAnEmptyCollection() {
        assertEquals(Map.of(), GraphqlValues.copyOf((Map<String, Object>) null));
        assertEquals(List.of(), GraphqlValues.copyOf((List<Object>) null));
    }
}
