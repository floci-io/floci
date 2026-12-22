package io.floci.aws.services.eks;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.ec2.Ec2ImageCatalog;
import io.floci.aws.services.ec2.Ec2InstanceTypeCatalog;
import io.floci.aws.services.ec2.Ec2InstanceTypeCatalog.CatalogInstanceType;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import io.floci.aws.services.ec2.model.Reservation;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.eks.model.CertificateAuthority;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.ComputeConfig;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.InstanceProfile;
import io.floci.aws.testing.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.dataformat.yaml.YAMLMapper;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EksAutoModeComputeTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String REGION = "us-east-1";
    /** The time a pass at {@link MutableClock}'s start stamps on a condition that changes. */
    private static final String PASS_TIME = "2026-01-01T00:00:00Z";
    /** A time before the tests' passes. */
    private static final String EARLIER = "2025-06-01T00:00:00Z";
    /** The drain of Floci's own Ready node, which has no kubelet to finish a pod's graceful shutdown. */
    private static final String[] DRAIN_NODE_1 = {"kubectl", "drain", "node-1", "--ignore-daemonsets",
        "--delete-emptydir-data", "--force", "--timeout=10s", "--grace-period=0"};
    private static final String PENDING_POD = """
            {"items": [{"metadata": {"namespace": "default", "name": "web"},
              "spec": {"nodeSelector": {"karpenter.sh/nodepool": "general-purpose"},
                       "containers": [{"resources": {"requests": {"cpu": "100m", "memory": "64Mi"}}}]},
              "status": {"phase": "Pending", "conditions": [{"type": "PodScheduled", "status": "False",
                         "reason": "Unschedulable"}]}}]}""";
    private static final String POOLS = """
            {"items": [{"metadata": {"name": "general-purpose"}, "spec": {"template": {"spec": {
              "nodeClassRef": {"name": "default"},
              "requirements": [{"key": "kubernetes.io/arch", "operator": "In", "values": ["amd64"]}]}}}}]}""";
    private static final String NODE_CLASSES = """
            {"items": [{"metadata": {"name": "default"}, "spec": {"role": "auto-node",
              "subnetSelectorTerms": [{"id": "subnet-a"}, {"id": "subnet-b"}],
              "securityGroupSelectorTerms": [{"id": "sg-cluster"}]}}]}""";

    private final Ec2ImageCatalog imageCatalog = spy(new Ec2ImageCatalog());
    private final EksClusterManager clusterManager = mock(EksClusterManager.class);
    private final Ec2Service ec2 = mock(Ec2Service.class);
    private final IamService iam = mock(IamService.class);
    private final Ec2InstanceTypeCatalog instanceTypes = mock(Ec2InstanceTypeCatalog.class);
    private final EksService eksService = mock(EksService.class);
    private final MutableClock clock = new MutableClock();
    private final EksAutoModeCompute compute = new EksAutoModeCompute(eksService, clusterManager, ec2,
            iam, instanceTypes, mock(EmulatorConfig.class), clock);
    private final Map<String, String> lists = new HashMap<>(Map.of("pods", PENDING_POD,
            "nodepools", POOLS, "nodeclasses", NODE_CLASSES, "nodes", "{\"items\": []}", "daemonsets",
            "{\"items\": []}", "nodeclaims", "{\"items\": []}", "csr", "{\"items\": []}", "pdb", "{\"items\": []}"));

    @BeforeEach
    void cluster() {
        when(clusterManager.execInContainerForResult(eq("k3s-1"), argThat(cmd -> cmd.length > 2 && "get".equals(cmd[1])),
                anyInt())).thenAnswer(inv -> {
                    String[] cmd = inv.getArgument(1);
                    return new ContainerExec.Result(0, lists.get(cmd[2]), "", false);
                });
        when(clusterManager.execInContainerForResult(eq("k3s-1"), argThat(cmd -> cmd.length > 1 && !"get".equals(cmd[1])),
                anyInt())).thenReturn(new ContainerExec.Result(0, "", "", false));
        for (String amiType : List.of("AL2023_x86_64_STANDARD", "AL2023_ARM_64_STANDARD")) {
            EksAmiReleaseVersions.recommendedImage(imageCatalog, EksService.DEFAULT_K8S_VERSION, amiType)
                    .orElseThrow().kubeletRegistersNode = true;
        }
        when(clusterManager.imageCatalog()).thenReturn(imageCatalog);
        when(clusterManager.autoModeWorkerImages(any(Cluster.class))).thenAnswer(inv -> {
            Cluster cluster = inv.getArgument(0);
            return EksClusterManager.autoModeWorkerImages(imageCatalog, cluster.getVersion());
        });
        when(ec2.describeInstances(eq(REGION), anyList(), any())).thenReturn(List.of());
        when(eksService.runningClusters()).thenReturn(List.of(new AccountAwareStorageBackend.AccountEntry<>(
                "000000000000", "prod", cluster("prod"))));
        when(ec2.describeSubnets(eq(REGION), anyList(), any())).thenReturn(List.of(subnet("subnet-a", "us-east-1a"),
                subnet("subnet-b", "us-east-1b")));
        CatalogInstanceType large = new CatalogInstanceType();
        large.instanceType = "c7a.large";
        large.vcpu = 2;
        large.memoryMib = 4096;
        large.supportedArchitectures = List.of("x86_64");
        when(instanceTypes.instanceTypes()).thenReturn(List.of(large));
        when(iam.listInstanceProfiles(anyString())).thenReturn(List.of());
        when(iam.createInstanceProfile(anyString(), anyString())).thenAnswer(inv -> new InstanceProfile("AIPA1",
                inv.getArgument(0), inv.getArgument(1), "arn:aws:iam::000000000000:instance-profile"
                + inv.getArgument(1) + inv.getArgument(0)));
        Instance launched = new Instance();
        launched.setInstanceId("i-1");
        Reservation reservation = new Reservation();
        reservation.setInstances(List.of(launched));
        when(runInstancesWithAnyArguments(ec2, null)).thenReturn(reservation);
    }

    /**
     * Each pass sets the cluster node's control plane taint by the NodePools it read, so a pool changed since the last
     * pass moves it: the amd64 pool first, then the same pool allowing arm64.
     */
    @Test
    void eachPassSetsTheControlPlaneTaintByTheNodePoolsItRead() {
        Cluster cluster = cluster("prod");

        compute.reconcile(cluster, REGION);
        lists.put("nodepools", POOLS.replace("[\"amd64\"]", "[\"amd64\", \"arm64\"]"));
        compute.reconcile(cluster, REGION);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<EksAutoModeNodes.NodePool>> pools = ArgumentCaptor.forClass(List.class);
        verify(clusterManager, times(2)).applyControlPlaneTaint(eq(cluster), eq("k3s-1"), pools.capture(), any(), any());
        assertEquals(List.of(List.of("amd64"), List.of("amd64", "arm64")), pools.getAllValues().stream()
                .map(read -> read.getFirst().requirements().getFirst().values()).toList());
    }

    /**
     * The instance joins the API server at its address in the cluster's VPC, where the endpoint published on the
     * host isn't reachable, as an EKS private endpoint answers inside the VPC.
     */
    @Test
    void anInstanceJoinsTheApiServerAtItsVpcAddress() {
        Cluster cluster = cluster("prod");
        when(clusterManager.vpcApiServerEndpoint(cluster)).thenReturn(Optional.of("https://10.0.1.10:6443"));

        compute.reconcile(cluster, REGION);

        assertEquals(List.of("    apiServerEndpoint: https://10.0.1.10:6443"), verifyInstanceLaunched().lines()
                .filter(line -> line.contains("apiServerEndpoint")).toList());
    }

    /**
     * The instance's kubelet trusts the API server's client certificate for logs, exec and port-forward: k3s signs it
     * with a client CA of its own, where EKS's one CA signs everything, so the node gets both.
     */
    @Test
    void anInstanceTrustsTheClusterCaAndTheApiServersClientCa() {
        Cluster cluster = cluster("prod");
        when(clusterManager.kubeletClientCertificateAuthority(cluster)).thenReturn(Optional.of("CLIENT CA\n"));

        compute.reconcile(cluster, REGION);

        assertEquals(List.of("    certificateAuthority: " + Base64.getEncoder().encodeToString(
                "CA\nCLIENT CA\n".getBytes(StandardCharsets.UTF_8))), verifyInstanceLaunched().lines()
                .filter(line -> line.contains("certificateAuthority")).toList());
    }

    /**
     * An instance's kubelet reserves the Docker host's size beyond its instance type for the system, so the node
     * offers the type's CPU and memory, as an Auto Mode node does; on a host whose size can't be read, nothing.
     */
    @Test
    void anInstancesKubeletReservesTheHostsSizeBeyondItsType() {
        Cluster cluster = cluster("prod");
        when(clusterManager.hostReservation(any())).thenReturn(Optional.of(new EksNodeCapacity.Reserved(6000, 20480)));

        compute.reconcile(cluster, REGION);

        assertTrue(verifyInstanceLaunched().contains("""
                  kubelet:
                    config:
                      systemReserved:
                        cpu: 6000m
                        memory: 20480Mi
                    flags:
                """));
    }

    @Test
    void anInstanceOnAHostOfUnknownSizeReservesNothing() {
        compute.reconcile(cluster("prod"), REGION);

        String userData = verifyInstanceLaunched();
        assertTrue(userData.contains("  kubelet:\n    flags:\n"), userData);
        assertFalse(userData.contains("systemReserved"), userData);
    }

    /**
     * A node's request for its kubelet serving certificate is approved when it names only its own instance, as EKS
     * approves it; one naming another address stays pending.
     */
    @Test
    void aNodesServingCertificateRequestForItsOwnInstanceIsApproved() {
        Cluster cluster = cluster("prod");
        joinedNode("i-1", "i-1").setPrivateIpAddress("10.0.1.21");
        lists.put("pods", "{\"items\": []}");
        String subject = "CN=system:node:i-1, O=system:nodes";
        lists.put("csr", EksAutoModeServingCertificatesTest.list(
                EksAutoModeServingCertificatesTest.request("csr-own", "system:node:i-1",
                        EksAutoModeServingCertificates.SIGNER, List.of("digital signature", "server auth"), subject,
                        EksAutoModeServingCertificatesTest.dns("i-1"), EksAutoModeServingCertificatesTest.ip("10.0.1.21")),
                EksAutoModeServingCertificatesTest.request("csr-foreign", "system:node:i-1",
                        EksAutoModeServingCertificates.SIGNER, List.of("digital signature", "server auth"), subject,
                        EksAutoModeServingCertificatesTest.dns("i-1"), EksAutoModeServingCertificatesTest.ip("10.0.1.99")))
                .toString());

        compute.reconcile(cluster, REGION);

        verify(clusterManager).execInContainerForResult(eq("k3s-1"),
                eq(new String[]{"kubectl", "certificate", "approve", "csr-own"}), anyInt());
        verify(clusterManager, never()).execInContainerForResult(eq("k3s-1"),
                argThat(cmd -> List.of(cmd).contains("csr-foreign")), anyInt());
    }

    /** A request that fails to be approved is left for the next pass, and the others are still approved. */
    @Test
    void aFailedApprovalLeavesTheOtherRequestsApproved() {
        Cluster cluster = cluster("prod");
        joinedNode("i-1", "i-1").setPrivateIpAddress("10.0.1.21");
        lists.put("pods", "{\"items\": []}");
        String subject = "CN=system:node:i-1, O=system:nodes";
        lists.put("csr", EksAutoModeServingCertificatesTest.list(
                EksAutoModeServingCertificatesTest.request("csr-gone", "system:node:i-1",
                        EksAutoModeServingCertificates.SIGNER, List.of("digital signature", "server auth"), subject,
                        EksAutoModeServingCertificatesTest.dns("i-1")),
                EksAutoModeServingCertificatesTest.request("csr-own", "system:node:i-1",
                        EksAutoModeServingCertificates.SIGNER, List.of("digital signature", "server auth"), subject,
                        EksAutoModeServingCertificatesTest.dns("i-1")))
                .toString());
        when(clusterManager.execInContainerForResult(eq("k3s-1"),
                eq(new String[]{"kubectl", "certificate", "approve", "csr-gone"}), anyInt()))
                .thenReturn(new ContainerExec.Result(1, "NotFound", "", false));

        compute.reconcile(cluster, REGION);

        verify(clusterManager).execInContainerForResult(eq("k3s-1"),
                eq(new String[]{"kubectl", "certificate", "approve", "csr-own"}), anyInt());
    }

    /** A pool without a kubelet-capable worker image must leave its pending pod unplaced. */
    @Test
    void anUnschedulablePodDoesNotLaunchAnInstanceWithoutAWorkerImage() {
        EksAmiReleaseVersions.recommendedImage(imageCatalog, EksService.DEFAULT_K8S_VERSION,
                "AL2023_x86_64_STANDARD").orElseThrow().kubeletRegistersNode = false;
        compute.reconcile(cluster("prod"), REGION);

        verifyNoInstanceLaunched();
    }

    @Test
    void aPendingPodUsesAnotherWorkerCapableArchitecture() {
        EksAmiReleaseVersions.recommendedImage(imageCatalog, EksService.DEFAULT_K8S_VERSION,
                "AL2023_x86_64_STANDARD").orElseThrow().kubeletRegistersNode = false;
        CatalogInstanceType x86 = instanceTypes.instanceTypes().getFirst();
        CatalogInstanceType otherX86 = new CatalogInstanceType();
        otherX86.instanceType = "c7a.xlarge";
        otherX86.vcpu = 4;
        otherX86.memoryMib = 8192;
        otherX86.supportedArchitectures = List.of("x86_64");
        CatalogInstanceType arm = new CatalogInstanceType();
        arm.instanceType = "c7g.large";
        arm.vcpu = 2;
        arm.memoryMib = 4096;
        arm.supportedArchitectures = List.of("arm64");
        when(instanceTypes.instanceTypes()).thenReturn(List.of(x86, otherX86, arm));
        lists.put("nodepools", POOLS.replace("[\"amd64\"]", "[\"amd64\", \"arm64\"]"));
        clearInvocations(imageCatalog);

        compute.reconcile(cluster("prod"), REGION);

        String userData = verifyInstanceLaunched();
        assertTrue(userData.contains("kubernetes.io/arch=arm64"), userData);
        assertTrue(userData.contains("node.kubernetes.io/instance-type=c7g.large"), userData);
        String recommended = "/aws/service/eks/optimized-ami/" + EksService.DEFAULT_K8S_VERSION
                + "/amazon-linux-2023/";
        verify(imageCatalog).findByPublicParameterName(recommended + "x86_64/standard/recommended/image_id");
        verify(imageCatalog).findByPublicParameterName(recommended + "arm64/standard/recommended/image_id");
    }

    @Test
    void aNodesDataVolumeTakesItsNodeClassesEphemeralStorage() {
        lists.put("nodeclasses", """
                {"items": [{"metadata": {"name": "default"}, "spec": {"role": "auto-node",
                  "subnetSelectorTerms": [{"id": "subnet-a"}], "securityGroupSelectorTerms": [{"id": "sg-cluster"}],
                  "ephemeralStorage": {"size": "1536Gi", "iops": 6000, "throughput": 250,
                    "kmsKeyID": "arn:aws:kms:us-east-1:000000000000:key/abc"}}}]}""");

        compute.reconcile(cluster("prod"), REGION);

        ArgumentCaptor<List<LaunchTemplateData.BlockDeviceMapping>> devices = ArgumentCaptor.forClass(List.class);
        verify(ec2).runInstances(any(), any(), any(), anyInt(), anyInt(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), anyInt(), any(), any(), any(), any(), anyBoolean(), any(), any(),
                devices.capture(), anyBoolean(), any(), any());
        assertEquals(List.of("/dev/xvdb gp3 1536GiB 6000/250 encrypted kms=arn:aws:kms:us-east-1:000000000000:key/abc"
                        + " deleteOnTermination=true"),
                devices.getValue().stream().map(EksAutoModeComputeTest::described).toList());
    }

    /**
     * A size is in GiB, rounded up. The NodeClass kind takes Gi, G, Ti and T up to 64T (59605 GiB), so none overflows;
     * one Floci can't read counts as unset.
     */
    @ParameterizedTest
    @CsvSource({"100Gi, 100", "100G, 94", "2Ti, 2048", "64T, 59605", "lots, 80"})
    void aDataVolumesSizeIsItsQuantityInGibRoundedUp(String size, int gib) {
        JsonNode nodeClass = JacksonConfig.jsonMapper().readTree("{\"ephemeralStorage\": {\"size\": \"" + size + "\"}}");

        assertEquals(gib, EksAutoModeCompute.dataVolume(nodeClass).getEbs().getVolumeSize());
    }

    /** The data volume's defaults are the ones the bundled NodeClass kind gives a NodeClass without them. */
    @Test
    void aDataVolumesDefaultsAreTheNodeClassKinds() throws Exception {
        String manifest;
        try (InputStream in = EksAutoModeCompute.class.getResourceAsStream("/eks/auto-mode-compute.yaml")) {
            manifest = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        // Only the kind's own document: the others hold placeholders Floci fills in before applying them.
        String document = Arrays.stream(manifest.split("\n---\n"))
                .filter(part -> part.contains("\n  name: nodeclasses.eks.amazonaws.com\n")).findFirst().orElseThrow();
        JsonNode storage = new YAMLMapper().readTree(document).path("spec").path("versions").path(0).path("schema")
                .path("openAPIV3Schema").path("properties").path("spec").path("properties").path("ephemeralStorage");
        JsonNode defaults = JacksonConfig.jsonMapper().readTree("""
                {"size": "%s", "iops": %d, "throughput": %d}""".formatted(EksAutoModeCompute.DEFAULT_EPHEMERAL_SIZE,
                EksAutoModeCompute.DEFAULT_EPHEMERAL_IOPS, EksAutoModeCompute.DEFAULT_EPHEMERAL_THROUGHPUT));

        assertEquals(defaults, storage.path("default"));
        for (String field : List.of("size", "iops", "throughput")) {
            assertEquals(defaults.path(field), storage.path("properties").path(field).path("default"), field);
        }
    }

    @Test
    void aLaterPassSeesAnImageThatCanNowRegisterWorkers() {
        Ec2ImageCatalog.CatalogImage image = EksAmiReleaseVersions.recommendedImage(imageCatalog,
                EksService.DEFAULT_K8S_VERSION, "AL2023_x86_64_STANDARD").orElseThrow();
        image.kubeletRegistersNode = false;
        clearInvocations(imageCatalog);
        Cluster cluster = cluster("prod");

        compute.reconcile(cluster, REGION);
        verifyNoInstanceLaunched();

        image.kubeletRegistersNode = true;
        compute.reconcile(cluster, REGION);

        verifyInstanceLaunched();
        verify(imageCatalog, times(2)).findByPublicParameterName("/aws/service/eks/optimized-ami/"
                + EksService.DEFAULT_K8S_VERSION + "/amazon-linux-2023/x86_64/standard/recommended/image_id");
    }

    @Test
    void anUnschedulablePodGetsAnInstanceOfItsPoolInTheNodeClassesSubnetWithItsProfileTagsAndBootstrap() {
        Cluster cluster = cluster("prod");

        compute.reconcile(cluster, REGION);

        ArgumentCaptor<List<String>> groups = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<List<Tag>> tags = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<String> userData = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> profile = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<List<LaunchTemplateData.BlockDeviceMapping>> devices = ArgumentCaptor.forClass(List.class);
        // The EKS optimized AL2023 x86_64 image of the cluster's version, from the bundled catalog.
        verify(ec2).runInstances(eq(REGION), eq("ami-0abcdef1234567891"), eq("c7a.large"), eq(1), eq(1), isNull(),
                groups.capture(), eq("subnet-a"), anyString(), tags.capture(), userData.capture(), profile.capture(),
                isNull(), isNull(), eq(0), isNull(), isNull(), isNull(), anyString(), eq(false), isNull(), isNull(),
                devices.capture(), eq(false), isNull(), isNull());
        assertEquals(List.of("sg-cluster"), groups.getValue());
        // A NodeClass without ephemeralStorage gets Auto Mode's default data volume beside the image's root.
        assertEquals(List.of("/dev/xvdb gp3 80GiB 3000/125 encrypted kms=null deleteOnTermination=true"),
                devices.getValue().stream().map(EksAutoModeComputeTest::described).toList());
        // A managed instance, hidden from list and filter calls by default, as Auto Mode's are.
        verify(ec2).setInstanceOperator(eq(REGION), eq("i-1"), argThat(operator -> operator.isManaged()
                && "eks.amazonaws.com".equals(operator.getPrincipal()) && operator.isHiddenByDefault()));
        assertEquals(List.of("eks:eks-cluster-name=prod", "aws:eks:cluster-name=prod",
                        "eks:kubernetes-node-pool-name=general-purpose",
                        "eks:kubernetes-node-class-name=default", "kubernetes.io/cluster/prod=owned",
                        "aws:ec2:managed-launch=eks-auto"),
                tags.getValue().stream().map(t -> t.getKey() + "=" + t.getValue()).toList());
        assertEquals("""
                apiVersion: node.eks.aws/v1alpha1
                kind: NodeConfig
                spec:
                  cluster:
                    name: prod
                    apiServerEndpoint: https://prod.example
                    certificateAuthority: Q0E=
                  featureGates:
                    InstanceIdNodeName: true
                  kubelet:
                    flags:
                    - --node-labels=kubernetes.io/arch=amd64,kubernetes.io/os=linux,node.kubernetes.io/instance-type=c7a.large,karpenter.sh/capacity-type=on-demand,eks.amazonaws.com/instance-category=c,eks.amazonaws.com/instance-generation=7,eks.amazonaws.com/instance-family=c7a,eks.amazonaws.com/instance-size=large,eks.amazonaws.com/instance-cpu=2,eks.amazonaws.com/instance-memory=4096,karpenter.sh/nodepool=general-purpose,eks.amazonaws.com/compute-type=auto,topology.kubernetes.io/zone=us-east-1a
                """, userData.getValue());
        // The node registers with those labels, as a kubelet given the flag does.
        assertEquals("general-purpose", EksBootstrapUserData.nodeLabels(userData.getValue()).get("karpenter.sh/nodepool"));
        assertEquals("prod", EksBootstrapUserData.extractClusterName(userData.getValue()).orElseThrow());
        ArgumentCaptor<String> profileName = ArgumentCaptor.forClass(String.class);
        verify(iam).createInstanceProfile(profileName.capture(), eq("/eks/us-east-1/prod/"));
        assertTrue(profileName.getValue().matches("eks-us-east-1-prod-\\d+"));
        verify(iam).addRoleToInstanceProfile(profileName.getValue(), "auto-node");
        assertEquals("arn:aws:iam::000000000000:instance-profile/eks/us-east-1/prod/" + profileName.getValue(),
                profile.getValue());
        // Its NodeClaim, then the claim's launched status; the instance isn't tagged with it, as on AWS.
        String claim = EksAutoModeNodeClaims.name("general-purpose", "i-1");
        verifyNotTaggedWithClaim();
        verify(clusterManager).execInContainerForResult(eq("k3s-1"), argThat(cmd -> cmd.length == 3
                && "sh".equals(cmd[0]) && cmd[2].contains("\"kind\":\"NodeClaim\"")
                && cmd[2].contains("\"name\":\"" + claim + "\"")), anyInt());
        verifyClaimMarkedLaunched(claim);
    }

    /**
     * Each pass keeps the NodeClaims Auto Mode manages in step: one whose node has joined is marked registered,
     * initialized and ready; one whose instance is gone loses Karpenter's finalizer, keeping any other, and is deleted.
     * A claim Auto Mode doesn't manage is left alone.
     */
    @Test
    void nodeClaimsFollowTheirInstancesAndNodes() {
        joinedNode("i-node", "node-1");
        String live = EksAutoModeNodeClaims.name("general-purpose", "i-node");
        String gone = EksAutoModeNodeClaims.name("general-purpose", "i-gone");
        aRunningPodOn("node-1", "");
        aReadyNode("node-1");
        lists.put("nodeclaims", "{\"items\": [" + managedClaim(live, "") + ", "
                + managedClaim(gone, ", \"example.com/audit\"") + ", "
                + "{\"metadata\": {\"name\": \"someone-elses\", "
                + "\"finalizers\": [\"karpenter.sh/termination\"]}}]}");
        Cluster cluster = cluster("prod");

        compute.reconcile(cluster, REGION);

        verify(clusterManager).execInContainerForResult(eq("k3s-1"), argThat(cmd -> cmd.length > 4
                && "patch".equals(cmd[1]) && live.equals(cmd[3]) && "--subresource=status".equals(cmd[4])
                && cmd[cmd.length - 1].contains("\"nodeName\":\"node-1\"")
                && cmd[cmd.length - 1].contains("\"type\":\"Ready\",\"status\":\"True\"")), anyInt());
        verify(clusterManager).execInContainerForResult("k3s-1", new String[]{"kubectl", "patch", "nodeclaim", gone,
                "--type=merge", "-p", "{\"metadata\":{\"finalizers\":[\"example.com/audit\"]}}"}, 15);
        verify(clusterManager).execInContainerForResult("k3s-1", new String[]{"kubectl", "delete", "nodeclaim", gone,
                "--ignore-not-found=true", "--wait=false"}, 15);
        verify(clusterManager, never()).execInContainerForResult("k3s-1", new String[]{"kubectl", "delete",
                "nodeclaim", live, "--ignore-not-found=true", "--wait=false"}, 15);
        verify(clusterManager, never()).execInContainerForResult(eq("k3s-1"), argThat(cmd -> cmd.length > 3
                && "someone-elses".equals(cmd[3])), anyInt());
    }

    /**
     * A launched instance whose derived claim name another instance's claim (found by its provider ID) has already gets
     * another, so two nodes never share one claim.
     */
    @Test
    void aLaunchedInstanceWhoseClaimNameIsTakenGetsAnother() {
        Instance other = new Instance();
        other.setInstanceId("i-other");
        String taken = EksAutoModeNodeClaims.name("general-purpose", "i-1");
        other.setTags(List.of(new Tag(EksAutoModeCompute.POOL_TAG, "general-purpose")));
        instancesByState(List.of(), List.of(other), List.of());
        lists.put("nodeclaims", "{\"items\": [" + claimOf(taken, "i-other") + "]}");

        compute.reconcile(cluster("prod"), REGION);

        String claim = EksAutoModeNodeClaims.name("general-purpose", "i-1", 1);
        verifyClaimMarkedLaunched(claim);
        verifyNotTaggedWithClaim();
    }

    /**
     * A claim whose launched status was never written keeps the name its launch chose, another derivation as a claim
     * Auto Mode doesn't manage had the first: the next pass finds it by that name, keeps it and makes no other.
     */
    @Test
    void aClaimWhoseStatusWasNeverWrittenKeepsTheNameItsLaunchChose() {
        joinedNode("i-node", "node-1");
        aRunningPodOn("node-1", "");
        aReadyNode("node-1");
        String unmanaged = EksAutoModeNodeClaims.name("general-purpose", "i-node");
        String chosen = EksAutoModeNodeClaims.name("general-purpose", "i-node", 1);
        lists.put("nodeclaims", "{\"items\": [{\"metadata\": {\"name\": \"" + unmanaged + "\"}, \"status\": {}}, "
                + managedClaim(chosen, "") + "]}");

        compute.reconcile(cluster("prod"), REGION);

        verify(clusterManager, never()).execInContainerForResult(eq("k3s-1"), argThat(cmd -> cmd.length > 3
                && "nodeclaim".equals(cmd[2]) && chosen.equals(cmd[3]) && ("delete".equals(cmd[1])
                || "patch".equals(cmd[1]) && !"--subresource=status".equals(cmd[4]))), anyInt());
        verify(clusterManager, never()).execInContainerForResult(eq("k3s-1"), argThat(cmd -> cmd.length > 2
                && "sh".equals(cmd[0]) && cmd[2].contains("kubectl apply -f -")), anyInt());
        verify(clusterManager, never()).execInContainerForResult(eq("k3s-1"), argThat(cmd -> cmd.length > 3
                && "nodeclaim".equals(cmd[2]) && unmanaged.equals(cmd[3])), anyInt());
    }

    /** Claims that can't be read leave no name known to be free: the pass launches nothing, and the next one does. */
    @Test
    void noNodeIsLaunchedWhileTheClaimsCantBeRead() {
        lists.put("nodeclaims", "not json");

        compute.reconcile(cluster("prod"), REGION);

        verifyNoInstanceLaunched();

        lists.put("nodeclaims", "{\"items\": []}");
        compute.reconcile(cluster("prod"), REGION);

        verifyClaimMarkedLaunched(EksAutoModeNodeClaims.name("general-purpose", "i-1"));
    }

    /**
     * An instance's claim is the one whose provider ID names it, as Karpenter matches them, whatever its name: it is
     * kept in step, not deleted, and no other claim is made for the instance.
     */
    @Test
    void anInstancesClaimIsFoundByItsProviderId() {
        joinedNode("i-node", "node-1");
        aRunningPodOn("node-1", "");
        aReadyNode("node-1");
        lists.put("nodeclaims", "{\"items\": [" + claimOf("general-purpose-xyzzy", "i-node") + "]}");

        compute.reconcile(cluster("prod"), REGION);

        verify(clusterManager).execInContainerForResult(eq("k3s-1"), argThat(cmd -> cmd.length > 4
                && "patch".equals(cmd[1]) && "general-purpose-xyzzy".equals(cmd[3])
                && "--subresource=status".equals(cmd[4]) && cmd[cmd.length - 1].contains("\"nodeName\":\"node-1\"")),
                anyInt());
        verify(clusterManager, never()).execInContainerForResult("k3s-1", new String[]{"kubectl", "delete",
                "nodeclaim", "general-purpose-xyzzy", "--ignore-not-found=true", "--wait=false"}, 15);
        verify(clusterManager, never()).execInContainerForResult(eq("k3s-1"), argThat(cmd -> cmd.length > 2
                && "sh".equals(cmd[0]) && cmd[2].contains("kubectl apply -f -")), anyInt());
    }

    /**
     * An instance launched before Floci found claims by provider ID still has the karpenter.sh/nodeclaim tag, which
     * still names its claim, one whose status was never written included.
     */
    @Test
    void anInstanceLaunchedBeforeStillFindsItsClaimByItsOldTag() {
        Instance node = joinedNode("i-node", "node-1");
        node.setTags(List.of(new Tag(EksAutoModeCompute.POOL_TAG, "general-purpose"),
                new Tag(EksAutoModeCompute.LEGACY_NODECLAIM_TAG, "general-purpose-legcy")));
        aRunningPodOn("node-1", "");
        aReadyNode("node-1");
        lists.put("nodeclaims", "{\"items\": [" + managedClaim("general-purpose-legcy", "") + "]}");

        compute.reconcile(cluster("prod"), REGION);

        verify(clusterManager, never()).execInContainerForResult("k3s-1", new String[]{"kubectl", "delete",
                "nodeclaim", "general-purpose-legcy", "--ignore-not-found=true", "--wait=false"}, 15);
        verify(clusterManager, never()).execInContainerForResult(eq("k3s-1"), argThat(cmd -> cmd.length > 2
                && "sh".equals(cmd[0]) && cmd[2].contains("kubectl apply -f -")), anyInt());
    }

    /** A running instance whose claim is missing, as when making it failed, gets it again without a new launch. */
    @Test
    void aMissingClaimIsMadeAgainWithoutANewLaunch() {
        joinedNode("i-node", "node-1");
        String claim = EksAutoModeNodeClaims.name("general-purpose", "i-node");
        aRunningPodOn("node-1", "{\"cpu\": \"250m\", \"memory\": \"64Mi\"}");
        aReadyNode("node-1");

        compute.reconcile(cluster("prod"), REGION);

        // It requests what the pods bound to its node request, not nothing.
        verify(clusterManager).execInContainerForResult(eq("k3s-1"), argThat(cmd -> cmd.length > 2
                && "sh".equals(cmd[0]) && cmd[2].contains("\"name\":\"" + claim + "\"")
                && cmd[2].contains("\"requests\":{\"cpu\":\"250m\",\"memory\":\"" + (64L << 20)
                + "\",\"pods\":\"1\"}") && cmd[2].contains("kubectl apply -f -")), anyInt());
        verifyClaimMarkedLaunched(claim);
        verifyNoInstanceLaunched();
    }

    /**
     * With compute off, a claim left by an earlier pass whose deletion failed is deleted once its instance is
     * terminating.
     */
    @Test
    void withComputeOffALeftoverClaimOfATerminatedInstanceIsDeleted() {
        Instance late = new Instance();
        late.setInstanceId("i-late");
        late.setTags(List.of(new Tag(EksAutoModeCompute.POOL_TAG, "general-purpose")));
        instancesByState(List.of(), List.of(), List.of(late));
        String claim = EksAutoModeNodeClaims.name("general-purpose", "i-late");
        lists.put("nodeclaims", "{\"items\": [" + managedClaim(claim, "") + "]}");
        Cluster cluster = cluster("prod");
        cluster.setComputeConfig(new ComputeConfig(false, List.of(), null));

        compute.removeNodes(cluster, REGION);

        verify(clusterManager).execInContainerForResult("k3s-1", new String[]{"kubectl", "delete", "nodeclaim", claim,
                "--ignore-not-found=true", "--wait=false"}, 15);
    }

    /**
     * EC2 keeps {@code live} running, {@code stopped} stopped and {@code ended} terminated: each state filter
     * describes the instances in its states.
     */
    private void instancesByState(List<Instance> live, List<Instance> stopped, List<Instance> ended) {
        Map<String, List<Instance>> byState = Map.of("running", live, "stopped", stopped, "terminated", ended);
        when(ec2.describeInstances(eq(REGION), anyList(), any())).thenAnswer(inv -> {
            Map<String, List<String>> filters = inv.getArgument(2);
            List<Instance> found = new ArrayList<>();
            byState.forEach((state, instances) -> {
                if (filters.get("instance-state-name").contains(state)) {
                    found.addAll(instances);
                }
            });
            if (found.isEmpty()) {
                return List.of();
            }
            Reservation reservation = new Reservation();
            reservation.setInstances(found);
            return List.of(reservation);
        });
    }

    /** A running pod bound to {@code nodeName}, requesting {@code requests} (a JSON object, or empty for none). */
    private void aRunningPodOn(String nodeName, String requests) {
        String resources = requests.isEmpty() ? ""
                : ", \"containers\": [{\"resources\": {\"requests\": " + requests + "}}]";
        lists.put("pods", "{\"items\": [{\"metadata\": {}, \"spec\": {\"nodeName\": \"" + nodeName + "\""
                + resources + "}, \"status\": {\"phase\": \"Running\"}}]}");
    }

    /** The cluster's one node, {@code nodeName}, Ready. */
    private void aReadyNode(String nodeName) {
        lists.put("nodes", "{\"items\": [{\"metadata\": {\"name\": \"" + nodeName + "\", \"labels\": {}}, "
                + "\"status\": {\"conditions\": [{\"type\": \"Ready\", \"status\": \"True\"}]}}]}");
    }

    /** That no instance was tagged with its NodeClaim's name, as AWS's Auto Mode instances aren't. */
    private void verifyNotTaggedWithClaim() {
        verify(ec2, never()).createTags(anyString(), anyList(), argThat(tags -> tags.stream()
                .anyMatch(t -> EksAutoModeCompute.LEGACY_NODECLAIM_TAG.equals(t.getKey()))));
    }

    /** A claim Auto Mode manages whose status names {@code instanceId} as its provider. */
    private static String claimOf(String name, String instanceId) {
        return managedClaim(name, "").replace("\"status\": {}",
                "\"status\": {\"providerID\": \"aws:///us-east-1a/" + instanceId + "\"}");
    }

    /** That {@code claim}'s status was patched to say it was launched. */
    private void verifyClaimMarkedLaunched(String claim) {
        verify(clusterManager).execInContainerForResult(eq("k3s-1"), argThat(cmd -> cmd.length > 4
                && "patch".equals(cmd[1]) && claim.equals(cmd[3]) && "--subresource=status".equals(cmd[4])
                && cmd[cmd.length - 1].contains("\"type\":\"Launched\",\"status\":\"True\"")), anyInt());
    }

    /** The command that deletes node {@code name}, as Auto Mode runs it. */
    private static String[] deleteNode(String name) {
        return new String[]{"kubectl", "delete", "node", name, "--ignore-not-found=true", "--wait=false"};
    }

    /** A claim Auto Mode manages that is being deleted, held by Karpenter's finalizer. */
    private static String deletedClaim(String name) {
        return managedClaim(name, "").replace("\"metadata\": {",
                "\"metadata\": {\"deletionTimestamp\": \"2026-11-27T00:00:00Z\", ");
    }

    /** A claim Auto Mode manages, made {@code age} ago, with {@code expireAfter}. */
    private String claimOfAge(String name, String expireAfter, Duration age) {
        return managedClaim(name, "").replace("\"status\": {}",
                "\"spec\": {\"expireAfter\": \"" + expireAfter + "\"}, \"status\": {}").replace("\"metadata\": {",
                "\"metadata\": {\"creationTimestamp\": \"" + clock.instant().minus(age) + "\", ");
    }

    private static String managedClaim(String name, String moreFinalizers) {
        return "{\"metadata\": {\"name\": \"" + name + "\", "
                + "\"labels\": {\"app.kubernetes.io/managed-by\": \"eks\"}, "
                + "\"finalizers\": [\"karpenter.sh/termination\"" + moreFinalizers + "]}, \"status\": {}}";
    }

    /**
     * A pool at its limit launches nothing more for a pending pod, and its status says what its joined nodes have,
     * as AWS shows it: their CPU, memory and pods, and how many they are.
     */
    @Test
    void aPoolAtItsLimitLaunchesNothingAndItsStatusShowsItsNodes() {
        joinedNode("i-node", "node-1");
        // Cordoned, so the pending pod has no room on it and would get a node of its own but for the limit.
        lists.put("nodes", "{\"items\": [{\"metadata\": {\"name\": \"node-1\", \"labels\": {}}, "
                + "\"spec\": {\"unschedulable\": true}, "
                + "\"status\": {\"capacity\": {\"cpu\": \"2\", \"memory\": \"4194304Ki\", \"pods\": \"110\"}}}]}");
        lists.put("nodepools", poolsWith(2, "{}").replace("\"spec\": {\"template\"",
                "\"spec\": {\"limits\": {\"cpu\": \"2\"}, \"template\""));
        Cluster cluster = cluster("prod");

        compute.reconcile(cluster, REGION);

        verifyNoInstanceLaunched();
        assertEquals(List.of(MAPPER.readTree("{\"resources\": {\"cpu\": \"2\", \"memory\": \"4194304Ki\", "
                + "\"pods\": \"110\", \"nodes\": \"1\"}, \"nodes\": 1, \"conditions\": ["
                + poolConditions(true, 2, PASS_TIME, PASS_TIME) + "]}")), poolStatusPatches());
    }

    /**
     * A pool whose NodeClass exists is Ready, with the conditions Karpenter's nodepool controllers write on it,
     * each observing the pool's generation, so Argo CD's NodePool health check finds it Healthy.
     */
    @Test
    void aPoolWhoseNodeClassExistsIsReady() {
        lists.put("pods", "{\"items\": []}");
        lists.put("nodepools", poolsWith(3, "{}"));

        compute.reconcile(cluster("prod"), REGION);

        assertEquals(List.of(MAPPER.readTree(poolStatus(poolConditions(true, 3, PASS_TIME, PASS_TIME)))),
                poolStatusPatches());
    }

    /** A pool whose NodeClass doesn't exist isn't ready, as Karpenter's readiness controller says. */
    @Test
    void aPoolWhoseNodeClassIsMissingIsNotReady() {
        lists.put("pods", "{\"items\": []}");
        lists.put("nodepools", poolsWith(3, "{}"));
        lists.put("nodeclasses", "{\"items\": []}");

        compute.reconcile(cluster("prod"), REGION);

        assertEquals(List.of(MAPPER.readTree(poolStatus(poolConditions(false, 3, PASS_TIME, PASS_TIME)))),
                poolStatusPatches());
    }

    /**
     * A pool whose resources are up to date but which has no conditions yet gets them, and once its status says so
     * a later pass doesn't write it again.
     */
    @Test
    void aPoolsConditionsAreWrittenOnceTheyAreMissing() {
        lists.put("pods", "{\"items\": []}");
        lists.put("nodepools", poolsWith(3, poolStatus()));
        Cluster cluster = cluster("prod");

        compute.reconcile(cluster, REGION);
        List<JsonNode> first = poolStatusPatches();
        assertEquals(List.of(MAPPER.readTree(poolStatus(poolConditions(true, 3, PASS_TIME, PASS_TIME)))), first);
        lists.put("nodepools", poolsWith(3, first.getFirst().toString()));
        clock.advance(Duration.ofMinutes(5));
        compute.reconcile(cluster, REGION);

        assertEquals(first, poolStatusPatches());
    }

    /**
     * A condition whose status doesn't change keeps its lastTransitionTime and observes the pool's new generation;
     * one whose status changes gets the time of the pass, as operatorpkg's condition set does.
     */
    @Test
    void aConditionKeepsItsLastTransitionTimeWhileItsStatusStays() {
        lists.put("pods", "{\"items\": []}");
        lists.put("nodeclasses", "{\"items\": []}");
        lists.put("nodepools", poolsWith(4, poolStatus(poolConditions(true, 3, EARLIER, EARLIER))));

        compute.reconcile(cluster("prod"), REGION);

        assertEquals(List.of(MAPPER.readTree(poolStatus(poolConditions(false, 4, EARLIER, PASS_TIME)))),
                poolStatusPatches());
    }

    /**
     * A condition another controller wrote on the pool stays where it is when Floci sets its own, as operatorpkg's
     * condition set only touches its own types, and the next pass leaves the pool alone.
     */
    @Test
    void aConditionOfAnotherTypeStaysOnThePool() {
        String other = """
                {"type": "NodeRegistrationHealthy", "status": "Unknown", "reason": "AwaitingReconciliation",
                 "message": "object is awaiting reconciliation", "lastTransitionTime": "%s", "observedGeneration": 3}"""
                .formatted(EARLIER);
        lists.put("pods", "{\"items\": []}");
        lists.put("nodepools", poolsWith(3, poolStatus(other)));
        Cluster cluster = cluster("prod");

        compute.reconcile(cluster, REGION);
        List<JsonNode> first = poolStatusPatches();
        assertEquals(List.of(MAPPER.readTree(poolStatus(other, poolConditions(true, 3, PASS_TIME, PASS_TIME)))),
                first);
        lists.put("nodepools", poolsWith(3, first.getFirst().toString()));
        compute.reconcile(cluster, REGION);

        assertEquals(first, poolStatusPatches());
    }

    /**
     * The status patch carries the pool's resourceVersion as listed, so the API server refuses it with a conflict
     * when the pool changed in between, and the next pass works from the change.
     */
    @Test
    void aPoolsStatusPatchCarriesItsListedResourceVersion() {
        lists.put("pods", "{\"items\": []}");
        lists.put("nodepools", poolsWith(3, "{}").replace("\"generation\": 3",
                "\"generation\": 3, \"resourceVersion\": \"4711\""));

        compute.reconcile(cluster("prod"), REGION);

        assertEquals(List.of(MAPPER.readTree("{\"resourceVersion\": \"4711\"}")),
                poolPatches().stream().map(patch -> patch.path("metadata")).toList());
    }

    /**
     * NodeClasses that can't be read leave the pool's conditions as they are, out of the patch, while its resources
     * and node count are still kept up to date.
     */
    @Test
    void aPoolKeepsItsConditionsWhileTheNodeClassesCantBeRead() {
        lists.put("pods", "{\"items\": []}");
        lists.put("nodepools", poolsWith(3, poolStatus(poolConditions(true, 3, EARLIER, EARLIER))
                .replace("\"nodes\": 0", "\"nodes\": 1")));
        doReturn(new ContainerExec.Result(1, "", "nodeclasses are forbidden", false)).when(clusterManager)
                .execInContainerForResult(eq("k3s-1"),
                        argThat(cmd -> cmd != null && cmd.length > 2 && "nodeclasses".equals(cmd[2])), anyInt());

        compute.reconcile(cluster("prod"), REGION);

        assertEquals(List.of(MAPPER.readTree(poolStatus().replace(", \"conditions\": []", ""))), poolStatusPatches());
    }

    /** {@link #POOLS} with its pool at {@code generation} and with {@code status}. */
    private static String poolsWith(int generation, String status) {
        String pools = POOLS.replace("{\"name\": \"general-purpose\"}",
                "{\"name\": \"general-purpose\", \"generation\": " + generation + "}");
        return pools.substring(0, pools.length() - "}]}".length()) + ", \"status\": " + status + "}]}";
    }

    /** The status of a pool without nodes, with {@code conditions}. */
    private static String poolStatus(String... conditions) {
        return "{\"resources\": {\"cpu\": \"0\", \"memory\": \"0Ki\", \"pods\": \"0\", \"nodes\": \"0\"}, "
                + "\"nodes\": 0, \"conditions\": [" + String.join(", ", conditions) + "]}";
    }

    /**
     * The three conditions Karpenter keeps on a pool at {@code generation}, its NodeClass found or not:
     * ValidationSucceeded since {@code validatedSince}, NodeClassReady and Ready since {@code nodeClassSince}.
     */
    private static String poolConditions(boolean nodeClassFound, int generation, String validatedSince,
                                         String nodeClassSince) {
        String nodeClassReady = nodeClassFound
                ? "\"status\": \"True\", \"reason\": \"NodeClassReady\", \"message\": \"\""
                : "\"status\": \"False\", \"reason\": \"NodeClassNotFound\", "
                        + "\"message\": \"NodeClass not found on cluster\"";
        String ready = nodeClassFound
                ? "\"status\": \"True\", \"reason\": \"Ready\", \"message\": \"\""
                : "\"status\": \"False\", \"reason\": \"UnhealthyDependents\", \"message\": \"NodeClassReady=False\"";
        String at = ", \"observedGeneration\": " + generation + "}";
        return "{\"type\": \"ValidationSucceeded\", \"status\": \"True\", \"reason\": \"ValidationSucceeded\", "
                + "\"message\": \"\", \"lastTransitionTime\": \"" + validatedSince + "\"" + at + ", "
                + "{\"type\": \"NodeClassReady\", " + nodeClassReady + ", \"lastTransitionTime\": \"" + nodeClassSince
                + "\"" + at + ", "
                + "{\"type\": \"Ready\", " + ready + ", \"lastTransitionTime\": \"" + nodeClassSince + "\"" + at;
    }

    /** The statuses the passes so far patched the NodePools with, in order. */
    private List<JsonNode> poolStatusPatches() {
        return poolPatches().stream().map(patch -> patch.path("status")).toList();
    }

    /** The patches the passes so far sent the NodePools' status, in order. */
    private List<JsonNode> poolPatches() {
        ArgumentCaptor<String[]> commands = ArgumentCaptor.forClass(String[].class);
        verify(clusterManager, atLeast(0)).execInContainerForResult(eq("k3s-1"), commands.capture(), anyInt());
        return commands.getAllValues().stream()
                .filter(cmd -> cmd.length > 3 && "patch".equals(cmd[1]) && "nodepool".equals(cmd[2]))
                .map(cmd -> MAPPER.readTree(cmd[cmd.length - 1])).toList();
    }

    @Test
    void aPoolWhoseNodeClassIsMissingOrWhoseImageTheCatalogLacksLaunchesNothing() {
        lists.put("nodeclasses", "{\"items\": []}");
        compute.reconcile(cluster("prod"), REGION);

        lists.put("nodeclasses", NODE_CLASSES);
        Cluster unsupported = cluster("prod");
        unsupported.setVersion("1.0");
        compute.reconcile(unsupported, REGION);

        verifyNoInstanceLaunched();
    }

    @Test
    void aLaunchWhoseClusterWasDeletedMeanwhileIsUndone() {
        // Running when the launch starts, gone once the instance is up.
        when(eksService.runningClusters()).thenReturn(List.of(new AccountAwareStorageBackend.AccountEntry<>(
                "000000000000", "prod", cluster("prod"))), List.of());
        Instance launched = new Instance();
        launched.setInstanceId("i-1");
        Reservation reservation = new Reservation();
        reservation.setInstances(List.of(launched));
        when(ec2.describeInstances(eq(REGION), anyList(), any())).thenReturn(List.of(), List.of(reservation));

        compute.reconcile(cluster("prod"), REGION);

        verify(ec2).terminateInstances(REGION, List.of("i-1"));
    }

    @Test
    void aNodeThatNeverRegisteredIsTerminatedAndItsPodsGetAnother() {
        Instance stuck = new Instance();
        stuck.setInstanceId("i-stuck");
        stuck.setInstanceType("c7a.large");
        stuck.setLaunchTime(clock.instant().minus(EksAutoModeCompute.REGISTRATION_WAIT).minusSeconds(1));
        stuck.setTags(List.of(new Tag(EksAutoModeCompute.POOL_TAG, "general-purpose")));
        Reservation reservation = new Reservation();
        reservation.setInstances(List.of(stuck));
        when(ec2.describeInstances(eq(REGION), anyList(), any())).thenReturn(List.of(reservation));
        when(clusterManager.deriveInstanceNodeName(any(), eq(REGION))).thenReturn("never-joined");

        compute.reconcile(cluster("prod"), REGION);

        verify(ec2).terminateInstances(REGION, List.of("i-stuck"));
        verifyInstanceLaunched();
    }

    /**
     * As Auto Mode consolidates: a node that runs no workload for its pool's consolidateAfter is tainted as
     * disrupted, its node taken out and its instance terminated; a pod running on it again starts the wait over.
     */
    @Test
    void aNodeEmptyForItsPoolsConsolidateAfterIsRemoved() {
        Instance node = joinedNode("i-node", "node-1");
        lists.put("pods", "{\"items\": []}");
        lists.put("nodes", "{\"items\": [{\"metadata\": {\"name\": \"node-1\", \"labels\": {}}}]}");
        lists.put("nodepools", POOLS.replace("\"spec\": {\"template\"",
                "\"spec\": {\"disruption\": {\"consolidateAfter\": \"30s\"}, \"template\""));
        Cluster cluster = cluster("prod");

        compute.reconcile(cluster, REGION);
        clock.advance(Duration.ofSeconds(20));
        // A pod runs there for a while, which starts the wait over.
        aRunningPodOn("node-1", "");
        compute.reconcile(cluster, REGION);
        lists.put("pods", "{\"items\": []}");
        clock.advance(Duration.ofSeconds(20));
        compute.reconcile(cluster, REGION);
        clock.advance(Duration.ofSeconds(20));
        compute.reconcile(cluster, REGION);
        verify(ec2, never()).terminateInstances(REGION, List.of("i-node"));

        clock.advance(Duration.ofSeconds(11));
        compute.reconcile(cluster, REGION);

        // Tainted as disrupted and drained, then its node goes before its instance does.
        InOrder order = inOrder(clusterManager, ec2);
        order.verify(clusterManager).execInContainerForResult("k3s-1", new String[]{"kubectl", "taint", "node",
                "node-1", "karpenter.sh/disrupted:NoSchedule", "--overwrite"}, 15);
        order.verify(clusterManager).execInContainerForResult("k3s-1", DRAIN_NODE_1, 15);
        order.verify(clusterManager).removeJoinedNode(cluster, node);
        order.verify(ec2).terminateInstances(REGION, List.of("i-node"));
    }

    /**
     * A pod the scheduler bound to the node after the pass read the pods, but before it was tainted, keeps it: the
     * pass looks again once the node is tainted, and takes the taint off.
     */
    @Test
    void aPodBoundJustBeforeTheTaintKeepsTheNode() {
        Instance node = joinedNode("i-node", "node-1");
        lists.put("pods", "{\"items\": []}");
        lists.put("nodes", "{\"items\": [{\"metadata\": {\"name\": \"node-1\", \"labels\": {}}}]}");
        lists.put("nodepools", POOLS.replace("\"spec\": {\"template\"",
                "\"spec\": {\"disruption\": {\"consolidateAfter\": \"0s\"}, \"template\""));
        when(clusterManager.execInContainerForResult(eq("k3s-1"),
                argThat(cmd -> List.of(cmd).contains("--field-selector")), anyInt()))
                .thenReturn(new ContainerExec.Result(0, "{\"items\": [{\"metadata\": {}, "
                        + "\"spec\": {\"nodeName\": \"node-1\"}, \"status\": {\"phase\": \"Pending\"}}]}", "", false));
        Cluster cluster = cluster("prod");

        compute.reconcile(cluster, REGION);

        verify(clusterManager).execInContainerForResult("k3s-1", new String[]{"kubectl", "taint", "node", "node-1",
                "karpenter.sh/disrupted:NoSchedule", "--overwrite"}, 15);
        verify(clusterManager).execInContainerForResult("k3s-1", new String[]{"kubectl", "taint", "node", "node-1",
                "karpenter.sh/disrupted:NoSchedule-"}, 15);
        verify(clusterManager, never()).removeJoinedNode(cluster, node);
        verify(ec2, never()).terminateInstances(anyString(), anyList());
    }

    /**
     * A node a removal left tainted as disrupted, because it was called off and taking the taint off failed or the
     * pass failed after the taint, has it taken off by the next pass once it runs a workload again.
     */
    @Test
    void aBusyNodeLeftTaintedAsDisruptedHasTheTaintTakenOff() {
        Instance node = joinedNode("i-node", "node-1");
        aRunningPodOn("node-1", "");
        lists.put("nodes", "{\"items\": [{\"metadata\": {\"name\": \"node-1\", \"labels\": {}}, \"spec\": "
                + "{\"unschedulable\": true, "
                + "\"taints\": [{\"key\": \"karpenter.sh/disrupted\", \"effect\": \"NoSchedule\"}]}}]}");
        lists.put("nodepools", POOLS.replace("\"spec\": {\"template\"",
                "\"spec\": {\"disruption\": {\"consolidateAfter\": \"0s\"}, \"template\""));
        Cluster cluster = cluster("prod");

        compute.reconcile(cluster, REGION);

        // A drain that failed left it cordoned too: that is undone first, and the taint last.
        InOrder order = inOrder(clusterManager);
        order.verify(clusterManager).execInContainerForResult("k3s-1", new String[]{"kubectl", "uncordon", "node-1"}, 15);
        order.verify(clusterManager).execInContainerForResult("k3s-1", new String[]{"kubectl", "taint", "node",
                "node-1", "karpenter.sh/disrupted:NoSchedule-"}, 15);
        verify(clusterManager, never()).removeJoinedNode(cluster, node);
        verify(ec2, never()).terminateInstances(anyString(), anyList());
    }

    /**
     * The node of an Auto Mode instance that is terminated, one that registered while a pass terminated its
     * instance, or whose deletion failed after it, is deleted by the next pass. A node no Auto Mode instance is
     * named for stays, though it carries a pool's label and the Auto Mode compute label, as the cluster's own node
     * can; so does one whose name a live instance's node has again.
     */
    @Test
    void theNodeOfATerminatedAutoModeInstanceIsDeleted() {
        Instance live = joinedNode("i-node", "node-1");
        Instance dead = new Instance();
        dead.setInstanceId("i-dead");
        Instance reused = new Instance();
        reused.setInstanceId("i-old");
        Instance replaced = new Instance();
        replaced.setInstanceId("i-gone");
        when(clusterManager.deriveInstanceNodeName(dead, REGION)).thenReturn("stray");
        when(clusterManager.deriveInstanceNodeName(reused, REGION)).thenReturn("node-1");
        when(clusterManager.deriveInstanceNodeName(replaced, REGION)).thenReturn("taken");
        instancesByState(List.of(live), List.of(), List.of(dead, reused, replaced));
        lists.put("pods", "{\"items\": []}");
        String autoLabels = "{\"karpenter.sh/nodepool\": \"general-purpose\", "
                + "\"eks.amazonaws.com/compute-type\": \"auto\"}";
        // A node group's worker joined under the name of a terminated Auto Mode instance's node: its provider ID is
        // its own.
        lists.put("nodes", "{\"items\": ["
                + "{\"metadata\": {\"name\": \"node-1\", \"labels\": " + autoLabels + "}, "
                + "\"spec\": {\"providerID\": \"aws:///us-east-1a/i-node\"}},"
                + "{\"metadata\": {\"name\": \"stray\", \"labels\": " + autoLabels + "}, "
                + "\"spec\": {\"providerID\": \"aws:///us-east-1a/i-dead\"}},"
                + "{\"metadata\": {\"name\": \"taken\", \"labels\": {}}, "
                + "\"spec\": {\"providerID\": \"aws:///us-east-1a/i-worker\"}},"
                + "{\"metadata\": {\"name\": \"cluster-node\", \"labels\": " + autoLabels + "}}]}");
        lists.put("nodepools", POOLS.replace("\"spec\": {\"template\"",
                "\"spec\": {\"disruption\": {\"consolidateAfter\": \"Never\"}, \"template\""));
        Cluster cluster = cluster("prod");

        compute.reconcile(cluster, REGION);

        verify(clusterManager).execInContainerForResult("k3s-1", deleteNode("stray"), 15);
        verify(clusterManager, never()).execInContainerForResult("k3s-1", deleteNode("node-1"), 15);
        verify(clusterManager, never()).execInContainerForResult("k3s-1", deleteNode("cluster-node"), 15);
        verify(clusterManager, never()).execInContainerForResult("k3s-1", deleteNode("taken"), 15);
    }

    /**
     * A live instance's node left under its private DNS name from before Auto Mode nodes took their instance IDs,
     * as a cluster kept from before this change has, goes on the next pass; its node under the instance ID stays, and
     * so does a node of that DNS name another instance's provider ID names.
     */
    @Test
    void aLiveInstancesNodeLeftUnderItsDnsNameIsDeleted() {
        Instance live = joinedNode("i-node", "i-node");
        when(clusterManager.deriveInstanceDnsName(live, REGION)).thenReturn("ip-10-0-1-10.ec2.internal");
        lists.put("pods", "{\"items\": []}");
        lists.put("nodes", "{\"items\": ["
                + "{\"metadata\": {\"name\": \"i-node\", \"labels\": {}}, "
                + "\"spec\": {\"providerID\": \"aws:///us-east-1a/i-node\"}},"
                + "{\"metadata\": {\"name\": \"ip-10-0-1-10.ec2.internal\", \"labels\": {}}, "
                + "\"spec\": {\"providerID\": \"aws:///us-east-1a/i-node\"}}]}");
        lists.put("nodepools", POOLS.replace("\"spec\": {\"template\"",
                "\"spec\": {\"disruption\": {\"consolidateAfter\": \"Never\"}, \"template\""));

        compute.reconcile(cluster("prod"), REGION);

        verify(clusterManager).execInContainerForResult("k3s-1", deleteNode("ip-10-0-1-10.ec2.internal"), 15);
        verify(clusterManager, never()).execInContainerForResult("k3s-1", deleteNode("i-node"), 15);

        // Another instance's worker under that name now: its provider ID isn't this instance's.
        lists.put("nodes", "{\"items\": [{\"metadata\": {\"name\": \"ip-10-0-1-10.ec2.internal\", \"labels\": {}}, "
                + "\"spec\": {\"providerID\": \"aws:///us-east-1a/i-worker\"}}]}");
        compute.reconcile(cluster("prod"), REGION);
        verify(clusterManager, times(1)).execInContainerForResult("k3s-1", deleteNode("ip-10-0-1-10.ec2.internal"), 15);
    }

    /**
     * With compute off, a worker that was joining when it was terminated and registered while it shut down has its
     * node deleted by the next pass too, as with compute on.
     */
    @Test
    void withComputeOffTheNodeOfAWorkerThatRegisteredWhileTerminatingIsDeleted() {
        Instance late = new Instance();
        late.setInstanceId("i-late");
        when(clusterManager.deriveInstanceNodeName(late, REGION)).thenReturn("late-node");
        instancesByState(List.of(), List.of(), List.of(late));
        lists.put("nodes", "{\"items\": [{\"metadata\": {\"name\": \"late-node\", \"labels\": {}}, "
                + "\"spec\": {\"providerID\": \"aws:///us-east-1a/i-late\"}}]}");
        Cluster cluster = cluster("prod");
        cluster.setComputeConfig(new ComputeConfig(false, List.of(), null));

        compute.removeNodes(cluster, REGION);

        verify(clusterManager).execInContainerForResult("k3s-1", deleteNode("late-node"), 15);
        verify(ec2, never()).terminateInstances(anyString(), anyList());
    }

    /**
     * A terminated instance's node left under its private DNS name, as when compute is turned off before a pass
     * after the upgrade has swept it, goes too.
     */
    @Test
    void aTerminatedInstancesNodeLeftUnderItsDnsNameIsDeleted() {
        Instance ended = new Instance();
        ended.setInstanceId("i-old");
        when(clusterManager.deriveInstanceNodeName(ended, REGION)).thenReturn("i-old");
        when(clusterManager.deriveInstanceDnsName(ended, REGION)).thenReturn("ip-10-0-1-11.ec2.internal");
        instancesByState(List.of(), List.of(), List.of(ended));
        lists.put("nodes", "{\"items\": [{\"metadata\": {\"name\": \"ip-10-0-1-11.ec2.internal\", \"labels\": {}}, "
                + "\"spec\": {\"providerID\": \"aws:///us-east-1a/i-old\"}}]}");
        Cluster cluster = cluster("prod");
        cluster.setComputeConfig(new ComputeConfig(false, List.of(), null));

        compute.removeNodes(cluster, REGION);

        verify(clusterManager).execInContainerForResult("k3s-1", deleteNode("ip-10-0-1-11.ec2.internal"), 15);
    }

    /** A node whose kubelet runs keeps its pods' graceful shutdown: the drain gives them their grace period. */
    @Test
    void aKubeletsNodeIsDrainedWithItsPodsGracePeriod() {
        Instance node = kubeletNodeOfADeletedPool("True");
        Cluster cluster = cluster("prod");

        compute.reconcile(cluster, REGION);

        verify(clusterManager).execInContainerForResult("k3s-1", new String[]{"kubectl", "drain", "node-1",
                "--ignore-daemonsets", "--delete-emptydir-data", "--force", "--timeout=10s"}, 15);
        verify(clusterManager).removeJoinedNode(cluster, node);
    }

    /**
     * A node whose kubelet doesn't answer, NotReady as one whose instance stopped is, can't finish its pods' graceful
     * shutdown: the drain lets them go at once rather than leave them terminating and the drain timing out every
     * pass, so the node and its instance go.
     */
    @Test
    void aNodeWhoseKubeletDoesntAnswerIsDrainedWithoutAGracePeriod() {
        Instance node = kubeletNodeOfADeletedPool("False");
        Cluster cluster = cluster("prod");

        compute.reconcile(cluster, REGION);

        verify(clusterManager).execInContainerForResult("k3s-1", new String[]{"kubectl", "drain", "node-1",
                "--ignore-daemonsets", "--delete-emptydir-data", "--force", "--timeout=10s", "--grace-period=0"}, 15);
        verify(clusterManager).removeJoinedNode(cluster, node);
        verify(ec2).terminateInstances(REGION, List.of("i-node"));
    }

    /** node-1, whose kubelet registered it, Ready as {@code ready} says, of a pool that's gone. */
    private Instance kubeletNodeOfADeletedPool(String ready) {
        Instance node = joinedNode("i-node", "node-1");
        when(clusterManager.kubeletRegistersNode(node)).thenReturn(true);
        lists.put("pods", "{\"items\": []}");
        lists.put("nodes", "{\"items\": [{\"metadata\": {\"name\": \"node-1\", \"labels\": {}}, \"status\": "
                + "{\"conditions\": [{\"type\": \"Ready\", \"status\": \"" + ready + "\"}]}}]}");
        lists.put("nodepools", "{\"items\": []}");
        return node;
    }

    /**
     * The nodes of a NodePool that was deleted, or that UpdateClusterConfig dropped, go as Karpenter removes them:
     * tainted as disrupted and drained, whatever they run, then deleted and terminated.
     */
    @Test
    void aDeletedPoolsNodeIsDrainedAndRemoved() {
        Instance node = joinedNode("i-node", "node-1");
        aRunningPodOn("node-1", "");
        lists.put("nodes", "{\"items\": [{\"metadata\": {\"name\": \"node-1\", \"labels\": {}}}]}");
        lists.put("nodepools", "{\"items\": []}");
        Cluster cluster = cluster("prod");

        compute.reconcile(cluster, REGION);

        InOrder order = inOrder(clusterManager, ec2);
        order.verify(clusterManager).execInContainerForResult("k3s-1", new String[]{"kubectl", "taint", "node",
                "node-1", "karpenter.sh/disrupted:NoSchedule", "--overwrite"}, 15);
        order.verify(clusterManager).execInContainerForResult("k3s-1", DRAIN_NODE_1, 15);
        order.verify(clusterManager).removeJoinedNode(cluster, node);
        order.verify(ec2).terminateInstances(REGION, List.of("i-node"));
    }

    /**
     * A NodeClaim deleted while its instance runs, as {@code kubectl delete nodeclaim} does, has its node removed the
     * way a deleted pool's is; Karpenter's finalizer holds the claim until its instance has gone.
     */
    @Test
    void aDeletedClaimsNodeIsDrainedAndRemoved() {
        Instance node = joinedNode("i-node", "node-1");
        aRunningPodOn("node-1", "");
        lists.put("nodes", "{\"items\": [{\"metadata\": {\"name\": \"node-1\", \"labels\": {}}}]}");
        String claim = EksAutoModeNodeClaims.name("general-purpose", "i-node");
        lists.put("nodeclaims", "{\"items\": [" + deletedClaim(claim) + "]}");
        Cluster cluster = cluster("prod");

        compute.reconcile(cluster, REGION);

        InOrder order = inOrder(clusterManager, ec2);
        order.verify(clusterManager).execInContainerForResult("k3s-1", new String[]{"kubectl", "taint", "node",
                "node-1", "karpenter.sh/disrupted:NoSchedule", "--overwrite"}, 15);
        order.verify(clusterManager).execInContainerForResult("k3s-1", DRAIN_NODE_1, 15);
        order.verify(clusterManager).removeJoinedNode(cluster, node);
        order.verify(ec2).terminateInstances(REGION, List.of("i-node"));
        // The claim keeps its finalizer this pass; the next one, with the instance gone, takes it off.
        verify(clusterManager, never()).execInContainerForResult("k3s-1", new String[]{"kubectl", "patch",
                "nodeclaim", claim, "--type=merge", "-p", "{\"metadata\":{\"finalizers\":null}}"}, 15);
    }

    /**
     * A claim that has lived its expireAfter is deleted and its node goes in the same pass, as a deleted claim's
     * does, whatever the pool's disruption budgets, as AWS expired a 5m pool's claims, its 0-node budget aside; a
     * claim not yet that old stays.
     */
    @Test
    void anExpiredClaimIsDeletedAndItsNodeGoes() {
        Instance node = joinedNode("i-node", "node-1");
        aRunningPodOn("node-1", "");
        lists.put("nodes", "{\"items\": [{\"metadata\": {\"name\": \"node-1\", \"labels\": {}}}]}");
        lists.put("nodepools", POOLS.replace("\"spec\": {\"template\"",
                "\"spec\": {\"disruption\": {\"budgets\": [{\"nodes\": \"0\"}]}, \"template\""));
        String claim = EksAutoModeNodeClaims.name("general-purpose", "i-node");
        lists.put("nodeclaims", "{\"items\": [" + claimOfAge(claim, "5m", Duration.ofMinutes(5)) + "]}");
        Cluster cluster = cluster("prod");

        compute.reconcile(cluster, REGION);

        InOrder order = inOrder(clusterManager, ec2);
        order.verify(clusterManager).execInContainerForResult("k3s-1", new String[]{"kubectl", "delete", "nodeclaim",
                claim, "--wait=false"}, 15);
        order.verify(clusterManager).execInContainerForResult("k3s-1", new String[]{"kubectl", "taint", "node",
                "node-1", "karpenter.sh/disrupted:NoSchedule", "--overwrite"}, 15);
        order.verify(clusterManager).execInContainerForResult("k3s-1", DRAIN_NODE_1, 15);
        order.verify(clusterManager).removeJoinedNode(cluster, node);
        order.verify(ec2).terminateInstances(REGION, List.of("i-node"));
    }

    /**
     * A claim younger than its expireAfter, or whose expireAfter is Never and younger than Auto Mode's 21 days, isn't
     * deleted; a Never claim past them is.
     */
    @Test
    void aClaimNotYetExpiredStays() {
        joinedNode("i-node", "node-1");
        aRunningPodOn("node-1", "");
        aReadyNode("node-1");
        String claim = EksAutoModeNodeClaims.name("general-purpose", "i-node");
        lists.put("nodeclaims", "{\"items\": [" + claimOfAge(claim, "5m", Duration.ofMinutes(4)) + "]}");

        compute.reconcile(cluster("prod"), REGION);

        // A claim whose expireAfter is Never stays until Auto Mode's 21 days are up.
        lists.put("nodeclaims", "{\"items\": [" + claimOfAge(claim, "Never", Duration.ofDays(20)) + "]}");
        compute.reconcile(cluster("prod"), REGION);

        verify(clusterManager, never()).execInContainerForResult("k3s-1", new String[]{"kubectl", "delete",
                "nodeclaim", claim, "--wait=false"}, 15);
        verify(ec2, never()).terminateInstances(anyString(), anyList());

        lists.put("nodeclaims", "{\"items\": [" + claimOfAge(claim, "Never", Duration.ofDays(21)) + "]}");
        compute.reconcile(cluster("prod"), REGION);

        verify(clusterManager).execInContainerForResult("k3s-1", new String[]{"kubectl", "delete", "nodeclaim", claim,
                "--wait=false"}, 15);
    }

    /** A deleted claim whose instance was stopped has its node deleted, without a drain, and its instance ended. */
    @Test
    void aDeletedClaimsStoppedInstanceIsRemoved() {
        Instance stopped = new Instance();
        stopped.setInstanceId("i-stopped");
        stopped.setTags(List.of(new Tag(EksAutoModeCompute.POOL_TAG, "general-purpose")));
        instancesByState(List.of(), List.of(stopped), List.of());
        String claim = EksAutoModeNodeClaims.name("general-purpose", "i-stopped");
        lists.put("nodeclaims", "{\"items\": [" + deletedClaim(claim) + "]}");
        lists.put("pods", "{\"items\": []}");
        Cluster cluster = cluster("prod");

        compute.reconcile(cluster, REGION);

        InOrder order = inOrder(clusterManager, ec2);
        order.verify(clusterManager).removeJoinedNode(cluster, stopped);
        order.verify(ec2).terminateInstances(REGION, List.of("i-stopped"));
        verify(clusterManager, never()).execInContainerForResult(eq("k3s-1"), argThat(cmd -> cmd.length > 1
                && "drain".equals(cmd[1])), anyInt());
    }

    /**
     * A pool's nodes that are already unavailable use up its disruption budget first, as Karpenter counts it: of two
     * nodes, at 10% one may go, and with one not Ready the empty other stays; once it is Ready again, the empty one
     * goes.
     */
    @Test
    void aNotReadyNodeUsesUpThePoolsBudget() {
        Instance empty = joinedNode("i-empty", "empty-node");
        Instance sick = new Instance();
        sick.setInstanceId("i-sick");
        sick.setInstanceType("c7a.large");
        sick.setLaunchTime(clock.instant());
        sick.setTags(List.of(new Tag(EksAutoModeCompute.POOL_TAG, "general-purpose")));
        when(clusterManager.deriveInstanceNodeName(sick, REGION)).thenReturn("sick-node");
        Reservation both = new Reservation();
        both.setInstances(List.of(empty, sick));
        when(ec2.describeInstances(eq(REGION), anyList(), any())).thenReturn(List.of(both));
        lists.put("pods", "{\"items\": [{\"metadata\": {}, \"spec\": {\"nodeName\": \"sick-node\"}, "
                + "\"status\": {\"phase\": \"Running\"}}]}");
        String nodes = "{\"items\": [{\"metadata\": {\"name\": \"empty-node\", \"labels\": {}}},"
                + "{\"metadata\": {\"name\": \"sick-node\", \"labels\": {}}, \"status\": {\"conditions\": "
                + "[{\"type\": \"Ready\", \"status\": \"%s\"}]}}]}";
        lists.put("nodes", nodes.formatted("Unknown"));
        lists.put("nodepools", POOLS.replace("\"spec\": {\"template\"",
                "\"spec\": {\"disruption\": {\"consolidateAfter\": \"0s\"}, \"template\""));
        Cluster cluster = cluster("prod");

        compute.reconcile(cluster, REGION);
        verify(clusterManager, never()).removeJoinedNode(cluster, empty);

        lists.put("nodes", nodes.formatted("True"));
        compute.reconcile(cluster, REGION);
        verify(clusterManager).removeJoinedNode(cluster, empty);
        verify(clusterManager, never()).removeJoinedNode(cluster, sick);
    }

    /**
     * A budget's percentage is of the pool's joined nodes: one still joining isn't counted, as Karpenter leaves out
     * nodes that aren't initialized. Ten empty joined nodes and one joining, at 10%, lose one node a pass, not two.
     */
    @Test
    void aBudgetsPercentageLeavesOutNodesStillJoining() {
        List<Instance> instances = new ArrayList<>();
        StringBuilder nodes = new StringBuilder("{\"items\": [");
        for (int i = 0; i < 11; i++) {
            Instance instance = new Instance();
            instance.setInstanceId("i-" + i);
            instance.setInstanceType("c7a.large");
            instance.setLaunchTime(clock.instant());
            instance.setTags(List.of(new Tag(EksAutoModeCompute.POOL_TAG, "general-purpose")));
            when(clusterManager.deriveInstanceNodeName(instance, REGION)).thenReturn("node-" + i);
            instances.add(instance);
            if (i < 10) {
                nodes.append(i == 0 ? "" : ",").append("{\"metadata\": {\"name\": \"node-").append(i)
                        .append("\", \"labels\": {}}}");
            }
        }
        Reservation reservation = new Reservation();
        reservation.setInstances(instances);
        when(ec2.describeInstances(eq(REGION), anyList(), any())).thenReturn(List.of(reservation));
        CatalogInstanceType large = new CatalogInstanceType();
        large.instanceType = "c7a.large";
        large.vcpu = 2;
        large.memoryMib = 4096;
        large.supportedArchitectures = List.of("x86_64");
        when(instanceTypes.find("c7a.large")).thenReturn(Optional.of(large));
        lists.put("pods", "{\"items\": []}");
        lists.put("nodes", nodes.append("]}").toString());
        lists.put("nodepools", POOLS.replace("\"spec\": {\"template\"",
                "\"spec\": {\"disruption\": {\"consolidateAfter\": \"0s\", \"budgets\": [{\"nodes\": \"10%\"}]}, "
                        + "\"template\""));
        Cluster cluster = cluster("prod");

        compute.reconcile(cluster, REGION);

        verify(clusterManager, times(1)).removeJoinedNode(eq(cluster), any());
    }

    @Test
    void aPoolThatNeverConsolidatesKeepsItsEmptyNode() {
        joinedNode("i-node", "node-1");
        lists.put("pods", "{\"items\": []}");
        lists.put("nodes", "{\"items\": [{\"metadata\": {\"name\": \"node-1\", \"labels\": {}}}]}");
        lists.put("nodepools", POOLS.replace("\"spec\": {\"template\"",
                "\"spec\": {\"disruption\": {\"consolidateAfter\": \"Never\"}, \"template\""));
        Cluster cluster = cluster("prod");

        compute.reconcile(cluster, REGION);
        clock.advance(Duration.ofHours(1));
        compute.reconcile(cluster, REGION);

        verify(ec2, never()).terminateInstances(anyString(), anyList());
    }

    /** A c7a.large Auto Mode instance on {@code nodeName}, the one instance every describe finds, whatever its state. */
    private Instance joinedNode(String id, String nodeName) {
        Instance node = autoModeInstance(id, nodeName, "c7a.large");
        Reservation reservation = new Reservation();
        reservation.setInstances(List.of(node));
        when(ec2.describeInstances(eq(REGION), anyList(), any())).thenReturn(List.of(reservation));
        return node;
    }

    @Test
    void aDeletedClustersInstancesAreTerminatedAndItsProfilesDeleted() {
        Instance node = new Instance();
        node.setInstanceId("i-node");
        Reservation reservation = new Reservation();
        reservation.setInstances(List.of(node));
        // Running, then still shutting down once after TerminateInstances, then gone.
        when(ec2.describeInstances(eq(REGION), anyList(), any())).thenReturn(List.of(reservation),
                List.of(reservation), List.of());
        InstanceProfile profile = new InstanceProfile("AIPA1", "eks-us-east-1-prod-1", "/eks/us-east-1/prod/",
                "arn:aws:iam::000000000000:instance-profile/eks/us-east-1/prod/eks-us-east-1-prod-1");
        profile.getRoleNames().add("auto-node");
        when(iam.listInstanceProfiles("/eks/us-east-1/prod/")).thenReturn(new ArrayList<>(List.of(profile)));

        compute.clusterDeleted(cluster("prod"), REGION);

        verify(ec2).terminateInstances(REGION, List.of("i-node"));
        verify(iam).removeRoleFromInstanceProfile("eks-us-east-1-prod-1", "auto-node");
        verify(iam).deleteInstanceProfile("eks-us-east-1-prod-1");
    }

    /**
     * A joined node has the room its kubelet says is allocatable, which is less than its instance type when the
     * kubelet reserves some: a pod that fits the type but not what the node offers gets another node.
     */
    @Test
    void aJoinedNodeHasTheRoomItsKubeletSaysIsAllocatable() {
        Instance joined = new Instance();
        joined.setInstanceId("i-joined");
        joined.setInstanceType("c7a.large");
        joined.setLaunchTime(clock.instant());
        joined.setTags(List.of(new Tag(EksAutoModeCompute.POOL_TAG, "general-purpose")));
        Reservation reservation = new Reservation();
        reservation.setInstances(List.of(joined));
        when(ec2.describeInstances(eq(REGION), anyList(), any())).thenReturn(List.of(reservation));
        when(clusterManager.deriveInstanceNodeName(any(), eq(REGION))).thenReturn("node-1");
        CatalogInstanceType large = new CatalogInstanceType();
        large.instanceType = "c7a.large";
        large.vcpu = 2;
        large.memoryMib = 4096;
        large.supportedArchitectures = List.of("x86_64");
        when(instanceTypes.find("c7a.large")).thenReturn(Optional.of(large));
        Cluster cluster = cluster("prod");
        String node = "{\"items\": [{\"metadata\": {\"name\": \"node-1\", \"labels\": {}}, "
                + "\"status\": {\"allocatable\": {\"cpu\": \"%s\", \"memory\": \"3Gi\", \"pods\": \"110\"}}}]}";

        lists.put("nodes", node.formatted("1900m"));
        compute.reconcile(cluster, REGION);
        verifyNoInstanceLaunched();

        lists.put("nodes", node.formatted("50m"));
        compute.reconcile(cluster, REGION);
        verifyInstanceLaunched();
    }

    /**
     * A node that just registered carries {@code node.kubernetes.io/not-ready} until Kubernetes sees it Ready, as
     * Floci's own Ready node does between its creation and its status: while it starts, that doesn't take its room,
     * as Karpenter counts it, so its pending pod waits for it rather than get another node. A node still not ready
     * after the registration wait has no room, so an unhealthy node doesn't hold pods for good.
     */
    @Test
    void aStartingNodesNotReadyTaintDoesntTakeItsRoom() {
        Instance joined = new Instance();
        joined.setInstanceId("i-joined");
        joined.setInstanceType("c7a.large");
        joined.setLaunchTime(clock.instant());
        joined.setTags(List.of(new Tag(EksAutoModeCompute.POOL_TAG, "general-purpose")));
        Reservation reservation = new Reservation();
        reservation.setInstances(List.of(joined));
        when(ec2.describeInstances(eq(REGION), anyList(), any())).thenReturn(List.of(reservation));
        when(clusterManager.deriveInstanceNodeName(any(), eq(REGION))).thenReturn("node-1");
        CatalogInstanceType large = new CatalogInstanceType();
        large.instanceType = "c7a.large";
        large.vcpu = 2;
        large.memoryMib = 4096;
        large.supportedArchitectures = List.of("x86_64");
        when(instanceTypes.find("c7a.large")).thenReturn(Optional.of(large));
        Cluster cluster = cluster("prod");
        String node = "{\"items\": [{\"metadata\": {\"name\": \"node-1\", \"labels\": {}}, "
                + "\"spec\": {\"taints\": [{\"key\": \"%s\", \"effect\": \"NoSchedule\"}]}}]}";

        lists.put("nodes", node.formatted("node.kubernetes.io/not-ready"));
        compute.reconcile(cluster, REGION);
        verifyNoInstanceLaunched();

        // Still not ready once the registration wait is over, it has no room.
        joined.setLaunchTime(clock.instant().minus(EksAutoModeCompute.REGISTRATION_WAIT).minusSeconds(1));
        compute.reconcile(cluster, REGION);
        verifyInstanceLaunched();
    }

    /**
     * Turning compute off deletes each node before its instance is terminated: an instance whose node can't be
     * deleted is kept running, so the next pass, finding it still there, tries again.
     */
    @Test
    void aNodeThatCantBeDeletedKeepsItsInstanceForTheNextPass() {
        Cluster cluster = cluster("prod");
        Instance stuck = new Instance();
        stuck.setInstanceId("i-stuck");
        Instance gone = new Instance();
        gone.setInstanceId("i-gone");
        Reservation reservation = new Reservation();
        reservation.setInstances(List.of(stuck, gone));
        when(ec2.describeInstances(eq(REGION), anyList(), any())).thenReturn(List.of(reservation));
        doThrow(new IllegalStateException("kubectl delete node failed")).doNothing()
                .when(clusterManager).removeJoinedNode(cluster, stuck);

        compute.removeNodes(cluster, REGION);

        verify(ec2).terminateInstances(REGION, List.of("i-gone"));
        verify(ec2, never()).terminateInstances(REGION, List.of("i-stuck", "i-gone"));

        reservation.setInstances(List.of(stuck));
        compute.removeNodes(cluster, REGION);

        verify(ec2).terminateInstances(REGION, List.of("i-stuck"));
    }

    /**
     * An instance shutting down still holds the cluster security group EKS deletes next, so the cleanup waits for it;
     * one that doesn't finish in time fails the delete, which keeps the cluster for a retry.
     */
    @Test
    void aDeletedClustersInstanceThatDoesntFinishTerminatingFailsTheCleanup() {
        Instance node = new Instance();
        node.setInstanceId("i-node");
        Reservation reservation = new Reservation();
        reservation.setInstances(List.of(node));
        when(ec2.describeInstances(eq(REGION), anyList(), any())).thenReturn(List.of(reservation));
        compute.terminationWait(Duration.ofMillis(300));

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> compute.clusterDeleted(cluster("prod"), REGION));

        assertEquals("EKS Auto Mode instances of cluster prod didn't finish terminating within PT0.3S",
                failure.getMessage());
        verify(ec2).terminateInstances(REGION, List.of("i-node"));
    }

    /**
     * A node whose pods have stayed the same for its pool's consolidateAfter goes when they fit on the pool's other
     * node, as AWS removed one of two half-used nodes ("Disrupting Node: Underutilized"); not before.
     */
    @Test
    void anUnderutilizedNodeWhosePodsFitOnAnotherGoesAfterConsolidateAfter() {
        Instance[] nodes = twoNodesEachRunningAPod("\"consolidateAfter\": \"30s\"", "");
        Cluster cluster = cluster("prod");

        compute.reconcile(cluster, REGION);
        clock.advance(Duration.ofSeconds(29));
        compute.reconcile(cluster, REGION);
        verify(ec2, never()).terminateInstances(anyString(), anyList());

        clock.advance(Duration.ofSeconds(2));
        compute.reconcile(cluster, REGION);

        InOrder order = inOrder(clusterManager, ec2);
        order.verify(clusterManager).execInContainerForResult("k3s-1", new String[]{"kubectl", "taint", "node",
                "node-a", "karpenter.sh/disrupted:NoSchedule", "--overwrite"}, 15);
        order.verify(clusterManager).execInContainerForResult("k3s-1", new String[]{"kubectl", "drain", "node-a",
                "--ignore-daemonsets", "--delete-emptydir-data", "--force", "--timeout=10s", "--grace-period=0"}, 15);
        order.verify(clusterManager).removeJoinedNode(cluster, nodes[0]);
        order.verify(ec2).terminateInstances(REGION, List.of("i-a"));
        verify(ec2, never()).terminateInstances(REGION, List.of("i-b"));
    }

    /** A WhenEmpty pool keeps its underutilized nodes, as AWS kept them; only an empty node goes. */
    @Test
    void aWhenEmptyPoolKeepsItsUnderutilizedNodes() {
        twoNodesEachRunningAPod("\"consolidationPolicy\": \"WhenEmpty\", \"consolidateAfter\": \"30s\"", "");

        compute.reconcile(cluster("prod"), REGION);
        clock.advance(Duration.ofSeconds(31));
        compute.reconcile(cluster("prod"), REGION);

        verify(ec2, never()).terminateInstances(anyString(), anyList());
    }

    /** A pod annotated karpenter.sh/do-not-disrupt keeps its node. */
    @Test
    void aDoNotDisruptPodKeepsItsNode() {
        twoNodesEachRunningAPod("\"consolidateAfter\": \"30s\"",
                "\"annotations\": {\"karpenter.sh/do-not-disrupt\": \"true\"}, ");

        compute.reconcile(cluster("prod"), REGION);
        clock.advance(Duration.ofSeconds(31));
        compute.reconcile(cluster("prod"), REGION);

        verify(ec2, never()).terminateInstances(anyString(), anyList());
    }

    /**
     * A pod a PodDisruptionBudget allows no disruption of keeps its node, as AWS kept both ("Pdb prevents pod
     * evictions").
     */
    @Test
    void aPodTheDisruptionBudgetAllowsNoDisruptionOfKeepsItsNode() {
        twoNodesEachRunningAPod("\"consolidateAfter\": \"30s\"", "");
        lists.put("pdb", "{\"items\": [{\"metadata\": {\"name\": \"web\", \"namespace\": \"default\"}, "
                + "\"spec\": {\"minAvailable\": 2, \"selector\": {\"matchLabels\": {\"app\": \"web\"}}}, "
                + "\"status\": {\"disruptionsAllowed\": 0}}]}");

        compute.reconcile(cluster("prod"), REGION);
        clock.advance(Duration.ofSeconds(31));
        compute.reconcile(cluster("prod"), REGION);

        verify(ec2, never()).terminateInstances(anyString(), anyList());
    }

    /**
     * A budget of no nodes for the Underutilized reason keeps the underutilized nodes, while an empty node, which it
     * doesn't cover, still goes, as AWS removed an empty node of such a pool.
     */
    @Test
    void anUnderutilizedBudgetOfNoNodesKeepsThemWhileAnEmptyNodeGoes() {
        Instance[] nodes = twoNodesEachRunningAPod("\"consolidateAfter\": \"30s\", \"budgets\": [{\"nodes\": \"0\", "
                + "\"reasons\": [\"Underutilized\"]}, {\"nodes\": \"100%\"}]", "");
        Instance empty = autoModeInstance("i-c", "node-c", "c7a.large");
        instancesByState(List.of(nodes[0], nodes[1], empty), List.of(), List.of());
        lists.put("nodes", lists.get("nodes").replace("]}", ", " + readyNode("node-c") + "]}"));

        compute.reconcile(cluster("prod"), REGION);
        clock.advance(Duration.ofSeconds(31));
        compute.reconcile(cluster("prod"), REGION);

        verify(ec2).terminateInstances(REGION, List.of("i-c"));
        verify(ec2, never()).terminateInstances(REGION, List.of("i-a"));
        verify(ec2, never()).terminateInstances(REGION, List.of("i-b"));
    }

    /**
     * A node whose pods a smaller type holds is replaced, as AWS replaced a 4-vCPU node whose pod shrank with a
     * 2-vCPU one: the replacement is launched first, and the old node goes only once the new one is joined and Ready.
     * The replacement, empty meanwhile, isn't removed as an empty node.
     */
    @Test
    void anOversizedNodeIsReplacedByASmallerOneThatIsReadyFirst() {
        Instance big = autoModeInstance("i-big", "node-big", "c7a.xlarge");
        instancesByState(List.of(big), List.of(), List.of());
        lists.put("nodepools", POOLS.replace("\"spec\": {\"template\"",
                "\"spec\": {\"disruption\": {\"consolidateAfter\": \"30s\"}, \"template\""));
        lists.put("nodes", "{\"items\": [" + readyNode("node-big") + "]}");
        lists.put("pods", "{\"items\": [" + runningPod("web-1", "node-big", "300m", "") + "]}");
        Cluster cluster = cluster("prod");

        compute.reconcile(cluster, REGION);
        clock.advance(Duration.ofSeconds(31));
        compute.reconcile(cluster, REGION);

        // Tainted first, as Karpenter does, so no new pod lands on it while the replacement joins.
        InOrder order = inOrder(clusterManager, ec2);
        order.verify(clusterManager).execInContainerForResult("k3s-1", new String[]{"kubectl", "taint", "node",
                "node-big", "karpenter.sh/disrupted:NoSchedule", "--overwrite"}, 15);
        order.verify(ec2).runInstances(eq(REGION), anyString(), eq("c7a.large"), eq(1), eq(1), any(), anyList(),
                anyString(), anyString(), anyList(), anyString(), anyString(), any(), any(), anyInt(), any(), any(),
                any(), anyString(), anyBoolean(), any(), any(), any(), anyBoolean(), any(), any());
        verify(ec2, never()).terminateInstances(anyString(), anyList());
        lists.put("nodes", "{\"items\": [" + disruptedNode("node-big") + "]}");

        // The replacement has launched but not joined: the old node stays, and no second replacement is launched.
        Instance replacement = autoModeInstance("i-1", "node-new", "c7a.large");
        instancesByState(List.of(big, replacement), List.of(), List.of());
        clock.advance(Duration.ofSeconds(31));
        compute.reconcile(cluster, REGION);
        verify(ec2, never()).terminateInstances(anyString(), anyList());
        verify(ec2, times(1)).runInstances(anyString(), anyString(), anyString(), anyInt(), anyInt(), any(),
                anyList(), anyString(), anyString(), anyList(), anyString(), anyString(), any(), any(), anyInt(),
                any(), any(), any(), anyString(), anyBoolean(), any(), any(), any(), anyBoolean(), any(), any());

        // Joined and Ready: the old node goes, the replacement stays.
        lists.put("nodes", "{\"items\": [" + disruptedNode("node-big") + ", " + readyNode("node-new") + "]}");
        clock.advance(Duration.ofSeconds(31));
        compute.reconcile(cluster, REGION);
        verify(clusterManager).execInContainerForResult("k3s-1", new String[]{"kubectl", "drain", "node-big",
                "--ignore-daemonsets", "--delete-emptydir-data", "--force", "--timeout=10s", "--grace-period=0"}, 15);
        verify(ec2).terminateInstances(REGION, List.of("i-big"));
        verify(ec2, never()).terminateInstances(REGION, List.of("i-1"));
    }

    /**
     * A node an empty node's removal took earlier in the pass has no room for another's pods: of a Ready node running
     * a pod and an empty one, the empty one goes and the other stays, with nowhere else for its pod.
     */
    @Test
    void aNodeRemovedEarlierInThePassHasNoRoomForAnUnderutilizedNodesPods() {
        Instance busy = autoModeInstance("i-a", "node-a", "c7a.large");
        Instance empty = autoModeInstance("i-c", "node-c", "c7a.large");
        instancesByState(List.of(busy, empty), List.of(), List.of());
        lists.put("nodepools", POOLS.replace("\"spec\": {\"template\"",
                "\"spec\": {\"disruption\": {\"consolidateAfter\": \"30s\", \"budgets\": [{\"nodes\": \"100%\"}]}, "
                        + "\"template\""));
        lists.put("nodes", "{\"items\": [" + readyNode("node-a") + ", " + readyNode("node-c") + "]}");
        lists.put("pods", "{\"items\": [" + runningPod("web-1", "node-a", "300m", "") + "]}");

        compute.reconcile(cluster("prod"), REGION);
        clock.advance(Duration.ofSeconds(31));
        compute.reconcile(cluster("prod"), REGION);

        verify(ec2).terminateInstances(REGION, List.of("i-c"));
        verify(ec2, never()).terminateInstances(REGION, List.of("i-a"));
    }

    /**
     * A node is replaced only by a type with room for every one of its pods: a 4-vCPU node running a 1000m pod and
     * a 900m pod that selects the 4-vCPU type stays, though a 2-vCPU node would hold the first pod.
     */
    @Test
    void aNodeIsntReplacedByATypeOneOfItsPodsCantRunOn() {
        Instance big = autoModeInstance("i-big", "node-big", "c7a.xlarge");
        instancesByState(List.of(big), List.of(), List.of());
        lists.put("nodepools", POOLS.replace("\"spec\": {\"template\"",
                "\"spec\": {\"disruption\": {\"consolidateAfter\": \"30s\"}, \"template\""));
        lists.put("nodes", "{\"items\": [" + readyNode("node-big") + "]}");
        lists.put("pods", "{\"items\": [" + runningPod("web-1", "node-big", "1000m", "") + ", "
                + runningPod("web-2", "node-big", "900m", "").replace("\"spec\": {",
                        "\"spec\": {\"nodeSelector\": {\"node.kubernetes.io/instance-type\": \"c7a.xlarge\"}, ")
                + "]}");

        compute.reconcile(cluster("prod"), REGION);
        clock.advance(Duration.ofSeconds(31));
        compute.reconcile(cluster("prod"), REGION);

        verifyNoInstanceLaunched();
        verify(ec2, never()).terminateInstances(anyString(), anyList());
    }

    /**
     * A pod that can't be evicted holds the old node once its replacement is Ready, as it holds a node's termination
     * on Karpenter, rather than calling the replacement off: a pod annotated {@code karpenter.sh/do-not-disrupt}
     * since the replacement launched keeps the old node, still tainted, until the annotation is gone.
     */
    @Test
    void aPodThatCantBeEvictedHoldsTheOldNodeUntilALaterPass() {
        Instance big = startReplacingAnOversizedNode();
        lists.put("pods", "{\"items\": [" + runningPod("web-1", "node-big", "300m",
                "\"annotations\": {\"karpenter.sh/do-not-disrupt\": \"true\"}, ") + "]}");
        lists.put("nodes", "{\"items\": [" + disruptedNode("node-big") + ", " + readyNode("node-new") + "]}");
        Instance replacement = autoModeInstance("i-1", "node-new", "c7a.large");
        instancesByState(List.of(big, replacement), List.of(), List.of());
        String[] drain = {"kubectl", "drain", "node-big", "--ignore-daemonsets", "--delete-emptydir-data", "--force",
                "--timeout=10s", "--grace-period=0"};

        clock.advance(Duration.ofSeconds(31));
        compute.reconcile(cluster("prod"), REGION);
        verify(ec2, never()).terminateInstances(REGION, List.of("i-big"));
        verify(clusterManager, never()).execInContainerForResult("k3s-1", drain, 15);
        verify(clusterManager, never()).execInContainerForResult("k3s-1", new String[]{"kubectl", "taint", "node",
                "node-big", "karpenter.sh/disrupted:NoSchedule-"}, 15);

        lists.put("pods", "{\"items\": [" + runningPod("web-1", "node-big", "300m", "") + "]}");
        clock.advance(Duration.ofSeconds(10));
        compute.reconcile(cluster("prod"), REGION);
        verify(clusterManager).execInContainerForResult("k3s-1", drain, 15);
        verify(ec2).terminateInstances(REGION, List.of("i-big"));
    }

    /**
     * A replacement that ends counts as its pool's one consolidation of the pass: another of the pool's nodes, due
     * and whose pods fit elsewhere, waits for the next pass.
     */
    @Test
    void aFinishedReplacementIsThePoolsOneConsolidationOfThePass() {
        Instance big = startReplacingAnOversizedNode();
        Instance a = autoModeInstance("i-a", "node-a", "c7a.large");
        Instance b = autoModeInstance("i-b", "node-b", "c7a.large");
        Instance replacement = autoModeInstance("i-1", "node-new", "c7a.large");
        instancesByState(List.of(big, replacement, a, b), List.of(), List.of());
        lists.put("nodes", "{\"items\": [" + disruptedNode("node-big") + ", " + readyNode("node-a") + ", "
                + readyNode("node-b") + "]}");
        lists.put("pods", "{\"items\": [" + runningPod("web-1", "node-big", "300m", "") + ", "
                + runningPod("web-2", "node-a", "800m", "") + ", " + runningPod("web-3", "node-b", "800m", "") + "]}");
        // While the replacement joins, node-a's and node-b's pods stay the same for consolidateAfter.
        compute.reconcile(cluster("prod"), REGION);
        clock.advance(Duration.ofSeconds(31));
        lists.put("nodes", lists.get("nodes").replace("]}", ", " + readyNode("node-new") + "]}"));

        compute.reconcile(cluster("prod"), REGION);

        verify(ec2).terminateInstances(REGION, List.of("i-big"));
        verify(ec2, never()).terminateInstances(REGION, List.of("i-a"));
        verify(ec2, never()).terminateInstances(REGION, List.of("i-b"));
    }

    /**
     * Turning compute off forgets how long each node's pods have stayed the same: turned on again, a node waits its
     * pool's consolidateAfter from the start.
     */
    @Test
    void turningComputeOffForgetsTheUnderutilizedNodesWaits() {
        twoNodesEachRunningAPod("\"consolidateAfter\": \"30s\"", "");
        Cluster cluster = cluster("prod");
        compute.reconcile(cluster, REGION);
        clock.advance(Duration.ofSeconds(20));

        compute.removeNodes(cluster, REGION);
        compute.reconcile(cluster, REGION);
        clock.advance(Duration.ofSeconds(11));
        compute.reconcile(cluster, REGION);

        verify(ec2, never()).terminateInstances(REGION, List.of("i-a"));
    }

    /** A replacement that's gone, as one that never registered, is called off: the old node's taint is lifted. */
    @Test
    void aReplacementThatsGoneLiftsTheOldNodesTaint() {
        Instance big = startReplacingAnOversizedNode();
        lists.put("nodes", "{\"items\": [" + disruptedNode("node-big") + "]}");
        instancesByState(List.of(big), List.of(), List.of());

        clock.advance(Duration.ofSeconds(10));
        compute.reconcile(cluster("prod"), REGION);

        verify(clusterManager).execInContainerForResult("k3s-1", new String[]{"kubectl", "taint", "node",
                "node-big", "karpenter.sh/disrupted:NoSchedule-"}, 15);
        verify(ec2, never()).terminateInstances(anyString(), anyList());
    }

    /**
     * A replacement registered but not Ready within the replacement wait is called off, so the old node isn't kept
     * tainted for good: not before 10 minutes, then its taint is lifted.
     */
    @Test
    void aReplacementNeverReadyIsCalledOffAfterTheReplacementWait() {
        Instance big = startReplacingAnOversizedNode();
        Instance replacement = autoModeInstance("i-1", "node-new", "c7a.large");
        instancesByState(List.of(big, replacement), List.of(), List.of());
        lists.put("nodes", "{\"items\": [" + disruptedNode("node-big") + ", " + readyNode("node-new")
                .replace("\"status\": \"True\"", "\"status\": \"False\"") + "]}");
        String[] untaint = {"kubectl", "taint", "node", "node-big", "karpenter.sh/disrupted:NoSchedule-"};

        clock.advance(EksAutoModeCompute.REPLACEMENT_WAIT.minusSeconds(1));
        compute.reconcile(cluster("prod"), REGION);
        verify(clusterManager, never()).execInContainerForResult("k3s-1", untaint, 15);

        clock.advance(Duration.ofSeconds(2));
        compute.reconcile(cluster("prod"), REGION);
        verify(clusterManager).execInContainerForResult("k3s-1", untaint, 15);
        verify(ec2, never()).terminateInstances(REGION, List.of("i-big"));
    }

    /** A replacement called off uncordons the old node a drain that failed left cordoned, before lifting its taint. */
    @Test
    void aReplacementCalledOffUncordonsTheOldNodeFirst() {
        Instance big = startReplacingAnOversizedNode();
        lists.put("nodes", "{\"items\": [" + disruptedNode("node-big").replace("\"spec\": {",
                "\"spec\": {\"unschedulable\": true, ") + "]}");
        instancesByState(List.of(big), List.of(), List.of());

        clock.advance(Duration.ofSeconds(10));
        compute.reconcile(cluster("prod"), REGION);

        InOrder order = inOrder(clusterManager);
        order.verify(clusterManager).execInContainerForResult("k3s-1", new String[]{"kubectl", "uncordon",
                "node-big"}, 15);
        order.verify(clusterManager).execInContainerForResult("k3s-1", new String[]{"kubectl", "taint", "node",
                "node-big", "karpenter.sh/disrupted:NoSchedule-"}, 15);
    }

    /**
     * A pool replaces one node at a time: while a replacement joins, another oversized node of the pool, due as well,
     * gets none, though the node being replaced, tainted, is no candidate any more.
     */
    @Test
    void aPoolLaunchesNoSecondReplacementWhileOneJoins() {
        Instance big = autoModeInstance("i-big", "node-big", "c7a.xlarge");
        Instance big2 = autoModeInstance("i-big2", "node-big2", "c7a.xlarge");
        instancesByState(List.of(big, big2), List.of(), List.of());
        lists.put("nodepools", POOLS.replace("\"spec\": {\"template\"",
                "\"spec\": {\"disruption\": {\"consolidateAfter\": \"30s\", \"budgets\": [{\"nodes\": \"100%\"}]}, "
                        + "\"template\""));
        lists.put("nodes", "{\"items\": [" + readyNode("node-big") + ", " + readyNode("node-big2") + "]}");
        lists.put("pods", "{\"items\": [" + runningPod("web-1", "node-big", "1500m", "") + ", "
                + runningPod("web-2", "node-big2", "1600m", "") + "]}");
        compute.reconcile(cluster("prod"), REGION);
        clock.advance(Duration.ofSeconds(31));
        compute.reconcile(cluster("prod"), REGION);
        verifyInstanceLaunched();

        Instance replacement = autoModeInstance("i-1", "node-new", "c7a.large");
        instancesByState(List.of(big, big2, replacement), List.of(), List.of());
        lists.put("nodes", "{\"items\": [" + disruptedNode("node-big") + ", " + readyNode("node-big2") + "]}");
        clock.advance(Duration.ofSeconds(10));
        compute.reconcile(cluster("prod"), REGION);

        verify(ec2, times(1)).runInstances(anyString(), anyString(), anyString(), anyInt(), anyInt(), any(),
                anyList(), anyString(), anyString(), anyList(), anyString(), anyString(), any(), any(), anyInt(),
                any(), any(), any(), anyString(), anyBoolean(), any(), any(), any(), anyBoolean(), any(), any());
    }

    /**
     * A 4-vCPU node running a 300m pod whose replacement, a 2-vCPU node, has launched (as i-1, on node-new) and not
     * joined yet; the instance replaced, i-big on node-big.
     */
    private Instance startReplacingAnOversizedNode() {
        Instance big = autoModeInstance("i-big", "node-big", "c7a.xlarge");
        instancesByState(List.of(big), List.of(), List.of());
        lists.put("nodepools", POOLS.replace("\"spec\": {\"template\"",
                "\"spec\": {\"disruption\": {\"consolidateAfter\": \"30s\"}, \"template\""));
        lists.put("nodes", "{\"items\": [" + readyNode("node-big") + "]}");
        lists.put("pods", "{\"items\": [" + runningPod("web-1", "node-big", "300m", "") + "]}");
        compute.reconcile(cluster("prod"), REGION);
        clock.advance(Duration.ofSeconds(31));
        compute.reconcile(cluster("prod"), REGION);
        verifyInstanceLaunched();
        return big;
    }

    /**
     * Two Ready nodes of the general-purpose pool, {@code disruption} its disruption settings, each running a pod of
     * 800m labelled {@code app: web} with {@code metadata} (more of the pods' metadata, ending in a comma, or empty);
     * the instances, i-a on node-a and i-b on node-b.
     */
    private Instance[] twoNodesEachRunningAPod(String disruption, String metadata) {
        Instance a = autoModeInstance("i-a", "node-a", "c7a.large");
        Instance b = autoModeInstance("i-b", "node-b", "c7a.large");
        instancesByState(List.of(a, b), List.of(), List.of());
        lists.put("nodepools", POOLS.replace("\"spec\": {\"template\"",
                "\"spec\": {\"disruption\": {" + disruption + "}, \"template\""));
        lists.put("nodes", "{\"items\": [" + readyNode("node-a") + ", " + readyNode("node-b") + "]}");
        lists.put("pods", "{\"items\": [" + runningPod("web-1", "node-a", "800m", metadata) + ", "
                + runningPod("web-2", "node-b", "800m", metadata) + "]}");
        return new Instance[]{a, b};
    }

    /** An Auto Mode instance of the general-purpose pool, of {@code type} (2 vCPUs, or 4 for an xlarge). */
    private Instance autoModeInstance(String id, String nodeName, String type) {
        Instance instance = new Instance();
        instance.setInstanceId(id);
        instance.setInstanceType(type);
        instance.setLaunchTime(clock.instant());
        instance.setTags(List.of(new Tag(EksAutoModeCompute.POOL_TAG, "general-purpose")));
        when(clusterManager.deriveInstanceNodeName(instance, REGION)).thenReturn(nodeName);
        CatalogInstanceType large = catalogType("c7a.large", 2, 4096);
        CatalogInstanceType xlarge = catalogType("c7a.xlarge", 4, 8192);
        when(instanceTypes.find("c7a.large")).thenReturn(Optional.of(large));
        when(instanceTypes.find("c7a.xlarge")).thenReturn(Optional.of(xlarge));
        when(instanceTypes.instanceTypes()).thenReturn(List.of(large, xlarge));
        return instance;
    }

    private static CatalogInstanceType catalogType(String name, int vcpu, int memoryMib) {
        CatalogInstanceType type = new CatalogInstanceType();
        type.instanceType = name;
        type.vcpu = vcpu;
        type.memoryMib = memoryMib;
        type.supportedArchitectures = List.of("x86_64");
        return type;
    }

    /** A Ready node, {@code name}, with the room a 2-vCPU node's kubelet gives. */
    private static String readyNode(String name) {
        return "{\"metadata\": {\"name\": \"" + name + "\", \"labels\": {}}, \"status\": {\"allocatable\": "
                + "{\"cpu\": \"1930m\", \"memory\": \"3500Mi\", \"pods\": \"110\"}, "
                + "\"conditions\": [{\"type\": \"Ready\", \"status\": \"True\"}]}}";
    }

    /** {@link #readyNode}, tainted {@code karpenter.sh/disrupted:NoSchedule} as a node being removed or replaced is. */
    private static String disruptedNode(String name) {
        return readyNode(name).replace("\"labels\": {}}, ", "\"labels\": {}}, \"spec\": {\"taints\": [{\"key\": "
                + "\"karpenter.sh/disrupted\", \"effect\": \"NoSchedule\"}]}, ");
    }

    /** A running pod labelled {@code app: web} on {@code node}, requesting {@code cpu}, with more {@code metadata}. */
    private static String runningPod(String name, String node, String cpu, String metadata) {
        return "{\"metadata\": {" + metadata + "\"name\": \"" + name + "\", \"namespace\": \"default\", "
                + "\"labels\": {\"app\": \"web\"}}, \"spec\": {\"nodeName\": \"" + node + "\", \"containers\": "
                + "[{\"resources\": {\"requests\": {\"cpu\": \"" + cpu + "\", \"memory\": \"64Mi\"}}}]}, "
                + "\"status\": {\"phase\": \"Running\"}}";
    }

    private static Subnet subnet(String id, String zone) {
        Subnet subnet = new Subnet();
        subnet.setSubnetId(id);
        subnet.setAvailabilityZone(zone);
        return subnet;
    }

    /**
     * A pod whose claim is bound to a volume in us-east-1b gets its node in that zone's subnet, where the volume can
     * be attached, though the NodeClass lists us-east-1a's subnet first, as Karpenter places a node by the pod's
     * bound volumes.
     */
    @Test
    void aPodsNodeGoesToItsBoundVolumesZone() {
        lists.put("pods", """
                {"items": [{"metadata": {"namespace": "default", "name": "db"},
                  "spec": {"nodeSelector": {"karpenter.sh/nodepool": "general-purpose"},
                           "volumes": [{"name": "data", "persistentVolumeClaim": {"claimName": "data"}}],
                           "containers": [{"resources": {"requests": {"cpu": "100m", "memory": "64Mi"}}}]},
                  "status": {"phase": "Pending", "conditions": [{"type": "PodScheduled", "status": "False",
                             "reason": "Unschedulable"}]}}]}""");
        lists.put("pvc", """
                {"items": [{"metadata": {"namespace": "default", "name": "data"}, "spec": {"volumeName": "pv-1"}}]}""");
        lists.put("pv", """
                {"items": [{"metadata": {"name": "pv-1"}, "spec": {"nodeAffinity": {"required": {"nodeSelectorTerms": [
                  {"matchExpressions": [
                    {"key": "eks.amazonaws.com/compute-type", "operator": "In", "values": ["auto"]},
                    {"key": "topology.ebs.csi.eks.amazonaws.com/zone", "operator": "In", "values": ["us-east-1b"]}]}]}}}}]}""");

        compute.reconcile(cluster("prod"), REGION);

        verify(ec2).runInstances(eq(REGION), anyString(), eq("c7a.large"), eq(1), eq(1), isNull(), anyList(),
                eq("subnet-b"), anyString(), anyList(), anyString(), anyString(), isNull(), isNull(), eq(0), isNull(),
                isNull(), isNull(), anyString(), eq(false), isNull(), isNull(), anyList(), eq(false), isNull(), isNull());
    }

    /**
     * The 26-argument {@code runInstances} overload Auto Mode launches with, every argument matched as any; the user
     * data captured into {@code userData} when one is given.
     */
    private static Reservation runInstancesWithAnyArguments(Ec2Service target, ArgumentCaptor<String> userData) {
        return target.runInstances(anyString(), anyString(), anyString(), anyInt(), anyInt(), any(), anyList(),
                anyString(), anyString(), anyList(), userData != null ? userData.capture() : anyString(), anyString(),
                any(), any(), anyInt(), any(), any(), any(), anyString(), anyBoolean(), any(), any(), any(),
                anyBoolean(), any(), any());
    }

    /** Verifies that one instance was launched, and returns its user data. */
    private String verifyInstanceLaunched() {
        ArgumentCaptor<String> userData = ArgumentCaptor.forClass(String.class);
        runInstancesWithAnyArguments(verify(ec2), userData);
        return userData.getValue();
    }

    /** Verifies that no instance was launched. */
    private void verifyNoInstanceLaunched() {
        runInstancesWithAnyArguments(verify(ec2, never()), null);
    }

    private static String described(LaunchTemplateData.BlockDeviceMapping mapping) {
        LaunchTemplateData.Ebs ebs = mapping.getEbs();
        return mapping.getDeviceName() + " " + ebs.getVolumeType() + " " + ebs.getVolumeSize() + "GiB " + ebs.getIops()
                + "/" + ebs.getThroughput() + (Boolean.TRUE.equals(ebs.getEncrypted()) ? " encrypted" : "")
                + " kms=" + ebs.getKmsKeyId() + " deleteOnTermination=" + ebs.getDeleteOnTermination();
    }

    private static Cluster cluster(String name) {
        Cluster cluster = new Cluster();
        cluster.setName(name);
        cluster.setArn("arn:aws:eks:us-east-1:000000000000:cluster/" + name);
        cluster.setVersion(EksService.DEFAULT_K8S_VERSION);
        cluster.setContainerId("k3s-1");
        cluster.setEndpoint("https://" + name + ".example");
        cluster.setCertificateAuthority(new CertificateAuthority("Q0E="));
        cluster.setComputeConfig(new ComputeConfig(true, List.of("general-purpose"), "arn:aws:iam::000000000000:role/auto-node"));
        return cluster;
    }
}
