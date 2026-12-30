package io.floci.aws.services.ecs;

import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.EcsTask;
import io.floci.aws.services.ecs.model.LaunchType;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static io.floci.aws.testing.EcsTaskWaits.awaitLastStatus;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;

class EcsStateResetServiceTest {

    private static final String REGION = EcsServiceFixtures.REGION;
    private static final String CLUSTER = "reset-cluster";

    @Test
    void stateResetDropsTasksAndContainerInstances() {
        InMemoryStorageFactory storage = new InMemoryStorageFactory(EcsServiceFixtures.ACCOUNT);
        EcsService service = EcsServiceFixtures.builder().storageFactory(storage).build();
        try {
            String clusterArn = service.createCluster(CLUSTER, REGION).getClusterArn();
            String instanceArn = service.registerContainerInstance(CLUSTER, null, List.of(), REGION)
                    .getContainerInstanceArn();
            ContainerDefinition definition = new ContainerDefinition();
            definition.setName("app");
            definition.setImage("busybox:stable");
            service.registerTaskDefinition("reset-family", List.of(definition), null, null, null,
                    null, null, List.of(), REGION);
            String taskArn = service.runTask(CLUSTER, "reset-family", 1, LaunchType.FARGATE, null, null,
                    List.of(), null, REGION).getFirst().getTaskArn();
            awaitLastStatus(() -> service.describeTasks(CLUSTER, List.of(taskArn), REGION).getFirst(),
                    EcsTask::getLastStatus, Duration.ofSeconds(5), "RUNNING");

            assertEquals(List.of(taskArn), service.listTasks(CLUSTER, null, null, null, REGION));
            assertEquals(List.of(instanceArn), service.listContainerInstances(CLUSTER, null, REGION));

            // Match the emulator reset: tear down containers, wipe stores and clear services.
            service.stopManagedContainers();
            storage.clearAll();
            service.clear();
            service.afterReset();

            assertEquals(clusterArn, service.createCluster(CLUSTER, REGION).getClusterArn());
            EcsService.DescribeTasksResult oldTask =
                    service.describeTasksDetailed(CLUSTER, List.of(taskArn), REGION);
            assertAll(
                    () -> assertEquals(List.of(), service.listTasks(CLUSTER, null, "RUNNING", null, REGION)),
                    () -> assertEquals(List.of(), service.listTasks(CLUSTER, null, "STOPPED", null, REGION)),
                    () -> assertEquals(List.of(), oldTask.tasks()),
                    () -> assertEquals(List.of("MISSING"), oldTask.failures().stream()
                            .map(failure -> failure.reason()).toList()),
                    () -> assertEquals(List.of(), service.listContainerInstances(CLUSTER, null, REGION)));
        } finally {
            service.stopManagedContainers();
        }
    }
}
