package io.floci.aws.services.eventbridgev2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.pipes.FilterPatternCheck;
import io.floci.aws.services.pipes.PipesFilterMatcher;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;

/**
 * An EventBridge V2 subscriber's {@code FilterConfiguration}: at most one EventBridge pattern for each scope of the
 * event, {@code DATA}, {@code METADATA} or {@code SYSTEM_METADATA}, every one of which an event must match.
 */
final class SubscriberFilters {

    private static final String ARRAY_KEY = "array";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final Set<String> SCOPES = Set.of("DATA", "METADATA", "SYSTEM_METADATA");
    private static final int MAX_FILTERS = 50;
    private static final int MAX_PATTERN_BYTES = 4096;
    private static final int MAX_OR_COMBINATIONS = 1000;

    private SubscriberFilters() {
    }

    /**
     * Rejects a configuration AWS rejects: one with no filters or an empty pattern, two filters of one scope, a
     * pattern that is not JSON, a wildcard, a {@code METADATA} pattern of anything but exact values, a pattern
     * that is not an object, more than 1,000 {@code $or} combinations, or patterns over 4,096 bytes in all.
     */
    static void validate(JsonNode configuration) {
        if (!configuration.isObject()) {
            throw invalid("FilterConfiguration must be a structure.");
        }
        JsonNode language = configuration.get("Language");
        if (language != null && !language.isNull() && !"EVENT_BRIDGE_PATTERN".equals(JsonNodes.asText(language))) {
            throw invalid("FilterConfiguration.Language must be EVENT_BRIDGE_PATTERN.");
        }
        JsonNode filters = configuration.get("Filters");
        if (filters == null || !filters.isArray() || filters.isEmpty() || filters.size() > MAX_FILTERS) {
            throw invalid("FilterConfiguration.Filters must hold 1 to " + MAX_FILTERS + " filters.");
        }
        Set<String> scopes = new HashSet<>();
        int bytes = 0;
        for (JsonNode filter : filters) {
            String scope = JsonNodes.asText(filter.path("Scope"), null);
            if (scope == null || !SCOPES.contains(scope)) {
                throw invalid("Filter Scope must be DATA, METADATA or SYSTEM_METADATA.");
            }
            if (!scopes.add(scope)) {
                throw invalid("FilterConfiguration may hold at most one filter for the scope " + scope + ".");
            }
            JsonNode patternText = filter.get("Pattern");
            if (patternText == null || !patternText.isString() || patternText.stringValue(null).isBlank()) {
                throw invalid("Filter Pattern must be a non-empty event pattern.");
            }
            bytes += patternText.stringValue(null).getBytes(StandardCharsets.UTF_8).length;
            JsonNode pattern = parse(patternText.stringValue(null));
            if (!pattern.isObject()) {
                throw invalid("Filter pattern for the scope " + scope + " must be a JSON object.");
            }
            try {
                FilterPatternCheck.require(pattern);
            } catch (IllegalArgumentException e) {
                throw invalid(e.getMessage());
            }
            if ("METADATA".equals(scope) && !exactValuesOnly(pattern)) {
                throw invalid("A METADATA filter pattern must give each key a list of exact values.");
            }
            if (orCombinations(pattern) > MAX_OR_COMBINATIONS) {
                throw invalid("Filter pattern produces more than " + MAX_OR_COMBINATIONS + " combinations.");
            }
        }
        if (bytes > MAX_PATTERN_BYTES) {
            throw invalid("FilterConfiguration patterns may total at most " + MAX_PATTERN_BYTES + " bytes.");
        }
    }

    /** Whether the event matches every filter of the configuration; an absent configuration matches every event. */
    static boolean matches(JsonNode configuration, PublishedEvent event) {
        if (configuration == null || configuration.isNull() || !configuration.has("Filters")) {
            return true;
        }
        for (JsonNode filter : configuration.get("Filters")) {
            String scopeName = JsonNodes.asText(filter.path("Scope"));
            if ("DATA".equals(scopeName) && event.opaque()) {
                return false;
            }
            JsonNode scope = switch (scopeName) {
                case "DATA" -> event.data();
                case "METADATA" -> event.metadata();
                default -> event.systemMetadata();
            };
            JsonNode pattern = parse(JsonNodes.asText(filter.path("Pattern")));
            if (scope.isArray()) {
                pattern = MAPPER.createObjectNode().set(ARRAY_KEY, pattern);
                scope = MAPPER.createObjectNode().set(ARRAY_KEY, scope);
            }
            if (!PipesFilterMatcher.matches(pattern, scope)) {
                return false;
            }
        }
        return true;
    }

    private static JsonNode parse(String pattern) {
        try {
            return MAPPER.readTree(pattern);
        } catch (Exception e) {
            throw invalid("Filter pattern is not valid JSON.");
        }
    }

    private static boolean exactValuesOnly(JsonNode pattern) {
        Iterator<Map.Entry<String, JsonNode>> fields = pattern.properties().iterator();
        while (fields.hasNext()) {
            JsonNode values = fields.next().getValue();
            if (!values.isArray() || values.isEmpty()) {
                return false;
            }
            for (JsonNode value : values) {
                if (!value.isString()) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * The number of patterns the {@code $or} lists expand to. The branches of one {@code $or} are alternatives, so
     * their counts add up; the fields of a pattern must all match, so theirs multiply. Counting stops once it passes
     * the limit.
     */
    private static long orCombinations(JsonNode node) {
        if (!node.isObject()) {
            return 1;
        }
        long combinations = 1;
        for (Map.Entry<String, JsonNode> field : node.properties()) {
            long fieldCombinations = 0;
            if ("$or".equals(field.getKey())) {
                for (JsonNode branch : field.getValue()) {
                    fieldCombinations += orCombinations(branch);
                    if (fieldCombinations > MAX_OR_COMBINATIONS) {
                        return fieldCombinations;
                    }
                }
            } else {
                fieldCombinations = orCombinations(field.getValue());
            }
            combinations *= Math.max(1, fieldCombinations);
            if (combinations > MAX_OR_COMBINATIONS) {
                return combinations;
            }
        }
        return combinations;
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidInputException", message, 400);
    }
}
