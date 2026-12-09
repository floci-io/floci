package io.floci.aws.services.eventbridgev2;

import io.floci.aws.core.common.JacksonConfig;
import tools.jackson.databind.node.ObjectNode;

final class JsonataTransformers {

    private JsonataTransformers() {
    }

    static String jsonata(String expression) {
        ObjectNode transformer = JacksonConfig.jsonMapper().createObjectNode();
        transformer.put("Type", "JSONATA");
        transformer.putObject("JsonataConfiguration").put("Expression", expression);
        return transformer.toString();
    }
}
