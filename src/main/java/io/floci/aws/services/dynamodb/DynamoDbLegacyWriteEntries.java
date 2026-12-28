package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.SmithyValidationErrors;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;

/** Checks the entries of Expected and AttributeUpdates, which DynamoDB does before it looks the table up. */
final class DynamoDbLegacyWriteEntries {

    static final List<String> COMPARISON_OPERATORS = List.of("IN", "NULL", "BETWEEN", "LT",
            "NOT_CONTAINS", "EQ", "GT", "NOT_NULL", "NE", "LE", "BEGINS_WITH", "GE", "CONTAINS");
    static final List<String> UPDATE_ACTIONS = List.of("ADD", "DELETE", "PUT");

    private static final List<String> ORDERED_TYPES = List.of("S", "N", "B");
    private static final List<String> SET_TYPES = List.of("SS", "NS", "BS");
    private static final List<String> ADD_TYPES = List.of("N", "SS", "NS", "BS", "L");

    private DynamoDbLegacyWriteEntries() {}

    // DynamoDB reads a null member of an entry as an absent one.
    static void dropNullMembers(JsonNode entries) {
        for (JsonNode entry : entries) {
            if (entry instanceof ObjectNode object) {
                object.properties().removeIf(member -> member.getValue().isNull());
            }
        }
    }

    // DynamoDB checks which members every entry holds before it reads the first value.
    static void requireValidExpected(JsonNode expected) {
        expected.properties().forEach(entry -> requireMembersThatFit(entry.getKey(), entry.getValue()));
        expected.properties().forEach(entry -> {
            List<JsonNode> operands = readOperands(entry.getKey(), entry.getValue());
            requireInEnum(entry.getValue(), "ComparisonOperator",
                    "expected." + entry.getKey() + ".member.comparisonOperator", COMPARISON_OPERATORS);
            requireValidComparison(entry.getValue(), operands, false);
        });
    }

    // The older validator lists the unknown operators earlier and then checks each entry in full.
    static void requireValidOlderExpected(JsonNode expected) {
        NativeDynamoDbJsonHandler.inReadOrder(expected).forEach((name, condition) -> {
            if (condition.isNull()) {
                throw invalidParameter("ExpectedAttributeValue must not be null for Attribute: " + name);
            }
            requireMembersThatFit(name, condition);
            requireValidComparison(condition, readOperands(name, condition), true);
        });
    }

    static void requireValidAttributeUpdates(JsonNode updates) {
        updates.properties().forEach(entry -> {
            DynamoDbAttributeValueValidator.requireName(entry.getKey());
            requireInEnum(entry.getValue(), "Action", "attributeUpdates." + entry.getKey() + ".member.action",
                    UPDATE_ACTIONS);
            requireValidUpdate(entry.getValue());
        });
    }

    static void requireValidOlderAttributeUpdates(JsonNode updates) {
        NativeDynamoDbJsonHandler.inReadOrder(updates).forEach((name, update) -> {
            if (update.isNull()) {
                throw invalid("Supplied AttributeValueUpdate is empty, must contain one of the supported actions: "
                        + name + " is null");
            }
            DynamoDbAttributeValueValidator.requireName(name);
            requireValidUpdate(update);
        });
    }

    private static void requireOperands(String name, String operator, boolean present) {
        if (!present && !List.of("NULL", "NOT_NULL").contains(operator)) {
            throw invalidParameter("Value or AttributeValueList must be used with ComparisonOperator: "
                    + operator + " for Attribute: " + name);
        }
    }

    private static void requireOperandCount(String operator, int count) {
        boolean fits = switch (operator) {
            case "NULL", "NOT_NULL" -> count == 0;
            case "BETWEEN" -> count == 2;
            case "IN" -> 0 < count;
            default -> count == 1;
        };
        if (!fits) {
            throw invalidParameter("Invalid number of argument(s) for the " + operator + " ComparisonOperator");
        }
    }

    private static void requireMembersThatFit(String name, JsonNode condition) {
        boolean hasOperator = condition.has("ComparisonOperator");
        boolean hasExists = condition.has("Exists");
        boolean hasValue = condition.has("Value");
        boolean hasList = condition.has("AttributeValueList");
        if (hasExists && hasOperator) {
            throw invalidParameter("Exists and ComparisonOperator cannot be used together for Attribute: " + name);
        }
        if (hasValue && hasList) {
            throw invalidParameter("Value and AttributeValueList cannot be used together for Attribute: " + name);
        }
        if (hasOperator) {
            requireOperands(name, JsonNodes.asText(condition.get("ComparisonOperator")), hasValue || hasList);
            return;
        }
        if (hasList) {
            throw invalidParameter(
                    "AttributeValueList can only be used with a ComparisonOperator for Attribute: " + name);
        }
        boolean expectsValue = !hasExists || JsonNodes.asBoolean(condition.get("Exists"), false);
        if (expectsValue && !hasValue) {
            throw invalidParameter("Value must be provided when Exists is " + (hasExists ? "true" : "null")
                    + " for Attribute: " + name);
        }
        if (!expectsValue && hasValue) {
            throw invalidParameter("Value cannot be used when Exists is false for Attribute: " + name);
        }
    }

    private static List<JsonNode> readOperands(String name, JsonNode condition) {
        DynamoDbAttributeValueValidator.requireName(name);
        List<JsonNode> operands = new ArrayList<>();
        if (condition.has("Value")) {
            operands.add(condition.get("Value"));
        }
        condition.path("AttributeValueList").forEach(operands::add);
        operands.forEach(DynamoDbAttributeValueValidator::requireReadableInReadOrder);
        return operands;
    }

    static void requireValidComparison(JsonNode condition, List<JsonNode> operands, boolean older) {
        if (!condition.has("ComparisonOperator")) {
            return;
        }
        String operator = JsonNodes.asText(condition.get("ComparisonOperator"));
        requireOperandCount(operator, operands.size());
        List<String> types = operands.stream().map(DynamoDbAttributeValueValidator::typeOf).toList();
        // Only the newer validator compares the type of each operand before it looks at the operator.
        for (String type : types) {
            if (!older) {
                requireSameType(types.getFirst(), type);
            }
            if (!compares(operator, type)) {
                throw invalidParameter("ComparisonOperator " + operator + " is not valid for " + type
                        + " AttributeValue type");
            }
        }
        types.forEach(type -> requireSameType(types.getFirst(), type));
        if ("BETWEEN".equals(operator)
                && 0 < ExpressionEvaluator.compareAttributeValues(operands.getFirst(), operands.getLast())) {
            String reversed = "The BETWEEN condition was provided a range where the lower bound is greater than "
                    + "the upper bound";
            throw older ? invalid(reversed) : invalidParameter(reversed);
        }
    }

    private static void requireSameType(String first, String type) {
        if (!first.equals(type)) {
            throw invalidParameter("AttributeValues inside AttributeValueList must be of same type");
        }
    }

    private static boolean compares(String operator, String type) {
        return switch (operator) {
            case "EQ", "NE" -> true;
            case "CONTAINS", "NOT_CONTAINS" ->
                    ORDERED_TYPES.contains(type) || "BOOL".equals(type) || "NULL".equals(type);
            case "BEGINS_WITH" -> "S".equals(type) || "B".equals(type);
            default -> ORDERED_TYPES.contains(type);
        };
    }

    private static void requireValidUpdate(JsonNode update) {
        String action = update.has("Action") ? JsonNodes.asText(update.get("Action")) : "PUT";
        if (!update.has("Value")) {
            if (!"DELETE".equals(action)) {
                throw invalidParameter("Only DELETE action is allowed when no attribute value is specified");
            }
            return;
        }
        JsonNode value = update.get("Value");
        DynamoDbAttributeValueValidator.requireStorableInReadOrder(value);
        String type = DynamoDbAttributeValueValidator.typeOf(value);
        if ("ADD".equals(action) && !ADD_TYPES.contains(type)) {
            throw invalidParameter("ADD action is not supported for the type " + type);
        }
        if ("DELETE".equals(action) && !SET_TYPES.contains(type)) {
            throw invalidParameter("DELETE action with value is not supported for the type " + type);
        }
    }

    private static void requireInEnum(JsonNode entry, String member, String path, List<String> allowed) {
        String error = enumError(entry, member, path, allowed);
        if (error != null) {
            throw invalid(error);
        }
    }

    static String enumError(JsonNode entry, String member, String path, List<String> allowed) {
        if (!entry.hasNonNull(member) || allowed.contains(JsonNodes.asText(entry.get(member)))) {
            return null;
        }
        return SmithyValidationErrors.notInEnum(JsonNodes.asText(entry.get(member)), path, allowed);
    }

    private static AwsException invalidParameter(String problem) {
        return invalid("One or more parameter values were invalid: " + problem);
    }

    private static AwsException invalid(String message) {
        return new AwsException("ValidationException", message, 400);
    }
}
