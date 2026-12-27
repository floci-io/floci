package io.floci.aws.services.appintegrations;

import io.floci.aws.core.common.JsonErrorResponseUtils;
import jakarta.ws.rs.WebApplicationException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/** Reads the bodies and paging parameters of AppIntegrations requests. */
final class AppIntegrationsRequests {

    private AppIntegrationsRequests() {
    }

    static ObjectNode body(ObjectMapper mapper, String body) {
        JsonNode request;
        try {
            request = mapper.readTree(body == null || body.isBlank() ? "{}" : body);
        } catch (JacksonException e) {
            throw new WebApplicationException(JsonErrorResponseUtils.createSerializationErrorResponse());
        }
        if (request instanceof ObjectNode object) {
            return object;
        }
        throw new WebApplicationException(JsonErrorResponseUtils.createSerializationErrorResponse());
    }

    static ObjectNode page(ObjectMapper mapper, String nextToken, String maxResults) {
        ObjectNode request = mapper.createObjectNode();
        if (nextToken != null) {
            request.put("NextToken", nextToken);
        }
        if (maxResults != null) {
            try {
                request.put("MaxResults", Integer.parseInt(maxResults));
            } catch (NumberFormatException e) {
                // Left as text, which the shape check refuses as it does a MaxResults of another type in a body.
                request.put("MaxResults", maxResults);
            }
        }
        return request;
    }

    /** The {@code force} query parameter; a value that is no boolean is left as text for the shape check to refuse. */
    static ObjectNode force(ObjectMapper mapper, String force) {
        ObjectNode request = mapper.createObjectNode();
        if ("true".equals(force) || "false".equals(force)) {
            request.put("Force", Boolean.parseBoolean(force));
        } else if (force != null) {
            request.put("Force", force);
        }
        return request;
    }
}
