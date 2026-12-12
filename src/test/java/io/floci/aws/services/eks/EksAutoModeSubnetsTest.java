package io.floci.aws.services.eks;

import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Route;
import io.floci.aws.services.ec2.model.RouteTable;
import io.floci.aws.services.ec2.model.RouteTableAssociation;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.ResourcesVpcConfig;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EksAutoModeSubnetsTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String VPC = "vpc-1";

    @Test
    void untaggedSubnetsUseTheirOwnOrMainRouteTableForTheLoadBalancerScheme() {
        Ec2Service ec2 = mock(Ec2Service.class);
        List<String> ids = List.of("subnet-private-a", "subnet-public-a", "subnet-private-b", "subnet-public-b");
        Cluster cluster = cluster(ids);
        when(ec2.subnetMetadata(REGION, ids)).thenReturn(List.of(
                subnet("subnet-private-a", "us-east-1a"), subnet("subnet-public-a", "us-east-1a"),
                subnet("subnet-private-b", "us-east-1b"), subnet("subnet-public-b", "us-east-1b")));
        RouteTable main = table(null, true, new Route("0.0.0.0/0", "igw-public", "CreateRoute"));
        Route privateA = new Route("0.0.0.0/0", null, "CreateRoute");
        privateA.setNatGatewayId("nat-private");
        RouteTable privateTableA = table("subnet-private-a", false, privateA);
        RouteTable privateTableB = table("subnet-private-b", false,
                new Route("0.0.0.0/0", "igw-removed", "CreateRoute").withState("blackhole"));
        when(ec2.describeRouteTables(ACCOUNT, REGION, List.of(), Map.of("vpc-id", List.of(VPC))))
                .thenReturn(List.of(main, privateTableA, privateTableB));

        assertEquals(List.of("subnet-public-a", "subnet-private-b"),
                EksAutoModeSubnets.forScheme(ec2, cluster, REGION, "internet-facing"));
        assertEquals(List.of("subnet-private-a"),
                EksAutoModeSubnets.forScheme(ec2, cluster, REGION, "internal"));
    }

    @Test
    void roleTagsTakePrecedenceOnlyForTheirScheme() {
        Ec2Service ec2 = mock(Ec2Service.class);
        List<String> ids = List.of("subnet-tagged", "subnet-untagged");
        Cluster cluster = cluster(ids);
        Subnet tagged = subnet("subnet-tagged", "us-east-1a");
        tagged.setTags(List.of(new Tag("kubernetes.io/role/elb", "1")));
        when(ec2.subnetMetadata(REGION, ids)).thenReturn(List.of(tagged, subnet("subnet-untagged", "us-east-1b")));
        when(ec2.describeRouteTables(ACCOUNT, REGION, List.of(), Map.of("vpc-id", List.of(VPC))))
                .thenReturn(List.of(table("subnet-untagged", false)));

        assertEquals(List.of("subnet-tagged"),
                EksAutoModeSubnets.forScheme(ec2, cluster, REGION, "internet-facing"));
        verify(ec2, never()).describeRouteTables(ACCOUNT, REGION, List.of(), Map.of("vpc-id", List.of(VPC)));
        assertEquals(List.of("subnet-untagged"), EksAutoModeSubnets.forScheme(ec2, cluster, REGION, "internal"));
        verify(ec2).describeRouteTables(ACCOUNT, REGION, List.of(), Map.of("vpc-id", List.of(VPC)));
    }

    @Test
    void aSubnetWithoutAnApplicableRouteTableIsNotAssumedPrivate() {
        Ec2Service ec2 = mock(Ec2Service.class);
        List<String> ids = List.of("subnet-private", "subnet-unknown");
        Cluster cluster = cluster(ids);
        when(ec2.subnetMetadata(REGION, ids)).thenReturn(List.of(
                subnet("subnet-private", "us-east-1a"), subnet("subnet-unknown", "us-east-1b")));
        when(ec2.describeRouteTables(ACCOUNT, REGION, List.of(), Map.of("vpc-id", List.of(VPC))))
                .thenReturn(List.of(table("subnet-private", false)));

        assertEquals(List.of("subnet-private"), EksAutoModeSubnets.forScheme(ec2, cluster, REGION, "internal"));
    }

    @Test
    void routeTableLookupIgnoresAssociationsFromAnotherVpc() {
        Ec2Service ec2 = mock(Ec2Service.class);
        List<String> ids = List.of("subnet-public");
        Cluster cluster = cluster(ids);
        when(ec2.subnetMetadata(REGION, ids)).thenReturn(List.of(subnet("subnet-public", "us-east-1a")));
        RouteTable otherVpc = table("subnet-public", false);
        otherVpc.setVpcId("vpc-other");
        RouteTable main = table(null, true, new Route("0.0.0.0/0", "igw-public", "CreateRoute"));
        when(ec2.describeRouteTables(ACCOUNT, REGION, List.of(), Map.of("vpc-id", List.of(VPC))))
                .thenReturn(List.of(otherVpc, main));

        assertEquals(ids, EksAutoModeSubnets.forScheme(ec2, cluster, REGION, "internet-facing"));
    }

    private static Cluster cluster(List<String> subnetIds) {
        Cluster cluster = new Cluster();
        cluster.setArn("arn:aws:eks:" + REGION + ":" + ACCOUNT + ":cluster/prod");
        ResourcesVpcConfig vpc = new ResourcesVpcConfig();
        vpc.setVpcId(VPC);
        vpc.setSubnetIds(subnetIds);
        cluster.setResourcesVpcConfig(vpc);
        return cluster;
    }

    private static Subnet subnet(String id, String zone) {
        Subnet subnet = new Subnet();
        subnet.setSubnetId(id);
        subnet.setAvailabilityZone(zone);
        return subnet;
    }

    private static RouteTable table(String subnetId, boolean main, Route... routes) {
        RouteTable table = new RouteTable();
        table.setVpcId(VPC);
        table.setRoutes(List.of(routes));
        RouteTableAssociation association = new RouteTableAssociation();
        association.setSubnetId(subnetId);
        association.setMain(main);
        table.setAssociations(List.of(association));
        return table;
    }
}
