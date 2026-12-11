package io.floci.aws.services.glue;

import io.floci.aws.core.common.JacksonConfig;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

final class GlueCustomEntityFixtures {
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private GlueCustomEntityFixtures() {}

    static JsonNode json(String text) {
        try {
            return MAPPER.readTree(text);
        } catch (JacksonException e) {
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
