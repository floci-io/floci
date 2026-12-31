package io.floci.aws.services.eks;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.ClusterStatus;
import io.floci.aws.services.eks.model.Update;
import io.floci.aws.services.eks.model.UpdateClusterVersionRequest;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.EksPodIdentityProfile;
import io.floci.aws.testing.EksTestNode;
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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * UpdateClusterVersion on a real k3s node: the API server answers with the new version, and the objects made on the
 * old one are still there.
 */
@QuarkusTest
@TestProfile(EksPodIdentityProfile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class EksVersionUpdateDockerNightlyIntegrationTest {

    private static final Logger LOG = Logger.getLogger(EksVersionUpdateDockerNightlyIntegrationTest.class);
    private static final String ACCOUNT = "000000000000";

    @Inject
    DockerClient dockerClient;

    @Inject
    EksClusterManager eksClusterManager;

    @Inject
    EksService eksService;

    @Inject
    EksAddonService addons;

    private Cluster cluster;

    @BeforeEach
    void requireDocker() {
        boolean available = DockerAvailability.answers(dockerClient);
        if (!available) {
            LOG.warn("Docker is not available; skipping EksVersionUpdateDockerNightlyIntegrationTest");
        }
        Assumptions.assumeTrue(available, "Docker must be available for the version update test");
    }

    @AfterEach
    void tearDown() {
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
    @Timeout(value = 12, unit = TimeUnit.MINUTES)
    void theClusterRunsTheNextVersionWithItsObjects() {
        cluster = EksTestNode.cluster(ACCOUNT, "version-" + UUID.randomUUID().toString().substring(0, 8));
        cluster.setVersion("1.35");
        cluster.setExplicitVersion(true);
        cluster.setPlatformVersion("eks.1");
        EksTestNode node = EksTestNode.start(dockerClient, eksClusterManager, cluster, Duration.ofSeconds(120));
        cluster.setStatus(ClusterStatus.ACTIVE);
        eksService.putClusterForAccount(ACCOUNT, cluster);
        assertTrue(serverVersion(node).startsWith("v1.35."), serverVersion(node));
        node.kubectlOutput("create", "configmap", "kept", "--from-literal=made-on=1.35");
        String oldContainer = cluster.getContainerId();

        Update started = eksService.updateClusterVersion(cluster.getName(),
                new UpdateClusterVersionRequest("1.36", null, null));

        assertEquals("InProgress", started.status());
        assertEquals(ClusterStatus.UPDATING, cluster.getStatus());
        await("version update finished").atMost(Duration.ofMinutes(8)).pollInterval(Duration.ofSeconds(2))
                .until(() -> !"InProgress".equals(addons.describeUpdate(cluster, started.id(), null).status()));
        assertEquals("Successful", addons.describeUpdate(cluster, started.id(), null).status());
        assertEquals(ClusterStatus.ACTIVE, cluster.getStatus());
        assertEquals("1.36", cluster.getVersion());
        assertNotEquals(oldContainer, cluster.getContainerId());
        assertTrue(serverVersion(node).startsWith("v1.36."), serverVersion(node));
        assertEquals("1.35", node.kubectlOutput("get", "configmap", "kept", "-o", "jsonpath={.data.made-on}"));
    }

    private static String serverVersion(EksTestNode node) {
        return node.kubectlOutput("get", "--raw", "/version").replaceAll("(?s).*\"gitVersion\":\\s*\"([^\"]+)\".*", "$1");
    }
}
