package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Checks a wire-format AttributeValue the way AWS does before a request runs.
 * Base64 is checked while the request is read, so a bad value is a
 * SerializationException. The one-type rule is a ValidationException.
 */
final class DynamoDbAttributeValueValidator {

    private static final List<String> TYPES = List.of("S", "N", "B", "BOOL", "NULL", "SS", "NS", "BS", "L", "M");

    static final int MAX_NESTING_LEVELS = 32;

    private static final String INVALID = "One or more parameter values were invalid: ";

    static final String FALSE_NULL = INVALID + "Null attribute value types must have the value of true";

    static final String NULL_VALUE = "The supplied Item contains a null AttributeValue";

    // Rust's Debug format also escapes these Other_Grapheme_Extend characters.
    private static final Set<Integer> SPACING_GRAPHEME_EXTENDERS = Set.of(
            0x09BE, 0x09D7, 0x0B3E, 0x0B57, 0x0BBE, 0x0BD7, 0x0CC2, 0x0CD5, 0x0CD6, 0x0D3E, 0x0D57,
            0x0DCF, 0x0DDF, 0x1B35, 0x302E, 0x302F, 0xFF9E, 0xFF9F, 0x1133E, 0x11357, 0x114B0,
            0x114BD, 0x115AF, 0x11930, 0x1D165, 0x1D16E, 0x1D16F, 0x1D170, 0x1D171, 0x1D172);

    private DynamoDbAttributeValueValidator() {}

    // DynamoDB reads the values of a request member in order and refuses the first one it cannot store.
    static void requireStorable(JsonNode values, String prefix) {
        String problem = firstProblem(values);
        if (problem != null) {
            throw validationEx(prefix + problem);
        }
    }

    private static String firstProblem(JsonNode values) {
        for (JsonNode value : values) {
            String problem = problemOf(value);
            if (problem != null) {
                return problem;
            }
        }
        return null;
    }

    // DynamoDB reads a NULL flag written as a string in any case.
    static boolean hasFalseNull(JsonNode value) {
        JsonNode flag = value.get("NULL");
        if (flag == null) {
            return false;
        }
        return flag.isString() ? !"true".equalsIgnoreCase(flag.stringValue(null)) : !JsonNodes.asBoolean(flag, false);
    }

    private static String problemOf(JsonNode value) {
        String problem = ownProblem(value);
        if (problem != null) {
            return problem;
        }
        problem = firstProblem(value.path("L"));
        return problem != null ? problem : firstProblem(value.path("M"));
    }

    private static String ownProblem(JsonNode value) {
        if (hasFalseNull(value)) {
            return FALSE_NULL;
        }
        if (value.path("N").isString()) {
            String problem = DynamoDbNumberUtils.itemNumberProblem(JsonNodes.asText(value.get("N")));
            if (problem != null) {
                return problem;
            }
        }
        for (String setType : List.of("NS", "SS", "BS")) {
            if (value.has(setType)) {
                String problem = setProblem(setType, value.get(setType));
                if (problem != null) {
                    return problem;
                }
            }
        }
        return null;
    }

    static void requireAttributesInReadOrder(JsonNode attributes) {
        requireAttributesInReadOrder(attributes, MAX_NESTING_LEVELS);
    }

    // DynamoDB checks each attribute in full before the next one.
    private static void requireAttributesInReadOrder(JsonNode attributes, int levels) {
        NativeDynamoDbJsonHandler.inReadOrder(attributes).forEach((name, value) -> {
            requireNamedValue(name, value);
            requireName(name);
            requireStorableInReadOrder(value, levels);
        });
    }

    static void requireNamedValue(String name, JsonNode value) {
        if (value.isNull()) {
            throw validationEx(NULL_VALUE + ": " + name + " is null");
        }
    }

    static void requireValue(JsonNode value) {
        if (value.isNull()) {
            throw validationEx(NULL_VALUE);
        }
    }

    static void requireName(String name) {
        if (name.isEmpty()) {
            throw validationEx(EMPTY_ATTRIBUTE_NAME);
        }
    }

    static void requireStorableInReadOrder(JsonNode value) {
        requireStorableInReadOrder(value, MAX_NESTING_LEVELS);
    }

    // DynamoDB lets an expression or condition value nest one level deeper than an item attribute.
    static void requireReadableInReadOrder(JsonNode value) {
        requireStorableInReadOrder(value, MAX_NESTING_LEVELS + 1);
    }

    // DynamoDB reads a value from start to end and refuses the first fault it meets.
    private static void requireStorableInReadOrder(JsonNode value, int levels) {
        requireValue(value);
        if (levels < 1) {
            throw validationEx(NESTED_BEYOND_LIMIT);
        }
        String problem = ownProblem(value);
        if (problem != null) {
            throw validationEx(problem);
        }
        switch (typeOf(value)) {
            case "L" -> value.get("L").forEach(element -> requireStorableInReadOrder(element, levels - 1));
            case "M" -> requireAttributesInReadOrder(value.get("M"), levels - 1);
            default -> { }
        }
    }

    // A number set without a null is read in full before its members are compared by value.
    private static String setProblem(String setType, JsonNode members) {
        if (members.isEmpty()) {
            return emptySetProblem(setType);
        }
        if ("NS".equals(setType)) {
            if (holdsNull(members)) {
                DynamoDbNumberUtils.requireNumberSetInReadOrder(members);
            }
            for (JsonNode member : members) {
                String problem = member.isString() ? DynamoDbNumberUtils.itemNumberProblem(JsonNodes.asText(member)) : null;
                if (problem != null) {
                    return problem;
                }
            }
        } else if (holdsNull(members)) {
            return nullMemberProblem(setType);
        }
        List<JsonNode> held = DynamoDbSetOrder.orderAtFirstRepeat(setType, members);
        if (held == null) {
            return null;
        }
        return INVALID + switch (setType) {
            case "NS" -> "Input collection contains duplicates.";
            case "BS" -> "Input collection [" + joined(held, ",", text -> "\"" + text + "\"")
                    + "]of type BS contains duplicates.";
            default -> "Input collection [" + joined(held, ", ", DynamoDbAttributeValueValidator::debugString)
                    + "] contains duplicates.";
        };
    }

    static String emptySetProblem(String setType) {
        return INVALID + switch (setType) {
            case "NS" -> "An number set  may not be empty";
            case "BS" -> "Binary sets should not be empty";
            default -> "An string set  may not be empty";
        };
    }

    static void requireNoNullMember(String setType, JsonNode members) {
        members.forEach(member -> requireNotNullMember(setType, member));
    }

    static void requireNotNullMember(String setType, JsonNode member) {
        if (member.isNull()) {
            throw validationEx(nullMemberProblem(setType));
        }
    }

    private static boolean holdsNull(JsonNode members) {
        return members.valueStream().anyMatch(JsonNode::isNull);
    }

    private static String nullMemberProblem(String setType) {
        return INVALID + switch (setType) {
            case "NS" -> "Numeric sets may not contain null";
            case "BS" -> "Binary sets may not contain null or empty values";
            default -> "An string set may not have a null string as a member";
        };
    }

    private static String joined(List<JsonNode> members, String separator, Function<String, String> format) {
        return members.stream().map(member -> format.apply(JsonNodes.asText(member))).collect(Collectors.joining(separator));
    }

    // DynamoDB quotes a string as Rust's Debug format does.
    private static String debugString(String text) {
        StringBuilder quoted = new StringBuilder("\"");
        text.codePoints().forEach(c -> {
            switch (c) {
                case 0 -> quoted.append("\\0");
                case '\t' -> quoted.append("\\t");
                case '\r' -> quoted.append("\\r");
                case '\n' -> quoted.append("\\n");
                case '"', '\\' -> quoted.append('\\').appendCodePoint(c);
                default -> {
                    if (printable(c)) {
                        quoted.appendCodePoint(c);
                    } else {
                        quoted.append("\\u{").append(Integer.toHexString(c)).append('}');
                    }
                }
            }
        });
        return quoted.append('"').toString();
    }

    private static boolean printable(int c) {
        return switch (Character.getType(c)) {
            case Character.SPACE_SEPARATOR -> c == ' ';
            case Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR, Character.CONTROL, Character.FORMAT,
                    Character.SURROGATE, Character.PRIVATE_USE, Character.UNASSIGNED,
                    Character.NON_SPACING_MARK, Character.ENCLOSING_MARK -> false;
            default -> !SPACING_GRAPHEME_EXTENDERS.contains(c);
        };
    }

    static void validate(JsonNode value) {
        requireBase64(value);
        requireOneType(value);
    }

    static List<String> typesOf(JsonNode value) {
        return TYPES.stream().filter(value::has).toList();
    }

    static String typeOf(JsonNode value) {
        if (!value.isObject()) {
            throw serializationEx("Unexpected value type in payload");
        }
        List<String> types = typesOf(value);
        if (types.isEmpty()) {
            throw validationEx("Supplied AttributeValue is empty, must contain exactly one of the supported datatypes");
        }
        if (types.size() > 1) {
            throw validationEx("Supplied AttributeValue has more than one datatypes set, "
                    + "must contain exactly one of the supported datatypes");
        }
        return types.getFirst();
    }

    // AWS counts a top-level attribute as level 1 and allows a leaf down to level 32.
    static void requireNestingWithinLimit(JsonNode attributes) {
        requireNestingWithinLimit(attributes, true);
    }

    // Batch and transact writes report the limit without the validation envelope.
    static void requireNestingWithinLimit(JsonNode attributes, boolean inValidationEnvelope) {
        requireNestingWithin(attributes, MAX_NESTING_LEVELS, inValidationEnvelope);
    }

    private static void requireNestingWithin(JsonNode attributes, int maxLevels, boolean inValidationEnvelope) {
        if (!nestingWithin(attributes, maxLevels)) {
            throw validationEx((inValidationEnvelope ? "1 validation error detected: " : "") + NESTED_BEYOND_LIMIT);
        }
    }

    static final String NESTING_EXCEEDED = "Nesting Levels have exceeded supported limits";

    private static final String NESTED_BEYOND_LIMIT = NESTING_EXCEEDED
            + ": Attributes in the item have nested levels beyond supported limit";

    static void requireParameterLevelWithinLimit(int level) {
        if (MAX_NESTING_LEVELS + 1 < level) {
            throw validationEx(NESTED_BEYOND_LIMIT);
        }
    }

    static boolean nestingWithinLimit(JsonNode attributes) {
        return nestingWithin(attributes, MAX_NESTING_LEVELS);
    }

    private static boolean nestingWithin(JsonNode attributes, int maxLevels) {
        if (attributes == null || !attributes.isObject()) {
            return true;
        }
        for (JsonNode value : attributes) {
            if (maxLevels < depthOf(value)) {
                return false;
            }
        }
        return true;
    }

    static final String EMPTY_ATTRIBUTE_NAME = "Empty attribute name";

    // A number fault, a fault of a number set and a repeated set member come without the start key.
    static boolean olderValidatorNamesStartKey(String problem) {
        return problem.startsWith("Supplied AttributeValue ") || problem.startsWith(NULL_VALUE)
                || List.of(FALSE_NULL, EMPTY_ATTRIBUTE_NAME, NESTED_BEYOND_LIMIT, emptySetProblem("SS"),
                        emptySetProblem("BS"), nullMemberProblem("SS"), nullMemberProblem("BS")).contains(problem);
    }

    // DynamoDB's newer validator gives up on a value that is anything but one type it knows.
    static boolean needsOlderValidator(JsonNode value) {
        if (!value.isObject()) {
            return value.isNull();
        }
        if (value.size() != 1 || isUnknown(value.properties().iterator().next())) {
            return true;
        }
        for (JsonNode member : value.path("M")) {
            if (needsOlderValidator(member)) {
                return true;
            }
        }
        for (JsonNode element : value.path("L")) {
            if (needsOlderValidator(element)) {
                return true;
            }
        }
        return Stream.of("SS", "NS", "BS").anyMatch(setType -> holdsNull(value.path(setType)));
    }

    // DynamoDB reads a null member as one it does not know.
    private static boolean isUnknown(Map.Entry<String, JsonNode> member) {
        return member.getValue().isNull() || !TYPES.contains(member.getKey());
    }

    private static int depthOf(JsonNode value) {
        if (!value.isObject()) {
            return 1;
        }
        JsonNode children = value.has("M") ? value.get("M") : value.get("L");
        if (children == null) {
            return 1;
        }
        int deepest = 0;
        for (JsonNode child : children) {
            deepest = Math.max(deepest, depthOf(child));
        }
        return 1 + deepest;
    }

    private static void requireOneType(JsonNode value) {
        switch (typeOf(value)) {
            case "L" -> value.get("L").forEach(DynamoDbAttributeValueValidator::requireOneType);
            case "M" -> value.get("M").forEach(DynamoDbAttributeValueValidator::requireOneType);
            default -> { }
        }
    }

    static JsonNode dropUnknownMembers(JsonNode value) {
        if (value instanceof ObjectNode object) {
            object.properties().removeIf(DynamoDbAttributeValueValidator::isUnknown);
            object.path("M").forEach(DynamoDbAttributeValueValidator::dropUnknownMembers);
            object.path("L").forEach(DynamoDbAttributeValueValidator::dropUnknownMembers);
        }
        return value;
    }

    static void requireBase64(JsonNode value) {
        if (!value.isObject()) {
            return;
        }
        if (value.has("B")) {
            requireBase64Text(value.get("B"));
        }
        if (value.has("BS")) {
            value.get("BS").valueStream().filter(member -> !member.isNull())
                    .forEach(DynamoDbAttributeValueValidator::requireBase64Text);
        }
        if (value.has("L")) {
            value.get("L").forEach(DynamoDbAttributeValueValidator::requireBase64);
        }
        if (value.has("M")) {
            value.get("M").forEach(DynamoDbAttributeValueValidator::requireBase64);
        }
    }

    private static void requireBase64Text(JsonNode encoded) {
        if (!encoded.isString()) {
            throw serializationEx("only base-64-encoded strings are convertible to bytes");
        }
        requireBase64Text(JsonNodes.asText(encoded));
    }

    // AWS checks the length before the alphabet, and names only the length.
    static String requireBase64Text(String text) {
        if (text.length() == 1) {
            throw serializationEx("Buffer is too short for base64 encoding");
        }
        if (text.length() % 4 != 0) {
            throw serializationEx("Base64 encoded length is expected a multiple of 4 bytes but found: " + text.length());
        }
        int padding = text.endsWith("==") ? 2 : text.endsWith("=") ? 1 : 0;
        int last = 0;
        for (int i = 0; i < text.length() - padding; i++) {
            last = base64Value(text.charAt(i));
            if (last < 0) {
                throw serializationEx("Unexpected value type in payload");
            }
        }
        if ((last & (padding == 2 ? 0b1111 : padding == 1 ? 0b11 : 0)) != 0) {
            // "dectected" is DynamoDB's own spelling.
            throw serializationEx("Invalid last non-pad Base64 character dectected");
        }
        return text;
    }

    static String padBase64Text(String text) {
        return requireBase64Text(text + "=".repeat((4 - text.length() % 4) % 4));
    }

    private static int base64Value(char c) {
        if ('A' <= c && c <= 'Z') {
            return c - 'A';
        }
        if ('a' <= c && c <= 'z') {
            return c - 'a' + 26;
        }
        if ('0' <= c && c <= '9') {
            return c - '0' + 52;
        }
        return c == '+' ? 62 : c == '/' ? 63 : -1;
    }

    private static AwsException validationEx(String message) {
        return new AwsException("ValidationException", message, 400);
    }

    private static AwsException serializationEx(String message) {
        return new AwsException("SerializationException", message, 400);
    }
}
