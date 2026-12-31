package com.floci.test;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Subnet;
import software.amazon.awssdk.services.redshift.RedshiftClient;
import software.amazon.awssdk.services.redshift.model.AccessToClusterDeniedException;
import software.amazon.awssdk.services.redshift.model.AuthorizationStatus;
import software.amazon.awssdk.services.redshift.model.AuthorizeEndpointAccessResponse;
import software.amazon.awssdk.services.redshift.model.Cluster;
import software.amazon.awssdk.services.redshift.model.ClusterNotFoundException;
import software.amazon.awssdk.services.redshift.model.ClusterSubnetGroupNotFoundException;
import software.amazon.awssdk.services.redshift.model.CreateEndpointAccessResponse;
import software.amazon.awssdk.services.redshift.model.EndpointAccess;
import software.amazon.awssdk.services.redshift.model.EndpointAlreadyExistsException;
import software.amazon.awssdk.services.redshift.model.EndpointAuthorizationAlreadyExistsException;
import software.amazon.awssdk.services.redshift.model.EndpointAuthorizationNotFoundException;
import software.amazon.awssdk.services.redshift.model.EndpointNotFoundException;
import software.amazon.awssdk.services.redshift.model.InvalidAuthorizationStateException;
import software.amazon.awssdk.services.redshift.model.ModifyEndpointAccessResponse;
import software.amazon.awssdk.services.redshift.model.NetworkInterface;
import software.amazon.awssdk.services.redshift.model.RevokeEndpointAccessResponse;
import software.amazon.awssdk.services.redshift.model.UnsupportedOperationException;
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

    @Test
    @DisplayName("VPC-scoped grant, incremental VPC update, partial revoke and Force revoke")
    void crossAccountVpcScopedAuthorizationAndForceRevoke() {
        String granteeSubnetGroup = "endpoint-grantee-sg-" + SUFFIX;
        String endpointName = "cross-" + SUFFIX;
        Subnet granteeSubnet;
        try (Ec2Client ec2 = TestFixtures.ec2Client(OTHER)) {
            granteeSubnet = ec2.describeSubnets().subnets().get(0);
        }
        other.createClusterSubnetGroup(r -> r.clusterSubnetGroupName(granteeSubnetGroup)
                .description("grantee subnet group").subnetIds(granteeSubnet.subnetId()));
        try {
            // Authorize a different VPC first: grantee's subnet group VPC is still denied.
            AuthorizeEndpointAccessResponse initial = owner.authorizeEndpointAccess(r -> r
                    .clusterIdentifier(CLUSTER).account(OTHER).vpcIds("vpc-00000000"));
            assertThat(initial.grantor()).isEqualTo(OWNER);
            assertThat(initial.grantee()).isEqualTo(OTHER);
            assertThat(initial.status()).isEqualTo(AuthorizationStatus.AUTHORIZED);
            assertThat(initial.allowedAllVPCs()).isFalse();
            assertThat(initial.allowedVPCs()).containsExactly("vpc-00000000");
            assertThat(initial.endpointCount()).isZero();

            assertThatThrownBy(() -> other.createEndpointAccess(r -> r
                    .endpointName(endpointName).clusterIdentifier(CLUSTER)
                    .resourceOwner(OWNER).subnetGroupName(granteeSubnetGroup)))
                    .isInstanceOf(AccessToClusterDeniedException.class);
            assertThatThrownBy(() -> owner.authorizeEndpointAccess(r -> r
                    .clusterIdentifier(CLUSTER).account(OTHER).vpcIds("vpc-00000000")))
                    .isInstanceOf(EndpointAuthorizationAlreadyExistsException.class);

            // Incrementally add grantee's VPC so CreateEndpointAccess succeeds.
            AuthorizeEndpointAccessResponse expanded = owner.authorizeEndpointAccess(r -> r
                    .clusterIdentifier(CLUSTER).account(OTHER).vpcIds(granteeSubnet.vpcId()));
            assertThat(expanded.allowedVPCs()).containsExactly("vpc-00000000", granteeSubnet.vpcId());

            CreateEndpointAccessResponse created = other.createEndpointAccess(r -> r
                    .endpointName(endpointName).clusterIdentifier(CLUSTER)
                    .resourceOwner(OWNER).subnetGroupName(granteeSubnetGroup));
            assertThat(created.resourceOwner()).isEqualTo(OWNER);
            assertThat(created.address()).isEqualTo(cluster.endpoint().address());
            assertThat(created.port()).isEqualTo(cluster.endpoint().port());

            // Both grantee and grantor see the cross-account endpoint, while only grantee can modify/delete it.
            assertThat(other.describeEndpointAccess(r -> r.clusterIdentifier(CLUSTER).resourceOwner(OWNER))
                    .endpointAccessList()).extracting(EndpointAccess::endpointName).contains(endpointName);
            assertThat(owner.describeEndpointAccess(r -> r.clusterIdentifier(CLUSTER))
                    .endpointAccessList()).extracting(EndpointAccess::endpointName).contains(endpointName);
            assertThatThrownBy(() -> owner.modifyEndpointAccess(r -> r.endpointName(endpointName)
                    .vpcSecurityGroupIds("sg-0123456789abcdef0")))
                    .isInstanceOf(EndpointNotFoundException.class);
            assertThatThrownBy(() -> owner.deleteEndpointAccess(r -> r.endpointName(endpointName)))
                    .isInstanceOf(EndpointNotFoundException.class);

            // DescribeEndpointAuthorization as grantor and as grantee, including Grantee=true Account filter.
            assertThat(owner.describeEndpointAuthorization(r -> r.clusterIdentifier(CLUSTER).account(OTHER))
                    .endpointAuthorizationList()).singleElement()
                    .satisfies(auth -> assertThat(auth.endpointCount()).isEqualTo(1));
            assertThat(other.describeEndpointAuthorization(r -> r.clusterIdentifier(CLUSTER).account(OWNER)
                    .grantee(true)).endpointAuthorizationList()).singleElement()
                    .satisfies(auth -> {
                        assertThat(auth.grantor()).isEqualTo(OWNER);
                        assertThat(auth.grantee()).isEqualTo(OTHER);
                        assertThat(auth.endpointCount()).isEqualTo(1);
                    });
            assertThat(other.describeEndpointAuthorization(r -> r.clusterIdentifier(CLUSTER)
                    .account("999999999999").grantee(true)).endpointAuthorizationList()).isEmpty();

            // Partial VPC revoke of an unused VPC succeeds without Force and keeps the grant Authorized.
            RevokeEndpointAccessResponse partial = owner.revokeEndpointAccess(r -> r
                    .clusterIdentifier(CLUSTER).account(OTHER).vpcIds("vpc-00000000"));
            assertThat(partial.status()).isEqualTo(AuthorizationStatus.AUTHORIZED);
            assertThat(partial.allowedVPCs()).containsExactly(granteeSubnet.vpcId());
            assertThat(partial.endpointCount()).isEqualTo(1);

            // Full revoke without Force fails while an active endpoint exists.
            assertThatThrownBy(() -> owner.revokeEndpointAccess(r -> r.clusterIdentifier(CLUSTER).account(OTHER)))
                    .isInstanceOf(InvalidAuthorizationStateException.class);

            // Force=true deletes the grantee's endpoint and revokes the authorization.
            RevokeEndpointAccessResponse revoked = owner.revokeEndpointAccess(r -> r
                    .clusterIdentifier(CLUSTER).account(OTHER).force(true));
            assertThat(revoked.status()).isEqualTo(AuthorizationStatus.REVOKING);
            assertThat(revoked.endpointCount()).isZero();

            assertThatThrownBy(() -> other.describeEndpointAccess(r -> r.endpointName(endpointName)))
                    .isInstanceOf(EndpointNotFoundException.class);
            assertThatThrownBy(() -> owner.revokeEndpointAccess(r -> r.clusterIdentifier(CLUSTER).account(OTHER)))
                    .isInstanceOf(EndpointAuthorizationNotFoundException.class);
        } finally {
            try {
                owner.revokeEndpointAccess(r -> r.clusterIdentifier(CLUSTER).account(OTHER).force(true));
            } catch (EndpointAuthorizationNotFoundException expected) {
                // Already revoked by the test.
            }
            other.deleteClusterSubnetGroup(r -> r.clusterSubnetGroupName(granteeSubnetGroup));
        }
    }

    @Test
    @DisplayName("all-VPCs grant lets grantee create and delete an endpoint, then grantor revokes without Force")
    void crossAccountAllVpcsGrantAndCleanRevokeWithoutForce() {
        String granteeSubnetGroup = "endpoint-allvpc-sg-" + SUFFIX;
        String endpointName = "allvpc-" + SUFFIX;
        Subnet granteeSubnet;
        try (Ec2Client ec2 = TestFixtures.ec2Client(OTHER)) {
            granteeSubnet = ec2.describeSubnets().subnets().get(0);
        }
        other.createClusterSubnetGroup(r -> r.clusterSubnetGroupName(granteeSubnetGroup)
                .description("grantee all-vpc subnet group").subnetIds(granteeSubnet.subnetId()));
        try {
            AuthorizeEndpointAccessResponse granted = owner.authorizeEndpointAccess(r -> r
                    .clusterIdentifier(CLUSTER).account(OTHER));
            assertThat(granted.allowedAllVPCs()).isTrue();
            assertThat(granted.allowedVPCs()).isEmpty();
            assertThat(granted.status()).isEqualTo(AuthorizationStatus.AUTHORIZED);

            assertThatThrownBy(() -> owner.authorizeEndpointAccess(r -> r
                    .clusterIdentifier(CLUSTER).account(OTHER)))
                    .isInstanceOf(EndpointAuthorizationAlreadyExistsException.class);

            CreateEndpointAccessResponse created = other.createEndpointAccess(r -> r
                    .endpointName(endpointName).clusterIdentifier(CLUSTER)
                    .resourceOwner(OWNER).subnetGroupName(granteeSubnetGroup));
            assertThat(created.resourceOwner()).isEqualTo(OWNER);

            other.deleteEndpointAccess(r -> r.endpointName(endpointName));

            RevokeEndpointAccessResponse revoked = owner.revokeEndpointAccess(r -> r
                    .clusterIdentifier(CLUSTER).account(OTHER));
            assertThat(revoked.status()).isEqualTo(AuthorizationStatus.REVOKING);
            assertThat(revoked.endpointCount()).isZero();
        } finally {
            try {
                owner.revokeEndpointAccess(r -> r.clusterIdentifier(CLUSTER).account(OTHER).force(true));
            } catch (EndpointAuthorizationNotFoundException expected) {
                // Already revoked by the test.
            }
            other.deleteClusterSubnetGroup(r -> r.clusterSubnetGroupName(granteeSubnetGroup));
        }
    }

    @Test
    @DisplayName("self-grant and unknown cluster on authorization calls are refused")
    void authorizationFaults() {
        assertThatThrownBy(() -> owner.authorizeEndpointAccess(r -> r
                .clusterIdentifier(CLUSTER).account(OWNER)))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> owner.authorizeEndpointAccess(r -> r
                .clusterIdentifier(CLUSTER + "-absent").account(OTHER)))
                .isInstanceOf(ClusterNotFoundException.class);
        assertThatThrownBy(() -> owner.revokeEndpointAccess(r -> r
                .clusterIdentifier(CLUSTER + "-absent").account(OTHER)))
                .isInstanceOf(ClusterNotFoundException.class);
        assertThatThrownBy(() -> owner.describeEndpointAuthorization(r -> r
                .clusterIdentifier(CLUSTER + "-absent")))
                .isInstanceOf(ClusterNotFoundException.class);
    }
}
