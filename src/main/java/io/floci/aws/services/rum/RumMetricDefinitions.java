package io.floci.aws.services.rum;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.pipes.FilterPatternCheck;
import io.floci.aws.services.pipes.PipesFilterMatcher;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

/**
 * The rules of the API reference's {@code MetricDefinitionRequest} that its model does not hold, for the extended
 * metrics RUM sends to the {@code AWS/RUM} namespace and for custom ones.
 */
final class RumMetricDefinitions {

    static final String EXTENDED_NAMESPACE = "AWS/RUM";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String NAVIGATION = "com.amazon.rum.performance_navigation_event";
    private static final String HTTP = "com.amazon.rum.http_event";
    private static final String DURATION = "event_details.duration";
    private static final String VALUE = "event_details.value";

    /** What an extended metric's definition has to have: its ValueKey, null for none, and one of the patterns. */
    private record Extended(String valueKey, List<JsonNode> patterns) {
        private static Extended of(String valueKey, String eventType, String... details) {
            String type = "\"event_type\":[\"" + eventType + "\"]";
            return new Extended(valueKey, details.length == 0 ? List.of(MAPPER.readTree("{" + type + "}"))
                    : List.of(details).stream()
                            .map(detail -> MAPPER.readTree("{" + type + ",\"event_details\":" + detail + "}"))
                            .toList());
        }
    }

    private static final Map<String, Extended> EXTENDED = Map.ofEntries(
            Map.entry("PerformanceNavigationDuration", Extended.of(DURATION, NAVIGATION)),
            Map.entry("PerformanceResourceDuration",
                    Extended.of(DURATION, "com.amazon.rum.performance_resource_event")),
            // The reference's rule has ">" here, and its example of the metric "<", which the user guide describes.
            Map.entry("NavigationSatisfiedTransaction", Extended.of(null, NAVIGATION,
                    "{\"duration\":[{\"numeric\":[\"<\",2000]}]}", "{\"duration\":[{\"numeric\":[\">\",2000]}]}")),
            Map.entry("NavigationToleratedTransaction", Extended.of(null, NAVIGATION,
                    "{\"duration\":[{\"numeric\":[\">=\",2000,\"<\",8000]}]}")),
            Map.entry("NavigationFrustratedTransaction", Extended.of(null, NAVIGATION,
                    "{\"duration\":[{\"numeric\":[\">=\",8000]}]}")),
            Map.entry("WebVitalsCumulativeLayoutShift",
                    Extended.of(VALUE, "com.amazon.rum.cumulative_layout_shift_event")),
            Map.entry("WebVitalsFirstInputDelay", Extended.of(VALUE, "com.amazon.rum.first_input_delay_event")),
            Map.entry("WebVitalsLargestContentfulPaint",
                    Extended.of(VALUE, "com.amazon.rum.largest_contentful_paint_event")),
            Map.entry("JsErrorCount", Extended.of(null, "com.amazon.rum.js_error_event")),
            Map.entry("HttpErrorCount", Extended.of(null, HTTP)),
            Map.entry("SessionCount", Extended.of(null, "com.amazon.rum.session_start_event")),
            Map.entry("PageViewCount", Extended.of(null, "com.amazon.rum.page_view_event")),
            Map.entry("Http4xxCount", Extended.of(null, HTTP,
                    "{\"response\":{\"status\":[{\"numeric\":[\">=\",400,\"<\",500]}]}}")),
            Map.entry("Http5xxCount", Extended.of(null, HTTP,
                    "{\"response\":{\"status\":[{\"numeric\":[\">=\",500,\"<=\",599]}]}}")));

    private static final Map<String, String> EXTENDED_DIMENSIONS = Map.of(
            "metadata.pageId", "PageId",
            "metadata.browserName", "BrowserName",
            "metadata.deviceType", "DeviceType",
            "metadata.osName", "OSName",
            "metadata.countryCode", "CountryCode",
            "event_details.fileType", "FileType");

    /** The fields of an event a custom metric can read. The reference spells the ID {@code application_Id}. */
    private static final Set<String> EVENT_FIELDS = Set.of("account_id", "application_Id", "application_id",
            "application_version", "application_name", "batch_id", "event_details", "event_id", "event_interaction",
            "event_timestamp", "event_type", "event_version", "log_stream", "metadata", "sessionId", "user_details",
            "userId");

    private RumMetricDefinitions() {
    }

    static boolean isExtended(JsonNode definition) {
        String namespace = text(definition, "Namespace");
        return namespace == null || EXTENDED_NAMESPACE.equals(namespace);
    }

    /** What is wrong with {@code definition}, empty when it is valid. */
    static Optional<String> problem(JsonNode definition) {
        String given = text(definition, "EventPattern");
        JsonNode pattern = given == null || given.isBlank() ? null : pattern(given);
        if (given != null && !given.isBlank() && pattern == null) {
            return Optional.of("EventPattern must be a valid event pattern, given as a JSON object.");
        }
        Optional<String> problem = isExtended(definition) ? extendedProblem(definition, pattern)
                : customProblem(definition, pattern);
        if (problem.isPresent()) {
            return problem;
        }
        for (Map.Entry<String, JsonNode> dimension : definition.path("DimensionKeys").properties()) {
            if (pattern == null || at(pattern, dimension.getKey()).isMissingNode()) {
                return Optional.of("The dimension " + dimension.getKey() + " must also be in EventPattern.");
            }
        }
        return Optional.empty();
    }

    private static Optional<String> extendedProblem(JsonNode definition, JsonNode pattern) {
        String name = text(definition, "Name");
        Extended extended = EXTENDED.get(name);
        if (extended == null) {
            return Optional.of(name + " is not an extended metric. A custom metric needs a Namespace.");
        }
        String valueKey = text(definition, "ValueKey");
        if (extended.valueKey() == null ? valueKey != null : !extended.valueKey().equals(valueKey)) {
            return Optional.of("ValueKey must be " + (extended.valueKey() == null ? "omitted" : extended.valueKey())
                    + " for " + name + ".");
        }
        if (pattern == null || extended.patterns().stream().noneMatch(required -> includes(pattern, required))) {
            return Optional.of("EventPattern must include " + extended.patterns().getFirst() + " for " + name + ".");
        }
        for (Map.Entry<String, JsonNode> dimension : definition.path("DimensionKeys").properties()) {
            if (!JsonNodes.asText(dimension.getValue()).equals(EXTENDED_DIMENSIONS.get(dimension.getKey()))) {
                return Optional.of(dimension.getKey() + ": " + JsonNodes.asText(dimension.getValue())
                        + " is not a dimension of extended metrics.");
            }
        }
        return Optional.empty();
    }

    private static Optional<String> customProblem(JsonNode definition, JsonNode pattern) {
        if (text(definition, "Namespace").startsWith("AWS/")) {
            return Optional.of("Namespace can't start with AWS/.");
        }
        String valueKey = text(definition, "ValueKey");
        if (valueKey != null && !readsEvent(valueKey)) {
            return Optional.of("ValueKey must be a field of a RUM event.");
        }
        for (Map.Entry<String, JsonNode> dimension : definition.path("DimensionKeys").properties()) {
            if (!readsEvent(dimension.getKey())) {
                return Optional.of("The dimension " + dimension.getKey() + " must be a field of a RUM event.");
            }
        }
        if (pattern == null) {
            return Optional.empty();
        }
        for (String field : pattern.propertyNames()) {
            if (!EVENT_FIELDS.contains(field)) {
                return Optional.of("EventPattern has " + field + ", which is not a field of a RUM event.");
            }
        }
        if (!pattern.path("event_details").isEmpty() && pattern.path("event_type").isEmpty()) {
            return Optional.of("EventPattern must have an event_type when it has event_details.");
        }
        return hasListOfMany(pattern) ? Optional.of("A list in EventPattern must have only one value.")
                : Optional.empty();
    }

    /** Whether a field's list of alternatives has another number of them than one. */
    private static boolean hasListOfMany(JsonNode pattern) {
        return pattern.valueStream().anyMatch(value -> value.isArray() ? value.size() != 1
                : value.isObject() && hasListOfMany(value));
    }

    private static boolean readsEvent(String path) {
        return EVENT_FIELDS.contains(path.split("\\.", 2)[0]);
    }

    private static boolean includes(JsonNode pattern, JsonNode required) {
        return required.isObject()
                ? required.properties().stream().allMatch(field -> pattern.has(field.getKey())
                        && includes(pattern.get(field.getKey()), field.getValue()))
                : required.equals(pattern);
    }

    /** The event pattern {@code text} is, null when it is none. */
    private static JsonNode pattern(String text) {
        try {
            JsonNode pattern = MAPPER.readTree(text);
            if (!pattern.isObject()) {
                return null;
            }
            FilterPatternCheck.require(pattern);
            return pattern;
        } catch (JacksonException | IllegalArgumentException invalid) {
            return null;
        }
    }

    /** Which events {@code definition} counts: those its pattern, read once here, matches, or all without one. */
    static Predicate<JsonNode> matcher(JsonNode definition) {
        String given = text(definition, "EventPattern");
        if (given == null || given.isBlank()) {
            return event -> true;
        }
        JsonNode pattern = MAPPER.readTree(given);
        return event -> PipesFilterMatcher.matches(pattern, event);
    }

    /** The value at a dotted path of {@code event}. */
    static JsonNode at(JsonNode event, String path) {
        JsonNode value = event;
        for (String field : path.split("\\.")) {
            value = value.path(field);
        }
        return value;
    }

    static String text(JsonNode node, String member) {
        return JsonNodes.asText(node.path(member), null);
    }
}
