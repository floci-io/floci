package io.floci.aws.services.eks;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.eks.model.EksPodIdentityCredentialsResponse;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;

import static org.junit.jupiter.api.Assertions.assertEquals;

class EksPodIdentityCredentialsWireFormatTest {

    private final ObjectMapper objectMapper = JacksonConfig.jsonMapper();

    @Test
    void credentialsResponseMatchesAwsContainerCredentialsSchema() throws Exception {
        EksPodIdentityCredentialsResponse response = new EksPodIdentityCredentialsResponse(
                "ASIAEXAMPLEKEYID123",
                "secretAccessKey1234567890",
                "sessionToken1234567890",
                "123456789012",
                "2026-09-21T21:00:00Z"
        );

        String json = objectMapper.writeValueAsString(response);
        JsonNode node = objectMapper.readTree(json);

        assertEquals("ASIAEXAMPLEKEYID123", node.path("AccessKeyId").asString());
        assertEquals("secretAccessKey1234567890", node.path("SecretAccessKey").asString());
        assertEquals("sessionToken1234567890", node.path("Token").asString());
        assertEquals("123456789012", node.path("AccountId").asString());
        assertEquals("2026-09-21T21:00:00Z", node.path("Expiration").asString());

        Set<String> fieldNames = StreamSupport.stream(
                ((Iterable<String>) () -> node.propertyNames().iterator()).spliterator(), false
        ).collect(Collectors.toSet());

        assertEquals(Set.of("AccessKeyId", "SecretAccessKey", "Token", "AccountId", "Expiration"), fieldNames);
    }
}
