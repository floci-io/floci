package io.floci.aws.services.xray;

import io.floci.aws.core.common.JsonErrorResponseUtils;
import jakarta.ws.rs.WebApplicationException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Reads the bodies of X-Ray's requests. */
final class XrayRequests {

    private XrayRequests() {
    }

    /** The JSON of a request's body, an empty object when it has none. */
    static JsonNode read(ObjectMapper objectMapper, String body) {
        try {
            return objectMapper.readTree(body == null || body.isBlank() ? "{}" : body);
        } catch (JacksonException e) {
            throw new WebApplicationException(JsonErrorResponseUtils.createSerializationErrorResponse());
        }
    }
}
