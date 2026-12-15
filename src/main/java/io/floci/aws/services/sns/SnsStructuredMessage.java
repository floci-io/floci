package io.floci.aws.services.sns;

import io.floci.aws.core.common.AwsException;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;
import java.util.TreeMap;

final class SnsStructuredMessage {

    private static final String DEFAULT_KEY = "default";

    private SnsStructuredMessage() {}

    static Map<String, String> read(ObjectMapper objectMapper, String message) {
        Map<String, String> entries = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        if (message.isBlank()) {
            return entries;
        }
        try (JsonParser parser = objectMapper.createParser(message)) {
            JsonToken root = parser.nextToken();
            if (root == JsonToken.START_ARRAY) {
                parser.skipChildren();
            } else if (root == JsonToken.START_OBJECT) {
                readMembers(parser, entries);
            } else {
                throw invalid("Failed to parse JSON");
            }
            if (parser.nextToken() != null) {
                throw invalid("JSON message body failed to parse");
            }
        } catch (JacksonException e) {
            throw invalid("JSON message body failed to parse");
        }
        return entries;
    }

    private static void readMembers(JsonParser parser, Map<String, String> entries) {
        while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
            String name = parser.currentName();
            JsonToken value = parser.nextToken();
            if (value == JsonToken.START_OBJECT || value == JsonToken.START_ARRAY) {
                parser.skipChildren();
            } else if (value != JsonToken.VALUE_NULL || DEFAULT_KEY.equalsIgnoreCase(name)) {
                entries.put(name, parser.getString());
            }
        }
    }

    private static AwsException invalid(String reason) {
        return new AwsException("InvalidParameter", "Invalid parameter: Message Structure - " + reason, 400);
    }
}
