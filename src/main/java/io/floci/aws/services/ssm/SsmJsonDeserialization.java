package io.floci.aws.services.ssm;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNumberCoercion;
import tools.jackson.databind.JsonNode;

final class SsmJsonDeserialization {
    private SsmJsonDeserialization() {
    }

    static int optionalInteger(JsonNode node, int defaultValue) {
        if (node.isMissingNode() || node.isNull()) {
            return defaultValue;
        }
        if (!node.isNumber() || Double.isNaN(node.doubleValue())) {
            throw serializationException(node, "an Integer");
        }
        return JsonNumberCoercion.truncateAndClampToInt(node);
    }

    /** A string member, or null when absent; any other JSON type fails to deserialize, as on AWS. */
    static String optionalString(JsonNode node) {
        if (node.isMissingNode() || node.isNull()) {
            return null;
        }
        if (!node.isString()) {
            throw serializationException(node, "a String");
        }
        return node.stringValue(null);
    }

    static AwsException serializationException(JsonNode node, String targetDescription) {
        String token = switch (node.getNodeType()) {
            case STRING -> "STRING_VALUE";
            case NUMBER -> "NUMBER_VALUE";
            case BOOLEAN -> node.booleanValue(false) ? "TRUE_VALUE" : "FALSE_VALUE";
            default -> node.getNodeType().name();
        };
        String message = switch (node.getNodeType()) {
            case OBJECT -> "Start of structure or map found where not expected.";
            case ARRAY -> "Start of list found where not expected";
            default -> token + " can not be converted to " + targetDescription;
        };
        return new AwsException("SerializationException", message, 400);
    }
}
