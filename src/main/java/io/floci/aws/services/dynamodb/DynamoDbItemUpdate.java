package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.dynamodb.DynamoDbUpdateExpressionSyntax.Action;
import io.floci.aws.services.dynamodb.DynamoDbUpdateExpressionSyntax.Call;
import io.floci.aws.services.dynamodb.DynamoDbUpdateExpressionSyntax.Equality;
import io.floci.aws.services.dynamodb.DynamoDbUpdateExpressionSyntax.Group;
import io.floci.aws.services.dynamodb.DynamoDbUpdateExpressionSyntax.Operand;
import io.floci.aws.services.dynamodb.DynamoDbUpdateExpressionSyntax.PathOperand;
import io.floci.aws.services.dynamodb.DynamoDbUpdateExpressionSyntax.Sum;
import io.floci.aws.services.dynamodb.DynamoDbUpdateExpressionSyntax.ValueOperand;
import io.floci.aws.services.dynamodb.ExpressionEvaluator.Token;
import io.floci.aws.services.dynamodb.ExpressionEvaluator.TokenType;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

final class DynamoDbItemUpdate {

    private record Target(List<Object> path, JsonNode container, List<ObjectNode> maps) {

        boolean isValid() {
            return container != null;
        }

        JsonNode value() {
            return isValid() ? member(container, path.getLast()) : null;
        }
    }

    private record Change(Target target, JsonNode value) {}

    private record ListChange(ArrayNode list, long index, JsonNode value) {}

    private final ObjectNode item;
    private final JsonNode names;
    private final JsonNode values;

    private DynamoDbItemUpdate(ObjectNode item, JsonNode names, JsonNode values) {
        this.item = item;
        this.names = names;
        this.values = values;
    }

    static List<List<Object>> apply(ObjectNode item, String expression, JsonNode names, JsonNode values,
                                    boolean itemExisted) {
        DynamoDbItemUpdate update = new DynamoDbItemUpdate(item, names, values);
        List<Action> actions = DynamoDbUpdateExpressionSyntax.actions(expression);
        List<Target> targets = new ArrayList<>(actions.size());
        for (Action action : actions) {
            targets.add(resolve(item, update.path(action.target())));
        }
        write(update.changes(actions, targets, itemExisted));
        return targets.stream().map(Target::path).toList();
    }

    static JsonNode valueAt(JsonNode item, List<Object> path) {
        return resolve(item, path).value();
    }

    private List<Change> changes(List<Action> actions, List<Target> targets, boolean itemExisted) {
        // AWS names a SET operand fault first, then an invalid path, then an ADD or DELETE fault.
        List<JsonNode> assigned = new ArrayList<>(actions.size());
        for (int i = 0; i < actions.size(); i++) {
            Action action = actions.get(i);
            assigned.add("SET".equals(action.section()) && targets.get(i).isValid()
                    ? evaluate(action.value()) : null);
        }
        // AWS ignores an invalid path when a key with no item only gets REMOVE and DELETE actions.
        boolean invalidPathIgnored = !itemExisted && actions.stream()
                .allMatch(action -> "REMOVE".equals(action.section()) || "DELETE".equals(action.section()));
        if (!invalidPathIgnored && !targets.stream().allMatch(Target::isValid)) {
            throw UpdateOperandException.invalidPath();
        }
        List<Change> changes = new ArrayList<>(actions.size());
        for (int i = 0; i < actions.size(); i++) {
            Action action = actions.get(i);
            Target target = targets.get(i);
            if (!target.isValid()) {
                continue;
            }
            switch (action.section()) {
                case "SET" -> {
                    if (assigned.get(i) != null) {
                        changes.add(new Change(target, assigned.get(i).deepCopy()));
                    }
                }
                case "REMOVE" -> changes.add(new Change(target, null));
                case "ADD" -> {
                    JsonNode operand = evaluate(action.value());
                    if (operand != null) {
                        changes.add(new Change(target, add(target.value(), operand).deepCopy()));
                    }
                }
                case "DELETE" -> {
                    JsonNode operand = evaluate(action.value());
                    JsonNode existing = target.value();
                    if (operand != null && existing != null) {
                        JsonNode remaining = delete(existing, operand);
                        changes.add(new Change(target, remaining == null ? null : remaining.deepCopy()));
                    }
                }
                default -> throw new IllegalStateException("Unknown update section: " + action.section());
            }
        }
        return changes;
    }

    // Every list index names an element of the list as it was, so removals and appends come last.
    private static void write(List<Change> changes) {
        List<ListChange> removals = new ArrayList<>();
        List<ListChange> appends = new ArrayList<>();
        for (Change change : changes) {
            Object last = change.target().path().getLast();
            JsonNode value = change.value();
            if (last instanceof Long index) {
                ArrayNode list = (ArrayNode) change.target().container();
                if (index >= list.size()) {
                    if (value != null) {
                        appends.add(new ListChange(list, index, value));
                    }
                } else if (value != null) {
                    list.set(index.intValue(), value);
                } else {
                    removals.add(new ListChange(list, index, null));
                }
            } else {
                ObjectNode map = (ObjectNode) change.target().container();
                if (value != null) {
                    map.set((String) last, value);
                } else {
                    map.remove((String) last);
                }
            }
        }
        removals.sort(Comparator.comparingLong(ListChange::index).reversed());
        for (ListChange removal : removals) {
            removal.list().remove((int) removal.index());
        }
        appends.sort(Comparator.comparingLong(ListChange::index));
        for (ListChange append : appends) {
            append.list().add(append.value());
        }
        for (Change change : changes) {
            change.target().maps().forEach(DynamoDbMapOrder::sortKeys);
        }
    }

    private List<Object> path(PathOperand operand) {
        List<Object> path = new ArrayList<>(operand.elements().size());
        for (Token element : operand.elements()) {
            if (element.type() == TokenType.NUMBER) {
                path.add(DynamoDbUpdateExpressionSyntax.listIndex(element));
            } else {
                path.add(ExpressionEvaluator.resolveAttributeName(element.value(), names));
            }
        }
        return path;
    }

    private static Target resolve(JsonNode item, List<Object> path) {
        List<ObjectNode> maps = new ArrayList<>();
        JsonNode container = item;
        for (int i = 0; i + 1 < path.size(); i++) {
            JsonNode child = member(container, path.get(i));
            container = child == null ? null : child.get(path.get(i + 1) instanceof Long ? "L" : "M");
            if (container == null) {
                return new Target(path, null, List.of());
            }
            if (container instanceof ObjectNode map) {
                maps.add(map);
            }
        }
        return new Target(path, container, maps);
    }

    private static JsonNode member(JsonNode container, Object element) {
        if (element instanceof Long index) {
            return index < container.size() ? container.get(index.intValue()) : null;
        }
        return container.get((String) element);
    }

    private JsonNode evaluate(Operand operand) {
        return switch (operand) {
            case ValueOperand value -> values == null ? null : values.get(value.placeholder().value());
            case PathOperand path -> {
                JsonNode found = valueAt(item, path(path));
                if (found == null) {
                    throw UpdateOperandException.absentAttribute();
                }
                yield found;
            }
            case Group group -> evaluate(group.inner());
            case Sum sum -> sum(sum);
            case Equality equality -> equality(equality);
            case Call call -> call(call);
        };
    }

    // A comparison with an attribute the item lacks is false, even with another such attribute.
    private JsonNode equality(Equality equality) {
        JsonNode left = compared(equality.left());
        JsonNode right = compared(equality.right());
        return JsonNodeFactory.instance.objectNode().put("BOOL",
                left != null && right != null && ExpressionEvaluator.attributeValuesEqual(left, right));
    }

    private JsonNode compared(Operand operand) {
        return operand instanceof PathOperand path ? valueAt(item, path(path)) : evaluate(operand);
    }

    private JsonNode typed(Operand operand, String type) {
        JsonNode value = evaluate(operand);
        if (value == null || !value.has(type)) {
            throw UpdateOperandException.incorrectType();
        }
        return value;
    }

    private JsonNode sum(Sum sum) {
        JsonNode leftValue = typed(sum.left(), "N");
        JsonNode rightValue = typed(sum.right(), "N");
        try {
            BigDecimal left = new BigDecimal(JsonNodes.asText(leftValue.get("N")));
            BigDecimal right = new BigDecimal(JsonNodes.asText(rightValue.get("N")));
            BigDecimal result = "+".equals(sum.sign().value()) ? left.add(right) : left.subtract(right);
            DynamoDbNumberUtils.checkArithmeticResult(result);
            return JsonNodeFactory.instance.objectNode().put("N", result.toPlainString());
        } catch (NumberFormatException ignored) {
            // The request's text is not a number, which the refusal below reports.
            throw new AwsException("ValidationException",
                    "The parameter cannot be converted to a numeric value", 400);
        }
    }

    private JsonNode call(Call call) {
        List<Operand> arguments = call.arguments();
        if (arguments.size() == 2 && "if_not_exists".equals(call.function().value())) {
            Operand checked = arguments.getFirst();
            while (checked instanceof Group group) {
                checked = group.inner();
            }
            if (checked instanceof PathOperand path) {
                JsonNode fallback = evaluate(arguments.getLast());
                JsonNode found = valueAt(item, path(path));
                return found != null ? found : fallback;
            }
        }
        if (arguments.size() == 2 && "list_append".equals(call.function().value())) {
            JsonNode first = typed(arguments.getFirst(), "L");
            JsonNode second = typed(arguments.getLast(), "L");
            ObjectNode result = JsonNodeFactory.instance.objectNode();
            ArrayNode merged = result.putArray("L");
            first.get("L").forEach(merged::add);
            second.get("L").forEach(merged::add);
            return result;
        }
        throw UpdateOperandException.absentAttribute();
    }

    private static JsonNode add(JsonNode existingValue, JsonNode addValue) {
        requireSameTypeAsOperand(existingValue, addValue, List.of("N", "SS", "NS", "BS"));
        if (existingValue == null) {
            return addValue;
        }
        if (addValue.has("N")) {
            try {
                BigDecimal sum = new BigDecimal(JsonNodes.asText(existingValue.get("N")))
                        .add(new BigDecimal(JsonNodes.asText(addValue.get("N"))));
                DynamoDbNumberUtils.checkArithmeticResult(sum);
                return JsonNodeFactory.instance.objectNode().put("N", sum.toPlainString());
            } catch (NumberFormatException ignored) {
                // Text that is not a number is stored as given, and the item's number check refuses it.
                return addValue;
            }
        }
        for (String setType : List.of("SS", "NS", "BS")) {
            if (addValue.has(setType)) {
                Set<String> combined = new LinkedHashSet<>();
                existingValue.get(setType).forEach(member -> combined.add(setMemberKey(setType, member)));
                addValue.get(setType).forEach(member -> combined.add(setMemberKey(setType, member)));
                return set(setType, combined);
            }
        }
        return addValue;
    }

    private static JsonNode delete(JsonNode existingValue, JsonNode deleteValue) {
        requireSameTypeAsOperand(existingValue, deleteValue, List.of("SS", "NS", "BS"));
        for (String setType : List.of("SS", "NS", "BS")) {
            if (deleteValue.has(setType)) {
                Set<String> toRemove = new LinkedHashSet<>();
                deleteValue.get(setType).forEach(member -> toRemove.add(setMemberKey(setType, member)));
                List<String> remaining = new ArrayList<>();
                existingValue.get(setType).forEach(member -> {
                    String key = setMemberKey(setType, member);
                    if (!toRemove.contains(key)) {
                        remaining.add(key);
                    }
                });
                return remaining.isEmpty() ? null : set(setType, remaining);
            }
        }
        return existingValue;
    }

    private static ObjectNode set(String setType, Iterable<String> members) {
        ObjectNode result = JsonNodeFactory.instance.objectNode();
        ArrayNode array = result.putArray(setType);
        members.forEach(array::add);
        return result;
    }

    private static void requireSameTypeAsOperand(JsonNode existingValue, JsonNode operand, List<String> types) {
        for (String type : types) {
            if (operand.has(type) && existingValue != null && !existingValue.has(type)) {
                throw UpdateOperandException.incorrectType();
            }
        }
    }

    /** Set members compare as text, except number-set members, which compare by numeric value. */
    static String setMemberKey(String setType, JsonNode member) {
        return "NS".equals(setType)
                ? DynamoDbNumberUtils.validateAndNormalize(JsonNodes.asText(member))
                : JsonNodes.asText(member);
    }
}
