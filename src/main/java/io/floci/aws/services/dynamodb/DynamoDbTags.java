package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** The checks DynamoDB makes on the tags a TagResource, an UntagResource or a CreateTable names. */
final class DynamoDbTags {

    private static final int MAX_TAGS = 50;
    private static final int MAX_TAG_SET_BYTES = 10240;
    private static final String TOO_MANY_TAGS = "Number of Tags exceed the current limit for the provided ResourceArn";
    private static final int MAX_KEY_LENGTH = 128;
    private static final int MAX_VALUE_LENGTH = 256;
    private static final Pattern ALLOWED = Pattern.compile("[\\p{L}\\p{Z}\\p{N}_.:/=+\\-@]*");

    private DynamoDbTags() {
    }

    static Map<String, String> requireTagResourceTags(JsonNode tags) {
        if (!tags.isArray() || tags.isEmpty()) {
            throw invalid("Atleast one Tag needs to be provided as Input.");
        }
        return requireValidTags(tags);
    }

    static Map<String, String> requireCreateTableTags(JsonNode tags) {
        return tags.isArray() ? requireValidTags(tags) : new LinkedHashMap<>();
    }

    static List<String> requireUntagResourceKeys(JsonNode keys) {
        if (!keys.isArray() || keys.isEmpty()) {
            throw invalid("Atleast one Tag Key needs to be provided as Input.");
        }
        int counted = 0;
        for (JsonNode key : keys) {
            if (!reserved(textOrNull(key))) {
                counted++;
            }
        }
        if (counted > MAX_TAGS) {
            throw invalid(TOO_MANY_TAGS);
        }
        Set<String> valid = new LinkedHashSet<>();
        for (JsonNode node : keys) {
            String key = textOrNull(node);
            requireValidKey(key);
            if (!valid.add(key)) {
                throw invalid("Duplicate Tag Keys provided as input: Duplicate Tag Key found, Key: " + key);
            }
        }
        return new ArrayList<>(valid);
    }

    private static Map<String, String> requireValidTags(JsonNode tags) {
        Map<String, String> valid = new LinkedHashMap<>();
        for (JsonNode tag : tags) {
            if (tag.isNull()) {
                throw invalid("Tag cannot be null");
            }
            String key = textOrNull(tag.path("Key"));
            requireValidKey(key);
            String value = textOrNull(tag.path("Value"));
            if (!allowed(value, 0, MAX_VALUE_LENGTH)) {
                throw invalid("The Tag Value provided is invalid, Value: " + value);
            }
            if (valid.containsKey(key)) {
                throw invalid("Duplicate Tag Keys provided as input: Duplicate Tag Key found " + key);
            }
            valid.put(key, value);
        }
        requireWithinLimits(valid);
        return valid;
    }

    static void requireWithinLimits(Map<String, String> tags) {
        if (tags.size() > MAX_TAGS) {
            throw invalid(TOO_MANY_TAGS);
        }
        long size = 0;
        for (Map.Entry<String, String> tag : tags.entrySet()) {
            size += DynamoDbItemSize.utf8Length(tag.getKey()) + DynamoDbItemSize.utf8Length(tag.getValue());
        }
        if (size > MAX_TAG_SET_BYTES) {
            throw invalid("Tag set size " + size + " bytes is above max size limit of " + MAX_TAG_SET_BYTES + " bytes");
        }
    }

    private static void requireValidKey(String key) {
        if (!allowed(key, 1, MAX_KEY_LENGTH)) {
            throw invalid("The Tag Key provided is invalid, Key: " + key);
        }
        if (reserved(key)) {
            throw invalid("Tag Key cannot be prefixed with aws:, Key: " + key);
        }
    }

    private static boolean allowed(String text, int min, int max) {
        return text != null && min <= text.length() && text.length() <= max && ALLOWED.matcher(text).matches();
    }

    private static boolean reserved(String key) {
        return key != null && key.toLowerCase(Locale.ROOT).startsWith("aws:");
    }

    private static String textOrNull(JsonNode node) {
        return node.isNull() || node.isMissingNode() ? null : JsonNodes.asText(node);
    }

    private static AwsException invalid(String message) {
        return new AwsException("ValidationException", message, 400);
    }
}
