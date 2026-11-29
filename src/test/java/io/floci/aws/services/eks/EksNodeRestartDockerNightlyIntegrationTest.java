package io.floci.aws.services.eks;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.Ec2VolumeBlockDeviceManager;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.Volume;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.ClusterStatus;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.EksTestNode;
import io.floci.aws.testing.IndependentServiceSettingsProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An EKS cluster's k3s node on a real container: killed outside Floci, as k3s crashing ends it, it runs again as the
 * same container, with the device of the EBS volume attached to it made again. Runs on
 * {@link IndependentServiceSettingsProfile}, whose EC2 attaches volumes as block devices; the node is started through
 * {@link EksClusterManager}, which runs a k3s container whatever the EKS mock setting.
 */
@QuarkusTest
@TestProfile(IndependentServiceSettingsProfile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class EksNodeRestartDockerNightlyIntegrationTest {

    private static final Logger LOG = Logger.getLogger(EksNodeRestartDockerNightlyIntegrationTest.class);
    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String DEVICE = "/dev/xvdf";

    @Inject
    DockerClient dockerClient;

    @Inject
    EksClusterManager eksClusterManager;

    @Inject
    EksService eksService;

    @Inject
    Ec2Service ec2Service;

    @Inject
    Ec2VolumeBlockDeviceManager volumeBlockDevices;

    private Cluster cluster;
    private String volumeId;

    @BeforeEach
    void requireDocker() {
        boolean available = DockerAvailability.answers(dockerClient) && volumeBlockDevices.isAvailable();
        if (!available) {
            LOG.warn("Docker or EBS block devices are not available; skipping EksNodeRestartDockerNightlyIntegrationTest");
        }
        Assumptions.assumeTrue(available, "Docker and EBS block devices must be available for the node restart test");
    }

    @AfterEach
    void tearDown() {
        if (volumeId != null) {
            try {
                ec2Service.detachVolume(REGION, volumeId, null, null, true);
            } catch (Exception e) {
                LOG.debugv("Ignoring detach error during test cleanup: {0}", e.getMessage());
            }
            try {
                ec2Service.deleteVolume(REGION, volumeId);
            } catch (Exception e) {
                LOG.debugv("Ignoring delete volume error during test cleanup: {0}", e.getMessage());
            }
        }
        if (cluster != null) {
            try {
                eksService.deleteClusterForAccount(ACCOUNT, cluster.getName());
            } catch (Exception e) {
                LOG.warnv("Failed to delete the test cluster: {0}", e.getMessage());
            }
            try {
                eksClusterManager.stopCluster(cluster);
            } catch (Exception e) {
                LOG.warnv("Failed to stop test cluster: {0}", e.getMessage());
            }
        }
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.MINUTES)
    void aNodeKilledOutsideFlociRunsAgainWithItsVolumesDevice() {
        cluster = EksTestNode.cluster(ACCOUNT, "restart-" + UUID.randomUUID().toString().substring(0, 8));
        EksTestNode.start(dockerClient, eksClusterManager, cluster, Duration.ofSeconds(120));
        // Stored, as EksService, which handles a node's exit, only starts an existing cluster's node again.
        cluster.setStatus(ClusterStatus.ACTIVE);
        eksService.putClusterForAccount(ACCOUNT, cluster);
        String containerId = cluster.getContainerId();
        Instance node = eksClusterManager.listInstances(ACCOUNT, REGION).stream()
                .filter(instance -> containerId.equals(instance.getDockerContainerId()))
                .findFirst().orElseThrow();
        // Attached as the EBS CSI driver's AttachVolume attaches it: through EC2, to the node's instance.
        Volume volume = ec2Service.createVolume(REGION, node.getPlacement().getAvailabilityZone(), "gp3", 1, false,
                3000, 125, null, null);
        volumeId = volume.getVolumeId();
        ec2Service.attachVolume(REGION, volumeId, node.getInstanceId(), DEVICE);
        assertEquals(0, deviceCheck(containerId).exitCode(), "the device after the attach");

        // An exit Floci didn't make.
        dockerClient.killContainerCmd(containerId).exec();

        await("node container running again").atMost(Duration.ofMinutes(3)).pollInterval(Duration.ofSeconds(2))
                .until(() -> Boolean.TRUE.equals(dockerClient.inspectContainerCmd(containerId).exec()
                        .getState().getRunning()));
        await("volume device made again").atMost(Duration.ofMinutes(2)).pollInterval(Duration.ofSeconds(2))
                .until(() -> deviceCheck(containerId).exitCode() == 0);
        assertEquals(containerId, cluster.getContainerId());
        // The setup executed in the node (NAT rules, routes, log follower) is made again once its API server answers:
        // EksService's readiness poller asks isReady, which starts it, until the node is ready, then finalizes it and
        // marks the restart done.
        await("restarted node set up and finalized again").atMost(Duration.ofMinutes(3))
                .pollInterval(Duration.ofSeconds(2))
                .until(() -> !eksClusterManager.nodeRestarted(cluster)
                        && !eksClusterManager.awaitingGuestSetup(containerId));
        assertEquals(ClusterStatus.ACTIVE, cluster.getStatus());
    }

    private ContainerExec.Result deviceCheck(String containerId) {
        return eksClusterManager.execInContainerForResult(containerId,
                new String[]{"sh", "-c", "test -b " + DEVICE}, 15);
    }
}
