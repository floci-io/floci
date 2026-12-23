package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.dynamodb.ExpressionEvaluator.AndExpr;
import io.floci.aws.services.dynamodb.ExpressionEvaluator.CompareExpr;
import io.floci.aws.services.dynamodb.ExpressionEvaluator.Expr;
import io.floci.aws.services.dynamodb.ExpressionEvaluator.PathOperand;
import io.floci.aws.services.dynamodb.ExpressionEvaluator.PlaceholderOperand;
import io.floci.aws.services.dynamodb.ExpressionEvaluator.TokenType;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;

/**
 * Narrow read-only view over a Query {@code KeyConditionExpression}: the scalar value the
 * partition key is pinned to by an equality condition.
 *
 * <p>Exists so IAM condition-key extraction can reuse the expression parser without making
 * the whole {@link DynamoDbAccessPathValidator} public. Everything here is best effort: a
 * malformed or unsupported expression yields {@code null}, and the caller treats that as
 * "the leading key could not be determined". A {@code ForAllValues} policy needs a
 * {@code Null:false} guard to require that key.
 */
final class DynamoDbKeyConditionParser {

    private DynamoDbKeyConditionParser() {}

    /**
     * @param keyConditionExpression the raw Query KeyConditionExpression
     * @param exprAttrNames          ExpressionAttributeNames, or {@code null}
     * @param exprAttrValues         ExpressionAttributeValues, or {@code null}
     * @param pkName                 the table's HASH key attribute name
     * @return the S / N / B scalar the partition key equals, or {@code null} when it cannot
     *         be resolved
     */
    static String partitionKeyEqualityValue(String keyConditionExpression,
                                            JsonNode exprAttrNames,
                                            JsonNode exprAttrValues,
                                            String pkName) {
        return scalarValue(partitionKeyEqualityAttribute(keyConditionExpression, exprAttrNames, exprAttrValues, pkName));
    }

    /** Like {@link #partitionKeyEqualityValue}, as the attribute value of the request. */
    static JsonNode partitionKeyEqualityAttribute(String keyConditionExpression,
                                                  JsonNode exprAttrNames,
                                                  JsonNode exprAttrValues,
                                                  String pkName) {
        if (keyConditionExpression == null || keyConditionExpression.isBlank()
                || pkName == null || exprAttrValues == null) {
            return null;
        }
        Expr root;
        try {
            root = ExpressionEvaluator.parse(keyConditionExpression);
        } catch (RuntimeException e) {
            return null; // Unparseable expression: omit the unknown leading key from the context.
        }
        if (root == null) {
            return null;
        }
        for (Expr condition : conditions(root)) {
            if (!(condition instanceof CompareExpr compare) || compare.op() != TokenType.EQ) {
                continue;
            }
            if (compare.right() instanceof PlaceholderOperand placeholder
                    && pkName.equals(topLevelAttribute(compare.left(), exprAttrNames))) {
                return exprAttrValues.get(placeholder.name());
            }
            if (compare.left() instanceof PlaceholderOperand placeholder
                    && pkName.equals(topLevelAttribute(compare.right(), exprAttrNames))) {
                return exprAttrValues.get(placeholder.name());
            }
        }
        return null;
    }

    // DynamoDB reads AND groups in parentheses as one list of key conditions.
    static List<Expr> conditions(Expr root) {
        List<Expr> conditions = new ArrayList<>();
        addConditions(root, conditions);
        return conditions;
    }

    private static void addConditions(Expr expression, List<Expr> conditions) {
        if (expression instanceof AndExpr and) {
            and.operands().forEach(operand -> addConditions(operand, conditions));
        } else {
            conditions.add(expression);
        }
    }

    /** Resolves a single-segment path operand, following a {@code #alias} when one is used. */
    private static String topLevelAttribute(Object operand, JsonNode exprAttrNames) {
        if (!(operand instanceof PathOperand path) || path.segments().size() != 1) {
            return null;
        }
        String segment = path.segments().getFirst();
        if (segment.startsWith("#") && exprAttrNames != null && exprAttrNames.has(segment)) {
            return JsonNodes.asText(exprAttrNames.get(segment));
        }
        return segment;
    }

    /** Unwraps an AttributeValue to its scalar text. Only S, N and B can be key values. */
    private static String scalarValue(JsonNode attributeValue) {
        if (attributeValue == null || !attributeValue.isObject()) {
            return null;
        }
        for (String type : List.of("S", "N", "B")) {
            JsonNode payload = attributeValue.get(type);
            if (payload != null && payload.isString()) {
                return JsonNodes.asText(payload);
            }
        }
        return null;
    }
}
