package io.floci.aws.services.glue;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

final class GlueCustomEntityFixtures {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private GlueCustomEntityFixtures() {}

    static JsonNode json(String text) {
        try {
            return MAPPER.readTree(text);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException(e);
        }
    }

    static JsonNode named(String name) {
        return MAPPER.createObjectNode().put("Name", name);
    }

    static ObjectNode pattern(String name, String expression) {
        return MAPPER.createObjectNode().put("Name", name).put("RegexString", expression);
    }
}
