package io.floci.aws.core.common;

import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PaginationSharedHelpersTest {

    @Test
    void lengthPrefixedScopePreservesBothExistingCursorFormats() {
        assertEquals("s3tables:ListNamespaces:3:a:b:-1::0:",
                Pagination.lengthPrefixedScope("s3tables:ListNamespaces", ":", "a:b", null, ""));
        assertEquals("pipes:ListPipes:3:a:b:-1::0:",
                Pagination.lengthPrefixedScope("pipes:ListPipes", ":", "a:b", null, ""));
        assertEquals("3:a:b-1:0:", Pagination.lengthPrefixedScope("", "", "a:b", null, ""));
        assertEquals("3:a:b-1:0:2:1:x3:y:z",
                Pagination.lengthPrefixedScope(
                        Pagination.lengthPrefixedScope("", "", "a:b", null, "") + "2:", "", "x", "y:z"));
        assertNotEquals(Pagination.lengthPrefixedScope("scope", ":", (String) null),
                Pagination.lengthPrefixedScope("scope", ":", ""));
        assertNotEquals(Pagination.lengthPrefixedScope("", "", "a:b", "c"),
                Pagination.lengthPrefixedScope("", "", "a", "b:c"));
    }

    @Test
    void queryMaxResultsDistinguishesMissingBlankAndMalformedPageSizes() {
        UriInfo uriInfo = mock(UriInfo.class);
        MultivaluedHashMap<String, String> query = new MultivaluedHashMap<>();
        when(uriInfo.getQueryParameters()).thenReturn(query);

        assertNull(Pagination.parseQueryMaxResults(uriInfo, "max_results", "maxResults", "BadRequestException"));
        for (String blank : List.of("", " ")) {
            query.putSingle("max_results", blank);
            AwsException error = assertThrows(AwsException.class, () ->
                    Pagination.parseQueryMaxResults(uriInfo, "max_results", "maxResults", "BadRequestException"));
            assertEquals("max_results must be an integer.", error.getMessage());
            assertEquals("BadRequestException", error.getErrorCode());
            assertEquals(400, error.getHttpStatus());
        }
        for (String malformed : List.of("two", "2147483648")) {
            query.putSingle("max_results", malformed);
            assertEquals("maxResults must be an integer.", assertThrows(AwsException.class, () ->
                    Pagination.parseQueryMaxResults(uriInfo, "max_results", "maxResults", "BadRequestException"))
                    .getMessage());
        }
        query.putSingle("max_results", "2");
        assertEquals(2, Pagination.parseQueryMaxResults(uriInfo, "max_results", "maxResults", "BadRequestException"));
    }

}
