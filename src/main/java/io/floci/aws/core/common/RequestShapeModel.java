package io.floci.aws.core.common;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The input shapes of a service's operations, as a {@code tools/aws/regen_*_shapes.py} generator
 * vendors them from botocore: each operation's input shape, and for every shape reachable from one
 * its type, the shapes of its structure members and the ones it requires, or of its list elements or
 * map values. A service's
 * request check walks a body against it with {@link RequestShapeCheck} and its own messages.
 */
public record RequestShapeModel(Map<String, String> operations, Map<String, Shape> shapes) {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    /**
     * One shape: its type, the shape of each structure member and the members it requires, or the
     * list element or map value shape, and any string or list constraints the vendor retains.
     */
    public record Shape(String type, Map<String, String> members, String element, List<String> required,
            Integer minLength, Integer maxLength, String pattern, Integer minItems, Integer maxItems,
            boolean uniqueItems) {
    }

    /** The vendored resource {@code name}; {@code description} names it in a failure. */
    public static RequestShapeModel load(String name, String description) {
        return VendoredResources.read(name, description, in -> parse(MAPPER.readTree(in)));
    }

    public static RequestShapeModel parse(JsonNode root) {
        Map<String, String> operations = new HashMap<>();
        root.path("operations").properties().forEach(op -> operations.put(op.getKey(), JsonNodes.asText(op.getValue())));
        Map<String, Shape> shapes = new HashMap<>();
        for (Map.Entry<String, JsonNode> entry : root.path("shapes").properties()) {
            JsonNode node = entry.getValue();
            Map<String, String> members = new LinkedHashMap<>();
            node.path("members").properties().forEach(m -> members.put(m.getKey(), JsonNodes.asText(m.getValue())));
            String element = node.hasNonNull("member") ? JsonNodes.asText(node.get("member")) : JsonNodes.asText(node.path("value"), null);
            List<String> required = new ArrayList<>();
            node.path("required").forEach(name -> required.add(JsonNodes.asText(name)));
            shapes.put(entry.getKey(), new Shape(JsonNodes.asText(node.path("type")), Collections.unmodifiableMap(members),
                    element, List.copyOf(required),
                    node.hasNonNull("minLength") ? JsonNodes.asInt(node.get("minLength"), 0) : null,
                    node.hasNonNull("maxLength") ? JsonNodes.asInt(node.get("maxLength"), 0) : null,
                    node.hasNonNull("pattern") ? JsonNodes.asText(node.get("pattern")) : null,
                    node.hasNonNull("minItems") ? JsonNodes.asInt(node.get("minItems"), 0) : null,
                    node.hasNonNull("maxItems") ? JsonNodes.asInt(node.get("maxItems"), 0) : null,
                    JsonNodes.asBoolean(node.path("uniqueItems"), false)));
        }
        return new RequestShapeModel(Map.copyOf(operations), Map.copyOf(shapes));
    }
}
