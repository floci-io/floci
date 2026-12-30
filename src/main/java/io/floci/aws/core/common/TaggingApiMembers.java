package io.floci.aws.core.common;

import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * How a Resource Groups Tagging API write's {@code Tags}, {@code TagKeys} and {@code ResourceARNList} read, for its
 * handler and for the role path's checks of it ({@link RequestChecks}) alike, so the two never read a different set:
 * {@code Tags} as an object of string values, a list as an array of strings, and either member of another shape, or
 * absent, as missing.
 */
public final class TaggingApiMembers {

    private TaggingApiMembers() {
    }

    /** The tags an object member gives, by key; null when the member is absent or not an object. */
    public static Map<String, String> tagsOrNull(JsonNode member) {
        if (member == null || !member.isObject()) {
            return null;
        }
        Map<String, String> tags = new LinkedHashMap<>();
        member.properties().forEach(tag -> tags.put(tag.getKey(), JsonNodes.asText(tag.getValue())));
        return tags;
    }

    /** The strings an array member gives, in order; null when the member is absent or not an array. */
    public static List<String> stringsOrNull(JsonNode member) {
        if (member == null || !member.isArray()) {
            return null;
        }
        List<String> strings = new ArrayList<>();
        member.forEach(value -> strings.add(JsonNodes.asText(value)));
        return strings;
    }
}
