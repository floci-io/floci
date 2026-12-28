package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.SmithyValidationErrors;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Checks of {@code KeyConditions}, {@code QueryFilter} and {@code ScanFilter} that need no table. */
final class DynamoDbLegacyReadConditions {

    private static final Set<String> INDEXABLE_OPERATORS = Set.of(
            "EQ", "LT", "LE", "GT", "GE", "BETWEEN", "BEGINS_WITH");

    private DynamoDbLegacyReadConditions() {
    }

    // DynamoDB's newer validator also gives up on a condition that is null or has no operator.
    static boolean needsOlderValidator(JsonNode condition) {
        return !condition.hasNonNull("ComparisonOperator");
    }

    static void addOlderOperatorErrors(JsonNode conditions, String member, List<String> validationErrors) {
        NativeDynamoDbJsonHandler.inReadOrder(conditions).forEach((name, condition) -> {
            if (condition.isNull()) {
                return;
            }
            String error = condition.hasNonNull("ComparisonOperator") ? operatorError(name, condition, member)
                    : SmithyValidationErrors.notNull(operatorPath(name, member));
            if (error != null) {
                validationErrors.add(error);
            }
        });
    }

    // Unlike Expected, DynamoDB refuses an unknown operator without the "1 validation error detected" prefix.
    static void requireValid(JsonNode conditions, String member, boolean older) {
        if (conditions == null) {
            return;
        }
        for (Map.Entry<String, JsonNode> entry : NativeDynamoDbJsonHandler.inReadOrder(conditions).entrySet()) {
            JsonNode condition = entry.getValue();
            if (condition.isNull()) {
                throw invalid("The filter condition for an attribute cannot be null: " + entry.getKey());
            }
            List<JsonNode> operands = condition.path("AttributeValueList").valueStream().toList();
            operands.forEach(DynamoDbAttributeValueValidator::requireReadableInReadOrder);
            String error = operatorError(entry.getKey(), condition, member);
            if (error != null) {
                throw invalid(error);
            }
            DynamoDbLegacyWriteEntries.requireValidComparison(condition, operands, older);
        }
    }

    static void requireIndexable(JsonNode keyConditions) {
        if (!areIndexable(keyConditions)) {
            throw invalid("One or more parameter values were invalid: "
                    + "Attempted conditional constraint is not an indexable operation");
        }
    }

    static boolean areIndexable(JsonNode keyConditions) {
        return keyConditions.valueStream().allMatch(condition ->
                INDEXABLE_OPERATORS.contains(JsonNodes.asText(condition.path("ComparisonOperator"))));
    }

    private static String operatorError(String name, JsonNode condition, String member) {
        return DynamoDbLegacyWriteEntries.enumError(condition, "ComparisonOperator", operatorPath(name, member),
                DynamoDbLegacyWriteEntries.COMPARISON_OPERATORS);
    }

    private static String operatorPath(String name, String member) {
        return member + "." + name + ".member.comparisonOperator";
    }

    private static AwsException invalid(String message) {
        return new AwsException("ValidationException", message, 400);
    }
}
