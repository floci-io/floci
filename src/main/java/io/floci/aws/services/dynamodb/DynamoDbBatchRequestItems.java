package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JacksonExceptions;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.SmithyValidationErrors;
import tools.jackson.core.JacksonException;
import tools.jackson.core.json.JsonWriteFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectWriter;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Stream;

/** The checks DynamoDB runs on the RequestItems map of BatchGetItem and BatchWriteItem. */
public final class DynamoDbBatchRequestItems {

    private static final List<String> TABLE_NAME_RULES =
            SmithyValidationErrors.constraintSet(DynamoDbTableNames.MIN_NAME_LENGTH, DynamoDbTableNames.MAX_NAME_LENGTH,
                    "[a-zA-Z0-9_.-]+", null);
    private static final List<String> TABLE_ARN_RULES = List.of("Valid resource name or resource arn must be given. "
            + "Valid resource arn format is " + DynamoDbTableNames.ARN_FORMAT);
    private static final List<String> KEYS_AND_ATTRIBUTES_MEMBERS = List.of("AttributesToGet", "ConsistentRead",
            "ExpressionAttributeNames", "Keys", "ProjectionExpression");
    private static final List<String> NAME_LENGTH_RULES = List.of("Member must have length less than or equal to 1024",
            "Member must have length greater than or equal to 1");
    private static final List<String> LIST_SIZE_RULES = List.of("Member must have length less than or equal to 25",
            "Member must have length greater than or equal to 1");
    private static final List<String> ATTRIBUTE_VALUE_MEMBERS = List.of("S", "N", "B", "INT", "DECIMAL", "DOUBLE",
            "SS", "NS", "BS", "INTSET", "DECIMALSET", "DOUBLESET", "M", "L", "NULL", "BOOL");
    private static final ObjectWriter ECHO_WRITER =
            JacksonConfig.jsonMapper().writer().without(JsonWriteFeature.WRITE_HEX_UPPER_CASE);

    private DynamoDbBatchRequestItems() {}

    public static void requireValid(JsonNode request, String region, String partition, boolean write) {
        JsonNode requestItems = request.get("RequestItems");
        if (requestItems == null || requestItems.isNull()) {
            throw new AwsException("ValidationException",
                    "The requestItems parameter is required for " + (write ? "BatchWriteItem" : "BatchGetItem"), 400);
        }
        if (write) {
            requireValidWrite(request, requestItems, region, partition);
            return;
        }
        requireKeys(request, requestItems);
        requireValidLengths(requestItems);
        List<String> violations = new ArrayList<>();
        addIfPresent(violations, tableNamesViolation(requestItems, region, partition, false));
        addIfPresent(violations, NativeDynamoDbJsonHandler.returnConsumedCapacityError(request));
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationException(violations);
        }
        requireKeyLists(requestItems);
    }

    /** Refuses more keys or writes than one call takes, counted over all its tables. */
    static void requireCount(int count, int max, String operation) {
        if (count > max) {
            throw new AwsException("ValidationException",
                    "Too many items requested for the " + operation + " call", 400);
        }
    }

    private static void requireValidWrite(JsonNode request, JsonNode requestItems, String region, String partition) {
        if (requestItems.properties().isEmpty()) {
            throw new AwsException("ValidationException",
                    "The requestItems parameter is required for BatchWriteItem", 400);
        }
        Supplier<String> echo = javaEchoOf(requestItems);
        SmithyValidationErrors.Violations quoted = SmithyValidationErrors.Violations.QUOTED;
        List<String> violations = new ArrayList<>();
        if (requestItems.properties().size() > 25) {
            violations.add(quoted.constraint("requestItems", echo.get(),
                    "Member must have length less than or equal to 25"));
        }
        boolean badName = false;
        boolean badList = false;
        for (Map.Entry<String, JsonNode> table : requestItems.properties()) {
            String name = table.getKey();
            int length = name.codePointCount(0, name.length());
            badName |= length < 1 || length > 1024;
            JsonNode list = table.getValue();
            badList |= list.isArray() && (list.isEmpty() || list.size() > 25);
        }
        if (badName) {
            violations.add(quoted.mapKeys("requestItems", echo.get(), NAME_LENGTH_RULES));
        }
        if (badList) {
            violations.add(quoted.mapValues("requestItems", echo.get(), LIST_SIZE_RULES));
        }
        violations.addAll(nullMemberViolations(requestItems));
        addIfPresent(violations, NativeDynamoDbJsonHandler.returnConsumedCapacityError(request));
        addIfPresent(violations, NativeDynamoDbJsonHandler.returnItemCollectionMetricsError(request));
        if (violations.isEmpty()) {
            addIfPresent(violations, tableNamesViolation(requestItems, region, partition, true));
        }
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationException(violations);
        }
        requireWriteRequests(requestItems);
    }

    private static Supplier<String> javaEchoOf(JsonNode requestItems) {
        String[] cached = new String[1];
        return () -> {
            if (cached[0] == null) {
                StringBuilder text = new StringBuilder();
                appendRequestItems(text, requestItems);
                cached[0] = text.toString();
            }
            return cached[0];
        };
    }

    private static boolean isAbsent(JsonNode node) {
        return node == null || node.isNull();
    }

    static Stream<JsonNode> keyValues(JsonNode requestItems) {
        return requestItems.valueStream().flatMap(table -> table.path("Keys").valueStream())
                .flatMap(JsonNode::valueStream);
    }

    static boolean readsByOlderValidator(JsonNode requestItems) {
        return keyValues(requestItems).anyMatch(DynamoDbAttributeValueValidator::needsOlderValidator);
    }

    private static void requireKeys(JsonNode request, JsonNode requestItems) {
        boolean older = readsByOlderValidator(requestItems);
        List<String> violations = new ArrayList<>();
        for (Map.Entry<String, JsonNode> table : NativeDynamoDbJsonHandler.inReadOrder(requestItems).entrySet()) {
            JsonNode value = table.getValue();
            if (!value.isObject()) {
                continue;
            }
            String path = "requestItems." + table.getKey() + ".member.";
            JsonNode keys = value.get("Keys");
            if (isAbsent(keys)) {
                older = true;
                violations.add(SmithyValidationErrors.notNull(path + "keys"));
            } else if (keys.isArray() && (keys.isEmpty() || keys.size() > 100)) {
                String echo = keys.isEmpty() ? "[]" : ECHO_WRITER.writeValueAsString(keys);
                violations.add(SmithyValidationErrors.Violations.QUOTED.sizeOutOfRange(path + "keys", echo,
                        keys.size(), 1, 100));
            }
            JsonNode attributes = value.get("AttributesToGet");
            if (attributes != null && attributes.isArray() && attributes.isEmpty()) {
                addIfPresent(violations, SmithyValidationErrors.Violations.QUOTED.sizeOutOfRange(
                        path + "attributesToGet", "[]", 0, 1, Integer.MAX_VALUE));
            }
        }
        if (older) {
            addIfPresent(violations, NativeDynamoDbJsonHandler.returnConsumedCapacityError(request));
            if (!violations.isEmpty()) {
                throw SmithyValidationErrors.validationException(violations);
            }
        }
    }

    static boolean holdsNullWrites(JsonNode requestItems) {
        for (Map.Entry<String, JsonNode> table : requestItems.properties()) {
            if (table.getValue().isNull()) {
                return true;
            }
            for (JsonNode writeRequest : table.getValue()) {
                if (writeRequest.isNull()) {
                    return true;
                }
            }
        }
        return !nullMemberViolations(requestItems).isEmpty();
    }

    private static List<String> nullMemberViolations(JsonNode requestItems) {
        List<String> violations = new ArrayList<>();
        for (Map.Entry<String, JsonNode> table : NativeDynamoDbJsonHandler.inReadOrder(requestItems).entrySet()) {
            if (!table.getValue().isArray()) {
                continue;
            }
            int n = 0;
            for (JsonNode writeRequest : table.getValue()) {
                n++;
                if (!writeRequest.isObject()) {
                    continue;
                }
                String path = "requestItems." + table.getKey() + ".member." + n + ".member.";
                JsonNode put = writeRequest.get("PutRequest");
                if (put != null && put.isObject() && isAbsent(put.get("Item"))) {
                    violations.add(SmithyValidationErrors.notNull(path + "putRequest.item"));
                }
                JsonNode delete = writeRequest.get("DeleteRequest");
                if (delete != null && delete.isObject() && isAbsent(delete.get("Key"))) {
                    violations.add(SmithyValidationErrors.notNull(path + "deleteRequest.key"));
                }
            }
        }
        return violations;
    }

    private static void requireKeyLists(JsonNode requestItems) {
        for (Map.Entry<String, JsonNode> table : NativeDynamoDbJsonHandler.inReadOrder(requestItems).entrySet()) {
            String name = table.getKey();
            JsonNode value = table.getValue();
            if (value.isNull()) {
                throw new AwsException("ValidationException", "The list of keys in RequestItems for BatchGetItem "
                        + "is required: " + name + " has empty list", 400);
            }
            JsonNode keys = value.get("Keys");
            if (keys != null && keys.isArray()) {
                for (JsonNode key : keys) {
                    if (key.isNull()) {
                        throw new AwsException("ValidationException", "The list of keys in RequestItems for "
                                + "BatchGetItem may not contain null or empty values: " + name
                                + " has one or more empty keys", 400);
                    }
                }
            }
        }
    }

    private static void requireWriteRequests(JsonNode requestItems) {
        for (Map.Entry<String, JsonNode> table : NativeDynamoDbJsonHandler.inReadOrder(requestItems).entrySet()) {
            JsonNode value = table.getValue();
            if (value.isNull()) {
                throw new AwsException("ValidationException",
                        "The batch write request list for a table cannot be null or empty: " + table.getKey(), 400);
            }
            for (JsonNode writeRequest : value) {
                if (writeRequest.isNull()) {
                    throw new AwsException("ValidationException",
                            "The batch write request list for a table cannot be null or empty", 400);
                }
                int set = (isAbsent(writeRequest.get("PutRequest")) ? 0 : 1)
                        + (isAbsent(writeRequest.get("DeleteRequest")) ? 0 : 1);
                if (set != 1) {
                    throw new AwsException("ValidationException", "Supplied AttributeValue has more than one "
                            + "datatypes set, must contain exactly one of the supported datatypes", 400);
                }
            }
        }
    }

    private static void requireValidLengths(JsonNode requestItems) {
        List<String> violations = new ArrayList<>();
        addIfPresent(violations, SmithyValidationErrors.sizeOutOfRange("RequestItems",
                requestItems.properties().size(), 1, 100));
        for (Map.Entry<String, JsonNode> table : requestItems.properties()) {
            String name = table.getKey();
            String path = "RequestItems." + name;
            addIfPresent(violations, SmithyValidationErrors.sizeOutOfRange(path,
                    name.codePointCount(0, name.length()), 1, 1024));
            addListSize(violations, path + ".member.AttributesToGet", table.getValue().get("AttributesToGet"),
                    Integer.MAX_VALUE);
            addListSize(violations, path + ".member.Keys", table.getValue().get("Keys"), 100);
        }
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationException(violations);
        }
    }

    private static String tableNamesViolation(JsonNode requestItems, String region, String partition, boolean write) {
        for (Map.Entry<String, JsonNode> table : requestItems.properties()) {
            String name = table.getKey();
            boolean arn = AwsArnUtils.looksLikeArn(name);
            boolean valid = arn
                    ? DynamoDbTableNames.isTableArn(name, region, partition)
                    : DynamoDbTableNames.nameViolations(name).isEmpty();
            if (!valid) {
                // The first bad name picks the rules DynamoDB lists.
                return SmithyValidationErrors.Violations.QUOTED.mapKeys("requestItems",
                        write ? javaEchoOf(requestItems).get() : echo(requestItems),
                        arn ? TABLE_ARN_RULES : TABLE_NAME_RULES);
            }
        }
        return null;
    }

    // DynamoDB lists the members of a table entry by name and leaves out null and unknown ones.
    private static String echo(JsonNode requestItems) {
        ObjectNode echo = JsonNodeFactory.instance.objectNode();
        for (Map.Entry<String, JsonNode> table : requestItems.properties()) {
            echo.set(table.getKey(), keysAndAttributesEcho(table.getValue()));
        }
        try {
            return ECHO_WRITER.writeValueAsString(echo);
        } catch (JacksonException e) {
            throw new UncheckedIOException(JacksonExceptions.asIOException(e));
        }
    }

    private static ObjectNode keysAndAttributesEcho(JsonNode tableRequest) {
        ObjectNode echo = JsonNodeFactory.instance.objectNode();
        for (String member : KEYS_AND_ATTRIBUTES_MEMBERS) {
            JsonNode value = tableRequest.get(member);
            if (value != null && !value.isNull()) {
                echo.set(member, value);
            }
        }
        return echo;
    }

    private static void appendRequestItems(StringBuilder text, JsonNode requestItems) {
        text.append('{');
        boolean first = true;
        for (Map.Entry<String, JsonNode> table : NativeDynamoDbJsonHandler.inReadOrder(requestItems).entrySet()) {
            if (!first) {
                text.append(", ");
            }
            first = false;
            text.append(table.getKey()).append('=');
            appendWriteRequests(text, table.getValue());
        }
        text.append('}');
    }

    private static void appendWriteRequests(StringBuilder text, JsonNode list) {
        if (!list.isArray()) {
            text.append("null");
            return;
        }
        text.append('[');
        boolean first = true;
        for (JsonNode writeRequest : list) {
            if (!first) {
                text.append(", ");
            }
            first = false;
            if (writeRequest.isNull()) {
                text.append("null");
                continue;
            }
            text.append("WriteRequest(putRequest=");
            appendRequest(text, writeRequest.get("PutRequest"), "PutRequest", "item", "Item");
            text.append(", deleteRequest=");
            appendRequest(text, writeRequest.get("DeleteRequest"), "DeleteRequest", "key", "Key");
            text.append(')');
        }
        text.append(']');
    }

    private static void appendRequest(StringBuilder text, JsonNode request, String type, String field, String member) {
        if (isAbsent(request)) {
            text.append("null");
            return;
        }
        text.append(type).append('(').append(field).append('=');
        appendAttributeMap(text, request.get(member));
        text.append(", workloadProfileName=");
        appendRaw(text, request.get("WorkloadProfileName"));
        text.append(')');
    }

    private static void appendRaw(StringBuilder text, JsonNode value) {
        text.append(isAbsent(value) ? "null" : JsonNodes.asText(value));
    }

    private static void appendAttributeMap(StringBuilder text, JsonNode map) {
        if (isAbsent(map) || !map.isObject()) {
            text.append("null");
            return;
        }
        text.append('{');
        boolean first = true;
        for (Map.Entry<String, JsonNode> attribute : NativeDynamoDbJsonHandler.inReadOrder(map).entrySet()) {
            if (!first) {
                text.append(", ");
            }
            first = false;
            text.append(attribute.getKey()).append('=');
            appendAttributeValue(text, attribute.getValue());
        }
        text.append('}');
    }

    private static void appendAttributeValue(StringBuilder text, JsonNode value) {
        if (value.isNull()) {
            text.append("null");
            return;
        }
        text.append("AttributeValue(");
        boolean first = true;
        for (String name : ATTRIBUTE_VALUE_MEMBERS) {
            if (!first) {
                text.append(", ");
            }
            first = false;
            text.append(Character.toLowerCase(name.charAt(0))).append(name, 1, name.length()).append('=');
            JsonNode member = value.get(name);
            if (isAbsent(member)) {
                text.append("null");
                continue;
            }
            switch (name) {
                case "B" -> appendBuffer(text, member);
                case "SS", "NS" -> appendList(text, member, false);
                case "BS" -> appendList(text, member, true);
                case "M" -> appendAttributeMap(text, member);
                case "L" -> appendAttributeList(text, member);
                case "NULL", "BOOL" -> text.append(member.isBoolean() ? member.booleanValue()
                        : Boolean.parseBoolean(JsonNodes.asText(member)));
                default -> text.append(JsonNodes.asText(member));
            }
        }
        text.append(')');
    }

    private static void appendBuffer(StringBuilder text, JsonNode member) {
        String encoded = JsonNodes.asText(member);
        int significant = 0;
        for (int i = 0; i < encoded.length(); i++) {
            if (encoded.charAt(i) != '=') {
                significant++;
            }
        }
        int bytes = significant * 6 / 8;
        text.append("java.nio.HeapByteBuffer[pos=0 lim=").append(bytes).append(" cap=").append(bytes).append(']');
    }

    private static void appendList(StringBuilder text, JsonNode list, boolean buffers) {
        text.append('[');
        boolean first = true;
        for (JsonNode element : list) {
            if (!first) {
                text.append(", ");
            }
            first = false;
            if (buffers) {
                appendBuffer(text, element);
            } else {
                text.append(JsonNodes.asText(element));
            }
        }
        text.append(']');
    }

    private static void appendAttributeList(StringBuilder text, JsonNode list) {
        text.append('[');
        boolean first = true;
        for (JsonNode element : list) {
            if (!first) {
                text.append(", ");
            }
            first = false;
            appendAttributeValue(text, element);
        }
        text.append(']');
    }

    private static void addListSize(List<String> violations, String path, JsonNode list, int max) {
        if (list != null && list.isArray()) {
            addIfPresent(violations, SmithyValidationErrors.sizeOutOfRange(path, list.size(), 1, max));
        }
    }

    private static void addIfPresent(List<String> violations, String violation) {
        if (violation != null) {
            violations.add(violation);
        }
    }
}
