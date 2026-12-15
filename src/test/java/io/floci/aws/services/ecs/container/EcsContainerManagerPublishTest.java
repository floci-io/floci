package io.floci.aws.services.ecs.container;

import io.floci.aws.services.ecs.model.Container;
import io.floci.aws.services.ecs.model.EcsTask;
import io.floci.aws.services.ecs.model.ManagedAgent;
import io.floci.aws.services.ecs.model.TaskNetworkInterface;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

class EcsContainerManagerPublishTest {

    private static Container container(String name, String status) {
        Container container = new Container();
        container.setName(name);
        container.setLastStatus(status);
        return container;
    }

    @Test
    void aBuiltContainerReplacesItsPlaceholderAndTheOthersStayListed() {
        EcsTask task = new EcsTask();
        task.setContainers(List.of(container("app", "PENDING"), container("sidecar", "PENDING")));
        Container built = container("app", "RUNNING");

        EcsContainerManager.publishBuiltContainers(task, List.of(built));

        assertEquals(List.of("app", "sidecar"), task.getContainers().stream().map(Container::getName).toList());
        assertSame(built, task.getContainers().get(0));
        assertEquals("PENDING", task.getContainers().get(1).getLastStatus());
    }

    @Test
    void aTaskWithoutAListGetsTheBuiltContainers() {
        EcsTask task = new EcsTask();
        Container built = container("app", "RUNNING");

        EcsContainerManager.publishBuiltContainers(task, List.of(built));

        assertEquals(List.of(built), task.getContainers());
    }

    @Test
    void aBuiltContainerKeepsTheNetworkInterfacesAndAgentsOfItsPlaceholder() {
        Container placeholder = container("app", "PENDING");
        List<TaskNetworkInterface> interfaces = List.of(new TaskNetworkInterface("attachment", "10.0.0.5", null));
        List<ManagedAgent> agents = List.of(ManagedAgent.executeCommandAgent(Instant.EPOCH));
        placeholder.setNetworkInterfaces(interfaces);
        placeholder.setManagedAgents(agents);
        EcsTask task = new EcsTask();
        task.setContainers(List.of(placeholder));
        Container built = container("app", "RUNNING");

        EcsContainerManager.publishBuiltContainers(task, List.of(built));

        assertEquals(interfaces, built.getNetworkInterfaces());
        assertEquals(agents, built.getManagedAgents());
    }
}
