package io.floci.aws.services.s3;

import io.floci.aws.core.common.ResteasyRequests;
import jakarta.ws.rs.core.UriInfo;

/**
 * Package-private utility for parsing S3 request elements.
 * Methods are static and stateless for direct testability.
 *
 * <p>Created in Phase 1 (#932) with {@link #hasQueryParam(UriInfo, String)}.
 * Extended in Phase 2 (#986) with {@link #parseTaggingHeader(String)}.
 */
final class S3RequestParser {

    private S3RequestParser() {
    }

    /** Whether the request sends a query parameter of this name, with a value or without one. */
    static boolean hasQueryParam(UriInfo uriInfo, String param) {
        return ResteasyRequests.queryParameters(uriInfo).containsKey(param);
    }
}
