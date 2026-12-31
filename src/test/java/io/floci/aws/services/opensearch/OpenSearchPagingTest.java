package io.floci.aws.services.opensearch;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OpenSearchPagingTest {

    private static final List<String> NAMES = List.of("a", "b", "c");
    private static final Function<String, AwsException> INVALID_TOKEN =
            token -> new AwsException("InvalidPaginationTokenException", "Pagination token provided is invalid", 400);

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void aRequestHoldsOnlyWhatTheQueryGives() {
        ObjectNode empty = OpenSearchPaging.request(objectMapper, "PackageID", null, null, null);
        assertTrue(empty.isEmpty());
        assertNull(OpenSearchPaging.maxResults(empty));

        ObjectNode full = OpenSearchPaging.request(objectMapper, "PackageID", "", "25", "token");
        assertEquals("", full.get("PackageID").asString());
        assertTrue(full.get("MaxResults").isInt());
        assertEquals(25, OpenSearchPaging.maxResults(full));
        assertEquals("token", full.get("NextToken").asString());
    }

    @Test
    void aPageSizeThatIsNoNumberStaysAStringForTheShapeToRefuse() {
        for (String size : new String[]{"many", "1.5", "", "12345678901"}) {
            ObjectNode request = OpenSearchPaging.request(objectMapper, "PackageID", "F1", size, null);
            assertTrue(request.get("MaxResults").isString(), size);
        }
        assertEquals(-1, OpenSearchPaging.maxResults(OpenSearchPaging.request(objectMapper, "PackageID", "F1", "-1",
                null)));
    }

    @Test
    void aPageFollowsItsTokenWithinItsListing() {
        PaginatedResult<String> first = page(2, null, "names");
        assertEquals(List.of("a", "b"), first.items());
        PaginatedResult<String> second = page(2, first.nextToken(), "names");
        assertEquals(List.of("c"), second.items());
        assertNull(second.nextToken());

        AwsException other = assertThrows(AwsException.class, () -> page(2, first.nextToken(), "others"));
        assertEquals("InvalidPaginationTokenException", other.getErrorCode());
    }

    @Test
    void noPageSizeAndZeroAreTheDefaultOneAndANegativeOneIsRefused() {
        assertEquals(NAMES, page(null, null, "names").items());
        assertEquals(NAMES, page(0, null, "names").items());
        AwsException negative = assertThrows(AwsException.class, () -> page(-1, null, "names"));
        assertEquals("ValidationException", negative.getErrorCode());
        assertEquals(400, negative.getHttpStatus());
    }

    @Test
    void anAnswerNamesItsPageAndItsToken() {
        Function<String, ObjectNode> node = name -> objectMapper.createObjectNode().put("Name", name);
        ObjectNode partial = OpenSearchPaging.node(objectMapper, "Names", page(2, null, "names"), node);
        assertEquals(List.of("a", "b"), partial.get("Names").valueStream().map(name -> name.get("Name").asString())
                .toList());
        assertFalse(partial.get("NextToken").isNull());

        ObjectNode last = OpenSearchPaging.node(objectMapper, "Names", page(null, null, "names"), node);
        assertEquals(3, last.get("Names").size());
        assertTrue(last.get("NextToken").isNull());
    }

    private static PaginatedResult<String> page(Integer maxResults, String nextToken, String listing) {
        return OpenSearchPaging.page(NAMES, Function.identity(), maxResults, nextToken, listing, INVALID_TOKEN);
    }
}
