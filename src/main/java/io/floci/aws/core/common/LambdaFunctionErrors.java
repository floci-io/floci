package io.floci.aws.core.common;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectReader;

import java.nio.charset.StandardCharsets;

/** Reads the payload Lambda returns for a function error, a JSON object carrying {@code errorMessage}. */
public final class LambdaFunctionErrors {

    private LambdaFunctionErrors() {
    }

    /**
     * The textual {@code errorMessage} of a function error payload, or null when the payload is absent, is not
     * JSON, or carries no string under that name. What to report instead is the caller's decision.
     */
    public static String errorMessage(ObjectReader reader, byte[] payload) {
        if (payload == null || payload.length == 0) {
            return null;
        }
        return errorMessage(reader, new String(payload, StandardCharsets.UTF_8));
    }

    public static String errorMessage(ObjectReader reader, String payload) {
        if (payload == null || payload.isEmpty()) {
            return null;
        }
        try {
            JsonNode message = reader.readTree(payload).path("errorMessage");
            return message.isString() ? message.stringValue() : null;
        } catch (JacksonException expected) {
            // The body of a function error is whatever the runtime wrote, which need not be JSON.
            return null;
        }
    }
}
