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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class EcsJsonHandlerFirelensTest {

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
    void registerTaskDefinitionRoundTripsFirelensConfiguration() throws Exception {
        JsonNode request = objectMapper.readTree("""
                {
                  "family": "firelens-family",
                  "containerDefinitions": [
                    {
                      "name": "log_router",
                      "image": "public.ecr.aws/aws-observability/aws-for-fluent-bit:3",
                      "firelensConfiguration": {
                        "type": "fluentbit",
                        "options": {"enable-ecs-log-metadata": "false"}
                      }
                    },
                    {
                      "name": "app",
                      "image": "alpine:latest",
                      "logConfiguration": {
                        "logDriver": "awsfirelens",
                        "options": {"Name": "cloudwatch_logs", "log_group_name": "/ecs/app"}
                      }
                    }
                  ]
                }
                """);

        Response response = handler.handle("RegisterTaskDefinition", request, "us-east-1");
        JsonNode taskDefinition = objectMapper.valueToTree(response.getEntity()).path("taskDefinition");

        JsonNode firelens = taskDefinition.path("containerDefinitions").get(0).path("firelensConfiguration");
        assertEquals("fluentbit", firelens.path("type").asString());
        assertEquals("false", firelens.path("options").path("enable-ecs-log-metadata").asString());
        JsonNode logConfiguration = taskDefinition.path("containerDefinitions").get(1).path("logConfiguration");
        assertEquals("awsfirelens", logConfiguration.path("logDriver").asString());
        assertEquals("cloudwatch_logs", logConfiguration.path("options").path("Name").asString());
        assertTrue(logConfiguration.path("options").path("log_group_name").isString());
    }
}
