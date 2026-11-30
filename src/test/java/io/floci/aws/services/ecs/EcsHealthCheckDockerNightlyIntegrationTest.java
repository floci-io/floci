package io.floci.aws.services.ecs;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.BuildImageResultCallback;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.HealthCheck;
import io.floci.aws.core.common.docker.DockerBuildContext;
import io.floci.aws.services.ecs.model.EcsTask;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.ScopedServiceSettingsProfile;
import io.floci.aws.testing.TestImages;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static io.floci.aws.testing.EcsTaskWaits.awaitLastStatus;
import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * A task's health is what its definition's {@code healthCheck} says, whatever HEALTHCHECK the image
 * declares: the image here always fails its own.
 */
@QuarkusTest
@TestProfile(ScopedServiceSettingsProfile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class EcsHealthCheckDockerNightlyIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String ECS_CT = "application/x-amz-json-1.1";
    private static final String ECS_TARGET = "AmazonEC2ContainerServiceV20141113.";
    private static final String PASSING_CHECK =
            "\"healthCheck\": {\"command\": [\"CMD-SHELL\", \"true\"], \"interval\": 5}";

    @Inject
    EcsService ecsService;

    @Inject
    DockerClient dockerClient;

    private final String name = "health-check-" + UUID.randomUUID().toString().substring(0, 8);
    private final String image = "floci-test-" + name + ":local";
    private String taskArn;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void buildImageWithAFailingHealthCheck() throws Exception {
        Assumptions.assumeTrue(DockerAvailability.isAvailable(),
                "Docker daemon must be available for the ECS container test");
        byte[] context = DockerBuildContext.ofDockerfile("""
                FROM %s
                HEALTHCHECK --interval=1s --timeout=1s --retries=1 CMD false
                """.formatted(TestImages.BUSYBOX).getBytes(StandardCharsets.UTF_8));
        try (BuildImageResultCallback callback = new BuildImageResultCallback()) {
            dockerClient.buildImageCmd(new ByteArrayInputStream(context))
                    .withTags(Set.of(image))
                    .withRemove(true)
                    .exec(callback)
                    .awaitImageId(180, TimeUnit.SECONDS);
        }
    }

    @AfterEach
    void cleanUp() throws InterruptedException {
        try {
            if (taskArn != null) {
                ecsService.stopTask(name, taskArn, "test teardown", REGION);
            }
        } finally {
            removeImage();
        }
    }

    private void removeImage() throws InterruptedException {
        if (!DockerAvailability.isAvailable()) {
            return;
        }
        try {
            dockerClient.removeImageCmd(image).withForce(true).exec();
        } catch (NotFoundException ignored) {
            // The build failed, so there is no image to remove.
        }
    }

    @Test
    void theDefinitionsCheckReplacesTheImages() {
        EcsTask task = run("""
                {"name": "app", "image": "%s", "memory": 64, "command": ["sleep", "120"], %s}
                """.formatted(image, PASSING_CHECK));

        HealthCheck docker = healthCheckOf(task);
        assertEquals(List.of("CMD-SHELL", "true"), docker.getTest());
        assertEquals(5_000_000_000L, docker.getInterval());
        assertEquals(5_000_000_000L, docker.getTimeout(), "ECS's default, not the image's");
        assertEquals(3, docker.getRetries(), "ECS's default, not the image's");
        await().atMost(Duration.ofSeconds(30))
                .until(() -> "HEALTHY".equals(describe().getContainers().getFirst().getHealthStatus()));
    }

    @Test
    void aDefinitionWithoutOneRunsNoCheckAndReportsUnknown() {
        EcsTask task = run("""
                {"name": "app", "image": "%s", "memory": 64, "command": ["sleep", "120"]}
                """.formatted(image));

        String containerId = task.getContainers().getFirst().getRuntimeId();
        assertEquals(List.of("NONE"), healthCheckOf(task).getTest());
        assertNull(dockerClient.inspectContainerCmd(containerId).exec().getState().getHealth());
        await().during(Duration.ofSeconds(5)).atMost(Duration.ofSeconds(10))
                .until(() -> !"UNHEALTHY".equals(describe().getHealthStatus())
                        && !"HEALTHY".equals(describe().getHealthStatus()));
    }

    @Test
    void aHealthyDependencyIsMetByTheDefinitionsCheck() {
        run("""
                {"name": "db", "image": "%s", "memory": 64, "command": ["sleep", "120"], %s},
                {"name": "app", "image": "%s", "memory": 64, "command": ["sleep", "120"], "startTimeout": 30,
                 "dependsOn": [{"containerName": "db", "condition": "HEALTHY"}]}
                """.formatted(image, PASSING_CHECK, image));
    }

    private EcsTask run(String containerDefinitions) {
        String taskDefinitionArn = given().contentType(ECS_CT)
                .header("X-Amz-Target", ECS_TARGET + "RegisterTaskDefinition")
                .body("{\"family\": \"%s\", \"containerDefinitions\": [%s]}".formatted(name, containerDefinitions))
                .when().post("/").then().statusCode(200)
                .extract().path("taskDefinition.taskDefinitionArn");
        ecsService.createCluster(name, REGION);
        taskArn = ecsService.runTask(name, taskDefinitionArn, 1,
                null, null, null, null, null, REGION).getFirst().getTaskArn();
        EcsTask task = awaitLastStatus(this::describe, EcsTask::getLastStatus, Duration.ofMinutes(2),
                "RUNNING", "STOPPED");
        assertEquals("RUNNING", task.getLastStatus(), task.getStoppedReason());
        return task;
    }

    private EcsTask describe() {
        return ecsService.describeTasks(name, List.of(taskArn), REGION).getFirst();
    }

    private HealthCheck healthCheckOf(EcsTask task) {
        return dockerClient.inspectContainerCmd(task.getContainers().getFirst().getRuntimeId()).exec()
                .getConfig().getHealthcheck();
    }
}
