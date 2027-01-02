package io.floci.aws.core.common;

import jakarta.ws.rs.core.UriInfo;
import tools.jackson.databind.JsonNode;

import java.time.Clock;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Opaque-cursor pagination shared by list endpoints that model AWS's {@code maxResults}/
 * {@code nextToken} pair. The cursor is the last returned item's sort key, base64
 * URL-encoded - not a raw offset, so a page stays resumable even if items are inserted or
 * removed elsewhere in the collection between requests.
 *
 * <p>{@code maxResults} is a boxed {@link Integer} deliberately: {@code null} means the
 * caller omitted it (falls back to {@code maxPage}), while {@code 0} is a real, out-of-range
 * value a caller explicitly sent and must be rejected the same as a value above {@code maxPage}
 * - AWS's own models declare {@code MaxResults} with a minimum of 1. Collapsing "omitted" and
 * "explicitly zero" onto the same primitive {@code int} sentinel is what let that distinction
 * get lost in every service that inlined this logic before this class existed.
 */
public final class Pagination {

    private Pagination() {}

    public static <T> PaginatedResult<T> paginate(List<T> all, Function<T, String> cursorOf,
                                                Integer maxResults, String nextToken,
                                                int maxPage, String errorCode) {
        return paginate(all, cursorOf, maxResults, nextToken, maxPage, maxPage, errorCode);
    }

    public static <T> PaginatedResult<T> paginate(List<T> all, Function<T, String> cursorOf,
                                                    Integer maxResults, String nextToken,
                                                    int defaultPageSize, int maxResultsLimit,
                                                    String errorCode) {
        return paginate(all, cursorOf, maxResults, nextToken, defaultPageSize, maxResultsLimit, errorCode,
                "nextToken");
    }

    /**
     * As above, naming the token parameter in the invalid-token message: query-protocol and DMS
     * operations call it {@code Marker}, and an error naming {@code nextToken} points the caller
     * at a parameter the operation does not have.
     */
    public static <T> PaginatedResult<T> paginate(List<T> all, Function<T, String> cursorOf,
                                                    Integer maxResults, String nextToken,
                                                    int defaultPageSize, int maxResultsLimit,
                                                    String errorCode, String tokenName) {
        int limit = validatePageSize(maxResults, defaultPageSize, maxResultsLimit, errorCode);
        return slice(all, cursorOf, limit,
                decodeCursor(nextToken, "", token -> new AwsException(errorCode, "Invalid " + tokenName + ".", 400)),
                "", Pagination::encodeToken);
    }

    /**
     * Validates a requested page size without slicing items or interpreting a cursor. An absent
     * value uses the caller's default; an explicit value outside {@code 1..maxResultsLimit}
     * receives the same validation error as the bounded {@link #paginate} overload.
     */
    public static int validatePageSize(Integer maxResults, int defaultPageSize, int maxResultsLimit,
                                       String errorCode) {
        return validatePageSize(maxResults, defaultPageSize, maxResultsLimit, errorCode,
                "maxResults must be between 1 and " + maxResultsLimit);
    }

    /** Validates a page size while preserving an operation-specific wire error message. */
    public static int validatePageSize(Integer maxResults, int defaultPageSize, int maxResultsLimit,
                                       String errorCode, String errorMessage) {
        return validatePageSize(maxResults, defaultPageSize, 1, maxResultsLimit, errorCode, errorMessage);
    }

    public static int validatePageSize(Integer maxResults, int defaultPageSize, int minimum, int maxResultsLimit,
                                       String errorCode, String errorMessage) {
        if (maxResults != null && (maxResults < minimum || maxResults > maxResultsLimit)) {
            throw new AwsException(errorCode, errorMessage, 400);
        }
        return maxResults != null ? maxResults : defaultPageSize;
    }

    /**
     * For callers that validate the page size and render token errors themselves, because the
     * wording differs per operation. Every cursor is prefixed with {@code namespace}, so a token
     * minted for another namespace is refused instead of being read as a position in this list,
     * while two operations listing the same resources can share one namespace and accept each
     * other's tokens.
     */
    public static <T> PaginatedResult<T> paginate(List<T> all, Function<T, String> cursorOf,
                                                  int limit, String nextToken, String namespace,
                                                  Function<String, AwsException> invalidToken) {
        return paginate(all, cursorOf, limit, nextToken, namespace, invalidToken, Comparator.naturalOrder());
    }

    /** As above, ordering cursors in the same direction as the service's list sort. */
    public static <T> PaginatedResult<T> paginate(List<T> all, Function<T, String> cursorOf,
                                                  int limit, String nextToken, String namespace,
                                                  Function<String, AwsException> invalidToken,
                                                  Comparator<String> cursorOrder) {
        if (limit < 1) {
            throw new IllegalArgumentException("limit must be at least 1, was " + limit);
        }
        String prefix = namespace + ":";
        return slice(all, cursorOf, limit, decodeCursor(nextToken, prefix, invalidToken),
                prefix, Pagination::encodeToken, cursorOrder);
    }

    /** Paginates namespaced cursors that are invalid after the supplied lifetime. */
    public static <T> PaginatedResult<T> paginateExpiring(List<T> all, Function<T, String> cursorOf,
                                                           int limit, String nextToken, String namespace,
                                                           Clock clock, Duration lifetime, SignedMarkers markers,
                                                           Function<String, AwsException> invalidToken) {
        return paginateExpiring(() -> all, cursorOf, limit, nextToken, namespace, clock, lifetime,
                markers, invalidToken);
    }

    /** Decodes the token before loading items whose lookup can fail independently. */
    public static <T> PaginatedResult<T> paginateExpiring(Supplier<List<T>> all, Function<T, String> cursorOf,
                                                           int limit, String nextToken, String namespace,
                                                           Clock clock, Duration lifetime, SignedMarkers markers,
                                                           Function<String, AwsException> invalidToken) {
        if (limit < 1) {
            throw new IllegalArgumentException("limit must be at least 1, was " + limit);
        }
        if (lifetime.isNegative()) {
            throw new IllegalArgumentException("lifetime must not be negative, was " + lifetime);
        }
        String prefix = namespace + ":";
        long nowMillis = clock.millis();
        String after = decodeExpiringCursor(nextToken, prefix, nowMillis, lifetime.toMillis(), markers, invalidToken);
        String tokenPrefix = prefix + nowMillis + ":";
        return slice(all.get(), cursorOf, limit, after, tokenPrefix, markers::issue);
    }

    /** Paginates with instance-signed markers, optionally scoped by a prefix within the signed cursor. */
    public static <T> PaginatedResult<T> paginate(List<T> all, Function<T, String> cursorOf,
                                                  int limit, String marker, SignedMarkers markers,
                                                  String scope, Function<String, AwsException> invalidMarker) {
        if (limit < 1) {
            throw new IllegalArgumentException("limit must be at least 1, was " + limit);
        }
        String after = null;
        if (marker != null) {
            String cursor = markers.cursorOf(marker);
            if (cursor == null || !cursor.startsWith(scope)) {
                throw invalidMarker.apply(marker);
            }
            after = cursor.substring(scope.length());
        }
        return slice(all, cursorOf, limit, after, scope, markers::issue);
    }

    /** Paginates markers whose scope is signed without being carried in the token. */
    public static <T> PaginatedResult<T> slice(List<T> all, Function<T, String> cursorOf,
                                               int limit, String marker, SignedMarkers markers,
                                               String scope, Function<String, AwsException> invalidMarker) {
        if (limit < 1) {
            throw new IllegalArgumentException("limit must be at least 1, was " + limit);
        }
        String after = marker == null ? null : markers.cursorOf(scope, marker);
        if (marker != null && after == null) {
            throw invalidMarker.apply(marker);
        }
        return slice(all, cursorOf, limit, after, "", cursor -> markers.issue(scope, cursor));
    }

    /** Validates service-specific bounds before applying the existing namespaced cursor format. */
    public static <T> PaginatedResult<T> paginate(List<T> all, Function<T, String> cursorOf,
                                                  Integer maxResults, String nextToken,
                                                  int defaultPageSize, int maxResultsLimit, int maxTokenLength,
                                                  String errorCode, String namespace) {
        return paginate(all, cursorOf, maxResults, nextToken, defaultPageSize, maxResultsLimit, maxTokenLength,
                errorCode, namespace, false);
    }

    /**
     * As above; when {@code tokenMustBeNonEmpty} is set, an empty token is refused instead of being
     * read as the first page, for operations whose model gives the token a minimum length of 1.
     */
    public static <T> PaginatedResult<T> paginate(List<T> all, Function<T, String> cursorOf,
                                                  Integer maxResults, String nextToken,
                                                  int defaultPageSize, int maxResultsLimit, int maxTokenLength,
                                                  String errorCode, String namespace, boolean tokenMustBeNonEmpty) {
        validatePageSizeAndToken(maxResults, nextToken, maxResultsLimit, maxTokenLength, errorCode,
                tokenMustBeNonEmpty, nextToken != null && nextToken.isEmpty()
                        ? tokenRangeMessage(maxTokenLength)
                        : "Pagination token must not exceed " + maxTokenLength + " characters.");
        return paginate(all, cursorOf, maxResults == null ? defaultPageSize : maxResults, nextToken, namespace,
                token -> new AwsException(errorCode, "Invalid pagination token.", 400));
    }

    /**
     * Paginates a list whose cursor is itself a valid API token. Unlike the namespaced overloads,
     * this leaves the sorted cursor unencoded in the response, so an API whose resource name is
     * also its token can resume after that resource has been removed.
     */
    public static <T> PaginatedResult<T> paginateUnencoded(List<T> all, Function<T, String> cursorOf,
                                                            Integer maxResults, String nextToken,
                                                            int defaultPageSize, int maxResultsLimit,
                                                            int maxTokenLength, String errorCode) {
        validatePageSizeAndToken(maxResults, nextToken, maxResultsLimit, maxTokenLength, errorCode,
                true, tokenRangeMessage(maxTokenLength));
        int limit = maxResults == null ? defaultPageSize : maxResults;
        return slice(all, cursorOf, limit, nextToken, "", Function.identity());
    }

    /**
     * The page size a request asks for, {@code defaultPageSize} when it names none, refusing one outside
     * {@code 1..maxResultsLimit} with "Page size must be between 1 and N." under {@code errorCode}: the
     * check the bounded namespaced overloads apply, for callers that page some other way.
     */
    public static int checkPageSize(Integer maxResults, int defaultPageSize, int maxResultsLimit, String errorCode) {
        if (maxResults != null && (maxResults < 1 || maxResults > maxResultsLimit)) {
            throw new AwsException(errorCode, "Page size must be between 1 and " + maxResultsLimit + ".", 400);
        }
        return maxResults == null ? defaultPageSize : maxResults;
    }

    private static void validatePageSizeAndToken(Integer maxResults, String nextToken,
                                                  int maxResultsLimit, int maxTokenLength,
                                                  String errorCode, boolean tokenMustBeNonEmpty,
                                                  String tokenErrorMessage) {
        checkPageSize(maxResults, maxResultsLimit, maxResultsLimit, errorCode);
        if (nextToken != null
                && ((tokenMustBeNonEmpty && nextToken.isEmpty()) || nextToken.length() > maxTokenLength)) {
            throw new AwsException(errorCode, tokenErrorMessage, 400);
        }
    }

    private static String tokenRangeMessage(int maxTokenLength) {
        return "Pagination token must be between 1 and " + maxTokenLength + " characters.";
    }

    /** Reads an optional JSON page size without coercing strings, fractions, or overflowing integers. */
    public static Integer parseMaxResults(JsonNode request, String field, String errorCode) {
        JsonNode value = request.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isIntegralNumber() || !JsonNodes.canConvertToInt(value)) {
            throw new AwsException(errorCode, field + " must be an integer.", 400);
        }
        return JsonNodes.intValue(value);
    }

    /** Reads an optional JSON cursor; bounds and scope are checked by the namespaced pager. */
    public static String parseNextToken(JsonNode request, String field, String errorCode) {
        JsonNode value = request.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isString()) {
            throw new AwsException(errorCode, field + " must be a string.", 400);
        }
        return value.stringValue(null);
    }

    private static <T> PaginatedResult<T> slice(List<T> all, Function<T, String> cursorOf, int limit,
                                                String after, String tokenPrefix,
                                                Function<String, String> issueToken) {
        return slice(all, cursorOf, limit, after, tokenPrefix, issueToken, Comparator.naturalOrder());
    }

    private static <T> PaginatedResult<T> slice(List<T> all, Function<T, String> cursorOf, int limit,
                                                String after, String tokenPrefix,
                                                Function<String, String> issueToken, Comparator<String> cursorOrder) {
        List<T> sorted = all.stream().sorted((left, right) ->
                cursorOrder.compare(cursorOf.apply(left), cursorOf.apply(right))).collect(Collectors.toList());
        int start = 0;
        if (after != null) {
            for (int i = 0; i < sorted.size(); i++) {
                if (cursorOrder.compare(cursorOf.apply(sorted.get(i)), after) > 0) {
                    start = i;
                    break;
                }
                start = i + 1;
            }
        }
        List<T> page = sorted.stream().skip(start).limit(limit).collect(Collectors.toList());
        String token = null;
        if (limit < sorted.size() - start && !page.isEmpty()) {
            token = issueToken.apply(tokenPrefix + cursorOf.apply(page.get(page.size() - 1)));
        }
        return new PaginatedResult<>(page, token);
    }

    /**
     * Parses a raw {@code maxResults} query-string value. Bind the JAX-RS {@code @QueryParam}
     * as {@code String}, not {@code Integer}: RESTEasy Reactive's default handling of a
     * non-numeric value for an {@code Integer}-typed {@code @QueryParam} is a 404 (the request
     * never reaches the resource method at all), not the AWS-shaped 400 a malformed parameter
     * should produce.
     */
    public static Integer parseMaxResults(String value, String errorCode) {
        return parseMaxResults(value, "maxResults", errorCode);
    }

    /** As above, naming {@code field} in the message for a page size that is not called {@code maxResults}. */
    public static Integer parseMaxResults(String value, String field, String errorCode) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw new AwsException(errorCode, field + " must be an integer.", 400);
        }
    }

    /**
     * Reads a token from the raw query so an explicit empty value stays {@code ""}: a
     * {@code @QueryParam} binding reports it as absent, which would serve the first page instead of
     * the refusal a token with a modeled minimum length of 1 calls for.
     */
    public static String rawQueryToken(UriInfo uriInfo, String name) {
        List<String> values = uriInfo.getQueryParameters().get(name);
        if (values == null || values.isEmpty()) {
            return null;
        }
        String value = values.getFirst();
        return value == null ? "" : value;
    }

    /**
     * Reads an optional page size from the raw query, rejecting a present but blank value.
     * The query name and parse field may differ where a service's existing error uses a different spelling.
     */
    public static Integer parseQueryMaxResults(UriInfo uriInfo, String queryName, String field, String errorCode) {
        String value = rawQueryToken(uriInfo, queryName);
        if (value != null && value.isBlank()) {
            throw new AwsException(errorCode, queryName + " must be an integer.", 400);
        }
        return parseMaxResults(value, field, errorCode);
    }

    /**
     * Encodes nullable scope parts without collisions between null, empty or delimiter-containing values.
     * The prefix and separator let callers preserve their existing opaque cursor format.
     */
    public static String lengthPrefixedScope(String prefix, String separator, String... parts) {
        StringBuilder scope = new StringBuilder(prefix);
        for (String part : parts) {
            scope.append(separator).append(part == null ? "-1:" : part.length() + ":" + part);
        }
        return scope.toString();
    }

    /**
     * True when {@code token} decodes to a cursor that starts with {@code prefix}, for callers that
     * need to tell a token they issued under another scope from one that is not theirs at all.
     */
    public static boolean tokenStartsWith(String token, String prefix) {
        String decoded = decodeToken(token);
        return decoded != null && decoded.startsWith(prefix);
    }

    private static String encodeToken(String cursor) {
        return Base64Url.encode(cursor);
    }

    private static String decodeCursor(String token, String prefix,
                                       Function<String, AwsException> invalidToken) {
        if (token == null || token.isEmpty()) {
            return null;
        }
        String decoded = decodeToken(token);
        if (decoded == null || !decoded.startsWith(prefix)) {
            throw invalidToken.apply(token);
        }
        return decoded.substring(prefix.length());
    }

    private static String decodeExpiringCursor(String token, String prefix, long nowMillis,
                                               long lifetimeMillis, SignedMarkers markers,
                                               Function<String, AwsException> invalidToken) {
        if (token == null || token.isEmpty()) {
            return null;
        }
        String decoded = markers.cursorOf(token);
        if (decoded == null || !decoded.startsWith(prefix)) {
            throw invalidToken.apply(token);
        }
        String issuedAndCursor = decoded.substring(prefix.length());
        int separator = issuedAndCursor.indexOf(':');
        long issuedMillis = Long.parseLong(issuedAndCursor.substring(0, separator));
        long ageMillis = nowMillis - issuedMillis;
        if (issuedMillis > nowMillis || ageMillis > lifetimeMillis) {
            throw invalidToken.apply(token);
        }
        return issuedAndCursor.substring(separator + 1);
    }

    private static String decodeToken(String token) {
        if (token == null || token.isEmpty()) {
            return null;
        }
        try {
            return Base64Url.decode(token);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
