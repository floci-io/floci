package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.model.Frame;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.IndependentServiceSettingsProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A minimal guest has no init to start sshd, so Floci starts it, and must do so again each time the
 * container comes back up, as an AMI's init does on every boot on EC2.
 */
@QuarkusTest
@TestProfile(IndependentServiceSettingsProfile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
@Timeout(value = 10, unit = TimeUnit.MINUTES)
class Ec2SshdRestartDockerNightlyIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String KEY_NAME = "sshd-restart-key";

    @Inject
    Ec2Service ec2Service;

    @Inject
    DockerClient dockerClient;

    @BeforeEach
    void requireDocker() {
        assumeTrue(DockerAvailability.answers(dockerClient), "Docker must be available for EC2 sshd tests");
    }

    @Test
    void sshdRunsAgainAfterARebootAndAfterAStopAndStart() {
        ec2Service.createKeyPair(REGION, KEY_NAME);
        Instance instance = ec2Service.runInstances(REGION, "ami-alpine", "t3.micro", 1, 1, KEY_NAME, List.of(),
                null, null, List.of(), null, null).getInstances().getFirst();
        String instanceId = instance.getInstanceId();
        try {
            ec2Service.awaitContainerLaunch(instance);
            awaitSshd(instanceId);

            ec2Service.rebootInstances(REGION, List.of(instanceId));
            awaitSshd(instanceId);

            ec2Service.stopInstances(REGION, List.of(instanceId));
            await().atMost(Duration.ofSeconds(60)).until(() -> "stopped".equals(current(instanceId).getState().getName()));
            ec2Service.startInstances(REGION, List.of(instanceId));
            await().atMost(Duration.ofSeconds(60)).until(() -> "running".equals(current(instanceId).getState().getName()));
            awaitSshd(instanceId);
        } finally {
            ec2Service.terminateInstances(REGION, List.of(instanceId));
            await().atMost(Duration.ofSeconds(60))
                    .until(() -> "terminated".equals(current(instanceId).getState().getName()));
            ec2Service.deleteKeyPair(REGION, KEY_NAME, null);
        }
    }

    /** sshd daemonizes, so a running process is what a reboot or a stop and start would have lost. */
    private void awaitSshd(String instanceId) {
        await().atMost(Duration.ofSeconds(120)).pollInterval(Duration.ofSeconds(1))
                .until(() -> sshdRunning(current(instanceId).getDockerContainerId()));
    }

    private boolean sshdRunning(String containerId) throws InterruptedException {
        if (containerId == null) {
            return false;
        }
        try {
            String execId = dockerClient.execCreateCmd(containerId).withAttachStdout(true).withAttachStderr(true)
                    .withCmd("pidof", "sshd").exec().getId();
            if (!dockerClient.execStartCmd(execId).exec(new ResultCallback.Adapter<Frame>())
                    .awaitCompletion(10, TimeUnit.SECONDS)) {
                return false;
            }
            Long exitCode = dockerClient.inspectExecCmd(execId).exec().getExitCodeLong();
            return exitCode != null && exitCode == 0L;
        } catch (RuntimeException expected) {
            // The container is restarting or not up yet; the next poll asks again.
            return false;
        }
    }

    private Instance current(String instanceId) {
        return ec2Service.describeInstances(REGION, List.of(instanceId), Map.of()).getFirst()
                .getInstances().getFirst();
    }
}
