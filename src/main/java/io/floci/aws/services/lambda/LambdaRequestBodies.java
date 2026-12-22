package io.floci.aws.services.lambda;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Reads the JSON body of a Lambda settings request, answering a malformed one as Lambda does. */
final class LambdaRequestBodies {

    private LambdaRequestBodies() {
    }

    static JsonNode read(ObjectMapper objectMapper, String body) {
        try {
            return objectMapper.readTree(body == null ? "" : body);
        } catch (JacksonException e) {
            throw new AwsException("InvalidRequestContentException",
                    "Could not parse request body into json: " + e.getOriginalMessage(), 400);
        }
    }

    /** The text of {@code field}, or null when the body or the field is absent or null. */
    static String text(JsonNode request, String field) {
        JsonNode value = request == null ? null : request.get(field);
        return value == null || value.isNull() ? null : JsonNodes.asText(value);
    }
}
