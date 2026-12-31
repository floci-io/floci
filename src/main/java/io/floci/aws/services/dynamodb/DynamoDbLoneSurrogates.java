package io.floci.aws.services.dynamodb;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;

/**
 * DynamoDB stores a lone UTF-16 surrogate as {@code ?}. Replacing it when a request is read leaves keys, indexes
 * and comparisons all seeing the string their UTF-8 bytes spell. Only values are read: Jackson refuses a lone
 * surrogate in a member name.
 */
public final class DynamoDbLoneSurrogates {

    private DynamoDbLoneSurrogates() {
    }

    /** The request with every lone surrogate replaced, or the same instance when it holds none. */
    public static JsonNode replace(JsonNode node) {
        if (node == null) {
            return null;
        }
        if (node.isString()) {
            String text = node.asString();
            String replaced = replace(text);
            return replaced.equals(text) ? node : JsonNodeFactory.instance.stringNode(replaced);
        }
        if (node.isObject()) {
            return replaceMembers(node);
        }
        return node.isArray() ? replaceElements(node) : node;
    }

    private static JsonNode replaceMembers(JsonNode node) {
        ObjectNode copy = null;
        for (Map.Entry<String, JsonNode> member : node.properties()) {
            JsonNode value = replace(member.getValue());
            if (copy == null && value != member.getValue()) {
                copy = membersBefore(node, member.getKey());
            }
            if (copy != null) {
                copy.set(member.getKey(), value);
            }
        }
        return copy == null ? node : copy;
    }

    private static ObjectNode membersBefore(JsonNode node, String end) {
        ObjectNode copy = JsonNodeFactory.instance.objectNode();
        for (Map.Entry<String, JsonNode> member : node.properties()) {
            if (member.getKey().equals(end)) {
                break;
            }
            copy.set(member.getKey(), member.getValue());
        }
        return copy;
    }

    private static JsonNode replaceElements(JsonNode node) {
        ArrayNode copy = null;
        for (int i = 0; i < node.size(); i++) {
            JsonNode value = replace(node.get(i));
            if (copy == null && value != node.get(i)) {
                copy = JsonNodeFactory.instance.arrayNode();
                for (int before = 0; before < i; before++) {
                    copy.add(node.get(before));
                }
            }
            if (copy != null) {
                copy.add(value);
            }
        }
        return copy == null ? node : copy;
    }

    private static String replace(String text) {
        StringBuilder replaced = null;
        for (int i = 0; i < text.length(); i++) {
            char current = text.charAt(i);
            if (Character.isHighSurrogate(current) && i + 1 < text.length()
                    && Character.isLowSurrogate(text.charAt(i + 1))) {
                i++;
            } else if (Character.isSurrogate(current)) {
                if (replaced == null) {
                    replaced = new StringBuilder(text);
                }
                replaced.setCharAt(i, '?');
            }
        }
        return replaced == null ? text : replaced.toString();
    }
}
