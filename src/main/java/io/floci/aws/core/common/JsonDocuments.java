package io.floci.aws.core.common;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectReader;

/** Checks of the JSON documents a request carries as text, such as a resource policy. */
public final class JsonDocuments {

    private static final ObjectReader STRICT_READER =
            JacksonConfig.jsonMapper().reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private JsonDocuments() {
    }

    /** Whether {@code text} is one JSON object with nothing after it. */
    public static boolean isObject(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        try {
            JsonNode parsed = STRICT_READER.readTree(text);
            return parsed != null && parsed.isObject();
        } catch (JacksonException expected) {
            // Text that is not JSON is not an object either.
            return false;
        }
    }
}
