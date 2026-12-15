package io.floci.aws.core.common;

import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * What {@link QueryConstraintCheck} and {@link RequestConstraintCheck} both read off a vendored
 * shape: the patterns the shapes declare, how a string breaks its shape, the values an enum admits
 * and how a message names a member. The two walk a request differently because the protocols carry
 * one differently, but a string is held to its shape and worded the same way on either, so that
 * reading lives here once.
 */
final class VendoredShapes {

    private VendoredShapes() {
    }

    /** Each shape's pattern, compiled as the model means it, keyed by the shape's name. */
    static Map<String, Pattern> patterns(JsonNode shapes) {
        Map<String, Pattern> patterns = new HashMap<>();
        for (Map.Entry<String, JsonNode> shape : shapes.properties()) {
            if (shape.getValue().has("pattern")) {
                patterns.put(shape.getKey(), VendoredPatterns.compile(JsonNodes.asText(shape.getValue().get("pattern"))));
            }
        }
        return patterns;
    }

    /**
     * Every constraint {@code text} breaks against its string {@code shape}, in the order AWS lists
     * them: its length, its {@code pattern} (none for a shape without one) and its enum, each in
     * the form {@code messages} writes.
     *
     * <p>The pattern is quoted as the model declares it, which is what AWS answers and what the
     * service docs carry, rather than as it was compiled: a wide escape is rewritten to match on.
     * One member is quoted from a capture instead, where AWS gives a pattern of its own for a shape
     * botocore shares, and {@link VendoredPatterns#quoted} decides which text that is.
     */
    static List<String> stringViolations(JsonNode shape, Pattern pattern, String text, String path,
                                         SmithyValidationErrors.Violations messages) {
        return stringViolations(shape, pattern, text, path, messages, false);
    }

    /** {@link #stringViolations} that reports the pattern before the length when {@code patternBeforeLength}. */
    static List<String> stringViolations(JsonNode shape, Pattern pattern, String text, String path,
                                         SmithyValidationErrors.Violations messages, boolean patternBeforeLength) {
        List<String> violations = new ArrayList<>();
        if (patternBeforeLength) {
            addPattern(violations, shape, pattern, text, path, messages);
            addLength(violations, shape, text, path, messages);
        } else {
            addLength(violations, shape, text, path, messages);
            addPattern(violations, shape, pattern, text, path, messages);
        }
        addEnum(violations, shape, text, path, messages);
        return violations;
    }

    private static void addLength(List<String> violations, JsonNode shape, String text, String path,
                                  SmithyValidationErrors.Violations messages) {
        String length = messages.lengthOutOfRange(path, text,
                JsonNodes.asInt(shape.path("min"), 0), JsonNodes.asInt(shape.path("max"), Integer.MAX_VALUE));
        if (length != null) {
            violations.add(length);
        }
    }

    private static void addPattern(List<String> violations, JsonNode shape, Pattern pattern, String text,
                                   String path, SmithyValidationErrors.Violations messages) {
        if (pattern != null && !pattern.matcher(text).matches()) {
            violations.add(messages.pattern(path, text, VendoredPatterns.quoted(shape)));
        }
    }

    private static void addEnum(List<String> violations, JsonNode shape, String text, String path,
                                SmithyValidationErrors.Violations messages) {
        List<String> allowed = enumValues(shape);
        if (!allowed.isEmpty() && !allowed.contains(text)) {
            violations.add(messages.notInEnum(text, path, allowed));
        }
    }

    /** The values a shape's enum admits, in the model's order, or none for a shape without one. */
    static List<String> enumValues(JsonNode shape) {
        List<String> values = new ArrayList<>();
        shape.path("enum").forEach(choice -> values.add(JsonNodes.asText(choice)));
        return values;
    }

    /** A member's name as a validation message spells it, which is the model's with a lower first letter. */
    static String memberName(String name) {
        return Character.toLowerCase(name.charAt(0)) + name.substring(1);
    }
}
