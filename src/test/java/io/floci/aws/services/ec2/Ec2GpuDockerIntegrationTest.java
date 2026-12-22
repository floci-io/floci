package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.testing.ContainerBackedEc2Profile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Proves an EC2 GPU instance type reaches a real GPU, end to end through {@code RunInstances}
 * rather than through the container layer directly, keeps it across a stop and start, and holds it
 * against a second instance until it is terminated.
 *
 * <p>Opt-in for the same reason as {@link
 * io.floci.aws.core.common.docker.ContainerGpuDockerIntegrationTest}: it needs hardware no CI
 * runner has. Run it with {@code -Dgpu.integration.enabled=true} on a host with a GPU, naming the
 * device the same way the feature's own configuration does:
 *
 * <pre>
 * ./mvnw test -Dtest=Ec2GpuDockerIntegrationTest \
 *     -Dgpu.integration.enabled=true \
 *     -Dgpu.integration.cdi-device=nvidia.com/gpu=GPU-&lt;uuid&gt;
 * </pre>
 *
 * <p>Without the flag it skips, leaving {@link Ec2GpuResolverTest} and {@link Ec2GpuIntegrationTest}
 * as the coverage that runs by default. Those pin every path that refuses a request; this pins the
 * one that honours it.
 *
 * <p>The instance runs the default Amazon Linux image, not a CUDA one: the NVIDIA runtime injects
 * {@code nvidia-smi} and the driver libraries alongside the device, so their absence is the
 * clearest sign that nothing was attached. The assertion is the exit code of {@code nvidia-smi -L}
 * run in the instance's container.
 *
 * <p>With no device named the profile asks for GPUs using the count form, which is the shape to run
 * against Docker. Podman accepts that form and attaches nothing (containers/podman#22645), so that
 * combination fails here by design, which is the same reason {@code mode} defaults to {@code cdi}.
 */
@QuarkusTest
// Covers an image pull and several launches, stops and starts, past the suite's 2-minute default.
@Timeout(value = 10, unit = TimeUnit.MINUTES)
@TestProfile(ContainerBackedEc2Profile.class)
class Ec2GpuDockerIntegrationTest {

    private static final Logger LOG = Logger.getLogger(Ec2GpuDockerIntegrationTest.class);

    private static final String ENABLED_PROPERTY = "gpu.integration.enabled";
    private static final String CDI_DEVICE_PROPERTY = ContainerBackedEc2Profile.EC2_GPU_CDI_DEVICE_PROPERTY;
    private static final String REGION = "us-east-1";

    @Inject
    Ec2Service ec2Service;

    @Inject
    DockerClient dockerClient;

    @BeforeEach
    void requireGpuEnabledDaemon() {
        Assumptions.assumeTrue(Boolean.getBoolean(ENABLED_PROPERTY),
                "GPU hardware tests are opt-in: run with -D" + ENABLED_PROPERTY + "=true on a host with a GPU");
        Assumptions.assumeTrue(isDockerAvailable(),
                "A container daemon must be available for GPU integration tests");
    }

    @Test
    void gpuInstanceTypeSeesItsGpuAndKeepsItAcrossAStopAndStart() {
        Instance instance = launch("g5.xlarge");
        String instanceId = instance.getInstanceId();
        try {
            ec2Service.awaitContainerLaunch(instance);
            assertSeesTheRequestedGpu(instance, "after launch");

            ec2Service.stopInstances(REGION, List.of(instanceId));
            awaitState(instanceId, "stopped");
            ec2Service.startInstances(REGION, List.of(instanceId));
            awaitState(instanceId, "running");
            assertSeesTheRequestedGpu(instance, "after a stop and start");
        } finally {
            terminate(instanceId);
        }
    }

    /**
     * On a host with one allowed card: the first one-GPU instance holds it, a second launch is
     * refused while the first lives, and once the first is terminated a new launch gets the card.
     * Needs {@code cdi} mode, the only mode in which Floci knows which device an instance holds.
     */
    @Test
    void aSecondInstanceIsRefusedTheCardTheFirstHoldsUntilTheFirstIsTerminated() {
        String cdiDevice = System.getProperty(CDI_DEVICE_PROPERTY);
        Assumptions.assumeTrue(cdiDevice != null && !cdiDevice.isBlank(),
                "Reserving a card needs cdi mode: name one device with -D" + CDI_DEVICE_PROPERTY);

        Instance first = launch("g4dn.xlarge");
        try {
            ec2Service.awaitContainerLaunch(first);
            assertSeesTheRequestedGpu(first, "after launch");

            AwsException refused = assertThrows(AwsException.class, () -> launch("g4dn.xlarge"));
            assertEquals("InsufficientInstanceCapacity", refused.getErrorCode());
            assertTrue(refused.getMessage().contains("other instances hold the rest"), refused.getMessage());
        } finally {
            terminate(first.getInstanceId());
        }

        Instance second = launch("g4dn.xlarge");
        try {
            ec2Service.awaitContainerLaunch(second);
            assertSeesTheRequestedGpu(second, "after the instance holding the card was terminated");
        } finally {
            terminate(second.getInstanceId());
        }
    }

    private Instance launch(String instanceType) {
        return ec2Service.runInstances(REGION, "ami-amazonlinux2023", instanceType, 1, 1, null,
                List.of(), null, null, List.of(), null, null).getInstances().getFirst();
    }

    /** Terminates the instance and waits until it no longer holds its card or leaves a container behind. */
    private void terminate(String instanceId) {
        ec2Service.terminateInstances(REGION, List.of(instanceId));
        awaitState(instanceId, "terminated");
        awaitContainersRemoved(instanceId);
    }

    private void assertSeesTheRequestedGpu(Instance instance, String when) {
        ContainerExec.Result result = ContainerExec.runMerged(dockerClient, instance.getDockerContainerId(),
                new String[]{"nvidia-smi", "-L"}, 60);
        String output = result.summary();
        assertEquals(0, result.exitCode(), instance.getInstanceType() + " did not reach a GPU " + when + ": " + output);
        // `nvidia-smi -L` prints one "GPU <n>: <name> (UUID: GPU-...)" line per visible device.
        assertTrue(output.contains("GPU"), "no GPU listed in the instance " + when + ": " + output);
        String cdiDevice = System.getProperty(CDI_DEVICE_PROPERTY);
        if (cdiDevice != null && !cdiDevice.isBlank()) {
            String uuid = cdiDevice.substring(cdiDevice.indexOf('=') + 1);
            assertTrue(output.contains(uuid), "the instance saw a device other than the one requested: " + output);
        }
        LOG.infov("GPU visible to EC2 instance {0} {1}: {2}", instance.getInstanceId(), when, output.trim());
    }

    private void awaitState(String instanceId, String state) {
        await().atMost(Duration.ofMinutes(2)).pollInterval(Duration.ofMillis(500))
                .until(() -> ec2Service.getInstance(REGION, instanceId)
                        .map(found -> state.equals(found.getState().getName()))
                        .orElse(false));
    }

    /**
     * TerminateInstances returns before the teardown has run, and the test JVM can exit first,
     * leaving the instance's container or its network namespace helper on the daemon. Both carry
     * the instance id in their name.
     */
    private void awaitContainersRemoved(String instanceId) {
        await().atMost(Duration.ofMinutes(1)).pollInterval(Duration.ofMillis(500))
                .until(() -> dockerClient.listContainersCmd().withShowAll(true)
                        .withNameFilter(List.of(instanceId)).exec().isEmpty());
    }

    private boolean isDockerAvailable() {
        try {
            dockerClient.pingCmd().exec();
            return true;
        } catch (Exception e) {
            LOG.warn("No container daemon available for the EC2 GPU integration test", e);
            return false;
        }
    }
}
