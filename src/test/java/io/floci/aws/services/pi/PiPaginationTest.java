package io.floci.aws.services.pi;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.pi.PiPagination.Item;
import io.floci.aws.services.pi.PiPagination.Key;
import io.floci.aws.services.pi.PiPagination.Scope;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PiPaginationTest {

    private static final Scope SCOPE = new Scope("000000000000", "us-east-1", "db-pi-test");

    private final PiPagination pagination = new PiPagination();

    @Test
    void continuesAfterTheLastReturnedRowDisappears() {
        Item first = new Item(new Key(0, 3, "first"), () -> "first");
        Item second = new Item(new Key(0, 2, "second"), () -> "second");
        Item third = new Item(new Key(0, 1, "third"), () -> "third");
        ObjectNode request = JsonNodeFactory.instance.objectNode().put("MaxResults", 2);
        Map<String, Object> page = new LinkedHashMap<>();
        pagination.rankedPage(page, List.of(first, second, third), pagination.rankedRequest("Keys", request, SCOPE));
        assertEquals(List.of("first", "second"), page.get("Keys"));
        request.put("NextToken", (String) page.get("NextToken"));

        Map<String, Object> next = new LinkedHashMap<>();
        pagination.rankedPage(next, List.of(first, third), pagination.rankedRequest("Keys", request, SCOPE));
        assertEquals(List.of("third"), next.get("Keys"));
        assertFalse(next.containsKey("NextToken"));

        Map<String, Object> exhausted = new LinkedHashMap<>();
        pagination.rankedPage(exhausted, List.of(first), pagination.rankedRequest("Keys", request, SCOPE));
        assertEquals(List.of(), exhausted.get("Keys"));
        assertFalse(exhausted.containsKey("NextToken"));
    }

    @Test
    void rejectsTokensFromAnotherAccountOrAfterReset() {
        Item first = new Item(new Key(0, 2, "first"), () -> "first");
        Item second = new Item(new Key(0, 1, "second"), () -> "second");
        List<Item> items = List.of(first, second);
        ObjectNode request = JsonNodeFactory.instance.objectNode().put("MaxResults", 1);
        Map<String, Object> firstPage = new LinkedHashMap<>();
        pagination.rankedPage(firstPage, items, pagination.rankedRequest("Keys", request, SCOPE));
        request.put("NextToken", (String) firstPage.get("NextToken"));

        Scope otherAccount = new Scope("111111111111", SCOPE.region(), SCOPE.resource());
        assertThrows(AwsException.class,
                () -> pagination.rankedRequest("Keys", request, otherAccount));

        pagination.clear();
        assertThrows(AwsException.class,
                () -> pagination.rankedRequest("Keys", request, SCOPE));
    }

    @Test
    void purgingAnAccountInvalidatesOnlyItsTokens() {
        List<Item> items = List.of(new Item(new Key(0, 2, "first"), () -> "first"),
                new Item(new Key(0, 1, "second"), () -> "second"));
        Scope otherAccount = new Scope("111111111111", SCOPE.region(), SCOPE.resource());
        ObjectNode request = JsonNodeFactory.instance.objectNode().put("MaxResults", 1);
        Map<String, Object> page = new LinkedHashMap<>();
        Map<String, Object> otherPage = new LinkedHashMap<>();
        pagination.rankedPage(page, items, pagination.rankedRequest("Keys", request, SCOPE));
        pagination.rankedPage(otherPage, items, pagination.rankedRequest("Keys", request, otherAccount));

        pagination.purgeAccount(SCOPE.account());

        request.put("NextToken", (String) page.get("NextToken"));
        assertThrows(AwsException.class, () -> pagination.rankedRequest("Keys", request, SCOPE));
        request.put("NextToken", (String) otherPage.get("NextToken"));
        Map<String, Object> next = new LinkedHashMap<>();
        pagination.rankedPage(next, items, pagination.rankedRequest("Keys", request, otherAccount));
        assertEquals(List.of("second"), next.get("Keys"));
    }
}
