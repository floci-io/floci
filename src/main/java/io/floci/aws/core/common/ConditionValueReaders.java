package io.floci.aws.core.common;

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
            for (JsonNode row : key.getValue()) {
                selectedNodes(row, body).forEach(node -> read(row, node, found));
            }
            if (!found.isEmpty()) {
                conditions.put(key.getKey(), List.copyOf(found));
            }
        });
        return conditions;
    }

    /** An omitted selector must have a discovery example before IAM can use its group membership. */
    static boolean hasUnverifiedGroup(JsonNode rules, JsonNode body) {
        if (body == null) {
            return false;
        }
        return rules.valueStream().flatMap(JsonNode::valueStream)
                .filter(row -> row.has("sampledGroups"))
                .anyMatch(row -> {
                    Set<String> sampled = new LinkedHashSet<>();
                    row.path("sampledGroups").valueStream().map(JsonNodes::asText).forEach(sampled::add);
                    String groupMember = JsonNodes.asText(row.path("group"));
                    String selectMember = JsonNodes.asText(row.path("select"));
                    return selectedNodes(row, body).anyMatch(node -> {
                        String group = JsonNodes.asText(node.path(groupMember), "");
                        return !group.isBlank() && !node.hasNonNull(selectMember) && !sampled.contains(group);
                    });
                });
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

    private static void read(JsonNode row, JsonNode node, Set<String> found) {
        if (row.path("keys").asBoolean(false)) {
            found.addAll(node.propertyNames());
            return;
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
        } else {
            JsonNode defaults = RequestResources.conditionValueGroup(JsonNodes.asText(row.path("groups")), group);
            (values.isArray() ? values : defaults).valueStream().filter(JsonNode::isString)
                    .map(JsonNodes::asText).forEach(found::add);
        }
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
