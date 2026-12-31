package io.floci.aws.services.redshift;

import io.floci.aws.services.redshift.container.RedshiftContainerManager;
import io.floci.aws.services.redshift.proxy.RedshiftProxyManager;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RedshiftContainerMocks;
import io.quarkus.test.InjectMock;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Subnet;
import software.amazon.awssdk.services.redshift.RedshiftClient;
import software.amazon.awssdk.services.redshift.model.AccessToClusterDeniedException;
import software.amazon.awssdk.services.redshift.model.Cluster;
import software.amazon.awssdk.services.redshift.model.ClusterNotFoundException;
import software.amazon.awssdk.services.redshift.model.ClusterSubnetGroupNotFoundException;
import software.amazon.awssdk.services.redshift.model.CreateEndpointAccessResponse;
import software.amazon.awssdk.services.redshift.model.DeleteEndpointAccessResponse;
import software.amazon.awssdk.services.redshift.model.EndpointAccess;
import software.amazon.awssdk.services.redshift.model.EndpointAlreadyExistsException;
import software.amazon.awssdk.services.redshift.model.EndpointNotFoundException;
import software.amazon.awssdk.services.redshift.model.ModifyEndpointAccessResponse;
import software.amazon.awssdk.services.redshift.model.NetworkInterface;
import software.amazon.awssdk.services.redshift.model.VpcSecurityGroupMembership;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Redshift-managed VPC endpoint actions of a provisioned cluster through the AWS SDK for Java: the endpoint
 * an SDK reads back, with the cluster's own address and the VPC of its subnet group, the filters of
 * DescribeEndpointAccess, the modeled faults, and the endpoints going with their cluster. The cluster's
 * container is mocked, so the test needs no Docker.
 */
@QuarkusTest
class RedshiftEndpointAccessIntegrationTest {

    @TestHTTPResource
    URI endpoint;

    @InjectMock
    RedshiftContainerManager containers;

    @InjectMock
    RedshiftProxyManager proxies;

    @BeforeEach
    void prepareRuntime() {
        RedshiftContainerMocks.startWithoutDocker(containers);
    }

    @Test
    void sdkRoundTripsEndpointAccessAndItsFaults() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String cluster = "endpoints-" + suffix;
        String subnetGroup = "endpoints-" + suffix;
        String name = "vpce-" + suffix;
        try (RedshiftClient client = AwsTestClients.create(RedshiftClient.builder(), "test", Region.US_EAST_1,
                endpoint);
             Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1, endpoint)) {
            Subnet subnet = ec2.describeSubnets().subnets().getFirst();
            client.createClusterSubnetGroup(request -> request.clusterSubnetGroupName(subnetGroup)
                    .description("endpoint access").subnetIds(subnet.subnetId()));
            Cluster created = client.createCluster(request -> request.clusterIdentifier(cluster)
                    .nodeType("ra3.xlplus").masterUsername("admin").masterUserPassword("Secret123")).cluster();
            try {
                CreateEndpointAccessResponse access = client.createEndpointAccess(request -> request
                        .endpointName(name).clusterIdentifier(cluster).subnetGroupName(subnetGroup)
                        .vpcSecurityGroupIds("sg-0123456789abcdef0"));
                assertEquals(name, access.endpointName());
                assertEquals(cluster, access.clusterIdentifier());
                assertEquals(subnetGroup, access.subnetGroupName());
                assertEquals("active", access.endpointStatus());
                assertNotNull(access.endpointCreateTime());
                assertEquals(12, access.resourceOwner().length());
                assertEquals(created.endpoint().address(), access.address());
                assertEquals(created.endpoint().port(), access.port());
                assertEquals(List.of(VpcSecurityGroupMembership.builder()
                        .vpcSecurityGroupId("sg-0123456789abcdef0").status("active").build()),
                        access.vpcSecurityGroups());
                assertTrue(access.vpcEndpoint().vpcEndpointId().startsWith("vpce-"));
                assertEquals(subnet.vpcId(), access.vpcEndpoint().vpcId());
                NetworkInterface networkInterface = access.vpcEndpoint().networkInterfaces().getFirst();
                assertTrue(networkInterface.networkInterfaceId().startsWith("eni-"));
                assertEquals(subnet.subnetId(), networkInterface.subnetId());
                assertEquals(subnet.availabilityZone(), networkInterface.availabilityZone());

                EndpointAccess byName = client.describeEndpointAccess(request -> request.endpointName(name))
                        .endpointAccessList().getFirst();
                assertEquals(access.vpcEndpoint(), byName.vpcEndpoint());
                assertEquals(access.endpointCreateTime(), byName.endpointCreateTime());
                assertEquals(List.of(name), names(client.describeEndpointAccess(request -> request
                        .clusterIdentifier(cluster)).endpointAccessList()));
                assertEquals(List.of(name), names(client.describeEndpointAccess(request -> request
                        .clusterIdentifier(cluster).resourceOwner(access.resourceOwner())
                        .vpcId(subnet.vpcId())).endpointAccessList()));
                assertTrue(client.describeEndpointAccess(request -> request.clusterIdentifier(cluster)
                        .vpcId("vpc-00000000")).endpointAccessList().isEmpty());
                assertTrue(client.describeEndpointAccess(request -> request.clusterIdentifier(cluster)
                        .resourceOwner("999999999999")).endpointAccessList().isEmpty());

                ModifyEndpointAccessResponse modified = client.modifyEndpointAccess(request -> request
                        .endpointName(name).vpcSecurityGroupIds("sg-0aaaaaaaaaaaaaaaa", "sg-0bbbbbbbbbbbbbbbb"));
                assertEquals(List.of("sg-0aaaaaaaaaaaaaaaa", "sg-0bbbbbbbbbbbbbbbb"), modified.vpcSecurityGroups()
                        .stream().map(VpcSecurityGroupMembership::vpcSecurityGroupId).toList());
                assertEquals("active", modified.endpointStatus());
                assertEquals(access.vpcEndpoint(), modified.vpcEndpoint());

                assertThrows(EndpointAlreadyExistsException.class, () -> client.createEndpointAccess(request ->
                        request.endpointName(name).clusterIdentifier(cluster).subnetGroupName(subnetGroup)));
                assertEquals(404, assertThrows(ClusterNotFoundException.class, () -> client.createEndpointAccess(
                        request -> request.endpointName(name + "-b").clusterIdentifier(cluster + "-absent")
                                .subnetGroupName(subnetGroup))).statusCode());
                assertEquals(400, assertThrows(ClusterSubnetGroupNotFoundException.class,
                        () -> client.createEndpointAccess(request -> request.endpointName(name + "-b")
                                .clusterIdentifier(cluster).subnetGroupName(subnetGroup + "-absent")))
                        .statusCode());
                assertThrows(AccessToClusterDeniedException.class, () -> client.createEndpointAccess(request ->
                        request.endpointName(name + "-b").clusterIdentifier(cluster)
                                .resourceOwner("999999999999").subnetGroupName(subnetGroup)));
                assertEquals(404, assertThrows(EndpointNotFoundException.class, () -> client.describeEndpointAccess(
                        request -> request.endpointName(name + "-absent"))).statusCode());
                assertEquals(404, assertThrows(ClusterNotFoundException.class, () -> client.describeEndpointAccess(
                        request -> request.clusterIdentifier(cluster + "-absent"))).statusCode());
                assertEquals(404, assertThrows(EndpointNotFoundException.class, () -> client.modifyEndpointAccess(
                        request -> request.endpointName(name + "-absent").vpcSecurityGroupIds("sg-1")))
                        .statusCode());

                DeleteEndpointAccessResponse deleted = client.deleteEndpointAccess(request -> request
                        .endpointName(name));
                assertEquals(name, deleted.endpointName());
                assertEquals("deleting", deleted.endpointStatus());
                assertEquals(404, assertThrows(EndpointNotFoundException.class, () -> client.deleteEndpointAccess(
                        request -> request.endpointName(name))).statusCode());

                client.createEndpointAccess(request -> request.endpointName(name).clusterIdentifier(cluster)
                        .subnetGroupName(subnetGroup));
            } finally {
                client.deleteCluster(request -> request.clusterIdentifier(cluster).skipFinalClusterSnapshot(true));
                client.deleteClusterSubnetGroup(request -> request.clusterSubnetGroupName(subnetGroup));
            }
            assertThrows(EndpointNotFoundException.class, () -> client.describeEndpointAccess(request -> request
                    .endpointName(name)));
        }
    }

    private static List<String> names(List<EndpointAccess> endpoints) {
        return endpoints.stream().map(EndpointAccess::endpointName).toList();
    }
}
