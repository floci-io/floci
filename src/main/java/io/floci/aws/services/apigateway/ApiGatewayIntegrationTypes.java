package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/** Integration types generated from Botocore's public API Gateway service model. */
final class ApiGatewayIntegrationTypes {

    private static final String RESOURCE_NAME = "aws/apigateway-integration-types.json";
    private static final Map<String, String> TYPES = load();

    private ApiGatewayIntegrationTypes() {
    }

    static String canonical(String value) {
        if (value.chars().anyMatch(character -> character > 0x7f)) {
            return null;
        }
        return TYPES.get(value.toLowerCase(Locale.ROOT));
    }

    private static Map<String, String> load() {
        try (InputStream input = Thread.currentThread().getContextClassLoader().getResourceAsStream(RESOURCE_NAME)) {
            if (input == null) {
                throw new IllegalStateException("Missing API Gateway integration types: " + RESOURCE_NAME);
            }
            JsonNode values = JacksonConfig.jsonMapper().readTree(input).path("integrationTypes");
            if (!values.isArray() || values.isEmpty()) {
                throw new IllegalStateException(RESOURCE_NAME + " carries no integrationTypes");
            }
            Map<String, String> types = new HashMap<>();
            for (JsonNode value : values) {
                if (!value.isString() || JsonNodes.asText(value).isBlank()) {
                    throw new IllegalStateException(RESOURCE_NAME + " carries an invalid integration type");
                }
                types.put(JsonNodes.asText(value).toLowerCase(Locale.ROOT), JsonNodes.asText(value));
            }
            return Map.copyOf(types);
        } catch (JacksonException | IOException error) {
            throw new IllegalStateException("Failed to read " + RESOURCE_NAME, error);
        }
    }
}
