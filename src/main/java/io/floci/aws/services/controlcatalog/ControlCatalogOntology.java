package io.floci.aws.services.controlcatalog;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.VendoredResources;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/**
 * The domains of the catalog, their objectives and the common controls of each, read once from the vendored
 * {@code aws/control-catalog.json}, which tools/aws/fetch_control_catalog.py copies from answers recorded with AWS.
 * They are the same in every account and Region, but for the partition of their ARNs.
 */
final class ControlCatalogOntology {

    private static final int PAGE_SIZE = 100;
    private static final String ARN = "Arn";
    private static final String DOMAIN = "Domain";
    private static final String OBJECTIVE = "Objective";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final JsonNode CATALOG = VendoredResources.read("aws/control-catalog.json",
            "Control Catalog ontology", MAPPER::readTree);

    private ControlCatalogOntology() {
    }

    static ObjectNode listDomains(JsonNode request, String partition) {
        ControlCatalogRequestShapes.check("ListDomains", request);
        return page("Domains", "domains", request, partition, "", item -> true);
    }

    static ObjectNode listObjectives(JsonNode request, String partition) {
        ControlCatalogRequestShapes.check("ListObjectives", request);
        String domain = filteredArn(request.path("ObjectiveFilter").path("Domains"));
        return page("Objectives", "objectives", request, partition, domain, item -> belongsTo(item, DOMAIN, domain));
    }

    static ObjectNode listCommonControls(JsonNode request, String partition) {
        ControlCatalogRequestShapes.check("ListCommonControls", request);
        String objective = filteredArn(request.path("CommonControlFilter").path("Objectives"));
        return page("CommonControls", "commonControls", request, partition, objective,
                item -> belongsTo(item, OBJECTIVE, objective));
    }

    private static ObjectNode page(String member, String field, JsonNode request, String partition, String filteredBy,
                                   Predicate<JsonNode> filter) {
        List<JsonNode> items = new ArrayList<>();
        for (JsonNode vendored : CATALOG.path(field)) {
            JsonNode item = inPartition(vendored, partition);
            if (filter.test(item)) {
                items.add(item);
            }
        }
        int limit = request.path("MaxResults").asInt(PAGE_SIZE);
        PaginatedResult<JsonNode> page = Pagination.paginate(items, item -> JsonNodes.asText(item.path(ARN)), limit,
                request.path("NextToken").stringValue(null), member + ":" + filteredBy,
                token -> validation("The NextToken parameter is not valid or expired."));
        ObjectNode response = MAPPER.createObjectNode();
        ArrayNode listed = response.putArray(member);
        page.items().forEach(listed::add);
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return response;
    }

    /** The one ARN a filter names, or empty when the request does not filter. AWS refuses a filter naming several. */
    private static String filteredArn(JsonNode filter) {
        if (filter.isEmpty()) {
            return "";
        }
        String arn = JsonNodes.asText(filter.path(0).path(ARN), "");
        if (filter.size() > 1 || arn.isEmpty()) {
            throw validation("The provided filter is not valid. "
                    + "Ensure that each part of the filter is valid, and try again.");
        }
        return arn;
    }

    private static boolean belongsTo(JsonNode item, String member, String arn) {
        return arn.isEmpty() || arn.equals(JsonNodes.asText(item.path(member).path(ARN)));
    }

    /** A copy of {@code vendored} whose ARNs, its own and those of what it belongs to, are in {@code partition}. */
    private static JsonNode inPartition(JsonNode vendored, String partition) {
        ObjectNode item = (ObjectNode) vendored.deepCopy();
        movePartition(item, partition);
        for (String member : List.of(DOMAIN, OBJECTIVE)) {
            if (item.get(member) instanceof ObjectNode owner) {
                movePartition(owner, partition);
            }
        }
        return item;
    }

    private static void movePartition(ObjectNode named, String partition) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(JsonNodes.asText(named.path(ARN)));
        named.put(ARN, AwsArnUtils.Arn.global(partition, arn.service(), "", arn.resource()).toString());
    }

    private static AwsException validation(String message) {
        return new AwsException("ValidationException", message, 400);
    }
}
