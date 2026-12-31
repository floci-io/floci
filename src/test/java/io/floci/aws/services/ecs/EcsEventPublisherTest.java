package io.floci.aws.services.ecs;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.ecs.model.Container;
import io.floci.aws.services.ecs.model.EcsServiceModel;
import io.floci.aws.services.ecs.model.EcsTask;
import io.floci.aws.services.ecs.model.TaskStatus;
import io.floci.aws.services.eventbridge.EventBridgeService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EcsEventPublisherTest {

    private static final String REGION = "us-east-1";
    private final ObjectMapper objectMapper = JacksonConfig.jsonMapper();

    private EcsTask runningTask() {
        EcsTask t = new EcsTask();
        t.setTaskArn("arn:aws:ecs:us-east-1:000000000000:task/c/abc");
        t.setClusterArn("arn:aws:ecs:us-east-1:000000000000:cluster/c");
        t.setTaskDefinitionArn("arn:aws:ecs:us-east-1:000000000000:task-definition/fam:1");
        t.setLastStatus("RUNNING");
        t.setDesiredStatus("RUNNING");
        Container c = new Container();
        c.setName("app");
        c.setLastStatus("RUNNING");
        c.setExitCode(0);
        t.setContainers(List.of(c));
        return t;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> capture(EventBridgeService eb, int times) {
        ArgumentCaptor<List<Map<String, Object>>> cap = ArgumentCaptor.forClass(List.class);
        verify(eb, times(times)).putEvents(cap.capture(), eq(REGION));
        return cap.getAllValues().stream().map(List::getFirst).toList();
    }

    @Test
    void startLadderEmitsProvisioningPendingActivatingRunning() throws Exception {
        EventBridgeService eb = mock(EventBridgeService.class);
        RegionResolver rr = new RegionResolver(REGION, "000000000000");
        EcsEventPublisher publisher = new EcsEventPublisher(eb, rr, objectMapper);

        EcsTask task = runningTask();
        publisher.emitTaskLadder(task, TaskStatus.PENDING, TaskStatus.RUNNING, REGION);

        List<Map<String, Object>> entries = capture(eb, 4);
        assertEquals(List.of("PROVISIONING", "PENDING", "ACTIVATING", "RUNNING"),
                entries.stream().map(e -> {
                    try {
                        return objectMapper.readTree((String) e.get("Detail")).path("lastStatus").asString();
                    } catch (Exception ex) { throw new RuntimeException(ex); }
                }).toList());
        Map<String, Object> first = entries.getFirst();
        assertEquals("aws.ecs", first.get("Source"));
        assertEquals("ECS Task State Change", first.get("DetailType"));
        assertEquals("RUNNING", task.getLastStatus(), "task status is restored after the ladder");
    }

    @Test
    void stopLadderEmitsDeactivatingStoppingDeprovisioningStopped() throws Exception {
        EventBridgeService eb = mock(EventBridgeService.class);
        RegionResolver rr = new RegionResolver(REGION, "000000000000");
        EcsEventPublisher publisher = new EcsEventPublisher(eb, rr, objectMapper);

        EcsTask task = runningTask();
        task.setLastStatus("STOPPED");
        task.getContainers().getFirst().setExitCode(137);
        publisher.emitTaskLadder(task, TaskStatus.RUNNING, TaskStatus.STOPPED, REGION);

        List<Map<String, Object>> entries = capture(eb, 4);
        JsonNode lastDetail = objectMapper.readTree((String) entries.get(3).get("Detail"));
        assertEquals("STOPPED", lastDetail.path("lastStatus").asString());
        assertEquals(137, lastDetail.path("containers").path(0).path("exitCode").asInt());
    }

    @Test
    void putEventsFailureIsSwallowed() {
        EventBridgeService eb = mock(EventBridgeService.class);
        when(eb.putEvents(any(), any())).thenThrow(new RuntimeException("boom"));
        RegionResolver rr = new RegionResolver(REGION, "000000000000");
        EcsEventPublisher publisher = new EcsEventPublisher(eb, rr, objectMapper);

        publisher.emitTaskLadder(runningTask(), TaskStatus.PENDING, TaskStatus.RUNNING, REGION);
        // no exception propagates
    }

    @Test
    void deploymentEventCarriesTheDeploymentIdTheCallerEvaluated() throws Exception {
        EventBridgeService eb = mock(EventBridgeService.class);
        EcsEventPublisher publisher = new EcsEventPublisher(eb,
                new RegionResolver(REGION, "000000000000"), objectMapper);
        EcsServiceModel svc = new EcsServiceModel();
        svc.setServiceArn("arn:aws:ecs:us-east-1:000000000000:service/c/s");
        svc.setDeploymentId("ecs-svc/b");

        publisher.emitDeploymentStateChange(svc, "ecs-svc/a", "SERVICE_DEPLOYMENT_COMPLETED", "done", REGION);

        JsonNode detail = objectMapper.readTree((String) capture(eb, 1).getFirst().get("Detail"));
        assertEquals("ecs-svc/a", detail.path("deploymentId").asString());
    }

    @Test
    void failedDeploymentEventUsesErrorType() throws Exception {
        EventBridgeService eb = mock(EventBridgeService.class);
        EcsEventPublisher publisher = new EcsEventPublisher(eb,
                new RegionResolver(REGION, "000000000000"), objectMapper);
        EcsServiceModel svc = new EcsServiceModel();
        svc.setServiceArn("arn:aws:ecs:us-east-1:000000000000:service/c/s");
        svc.setDeploymentId("ecs-svc/failed");

        publisher.emitDeploymentStateChange(svc, "SERVICE_DEPLOYMENT_FAILED", "Alarm triggered", REGION);

        JsonNode detail = objectMapper.readTree((String) capture(eb, 1).getFirst().get("Detail"));
        assertEquals("ERROR", detail.path("eventType").asString());
        assertEquals("SERVICE_DEPLOYMENT_FAILED", detail.path("eventName").asString());
        assertEquals("ecs-svc/failed", detail.path("deploymentId").asString());
    }
}
