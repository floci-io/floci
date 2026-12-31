package io.floci.aws.services.opensearch;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.function.Function;

/** What the list operations of the OpenSearch Service API and of the legacy one read, cut and write alike. */
final class OpenSearchPaging {

    private static final int MAX_PAGE = 100;

    private OpenSearchPaging() {
    }

    /**
     * The request of a list operation that takes its members in the query, as its shape reads it: {@code member} when
     * the query has it, and the page size as a number when it is one.
     */
    static ObjectNode request(ObjectMapper objectMapper, String member, String value, String maxResults,
                              String nextToken) {
        ObjectNode request = objectMapper.createObjectNode();
        if (value != null) {
            request.put(member, value);
        }
        if (maxResults != null) {
            if (maxResults.matches("-?[0-9]{1,9}")) {
                request.put("MaxResults", Integer.parseInt(maxResults));
            } else {
                request.put("MaxResults", maxResults);
            }
        }
        if (nextToken != null) {
            request.put("NextToken", nextToken);
        }
        return request;
    }

    /** The page size a checked request asks for, null when it names none. */
    static Integer maxResults(JsonNode request) {
        return request.hasNonNull("MaxResults") ? JsonNodes.asInt(request.get("MaxResults"), 0) : null;
    }

    /**
     * A page of {@code all} in the order of its cursors. A size of zero is the default one, as the models set a
     * maximum only. {@code listing} names what is listed and for whom, and a token of another listing is refused.
     */
    static <T> PaginatedResult<T> page(List<T> all, Function<T, String> cursorOf, Integer maxResults,
                                       String nextToken, String listing,
                                       Function<String, AwsException> invalidToken) {
        if (maxResults != null && maxResults < 0) {
            throw new AwsException("ValidationException", "MaxResults must not be negative.", 400);
        }
        return Pagination.paginate(all, cursorOf, maxResults == null || maxResults == 0 ? MAX_PAGE : maxResults,
                nextToken, "opensearch:" + listing, invalidToken);
    }

    /** The answer of a list operation: the page under {@code member} and its token, null on the last page. */
    static <T> ObjectNode node(ObjectMapper objectMapper, String member, PaginatedResult<T> page,
                               Function<T, ObjectNode> node) {
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode list = response.putArray(member);
        page.items().forEach(item -> list.add(node.apply(item)));
        return response.put("NextToken", page.nextToken());
    }
}
