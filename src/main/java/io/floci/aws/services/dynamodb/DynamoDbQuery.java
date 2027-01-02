package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.function.Predicate;

/**
 * What a Query asks for: the partition, the range of sort keys in it and the read direction. It holds
 * {@code KeyConditions} or a {@code KeyConditionExpression}, already validated, and reads no items.
 */
record DynamoDbQuery(DynamoDbAccessPath accessPath, JsonNode keyConditions, String keyConditionExpression,
                     JsonNode values, JsonNode names, boolean forward) {

    ObjectNode partitionKey() {
        ObjectNode partitionKey = JsonNodeFactory.instance.objectNode();
        for (String name : accessPath.partitionKeyNames()) {
            partitionKey.set(name, keyConditionExpression != null
                    ? DynamoDbKeyConditionParser.partitionKeyEqualityAttribute(
                            keyConditionExpression, names, values, name)
                    : DynamoDbLegacyCondition.operand(keyConditions.get(name)));
        }
        return partitionKey;
    }

    /** The rows to read, all of the partition that can match, or those of them after a start key. */
    DynamoDbRange range(JsonNode exclusiveStartKey) {
        return new DynamoDbRange(accessPath, exclusiveStartKey == null ? start() : after(exclusiveStartKey),
                new DynamoDbRange.KeyEdge(partitionKey(), !forward), forward);
    }

    /** Past all rows of a table with this sort key value, however its bytes are written. An index can hold ties. */
    private DynamoDbRange.Edge after(JsonNode startKey) {
        return accessPath.isIndex() ? new DynamoDbRange.StartKeyEdge(startKey)
                : new DynamoDbRange.KeyEdge(startKey, !forward);
    }

    /** The edge to read from: the first match in read order comes next, if there is any. */
    DynamoDbRange.KeyEdge start() {
        ObjectNode key = partitionKey();
        boolean inclusive = true;
        for (String name : accessPath.sortKeyNames()) {
            DynamoDbAccessPathValidator.KeyBound bound = keyConditionExpression != null
                    ? DynamoDbAccessPathValidator.keyConditionStart(
                            keyConditionExpression, names, values, name, forward)
                    : DynamoDbLegacyCondition.start(keyConditions.get(name), forward);
            if (bound == null) {
                break;
            }
            key.set(name, bound.value());
            inclusive = bound.inclusive();
        }
        return new DynamoDbRange.KeyEdge(key, inclusive == forward);
    }

    Predicate<JsonNode> matcher() {
        if (keyConditionExpression != null) {
            ExpressionEvaluator.Expr condition = ExpressionEvaluator.parse(keyConditionExpression);
            return item -> ExpressionEvaluator.evaluate(condition, item, names, values);
        }
        return item -> keyConditions.properties().stream().allMatch(condition ->
                DynamoDbLegacyCondition.matches(item.get(condition.getKey()), condition.getValue()));
    }

    /** Whether no other item of the table can match after this key in the direction. An index can hold ties. */
    boolean endsAt(JsonNode key, boolean forward) {
        if (accessPath.isIndex()) {
            return false;
        }
        String sortKey = accessPath.sortKeyName();
        if (sortKey == null) {
            // One item in a partition, and none after it.
            return true;
        }
        JsonNode end = keyConditionExpression != null
                ? DynamoDbAccessPathValidator.keyConditionInclusiveEnd(
                        keyConditionExpression, names, values, sortKey, forward)
                : DynamoDbLegacyCondition.inclusiveEnd(keyConditions.get(sortKey), forward);
        return end != null && ExpressionEvaluator.compareAttributeValues(key.get(sortKey), end) == 0;
    }

    /** Refuses an ExclusiveStartKey that this Query can not have returned. */
    void validateStartKey(JsonNode exclusiveStartKey, TableDefinition table) {
        if (exclusiveStartKey == null || exclusiveStartKey.isNull()) {
            return;
        }
        DynamoDbAccessPathValidator.validateExclusiveStartKey(exclusiveStartKey, table, accessPath);

        if (!accessPath.isIndex() && accessPath.sortKeyName() == null) {
            throw unusableStartKey("The provided exclusive start key is invalid");
        }
        ObjectNode partitionKey = partitionKey();
        boolean inPartition = accessPath.partitionKeyNames().stream().allMatch(name ->
                ExpressionEvaluator.compareAttributeValues(exclusiveStartKey.get(name), partitionKey.get(name)) == 0);
        if (!hasSortKeyCondition()) {
            if (!inPartition) {
                throw unusableStartKey(
                        "The provided starting key is outside query boundaries based on provided conditions");
            }
            return;
        }
        // AWS checks the sort key condition before the partition.
        ObjectNode inQueriedPartition = ((ObjectNode) exclusiveStartKey).deepCopy();
        inQueriedPartition.setAll(partitionKey);
        if (!matcher().test(inQueriedPartition)) {
            throw outsideSortKeyCondition();
        }
        boolean first = endsAt(exclusiveStartKey, !forward);
        boolean last = endsAt(exclusiveStartKey, forward);
        if (last && !first) {
            throw outsideSortKeyCondition();
        }
        if (!inPartition) {
            throw unusableStartKey("The query can return at most one row and cannot be restarted");
        }
        if (last) {
            throw unusableStartKey("The provided exclusive start key is invalid");
        }
    }

    private boolean hasSortKeyCondition() {
        return accessPath.sortKeyNames().stream().anyMatch(name -> keyConditionExpression != null
                ? DynamoDbAccessPathValidator.hasSortKeyCondition(keyConditionExpression, names, name)
                : keyConditions.has(name));
    }

    private static AwsException outsideSortKeyCondition() {
        return unusableStartKey("The provided starting key does not match the range key predicate");
    }

    private static AwsException unusableStartKey(String message) {
        return new AwsException("ValidationException", message, 400);
    }
}
