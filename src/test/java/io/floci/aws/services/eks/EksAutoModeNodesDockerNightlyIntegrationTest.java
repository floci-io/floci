package io.floci.aws.services.eks;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.ClusterStatus;
import io.floci.aws.services.eks.model.ComputeConfig;
import io.floci.aws.services.eks.model.ResourcesVpcConfig;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.EksTestNode;
import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * EKS Auto Mode on a real k3s node with Floci's bundled, workerless AL2023 image catalog. The NodePool API server
 * validates its lifetime limit. A pod selecting the general-purpose pool stays Pending because no image can register
 * a worker, while a pod without that selector can use the shared cluster node. A legacy synthetic node retains an
 * operator taint on replay and cannot receive even a pod tolerating all taints. Compute passes are invoked directly.
 */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class EksAutoModeNodesDockerNightlyIntegrationTest {

    private static final Logger LOG = Logger.getLogger(EksAutoModeNodesDockerNightlyIntegrationTest.class);
    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";

    @Inject
    DockerClient dockerClient;

    @Inject
    EksClusterManager eksClusterManager;

    @Inject
    EksAutoModeCompute compute;

    @Inject
    Ec2Service ec2;

    @Inject
    IamService iam;

    @Inject
    EksService eksService;

    private Cluster cluster;
    private String role;
    private String subnet;

    @BeforeEach
    void requireDocker() {
        boolean dockerAvailable = DockerAvailability.answers(dockerClient);
        if (!dockerAvailable) {
            LOG.warn("Docker daemon is not available; skipping EksAutoModeNodesDockerNightlyIntegrationTest");
        }
        Assumptions.assumeTrue(dockerAvailable, "Docker daemon must be available for the Auto Mode nodes test");
    }

    @AfterEach
    void tearDown() {
        if (cluster != null) {
            try {
                eksClusterManager.stopCluster(cluster);
            } catch (Exception e) {
                LOG.warnv("Failed to stop the test cluster: {0}", e.getMessage());
            }
            try {
                eksService.deleteClusterForAccount(ACCOUNT, cluster.getName());
            } catch (Exception e) {
                LOG.warnv("Failed to delete the test cluster: {0}", e.getMessage());
            }
        }
    }

    /**
     * Starts a cluster in a VPC of {@code cidr} with compute on and the {@code general-purpose} pool, whose node
     * role exists, and runs a pod selecting that pool, which the cluster's own node isn't, so it is unschedulable.
     */
    private EksTestNode clusterWithAnUnschedulablePod(String cidr) {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        role = "auto-node-" + suffix;
        cluster = EksTestNode.cluster(ACCOUNT, "nodes-" + suffix);
        cluster.setVersion(EksService.DEFAULT_K8S_VERSION);
        cluster.setComputeConfig(new ComputeConfig(true, List.of("general-purpose"),
                "arn:aws:iam::" + ACCOUNT + ":role/" + role));
        subnet = RequestScopes.callAs(ACCOUNT, REGION, () -> {
            iam.createRole(role, "/", "{\"Version\":\"2012-10-17\",\"Statement\":[]}", null, 3600, Map.of());
            String vpc = ec2.createVpc(REGION, cidr + ".0.0/16", false).getVpcId();
            return ec2.createSubnet(REGION, vpc, cidr + ".1.0/24", "us-east-1a").getSubnetId();
        });
        ResourcesVpcConfig network = new ResourcesVpcConfig();
        network.setSubnetIds(List.of(subnet));
        cluster.setResourcesVpcConfig(network);
        EksTestNode node = EksTestNode.start(dockerClient, eksClusterManager, cluster, Duration.ofSeconds(90));
        cluster.setStatus(ClusterStatus.ACTIVE);
        eksService.putClusterForAccount(ACCOUNT, cluster);
        await("the default NodeClass").atMost(Duration.ofSeconds(120)).pollInterval(Duration.ofSeconds(3))
                .ignoreExceptions().until(() -> subnet.equals(node.kubectlOutput("get", "nodeclass", "default",
                        "-o", "jsonpath={.spec.subnetSelectorTerms[0].id}")));
        // k3s applies the built-in pools from the same manifest, maybe after the NodeClass: a pass before then has no
        // pool to launch from.
        await("the general-purpose NodePool").atMost(Duration.ofSeconds(120)).pollInterval(Duration.ofSeconds(3))
                .ignoreExceptions().until(() -> "general-purpose".equals(node.kubectlOutput("get", "nodepool",
                        "general-purpose", "-o", "jsonpath={.metadata.name}")));

        node.kubectl("run", "web", "--image=rancher/mirrored-pause:3.6", "--restart=Never", "--overrides="
                + "{\"spec\":{\"nodeSelector\":{\"karpenter.sh/nodepool\":\"general-purpose\"},\"containers\":[{"
                + "\"name\":\"web\",\"image\":\"rancher/mirrored-pause:3.6\",\"resources\":{\"requests\":"
                + "{\"cpu\":\"100m\",\"memory\":\"64Mi\"}}}]}}");
        await("the pod is unschedulable").atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofSeconds(2))
                .ignoreExceptions().until(() -> "Unschedulable".equals(node.kubectlOutput("get", "pod", "web",
                        "-o", "jsonpath={.status.conditions[?(@.type==\"PodScheduled\")].reason}")));

        return node;
    }

    /**
     * The NodePool kind refuses a pool that would outlive Auto Mode's 21-day maximum node lifetime with the rules and
     * messages AWS's NodePool kind has (measured on an Auto Mode cluster in us-east-1): an {@code expireAfter} of
     * {@code Never}, or one that with {@code terminationGracePeriod} (24h when the pool doesn't say) comes to more than
     * 21 days. A value that isn't a duration is refused by its pattern. A pool within them is accepted, and one without
     * an {@code expireAfter} is stored with 336h.
     */
    @Test
    void aNodePoolThatWouldOutliveTwentyOneDaysIsRefused() {
        EksTestNode node = clusterWithAnUnschedulablePod("10.73");
        String defaulted = "the sum of expireAfter and terminationGracePeriod (defaulted to 24h) may not exceed 21 days";
        String conversion = "type conversion error from 'string' to 'google.protobuf.Duration' evaluating rule: "
                + defaulted;

        // As on AWS, Never fails the defaulted rule's conversion too, so both lines come back.
        assertEquals(List.of(conversion, "expireAfter may not be set to Never"),
                refusal(node, "never", "expireAfter: Never"));
        assertEquals(List.of(defaulted), refusal(node, "longer", "expireAfter: 481h"));
        assertEquals(List.of("the sum of expireAfter and terminationGracePeriod may not exceed 21 days"),
                refusal(node, "graceful", "expireAfter: 400h\n      terminationGracePeriod: 200h"));
        assertEquals(List.of("spec.template.spec.expireAfter in body should match '^(([0-9]+(s|m|h))+|Never)$'",
                conversion), refusal(node, "soon", "expireAfter: soon"));
        node.apply(pool("most", "expireAfter: 480h"));
        node.apply(pool("defaulted", ""));
        assertEquals("336h 480h", node.kubectlOutput("get", "nodepool", "defaulted", "most",
                "-o", "jsonpath={.items[*].spec.template.spec.expireAfter}"));
    }

    private static String pool(String name, String lifetime) {
        return """
                apiVersion: karpenter.sh/v1
                kind: NodePool
                metadata:
                  name: %s
                spec:
                  template:
                    spec:
                      %s
                      nodeClassRef: {group: eks.amazonaws.com, kind: NodeClass, name: default}""".formatted(name,
                lifetime);
    }

    /**
     * The NodeClass kind refuses an {@code ephemeralStorage} outside Auto Mode's limits with the patterns and bounds
     * AWS's NodeClass kind has (measured on an Auto Mode cluster in us-east-1): a size above 59000Gi, of 0, in a unit
     * other than Gi, G, Ti and T or with a fraction; IOPS below 3000; throughput below 125. Values within them are
     * accepted (AWS's kind takes up to 80000 IOPS and 2000 MiB/s), and a NodeClass without {@code ephemeralStorage} is
     * stored with Auto Mode's 80Gi, 3000 and 125.
     */
    @Test
    void aNodeClassOutsideAutoModesStorageLimitsIsRefused() {
        EksTestNode node = clusterWithAnUnschedulablePod("10.74");
        String size = "spec.ephemeralStorage.size in body should match '^((?:[1-9][0-9]{0,3}|[1-4][0-9]{4}|[5][0-8]"
                + "[0-9]{3}|59000)Gi|(?:[1-9][0-9]{0,3}|[1-5][0-9]{4}|[6][0-3][0-9]{3}|64000)G|([1-9]||[1-5][0-7]|58)"
                + "Ti|([1-9]||[1-5][0-9]|6[0-3]|64)T)$'";

        for (String tooLarge : List.of("60000Gi", "0Gi", "80Mi", "4Ei", "1.5Ti")) {
            assertEquals(List.of(size), refusal(node, nodeClass("big", "{size: " + tooLarge + "}")), tooLarge);
        }
        assertEquals(List.of("100: spec.ephemeralStorage.iops in body should be greater than or equal to 3000"),
                refusal(node, nodeClass("slow", "{iops: 100}")));
        assertEquals(List.of("10: spec.ephemeralStorage.throughput in body should be greater than or equal to 125"),
                refusal(node, nodeClass("narrow", "{throughput: 10}")));
        node.apply(nodeClass("fast", "{size: 64T, iops: 20000, throughput: 2000}"));
        node.apply(nodeClass("defaulted", null));
        assertEquals("80Gi 3000 125", node.kubectlOutput("get", "nodeclass", "defaulted", "-o",
                "jsonpath={.spec.ephemeralStorage.size} {.spec.ephemeralStorage.iops} "
                        + "{.spec.ephemeralStorage.throughput}"));
    }

    private String nodeClass(String name, String ephemeralStorage) {
        return """
                apiVersion: eks.amazonaws.com/v1
                kind: NodeClass
                metadata:
                  name: %s
                spec:
                  role: %s
                  subnetSelectorTerms: [{id: %s}]%s""".formatted(name, role, subnet,
                ephemeralStorage == null ? "" : "\n  ephemeralStorage: " + ephemeralStorage);
    }

    private static List<String> refusal(EksTestNode node, String name, String lifetime) {
        return refusal(node, pool(name, lifetime));
    }

    /**
     * Applies a manifest that must be refused, returning the messages the API server refuses it with, one for each
     * field error, without the value an older API server names ({@code "object": }) before a rule's message.
     */
    private static List<String> refusal(EksTestNode node, String manifest) {
        ContainerExec.Result result = node.exec("sh", "-c", "cat << 'EOF' | kubectl apply -f -\n"
                + manifest + "\nEOF");
        assertEquals(1, result.exitCode(), result::summary);
        String marker = "Invalid value: ";
        return result.stderr().lines().filter(line -> line.contains(marker)).map(line -> {
            String message = line.substring(line.indexOf(marker) + marker.length());
            return message.startsWith("\"") ? message.substring(message.indexOf("\": ") + 3) : message;
        }).toList();
    }

    /** The bundled AL2023 image has no kubelet, so a pool-selected pod has no eligible Auto Mode worker. */
    @Test
    void aWorkerlessRecommendedImageLeavesPoolPodPendingAndTheClusterNodeAvailable() {
        EksTestNode node = clusterWithAnUnschedulablePod("10.71");

        RequestScopes.runAs(ACCOUNT, REGION, () -> compute.reconcile(cluster, REGION));

        assertEquals(List.of(), RequestScopes.callAs(ACCOUNT, REGION,
                () -> compute.instancesOf(cluster, REGION, "pending", "running")));
        assertEquals("Unschedulable", node.kubectlOutput("get", "pod", "web", "-o",
                "jsonpath={.status.conditions[?(@.type==\"PodScheduled\")].reason}"));

        // The pool selector is what keeps web Pending; ordinary pods may use the shared k3s node.
        node.kubectl("run", "fallback", "--image=rancher/mirrored-pause:3.6", "--restart=Never");
        await("the ordinary pod is scheduled on the cluster node").atMost(Duration.ofSeconds(60))
                .pollInterval(Duration.ofSeconds(2)).ignoreExceptions()
                .until(() -> !node.kubectlOutput("get", "pod", "fallback", "-o",
                        "jsonpath={.spec.nodeName}").isBlank());
        assertEquals(List.of(), RequestScopes.callAs(ACCOUNT, REGION,
                () -> compute.instancesOf(cluster, REGION, "pending", "running")));
    }

    @Test
    void aReplayedSyntheticNodeRetainsOperatorTaintsAndOffersNoPodSlots() {
        EksTestNode node = clusterWithAnUnschedulablePod("10.72");
        Instance instance = new Instance();
        instance.setInstanceId("i-synthetic-" + UUID.randomUUID().toString().substring(0, 8));
        instance.setRegion(REGION);
        instance.setImageId("ami-0abcdef1234567891");
        instance.setInstanceType("t3.medium");
        instance.setArchitecture("x86_64");
        instance.setPrivateIpAddress("10.72.1.80");
        instance.setTags(List.of(new Tag(EksAutoModeCompute.MANAGED_LAUNCH_TAG, EksAutoModeCompute.MANAGED_LAUNCH)));
        RequestScopes.runAs(ACCOUNT, REGION, () -> eksClusterManager.joinInstance(cluster, instance));
        String name = eksClusterManager.deriveInstanceNodeName(instance, REGION);
        try {
            ContainerExec.Result tainted = node.kubectl("taint", "node", name, "operator.example/hold:NoSchedule");
            assertEquals(0, tainted.exitCode(), tainted::summary);

            eksClusterManager.registerAllJoinedNodes(cluster, cluster.getContainerId());

            String taints = node.kubectlOutput("get", "node", name, "-o", "jsonpath={.spec.taints[*].key}");
            assertTrue(taints.contains("operator.example/hold"), taints);
            assertTrue(taints.contains("io.floci.eks/no-kubelet"), taints);
            assertEquals("True true", node.kubectlOutput("get", "node", name, "-o",
                    "jsonpath={.status.conditions[?(@.type==\"Ready\")].status} {.spec.unschedulable}"));
            assertEquals("110 0", node.kubectlOutput("get", "node", name, "-o",
                    "jsonpath={.status.capacity.pods} {.status.allocatable.pods}"));

            String overrides = "{\"spec\":{\"nodeSelector\":{\"kubernetes.io/hostname\":\"" + name
                    + "\"},\"tolerations\":[{\"operator\":\"Exists\"}]}}";
            ContainerExec.Result created = node.kubectl("run", "tolerant", "--image=rancher/mirrored-pause:3.6",
                    "--restart=Never", "--overrides=" + overrides);
            assertEquals(0, created.exitCode(), created::summary);
            await("the tolerant pod is refused by the workerless node").atMost(Duration.ofSeconds(60))
                    .pollInterval(Duration.ofSeconds(2)).ignoreExceptions().until(() -> "Unschedulable".equals(
                            node.kubectlOutput("get", "pod", "tolerant", "-o",
                                    "jsonpath={.status.conditions[?(@.type==\"PodScheduled\")].reason}")));
            assertEquals("", node.kubectlOutput("get", "pod", "tolerant", "-o", "jsonpath={.spec.nodeName}"));
        } finally {
            RequestScopes.runAs(ACCOUNT, REGION, () -> eksClusterManager.removeJoinedNode(cluster, instance));
        }
    }
}
