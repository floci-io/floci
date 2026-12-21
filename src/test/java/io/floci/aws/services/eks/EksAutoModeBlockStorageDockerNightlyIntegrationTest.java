package io.floci.aws.services.eks;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.Volume;
import io.floci.aws.services.eks.model.BlockStorage;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.ClusterStatus;
import io.floci.aws.services.eks.model.ComputeConfig;
import io.floci.aws.services.eks.model.StorageConfig;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.EksAutoModeBlockStorageProfile;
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
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * EKS Auto Mode block storage on a real k3s node: with {@code storageConfig.blockStorage} enabled, Floci runs Auto
 * Mode's EBS CSI driver in the node, so a claim of a StorageClass whose provisioner is {@code ebs.csi.eks.amazonaws.com}
 * gets an EC2 volume, attached to the node and mounted in the pod, tagged as AWS tags it, and deleted with the claim;
 * without it, no driver runs. The first start builds the driver's image, which takes minutes. Runs on
 * {@link EksAutoModeBlockStorageProfile}: real EC2 volumes, and Floci at the port it listens on.
 */
@QuarkusTest
@TestProfile(EksAutoModeBlockStorageProfile.class)
// The first test builds the driver's image, about three minutes on a cold host (DRIVER_START allows 12).
@Timeout(value = 20, unit = TimeUnit.MINUTES)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class EksAutoModeBlockStorageDockerNightlyIntegrationTest {

    private static final Logger LOG = Logger.getLogger(EksAutoModeBlockStorageDockerNightlyIntegrationTest.class);
    private static final String ACCOUNT = "000000000000";
    private static final Duration DRIVER_START = Duration.ofMinutes(12);
    /** A gp3 StorageClass of the driver, a claim of it and a pod on the cluster's node writing to that claim. */
    private static final String WRITER_WITH_CLAIM = """
                apiVersion: storage.k8s.io/v1
                kind: StorageClass
                metadata:
                  name: auto-ebs-sc
                provisioner: ebs.csi.eks.amazonaws.com
                volumeBindingMode: WaitForFirstConsumer
                parameters:
                  type: gp3
                ---
                apiVersion: v1
                kind: PersistentVolumeClaim
                metadata:
                  name: data
                  namespace: default
                spec:
                  storageClassName: auto-ebs-sc
                  accessModes: ["ReadWriteOnce"]
                  resources:
                    requests:
                      storage: 1Gi
                ---
                apiVersion: v1
                kind: Pod
                metadata:
                  name: writer
                  namespace: default
                spec:
                  tolerations:
                  - key: node-role.kubernetes.io/control-plane
                    operator: Exists
                    effect: NoSchedule
                  containers:
                  - name: writer
                    image: rancher/mirrored-library-busybox:1.37.0
                    command: ["sh", "-c", "echo stored > /data/file && sleep 3600"]
                    volumeMounts:
                    - name: data
                      mountPath: /data
                  volumes:
                  - name: data
                    persistentVolumeClaim:
                      claimName: data""";

    @Inject
    DockerClient dockerClient;

    @Inject
    EksClusterManager eksClusterManager;

    @Inject
    EksService eksService;

    @Inject
    IamService iamService;

    @Inject
    Ec2Service ec2Service;

    private Cluster cluster;
    private String roleName;

    @BeforeEach
    void requireDocker() {
        boolean dockerAvailable = DockerAvailability.answers(dockerClient);
        if (!dockerAvailable) {
            LOG.warn("Docker daemon is not available; skipping EksAutoModeBlockStorageDockerNightlyIntegrationTest");
        }
        Assumptions.assumeTrue(dockerAvailable, "Docker daemon must be available for the Auto Mode block storage test");
    }

    @AfterEach
    void tearDown() {
        if (cluster != null) {
            try {
                eksClusterManager.stopCluster(cluster);
            } catch (Exception e) {
                LOG.warnv("Failed to stop test cluster: {0}", e.getMessage());
            }
            try {
                eksService.deleteClusterForAccount(ACCOUNT, cluster.getName());
            } catch (Exception e) {
                LOG.warnv("Failed to delete test cluster: {0}", e.getMessage());
            }
        }
        if (roleName != null) {
            try {
                iamService.deleteRole(roleName);
            } catch (Exception e) {
                LOG.warnv("Failed to delete test role {0}: {1}", roleName, e.getMessage());
            }
        }
    }

    @Test
    void aClaimOfTheAutoModeDriverGetsAnEc2VolumeTaggedAsOnAwsAndDeletedWithIt() {
        EksTestNode node = startWithBlockStorage("ebs-on-", true);

        node.apply(WRITER_WITH_CLAIM);

        await("pod wrote to the volume").atMost(Duration.ofMinutes(4)).pollInterval(Duration.ofSeconds(3))
                .until(() -> node.kubectl("exec", "writer", "-n", "default", "--", "cat", "/data/file")
                        .stdout().trim().equals("stored"));
        String pv = node.kubectlOutput("get", "pvc", "data", "-n", "default", "-o", "jsonpath={.spec.volumeName}");
        assertEquals("ebs.csi.eks.amazonaws.com ebs.csi.eks.amazonaws.com", node.kubectlOutput("get", "pv", pv,
                "-o", "jsonpath={.metadata.annotations.pv\\.kubernetes\\.io/provisioned-by} {.spec.csi.driver}"));
        String volumeId = node.kubectlOutput("get", "pv", pv, "-o", "jsonpath={.spec.csi.volumeHandle}");
        Volume volume = ec2Service.describeVolumes("us-east-1", List.of(volumeId), Map.of()).getFirst();
        assertEquals("gp3 in-use", volume.getVolumeType() + " " + volume.getState());
        // The tags AWS's driver puts on an Auto Mode volume (measured), with the claim's and the cluster's names.
        assertEquals(Map.of(
                        "Name", cluster.getName() + "-dynamic-" + pv,
                        "CSIVolumeName", pv,
                        "KubernetesCluster", cluster.getName(),
                        "eks:eks-cluster-name", cluster.getName(),
                        "ebs.csi.eks.amazonaws.com/cluster", "true",
                        "kubernetes.io/cluster/" + cluster.getName(), "owned",
                        "kubernetes.io/created-for/pv/name", pv,
                        "kubernetes.io/created-for/pvc/name", "data",
                        "kubernetes.io/created-for/pvc/namespace", "default"),
                volume.getTags().stream().collect(Collectors.toMap(Tag::getKey, Tag::getValue)));

        // The writer's sleep ignores SIGTERM, which would hold the delete for the 30-second default grace.
        node.kubectlOutput("delete", "pod", "writer", "-n", "default", "--grace-period=1", "--wait=false");
        node.kubectlOutput("delete", "pvc", "data", "-n", "default", "--wait=false");
        await("volume deleted with its claim").atMost(Duration.ofMinutes(3)).pollInterval(Duration.ofSeconds(3))
                .until(() -> ec2Service.describeVolumes("us-east-1", List.of(),
                        Map.of("volume-id", List.of(volumeId))).isEmpty());
    }

    /**
     * The node of a cluster that turned Auto Mode on after it was created isn't an Auto Mode node: it runs the
     * driver's node part too and takes a claim's EC2 volume, which, like the node, leaves Auto Mode's compute-type
     * topology out, so the node isn't relabelled.
     */
    @Test
    void theNodeOfAClusterThatTurnedAutoModeOnLaterTakesAClaimsVolume() {
        EksTestNode node = startWithBlockStorage("ebs-later-", false);

        node.apply(WRITER_WITH_CLAIM);

        await("pod wrote to the volume").atMost(Duration.ofMinutes(4)).pollInterval(Duration.ofSeconds(3))
                .until(() -> node.kubectl("exec", "writer", "-n", "default", "--", "cat", "/data/file")
                        .stdout().trim().equals("stored"));
        String pv = node.kubectlOutput("get", "pvc", "data", "-n", "default", "-o", "jsonpath={.spec.volumeName}");
        assertEquals("topology.kubernetes.io/zone", node.kubectlOutput("get", "pv", pv, "-o",
                "jsonpath={.spec.nodeAffinity.required.nodeSelectorTerms[*].matchExpressions[*].key}"));
        assertEquals("", node.kubectlOutput("get", "nodes", "-o",
                "jsonpath={.items[*].metadata.labels.eks\\.amazonaws\\.com/compute-type}"));
        node.kubectlOutput("delete", "pod", "writer", "-n", "default", "--grace-period=1", "--wait=false");
    }

    /**
     * A volume the local-path provisioner made from the node's disk under the driver's name, before Floci ran the
     * driver, is relabelled with that provisioner's own name when the driver starts, and the provisioner runs under
     * that name: what this checks. That is what keeps the volume with the provisioner, which serves and deletes it,
     * away from the driver's, which can't.
     */
    @Test
    void aVolumeFromBeforeTheDriverIsLeftToTheProvisionerThatMadeIt() {
        EksTestNode node = startWithBlockStorage("ebs-old-", true);
        node.apply("""
                apiVersion: v1
                kind: PersistentVolume
                metadata:
                  name: old-local-path
                  annotations:
                    pv.kubernetes.io/provisioned-by: ebs.csi.eks.amazonaws.com
                spec:
                  capacity:
                    storage: 1Gi
                  accessModes: ["ReadWriteOnce"]
                  persistentVolumeReclaimPolicy: Retain
                  storageClassName: auto-ebs-sc
                  hostPath:
                    path: /var/lib/rancher/k3s/storage/ebs/old-local-path""");

        eksClusterManager.blockStorageDriverChanged(cluster);

        await("old volume relabelled").atMost(Duration.ofMinutes(2)).pollInterval(Duration.ofSeconds(3))
                .until(() -> EksAutoModeBlockStorageDriver.LEGACY_PROVISIONER.equals(node.kubectlOutput("get", "pv",
                        "old-local-path", "-o", "jsonpath={.metadata.annotations.pv\\.kubernetes\\.io/provisioned-by}")));
        assertEquals("--provisioner-name " + EksAutoModeBlockStorageDriver.LEGACY_PROVISIONER,
                node.kubectlOutput("get", "deployment", "floci-auto-mode-ebs-provisioner", "-n", "kube-system", "-o",
                        "jsonpath={.spec.template.spec.containers[0].command[4]} "
                                + "{.spec.template.spec.containers[0].command[5]}"));
    }

    @Test
    void noDriverRunsWithoutBlockStorage() {
        cluster = EksTestNode.cluster(ACCOUNT, "ebs-off-" + UUID.randomUUID().toString().substring(0, 8));
        EksTestNode node = EksTestNode.start(dockerClient, eksClusterManager, cluster, Duration.ofSeconds(90));

        ContainerExec.Result driver = node.kubectl("get", "csidriver", EksAutoModeBlockStorageDriver.DRIVER_NAME);
        assertEquals(1, driver.exitCode(), driver.summary());
        assertEquals("", node.execOutput("ctr", "-n", EksAutoModeBlockStorageDriver.NAMESPACE, "tasks", "ls", "-q"));
    }

    /**
     * A cluster with block storage on, stored as the EKS API stores it with a cluster role that exists, so the driver's
     * controller gets that role's credentials, once its driver runs: every container of it started.
     */
    private EksTestNode startWithBlockStorage(String prefix, boolean createdWithAutoModeCompute) {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        roleName = "ebs-cluster-role-" + suffix;
        iamService.createRole(roleName, "/", "{\"Version\":\"2012-10-17\",\"Statement\":[]}", null, 3600, null);
        cluster = EksTestNode.cluster(ACCOUNT, prefix + suffix);
        cluster.setRoleArn("arn:aws:iam::" + ACCOUNT + ":role/" + roleName);
        // As on AWS, block storage comes with compute, which makes the node an Auto Mode node unless the cluster turned
        // Auto Mode on after it was created.
        cluster.setComputeConfig(new ComputeConfig(true, List.of(), null));
        cluster.setCreatedWithAutoModeCompute(createdWithAutoModeCompute);
        cluster.setStorageConfig(new StorageConfig(new BlockStorage(true)));
        cluster.setVersion(EksService.DEFAULT_K8S_VERSION);
        // Stored before the node starts, as the API stores it: the node's guest setup reads it to start the driver.
        cluster.setStatus(ClusterStatus.ACTIVE);
        eksService.putClusterForAccount(ACCOUNT, cluster);
        EksTestNode node = EksTestNode.start(dockerClient, eksClusterManager, cluster, Duration.ofSeconds(90));
        await("block storage driver running").atMost(DRIVER_START).pollInterval(Duration.ofSeconds(5))
                .until(() -> node.execOutput("ctr", "-n", EksAutoModeBlockStorageDriver.NAMESPACE, "tasks", "ls")
                        .lines().filter(line -> line.strip().endsWith("RUNNING")).count()
                        == EksAutoModeBlockStorageDriver.CONTAINERS.size());
        return node;
    }
}
