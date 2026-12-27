package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;

import java.util.Map;
import java.util.regex.Pattern;

/** The checks of ExpressionAttributeNames and ExpressionAttributeValues that DynamoDB runs before it reads an expression. */
final class DynamoDbPlaceholders {

    private static final Pattern NAME_KEY = Pattern.compile("#[A-Za-z0-9_]+");
    private static final Pattern VALUE_KEY = Pattern.compile(":[A-Za-z0-9_]+");

    private DynamoDbPlaceholders() {}

    static void requireValidNames(JsonNode names) {
        requireValidKeys(names, "ExpressionAttributeNames", NAME_KEY);
    }

    static void requireValidValueKeys(JsonNode values) {
        requireValidKeys(values, "ExpressionAttributeValues", VALUE_KEY);
    }

    static void requireNoNullName(JsonNode names) {
        if (names == null) {
            return;
        }
        for (Map.Entry<String, JsonNode> entry : names.properties()) {
            if (entry.getValue().isNull()) {
                throw emptyName("ExpressionAttributeNames", entry.getKey());
            }
        }
    }

    private static void requireValidKeys(JsonNode map, String member, Pattern pattern) {
        if (map == null || !map.isObject()) {
            return;
        }
        if (map.isEmpty()) {
            throw invalid(member + " must not be empty");
        }
        for (Map.Entry<String, JsonNode> entry : map.properties()) {
            String key = entry.getKey();
            if (key.isEmpty()) {
                throw invalid(member + " contains invalid key: The expression attribute map contains an empty key;");
            }
            if (!pattern.matcher(key).matches()) {
                throw invalid(member + " contains invalid key: Syntax error; key: \"" + key + "\"");
            }
            if (entry.getValue().isString() && JsonNodes.asText(entry.getValue()).isEmpty()) {
                throw emptyName(member, key);
            }
        }
    }

    private static AwsException emptyName(String member, String key) {
        return invalid(member + " contains invalid value: Empty attribute name for key " + key);
    }

    private static AwsException invalid(String message) {
        return new AwsException("ValidationException", message, 400);
    }
}
