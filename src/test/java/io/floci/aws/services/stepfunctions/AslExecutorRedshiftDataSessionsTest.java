package io.floci.aws.services.stepfunctions;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.ServiceRegistry;
import io.floci.aws.services.redshiftdata.RedshiftDataJsonHandler;
import io.floci.aws.services.redshiftdata.RedshiftDataService;
import io.floci.aws.services.stepfunctions.model.Execution;
import io.floci.aws.services.stepfunctions.model.StateMachine;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AslExecutorRedshiftDataSessionsTest {
    @Test
    void listSessionsRendersEveryLifecycleTimestampWithoutChangingTheWireResponse() throws Exception {
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        ServiceRegistry registry = mock(ServiceRegistry.class);
        when(registry.isServiceEnabled("redshift-data")).thenReturn(true);
        RedshiftDataService service = mock(RedshiftDataService.class);
        ObjectNode response = mapper.createObjectNode();
        ObjectNode session = response.putArray("Sessions").addObject();
        session.put("SessionId", "session-id");
        session.put("Status", "AVAILABLE");
        session.put("CreatedAt", 1_700_000_000.5);
        session.put("UpdatedAt", 1_700_000_001.0);
        session.put("SessionTtl", 1_700_000_060.25);
        session.put("SessionAliveSeconds", 60);
        when(service.listSessions(any(), eq("us-east-1"))).thenReturn(response);
        AslExecutor executor = AslExecutorFixture.builder()
                .objectMapper(mapper)
                .config(config)
                .customResourceLiveness(null)
                .redshiftDataHandler(new RedshiftDataJsonHandler(service))
                .serviceRegistry(registry)
                .build();
        StateMachine machine = new StateMachine();
        machine.setStateMachineArn("arn:aws:states:us-east-1:000000000000:stateMachine:list-sessions");
        machine.setDefinition("""
                {"StartAt":"List","States":{"List":{"Type":"Task",
                  "Resource":"arn:aws:states:::aws-sdk:redshiftdata:listSessions","End":true}}}
                """);
        Execution execution = new Execution();
        execution.setExecutionArn("arn:aws:states:us-east-1:000000000000:execution:list-sessions:run");
        execution.setStateMachineArn(machine.getStateMachineArn());
        execution.setInput("{}");
        try {
            executor.executeSync(machine, execution, new ArrayList<>(), (updated, events) -> { });

            assertEquals("SUCCEEDED", execution.getStatus(), execution.getCause());
            JsonNode rendered = mapper.readTree(execution.getOutput()).path("Sessions").get(0);
            assertEquals("2023-11-14T22:13:20.500Z", rendered.path("CreatedAt").asString());
            assertEquals("2023-11-14T22:13:21.000Z", rendered.path("UpdatedAt").asString());
            assertEquals("2023-11-14T22:14:20.250Z", rendered.path("SessionTtl").asString());
            assertEquals(60, rendered.path("SessionAliveSeconds").asInt());
            assertTrue(session.path("CreatedAt").isNumber());
            assertTrue(session.path("UpdatedAt").isNumber());
            assertTrue(session.path("SessionTtl").isNumber());
            verify(service).listSessions(any(), eq("us-east-1"));
        } finally {
            executor.stop();
        }
    }
}
