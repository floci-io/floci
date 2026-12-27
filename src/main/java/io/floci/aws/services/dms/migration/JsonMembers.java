package io.floci.aws.services.dms.migration;

import tools.jackson.databind.JsonNode;

/**
 * Reads optional members of the JSON documents a replication task carries, {@code TableMappings} and
 * {@code ReplicationTaskSettings}, with one wording for what is wrong. {@code owner} names where the member is, such
 * as {@code FullLoadSettings} or a rule's label, at the start of each message.
 */
final class JsonMembers {

    private JsonMembers() {
    }

    /** The string value of {@code member}, or {@code null} when it is absent or JSON {@code null}. */
    static String optionalText(JsonNode node, String member, String owner) {
        JsonNode value = node.get(member);
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isString()) {
            throw new IllegalArgumentException(owner + " has a " + member + " that is not a string.");
        }
        return value.stringValue(null);
    }

    /** The string value of {@code member}, which must be present and not empty. */
    static String requiredText(JsonNode node, String member, String owner) {
        String value = optionalText(node, member, owner);
        if (value == null || value.isEmpty()) {
            throw new IllegalArgumentException(owner + " must have a " + member + ".");
        }
        return value;
    }

    /**
     * The whole number in {@code member}, written as a JSON number or as a string of digits, as DMS documents often
     * quote their numbers; {@code defaultValue} when it is absent or JSON {@code null}.
     */
    static int boundedInt(JsonNode node, String member, int defaultValue, int min, int max, String owner) {
        JsonNode value = node.get(member);
        if (value == null || value.isNull()) {
            return defaultValue;
        }
        long number;
        if (value.isIntegralNumber() && value.canConvertToLong()) {
            number = value.longValue();
        } else if (value.isString() && value.stringValue("").matches("-?\\d{1,10}")) {
            number = Long.parseLong(value.stringValue(""));
        } else {
            throw new IllegalArgumentException(owner + " has a " + member + " that is not a whole number.");
        }
        if (number < min || number > max) {
            throw new IllegalArgumentException(owner + " has a " + member + " outside " + min + " to " + max + ".");
        }
        return (int) number;
    }

    /** The JSON boolean in {@code member}; {@code defaultValue} when it is absent or JSON {@code null}. */
    static boolean optionalBoolean(JsonNode node, String member, boolean defaultValue, String owner) {
        JsonNode value = node.get(member);
        if (value == null || value.isNull()) {
            return defaultValue;
        }
        if (!value.isBoolean()) {
            throw new IllegalArgumentException(owner + " has a " + member + " that is not a boolean.");
        }
        return value.booleanValue();
    }

    /** {@code member} as an object, or {@code null} when it is absent or JSON {@code null}. */
    static JsonNode optionalObject(JsonNode node, String member, String owner) {
        JsonNode value = node.get(member);
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isObject()) {
            throw new IllegalArgumentException(owner + " has a " + member + " that is not an object.");
        }
        return value;
    }
}
