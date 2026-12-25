package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.VendoredResources;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Action coverage and resource types from AWS Service Reference, request member paths from pinned botocore, and the
 * member of a request AWS's emulator of DynamoDB gives a key from, with how it addresses the partitions of a call.
 */
final class DynamoDbConditionKeyMembers {

    // The functions of AWS's emulator of DynamoDB giving a partition key's value its text, which partitionText reads.
    private static final Set<String> TEXTS = Set.of("clone", "canonical_number_text",
            "aws_smithy_types::base64::encode");

    private static final JsonNode TABLE = VendoredResources.read("aws/dynamodb-condition-keys.json",
            "DynamoDB IAM condition keys", input -> {
                JsonNode document = JacksonConfig.jsonMapper().readTree(input);
                if (!document.path("actions").isObject() || document.path("actions").isEmpty()
                        || !document.path("resourceTypes").isObject() || document.path("resourceTypes").isEmpty()
                        || !document.path("members").isObject() || document.path("members").isEmpty()
                        || !document.path("requestValues").isObject() || document.path("requestValues").isEmpty()
                        || !document.path("select").path("key").isString()
                        || !document.path("select").path("operations").isObject()
                        || document.path("select").path("operations").isEmpty()
                        || !document.path("leadingKeys").path("key").isString()
                        || !document.path("leadingKeys").path("actions").isObject()
                        || document.path("leadingKeys").path("actions").isEmpty()
                        || !readTexts(document.path("leadingKeys").path("texts"))
                        || JsonNodes.asInt(document.path("attributesToGetMinimum"), 0) < 1) {
                    throw new IllegalStateException("Malformed DynamoDB IAM condition key table");
                }
                return document;
            });

    private DynamoDbConditionKeyMembers() {}

    private static boolean readTexts(JsonNode texts) {
        if (!texts.isObject() || texts.isEmpty()) {
            return false;
        }
        for (Map.Entry<String, JsonNode> type : texts.properties()) {
            if (!TEXTS.contains(JsonNodes.asText(type.getValue()))) {
                return false;
            }
        }
        return true;
    }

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

    /** The key the selection a read asks for is given as. */
    static String selectKey() {
        return JsonNodes.asText(TABLE.path("select").path("key"));
    }

    /**
     * The selection a request of the operation asks for, by the table's rules in order: the value of the first rule
     * whose members the request gives, a member's own value for a rule naming none, or that of the last rule, which
     * names no members; null for an operation the table chooses no selection of.
     */
    static String select(String operation, JsonNode body) {
        for (JsonNode rule : TABLE.path("select").path("operations").path(operation)) {
            if (!rule.has("members")) {
                return JsonNodes.asText(rule.path("value"));
            }
            for (JsonNode path : rule.path("members")) {
                List<JsonNode> given = new ArrayList<>();
                collect(body, JsonNodes.asText(path).split("\\."), 0, given);
                for (JsonNode value : given) {
                    if (value.isString() && !JsonNodes.asText(value).isBlank()
                            || (value.isArray() || value.isObject()) && !value.isEmpty()) {
                        return rule.has("value") ? JsonNodes.asText(rule.path("value")) : JsonNodes.asText(value);
                    }
                }
            }
        }
        return null;
    }

    /** The key the partitions a call addresses are given as. */
    static String leadingKeysKey() {
        return JsonNodes.asText(TABLE.path("leadingKeys").path("key"));
    }

    /**
     * How a request for the action, or the part of one authorized for it, addresses the partitions: the paths of the
     * maps whose partition attribute it names ({@code maps}), the members of a key condition ({@code keyCondition}),
     * or the members of a statement with what each kind of statement addresses ({@code statement}); missing for an
     * action addressing none of its own.
     */
    static JsonNode addressing(String action) {
        return TABLE.path("leadingKeys").path("actions").path(action == null ? "" : action);
    }

    /** The maps the paths of an addressing rule reach in {@code body}, in the order the request gives them. */
    static List<JsonNode> addressedMaps(JsonNode rule, JsonNode body) {
        List<String[]> paths = new ArrayList<>();
        rule.path("maps").forEach(path -> paths.add(JsonNodes.asText(path).split("\\.")));
        List<JsonNode> maps = new ArrayList<>();
        collectAll(body, paths, 0, maps);
        return maps;
    }

    /** What {@code paths}, read together from {@code position} on, reach in {@code node}, each element once. */
    private static void collectAll(JsonNode node, List<String[]> paths, int position, List<JsonNode> values) {
        if (node == null || node.isNull()) {
            return;
        }
        Map<String, List<String[]>> byStep = new LinkedHashMap<>();
        for (String[] steps : paths) {
            if (position == steps.length) {
                values.add(node);
            } else {
                byStep.computeIfAbsent(steps[position], ignored -> new ArrayList<>()).add(steps);
            }
        }
        List<String[]> elements = byStep.remove("*");
        if (elements != null) {
            node.forEach(child -> collectAll(child, elements, position + 1, values));
        }
        byStep.forEach((step, rest) -> collectAll(node.get(step), rest, position + 1, values));
    }

    /**
     * The text a partition key's value is given as, by the function the table names for its type: the value itself
     * ({@code clone}), a number in the canonical form the store holds it in (plain decimal, no exponent, no sign on
     * zero), or the standard base64 of a binary's bytes; null for a value of another type, or one no value of its type,
     * as a number outside the precision and range the store can hold.
     */
    static String partitionText(JsonNode value) {
        if (value == null || !value.isObject()) {
            return null;
        }
        for (Map.Entry<String, JsonNode> type : TABLE.path("leadingKeys").path("texts").properties()) {
            JsonNode given = value.get(type.getKey());
            if (given != null && given.isString()) {
                return text(JsonNodes.asText(type.getValue()), JsonNodes.asText(given));
            }
        }
        return null;
    }

    private static String text(String function, String given) {
        try {
            return switch (function) {
                case "clone" -> given;
                case "canonical_number_text" -> DynamoDbNumberUtils.validateAndNormalize(given);
                default -> Base64.getEncoder().encodeToString(Base64.getDecoder().decode(given));
            };
        } catch (IllegalArgumentException | AwsException expected) {
            // No value of its type: DynamoDB refuses the request, and no partition is given for it.
            return null;
        }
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
