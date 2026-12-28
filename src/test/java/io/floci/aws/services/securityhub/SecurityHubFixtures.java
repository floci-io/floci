package io.floci.aws.services.securityhub;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.function.Executable;
import tools.jackson.databind.JsonNode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

final class SecurityHubFixtures {

    private SecurityHubFixtures() {
    }

    /** Reads JSON written with single quotes. */
    static JsonNode json(String text) {
        return JacksonConfig.jsonMapper().readTree(text.replace('\'', '"'));
    }

    static void assertRefused(String code, Executable request) {
        assertEquals(code, assertThrows(AwsException.class, request).getErrorCode());
    }
}
