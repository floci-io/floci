package io.floci.aws.services.eventbridgev2;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.eventbridgev2.EventBridgeV2Delivery.DeliveryFailureException;
import io.floci.aws.services.eventbridgev2.EventBridgeV2Delivery.Failure;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The SQS request a universal target {@code aws-sdk:sqs:sendMessage} sends, read from its evaluated {@code Input} as
 * the AWS SDK for Java reads a {@code SendMessageRequest}: members in document order, and the first one that does
 * not read fails the batch.
 */
final class UniversalSqsSendMessage {

    static final String FAILURE_PREFIX = "Input evaluation failed for aws-sdk:sqs:sendMessage: ";

    private static final String MODEL = "software.amazon.awssdk.services.sqs.model.";
    private static final String REQUEST_CLASS = MODEL + "SendMessageRequest$BuilderImpl";
    private static final String ATTRIBUTE_CLASS = MODEL + "MessageAttributeValue$BuilderImpl";
    private static final String SYSTEM_ATTRIBUTE_CLASS = MODEL + "MessageSystemAttributeValue$BuilderImpl";
    private static final String REQUEST_PROPERTIES = "\"MessageDeduplicationId\", \"MessageGroupId\", "
            + "\"MessageBody\", \"DelaySeconds\", \"MessageSystemAttributes\", \"MessageAttributes\", \"QueueUrl\"";
    private static final String ATTRIBUTE_PROPERTIES = "\"BinaryValue\", \"BinaryListValues\", \"DataType\", "
            + "\"StringListValues\", \"StringValue\"";
    private static final List<String> STRING_MEMBERS = List.of("QueueUrl", "MessageBody", "MessageGroupId",
            "MessageDeduplicationId");
    private static final Set<String> ATTRIBUTE_MEMBERS = Set.of("BinaryValue", "BinaryListValues", "DataType",
            "StringListValues", "StringValue");
    private static final List<String> REQUIRED = List.of("QueueUrl", "MessageBody");

    private UniversalSqsSendMessage() {
    }

    /** The request {@code input} gives, which is empty when {@code input} is not an object. */
    static ObjectNode request(JsonNode input) {
        ObjectNode request = JsonNodeFactory.instance.objectNode();
        if (input.isObject()) {
            for (Map.Entry<String, JsonNode> member : input.properties()) {
                readMember(member.getKey(), member.getValue(), request);
            }
        }
        List<String> missing = new ArrayList<>();
        for (String name : REQUIRED) {
            if (!request.hasNonNull(name)) {
                missing.add(name);
            }
        }
        if (!missing.isEmpty()) {
            throw failure("Request is missing required field(s) for aws-sdk:sqs:sendMessage: "
                    + String.join(", ", missing), null);
        }
        return request;
    }

    private static void readMember(String name, JsonNode value, ObjectNode request) {
        String chain = REQUEST_CLASS + "[\"" + name + "\"]";
        if (STRING_MEMBERS.contains(name)) {
            requireString(name, value, chain);
            setUnlessNull(request, name, value);
        } else if ("DelaySeconds".equals(name)) {
            if (!value.isNull() && !value.isIntegralNumber()) {
                throw failure("The value for the field 'DelaySeconds' must be an INTEGER", chain);
            }
            if (value.isIntegralNumber() && !JsonNodes.canConvertToInt(value)) {
                throw failure("Numeric value (" + value + ") out of range of int (" + Integer.MIN_VALUE + " - "
                        + Integer.MAX_VALUE + ")", chain);
            }
            setUnlessNull(request, name, value);
        } else if ("MessageAttributes".equals(name) || "MessageSystemAttributes".equals(name)) {
            setUnlessNull(request, name, readAttributes(name, value, chain));
        } else {
            throw failure("Unrecognized field \"" + name + "\" (class " + REQUEST_CLASS + "), not marked as "
                    + "ignorable (7 known properties: " + REQUEST_PROPERTIES + ")", chain);
        }
    }

    private static void setUnlessNull(ObjectNode request, String name, JsonNode value) {
        if (!value.isNull()) {
            request.set(name, value);
        }
    }

    private static void requireString(String name, JsonNode value, String chain) {
        if (!value.isNull() && !value.isString()) {
            throw failure("The value for the field '" + name + "' must be a STRING", chain);
        }
    }

    private static JsonNode readAttributes(String name, JsonNode value, String chain) {
        if (value.isNull()) {
            return value;
        }
        if (value.isString()) {
            throw failure("Cannot construct instance of `java.util.LinkedHashMap` (although at least one Creator "
                    + "exists): no String-argument constructor/factory method to deserialize from String value ('"
                    + value.stringValue(null) + "')", chain);
        }
        if (!value.isObject()) {
            throw failure("The value for the field '" + name + "' must be an OBJECT but was " + token(value), chain);
        }
        String valueClass = "MessageAttributes".equals(name) ? ATTRIBUTE_CLASS : SYSTEM_ATTRIBUTE_CLASS;
        ObjectNode attributes = JsonNodeFactory.instance.objectNode();
        for (Map.Entry<String, JsonNode> attribute : value.properties()) {
            String attributeChain = chain + "->java.util.LinkedHashMap[\"" + attribute.getKey() + "\"]";
            if (!attribute.getValue().isNull()) {
                attributes.set(attribute.getKey(), readAttribute(attribute.getValue(), valueClass, attributeChain));
            }
        }
        return attributes;
    }

    private static JsonNode readAttribute(JsonNode value, String valueClass, String chain) {
        if (!value.isObject()) {
            throw failure(notAnObject(value, valueClass), chain);
        }
        ObjectNode attribute = JsonNodeFactory.instance.objectNode();
        for (Map.Entry<String, JsonNode> member : value.properties()) {
            String name = member.getKey();
            String memberChain = chain + "->" + valueClass + "[\"" + name + "\"]";
            JsonNode memberValue = member.getValue();
            if (!ATTRIBUTE_MEMBERS.contains(name)) {
                throw failure("Unrecognized field \"" + name + "\" (class " + valueClass + "), not marked as "
                        + "ignorable (5 known properties: " + ATTRIBUTE_PROPERTIES + ")", memberChain);
            }
            if ("StringValue".equals(name) || "DataType".equals(name) || "BinaryValue".equals(name)) {
                requireString(name, memberValue, memberChain);
            } else {
                requireList(name, memberValue, memberChain);
            }
            if ("BinaryValue".equals(name) && memberValue.isString()) {
                memberValue = JsonNodeFactory.instance.stringNode(Base64.getEncoder()
                        .encodeToString(memberValue.stringValue(null).getBytes(StandardCharsets.UTF_8)));
            }
            if (!memberValue.isNull()) {
                attribute.set(name, memberValue);
            }
        }
        return attribute;
    }

    private static void requireList(String name, JsonNode value, String chain) {
        if (value.isNull()) {
            return;
        }
        boolean binary = "BinaryListValues".equals(name);
        String listClass = "java.util.ArrayList<" + (binary ? "java.nio.ByteBuffer" : "java.lang.String") + ">";
        if (value.isString() && !binary) {
            throw failure("Cannot construct instance of `java.util.ArrayList` (although at least one Creator exists): "
                    + "no String-argument constructor/factory method to deserialize from String value ('"
                    + value.stringValue(null) + "')", chain);
        }
        if (!value.isArray()) {
            throw failure("Cannot deserialize value of type `" + listClass + "` from " + shape(value) + " value (token "
                    + "`JsonToken." + token(value) + "`)", chain);
        }
        for (int i = 0; i < value.size(); i++) {
            JsonNode element = value.get(i);
            if (!element.isNull() && !element.isString()) {
                throw failure("The value for the field 'null' must be a STRING", chain + "->java.util.ArrayList[" + i
                        + "]");
            }
        }
        for (JsonNode element : value) {
            if (binary && element.isNull()) {
                throw failure("byteBuffer must not be null.", chain);
            }
        }
    }

    private static String shape(JsonNode value) {
        return switch (token(value)) {
            case "VALUE_STRING" -> "String";
            case "VALUE_NUMBER_INT" -> "Integer";
            case "VALUE_NUMBER_FLOAT" -> "Floating-point";
            case "START_OBJECT" -> "Object";
            default -> "Boolean";
        };
    }

    private static String notAnObject(JsonNode value, String valueClass) {
        String type = "`" + valueClass + "`";
        return switch (token(value)) {
            case "VALUE_STRING" -> "Cannot construct instance of " + type + " (although at least one Creator "
                    + "exists): no String-argument constructor/factory method to deserialize from String value ('"
                    + value.stringValue(null) + "')";
            case "VALUE_NUMBER_INT" -> "Cannot construct instance of " + type + " (although at least one Creator "
                    + "exists): no int/Int-argument constructor/factory method to deserialize from Number value ("
                    + value + ")";
            case "VALUE_NUMBER_FLOAT" -> "Cannot construct instance of " + type + " (although at least one Creator "
                    + "exists): no double/Double-argument constructor/factory method to deserialize from Number "
                    + "value (" + value + ")";
            case "START_ARRAY" -> "Cannot deserialize value of type " + type + " from Array value (token "
                    + "`JsonToken.START_ARRAY`)";
            default -> "Cannot construct instance of " + type + " (although at least one Creator exists): no "
                    + "boolean/Boolean-argument constructor/factory method to deserialize from boolean value ("
                    + value + ")";
        };
    }

    private static String token(JsonNode value) {
        if (value.isArray()) {
            return "START_ARRAY";
        }
        if (value.isObject()) {
            return "START_OBJECT";
        }
        if (value.isString()) {
            return "VALUE_STRING";
        }
        if (value.isIntegralNumber()) {
            return "VALUE_NUMBER_INT";
        }
        if (value.isNumber()) {
            return "VALUE_NUMBER_FLOAT";
        }
        return value.asBoolean() ? "VALUE_TRUE" : "VALUE_FALSE";
    }

    private static DeliveryFailureException failure(String message, String chain) {
        String reference = chain == null ? "" : "\n at [Source: UNKNOWN; byte offset: #UNKNOWN] (through reference "
                + "chain: " + chain + ")";
        return new DeliveryFailureException(new Failure("CUSTOMER_VALIDATION",
                FAILURE_PREFIX + message + reference, null));
    }
}
