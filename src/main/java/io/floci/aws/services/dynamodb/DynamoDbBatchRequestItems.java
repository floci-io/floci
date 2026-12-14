package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JacksonExceptions;
import io.floci.aws.core.common.SmithyValidationErrors;
import tools.jackson.core.JacksonException;
import tools.jackson.core.json.JsonWriteFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectWriter;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** The checks DynamoDB runs on the RequestItems map of BatchGetItem and BatchWriteItem. */
public final class DynamoDbBatchRequestItems {

    private static final List<String> TABLE_NAME_RULES =
            SmithyValidationErrors.constraintSet(3, 255, "[a-zA-Z0-9_.-]+", null);
    private static final List<String> TABLE_ARN_RULES = List.of("Valid resource name or resource arn must be given. "
            + "Valid resource arn format is " + DynamoDbTableNames.ARN_FORMAT);
    private static final List<String> KEYS_AND_ATTRIBUTES_MEMBERS = List.of("AttributesToGet", "ConsistentRead",
            "ExpressionAttributeNames", "Keys", "ProjectionExpression");
    private static final ObjectWriter ECHO_WRITER =
            JacksonConfig.jsonMapper().writer().without(JsonWriteFeature.WRITE_HEX_UPPER_CASE);

    private DynamoDbBatchRequestItems() {}

    public static void requireValid(JsonNode request, String region, boolean write) {
        JsonNode requestItems = request.get("RequestItems");
        if (requestItems == null || requestItems.isNull()) {
            throw new AwsException("ValidationException",
                    "The requestItems parameter is required for " + (write ? "BatchWriteItem" : "BatchGetItem"), 400);
        }
        if (!write) {
            requireKeys(request, requestItems);
        }
        requireValidLengths(requestItems, write);
        List<String> violations = write ? nullMemberViolations(requestItems) : new ArrayList<>();
        if (violations.isEmpty()) {
            addIfPresent(violations, tableNamesViolation(requestItems, region, write));
        }
        addIfPresent(violations, NativeDynamoDbJsonHandler.returnConsumedCapacityError(request));
        if (write) {
            addIfPresent(violations, NativeDynamoDbJsonHandler.returnItemCollectionMetricsError(request));
        }
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationException(violations);
        }
        if (write) {
            requireWriteRequests(requestItems);
        } else {
            requireKeyLists(requestItems);
        }
    }

    private static List<Map.Entry<String, JsonNode>> inAwsOrder(JsonNode requestItems) {
        Map<String, JsonNode> ordered = new HashMap<>(requestItems.size());
        for (Map.Entry<String, JsonNode> table : requestItems.properties()) {
            ordered.put(table.getKey(), table.getValue());
        }
        return new ArrayList<>(ordered.entrySet());
    }

    private static boolean isAbsent(JsonNode node) {
        return node == null || node.isNull();
    }

    private static void requireKeys(JsonNode request, JsonNode requestItems) {
        boolean nullKeys = false;
        List<String> violations = new ArrayList<>();
        for (Map.Entry<String, JsonNode> table : inAwsOrder(requestItems)) {
            JsonNode value = table.getValue();
            if (!value.isObject()) {
                continue;
            }
            String path = "requestItems." + table.getKey() + ".member.";
            JsonNode keys = value.get("Keys");
            if (isAbsent(keys)) {
                nullKeys = true;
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
        if (nullKeys) {
            addIfPresent(violations, NativeDynamoDbJsonHandler.returnConsumedCapacityError(request));
            throw SmithyValidationErrors.validationException(violations);
        }
    }

    private static List<String> nullMemberViolations(JsonNode requestItems) {
        List<String> violations = new ArrayList<>();
        for (Map.Entry<String, JsonNode> table : inAwsOrder(requestItems)) {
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
        for (Map.Entry<String, JsonNode> table : inAwsOrder(requestItems)) {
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
        for (Map.Entry<String, JsonNode> table : inAwsOrder(requestItems)) {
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

    private static void requireValidLengths(JsonNode requestItems, boolean write) {
        List<String> violations = new ArrayList<>();
        addIfPresent(violations, SmithyValidationErrors.sizeOutOfRange("RequestItems",
                requestItems.properties().size(), 1, write ? 25 : 100));
        for (Map.Entry<String, JsonNode> table : requestItems.properties()) {
            String name = table.getKey();
            String path = "RequestItems." + name;
            addIfPresent(violations, SmithyValidationErrors.sizeOutOfRange(path,
                    name.codePointCount(0, name.length()), 1, 1024));
            if (write) {
                addListSize(violations, path + ".member", table.getValue(), 25);
            } else {
                addListSize(violations, path + ".member.AttributesToGet", table.getValue().get("AttributesToGet"),
                        Integer.MAX_VALUE);
                addListSize(violations, path + ".member.Keys", table.getValue().get("Keys"), 100);
            }
        }
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationException(violations);
        }
    }

    private static String tableNamesViolation(JsonNode requestItems, String region, boolean write) {
        for (Map.Entry<String, JsonNode> table : requestItems.properties()) {
            String name = table.getKey();
            boolean arn = AwsArnUtils.looksLikeArn(name);
            boolean valid = arn
                    ? DynamoDbTableNames.isTableArn(name, region)
                    : DynamoDbTableNames.nameViolations(name).isEmpty();
            if (!valid) {
                // The first bad name picks the rules DynamoDB lists.
                return SmithyValidationErrors.Violations.QUOTED.mapKeys("requestItems", echo(requestItems, write),
                        arn ? TABLE_ARN_RULES : TABLE_NAME_RULES);
            }
        }
        return null;
    }

    // DynamoDB lists the members of a table entry by name and leaves out null and unknown ones.
    private static String echo(JsonNode requestItems, boolean write) {
        ObjectNode echo = JsonNodeFactory.instance.objectNode();
        for (Map.Entry<String, JsonNode> table : requestItems.properties()) {
            echo.set(table.getKey(), write ? writeRequestsEcho(table.getValue()) : keysAndAttributesEcho(table.getValue()));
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

    private static ArrayNode writeRequestsEcho(JsonNode writeRequests) {
        ArrayNode echo = JsonNodeFactory.instance.arrayNode();
        for (JsonNode writeRequest : writeRequests) {
            ObjectNode request = echo.addObject();
            addRequestEcho(request, writeRequest, "DeleteRequest", "Key");
            addRequestEcho(request, writeRequest, "PutRequest", "Item");
        }
        return echo;
    }

    private static void addRequestEcho(ObjectNode echo, JsonNode writeRequest, String member, String attributes) {
        JsonNode request = writeRequest.get(member);
        if (request == null || request.isNull()) {
            return;
        }
        ObjectNode requestEcho = echo.putObject(member);
        JsonNode value = request.get(attributes);
        if (value != null && !value.isNull()) {
            requestEcho.set(attributes, value);
        }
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
