package io.floci.aws.services.eks;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.model.Container;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.Ec2VolumeBlockDeviceManager;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.Volume;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.ClusterStatus;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.EksTestNode;
import io.floci.aws.testing.IndependentServiceSettingsProfile;
import io.floci.core.docker.ContainerExec;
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
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An EKS cluster's k3s node on a real container: killed outside Floci, as k3s crashing ends it, it runs again as the
 * same container, with the device of the EBS volume attached to it made again. Killed before its cluster was ever
 * ready, it is made again on fresh data, but only if its data volume was made for that cluster. Runs on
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
    private static final String MARKER = "/var/lib/rancher/k3s/first-start";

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
        boolean available = DockerAvailability.answers(dockerClient);
        if (!available) {
            LOG.warn("Docker is not available; skipping EksNodeRestartDockerNightlyIntegrationTest");
        }
        Assumptions.assumeTrue(available, "Docker must be available for the node restart test");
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
        Assumptions.assumeTrue(volumeBlockDevices.isAvailable(), "EBS block devices must be available");
        // Recorded from its start: a node that k3s ends by itself before that is made again too.
        startRecordedCluster(newCluster("restart-"));
        awaitActive();
        String containerId = cluster.getContainerId();
        Instance node = nodeInstance(containerId).orElseThrow();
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

    @Test
    @Timeout(value = 10, unit = TimeUnit.MINUTES)
    void aNodeKilledBeforeItsClusterWasReadyIsMadeAgainOnFreshDataAndTheClusterBecomesActive() {
        startRecordedCluster(newCluster("early-exit-"));
        String first = cluster.getContainerId();
        assertEquals(0, inNode(first, "touch " + MARKER).exitCode(), "a file in the first data volume");

        String second = killAndAwaitANewNode(first);

        assertTrue(container(first).isEmpty(), "the exited container is removed");
        assertNotEquals(0, inNode(second, "test -e " + MARKER).exitCode(), "the data volume is a new one");
        awaitActive();
        assertEquals(second, cluster.getContainerId());
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.MINUTES)
    void aNodeKilledEveryTimeBeforeItsClusterWasReadyLeavesTheClusterFailed() {
        startRecordedCluster(newCluster("failing-exit-"));
        for (int restart = 0; restart < EksClusterManager.MAX_NODE_RESTARTS; restart++) {
            killAndAwaitANewNode(cluster.getContainerId());
        }

        dockerClient.killContainerCmd(cluster.getContainerId()).exec();

        await("cluster FAILED").atMost(Duration.ofMinutes(2)).pollInterval(Duration.ofSeconds(1))
                .until(() -> cluster.getStatus() == ClusterStatus.FAILED);
    }

    /** A volume that was there before the cluster, as DeleteCluster keeps one, stays, and the node uses it again. */
    @Test
    @Timeout(value = 10, unit = TimeUnit.MINUTES)
    void aNodeKilledOnADataVolumeThatWasThereBeforeStartsAgainOnIt() {
        Cluster created = newCluster("kept-data-");
        dockerClient.createVolumeCmd().withName(eksClusterManager.clusterResourceName(created)).exec();
        startRecordedCluster(created);
        String node = cluster.getContainerId();
        assertEquals(0, inNode(node, "touch " + MARKER).exitCode(), "a file in the data volume");

        dockerClient.killContainerCmd(node).exec();

        await("node started again").atMost(Duration.ofMinutes(2)).pollInterval(Duration.ofMillis(200))
                .until(() -> eksClusterManager.nodeRestarted(cluster));
        assertEquals(node, cluster.getContainerId());
        assertEquals(0, inNode(node, "test -e " + MARKER).exitCode(), "the data volume is the one it had");
    }

    private static Cluster newCluster(String prefix) {
        return EksTestNode.cluster(ACCOUNT, prefix + UUID.randomUUID().toString().substring(0, 8));
    }

    /** Stores {@code created} as CREATING, as CreateCluster does, and starts its node. */
    private void startRecordedCluster(Cluster created) {
        cluster = created;
        cluster.setStatus(ClusterStatus.CREATING);
        eksService.putClusterForAccount(ACCOUNT, cluster);
        eksClusterManager.startCluster(cluster);
    }

    private void awaitActive() {
        await("cluster ACTIVE").atMost(Duration.ofMinutes(4)).pollInterval(Duration.ofSeconds(3))
                .until(() -> cluster.getStatus() == ClusterStatus.ACTIVE);
    }

    /** The new node's container, once it is the cluster's instance: killed earlier, its start would fail. */
    private String killAndAwaitANewNode(String containerId) {
        dockerClient.killContainerCmd(containerId).exec();
        await("node made again").atMost(Duration.ofMinutes(2)).pollInterval(Duration.ofMillis(200))
                .until(() -> !containerId.equals(cluster.getContainerId())
                        && nodeInstance(cluster.getContainerId()).isPresent());
        return cluster.getContainerId();
    }

    private Optional<Instance> nodeInstance(String containerId) {
        return eksClusterManager.listInstances(ACCOUNT, REGION).stream()
                .filter(instance -> containerId != null && containerId.equals(instance.getDockerContainerId()))
                .findFirst();
    }

    /** The container, running or not, if Docker has it. */
    private List<Container> container(String containerId) {
        return dockerClient.listContainersCmd().withIdFilter(List.of(containerId)).withShowAll(true).exec();
    }

    private ContainerExec.Result inNode(String containerId, String command) {
        return eksClusterManager.execInContainerForResult(containerId, new String[]{"sh", "-c", command}, 15);
    }

    private ContainerExec.Result deviceCheck(String containerId) {
        return inNode(containerId, "test -b " + DEVICE);
    }
}
