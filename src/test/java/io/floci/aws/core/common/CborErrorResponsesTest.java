package io.floci.aws.core.common;

import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CborErrorResponsesTest {

    private static final ObjectMapper CBOR = JacksonConfig.cborMapper();
    private static final String MEDIA_TYPE = CborErrorResponses.GENERIC_CBOR_MEDIA_TYPE;

    @Test
    void eventBridgeV2ModeledErrorCarriesTheNexusTypeAndAMessageMember() throws Exception {
        Response response = CborErrorResponses.of(
                new AwsException("ResourceNotFoundException", "Resource does not exist", 404), MEDIA_TYPE,
                service("eventsv2"));
        JsonNode body = CBOR.readTree((byte[]) response.getEntity());
        assertEquals("com.amazon.nexus.v20250515.exceptions#ResourceNotFoundException", body.path("__type").asString());
        assertEquals("Resource does not exist", body.path("Message").asString());
        assertFalse(body.has("message"), body.toString());
        assertNull(response.getHeaderString("x-amzn-query-error"));
        assertEquals("rpc-v2-cbor", response.getHeaderString("smithy-protocol"));
    }

    @Test
    void eventBridgeV2UnmodeledErrorKeepsItsShortTypeAndHasNoQueryHeader() throws Exception {
        Response response = CborErrorResponses.of(new AwsException("SerializationException", null, 400), MEDIA_TYPE,
                service("eventsv2"));
        JsonNode body = CBOR.readTree((byte[]) response.getEntity());
        assertEquals("SerializationException", body.path("__type").asString());
        assertFalse(body.has("message"), body.toString());
        assertFalse(body.has("Message"), body.toString());
        assertNull(response.getHeaderString("x-amzn-query-error"));
    }

    @Test
    void otherServicesKeepTheShortTypeTheLowerCaseMessageAndTheQueryHeader() throws Exception {
        for (ServiceDescriptor service : new ServiceDescriptor[] {service("monitoring"), null}) {
            Response response = CborErrorResponses.of(
                    new AwsException("ResourceNotFoundException", "Resource does not exist", 404), MEDIA_TYPE,
                    service);
            JsonNode body = CBOR.readTree((byte[]) response.getEntity());
            assertEquals("ResourceNotFoundException", body.path("__type").asString());
            assertEquals("Resource does not exist", body.path("message").asString());
            assertFalse(body.has("Message"), body.toString());
            assertTrue(response.getHeaderString("x-amzn-query-error").startsWith("ResourceNotFoundException;"));
        }
    }

    @Test
    void theMembersAnErrorAddsAreCarriedAsInJson() throws Exception {
        AwsException error = new AwsException("ValidationException", "name is missing", 400,
                Map.of("reason", "fieldValidationFailed", "fieldList", List.of(Map.of("name", "name"))));
        JsonNode body = CBOR.readTree((byte[]) CborErrorResponses.of(error, MEDIA_TYPE).getEntity());
        assertEquals(JsonErrorResponseUtils.createErrorResponse(error).getEntity(), body);
    }

    private static ServiceDescriptor service(String key) {
        return new ServiceDescriptor(key, key, true, true, key, "memory", 0L, null, null, Set.of(), Set.of(),
                Set.of(), Set.of(), Set.of(), Set.of());
    }
}
