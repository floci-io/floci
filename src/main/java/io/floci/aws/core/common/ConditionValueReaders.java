package io.floci.aws.core.common;

import io.floci.aws.services.iam.IamPolicyEvaluator;
import tools.jackson.databind.JsonNode;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/** Reads condition values for selectors and map keys described by the generated request resource table. */
final class ConditionValueReaders {

    private ConditionValueReaders() {
    }

    static Map<String, List<String>> values(JsonNode rules, JsonNode body) {
        if (body == null) {
            return Map.of();
        }
        Map<String, List<String>> conditions = new LinkedHashMap<>();
        rules.properties().forEach(key -> {
            Set<String> found = new LinkedHashSet<>();
            boolean incomplete = false;
            for (JsonNode row : key.getValue()) {
                for (JsonNode node : selectedNodes(row, body).toList()) {
                    incomplete |= read(row, node, found);
                }
            }
            if (incomplete) {
                conditions.put(key.getKey(), IamPolicyEvaluator.incompleteConditionValues(List.copyOf(found)));
            } else if (!found.isEmpty()) {
                conditions.put(key.getKey(), List.copyOf(found));
            }
        });
        return conditions;
    }

    private static Stream<JsonNode> selectedNodes(JsonNode row, JsonNode body) {
        Stream<JsonNode> selected = Stream.of(body);
        for (JsonNode path : row.path("at")) {
            String member = JsonNodes.asText(path);
            selected = "*".equals(member)
                    ? selected.filter(JsonNode::isArray).flatMap(JsonNode::valueStream)
                    : selected.map(node -> node.path(member));
        }
        return selected;
    }

    private static boolean read(JsonNode row, JsonNode node, Set<String> found) {
        if (row.path("keys").asBoolean(false)) {
            found.addAll(node.propertyNames());
            return false;
        }
        String group = JsonNodes.asText(node.path(JsonNodes.asText(row.path("group"))), "");
        JsonNode values = node.path(JsonNodes.asText(row.path("select")));
        if (row.has("aliases")) {
            JsonNode aliases = row.path("aliases").path(group);
            if (values.isArray()) {
                values.valueStream().filter(JsonNode::isString)
                        .map(value -> aliases.path(JsonNodes.asText(value)))
                        .filter(JsonNode::isString).map(JsonNodes::asText).forEach(found::add);
            } else {
                aliases.valueStream().map(JsonNodes::asText).forEach(found::add);
            }
            return false;
        }
        JsonNode defaults = RequestResources.conditionValueGroup(JsonNodes.asText(row.path("groups")), group);
        (values.isArray() ? values : defaults).valueStream().filter(JsonNode::isString)
                .map(JsonNodes::asText).forEach(found::add);
        JsonNode sampledGroups = row.path("sampledGroups");
        return !group.isBlank() && (values.isMissingNode() || values.isNull()) && sampledGroups.isArray()
                && sampledGroups.valueStream().map(JsonNodes::asText).noneMatch(group::equals);
    }

    /** A selected action that lists its own choices can expose those values alone during discovery. */
    static boolean includes(JsonNode rows, List<String> values) {
        Set<String> choices = new LinkedHashSet<>();
        boolean restricted = false;
        for (JsonNode row : rows) {
            if (row.has("aliases")) {
                restricted = true;
                row.path("aliases").valueStream().flatMap(JsonNode::valueStream)
                        .map(JsonNodes::asText).forEach(choices::add);
            }
        }
        return !restricted || choices.containsAll(values);
    }
}
