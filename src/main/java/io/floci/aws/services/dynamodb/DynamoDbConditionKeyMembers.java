package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.VendoredResources;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Action coverage and resource types from AWS Service Reference, request member paths from pinned botocore, and the
 * member of a request AWS's emulator of DynamoDB gives a key from.
 */
final class DynamoDbConditionKeyMembers {

    private static final JsonNode TABLE = VendoredResources.read("aws/dynamodb-condition-keys.json",
            "DynamoDB IAM condition keys", input -> {
                JsonNode document = JacksonConfig.jsonMapper().readTree(input);
                if (!document.path("actions").isObject() || document.path("actions").isEmpty()
                        || !document.path("resourceTypes").isObject() || document.path("resourceTypes").isEmpty()
                        || !document.path("members").isObject() || document.path("members").isEmpty()
                        || !document.path("requestValues").isObject() || document.path("requestValues").isEmpty()
                        || JsonNodes.asInt(document.path("attributesToGetMinimum"), 0) < 1) {
                    throw new IllegalStateException("Malformed DynamoDB IAM condition key table");
                }
                return document;
            });

    private DynamoDbConditionKeyMembers() {}

    static int attributesToGetMinimum() {
        return JsonNodes.intValue(TABLE.path("attributesToGetMinimum"));
    }

    static boolean supports(String action, String key) {
        for (JsonNode condition : TABLE.path("actions").path(action == null ? "" : action)) {
            if (key.equals(JsonNodes.asText(condition))) {
                return true;
            }
        }
        return false;
    }

    static Set<String> actionsOn(String resourceType) {
        Set<String> actions = new HashSet<>();
        for (Map.Entry<String, JsonNode> action : TABLE.path("resourceTypes").properties()) {
            for (JsonNode type : action.getValue()) {
                if (resourceType.equals(JsonNodes.asText(type))) {
                    actions.add(action.getKey().substring(action.getKey().indexOf(':') + 1));
                }
            }
        }
        return actions;
    }

    /**
     * Each key the table reads from one member of the operation's request, by name: the member's value, or the default
     * the key takes where the request gives none; a key with neither is left out.
     */
    static Map<String, String> requestValues(String operation, JsonNode body) {
        Map<String, String> values = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> key : TABLE.path("requestValues").path(operation).properties()) {
            JsonNode given = body == null ? null : body.get(JsonNodes.asText(key.getValue().path("member")));
            if (given != null && given.isString()) {
                values.put(key.getKey(), JsonNodes.asText(given));
            } else if (key.getValue().hasNonNull("default")) {
                values.put(key.getKey(), JsonNodes.asText(key.getValue().path("default")));
            }
        }
        return values;
    }

    static List<JsonNode> values(String operation, String key, String member, JsonNode body) {
        List<JsonNode> values = new ArrayList<>();
        for (JsonNode path : TABLE.path("members").path(operation).path(key)) {
            String[] steps = JsonNodes.asText(path).split("\\.");
            if (member.equals(steps[steps.length - 1])) {
                collect(body, steps, 0, values);
            }
        }
        return values;
    }

    static JsonNode itemBody(String operation, String prefix, JsonNode body) {
        if (body == null || !body.isObject()) {
            return body;
        }
        Set<String> members = new LinkedHashSet<>();
        for (JsonNode paths : TABLE.path("members").path(operation)) {
            for (JsonNode path : paths) {
                String value = JsonNodes.asText(path);
                if (value.startsWith(prefix)) {
                    members.add(value.substring(prefix.length()).split("\\.", 2)[0]);
                }
            }
        }
        ObjectNode item = (ObjectNode) body.deepCopy();
        return item.retain(members);
    }

    private static void collect(JsonNode node, String[] steps, int position, List<JsonNode> values) {
        if (node == null || node.isNull()) {
            return;
        }
        if (position == steps.length) {
            values.add(node);
        } else if ("*".equals(steps[position])) {
            node.forEach(child -> collect(child, steps, position + 1, values));
        } else {
            collect(node.get(steps[position]), steps, position + 1, values);
        }
    }
}
