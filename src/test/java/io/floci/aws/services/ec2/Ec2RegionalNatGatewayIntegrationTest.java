package io.floci.aws.services.ec2;

import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.Ec2Requests.ec2;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A regional NAT gateway belongs to its VPC, not to a subnet: it has an Elastic IP per Availability
 * Zone and a route table of its own.
 */
@QuarkusTest
class Ec2RegionalNatGatewayIntegrationTest {

    private static final String ACCOUNT_ID = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String ZONE_A = "us-east-1a";
    private static final String ZONE_B = "us-east-1b";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void anAutomaticGatewayServesTheZonesOfTheVpcsSubnetsAndFollowsThem() {
        Network network = network();
        String first = subnet(network, 1, ZONE_A);

        XmlPath created = nat(Map.of("VpcId", network.vpcId(), "AvailabilityMode", "regional"));
        String natId = created.getString("natGatewayId");
        XmlPath described = describe(natId);
        for (XmlPath read : List.of(created, described)) {
            assertEquals("regional", read.getString("availabilityMode"));
            assertEquals("public", read.getString("connectivityType"));
            assertEquals("available", read.getString("state"));
            assertEquals("enabled", read.getString("autoProvisionZones"));
            assertEquals("enabled", read.getString("autoScalingIps"));
            assertEquals(network.vpcId(), read.getString("vpcId"));
            assertEquals("", read.getString("subnetId"));
            assertTrue(read.getString("routeTableId").startsWith("rtb-"));
            assertEquals(List.of(ZONE_A), zones(read));
        }
        String firstEip = described.getString("natGatewayAddressSet.item[0].allocationId");
        assertTrue(described.getString("natGatewayAddressSet.item[0].availabilityZoneId").startsWith("use1-az"));
        assertTrue(described.getString("natGatewayAddressSet.item[0].associationId").startsWith("eipassoc-"));

        // A second subnet in a zone it serves changes nothing; one in another zone adds that zone.
        subnet(network, 2, ZONE_A);
        assertEquals(List.of(firstEip), describe(natId).getList("natGatewayAddressSet.item.allocationId"));
        String other = subnet(network, 3, ZONE_B);
        described = describe(natId);
        assertEquals(List.of(ZONE_A, ZONE_B), zones(described));
        assertEquals(firstEip, described.getString("natGatewayAddressSet.item[0].allocationId"));
        String secondEip = described.getString("natGatewayAddressSet.item[1].allocationId");
        XmlPath address = call("DescribeAddresses", Map.of("AllocationId.1", secondEip));
        assertEquals("rnat", address.getString("DescribeAddressesResponse.addressesSet.item.serviceManaged"));
        assertEquals(described.getString("natGatewayAddressSet.item[1].publicIp"),
                address.getString("DescribeAddressesResponse.addressesSet.item.publicIp"));
        refused("ReleaseAddress", Map.of("AllocationId", secondEip), "InvalidIPAddress.InUse");

        // The gateway sits in none of the subnets, so they can go, and it leaves a zone with its last one.
        call("DeleteSubnet", Map.of("SubnetId", other));
        assertEquals(List.of(ZONE_A), zones(describe(natId)));
        assertAddressGone(secondEip);
        call("DeleteSubnet", Map.of("SubnetId", first));
        assertEquals(List.of(firstEip), describe(natId).getList("natGatewayAddressSet.item.allocationId"));

        call("DeleteNatGateway", Map.of("NatGatewayId", natId));
        assertAddressGone(firstEip);
    }

    @Test
    void aManualGatewayHoldsTheElasticIpsItWasGivenPerZone() {
        Network network = network();
        subnet(network, 1, ZONE_A);
        String first = allocate();
        String second = allocate();
        String third = allocate();
        String zoneIdOfB = call("DescribeAvailabilityZones", Map.of("ZoneName.1", ZONE_B))
                .getString("DescribeAvailabilityZonesResponse.availabilityZoneInfo.item.zoneId");

        String natId = nat(Map.of("VpcId", network.vpcId(), "AvailabilityMode", "regional",
                "AvailabilityZoneAddress.1.AvailabilityZone", ZONE_A,
                "AvailabilityZoneAddress.1.AllocationId.1", first,
                "AvailabilityZoneAddress.1.AllocationId.2", second,
                "AvailabilityZoneAddress.2.AvailabilityZoneId", zoneIdOfB,
                "AvailabilityZoneAddress.2.AllocationId.1", third)).getString("natGatewayId");

        XmlPath described = describe(natId);
        assertEquals("disabled", described.getString("autoProvisionZones"));
        assertEquals("disabled", described.getString("autoScalingIps"));
        assertEquals(List.of(ZONE_A, ZONE_A, ZONE_B), zones(described));
        assertEquals(List.of(first, second, third), described.getList("natGatewayAddressSet.item.allocationId"));

        subnet(network, 2, "us-east-1c");
        assertEquals(3, zones(describe(natId)).size(), "a manual gateway does not follow the subnets");
        refused("ReleaseAddress", Map.of("AllocationId", third), "InvalidIPAddress.InUse");

        // As for a zonal gateway, an Elastic IP in use makes a failed gateway that holds nothing.
        XmlPath failed = nat(Map.of("VpcId", network.vpcId(), "AvailabilityMode", "regional",
                "AvailabilityZoneAddress.1.AvailabilityZone", ZONE_A,
                "AvailabilityZoneAddress.1.AllocationId.1", first));
        assertEquals("failed", failed.getString("state"));
        assertEquals("Resource.AlreadyAssociated", failed.getString("failureCode"));
        assertEquals("", failed.getString("routeTableId"));

        // The caller's own Elastic IPs stay allocated when the gateway goes.
        call("DeleteNatGateway", Map.of("NatGatewayId", natId));
        call("ReleaseAddress", Map.of("AllocationId", third));
    }

    @Test
    void theGatewaysRouteTableLeadsToTheInternetGatewayAndLivesAsLongAsTheGateway() {
        Network network = network();
        String subnetId = subnet(network, 1, ZONE_A);
        XmlPath gateway = nat(Map.of("VpcId", network.vpcId(), "AvailabilityMode", "regional"));
        String natId = gateway.getString("natGatewayId");
        String tableId = gateway.getString("routeTableId");

        String table = "DescribeRouteTablesResponse.routeTableSet.item.";
        XmlPath described = call("DescribeRouteTables", Map.of("RouteTableId.1", tableId));
        assertEquals(network.vpcId(), described.getString(table + "vpcId"));
        assertEquals(List.of("local", network.internetGatewayId()), described.getList(table + "routeSet.item.gatewayId"));
        assertEquals("0.0.0.0/0", described.getString(table + "routeSet.item[1].destinationCidrBlock"));
        assertEquals("active", described.getString(table + "routeSet.item[1].state"));

        // Routes can be added to it, but it takes no subnet and cannot be deleted on its own.
        call("CreateRoute", Map.of("RouteTableId", tableId, "DestinationCidrBlock", "10.0.0.0/8",
                "GatewayId", network.internetGatewayId()));
        refused("AssociateRouteTable", Map.of("RouteTableId", tableId, "SubnetId", subnetId), "InvalidParameterValue");
        refused("DeleteRouteTable", Map.of("RouteTableId", tableId), "DependencyViolation");

        // Private subnets of every zone route to the one gateway id.
        String privateTable = call("CreateRouteTable", Map.of("VpcId", network.vpcId()))
                .getString("CreateRouteTableResponse.routeTable.routeTableId");
        deleteAfterwards("DeleteRouteTable", "RouteTableId", privateTable);
        call("CreateRoute", Map.of("RouteTableId", privateTable, "DestinationCidrBlock", "0.0.0.0/0",
                "NatGatewayId", natId));
        call("DeleteNatGateway", Map.of("NatGatewayId", natId));
        assertEquals("", call("DescribeRouteTables", Map.of("Filter.1.Name", "route-table-id",
                "Filter.1.Value.1", tableId)).getString("DescribeRouteTablesResponse.routeTableSet"));
        assertEquals("blackhole", call("DescribeRouteTables", Map.of("RouteTableId.1", privateTable))
                .getString(table + "routeSet.item[1].state"));
    }

    @Test
    void theVpcCannotBeDeletedWhileTheGatewayExists() {
        Network network = network();
        String natId = nat(Map.of("VpcId", network.vpcId(), "AvailabilityMode", "regional")).getString("natGatewayId");
        call("DetachInternetGateway", Map.of("VpcId", network.vpcId(),
                "InternetGatewayId", network.internetGatewayId()));

        refused("DeleteVpc", Map.of("VpcId", network.vpcId()), "DependencyViolation");
        call("DeleteNatGateway", Map.of("NatGatewayId", natId));
        call("DeleteVpc", Map.of("VpcId", network.vpcId()));
    }

    @Test
    void aVpcWithoutAnInternetGatewayGetsAFailedGateway() {
        String vpcId = vpc();
        XmlPath failed = nat(Map.of("VpcId", vpcId, "AvailabilityMode", "regional"));

        assertEquals("failed", failed.getString("state"));
        assertEquals("Gateway.NotAttached", failed.getString("failureCode"));
        assertEquals("Network " + vpcId + " has no Internet gateway attached", failed.getString("failureMessage"));
        call("DeleteVpc", Map.of("VpcId", vpcId));
    }

    @Test
    void aDryRunCreatesNothingAndDoesNotReportWhatWouldFailTheGateway() {
        String vpcId = vpc();

        assertEquals("DryRunOperation", send("CreateNatGateway",
                Map.of("VpcId", vpcId, "AvailabilityMode", "regional", "DryRun", "true"))
                .then().statusCode(412).extract().xmlPath().getString("Response.Errors.Error.Code"));

        assertEquals("", call("DescribeNatGateways", Map.of("Filter.1.Name", "vpc-id", "Filter.1.Value.1", vpcId))
                .getString("DescribeNatGatewaysResponse.natGatewaySet"));
    }

    @Test
    void aRepeatedClientTokenReturnsTheFirstGateway() {
        Network network = network();
        Map<String, String> request = Map.of("VpcId", network.vpcId(), "AvailabilityMode", "regional",
                "ClientToken", "regional-" + network.vpcId());
        String natId = nat(request).getString("natGatewayId");
        assertEquals(natId, nat(request).getString("natGatewayId"));

        refused("CreateNatGateway", Map.of("VpcId", network().vpcId(), "AvailabilityMode", "regional",
                "ClientToken", "regional-" + network.vpcId()), "IdempotentParameterMismatch");
        call("DeleteNatGateway", Map.of("NatGatewayId", natId));
        assertNotEquals(natId, nat(request).getString("natGatewayId"));
    }

    @Test
    void whatARegionalGatewayCannotTakeIsRefused() {
        Network network = network();
        String subnetId = subnet(network, 1, ZONE_A);
        String eip = allocate();
        Map<Map<String, String>, String> refusals = Map.of(
                Map.of("SubnetId", subnetId), "InvalidParameterCombination",
                Map.of("AllocationId", eip), "InvalidParameterCombination",
                Map.of("PrivateIpAddress", "10.97.1.50"), "InvalidParameterCombination",
                Map.of("SecondaryAllocationId.1", eip), "InvalidParameterCombination",
                Map.of("ConnectivityType", "private"), "InvalidParameterCombination",
                Map.of("AvailabilityZoneAddress.1.AllocationId.1", eip), "MissingParameter",
                Map.of("AvailabilityZoneAddress.1.AvailabilityZone", ZONE_A), "MissingParameter",
                Map.of("AvailabilityZoneAddress.1.AvailabilityZone", "us-east-1z",
                        "AvailabilityZoneAddress.1.AllocationId.1", eip), "InvalidParameterValue",
                Map.of("AvailabilityZoneAddress.1.AvailabilityZone", ZONE_A,
                        "AvailabilityZoneAddress.1.AllocationId.1", eip,
                        "AvailabilityZoneAddress.2.AvailabilityZone", ZONE_B,
                        "AvailabilityZoneAddress.2.AllocationId.1", eip), "InvalidParameterValue",
                Map.of("AvailabilityZoneAddress.1.AvailabilityZone", ZONE_A,
                        "AvailabilityZoneAddress.1.AllocationId.1", "eipalloc-0123456789abcdef0"),
                "InvalidAllocationID.NotFound");
        refusals.forEach((extra, code) -> {
            Map<String, String> request = new HashMap<>(extra);
            request.put("VpcId", network.vpcId());
            request.put("AvailabilityMode", "regional");
            refused("CreateNatGateway", request, code);
            request.put("DryRun", "true");
            refused("CreateNatGateway", request, code);
        });
        refused("CreateNatGateway", Map.of("AvailabilityMode", "regional"), "MissingParameter");
        assertEquals("", call("DescribeNatGateways", Map.of("Filter.1.Name", "vpc-id",
                "Filter.1.Value.1", network.vpcId())).getString("DescribeNatGatewaysResponse.natGatewaySet"));
    }

    private record Network(String vpcId, String internetGatewayId) {}

    private Network network() {
        String vpcId = vpc();
        String igwId = call("CreateInternetGateway", Map.of())
                .getString("CreateInternetGatewayResponse.internetGateway.internetGatewayId");
        deleteAfterwards("DeleteInternetGateway", "InternetGatewayId", igwId);
        call("AttachInternetGateway", Map.of("VpcId", vpcId, "InternetGatewayId", igwId));
        cleanup.register(() -> send("DetachInternetGateway", Map.of("VpcId", vpcId, "InternetGatewayId", igwId)));
        return new Network(vpcId, igwId);
    }

    private String vpc() {
        String vpcId = call("CreateVpc", Map.of("CidrBlock", "10.97.0.0/16")).getString("CreateVpcResponse.vpc.vpcId");
        deleteAfterwards("DeleteVpc", "VpcId", vpcId);
        return vpcId;
    }

    private String subnet(Network network, int index, String zone) {
        String subnetId = call("CreateSubnet", Map.of("VpcId", network.vpcId(), "CidrBlock", "10.97." + index + ".0/24",
                "AvailabilityZone", zone)).getString("CreateSubnetResponse.subnet.subnetId");
        deleteAfterwards("DeleteSubnet", "SubnetId", subnetId);
        return subnetId;
    }

    private String allocate() {
        String allocationId = call("AllocateAddress", Map.of("Domain", "vpc"))
                .getString("AllocateAddressResponse.allocationId");
        deleteAfterwards("ReleaseAddress", "AllocationId", allocationId);
        return allocationId;
    }

    private XmlPath nat(Map<String, String> params) {
        XmlPath created = call("CreateNatGateway", params).setRootPath("CreateNatGatewayResponse.natGateway");
        deleteAfterwards("DeleteNatGateway", "NatGatewayId", created.getString("natGatewayId"));
        return created;
    }

    /** Deletes the resource after the test, which may have deleted it already. */
    private void deleteAfterwards(String action, String parameter, String id) {
        cleanup.register(() -> send(action, Map.of(parameter, id)));
    }

    private static XmlPath describe(String natGatewayId) {
        return call("DescribeNatGateways", Map.of("NatGatewayId.1", natGatewayId))
                .setRootPath("DescribeNatGatewaysResponse.natGatewaySet.item");
    }

    private static List<String> zones(XmlPath natGateway) {
        return natGateway.getList("natGatewayAddressSet.item.availabilityZone");
    }

    private static void assertAddressGone(String allocationId) {
        assertEquals("", call("DescribeAddresses", Map.of("Filter.1.Name", "allocation-id",
                "Filter.1.Value.1", allocationId)).getString("DescribeAddressesResponse.addressesSet"));
    }

    private static Response send(String action, Map<String, String> params) {
        return ec2(action, ACCOUNT_ID, REGION).formParams(params).post("/");
    }

    private static XmlPath call(String action, Map<String, String> params) {
        return send(action, params)
                .then().log().ifValidationFails().statusCode(200).extract().xmlPath();
    }

    private static void refused(String action, Map<String, String> params, String code) {
        String answer = send(action, params)
                .then().statusCode(400).extract().xmlPath().getString("Response.Errors.Error.Code");
        assertEquals(code, answer, action + " " + params);
    }
}
