package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;

import java.util.function.IntPredicate;

/**
 * One condition of the request members from before expressions, such as {@code KeyConditions}, {@code QueryFilter} and
 * {@code Expected}: a {@code ComparisonOperator} and its {@code AttributeValueList}.
 */
final class DynamoDbLegacyCondition {

    private DynamoDbLegacyCondition() {
    }

    /** The first value of the list, or null. */
    static JsonNode operand(JsonNode condition) {
        JsonNode values = condition == null ? null : condition.get("AttributeValueList");
        return values != null && values.isArray() && !values.isEmpty() ? values.get(0) : null;
    }

    static boolean matches(JsonNode attrValue, JsonNode condition) {
        if (condition == null) {
            return true;
        }
        String op = condition.has("ComparisonOperator") ? JsonNodes.asText(condition.get("ComparisonOperator")) : "EQ";
        JsonNode avl = condition.get("AttributeValueList");
        JsonNode compareAttr = operand(condition);

        return switch (op) {
            case "EQ" -> {
                if (attrValue == null || compareAttr == null) {
                    yield false;
                }
                // Deep equality, so set/list/map values compare by content rather than
                // collapsing to an empty scalar and matching everything.
                yield ExpressionEvaluator.attributeValuesEqual(attrValue, compareAttr);
            }
            case "NE" -> {
                if (attrValue == null || compareAttr == null) {
                    yield true;
                }
                yield !ExpressionEvaluator.attributeValuesEqual(attrValue, compareAttr);
            }
            case "NULL" -> attrValue == null;
            case "NOT_NULL" -> attrValue != null;
            case "BEGINS_WITH" -> {
                if (attrValue == null || compareAttr == null) {
                    yield false;
                }
                if (attrValue.has("B") && compareAttr.has("B")) {
                    yield ExpressionEvaluator.startsWith(
                            DynamoDbKeyHash.bytesOf(attrValue), DynamoDbKeyHash.bytesOf(compareAttr));
                }
                yield attrValue.has("S") && compareAttr.has("S")
                        && JsonNodes.asText(attrValue.get("S")).startsWith(JsonNodes.asText(compareAttr.get("S")));
            }
            case "CONTAINS" -> attrValue != null && compareAttr != null
                    && ExpressionEvaluator.contains(attrValue, compareAttr);
            case "NOT_CONTAINS" -> attrValue != null && compareAttr != null
                    && !ExpressionEvaluator.contains(attrValue, compareAttr);
            case "IN" -> {
                if (attrValue == null || avl == null) {
                    yield false;
                }
                yield avl.valueStream().anyMatch(value -> ExpressionEvaluator.attributeValuesEqual(attrValue, value));
            }
            case "GT" -> comparesAs(attrValue, compareAttr, order -> 0 < order);
            case "GE" -> comparesAs(attrValue, compareAttr, order -> 0 <= order);
            case "LT" -> comparesAs(attrValue, compareAttr, order -> order < 0);
            case "LE" -> comparesAs(attrValue, compareAttr, order -> order <= 0);
            case "BETWEEN" -> avl != null && 2 <= avl.size()
                    && comparesAs(attrValue, avl.get(0), order -> 0 <= order)
                    && comparesAs(attrValue, avl.get(1), order -> order <= 0);
            default -> true;
        };
    }

    private static boolean comparesAs(JsonNode attrValue, JsonNode operand, IntPredicate order) {
        return attrValue != null && operand != null && ExpressionEvaluator.areOrdered(attrValue, operand)
                && order.test(ExpressionEvaluator.compareAttributeValues(attrValue, operand));
    }

    /** Where a read of the sort key starts in this direction, or null for the edge of the partition. */
    static DynamoDbAccessPathValidator.KeyBound start(JsonNode condition, boolean forward) {
        if (condition == null) {
            return null;
        }
        JsonNode values = condition.path("AttributeValueList");
        return DynamoDbAccessPathValidator.keyConditionStart(
                JsonNodes.asText(condition.path("ComparisonOperator")), values.get(0), values.get(1), forward);
    }

    /** The last sort key that can match in this direction, or null when the condition does not name one. */
    static JsonNode inclusiveEnd(JsonNode condition, boolean forward) {
        JsonNode first = operand(condition);
        if (first == null) {
            return null;
        }
        return switch (JsonNodes.asText(condition.path("ComparisonOperator"), "EQ")) {
            case "EQ" -> first;
            case "LE" -> forward ? first : null;
            case "GE" -> forward ? null : first;
            case "BETWEEN" -> condition.get("AttributeValueList").get(forward ? 1 : 0);
            default -> null;
        };
    }
}
