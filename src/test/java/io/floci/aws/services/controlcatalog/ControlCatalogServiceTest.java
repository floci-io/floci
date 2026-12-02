package io.floci.aws.services.controlcatalog;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.controlcatalog.model.ControlDefinition;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ControlCatalogServiceTest {
    private final ObjectMapper objectMapper = JacksonConfig.jsonMapper();
    private final AccountAwareStorageBackend<ControlDefinition> controls =
            AccountAwareStorageBackend.inMemory("000000000000");
    private final ControlCatalogService service = new ControlCatalogService(controls, objectMapper);

    @Test
    void listControlsFiltersByImplementationIdentifierAndProvider() throws Exception {
        ObjectNode response = service.listControls(objectMapper.readTree("""
                {"Filter":{"Implementations":{"Identifiers":["CT.S3.PV.5"]},"GovernedProviders":["AWS"]}}
                """), null, null, "aws");

        assertEquals(1, response.path("Controls").size());
        assertEquals("CT.S3.PV.5", response.path("Controls").get(0).path("Implementation").path("Identifier").asString());
    }

    @Test
    void listControlsRejectsInvalidProviderFilter() throws Exception {
        AwsException error = assertThrows(AwsException.class, () -> service.listControls(
                objectMapper.readTree("{\"Filter\":{\"GovernedProviders\":[\"invalid\"]}}"), null, null, "aws"));
        assertEquals("ValidationException", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
    }

    @Test
    void clearRemovesPersistedCatalogAndNextReadReseedsIt() {
        assertTrue(controls.keysForAccount("000000000000").isEmpty());

        service.listControls(objectMapper.createObjectNode(), null, null, "aws");
        assertFalse(controls.keysForAccount("000000000000").isEmpty());

        service.clear();
        assertTrue(controls.keysForAccount("000000000000").isEmpty());

        ObjectNode response = service.listControls(objectMapper.createObjectNode(), null, null, "aws");
        assertEquals(6, response.path("Controls").size());
        assertFalse(controls.keysForAccount("000000000000").isEmpty());
    }
}
