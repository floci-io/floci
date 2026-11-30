package io.floci.aws.services.eks;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.model.Frame;
import io.floci.aws.core.common.concurrent.SocketDeadline;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.core.common.docker.DockerHostResolver;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.LaunchTemplate;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.ClusterStatus;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.EcrRequests;
import io.floci.aws.testing.EcrTestImages;
import io.floci.aws.testing.EksTestNode;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RdsMockProfile;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Docker-gated integration test proving containerd registry host configuration via node group launch
 * template user data works end to end. Real EKS node groups configure containerd hosts (e.g.
 * pull-through cache mirrors with auth headers) by writing /etc/containerd/certs.d/&lt;host&gt;/hosts.toml
 * in launch template user data. Floci symlinks /etc/containerd/certs.d to k3s's containerd certs
 * directory (/var/lib/rancher/k3s/agent/etc/containerd/certs.d) before container start, so standard
 * user data works unchanged. A pod scheduled in the cluster pulls its image through the configured
 * host, with the custom header that registries.yaml could not express.
 *
 * <p>The real cluster comes from {@link RdsMockProfile}, which this class shares with the other
 * classes that run a k3s cluster, so it removes the cluster, node group and launch template it
 * creates.
 */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
// Bounded cluster/workload waits total 285 s; allow Docker setup and cleanup as well.
@Timeout(value = 6, unit = TimeUnit.MINUTES)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class EksRegistryHostsDockerNightlyIntegrationTest {

    private static final Logger LOG = Logger.getLogger(EksRegistryHostsDockerNightlyIntegrationTest.class);
    private static final String JSON = "application/json";
    private static final String POD = "registry-hosts-pod";
    // Not "000000000000": the generated ECR mirror only covers the default account, so this account's
    // registry host is only reachable at all because of the registry-hosts configuration below.
    private static final String IMAGE_ACCOUNT = "111122223333";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @ConfigProperty(name = "quarkus.http.test-port", defaultValue = "8081")
    int httpPort;

    @Inject
    DockerClient dockerClient;

    @Inject
    Ec2Service ec2Service;

    @Inject
    EksClusterManager eksClusterManager;

    @Inject
    EksService eksService;

    @Inject
    DockerHostResolver dockerHostResolver;

    String diagnosticClusterName;

    @BeforeEach
    void requireDocker() {
        boolean dockerAvailable = DockerAvailability.answers(dockerClient);
        if (!dockerAvailable) {
            LOG.warn("Docker daemon is not available; skipping EksRegistryHostsDockerNightlyIntegrationTest");
        }
        Assumptions.assumeTrue(dockerAvailable, "Docker daemon must be available for the registry-hosts integration test");
    }

    @Test
    void podPullsThroughRegistryHostConfiguredViaLaunchTemplateUserData() throws Exception {
        try {
            verifyRegistryHosts();
        } catch (Exception | AssertionError failure) {
            if (diagnosticClusterName != null) {
                captureDiagnostics(failure);
            }
            throw failure;
        }
    }

    private void captureDiagnostics(Throwable failure) {
        try {
            Cluster current = eksService.describeCluster(diagnosticClusterName);
            if (current.getContainerId() != null) {
                logPodDiagnostics(current.getContainerId());
            }
        } catch (RuntimeException diagnosticFailure) {
            failure.addSuppressed(diagnosticFailure);
            LOG.warnv(diagnosticFailure, "Could not capture cluster {0} before cleanup", diagnosticClusterName);
        }
    }

    void verifyRegistryHosts() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String clusterName = "reg-hosts-dock-" + suffix;
        String nodegroupName = "ng-" + suffix;
        String repo = "reg-hosts-it-" + suffix;
        String host = IMAGE_ACCOUNT + ".dkr.ecr.us-east-1.localhost:" + httpPort;
        String imageRef = host + "/" + repo + ":v1";

        // ECR answers a push to a repository nobody created with NAME_UNKNOWN, so the account creates it first.
        RestAssuredJsonUtils.configureAwsContentTypes();
        EcrRequests.ecr(IMAGE_ACCOUNT, "us-east-1", "CreateRepository", "{\"repositoryName\":\"" + repo + "\"}");
        cleanup.register(() -> EcrRequests.ecr(IMAGE_ACCOUNT, "us-east-1", "DeleteRepository",
                "{\"repositoryName\":\"" + repo + "\",\"force\":true}"));
        EcrTestImages.pushSleepImage(dockerClient, host, repo, "v1");

        diagnosticClusterName = clusterName;
        given().contentType(JSON)
                .body("{\"name\":\"" + clusterName + "\",\"roleArn\":"
                        + "\"arn:aws:iam::000000000000:role/eks-service-role\"}")
                .when().post("/clusters")
                .then().statusCode(200);
        cleanup.register(() -> eksService.deleteCluster(clusterName));

        Cluster cluster = eksService.describeCluster(clusterName);
        assertNotNull(cluster.getContainerId(), "Container ID must not be null");
        waitUntilReady(cluster);
        eksClusterManager.finalizeCluster(cluster);
        awaitNodeInitialized(EksTestNode.of(dockerClient, eksClusterManager, cluster), Instant.EPOCH);

        // Verify symlink was created before container started
        assertEquals(EksClusterManager.CONTAINERD_CERTS_TARGET, EksTestNode.of(dockerClient, eksClusterManager, cluster)
                .execOutput("readlink", "/etc/containerd/certs.d"));

        // Configure registry host via node group launch template user data
        String endpoint = "http://" + dockerHostResolver.resolve() + ":" + httpPort;
        String hostsToml = """
                server = "https://%s"

                [host."%s"]
                  capabilities = ["pull", "resolve"]
                  [host."%s".header]
                    "X-Floci-Test" = "registry-hosts"
                """.formatted(host, endpoint, endpoint).stripTrailing();
        String userDataScript = """
                MIME-Version: 1.0
                Content-Type: multipart/mixed; boundary="==MYBOUNDARY=="

                --==MYBOUNDARY==
                Content-Type: text/x-shellscript; charset="us-ascii"

                #!/bin/sh
                mkdir -p /etc/containerd/certs.d/%s
                cat << 'EOF' > /etc/containerd/certs.d/%s/hosts.toml
                %s
                EOF

                --==MYBOUNDARY==--
                """.formatted(host, host, hostsToml);

        LaunchTemplateData ltData = new LaunchTemplateData();
        ltData.setUserData(Base64.getEncoder().encodeToString(userDataScript.getBytes(StandardCharsets.UTF_8)));
        LaunchTemplate lt = ec2Service.createLaunchTemplate("us-east-1", "eks-hosts-lt-" + suffix, ltData, List.of());
        cleanup.register(() -> ec2Service.deleteLaunchTemplate("us-east-1", lt.getLaunchTemplateId(), null));

        given().contentType(JSON)
                .body("""
                        {
                          "nodegroupName": "%s",
                          "subnets": ["subnet-12345678"],
                          "nodeRole": "arn:aws:iam::000000000000:role/eks-node-role",
                          "launchTemplate": {
                            "id": "%s",
                            "version": "1"
                          }
                        }
                        """.formatted(nodegroupName, lt.getLaunchTemplateId()))
                .when().post("/clusters/" + clusterName + "/node-groups")
                .then().statusCode(200);
        cleanup.register(() -> eksService.deleteNodeGroup(clusterName, nodegroupName));

        // Re-read cluster and container ID: applying the first node group replaces the k3s container
        // to apply node capacity limits, invalidating the previous container ID.
        cluster = eksService.describeCluster(clusterName);
        assertNotNull(cluster.getContainerId(), "Container ID must not be null after node group creation");
        waitUntilReady(cluster);
        EksTestNode node = EksTestNode.of(dockerClient, eksClusterManager, cluster);

        // Verify user data script wrote hosts.toml into k3s certs.d through the symlink
        String hostsTomlPath = EksClusterManager.CONTAINERD_CERTS_TARGET + "/" + host + "/hosts.toml";
        assertEquals(hostsToml, node.execOutput("cat", hostsTomlPath),
                "the user data's hosts.toml must be in the container's certs.d via the symlink");

        awaitNodeInitialized(node, Instant.EPOCH);
        dockerClient.restartContainerCmd(node.containerId()).exec();
        Instant restartCompletedAt = Instant.now();
        node.awaitApiServer(Duration.ofSeconds(30));
        awaitNodeInitialized(node, restartCompletedAt);
        assertEquals(hostsToml, node.execOutput("cat", hostsTomlPath), "hosts.toml must survive container restart");

        node.apply("""
                apiVersion: v1
                kind: Pod
                metadata:
                  name: %s
                spec:
                  containers:
                  - name: workload
                    image: %s
                    command: ["/bin/sleep", "3600"]
                """.formatted(POD, imageRef));
        node.awaitPodRunning(POD, Duration.ofSeconds(45));
        node.kubectl("delete", "pod", POD, "--now");
    }

    private static void awaitNodeInitialized(EksTestNode node, Instant renewedAfter) {
        await("serviceaccount and initialized Ready nodes with renewed Leases").atMost(Duration.ofSeconds(30))
                .pollInterval(Duration.ofSeconds(1))
                .until(() -> node.kubectl("--request-timeout=2s", "get", "serviceaccount", "default").exitCode() == 0
                        && node.kubectl("--request-timeout=2s", "wait", "--for=condition=Ready", "nodes", "--all",
                                "--timeout=1s").exitCode() == 0
                        && leasesRenewedAfter(node, renewedAfter)
                        && cloudProviderInitialized(node));
    }

    private static boolean cloudProviderInitialized(EksTestNode node) {
        ContainerExec.Result result = node.kubectl("--request-timeout=2s", "get", "nodes", "-o",
                "jsonpath={.items[*].spec.taints[?(@.key==\"node.cloudprovider.kubernetes.io/uninitialized\")].key}");
        return result.exitCode() == 0 && result.stdout().isBlank();
    }

    /** Whether every node's Lease was renewed after {@code restart}. */
    private static boolean leasesRenewedAfter(EksTestNode node, Instant restart) {
        ContainerExec.Result leases = node.kubectl("--request-timeout=2s", "get", "leases", "-n", "kube-node-lease",
                "-o", "jsonpath={.items[*].spec.renewTime}");
        String renewals = leases.stdout().trim();
        return leases.exitCode() == 0 && !renewals.isEmpty()
                && Arrays.stream(renewals.split("\\s+")).allMatch(renewal -> Instant.parse(renewal).isAfter(restart));
    }

    /** Cleanup removes the k3s container, and kubelet's output reaches nothing else. */
    void logPodDiagnostics(String containerId) {
        boolean running = false;
        try {
            InspectContainerResponse.ContainerState state = SocketDeadline.call(2, () -> {
                try (InspectContainerCmd inspect = dockerClient.inspectContainerCmd(containerId)) {
                    return inspect.exec().getState();
                }
            });
            LOG.warnv("Container {0}: status={1}, running={2}, exitCode={3}, oomKilled={4}, error={5}, "
                            + "startedAt={6}, finishedAt={7}", containerId, state.getStatus(), state.getRunning(),
                    state.getExitCodeLong(), state.getOOMKilled(), state.getError(), state.getStartedAt(), state.getFinishedAt());
            running = Boolean.TRUE.equals(state.getRunning());
        } catch (IOException | RuntimeException e) {
            LOG.warnv(e, "Could not inspect container {0} before cleanup", containerId);
        }
        LOG.warnv("k3s log tail\n{0}", k3sLogTail(containerId));
        if (!running) {
            return;
        }
        String[][] commands = {
                {"tail", "-100", "/var/lib/rancher/k3s/agent/containerd/containerd.log"},
                {"kubectl", "describe", "pod", POD},
                {"kubectl", "describe", "nodes"},
                {"kubectl", "get", "pods", "-A", "-o", "wide"},
                {"crictl", "images"},
                {"cat", "/run/flannel/subnet.env"},
                // Capture the addon and RBAC prerequisites when a Ready node cannot schedule a pod.
                {"kubectl", "get", "crd", "addons.k3s.cattle.io", "helmcharts.helm.cattle.io",
                        "helmchartconfigs.helm.cattle.io", "-o", "json"},
                {"kubectl", "get", "addons.k3s.cattle.io", "-n", "kube-system", "-o", "json"},
                {"kubectl", "get", "events", "-n", "kube-system", "--sort-by=.metadata.creationTimestamp"},
                {"sh", "-c", "ls -l /var/lib/rancher/k3s/server/manifests/ccm.yaml; "
                        + "sha256sum /var/lib/rancher/k3s/server/manifests/ccm.yaml; "
                        + "cat /var/lib/rancher/k3s/server/manifests/ccm.yaml"},
                {"kubectl", "get", "clusterrole/k3s-cloud-controller-manager",
                        "clusterrolebinding/k3s-cloud-controller-manager", "-o", "json"}
        };
        for (String[] command : commands) {
            try {
                ContainerExec.Result result = ContainerExec.run(dockerClient, containerId, command, 2);
                LOG.warnv("{0}\n{1}", String.join(" ", command), result.summary());
            } catch (RuntimeException e) {
                LOG.warnv(e, "Could not run {0}", String.join(" ", command));
            }
        }
    }

    String k3sLogTail(String containerId) {
        LogTail tail = new LogTail();
        String problem = "";
        try (ResultCallback.Adapter<Frame> callback = new ResultCallback.Adapter<>() {
            @Override
            public void onNext(Frame frame) {
                if (frame != null && frame.getPayload() != null) {
                    tail.append(frame.getPayload());
                }
            }
        }) {
            boolean completed = dockerClient.logContainerCmd(containerId).withStdOut(true).withStdErr(true)
                    .withTail(2000).exec(callback).awaitCompletion(10, TimeUnit.SECONDS);
            if (!completed) {
                problem = "(timed out reading logs)";
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            problem = "(interrupted while reading logs)";
        } catch (Exception e) {
            problem = "(could not read logs: " + e.getMessage() + ")";
        }
        return tail.content() + problem;
    }

    private static final class LogTail {
        private final byte[] bytes = new byte[256 * 1024];
        private int size;
        private boolean truncated;

        synchronized void append(byte[] payload) {
            int incoming = Math.min(payload.length, bytes.length);
            int retained = Math.min(size, bytes.length - incoming);
            if (retained < size || incoming < payload.length) {
                truncated = true;
            }
            System.arraycopy(bytes, size - retained, bytes, 0, retained);
            System.arraycopy(payload, payload.length - incoming, bytes, retained, incoming);
            size = retained + incoming;
        }

        synchronized String content() {
            String note = truncated ? "(older log output truncated; showing newest 256 KiB)\n" : "";
            return note + new String(bytes, 0, size, StandardCharsets.UTF_8);
        }
    }

    private void waitUntilReady(Cluster cluster) {
        await("cluster ACTIVE").atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofSeconds(1))
                .until(() -> {
                    Cluster c = eksService.describeCluster(cluster.getName());
                    return c.getStatus() == ClusterStatus.ACTIVE && !c.isFinalizePending();
                });
    }
}
