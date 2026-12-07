package io.floci.aws.services.eks;

import io.floci.aws.core.common.dns.DnsClientVpcSource.ClientVpc;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.ClusterIdentity;
import io.floci.aws.services.eks.model.OidcIdentity;
import io.floci.aws.services.eks.model.ResourcesVpcConfig;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A cluster's private endpoint is named after its OIDC issuer's id, as on AWS, and is the endpoint a caller that
 * reaches it is given.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class EksPrivateEndpointTest {

    private static final String ID = "0123456789ABCDEF0123456789ABCDEF";
    private static final String PUBLISHED = "https://localhost:6440";
    private static final String VPC = "vpc-cluster";
    private static final ClientVpc IN_ITS_VPC = new ClientVpc("000000000000", "us-east-1", VPC);

    @Test
    void thePrivateEndpointIsNamedAfterTheIssuersIdUnderTheRegionsPartition() {
        assertEquals(Optional.of(ID + ".gr7.us-east-1.eks.amazonaws.com"),
                EksService.privateEndpointHost(cluster("us-east-1", true, false)));
        assertEquals(Optional.of(ID + ".gr7.cn-north-1.eks.amazonaws.com.cn"),
                EksService.privateEndpointHost(cluster("cn-north-1", true, false)));

        Cluster withoutIssuer = cluster("us-east-1", true, false);
        withoutIssuer.setIdentity(null);
        assertEquals(Optional.empty(), EksService.privateEndpointHost(withoutIssuer));
    }

    @Test
    void theClusterHasAPrivateEndpointWhilePrivateAccessIsOnAndItsNodeIsInItsVpc() {
        String privateEndpoint = "https://" + ID + ".gr7.us-east-1.eks.amazonaws.com";
        assertEquals(Optional.of(privateEndpoint), EksService.privateEndpoint(cluster("us-east-1", true, false)));
        assertEquals(Optional.of(privateEndpoint), EksService.privateEndpoint(cluster("us-east-1", true, true)));
        assertEquals(Optional.empty(), EksService.privateEndpoint(cluster("us-east-1", false, true)));

        // A node without an address in its VPC answers no private endpoint.
        Cluster outsideItsVpc = cluster("us-east-1", true, false);
        outsideItsVpc.setNodePrivateIp(null);
        assertEquals(Optional.empty(), EksService.privateEndpoint(outsideItsVpc));
        Cluster unnamed = cluster("us-east-1", true, false);
        unnamed.setIdentity(null);
        assertEquals(Optional.empty(), EksService.privateEndpoint(unnamed));
        // Not started yet: no endpoint, as for a cluster still CREATING.
        Cluster starting = cluster("us-east-1", true, false);
        starting.setEndpoint(null);
        assertEquals(Optional.empty(), EksService.privateEndpoint(starting));
        assertEquals(null, EksService.reportedEndpoint(starting, Optional.of(IN_ITS_VPC)));
    }

    /** A caller in another VPC whose traffic reaches the node, through a peering connection, gets it too. */
    @Test
    void aCallerInAnotherVpcThatReachesTheNodeIsGivenThePrivateEndpoint() {
        String privateEndpoint = "https://" + ID + ".gr7.us-east-1.eks.amazonaws.com";
        ClientVpc peered = new ClientVpc("000000000000", "us-east-1", "vpc-peered");
        Cluster cluster = cluster("us-east-1", true, false);

        assertEquals(privateEndpoint, EksService.reportedEndpoint(cluster, Optional.of(peered), peered::equals));
        assertEquals(PUBLISHED, EksService.reportedEndpoint(cluster, Optional.of(peered), other -> false));
        assertEquals(PUBLISHED, EksService.reportedEndpoint(cluster, Optional.empty(), other -> true));
        assertEquals(PUBLISHED, EksService.reportedEndpoint(cluster("us-east-1", false, false),
                Optional.of(peered), other -> true), "private access off");
    }

    /**
     * The private endpoint goes to a caller in the cluster's VPC, public access on or off; every other caller the
     * routes don't carry to the node, the Docker host among them, gets the published endpoint, as the Terraform and
     * Kubernetes providers running on the host need.
     */
    @Test
    void onlyACallerInTheClustersVpcIsGivenThePrivateEndpoint() {
        String privateEndpoint = "https://" + ID + ".gr7.us-east-1.eks.amazonaws.com";
        ClientVpc otherVpc = new ClientVpc("000000000000", "us-east-1", "vpc-other");
        ClientVpc sameIdOtherAccount = new ClientVpc("222222222222", "us-east-1", VPC);
        ClientVpc sameIdOtherRegion = new ClientVpc("000000000000", "us-west-2", VPC);

        for (boolean publicAccess : new boolean[]{false, true}) {
            Cluster cluster = cluster("us-east-1", true, publicAccess);
            assertEquals(PUBLISHED, EksService.reportedEndpoint(cluster, Optional.empty()));
            assertEquals(privateEndpoint, EksService.reportedEndpoint(cluster, Optional.of(IN_ITS_VPC)));
            assertEquals(PUBLISHED, EksService.reportedEndpoint(cluster, Optional.of(otherVpc)));
            assertEquals(PUBLISHED, EksService.reportedEndpoint(cluster, Optional.of(sameIdOtherAccount)));
            assertEquals(PUBLISHED, EksService.reportedEndpoint(cluster, Optional.of(sameIdOtherRegion)));
        }
        assertEquals(PUBLISHED, EksService.reportedEndpoint(cluster("us-east-1", false, true),
                Optional.of(IN_ITS_VPC)));
    }

    private static Cluster cluster(String region, boolean privateAccess, boolean publicAccess) {
        Cluster cluster = new Cluster();
        cluster.setName("api");
        String partition = region.startsWith("cn-") ? "aws-cn" : "aws";
        cluster.setArn("arn:" + partition + ":eks:" + region + ":000000000000:cluster/api");
        cluster.setEndpoint(PUBLISHED);
        cluster.setNodePrivateIp("10.61.1.10");
        cluster.setIdentity(new ClusterIdentity(new OidcIdentity("https://oidc.eks." + region + ".example/id/" + ID)));
        ResourcesVpcConfig vpc = new ResourcesVpcConfig();
        vpc.setVpcId(VPC);
        vpc.setEndpointPrivateAccess(privateAccess);
        vpc.setEndpointPublicAccess(publicAccess);
        cluster.setResourcesVpcConfig(vpc);
        return cluster;
    }
}
