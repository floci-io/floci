package io.floci.aws.core.common;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Converts PascalCase member names, a resolved CloudFormation property's or an SDK request's, to an API's lower
 * camel request names.
 */
public final class ApiShapeConverter {

    public static final Rules OMIT_NULL_PROPERTIES = new Rules(Map.of(), Set.of(), Set.of(), true);

    private ApiShapeConverter() {
    }

    public static JsonNode convert(JsonNode node, Rules rules) {
        if (node.isObject()) {
            ObjectNode result = JsonNodeFactory.instance.objectNode();
            node.properties().iterator().forEachRemaining(field -> {
                String name = field.getKey();
                JsonNode value = field.getValue();
                if (rules.omitNullProperties() && value.isNull()) {
                    return;
                }
                String apiName = rules.names().getOrDefault(name, lowerFirst(name));
                if (rules.integerTextFields().contains(name) && value.isString()) {
                    result.put(apiName, JsonNodes.asInt(value, 0));
                } else if (rules.opaqueFields().contains(name)) {
                    result.set(apiName, value.deepCopy());
                } else {
                    result.set(apiName, convert(value, rules));
                }
            });
            return result;
        }
        if (node.isArray()) {
            ArrayNode result = JsonNodeFactory.instance.arrayNode();
            node.forEach(item -> result.add(convert(item, rules)));
            return result;
        }
        return node;
    }

    /** Capacity provider state uses Java maps and omits empty scalar values as well as nulls. */
    public static Object convertToJava(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        if (node.isObject()) {
            Map<String, Object> result = new LinkedHashMap<>();
            node.properties().iterator().forEachRemaining(field -> {
                Object value = convertToJava(field.getValue());
                if (value != null) {
                    result.put(lowerFirst(field.getKey()), value);
                }
            });
            return result;
        }
        if (node.isArray()) {
            List<Object> result = new ArrayList<>();
            for (JsonNode item : node) {
                Object value = convertToJava(item);
                if (value != null) {
                    result.add(value);
                }
            }
            return result;
        }
        if (node.isBoolean()) {
            return node.booleanValue();
        }
        if (node.isIntegralNumber()) {
            return JsonNodes.asInt(node, 0);
        }
        if (node.isNumber()) {
            return JsonNodes.asDouble(node, 0.0);
        }
        String text = JsonNodes.asText(node);
        return text.isEmpty() ? null : text;
    }

    public static String lowerFirst(String name) {
        return name == null || name.isEmpty() ? name : Character.toLowerCase(name.charAt(0)) + name.substring(1);
    }

    public record Rules(Map<String, String> names, Set<String> opaqueFields, Set<String> integerTextFields,
                 boolean omitNullProperties) {
    }
}
