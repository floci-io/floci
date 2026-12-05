package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.dynamodb.ExpressionEvaluator.AndExpr;
import io.floci.aws.services.dynamodb.ExpressionEvaluator.BetweenExpr;
import io.floci.aws.services.dynamodb.ExpressionEvaluator.CompareExpr;
import io.floci.aws.services.dynamodb.ExpressionEvaluator.Expr;
import io.floci.aws.services.dynamodb.ExpressionEvaluator.FunctionCallExpr;
import io.floci.aws.services.dynamodb.ExpressionEvaluator.FunctionOperand;
import io.floci.aws.services.dynamodb.ExpressionEvaluator.InExpr;
import io.floci.aws.services.dynamodb.ExpressionEvaluator.NotExpr;
import io.floci.aws.services.dynamodb.ExpressionEvaluator.Operand;
import io.floci.aws.services.dynamodb.ExpressionEvaluator.OrExpr;
import io.floci.aws.services.dynamodb.ExpressionEvaluator.PathOperand;
import io.floci.aws.services.dynamodb.ExpressionEvaluator.PlaceholderOperand;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.UnaryOperator;

final class DynamoDbTransactionFingerprint {

    private static final Logger LOG = Logger.getLogger(DynamoDbTransactionFingerprint.class);
    private static final JsonNodeFactory FACTORY = JsonNodeFactory.instance;

    private DynamoDbTransactionFingerprint() {
    }

    static String of(List<JsonNode> transactItems, JsonNode request, UnaryOperator<String> tableName) {
        ArrayNode root = FACTORY.arrayNode();
        root.add(setting(request, "ReturnConsumedCapacity"));
        root.add(setting(request, "ReturnItemCollectionMetrics"));
        for (JsonNode item : transactItems) {
            try {
                root.add(item(item, tableName));
            } catch (AwsException | IllegalArgumentException e) {
                LOG.debugv("Transaction item kept as written in its fingerprint: {0}", e.getMessage());
                root.add(item);
            }
        }
        return Digests.sha256Hex(root.toString());
    }

    static JsonNode value(JsonNode attributeValue) {
        if (!attributeValue.isObject() || attributeValue.size() != 1) {
            return attributeValue;
        }
        Map.Entry<String, JsonNode> member = attributeValue.properties().iterator().next();
        JsonNode content = member.getValue();
        ObjectNode result = FACTORY.objectNode();
        switch (member.getKey()) {
            case "N" -> result.put("N", number(JsonNodes.asText(content)));
            case "NS" -> result.set("NS", set(content, true));
            case "SS", "BS" -> result.set(member.getKey(), set(content, false));
            case "L" -> result.set("L", list(content));
            case "M" -> result.set("M", map(content));
            case "NULL" -> result.put("NULL", true);
            default -> {
                return attributeValue;
            }
        }
        return result;
    }

    private static String setting(JsonNode request, String member) {
        if (request == null) {
            return "NONE";
        }
        JsonNode node = request.path(member);
        return node.isNull() || node.isMissingNode() ? "NONE" : JsonNodes.asText(node);
    }

    private static String number(String text) {
        BigDecimal number = new BigDecimal(text).stripTrailingZeros();
        return number.signum() == 0 ? "0" : number.toString();
    }

    private static JsonNode set(JsonNode content, boolean numbers) {
        if (!content.isArray()) {
            return content;
        }
        List<String> members = new ArrayList<>();
        for (JsonNode member : content) {
            String text = JsonNodes.asText(member);
            members.add(numbers ? number(text) : text);
        }
        members.sort(null);
        ArrayNode result = FACTORY.arrayNode();
        members.forEach(result::add);
        return result;
    }

    private static JsonNode list(JsonNode content) {
        if (!content.isArray()) {
            return content;
        }
        ArrayNode result = FACTORY.arrayNode();
        for (JsonNode member : content) {
            result.add(value(member));
        }
        return result;
    }

    private static JsonNode map(JsonNode content) {
        if (!content.isObject()) {
            return content;
        }
        return sortedAttributes(content);
    }

    private static ObjectNode sortedAttributes(JsonNode attributes) {
        TreeMap<String, JsonNode> sorted = new TreeMap<>();
        for (Map.Entry<String, JsonNode> entry : attributes.properties()) {
            sorted.put(entry.getKey(), entry.getValue());
        }
        ObjectNode result = FACTORY.objectNode();
        sorted.forEach((name, attribute) -> result.set(name, value(attribute)));
        return result;
    }

    private static JsonNode item(JsonNode transactItem, UnaryOperator<String> tableName) {
        String operation = NativeDynamoDbJsonHandler.TRANSACT_WRITE_OPS.stream()
                .filter(transactItem::hasNonNull)
                .findFirst()
                .orElse(null);
        if (operation == null) {
            return transactItem;
        }
        JsonNode op = transactItem.get(operation);
        JsonNode names = op.path("ExpressionAttributeNames");
        JsonNode values = op.path("ExpressionAttributeValues");
        ArrayNode result = FACTORY.arrayNode();
        result.add(operation);
        result.add(tableName.apply(JsonNodes.asText(op.path("TableName"))));
        JsonNode attributes = op.path("Put".equals(operation) ? "Item" : "Key");
        result.add(attributes.isObject() ? sortedAttributes(attributes) : attributes);
        result.add(op.hasNonNull("UpdateExpression")
                ? DynamoDbUpdateExpressionSyntax.resolvedActions(
                        JsonNodes.asText(op.get("UpdateExpression")), names, values)
                : FACTORY.nullNode());
        result.add(op.hasNonNull("ConditionExpression")
                ? condition(ExpressionEvaluator.parse(JsonNodes.asText(op.get("ConditionExpression"))), names, values)
                : FACTORY.nullNode());
        result.add("ALL_OLD".equals(JsonNodes.asText(op.path("ReturnValuesOnConditionCheckFailure"), "NONE"))
                ? "ALL_OLD" : "NONE");
        return result;
    }

    private static JsonNode condition(Expr expr, JsonNode names, JsonNode values) {
        if (expr == null) {
            return FACTORY.nullNode();
        }
        return switch (expr) {
            case AndExpr and -> chain("and", and.operands(), names, values);
            case OrExpr or -> chain("or", or.operands(), names, values);
            case NotExpr not -> array("not", condition(not.operand(), names, values));
            case CompareExpr compare -> array("compare", FACTORY.textNode(compare.op().name()),
                    operand(compare.left(), names, values), operand(compare.right(), names, values));
            case BetweenExpr between -> array("between", operand(between.value(), names, values),
                    operand(between.low(), names, values), operand(between.high(), names, values));
            case InExpr in -> array("in", operand(in.value(), names, values),
                    operands(in.candidates(), names, values));
            case FunctionCallExpr call -> array("call", FACTORY.textNode(call.functionName()),
                    operands(call.args(), names, values));
        };
    }

    private static JsonNode chain(String name, List<Expr> operands, JsonNode names, JsonNode values) {
        JsonNode tree = condition(operands.getLast(), names, values);
        for (int i = operands.size() - 2; i >= 0; i--) {
            tree = array(name, condition(operands.get(i), names, values), tree);
        }
        return tree;
    }

    private static JsonNode operand(Operand operand, JsonNode names, JsonNode values) {
        return switch (operand) {
            case PathOperand path -> path(path.segments(), names);
            case PlaceholderOperand placeholder -> array("value", placeholderValue(placeholder.name(), values));
            case FunctionOperand call -> array("call", FACTORY.textNode(call.functionName()),
                    operands(call.args(), names, values));
        };
    }

    private static JsonNode operands(List<Operand> operands, JsonNode names, JsonNode values) {
        ArrayNode result = FACTORY.arrayNode();
        for (Operand operand : operands) {
            result.add(operand(operand, names, values));
        }
        return result;
    }

    private static JsonNode path(List<String> segments, JsonNode names) {
        ArrayNode result = FACTORY.arrayNode();
        result.add("path");
        for (String segment : segments) {
            if (segment.startsWith("#")) {
                result.add(nameOf(segment, names));
            } else if (segment.startsWith("[")) {
                result.add(new BigInteger(segment.substring(1, segment.length() - 1)));
            } else {
                result.add(segment);
            }
        }
        return result;
    }

    static String nameOf(String reference, JsonNode names) {
        JsonNode name = names == null ? null : names.get(reference);
        return name == null || name.isNull() ? reference : JsonNodes.asText(name);
    }

    static JsonNode placeholderValue(String placeholder, JsonNode values) {
        JsonNode value = values == null ? null : values.get(placeholder);
        return value == null ? FACTORY.textNode(placeholder) : value(value);
    }

    private static ArrayNode array(String tag, JsonNode... members) {
        ArrayNode result = FACTORY.arrayNode();
        result.add(tag);
        for (JsonNode member : members) {
            result.add(member);
        }
        return result;
    }
}
