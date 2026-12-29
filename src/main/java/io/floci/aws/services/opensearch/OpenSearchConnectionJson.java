package io.floci.aws.services.opensearch;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.services.opensearch.OpenSearchConnectionService.Filter;
import io.floci.aws.services.opensearch.model.CrossClusterConnection;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.function.UnaryOperator;

/** What the connection operations of the OpenSearch Service API and of the legacy one read and write alike. */
final class OpenSearchConnectionJson {

    private OpenSearchConnectionJson() {
    }

    /** The request's filters, each under the name {@code nameOf} gives it, a filter without a name under none. */
    static List<Filter> filters(JsonNode request, UnaryOperator<String> nameOf) {
        List<Filter> filters = new ArrayList<>();
        request.path("Filters").forEach(filter -> filters.add(new Filter(
                nameOf.apply(JsonNodes.asText(filter.path("Name"), "")), JsonNodes.asTexts(filter.path("Values")))));
        return filters;
    }

    static Integer maxResults(JsonNode request) {
        return request.hasNonNull("MaxResults") ? JsonNodes.asInt(request.get("MaxResults"), 0) : null;
    }

    static String nextToken(JsonNode request) {
        return JsonNodes.asText(request.path("NextToken"), null);
    }

    static Response one(ObjectMapper objectMapper, String member, ObjectNode connection) {
        ObjectNode response = objectMapper.createObjectNode();
        response.set(member, connection);
        return Response.ok(response).build();
    }

    static Response page(ObjectMapper objectMapper, String member, PaginatedResult<CrossClusterConnection> page,
                         Function<CrossClusterConnection, ObjectNode> node) {
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode list = response.putArray(member);
        page.items().forEach(connection -> list.add(node.apply(connection)));
        response.put("NextToken", page.nextToken());
        return Response.ok(response).build();
    }
}
