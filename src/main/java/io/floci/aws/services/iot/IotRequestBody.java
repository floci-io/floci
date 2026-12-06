package io.floci.aws.services.iot;

import io.floci.aws.core.common.AwsException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeType;

import java.util.Locale;

/**
 * Reads an AWS IoT REST-JSON request body. AWS rejects a malformed body, and content after the
 * JSON value, with {@code SerializationException}.
 */
final class IotRequestBody {

    private IotRequestBody() {
    }

    static JsonNode read(ObjectMapper objectMapper, String body) {
        try {
            return objectMapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(body == null || body.isBlank() ? "{}" : body);
        } catch (JacksonException e) {
            throw new AwsException("SerializationException", e.getOriginalMessage(), 400);
        }
    }

    static void requireObject(JsonNode request) {
        if (!request.isObject()) {
            throw serializationError("request body", JsonNodeType.OBJECT);
        }
    }

    /** A string member, null when it is absent or null. */
    static String text(JsonNode node, String path) {
        if (node.isMissingNode() || node.isNull()) {
            return null;
        }
        if (!node.isString()) {
            throw serializationError(path, JsonNodeType.STRING);
        }
        return node.stringValue(null);
    }

    /** A member of the wrong JSON type fails before any validation, as AWS fails to deserialize it. */
    static AwsException serializationError(String path, JsonNodeType expected) {
        return new AwsException("SerializationException",
                path + " must be a JSON " + expected.name().toLowerCase(Locale.ROOT), 400);
    }
}
