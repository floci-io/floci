package com.floci.test;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Subnet;
import software.amazon.awssdk.services.redshift.RedshiftClient;
import software.amazon.awssdk.services.redshift.model.AccessToClusterDeniedException;
import software.amazon.awssdk.services.redshift.model.Cluster;
import software.amazon.awssdk.services.redshift.model.ClusterNotFoundException;
import software.amazon.awssdk.services.redshift.model.ClusterSubnetGroupNotFoundException;
import software.amazon.awssdk.services.redshift.model.CreateEndpointAccessResponse;
import software.amazon.awssdk.services.redshift.model.EndpointAccess;
import software.amazon.awssdk.services.redshift.model.EndpointAlreadyExistsException;
import software.amazon.awssdk.services.redshift.model.EndpointNotFoundException;
import software.amazon.awssdk.services.redshift.model.ModifyEndpointAccessResponse;
import software.amazon.awssdk.services.redshift.model.NetworkInterface;
import software.amazon.awssdk.services.redshift.model.VpcSecurityGroupMembership;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Redshift-managed VPC endpoints of a provisioned cluster, through the AWS SDK for Java v2. */
@DisplayName("Redshift endpoint access")
class RedshiftEndpointAccessTest {

    private static final String OWNER = "111111111111";
    private static final String OTHER = "222222222222";
    private static final String SUFFIX = UUID.randomUUID().toString().substring(0, 8);
    private static final String CLUSTER = "endpoint-c-" + SUFFIX;
    private static final String SUBNET_GROUP = "endpoint-sg-" + SUFFIX;

    private static RedshiftClient owner;
    private static RedshiftClient other;
    private static Subnet subnet;
    private static Cluster cluster;

    @BeforeAll
    static void setUp() {
        owner = TestFixtures.redshiftClient(OWNER);
        other = TestFixtures.redshiftClient(OTHER);
        try (Ec2Client ec2 = TestFixtures.ec2Client(OWNER)) {
            subnet = ec2.describeSubnets().subnets().get(0);
        }
        owner.createClusterSubnetGroup(r -> r.clusterSubnetGroupName(SUBNET_GROUP)
                .description("endpoint access").subnetIds(subnet.subnetId()));
        cluster = owner.createCluster(r -> r.clusterIdentifier(CLUSTER).nodeType("ra3.xlplus")
                .masterUsername("admin").masterUserPassword("Secret123")).cluster();
    }

    @AfterAll
    static void cleanup() {
        try {
            try {
                owner.deleteCluster(r -> r.clusterIdentifier(CLUSTER).skipFinalClusterSnapshot(true));
            } catch (ClusterNotFoundException expected) {
                // Setup failed before creating the cluster, so there is nothing to delete.
            }
            try {
                owner.deleteClusterSubnetGroup(r -> r.clusterSubnetGroupName(SUBNET_GROUP));
            } catch (ClusterSubnetGroupNotFoundException expected) {
                // Setup failed before creating the subnet group, so there is nothing to delete.
            }
        } finally {
            owner.close();
            other.close();
        }
    }

    @Test
    @DisplayName("create, describe, modify and delete an endpoint")
    void lifecycle() {
        String name = "lifecycle-" + SUFFIX;
        CreateEndpointAccessResponse created = owner.createEndpointAccess(r -> r.endpointName(name)
                .clusterIdentifier(CLUSTER).subnetGroupName(SUBNET_GROUP)
                .vpcSecurityGroupIds("sg-0123456789abcdef0"));

        assertThat(created.endpointName()).isEqualTo(name);
        assertThat(created.clusterIdentifier()).isEqualTo(CLUSTER);
        assertThat(created.resourceOwner()).isEqualTo(OWNER);
        assertThat(created.subnetGroupName()).isEqualTo(SUBNET_GROUP);
        assertThat(created.endpointStatus()).isEqualTo("active");
        assertThat(created.endpointCreateTime()).isNotNull();
        assertThat(created.address()).isEqualTo(cluster.endpoint().address());
        assertThat(created.port()).isEqualTo(cluster.endpoint().port());
        assertThat(created.vpcSecurityGroups()).extracting(VpcSecurityGroupMembership::vpcSecurityGroupId)
                .containsExactly("sg-0123456789abcdef0");
        assertThat(created.vpcEndpoint().vpcEndpointId()).startsWith("vpce-");
        assertThat(created.vpcEndpoint().vpcId()).isEqualTo(subnet.vpcId());
        assertThat(created.vpcEndpoint().networkInterfaces()).extracting(NetworkInterface::subnetId)
                .containsExactly(subnet.subnetId());

        assertThat(owner.describeEndpointAccess(r -> r.endpointName(name)).endpointAccessList())
                .extracting(EndpointAccess::endpointName).containsExactly(name);
        assertThat(owner.describeEndpointAccess(r -> r.clusterIdentifier(CLUSTER).vpcId(subnet.vpcId()))
                .endpointAccessList()).extracting(EndpointAccess::endpointName).contains(name);
        assertThat(owner.describeEndpointAccess(r -> r.clusterIdentifier(CLUSTER).vpcId("vpc-00000000"))
                .endpointAccessList()).isEmpty();

        ModifyEndpointAccessResponse modified = owner.modifyEndpointAccess(r -> r.endpointName(name)
                .vpcSecurityGroupIds("sg-0aaaaaaaaaaaaaaaa", "sg-0bbbbbbbbbbbbbbbb"));
        assertThat(modified.vpcSecurityGroups()).extracting(VpcSecurityGroupMembership::vpcSecurityGroupId)
                .containsExactly("sg-0aaaaaaaaaaaaaaaa", "sg-0bbbbbbbbbbbbbbbb");
        assertThat(modified.vpcEndpoint()).isEqualTo(created.vpcEndpoint());

        assertThat(owner.deleteEndpointAccess(r -> r.endpointName(name)).endpointStatus()).isEqualTo("deleting");
        assertThatThrownBy(() -> owner.describeEndpointAccess(r -> r.endpointName(name)))
                .isInstanceOf(EndpointNotFoundException.class);
        assertThatThrownBy(() -> owner.deleteEndpointAccess(r -> r.endpointName(name)))
                .isInstanceOf(EndpointNotFoundException.class);
    }

    @Test
    @DisplayName("a taken name, an unknown cluster or subnet group and another account's cluster are refused")
    void faults() {
        String name = "faults-" + SUFFIX;
        owner.createEndpointAccess(r -> r.endpointName(name).clusterIdentifier(CLUSTER)
                .subnetGroupName(SUBNET_GROUP));
        try {
            assertThatThrownBy(() -> owner.createEndpointAccess(r -> r.endpointName(name)
                    .clusterIdentifier(CLUSTER).subnetGroupName(SUBNET_GROUP)))
                    .isInstanceOf(EndpointAlreadyExistsException.class);
            assertThatThrownBy(() -> owner.createEndpointAccess(r -> r.endpointName(name + "-b")
                    .clusterIdentifier(CLUSTER + "-absent").subnetGroupName(SUBNET_GROUP)))
                    .isInstanceOf(ClusterNotFoundException.class);
            assertThatThrownBy(() -> owner.createEndpointAccess(r -> r.endpointName(name + "-b")
                    .clusterIdentifier(CLUSTER).subnetGroupName(SUBNET_GROUP + "-absent")))
                    .isInstanceOf(ClusterSubnetGroupNotFoundException.class);
            assertThatThrownBy(() -> owner.createEndpointAccess(r -> r.endpointName(name + "-b")
                    .clusterIdentifier(CLUSTER).resourceOwner(OTHER).subnetGroupName(SUBNET_GROUP)))
                    .isInstanceOf(AccessToClusterDeniedException.class);
            assertThatThrownBy(() -> owner.modifyEndpointAccess(r -> r.endpointName(name + "-absent")
                    .vpcSecurityGroupIds("sg-0123456789abcdef0")))
                    .isInstanceOf(EndpointNotFoundException.class);
        } finally {
            owner.deleteEndpointAccess(r -> r.endpointName(name));
        }
    }

    @Test
    @DisplayName("another account does not see, modify or delete the endpoint")
    void endpointsAreAccountScoped() {
        String name = "scoped-" + SUFFIX;
        owner.createEndpointAccess(r -> r.endpointName(name).clusterIdentifier(CLUSTER)
                .subnetGroupName(SUBNET_GROUP));
        try {
            assertThat(other.describeEndpointAccess(r -> { }).endpointAccessList())
                    .extracting(EndpointAccess::endpointName).doesNotContain(name);
            assertThatThrownBy(() -> other.describeEndpointAccess(r -> r.endpointName(name)))
                    .isInstanceOf(EndpointNotFoundException.class);
            assertThatThrownBy(() -> other.modifyEndpointAccess(r -> r.endpointName(name)
                    .vpcSecurityGroupIds("sg-0123456789abcdef0")))
                    .isInstanceOf(EndpointNotFoundException.class);
            assertThatThrownBy(() -> other.deleteEndpointAccess(r -> r.endpointName(name)))
                    .isInstanceOf(EndpointNotFoundException.class);
        } finally {
            owner.deleteEndpointAccess(r -> r.endpointName(name));
        }
    }
}
