package io.floci.aws.services.eks;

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
 * A cluster's private endpoint is named after its OIDC issuer's id, as on AWS, and is the endpoint a client is given
 * while public access is off.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class EksPrivateEndpointTest {

    private static final String ID = "0123456789ABCDEF0123456789ABCDEF";
    private static final String PUBLISHED = "https://localhost:6440";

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
    void aClientIsGivenThePrivateEndpointOnlyWhilePublicAccessIsOff() {
        assertEquals("https://" + ID + ".gr7.us-east-1.eks.amazonaws.com",
                EksService.reportedEndpoint(cluster("us-east-1", true, false)));
        assertEquals(PUBLISHED, EksService.reportedEndpoint(cluster("us-east-1", true, true)));
        assertEquals(PUBLISHED, EksService.reportedEndpoint(cluster("us-east-1", false, true)));

        // A node without an address in its VPC answers no private endpoint.
        Cluster outsideItsVpc = cluster("us-east-1", true, false);
        outsideItsVpc.setNodePrivateIp(null);
        assertEquals(PUBLISHED, EksService.reportedEndpoint(outsideItsVpc));

        Cluster unnamed = cluster("us-east-1", true, false);
        unnamed.setIdentity(null);
        assertEquals(PUBLISHED, EksService.reportedEndpoint(unnamed));
        // Not started yet: no endpoint, as for a cluster still CREATING.
        Cluster starting = cluster("us-east-1", true, false);
        starting.setEndpoint(null);
        assertEquals(null, EksService.reportedEndpoint(starting));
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
        vpc.setEndpointPrivateAccess(privateAccess);
        vpc.setEndpointPublicAccess(publicAccess);
        cluster.setResourcesVpcConfig(vpc);
        return cluster;
    }
}
