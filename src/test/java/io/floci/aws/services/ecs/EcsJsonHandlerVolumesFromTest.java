package io.floci.aws.services.ecs;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.ecs.container.HostVolumePolicy;
import io.floci.aws.services.ecs.model.RegisterTaskDefinitionRequest;
import io.floci.aws.services.ecs.model.TaskDefinition;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class EcsJsonHandlerVolumesFromTest {

    private ObjectMapper objectMapper;
    private EcsJsonHandler handler;

    @BeforeEach
    void setUp() {
        objectMapper = JacksonConfig.jsonMapper();
        EcsService service = mock(EcsService.class);
        when(service.registerTaskDefinition(any(RegisterTaskDefinitionRequest.class), anyString()))
                .thenAnswer(invocation -> {
                    RegisterTaskDefinitionRequest request = invocation.getArgument(0);
                    TaskDefinition taskDefinition = new TaskDefinition();
                    taskDefinition.setFamily(request.getFamily());
                    taskDefinition.setRevision(1);
                    taskDefinition.setStatus("ACTIVE");
                    taskDefinition.setContainerDefinitions(request.getContainerDefinitions());
                    taskDefinition.setVolumes(request.getVolumes());
                    taskDefinition.setRuntimePlatform(request.getRuntimePlatform());
                    return taskDefinition;
                });
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        handler = new EcsJsonHandler(service, objectMapper, new HostVolumePolicy(config));
    }

    @Test
    void registerTaskDefinitionRoundTripsVolumesFrom() throws Exception {
        JsonNode request = objectMapper.readTree("""
                {
                  "family": "shared-volume-family",
                  "containerDefinitions": [
                    {"name": "source", "image": "sidecar:latest"},
                    {
                      "name": "app",
                      "image": "app:latest",
                      "volumesFrom": [
                        {"sourceContainer": "source", "readOnly": true},
                        {"sourceContainer": "source"}
                      ]
                    }
                  ]
                }
                """);

        Response response = handler.handle("RegisterTaskDefinition", request, "us-east-1");
        JsonNode app = objectMapper.valueToTree(response.getEntity())
                .path("taskDefinition").path("containerDefinitions").get(1);

        assertEquals("source", app.path("volumesFrom").get(0).path("sourceContainer").asString());
        assertTrue(app.path("volumesFrom").get(0).path("readOnly").asBoolean());
        assertFalse(app.path("volumesFrom").get(1).path("readOnly").asBoolean());
    }

    @Test
    void containerDefinitionReadsBackAnEmptyVolumesFromWhenNotProvided() throws Exception {
        JsonNode request = objectMapper.readTree("""
                {
                  "family": "plain-family",
                  "containerDefinitions": [
                    {"name": "app", "image": "app:latest"}
                  ]
                }
                """);

        Response response = handler.handle("RegisterTaskDefinition", request, "us-east-1");
        JsonNode app = objectMapper.valueToTree(response.getEntity())
                .path("taskDefinition").path("containerDefinitions").get(0);

        // The parser always sets volumesFrom, and the register-task-definition guide example
        // carries it back as [] for a container without one, so an omitted field reads back as
        // an empty array rather than staying absent.
        JsonNode volumesFrom = app.path("volumesFrom");
        assertTrue(volumesFrom.isArray() && volumesFrom.isEmpty());
    }
}
