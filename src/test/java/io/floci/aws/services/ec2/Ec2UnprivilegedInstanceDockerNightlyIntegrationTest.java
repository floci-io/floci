package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.TestImages;
import io.floci.core.docker.ContainerExec;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * An instance launched with security groups not enforced, and no operator opt-in, runs in an unprivileged container,
 * cannot change its own network, and still reads its metadata through IMDSv2 at the link-local address. Its own host
 * name leads to its private address.
 */
@QuarkusTest
@TestProfile(VpcPeeringDockerNightlyIntegrationTest.Profile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class Ec2UnprivilegedInstanceDockerNightlyIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String IMDS_CLIENT = """
            from urllib.request import ProxyHandler, Request, build_opener
            opener = build_opener(ProxyHandler({}))
            endpoint = "http://169.254.169.254"
            token = opener.open(Request(endpoint + "/latest/api/token", method="PUT",
                headers={"X-aws-ec2-metadata-token-ttl-seconds": "60"}), timeout=2).read().decode()
            print(opener.open(Request(endpoint + "/latest/meta-data/instance-id",
                headers={"X-aws-ec2-metadata-token": token}), timeout=2).read().decode())
            """;

    private static final String OWN_ADDRESSES = "import socket; print(*sorted({found[4][0] for found in "
            + "socket.getaddrinfo(socket.gethostname(), 80, socket.AF_INET)}))";

    @Inject
    Ec2Service ec2;
    @Inject
    DockerClient docker;
    @InjectMock
    AmiImageResolver images;

    // Catches: an instance container created privileged without the opt-in, or one whose metadata endpoint is never
    // set up now that the guest has no capability to add the address or the redirect itself.
    @Test
    void anInstanceRunsUnprivilegedAndStillReadsItsMetadata() {
        DockerAvailability.assumeLinuxDocker(docker);
        when(images.resolveImage(anyString())).thenReturn(ResolvedAmiImage.minimal(TestImages.PYTHON_ALPINE));
        Instance instance = ec2.runInstances(REGION, "ami-alpine", "t3.micro", 1, 1,
                null, List.of(), null, null, List.of(), null, null).getInstances().getFirst();
        try {
            ec2.awaitContainerLaunch(instance);
            assertEquals("running", instance.getState().getName());
            String containerId = instance.getDockerContainerId();
            assertFalse(Boolean.TRUE.equals(docker.inspectContainerCmd(containerId).exec()
                    .getHostConfig().getPrivileged()), "instance container is privileged");

            AtomicReference<ContainerExec.Result> imds = new AtomicReference<>();
            await().atMost(Duration.ofSeconds(90)).pollInterval(Duration.ofSeconds(2)).until(() -> {
                imds.set(ContainerExec.runMerged(docker, containerId, new String[]{"python", "-c", IMDS_CLIENT}, 10));
                return imds.get().exitCode() == 0;
            });
            assertTrue(imds.get().stdout().contains(instance.getInstanceId()), imds.get().summary());

            ContainerExec.Result link = ContainerExec.runMerged(docker, containerId,
                    new String[]{"ip", "link", "add", "floci-probe", "type", "dummy"}, 10);
            assertNotEquals(0, link.exitCode(), "an unprivileged guest added a network link: " + link.summary());
        } finally {
            ec2.terminateInstances(REGION, List.of(instance.getInstanceId()));
            await().atMost(Duration.ofSeconds(30)).until(() -> "terminated".equals(instance.getState().getName()));
        }
    }

    // Catches: the bridge address Docker's hosts file gives the instance's own name, which peers in the VPC cannot
    // reach, left in at launch, or back after a stop and start, for which Docker writes that file again.
    @Test
    void anInstancesOwnNameLeadsToItsPrivateAddressAlsoAfterAStopAndStart() {
        DockerAvailability.assumeLinuxDocker(docker);
        when(images.resolveImage(anyString())).thenReturn(ResolvedAmiImage.minimal(TestImages.PYTHON_ALPINE));
        Instance instance = ec2.runInstances(REGION, "ami-alpine", "t3.micro", 1, 1,
                null, List.of(), null, null, List.of(), null, null).getInstances().getFirst();
        try {
            ec2.awaitContainerLaunch(instance);
            String privateAddress = instance.getPrivateIpAddress();
            awaitOwnAddress(instance, privateAddress);

            ec2.stopInstances(REGION, List.of(instance.getInstanceId()));
            awaitState(instance, "stopped");
            ec2.startInstances(REGION, List.of(instance.getInstanceId()));
            awaitState(instance, "running");

            assertEquals(privateAddress, instance.getPrivateIpAddress());
            awaitOwnAddress(instance, privateAddress);
        } finally {
            ec2.terminateInstances(REGION, List.of(instance.getInstanceId()));
            awaitState(instance, "terminated");
        }
    }

    private void awaitOwnAddress(Instance instance, String expected) {
        await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofSeconds(1)).untilAsserted(() -> {
            ContainerExec.Result own = ContainerExec.runMerged(docker, instance.getDockerContainerId(),
                    new String[]{"python", "-c", OWN_ADDRESSES}, 10);
            assertEquals(expected, own.stdout().strip(), own.summary());
        });
    }

    private static void awaitState(Instance instance, String state) {
        await().atMost(Duration.ofSeconds(60)).until(() -> state.equals(instance.getState().getName()));
    }
}
