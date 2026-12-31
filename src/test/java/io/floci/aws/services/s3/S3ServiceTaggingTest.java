package io.floci.aws.services.s3;

import io.netty.handler.codec.http.QueryStringDecoder;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Tests for S3 tagging: service-layer behavior and {@link S3RequestParser} utility methods.
 *
 * <p>Phase 1 (#932): tests 10+ cover {@code hasQueryParam} false-positive fix.
 * Phase 2 (#986): tests 1-9 cover inline tagging header parsing and persistence.
 */
class S3ServiceTaggingTest {

    // ========== Phase 2: Inline tagging header parsing ==========

    // (Tests 1-9 will be added in Phase 2 — fix/s3-putobject-inline-tagging)

    // ========== Phase 1: hasQueryParam false-positive fix ==========

    @Test
    void hasQueryParamReturnsTrueForExactParamName() {
        assertTrue(has("tagging", "tagging"));
    }

    @Test
    void hasQueryParamReturnsTrueForParamWithValue() {
        assertTrue(has("tagging=", "tagging"));
    }

    @Test
    void hasQueryParamReturnsTrueForParamAmongOthers() {
        assertTrue(has(
                "versionId=abc&tagging&acl", "tagging"));
    }

    @Test
    void hasQueryParamReturnsFalseForNullQuery() {
        assertFalse(has(null, "tagging"));
    }

    @Test
    void hasQueryParamReturnsFalseForEmptyQuery() {
        assertFalse(has("", "tagging"));
    }

    @Test
    void hasQueryParamNoFalsePositiveOnValueContainingParamName() {
        // This is the actual #932 bug: X-Amz-SignedHeaders value contains "x-amz-tagging"
        // but there is no "tagging" query parameter. The old code would falsely match.
        String query = "X-Amz-SignedHeaders=host%3Bx-amz-tagging&X-Amz-Algorithm=AWS4-HMAC-SHA256";
        assertFalse(has(query, "tagging"));
    }

    @Test
    void hasQueryParamNoFalsePositiveOnPartialPrefix() {
        // "tagging" should not match "tag"
        assertFalse(has("tagging", "tag"));
    }

    @Test
    void hasQueryParamDetectsParamValueContainsEquals() {
        // Param with = in value — only the first = is the delimiter
        String query = "X-Amz-Credential=test/2024/us-east-1/s3/aws4_request";
        assertTrue(has(query, "X-Amz-Credential"));
    }

    @Test
    void hasQueryParamNoFalsePositiveOnUnrelatedQuery() {
        String query = "versionId=abc&uploadId=xyz";
        assertFalse(has(query, "tagging"));
        assertFalse(has(query, "acl"));
    }

    @Test
    void hasQueryParam_encodedAmpersandInValue_isNoMatch() {
        assertFalse(has("prefix=a%26tagging", "tagging"));
    }

    @Test
    void hasQueryParam_caseVariantBeforeName_matchesOnlyExactCase() {
        assertTrue(has("Tagging&tagging", "tagging"));
        assertFalse(has("Tagging", "tagging"));
    }

    @Test
    void hasQueryParam_encodedName_matches() {
        assertTrue(has("%74agging", "tagging"));
    }

    /** Asks about a query decoded as the server decodes it. */
    private static boolean has(String query, String param) {
        MultivaluedMap<String, String> decoded = new MultivaluedHashMap<>();
        if (query != null) {
            new QueryStringDecoder(query, false).parameters().forEach(decoded::put);
        }
        UriInfo uriInfo = mock(UriInfo.class);
        when(uriInfo.getQueryParameters()).thenReturn(decoded);
        return S3RequestParser.hasQueryParam(uriInfo, param);
    }
}
