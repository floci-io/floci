package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.eks.EksService;
import io.floci.aws.services.eks.model.BlockStorage;
import io.floci.aws.services.eks.model.CertificateAuthority;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.ClusterIdentity;
import io.floci.aws.services.eks.model.ComputeConfig;
import io.floci.aws.services.eks.model.CreateClusterRequest;
import io.floci.aws.services.eks.model.ElasticLoadBalancing;
import io.floci.aws.services.eks.model.KubernetesNetworkConfig;
import io.floci.aws.services.eks.model.Logging;
import io.floci.aws.services.eks.model.Nodegroup;
import io.floci.aws.services.eks.model.OidcIdentity;
import io.floci.aws.services.eks.model.ResourcesVpcConfig;
import io.floci.aws.services.eks.model.StorageConfig;
import io.floci.aws.services.eks.model.UpdateClusterConfigRequest;
import io.floci.aws.services.eks.model.UpgradePolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The EKS control-plane types in isolation: the physical id (Ref) and Fn::GetAtt keys each
 * publishes, the cluster name flowing into a nodegroup delete, and the already-gone tolerance.
 */
class EksCfnProvisionerTest {

    private final EksService eks = mock(EksService.class);
    private final EksCfnProvisioner provisioner = new EksCfnProvisioner(eks);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    private static final String PROD_ROLE = "{\"Name\": \"prod\", \"RoleArn\": \"arn:aws:iam::000000000000:role/eks\", ";
    private static final String NODE_ROLE = "arn:aws:iam::000000000000:role/eks-auto-node";
    /** EKS Auto Mode on: both built-in pools with their node role, block storage and load balancing. */
    private static final String AUTO_MODE = "\"ComputeConfig\": {\"Enabled\": true, "
            + "\"NodePools\": [\"general-purpose\", \"system\"], \"NodeRoleArn\": \"" + NODE_ROLE + "\"}, "
            + "\"StorageConfig\": {\"BlockStorage\": {\"Enabled\": true}}, "
            + "\"KubernetesNetworkConfig\": {\"ElasticLoadBalancing\": {\"Enabled\": true}}";

    @Test
    void clusterRefIsItsNameAndItPublishesTheResolvableReadOnlyAttributes() throws Exception {
        Cluster created = new Cluster();
        created.setName("prod");
        created.setArn("arn:aws:eks:us-east-1:000000000000:cluster/prod");
        created.setEndpoint("https://prod.eks.amazonaws.com");
        created.setCertificateAuthority(new CertificateAuthority("LS0tLS1CRUdJTg=="));
        ClusterIdentity identity = new ClusterIdentity();
        identity.setOidc(new OidcIdentity("https://oidc.eks.us-east-1.amazonaws.com/id/ABC"));
        created.setIdentity(identity);
        when(eks.createClusterFor(any(CreateClusterRequest.class), any())).thenReturn(created);
        when(eks.stackEndpoint(created)).thenReturn("https://ABC.gr7.us-east-1.eks.amazonaws.com");

        StackResource r = resource("AWS::EKS::Cluster", "Control");
        provisioner.provision(r, props("""
                {"Name": "prod", "RoleArn": "arn:aws:iam::000000000000:role/eks", "Version": "1.31"}
                """), ctx());

        assertEquals("prod", r.getPhysicalId());
        assertEquals(Set.of("Arn", "Endpoint", "CertificateAuthorityData", "OpenIdConnectIssuerUrl",
                        "__FlociEksClusterTagKeys"),
                r.getAttributes().keySet());
        assertEquals("arn:aws:eks:us-east-1:000000000000:cluster/prod", r.getAttributes().get("Arn"));
        // The endpoint the service gives a stack: the endpoint name while every caller is given it.
        assertEquals("https://ABC.gr7.us-east-1.eks.amazonaws.com", r.getAttributes().get("Endpoint"));
        assertEquals("LS0tLS1CRUdJTg==", r.getAttributes().get("CertificateAuthorityData"));
        assertEquals("https://oidc.eks.us-east-1.amazonaws.com/id/ABC",
                r.getAttributes().get("OpenIdConnectIssuerUrl"));
    }

    @Test
    void aTagsOnlyUpdateRollsBackNoClusterConfig() throws Exception {
        // A tags-only update saves no cluster config, so its rollback writes none back over another caller's.
        Cluster created = new Cluster();
        created.setName("prod");
        created.setArn("arn:aws:eks:us-east-1:000000000000:cluster/prod");
        when(eks.createClusterFor(any(CreateClusterRequest.class), any())).thenReturn(created);
        StackResource r = resource("AWS::EKS::Cluster", "Control");
        provisioner.provision(r, props("{\"Name\": \"prod\", \"RoleArn\": \"arn:aws:iam::000000000000:role/eks\"}"),
                ctx());
        created.setTags(new HashMap<>(Map.of("team", "a")));
        created.setLogging(new Logging());
        when(eks.describeCluster("prod")).thenReturn(created);
        JsonNode before = props("{\"Name\": \"prod\", \"RoleArn\": \"arn:aws:iam::000000000000:role/eks\", "
                + "\"Tags\": [{\"Key\": \"team\", \"Value\": \"a\"}]}");
        JsonNode after = props("{\"Name\": \"prod\", \"RoleArn\": \"arn:aws:iam::000000000000:role/eks\", "
                + "\"Tags\": [{\"Key\": \"team\", \"Value\": \"b\"}]}");
        ProvisionContext update = new ProvisionContext(ctx().engine(), "us-east-1", "000000000000", "my-stack",
                "prod", event -> { }, before, PropertyChanges.between("AWS::EKS::Cluster", true, before, after));
        provisioner.provision(r, after, update);
        assertTrue(provisioner.rollbackUpdate(r));
        verify(eks, never()).restoreClusterConfig(any(), any(), any(), any(), any());
    }

    // Catches: a cluster a stack creates recorded with no creator, as the stack's work runs after its request, so its
    // creator gets no access entry; CloudFormation acts for the caller of the stack operation.
    @Test
    void aClusterIsCreatedForTheCallerTheStackOperationActsFor() throws Exception {
        Cluster created = new Cluster();
        created.setName("prod");
        created.setArn("arn:aws:eks:us-east-1:000000000000:cluster/prod");
        when(eks.createClusterFor(any(CreateClusterRequest.class), any())).thenReturn(created);
        ProvisionContext forCaller = new ProvisionContext(ctx().engine(), "us-east-1", "000000000000", "my-stack",
                null, event -> { }, null, null, null, null, "arn:aws:iam::000000000000:role/deployer");

        provisioner.provision(resource("AWS::EKS::Cluster", "Control"),
                props("{\"Name\": \"prod\", \"RoleArn\": \"arn:aws:iam::000000000000:role/eks\"}"), forCaller);

        verify(eks).createClusterFor(any(CreateClusterRequest.class), eq("arn:aws:iam::000000000000:role/deployer"));
    }

    @Test
    void aDroppedUpgradePolicyReturnsTheClusterToExtendedSupportAndARollbackRestoresIt() throws Exception {
        Cluster created = new Cluster();
        created.setName("prod");
        created.setArn("arn:aws:eks:us-east-1:000000000000:cluster/prod");
        when(eks.createClusterFor(any(CreateClusterRequest.class), any())).thenReturn(created);
        StackResource r = resource("AWS::EKS::Cluster", "Control");
        JsonNode before = props("{\"Name\": \"prod\", \"RoleArn\": \"arn:aws:iam::000000000000:role/eks\", "
                + "\"UpgradePolicy\": {\"SupportType\": \"STANDARD\"}}");
        provisioner.provision(r, before, ctx());
        ArgumentCaptor<CreateClusterRequest> create = ArgumentCaptor.forClass(CreateClusterRequest.class);
        verify(eks).createClusterFor(create.capture(), any());
        assertEquals(new UpgradePolicy("STANDARD"), create.getValue().getUpgradePolicy());

        created.setUpgradePolicy(new UpgradePolicy("STANDARD"));
        when(eks.describeCluster("prod")).thenReturn(created);
        JsonNode after = props("{\"Name\": \"prod\", \"RoleArn\": \"arn:aws:iam::000000000000:role/eks\"}");
        ProvisionContext update = new ProvisionContext(ctx().engine(), "us-east-1", "000000000000", "my-stack",
                "prod", event -> { }, before, PropertyChanges.between("AWS::EKS::Cluster", true, before, after));
        provisioner.provision(r, after, update);

        verify(eks).updateClusterConfig("prod",
                new UpdateClusterConfigRequest(null, null, null, new UpgradePolicy("EXTENDED"), null));
        assertTrue(provisioner.rollbackUpdate(r));
        verify(eks).restoreClusterConfig("prod", null, null, null, new UpgradePolicy("STANDARD"));
    }

    @Test
    void aRollbackRestoresTheSubnetsAndSecurityGroupsTheUpdateChanged() throws Exception {
        Cluster created = new Cluster();
        created.setName("prod");
        created.setArn("arn:aws:eks:us-east-1:000000000000:cluster/prod");
        ResourcesVpcConfig vpc = new ResourcesVpcConfig();
        vpc.setSubnetIds(List.of("subnet-a", "subnet-b"));
        vpc.setSecurityGroupIds(List.of("sg-1"));
        vpc.setEndpointPublicAccess(true);
        vpc.setEndpointPrivateAccess(false);
        vpc.setPublicAccessCidrs(List.of("0.0.0.0/0"));
        created.setResourcesVpcConfig(vpc);
        created.setLogging(new Logging());
        when(eks.createClusterFor(any(CreateClusterRequest.class), any())).thenReturn(created);
        StackResource r = resource("AWS::EKS::Cluster", "Control");
        JsonNode before = props("{\"Name\": \"prod\", \"RoleArn\": \"arn:aws:iam::000000000000:role/eks\", "
                + "\"ResourcesVpcConfig\": {\"SubnetIds\": [\"subnet-a\", \"subnet-b\"], "
                + "\"SecurityGroupIds\": [\"sg-1\"]}}");
        provisioner.provision(r, before, ctx());
        when(eks.describeCluster("prod")).thenReturn(created);
        JsonNode after = props("{\"Name\": \"prod\", \"RoleArn\": \"arn:aws:iam::000000000000:role/eks\", "
                + "\"ResourcesVpcConfig\": {\"SubnetIds\": [\"subnet-b\", \"subnet-c\"], "
                + "\"SecurityGroupIds\": [\"sg-2\"]}}");
        ProvisionContext update = new ProvisionContext(ctx().engine(), "us-east-1", "000000000000", "my-stack",
                "prod", event -> { }, before, PropertyChanges.between("AWS::EKS::Cluster", true, before, after));
        provisioner.provision(r, after, update);

        assertTrue(provisioner.rollbackUpdate(r));
        ArgumentCaptor<ResourcesVpcConfig> restored = ArgumentCaptor.forClass(ResourcesVpcConfig.class);
        verify(eks).restoreClusterConfig(eq("prod"), restored.capture(), any(), any(), any());
        assertEquals(List.of("subnet-a", "subnet-b"), restored.getValue().getSubnetIds());
        assertEquals(List.of("sg-1"), restored.getValue().getSecurityGroupIds());
    }

    /** A cluster with subnets, groups and endpoint access as {@code vpc}, created and ready to be updated. */
    private StackResource clusterWithVpc(ResourcesVpcConfig vpc, JsonNode before) throws Exception {
        Cluster created = new Cluster();
        created.setName("prod");
        created.setArn("arn:aws:eks:us-east-1:000000000000:cluster/prod");
        created.setResourcesVpcConfig(vpc);
        created.setLogging(new Logging());
        when(eks.createClusterFor(any(CreateClusterRequest.class), any())).thenReturn(created);
        StackResource r = resource("AWS::EKS::Cluster", "Control");
        provisioner.provision(r, before, ctx());
        when(eks.describeCluster("prod")).thenReturn(created);
        return r;
    }

    private static ResourcesVpcConfig openVpc() {
        ResourcesVpcConfig vpc = new ResourcesVpcConfig();
        vpc.setSubnetIds(List.of("subnet-a"));
        vpc.setSecurityGroupIds(List.of("sg-1"));
        vpc.setEndpointPublicAccess(true);
        vpc.setEndpointPrivateAccess(false);
        vpc.setPublicAccessCidrs(List.of("0.0.0.0/0"));
        return vpc;
    }

    /**
     * An IPv6 cluster naming no PublicAccessCidrs holds EKS's default for it, 0.0.0.0/0 and ::/0: a template update
     * changing only its subnets reads that default, so its request names no publicAccessCidrs, which would otherwise
     * replace the stored list with 0.0.0.0/0 alone.
     */
    @Test
    void aListOnlyUpdateOfAnIpv6ClusterKeepsItsDefaultPublicAccessCidrs() throws Exception {
        JsonNode before = props("{\"Name\": \"prod\", \"RoleArn\": \"arn:aws:iam::000000000000:role/eks\", "
                + "\"KubernetesNetworkConfig\": {\"IpFamily\": \"ipv6\"}, "
                + "\"ResourcesVpcConfig\": {\"SubnetIds\": [\"subnet-a\"], \"SecurityGroupIds\": [\"sg-1\"]}}");
        ResourcesVpcConfig vpc = openVpc();
        vpc.setPublicAccessCidrs(List.of("0.0.0.0/0", "::/0"));
        StackResource r = clusterWithVpc(vpc, before);
        KubernetesNetworkConfig network = new KubernetesNetworkConfig();
        network.setIpFamily("ipv6");
        eks.describeCluster("prod").setKubernetesNetworkConfig(network);
        JsonNode listsOnly = props("{\"Name\": \"prod\", \"RoleArn\": \"arn:aws:iam::000000000000:role/eks\", "
                + "\"KubernetesNetworkConfig\": {\"IpFamily\": \"ipv6\"}, "
                + "\"ResourcesVpcConfig\": {\"SubnetIds\": [\"subnet-b\"], \"SecurityGroupIds\": [\"sg-1\"]}}");

        provisioner.provision(r, listsOnly, update(before, listsOnly));

        ArgumentCaptor<UpdateClusterConfigRequest> sent = ArgumentCaptor.forClass(UpdateClusterConfigRequest.class);
        verify(eks).updateClusterConfig(eq("prod"), sent.capture());
        assertEquals(List.of("subnet-b"), sent.getValue().resourcesVpcConfig().getSubnetIds());
        assertNull(sent.getValue().resourcesVpcConfig().getPublicAccessCidrs());
    }

    /**
     * The Endpoint a stack reads follows the cluster's endpoint access: an update turning public access off publishes
     * it again once the update applied, and the update's rollback publishes it again once public access is restored.
     */
    @Test
    void theEndpointFollowsAnUpdateOfPublicAccessAndItsRollback() throws Exception {
        String name = "https://ABC.gr7.us-east-1.eks.amazonaws.com";
        String published = "https://floci.test:6440";
        when(eks.stackEndpoint(any())).thenAnswer(inv -> Boolean.FALSE.equals(
                ((Cluster) inv.getArgument(0)).getResourcesVpcConfig().getEndpointPublicAccess()) ? published : name);
        JsonNode before = props("{\"Name\": \"prod\", \"RoleArn\": \"arn:aws:iam::000000000000:role/eks\", "
                + "\"ResourcesVpcConfig\": {\"SubnetIds\": [\"subnet-a\"], \"SecurityGroupIds\": [\"sg-1\"], "
                + "\"EndpointPublicAccess\": true, \"EndpointPrivateAccess\": true}}");
        ResourcesVpcConfig vpc = openVpc();
        vpc.setEndpointPrivateAccess(true);
        StackResource r = clusterWithVpc(vpc, before);
        Cluster cluster = eks.describeCluster("prod");
        cluster.setEndpoint(published);
        doAnswer(inv -> {
            ResourcesVpcConfig sent = ((UpdateClusterConfigRequest) inv.getArgument(1)).resourcesVpcConfig();
            if (sent != null && sent.getEndpointPublicAccess() != null) {
                vpc.setEndpointPublicAccess(sent.getEndpointPublicAccess());
            }
            return List.of();
        }).when(eks).updateClusterConfig(eq("prod"), any());
        doAnswer(inv -> {
            ResourcesVpcConfig restored = inv.getArgument(1);
            if (restored != null && restored.getEndpointPublicAccess() != null) {
                vpc.setEndpointPublicAccess(restored.getEndpointPublicAccess());
            }
            return null;
        }).when(eks).restoreClusterConfig(eq("prod"), any(), any(), any(), any());
        JsonNode off = props("{\"Name\": \"prod\", \"RoleArn\": \"arn:aws:iam::000000000000:role/eks\", "
                + "\"ResourcesVpcConfig\": {\"SubnetIds\": [\"subnet-a\"], \"SecurityGroupIds\": [\"sg-1\"], "
                + "\"EndpointPublicAccess\": false, \"EndpointPrivateAccess\": true}}");

        provisioner.provision(r, off, update(before, off));
        assertEquals(published, r.getAttributes().get("Endpoint"), "public access is off after the update");

        assertTrue(provisioner.rollbackUpdate(r));
        assertEquals(name, r.getAttributes().get("Endpoint"), "public access is restored");
    }

    @Test
    void aListOnlyUpdateNamesNoEndpointMemberAndABothKindsUpdateIsTwoRequests() throws Exception {
        JsonNode before = props("{\"Name\": \"prod\", \"RoleArn\": \"arn:aws:iam::000000000000:role/eks\", "
                + "\"ResourcesVpcConfig\": {\"SubnetIds\": [\"subnet-a\"], \"SecurityGroupIds\": [\"sg-1\"]}}");
        StackResource r = clusterWithVpc(openVpc(), before);
        JsonNode listsOnly = props("{\"Name\": \"prod\", \"RoleArn\": \"arn:aws:iam::000000000000:role/eks\", "
                + "\"ResourcesVpcConfig\": {\"SubnetIds\": [\"subnet-b\"], \"SecurityGroupIds\": [\"sg-1\"]}}");
        provisioner.provision(r, listsOnly, update(before, listsOnly));

        ArgumentCaptor<UpdateClusterConfigRequest> sent = ArgumentCaptor.forClass(UpdateClusterConfigRequest.class);
        verify(eks).updateClusterConfig(eq("prod"), sent.capture());
        ResourcesVpcConfig vpc = sent.getValue().resourcesVpcConfig();
        assertEquals(List.of("subnet-b"), vpc.getSubnetIds());
        assertNull(vpc.getEndpointPublicAccess());
        assertNull(vpc.getEndpointPrivateAccess());
        assertNull(vpc.getPublicAccessCidrs());

        clearInvocations(eks);
        JsonNode both = props("{\"Name\": \"prod\", \"RoleArn\": \"arn:aws:iam::000000000000:role/eks\", "
                + "\"ResourcesVpcConfig\": {\"SubnetIds\": [\"subnet-b\"], \"SecurityGroupIds\": [\"sg-1\"], "
                + "\"EndpointPrivateAccess\": true}}");
        provisioner.provision(r, both, update(before, both));

        verify(eks, times(2)).updateClusterConfig(eq("prod"), sent.capture());
        List<UpdateClusterConfigRequest> requests = sent.getAllValues().subList(1, 3);
        assertEquals(Boolean.TRUE, requests.get(0).resourcesVpcConfig().getEndpointPrivateAccess());
        assertNull(requests.get(0).resourcesVpcConfig().getSubnetIds());
        assertEquals(List.of("subnet-b"), requests.get(1).resourcesVpcConfig().getSubnetIds());
        assertNull(requests.get(1).resourcesVpcConfig().getEndpointPublicAccess());
    }

    @Test
    void aClusterCreatedWithAutoModeAsksForItsComputeStorageAndLoadBalancing() throws Exception {
        Cluster created = new Cluster();
        created.setName("prod");
        created.setArn("arn:aws:eks:us-east-1:000000000000:cluster/prod");
        when(eks.createClusterFor(any(CreateClusterRequest.class), any())).thenReturn(created);

        provisioner.provision(resource("AWS::EKS::Cluster", "Control"), props(PROD_ROLE + AUTO_MODE + "}"), ctx());

        ArgumentCaptor<CreateClusterRequest> create = ArgumentCaptor.forClass(CreateClusterRequest.class);
        verify(eks).createClusterFor(create.capture(), any());
        assertEquals(new ComputeConfig(true, List.of("general-purpose", "system"),
                NODE_ROLE), create.getValue().getComputeConfig());
        assertEquals(new StorageConfig(new BlockStorage(true)), create.getValue().getStorageConfig());
        assertEquals(new ElasticLoadBalancing(true),
                create.getValue().getKubernetesNetworkConfig().getElasticLoadBalancing());
    }

    @Test
    void anUpdateTurningAutoModeOnSendsItsThreeMembersAndARollbackRestoresTheConfigurationBefore() throws Exception {
        Cluster created = new Cluster();
        created.setName("prod");
        created.setArn("arn:aws:eks:us-east-1:000000000000:cluster/prod");
        created.setKubernetesNetworkConfig(new KubernetesNetworkConfig());
        when(eks.createClusterFor(any(CreateClusterRequest.class), any())).thenReturn(created);
        StackResource r = resource("AWS::EKS::Cluster", "Control");
        JsonNode before = props("{\"Name\": \"prod\", \"RoleArn\": \"arn:aws:iam::000000000000:role/eks\"}");
        provisioner.provision(r, before, ctx());
        when(eks.describeCluster("prod")).thenReturn(created);
        JsonNode after = props(PROD_ROLE + AUTO_MODE + "}");
        provisioner.provision(r, after, update(before, after));

        ArgumentCaptor<UpdateClusterConfigRequest> request = ArgumentCaptor.forClass(UpdateClusterConfigRequest.class);
        verify(eks).updateClusterConfig(eq("prod"), request.capture());
        assertEquals(new ComputeConfig(true, List.of("general-purpose", "system"), NODE_ROLE),
                request.getValue().computeConfig());
        assertEquals(new StorageConfig(new BlockStorage(true)), request.getValue().storageConfig());
        assertEquals(new ElasticLoadBalancing(true),
                request.getValue().kubernetesNetworkConfig().getElasticLoadBalancing());
        assertTrue(provisioner.rollbackUpdate(r));
        verify(eks).restoreAutoMode("prod", null, null, null);
    }

    @Test
    void anUpdateThatOnlyLeavesOutTheNodeRoleChangesNoAutoMode() throws Exception {
        StackResource r = autoModeCluster();
        JsonNode before = props(PROD_ROLE + AUTO_MODE + "}");
        // The same pools in another order, and no node role: the live one is kept.
        JsonNode after = props(PROD_ROLE + AUTO_MODE.replace("[\"general-purpose\", \"system\"], \"NodeRoleArn\": \""
                + NODE_ROLE + "\"", "[\"system\", \"general-purpose\"]") + "}");

        provisioner.provision(r, after, update(before, after));

        verify(eks, never()).updateClusterConfig(any(), any());
    }

    @Test
    void anUpdateChangingTheNodePoolsWithoutTheNodeRoleSendsTheLiveRole() throws Exception {
        StackResource r = autoModeCluster();
        JsonNode before = props(PROD_ROLE + AUTO_MODE + "}");
        JsonNode after = props(PROD_ROLE + AUTO_MODE.replace("[\"general-purpose\", \"system\"], \"NodeRoleArn\": \""
                + NODE_ROLE + "\"", "[\"general-purpose\"]") + "}");

        provisioner.provision(r, after, update(before, after));

        ArgumentCaptor<UpdateClusterConfigRequest> request = ArgumentCaptor.forClass(UpdateClusterConfigRequest.class);
        verify(eks).updateClusterConfig(eq("prod"), request.capture());
        assertEquals(new ComputeConfig(true, List.of("general-purpose"), NODE_ROLE), request.getValue().computeConfig());
    }

    @Test
    void aNetworkChangeOtherThanLoadBalancingLeavesAutoModeTheStackNeverDeclaredAlone() throws Exception {
        // Auto Mode was turned on outside the stack, whose template never declares it.
        StackResource r = autoModeCluster();
        JsonNode before = props(PROD_ROLE + "\"KubernetesNetworkConfig\": {\"IpFamily\": \"ipv6\"}}");
        JsonNode after = props(PROD_ROLE + "\"KubernetesNetworkConfig\": {\"IpFamily\": \"ipv6\", "
                + "\"ServiceIpv6Cidr\": \"fd00::/108\"}}");

        provisioner.provision(r, after, update(before, after));

        verify(eks, never()).updateClusterConfig(any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"StorageConfig\": {\"BlockStorage\": {\"Enabled\": true}}",
            "\"KubernetesNetworkConfig\": {\"ElasticLoadBalancing\": {\"Enabled\": true}}"})
    void anUpdateTurningOnOneCapabilityAloneIsRefusedAsUpdateClusterConfigRefusesIt(String capability)
            throws Exception {
        Cluster created = new Cluster();
        created.setName("prod");
        created.setArn("arn:aws:eks:us-east-1:000000000000:cluster/prod");
        created.setKubernetesNetworkConfig(new KubernetesNetworkConfig());
        when(eks.createClusterFor(any(CreateClusterRequest.class), any())).thenReturn(created);
        StackResource r = resource("AWS::EKS::Cluster", "Control");
        JsonNode before = props("{\"Name\": \"prod\", \"RoleArn\": \"arn:aws:iam::000000000000:role/eks\"}");
        provisioner.provision(r, before, ctx());
        when(eks.describeCluster("prod")).thenReturn(created);
        JsonNode after = props(PROD_ROLE + capability + "}");

        AwsException refused = assertThrows(AwsException.class,
                () -> provisioner.provision(r, after, update(before, after)));

        assertEquals("InvalidParameterException", refused.getErrorCode());
        assertEquals("For EKS Auto Mode, please ensure that all required configs, including computeConfig, "
                + "kubernetesNetworkConfig, and blockStorage are all either fully enabled or fully disabled.",
                refused.getMessage());
        verify(eks, never()).updateClusterConfig(any(), any());
    }

    /** A cluster the stack created, now running EKS Auto Mode with both built-in pools. */
    private StackResource autoModeCluster() throws Exception {
        Cluster created = new Cluster();
        created.setName("prod");
        created.setArn("arn:aws:eks:us-east-1:000000000000:cluster/prod");
        when(eks.createClusterFor(any(CreateClusterRequest.class), any())).thenReturn(created);
        StackResource r = resource("AWS::EKS::Cluster", "Control");
        provisioner.provision(r, props(PROD_ROLE + AUTO_MODE + "}"), ctx());
        created.setComputeConfig(new ComputeConfig(true, List.of("general-purpose", "system"), NODE_ROLE));
        created.setStorageConfig(new StorageConfig(new BlockStorage(true)));
        KubernetesNetworkConfig network = new KubernetesNetworkConfig();
        network.setElasticLoadBalancing(new ElasticLoadBalancing(true));
        created.setKubernetesNetworkConfig(network);
        when(eks.describeCluster("prod")).thenReturn(created);
        return r;
    }

    @Test
    void anUnrelatedUpdateStoresThePolicyTheTemplateDeclaresForAClusterThatHoldsNone() throws Exception {
        Cluster created = new Cluster();
        created.setName("prod");
        created.setArn("arn:aws:eks:us-east-1:000000000000:cluster/prod");
        when(eks.createClusterFor(any(CreateClusterRequest.class), any())).thenReturn(created);
        StackResource r = resource("AWS::EKS::Cluster", "Control");
        String declared = "\"Name\": \"prod\", \"RoleArn\": \"arn:aws:iam::000000000000:role/eks\", "
                + "\"UpgradePolicy\": {\"SupportType\": \"STANDARD\"}, ";
        JsonNode first = props("{" + declared + "\"Tags\": [{\"Key\": \"team\", \"Value\": \"a\"}]}");
        provisioner.provision(r, first, ctx());
        // A cluster created before Floci kept the policy holds none, and reports EXTENDED.
        created.setTags(new HashMap<>(Map.of("team", "a")));
        when(eks.describeCluster("prod")).thenReturn(created);

        JsonNode second = props("{" + declared + "\"Tags\": [{\"Key\": \"team\", \"Value\": \"b\"}]}");
        provisioner.provision(r, second, update(first, second));
        verify(eks).restoreClusterConfig("prod", null, null, null, new UpgradePolicy("STANDARD"));
        verify(eks, never()).updateClusterConfig(any(), any());

        // A cluster that holds a policy keeps it, as it keeps one changed outside the stack.
        created.setUpgradePolicy(new UpgradePolicy("EXTENDED"));
        JsonNode third = props("{" + declared + "\"Tags\": [{\"Key\": \"team\", \"Value\": \"c\"}]}");
        provisioner.provision(r, third, update(second, third));
        verify(eks, times(1)).restoreClusterConfig(any(), any(), any(), any(), any());
        verify(eks, never()).updateClusterConfig(any(), any());
    }

    private ProvisionContext update(JsonNode before, JsonNode after) {
        return new ProvisionContext(ctx().engine(), "us-east-1", "000000000000", "my-stack",
                "prod", event -> { }, before, PropertyChanges.between("AWS::EKS::Cluster", true, before, after));
    }

    @Test
    void absentClusterNameIsGeneratedFromStackAndLogicalId() throws Exception {
        Cluster created = new Cluster();
        created.setName("my-stack-Control-abc123");
        created.setArn("arn:aws:eks:us-east-1:000000000000:cluster/generated");
        when(eks.createClusterFor(any(CreateClusterRequest.class), any())).thenReturn(created);

        StackResource r = resource("AWS::EKS::Cluster", "Control");
        provisioner.provision(r, props("{}"), ctx());

        ArgumentCaptor<CreateClusterRequest> request = ArgumentCaptor.forClass(CreateClusterRequest.class);
        verify(eks).createClusterFor(request.capture(), any());
        assertTrue(request.getValue().getName().matches("my-stack-Control-[0-9a-f]{12}"),
                request.getValue().getName());
    }

    @Test
    void nodegroupRefIsTheCompositeIdAndItStoresNamesForDelete() throws Exception {
        Nodegroup created = new Nodegroup();
        created.setNodegroupName("workers");
        created.setClusterName("prod");
        created.setNodegroupArn("arn:aws:eks:us-east-1:000000000000:nodegroup/prod/workers/uuid");
        when(eks.createNodeGroup(eq("prod"), any(Nodegroup.class))).thenReturn(created);

        StackResource r = resource("AWS::EKS::Nodegroup", "Workers");
        provisioner.provision(r, props("""
                {"ClusterName": "prod", "NodegroupName": "workers",
                 "NodeRole": "arn:aws:iam::000000000000:role/nodes", "Subnets": ["subnet-1", "subnet-2"]}
                """), ctx());

        // Ref and Id are the composite clusterName/nodegroupName, matching AWS.
        assertEquals("prod/workers", r.getPhysicalId());
        assertEquals("prod/workers", r.getAttributes().get("Id"));
        assertEquals("prod", r.getAttributes().get("ClusterName"));
        assertEquals("workers", r.getAttributes().get("NodegroupName"));
        assertEquals("arn:aws:eks:us-east-1:000000000000:nodegroup/prod/workers/uuid",
                r.getAttributes().get("Arn"));
        ArgumentCaptor<Nodegroup> request = ArgumentCaptor.forClass(Nodegroup.class);
        verify(eks).createNodeGroup(eq("prod"), request.capture());
        assertEquals(List.of("subnet-1", "subnet-2"), request.getValue().getSubnets());
    }

    @Test
    void deleteRemovesTheClusterByPhysicalId() {
        StackResource r = resource("AWS::EKS::Cluster", "Control");
        r.setPhysicalId("prod");

        provisioner.delete(r, "us-east-1");

        verify(eks).deleteCluster("prod");
    }

    @Test
    void deleteRemovesTheNodegroupUsingTheStoredNames() {
        StackResource r = resource("AWS::EKS::Nodegroup", "Workers");
        r.setPhysicalId("prod/workers");
        r.getAttributes().put("ClusterName", "prod");
        r.getAttributes().put("NodegroupName", "workers");

        provisioner.delete(r, "us-east-1");

        verify(eks).deleteNodeGroup("prod", "workers");
    }

    @Test
    void deleteToleratesAClusterAlreadyGone() {
        StackResource r = resource("AWS::EKS::Cluster", "Control");
        r.setPhysicalId("prod");
        doThrow(new AwsException("ResourceNotFoundException", "gone", 404))
                .when(eks).deleteCluster("prod");

        assertDoesNotThrow(() -> provisioner.delete(r, "us-east-1"));
    }

    @Test
    void deletePropagatesAnUnexpectedClusterError() {
        StackResource r = resource("AWS::EKS::Cluster", "Control");
        r.setPhysicalId("prod");
        doThrow(new AwsException("ResourceInUseException", "in use", 409))
                .when(eks).deleteCluster("prod");

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.delete(r, "us-east-1"));
        assertEquals("ResourceInUseException", failure.getErrorCode());
    }

    @Test
    void deleteSkipsANodegroupWithNoStoredClusterName() {
        StackResource r = resource("AWS::EKS::Nodegroup", "Workers");
        r.setPhysicalId("workers");

        provisioner.delete(r, "us-east-1");

        verify(eks, never()).deleteNodeGroup(any(), any());
    }

    private ProvisionContext ctx() {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node == null ? null : JsonNodes.asText(node);
        });
        when(engine.resolveNode(any())).thenAnswer(inv -> inv.getArgument(0));
        when(engine.omitNoValue(any())).thenAnswer(inv -> inv.getArgument(0));
        when(engine.resolveStringList(any())).thenAnswer(inv -> strings(inv.getArgument(0)));
        when(engine.resolveLiteralList(any())).thenAnswer(inv -> strings(inv.getArgument(0)));
        return new ProvisionContext(engine, "us-east-1", "000000000000", "my-stack");
    }

    private static List<String> strings(JsonNode node) {
        List<String> out = new ArrayList<>();
        if (node != null && node.isArray()) {
            node.forEach(element -> out.add(element.asString()));
        }
        return out;
    }

    private JsonNode props(String json) throws Exception {
        return mapper.readTree(json);
    }

    private static StackResource resource(String type, String logicalId) {
        StackResource r = new StackResource();
        r.setLogicalId(logicalId);
        r.setResourceType(type);
        r.setAttributes(new HashMap<>());
        return r;
    }
}
