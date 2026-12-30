package io.floci.aws.services.ecs;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.TopContainerResponse;
import com.github.dockerjava.api.model.Capability;
import com.github.dockerjava.api.model.Device;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Ulimit;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ecs.model.EcsTask;
import io.floci.aws.testing.AwsTestClients;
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
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ecs.EcsClient;
import software.amazon.awssdk.services.ecs.model.NetworkConfiguration;
import software.amazon.awssdk.services.ecs.model.Task;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.EcsTaskWaits.awaitLastStatus;
import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A task definition registered through the API with {@code linuxParameters} runs a container
 * that has them: an init process as PID 1, the capabilities added and dropped, the device, the
 * size of {@code /dev/shm} and the tmpfs mount, as ECS hands each of them to Docker.
 */
@QuarkusTest
@TestProfile(ScopedServiceSettingsProfile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class EcsLinuxParametersDockerNightlyIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String ECS_CT = "application/x-amz-json-1.1";
    private static final String ECS_TARGET = "AmazonEC2ContainerServiceV20141113.";
    private static final long MIB = 1024L * 1024L;

    @Inject
    EcsService ecsService;

    @Inject
    DockerClient dockerClient;

    private String clusterName;
    private String taskArn;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void requireDocker() throws InterruptedException {
        Assumptions.assumeTrue(DockerAvailability.isAvailable(),
                "Docker daemon must be available for the ECS container test");
    }

    @AfterEach
    void stopTask() {
        if (taskArn != null) {
            ecsService.stopTask(clusterName, taskArn, "test teardown", REGION);
        }
    }

    @Test
    void fargateRunTaskAndSpotServiceGetTheDefaultOpenFileLimits() {
        String name = "nofile-" + UUID.randomUUID();
        String subnet = Ec2Service.defaultSubnetId(REGION, "a", "000000000000");
        NetworkConfiguration network = NetworkConfiguration.builder()
                .awsvpcConfiguration(vpc -> vpc.subnets(subnet)).build();
        try (EcsClient ecs = AwsTestClients.create(EcsClient.builder(), "test", Region.US_EAST_1)) {
            ecs.createCluster(request -> request.clusterName(name).capacityProviders("FARGATE_SPOT"));
            try {
                String definition = ecs.registerTaskDefinition(request -> request.family(name)
                        .networkMode("awsvpc").requiresCompatibilitiesWithStrings("FARGATE").cpu("256").memory("512")
                        .containerDefinitions(app -> app.name("worker").image(TestImages.BUSYBOX)
                                .command("sleep", "120").stopTimeout(2)))
                        .taskDefinition().taskDefinitionArn();
                try {
                    String task = ecs.runTask(request -> request.cluster(name).taskDefinition(definition)
                            .launchType("FARGATE").networkConfiguration(network)).tasks().getFirst().taskArn();
                    try {
                        assertFargateLimits(ecs, name, task, null);
                    } finally {
                        ecs.stopTask(request -> request.cluster(name).task(task));
                    }
                    ecs.createService(request -> request.cluster(name).serviceName(name).taskDefinition(definition)
                            .desiredCount(1).networkConfiguration(network)
                            .capacityProviderStrategy(item -> item.capacityProvider("FARGATE_SPOT").weight(1)));
                    try {
                        List<String> tasks = await().atMost(Duration.ofMinutes(2)).until(
                                () -> ecs.listTasks(request -> request.cluster(name).serviceName(name)).taskArns(),
                                arns -> arns.size() == 1);
                        assertFargateLimits(ecs, name, tasks.getFirst(), "FARGATE_SPOT");
                    } finally {
                        ecs.deleteService(request -> request.cluster(name).service(name).force(true));
                    }
                } finally {
                    ecs.deregisterTaskDefinition(request -> request.taskDefinition(definition));
                    ecs.deleteTaskDefinitions(request -> request.taskDefinitions(definition));
                }
            } finally {
                ecs.deleteCluster(request -> request.cluster(name));
            }
        }
    }

    private void assertFargateLimits(EcsClient ecs, String cluster, String arn, String provider) {
        Task running = awaitLastStatus(
                () -> ecs.describeTasks(request -> request.cluster(cluster).tasks(arn)).tasks().getFirst(),
                Task::lastStatus, Duration.ofMinutes(2), "RUNNING", "STOPPED");
        assertEquals("RUNNING", running.lastStatus(), running.stoppedReason());
        assertEquals("FARGATE", running.launchTypeAsString());
        assertEquals(provider, running.capacityProviderName());
        String id = running.containers().getFirst().runtimeId();
        assertArrayEquals(new Ulimit[] {new Ulimit("nofile", 65535L, 65535L)},
                dockerClient.inspectContainerCmd(id).exec().getHostConfig().getUlimits());
    }

    @Test
    void theContainerRunsWithItsLinuxParameters() {
        String family = "linux-params-" + UUID.randomUUID().toString().substring(0, 8);
        String taskDefinitionArn = given().contentType(ECS_CT)
                .header("X-Amz-Target", ECS_TARGET + "RegisterTaskDefinition")
                .body("""
                        {
                          "family": "%s",
                          "requiresCompatibilities": ["EC2"],
                          "networkMode": "bridge",
                          "containerDefinitions": [{
                            "name": "worker",
                            "image": "%s",
                            "memory": 256,
                            "command": ["sleep", "120"],
                            "linuxParameters": {
                              "initProcessEnabled": true,
                              "capabilities": {"add": ["SYS_PTRACE"], "drop": ["NET_RAW"]},
                              "devices": [{"hostPath": "/dev/null", "containerPath": "/dev/floci-null",
                                           "permissions": ["read"]}],
                              "sharedMemorySize": 128,
                              "tmpfs": [{"containerPath": "/scratch", "size": 16, "mountOptions": ["noexec"]}]
                            },
                            "ulimits": [{"name": "nofile", "softLimit": 1024, "hardLimit": 2048}]
                          }]
                        }
                        """.formatted(family, TestImages.BUSYBOX))
                .when().post("/").then().statusCode(200)
                .extract().path("taskDefinition.taskDefinitionArn");

        clusterName = family;
        ecsService.createCluster(clusterName, REGION);
        EcsTask task = ecsService.runTask(clusterName, taskDefinitionArn, 1,
                null, null, null, null, null, REGION).getFirst();
        taskArn = task.getTaskArn();
        EcsTask described = awaitLastStatus(
                () -> ecsService.describeTasks(clusterName, List.of(taskArn), REGION).getFirst(),
                EcsTask::getLastStatus, Duration.ofMinutes(2), "RUNNING", "STOPPED");
        assertEquals("RUNNING", described.getLastStatus(), "the container must be up: " + described.getStoppedReason());
        String containerId = described.getContainers().getFirst().getRuntimeId();

        InspectContainerResponse inspected = dockerClient.inspectContainerCmd(containerId).exec();
        HostConfig hostConfig = inspected.getHostConfig();
        assertEquals(Boolean.TRUE, hostConfig.getInit(), "initProcessEnabled is docker run --init");
        assertArrayEquals(new Capability[] {Capability.SYS_PTRACE}, hostConfig.getCapAdd());
        assertArrayEquals(new Capability[] {Capability.NET_RAW}, hostConfig.getCapDrop());
        assertArrayEquals(new Device[] {new Device("r", "/dev/floci-null", "/dev/null")}, hostConfig.getDevices());
        assertEquals(128 * MIB, hostConfig.getShmSize());
        assertEquals(Map.of("/scratch", "noexec,size=16m"), hostConfig.getTmpFs());
        assertArrayEquals(new Ulimit[] {new Ulimit("nofile", 1024L, 2048L)}, hostConfig.getUlimits(),
                "ulimits are docker run --ulimit");

        TopContainerResponse top = dockerClient.topContainerCmd(containerId).exec();
        int command = Arrays.asList(top.getTitles()).indexOf("CMD");
        assertTrue(command >= 0, Arrays.toString(top.getTitles()));
        assertTrue(top.getProcesses()[0][command].contains("docker-init"),
                "PID 1 is the init process, with the command under it: " + Arrays.deepToString(top.getProcesses()));
    }

    @Test
    void privilegedEc2ContainerRunsWithDockerPrivilege() {
        String family = "privileged-" + UUID.randomUUID().toString().substring(0, 8);
        String taskDefinitionArn = given().contentType(ECS_CT)
                .header("X-Amz-Target", ECS_TARGET + "RegisterTaskDefinition")
                .body("""
                        {
                          "family": "%s",
                          "requiresCompatibilities": ["EC2"],
                          "networkMode": "bridge",
                          "containerDefinitions": [{
                            "name": "worker",
                            "image": "%s",
                            "memory": 256,
                            "command": ["sleep", "120"],
                            "privileged": true
                          }]
                        }
                        """.formatted(family, TestImages.BUSYBOX))
                .when().post("/").then().statusCode(200)
                .extract().path("taskDefinition.taskDefinitionArn");

        clusterName = family;
        ecsService.createCluster(clusterName, REGION);
        EcsTask task = ecsService.runTask(clusterName, taskDefinitionArn, 1,
                null, null, null, null, null, REGION).getFirst();
        taskArn = task.getTaskArn();
        EcsTask described = awaitLastStatus(
                () -> ecsService.describeTasks(clusterName, List.of(taskArn), REGION).getFirst(),
                EcsTask::getLastStatus, Duration.ofMinutes(2), "RUNNING", "STOPPED");
        assertEquals("RUNNING", described.getLastStatus(), "the container must be up: " + described.getStoppedReason());

        String containerId = described.getContainers().getFirst().getRuntimeId();
        InspectContainerResponse inspected = dockerClient.inspectContainerCmd(containerId).exec();
        assertEquals(Boolean.TRUE, inspected.getHostConfig().getPrivileged());
    }
}
