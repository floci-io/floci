package io.floci.aws.core.common;

import tools.jackson.databind.JsonNode;

import java.util.Locale;

/** The boolean a JSON string names, as AWS's JSON protocol deserializers read one. */
public final class JsonBooleanCoercion {

    private JsonBooleanCoercion() {
    }

    /**
     * The boolean {@code value} names, in any case and untrimmed: {@code true}, {@code yes}, {@code y},
     * {@code t} or {@code 1}, and {@code false}, {@code no}, {@code n}, {@code f} or {@code 0}, as SES v2's
     * and KMS's deserializers read a string (measured on AWS). Any other string is refused with the
     * deserializer's {@code SerializationException}. Callers read the member's other JSON types themselves,
     * each service's deserializer answering them in its own way.
     */
    public static boolean fromString(String value) {
        Boolean named = named(value);
        if (named == null) {
            throw new AwsException("SerializationException", "STRING_VALUE can not be converted to an Boolean", 400);
        }
        return named;
    }

    /** The boolean {@code value} names as {@link #fromString} reads it, or null for a string it refuses. */
    public static Boolean named(String value) {
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "true", "yes", "y", "t", "1" -> Boolean.TRUE;
            case "false", "no", "n", "f", "0" -> Boolean.FALSE;
            default -> null;
        };
    }

    /**
     * The boolean {@code node} deserializes to as {@link #fromJson} reads it, or null where it refuses the value: a
     * number, list, object or a string it names no boolean by. A JSON null or a missing member is null too.
     */
    public static Boolean deserialized(JsonNode node) {
        if (node.isBoolean()) {
            return node.booleanValue();
        }
        return node.isString() ? named(node.stringValue(null)) : null;
    }

    /**
     * The boolean member {@code node} holds once a request check has passed it ({@link RequestShapeCheck}), read as
     * {@link #deserialized} reads it and so as IAM reads its condition key: a JSON boolean, or {@code true} or
     * {@code false} in any case. False when it is absent or null.
     */
    public static boolean checked(JsonNode node) {
        return Boolean.TRUE.equals(deserialized(node));
    }

    /**
     * The boolean member {@code node} holds, false when it is absent or null, as KMS's and Kinesis's deserializers
     * read one (measured on AWS): a JSON boolean, or a string as {@link #fromString} reads it. A number, list or
     * object is refused with the deserializer's {@code SerializationException}; the services word a decimal
     * differently, so the caller gives that message.
     */
    public static boolean fromJson(JsonNode node, String decimalMessage) {
        if (node.isMissingNode() || node.isNull()) {
            return false;
        }
        if (node.isBoolean()) {
            return node.booleanValue();
        }
        if (node.isString()) {
            return fromString(node.stringValue(null));
        }
        String message = node.isIntegralNumber() ? "NUMBER_VALUE can not be converted to a Boolean"
                : node.isNumber() ? decimalMessage
                : node.isArray() ? "Start of list found where not expected"
                : "Start of structure or map found where not expected.";
        throw new AwsException("SerializationException", message, 400);
    }
}
