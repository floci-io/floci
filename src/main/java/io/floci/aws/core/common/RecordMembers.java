package io.floci.aws.core.common;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads what the record a service holds for a resource keeps in the members the request-resources table names, as
 * botocore names those members of the resource's shape: the record read as its fields ({@link #tree}), and a member,
 * letter case aside, step by step for a field of a structure the record holds ({@code Placement.Tenancy}).
 */
public final class RecordMembers {

    /** Reads a record as its fields, java.time ones included. */
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapperBuilder()
            // Jackson 2 found the parameter-names module on the classpath.
            .enable(MapperFeature.DETECT_PARAMETER_NAMES)
            .build();

    private RecordMembers() {}

    /** The record as its fields. */
    public static JsonNode tree(Object record) {
        return MAPPER.valueToTree(record);
    }

    /**
     * The scalar {@code record} holds in the botocore member {@code member} ({@link #member}), as text; null when it
     * holds no such field, or holds a structure, a list or null there.
     */
    public static String scalar(JsonNode record, String member) {
        JsonNode value = member(record, member);
        return value != null && value.isValueNode() && !value.isNull() ? JsonNodes.asText(value) : null;
    }

    /**
     * What {@code record} holds in the botocore member {@code member}, its field of that name, case aside, step by
     * step for a field of a structure it holds ({@code Placement.Tenancy}); null when it holds no such field.
     */
    public static JsonNode member(JsonNode record, String member) {
        JsonNode node = record;
        for (String step : member.split("\\.")) {
            JsonNode next = null;
            for (Map.Entry<String, JsonNode> field : node.properties()) {
                if (field.getKey().equalsIgnoreCase(step)) {
                    next = field.getValue();
                    break;
                }
            }
            if (next == null) {
                return null;
            }
            node = next;
        }
        return node;
    }

    /**
     * Each value {@code record} holds in each of {@code members}, by member: a scalar's text, or the text of each
     * scalar of a list, in its order; a member holding none left out.
     */
    public static Map<String, List<String>> values(Object record, Collection<String> members) {
        JsonNode tree = tree(record);
        Map<String, List<String>> found = new LinkedHashMap<>();
        for (String member : members) {
            JsonNode node = member(tree, member);
            List<String> values = new ArrayList<>();
            if (node != null && node.isArray()) {
                node.forEach(value -> addText(values, value));
            } else if (node != null) {
                addText(values, node);
            }
            if (!values.isEmpty()) {
                found.put(member, values);
            }
        }
        return found;
    }

    private static void addText(List<String> values, JsonNode node) {
        if (node.isValueNode() && !node.isNull()) {
            String text = JsonNodes.asText(node);
            if (!text.isBlank()) {
                values.add(text);
            }
        }
    }
}
