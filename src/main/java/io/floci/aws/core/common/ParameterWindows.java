package io.floci.aws.core.common;

import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The {@code parameterWindows} of a vendored request-shapes file: by operation and member, the values a service takes
 * where its documentation gives fewer than the member's range, and the one it reads when a request gives none. A
 * generator writes them from the sentences that say so, as {@code tools/aws/regen_kms_shapes.py} and
 * {@code tools/aws/regen_codeartifact_shapes.py} do.
 */
public final class ParameterWindows {

    /**
     * The values a service takes in a member, the numbers in {@code alone} and those from {@code min} to {@code max},
     * and the one it reads when a request gives none.
     */
    public record Window(List<Long> alone, long min, long max, long defaultValue) {

        /** A window that takes no number alone. */
        public Window(long min, long max, long defaultValue) {
            this(List.of(), min, max, defaultValue);
        }

        /** Whether the service takes {@code value} in the member. */
        public boolean takes(long value) {
            return alone.contains(value) || (value >= min && value <= max);
        }
    }

    private ParameterWindows() {
    }

    /**
     * The windows of {@code root}'s {@code parameterWindows}, by operation and member, each with its {@code min},
     * {@code max} and {@code default} and, where it takes numbers alone, its {@code alone}. Refused when one is
     * malformed, naming {@code resource}.
     */
    public static Map<String, Map<String, Window>> read(JsonNode root, String resource) {
        Map<String, Map<String, Window>> windows = new HashMap<>();
        root.path("parameterWindows").properties().forEach(operation -> {
            Map<String, Window> members = new HashMap<>();
            operation.getValue().properties().forEach(member -> {
                JsonNode window = member.getValue();
                JsonNode alone = window.path("alone");
                if (!window.path("min").isIntegralNumber() || !window.path("max").isIntegralNumber()
                        || !window.path("default").isIntegralNumber() || !(alone.isMissingNode() || alone.isArray())) {
                    throw new IllegalStateException(resource + " has a malformed window for " + operation.getKey()
                            + "." + member.getKey());
                }
                List<Long> numbers = new ArrayList<>();
                alone.forEach(value -> numbers.add(JsonNodes.longValue(value)));
                members.put(member.getKey(), new Window(List.copyOf(numbers), JsonNodes.longValue(window.path("min")),
                        JsonNodes.longValue(window.path("max")), JsonNodes.longValue(window.path("default"))));
            });
            windows.put(operation.getKey(), Map.copyOf(members));
        });
        return Map.copyOf(windows);
    }
}
