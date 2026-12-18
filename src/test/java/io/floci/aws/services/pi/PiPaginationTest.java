package io.floci.aws.services.pi;

import io.floci.aws.services.pi.PiPagination.Item;
import io.floci.aws.services.pi.PiPagination.Key;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class PiPaginationTest {

    @Test
    void continuesAfterTheLastReturnedRowDisappears() {
        Item first = new Item(new Key(0, 3, "first"), "first");
        Item second = new Item(new Key(0, 2, "second"), "second");
        Item third = new Item(new Key(0, 1, "third"), "third");
        ObjectNode request = JsonNodeFactory.instance.objectNode().put("MaxResults", 2);
        Map<String, Object> page = new LinkedHashMap<>();
        PiPagination.page(page, "Keys", List.of(first, second, third), request);
        assertEquals(List.of("first", "second"), page.get("Keys"));
        request.put("NextToken", (String) page.get("NextToken"));

        Map<String, Object> next = new LinkedHashMap<>();
        PiPagination.page(next, "Keys", List.of(first, third), request);
        assertEquals(List.of("third"), next.get("Keys"));
        assertFalse(next.containsKey("NextToken"));

        Map<String, Object> exhausted = new LinkedHashMap<>();
        PiPagination.page(exhausted, "Keys", List.of(first), request);
        assertEquals(List.of(), exhausted.get("Keys"));
        assertFalse(exhausted.containsKey("NextToken"));
    }
}
