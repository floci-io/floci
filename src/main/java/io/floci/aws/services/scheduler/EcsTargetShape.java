package io.floci.aws.services.scheduler;

import io.floci.aws.core.common.ApiShapeConverter;
import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Gives a target's {@code EcsParameters} the member names of the Scheduler API, which are camelCase inside these
 * members only. CloudFormation templates and Step Functions SDK tasks write them all in PascalCase.
 */
public final class EcsTargetShape {

    private static final List<String> CAMEL_CASE_INSIDE =
            List.of("CapacityProviderStrategy", "PlacementConstraints", "PlacementStrategy", "NetworkConfiguration");
    private static final Set<String> PASCAL_CASE_INSIDE = Set.of("AwsvpcConfiguration", "awsvpcConfiguration");
    private static final Set<String> INTEGERS = Set.of("base", "weight");

    private EcsTargetShape() {
    }

    /** A copy of {@code target} with the API's names; text in {@code integerTextFields} becomes a number. */
    public static JsonNode toApi(JsonNode target, Set<String> integerTextFields) {
        JsonNode converted = target.deepCopy();
        if (converted.path("EcsParameters") instanceof ObjectNode ecs) {
            ApiShapeConverter.Rules rules =
                    new ApiShapeConverter.Rules(Map.of(), PASCAL_CASE_INSIDE, integerTextFields, true);
            for (String member : CAMEL_CASE_INSIDE) {
                if (ecs.has(member)) {
                    ecs.set(member, ApiShapeConverter.convert(ecs.get(member), rules));
                }
            }
        }
        return converted;
    }

    /**
     * One of the lists with the API's names and integers, for a schedule an earlier version stored as its template
     * or task wrote it.
     */
    public static List<Map<String, Object>> toApi(List<Map<String, Object>> stored) {
        if (stored == null) {
            return null;
        }
        List<Map<String, Object>> converted = new ArrayList<>();
        for (Map<String, Object> members : stored) {
            if (members == null) {
                converted.add(null);
                continue;
            }
            Map<String, Object> named = new LinkedHashMap<>();
            members.forEach((name, value) -> {
                String apiName = ApiShapeConverter.lowerFirst(name);
                named.put(apiName, INTEGERS.contains(apiName) && value instanceof String text
                        ? JsonNodes.asInt(StringNode.valueOf(text), 0) : value);
            });
            converted.add(named);
        }
        return converted;
    }
}
