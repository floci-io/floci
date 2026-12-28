package io.floci.aws.services.pipes;

import tools.jackson.databind.JsonNode;

import java.util.Map;
import java.util.Set;

/**
 * Checks an event pattern when it is given, so that one {@link PipesFilterMatcher} cannot evaluate is refused then,
 * rather than match no event, or fail on the first that has the field.
 */
public final class FilterPatternCheck {

    public static final String WILDCARD_MESSAGE =
            "Filter pattern must not contain wildcard matchers (wildcard, anything-but wildcard)";

    private static final Set<String> NUMERIC_OPERATORS = Set.of("=", ">", ">=", "<", "<=");

    private FilterPatternCheck() {
    }

    /**
     * Refuses a wildcard and a matcher {@link PipesFilterMatcher} cannot evaluate, in every field of {@code pattern},
     * whether or not an event has it. A matcher is an object in a field's list of values; an object anywhere else is
     * a nested pattern, so a field named after an operator is matched as a field.
     *
     * @throws IllegalArgumentException if the pattern has one, saying which
     */
    public static void require(JsonNode pattern) {
        for (Map.Entry<String, JsonNode> field : pattern.properties()) {
            JsonNode value = field.getValue();
            boolean or = "$or".equals(field.getKey());
            if (or && (!value.isArray() || value.size() < 2)) {
                throw new IllegalArgumentException("Filter pattern $or must be a list of at least two patterns.");
            }
            if (value.isObject()) {
                require(value);
            } else if (value.isArray()) {
                if (value.isEmpty()) {
                    throw new IllegalArgumentException("Filter pattern field " + field.getKey()
                            + " must contain at least one value.");
                }
                for (JsonNode element : value) {
                    if (or && element.isObject()) {
                        require(element);
                    } else if (or) {
                        throw new IllegalArgumentException("Filter pattern $or must be a list of patterns.");
                    } else if (element.isObject()) {
                        checkMatcher(element);
                    } else if (element.isArray()) {
                        throw new IllegalArgumentException("Filter pattern field " + field.getKey()
                                + " must list values and matchers, not lists.");
                    }
                }
            } else {
                throw new IllegalArgumentException("Filter pattern field " + field.getKey()
                        + " must be a list of values or a nested pattern.");
            }
        }
    }

    private static void checkMatcher(JsonNode matcher) {
        JsonNode anythingBut = matcher.get("anything-but");
        if (matcher.has("wildcard") || anythingBut != null && anythingBut.has("wildcard")) {
            throw new IllegalArgumentException(WILDCARD_MESSAGE);
        }
        String operator = matcher.size() == 1 ? matcher.propertyNames().iterator().next() : "";
        JsonNode operand = matcher.path(operator);
        boolean supported = switch (operator) {
            case "exists" -> operand.isBoolean();
            case "prefix", "suffix" -> operand.isString() || ignoringCase(operand);
            case "equals-ignore-case" -> operand.isString();
            case "numeric" -> numericConditions(operand);
            case "anything-but" -> operand.isValueNode()
                    || operand.isArray() && !operand.isEmpty() && allValues(operand)
                    || operand.size() == 1 && (operand.path("prefix").isString()
                            || operand.path("suffix").isString() || operand.path("equals-ignore-case").isString()
                            || operand.path("equals-ignore-case").isArray()
                                && !operand.path("equals-ignore-case").isEmpty()
                                && allValues(operand.get("equals-ignore-case")));
            default -> false;
        };
        if (!supported) {
            throw new IllegalArgumentException("Floci does not evaluate the filter matcher " + matcher
                    + "; it supports exact values, prefix, suffix, equals-ignore-case, anything-but, numeric, "
                    + "exists and $or.");
        }
    }

    /** Whether the operand is one or more pairs of a comparison operator and a number. */
    private static boolean numericConditions(JsonNode operand) {
        if (!operand.isArray() || operand.isEmpty() || operand.size() % 2 != 0) {
            return false;
        }
        for (int i = 0; i < operand.size(); i += 2) {
            JsonNode operator = operand.get(i);
            if (!operator.isString() || !NUMERIC_OPERATORS.contains(operator.stringValue(null))
                    || !operand.get(i + 1).isNumber()) {
                return false;
            }
        }
        return true;
    }

    private static boolean ignoringCase(JsonNode operand) {
        return operand.isObject() && operand.size() == 1 && operand.path("equals-ignore-case").isString();
    }

    private static boolean allValues(JsonNode array) {
        for (JsonNode element : array) {
            if (!element.isValueNode()) {
                return false;
            }
        }
        return true;
    }
}
