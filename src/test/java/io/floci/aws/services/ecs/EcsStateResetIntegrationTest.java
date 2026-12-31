package io.floci.aws.services.ecs;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ecs.EcsClient;
import software.amazon.awssdk.services.ecs.model.ContainerDefinition;
import software.amazon.awssdk.services.ecs.model.DescribeTasksResponse;
import software.amazon.awssdk.services.ecs.model.DesiredStatus;
import software.amazon.awssdk.services.ecs.model.Task;

import java.time.Duration;
import java.util.List;

import static io.floci.aws.testing.EcsTaskWaits.awaitLastStatus;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class EcsStateResetIntegrationTest {

    @Test
    void stateResetRemovesTaskAndContainerInstanceRecords() {
        try (EcsClient ecs = AwsTestClients.create(EcsClient.builder(), "test", Region.US_EAST_1)) {
            String cluster = "ecs-state-reset";
            String clusterArn = ecs.createCluster(r -> r.clusterName(cluster)).cluster().clusterArn();
            String instanceArn = ecs.registerContainerInstance(r -> r.cluster(cluster))
                    .containerInstance().containerInstanceArn();
            String definitionArn = ecs.registerTaskDefinition(r -> r.family("ecs-state-reset-task")
                    .containerDefinitions(ContainerDefinition.builder().name("app").image("busybox:stable")
                            .memory(128).build())).taskDefinition().taskDefinitionArn();
            String taskArn = ecs.runTask(r -> r.cluster(cluster).taskDefinition(definitionArn))
                    .tasks().getFirst().taskArn();
            awaitLastStatus(() -> ecs.describeTasks(r -> r.cluster(cluster).tasks(taskArn)).tasks().getFirst(),
                    Task::lastStatus, Duration.ofSeconds(10), "RUNNING");

            assertEquals(List.of(taskArn), ecs.listTasks(r -> r.cluster(cluster)).taskArns());
            assertEquals(List.of(instanceArn), ecs.listContainerInstances(r -> r.cluster(cluster))
                    .containerInstanceArns());

            given().post("/_floci/state/reset").then().statusCode(200).body("status", equalTo("OK"));

            assertEquals(clusterArn, ecs.createCluster(r -> r.clusterName(cluster)).cluster().clusterArn());
            DescribeTasksResponse oldTask = ecs.describeTasks(r -> r.cluster(cluster).tasks(taskArn));
            assertAll(
                    () -> assertEquals(List.of(), ecs.listTasks(r -> r.cluster(cluster)).taskArns()),
                    () -> assertEquals(List.of(), ecs.listTasks(r -> r.cluster(cluster).desiredStatus(
                            DesiredStatus.STOPPED)).taskArns()),
                    () -> assertEquals(List.of(), oldTask.tasks()),
                    () -> assertEquals(List.of("MISSING"), oldTask.failures().stream()
                            .map(failure -> failure.reason()).toList()),
                    () -> assertEquals(List.of(), ecs.listContainerInstances(r -> r.cluster(cluster))
                            .containerInstanceArns()));
        } finally {
            given().post("/_floci/state/reset").then().statusCode(200);
        }
    }
}
