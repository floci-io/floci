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
import io.floci.aws.services.iam.model.InstanceProfile;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.EksTestNode;
import io.floci.aws.testing.MutableClock;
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
import java.util.stream.Collectors;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * EKS Auto Mode compute on a real k3s node: a pod that asks for the {@code general-purpose} pool's nodes, which the
 * cluster's own node isn't, is unschedulable, so a pass launches an instance for it, tagged as Auto Mode tags its
 * instances, with the node role's instance profile. Once it has joined, as an instance launched with EKS bootstrap
 * user data does, its node gets the pool's labels and the pod is scheduled on it. Turning compute off terminates
 * the instance and takes its node out, and deleting the cluster deletes the profile. A node whose pod is gone is
 * removed once it has been empty for its pool's consolidateAfter. Each pass is called directly,
 * one at a time with the reconciler's own interval, which makes the same choices; the join EKS makes on the
 * instance's launch, from its user data, is made here, as the instance isn't launched through a request.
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

    @Inject
    MutableClock clock;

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
     * Applies a pool that must be refused, returning the messages the API server refuses it with, one for each field
     * error, without the value an older API server names ({@code "object": }) before a rule's message.
     */
    private static List<String> refusal(EksTestNode node, String name, String lifetime) {
        ContainerExec.Result result = node.exec("sh", "-c", "cat << 'EOF' | kubectl apply -f -\n"
                + pool(name, lifetime) + "\nEOF");
        assertEquals(1, result.exitCode(), result::summary);
        String marker = "Invalid value: ";
        return result.stderr().lines().filter(line -> line.contains(marker)).map(line -> {
            String message = line.substring(line.indexOf(marker) + marker.length());
            return message.startsWith("\"") ? message.substring(message.indexOf("\": ") + 3) : message;
        }).toList();
    }

    @Test
    void anUnschedulablePodGetsANodeOfItsPoolWhichGoesWithCompute() {
        EksTestNode node = clusterWithAnUnschedulablePod("10.71");

        RequestScopes.runAs(ACCOUNT, REGION, () -> compute.reconcile(cluster, REGION));

        List<Instance> launched = RequestScopes.callAs(ACCOUNT, REGION, () -> compute.instancesOf(cluster, REGION, "pending", "running"));
        assertEquals(1, launched.size());
        Instance instance = launched.getFirst();
        assertEquals(subnet, instance.getSubnetId());
        Map<String, String> tags = instance.getTags().stream().collect(Collectors.toMap(Tag::getKey, Tag::getValue));
        // Tagged as AWS tags an Auto Mode instance (measured), with no tag naming its NodeClaim.
        String claim = EksAutoModeNodeClaims.name("general-purpose", instance.getInstanceId());
        assertEquals(Map.of("eks:eks-cluster-name", cluster.getName(), "aws:eks:cluster-name", cluster.getName(),
                "eks:kubernetes-node-pool-name", "general-purpose", "eks:kubernetes-node-class-name", "default",
                "kubernetes.io/cluster/" + cluster.getName(), "owned", "aws:ec2:managed-launch", "eks-auto"), tags);
        InstanceProfile profile = RequestScopes.callAs(ACCOUNT, REGION, () -> iam.listInstanceProfiles(
                "/eks/" + REGION + "/" + cluster.getName() + "/")).getFirst();
        assertEquals(List.of(role), profile.getRoleNames());
        assertEquals(profile.getArn(), instance.getIamInstanceProfileArn());
        // Its NodeClaim, launched, owned by the pool.
        assertEquals("True NodePool general-purpose", node.kubectlOutput("get", "nodeclaim", claim, "-o",
                "jsonpath={.status.conditions[?(@.type==\"Launched\")].status} "
                        + "{.metadata.ownerReferences[0].kind} {.metadata.labels.karpenter\\.sh/nodepool}"));
        // A second pass while the node hasn't joined launches no other.
        RequestScopes.runAs(ACCOUNT, REGION, () -> compute.reconcile(cluster, REGION));
        assertEquals(1, RequestScopes.callAs(ACCOUNT, REGION, () -> compute.instancesOf(cluster, REGION, "pending", "running")).size());

        RequestScopes.runAs(ACCOUNT, REGION, () -> eksClusterManager.joinInstance(cluster, instance));
        RequestScopes.runAs(ACCOUNT, REGION, () -> compute.reconcile(cluster, REGION));
        // The pod is still unschedulable until the scheduler tries it again, but the joined node has room for it.
        assertEquals(1, RequestScopes.callAs(ACCOUNT, REGION, () -> compute.instancesOf(cluster, REGION, "pending", "running")).size());

        // Named by its instance ID, as AWS names Auto Mode's nodes, with its hostname label the same.
        String nodeName = eksClusterManager.deriveInstanceNodeName(instance, REGION);
        assertEquals(instance.getInstanceId(), nodeName);
        assertEquals("general-purpose auto " + instance.getInstanceType() + " " + nodeName, node.kubectlOutput("get",
                "node", nodeName, "-o", "jsonpath={.metadata.labels.karpenter\\.sh/nodepool} "
                        + "{.metadata.labels.eks\\.amazonaws\\.com/compute-type} "
                        + "{.metadata.labels.node\\.kubernetes\\.io/instance-type} "
                        + "{.metadata.labels.kubernetes\\.io/hostname}"));
        await("the pod is scheduled on the new node").atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofSeconds(2))
                .ignoreExceptions().until(() -> nodeName.equals(node.kubectlOutput("get", "pod", "web",
                        "-o", "jsonpath={.spec.nodeName}")));
        // The NodeClaim says its node joined, as its node is.
        await("the NodeClaim is ready").atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofSeconds(2))
                .ignoreExceptions().until(() -> {
                    RequestScopes.runAs(ACCOUNT, REGION, () -> compute.reconcile(cluster, REGION));
                    return (nodeName + " True").equals(node.kubectlOutput("get", "nodeclaim", claim, "-o",
                            "jsonpath={.status.nodeName} {.status.conditions[?(@.type==\"Ready\")].status}"));
                });

        cluster.setComputeConfig(new ComputeConfig(false, List.of(), null));
        RequestScopes.runAs(ACCOUNT, REGION, () -> compute.removeNodes(cluster, REGION));

        assertEquals(List.of(), RequestScopes.callAs(ACCOUNT, REGION, () -> compute.instancesOf(cluster, REGION, "pending", "running")));
        await("the node is gone").atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofSeconds(2))
                .ignoreExceptions().until(() -> node.kubectl("get", "node", nodeName).exitCode() != 0);
        await("the NodeClaim is gone").atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofSeconds(2))
                .ignoreExceptions().until(() -> node.kubectl("get", "nodeclaim", claim).exitCode() != 0);

        // DeleteCluster runs the Auto Mode cleanups, compute's among them.
        Cluster deleted = cluster;
        cluster = null;
        RequestScopes.runAs(ACCOUNT, REGION, () -> eksService.deleteCluster(deleted.getName()));
        assertEquals(List.of(), RequestScopes.callAs(ACCOUNT, REGION, () -> iam.listInstanceProfiles(
                "/eks/" + REGION + "/" + deleted.getName() + "/")));
    }

    /**
     * As Auto Mode consolidates: once the pod is gone and its node has run no workload for the pool's
     * consolidateAfter, the node is removed and its instance terminated.
     */
    @Test
    void aNodeLeftEmptyGoesAfterItsPoolsConsolidateAfter() {
        EksTestNode node = clusterWithAnUnschedulablePod("10.72");
        RequestScopes.runAs(ACCOUNT, REGION, () -> compute.reconcile(cluster, REGION));
        Instance instance = RequestScopes.callAs(ACCOUNT, REGION,
                () -> compute.instancesOf(cluster, REGION, "pending", "running")).getFirst();
        RequestScopes.runAs(ACCOUNT, REGION, () -> eksClusterManager.joinInstance(cluster, instance));
        String nodeName = eksClusterManager.deriveInstanceNodeName(instance, REGION);
        await("the pod is scheduled on the new node").atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofSeconds(2))
                .ignoreExceptions().until(() -> {
                    RequestScopes.runAs(ACCOUNT, REGION, () -> compute.reconcile(cluster, REGION));
                    return nodeName.equals(node.kubectlOutput("get", "pod", "web", "-o", "jsonpath={.spec.nodeName}"));
                });
        // Its Lease is renewed as a kubelet renews it, as EksService renews it every 10 seconds, so the node lifecycle
        // controller keeps it Ready: without it the node is marked Unknown once the controller's grace has passed,
        // its pod is evicted, and, not Ready, it uses up its pool's disruption budget, so the empty node below would
        // never go.
        RequestScopes.runAs(ACCOUNT, REGION, () -> eksClusterManager.renewRegisteredNodes(cluster));
        String lease = "jsonpath={.spec.holderIdentity} {.spec.leaseDurationSeconds} "
                + "{.metadata.ownerReferences[0].kind} {.metadata.ownerReferences[0].name}";
        assertEquals(nodeName + " 40 Node " + nodeName, node.kubectlOutput("get", "lease", "-n", "kube-node-lease",
                nodeName, "-o", lease));
        String renewed = node.kubectlOutput("get", "lease", "-n", "kube-node-lease", nodeName, "-o",
                "jsonpath={.spec.renewTime}");
        // Each renewal writes a renewTime of its own, to the microsecond.
        RequestScopes.runAs(ACCOUNT, REGION, () -> eksClusterManager.renewRegisteredNodes(cluster));
        assertNotEquals(renewed, node.kubectlOutput("get", "lease", "-n", "kube-node-lease", nodeName, "-o",
                "jsonpath={.spec.renewTime}"));
        assertEquals("True", node.kubectlOutput("get", "node", nodeName, "-o",
                "jsonpath={.status.conditions[?(@.type==\"Ready\")].status}"));
        node.kubectl("patch", "nodepool", "general-purpose", "--type=merge",
                "-p", "{\"spec\":{\"disruption\":{\"consolidateAfter\":\"2s\"}}}");
        // Running its workload, the node stays.
        RequestScopes.runAs(ACCOUNT, REGION, () -> compute.reconcile(cluster, REGION));
        assertEquals(1, RequestScopes.callAs(ACCOUNT, REGION,
                () -> compute.instancesOf(cluster, REGION, "pending", "running")).size());

        node.kubectl("delete", "pod", "web", "--grace-period=0", "--force");
        await("the workload pod is gone").atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofSeconds(2))
                .ignoreExceptions().until(() -> node.kubectl("get", "pod", "web").exitCode() != 0);
        RequestScopes.runAs(ACCOUNT, REGION, () -> compute.reconcile(cluster, REGION));
        clock.advance(Duration.ofSeconds(2));

        await("the empty node is removed").atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofSeconds(2))
                .ignoreExceptions().until(() -> {
                    RequestScopes.runAs(ACCOUNT, REGION, () -> compute.reconcile(cluster, REGION));
                    return RequestScopes.callAs(ACCOUNT, REGION,
                            () -> compute.instancesOf(cluster, REGION, "pending", "running")).isEmpty();
                });
        await("the node is gone").atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofSeconds(2))
                .ignoreExceptions().until(() -> node.kubectl("get", "node", nodeName).exitCode() != 0);
    }
}
