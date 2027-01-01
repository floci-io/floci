package io.floci.aws.services.ec2;

import io.floci.aws.testing.ClassFixturePort;
import io.floci.aws.testing.QueryRequests;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.net.URI;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static io.floci.aws.services.ec2.Ec2QueryCalls.body;
import static io.floci.aws.services.ec2.Ec2QueryCalls.ec2;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * DryRun on the VPC, subnet, internet gateway, route table and security group rule calls is answered with
 * DryRunOperation and HTTP 412 once the request has passed the checks the real call makes, and changes nothing;
 * a dry run the real call would refuse keeps that call's error. DeleteVpc, DeleteSubnet, AttachInternetGateway,
 * DeleteInternetGateway, DeleteRoute, RevokeSecurityGroupEgress, the Elastic IP, network interface and egress-only
 * internet gateway calls, DeleteNatGateway, DeleteVpcEndpoints, CreateVpcPeeringConnection and
 * ModifyVpcPeeringConnectionOptions answer it before any resource is looked up, as AWS does for them, so a request the
 * real call refuses for its resources is answered with DryRunOperation too; RevokeSecurityGroupIngress looks up only
 * its group, and CreateNatGateway only its subnet and Elastic IPs.
 *
 * <p>No case changes the network, so every case shares one, built once for the class.
 */
@QuarkusTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class Ec2VpcDryRunIntegrationTest {

    /** The class works in an account of its own, so the describe calls list only the fixture's resources. */
    private static final String ACCOUNT = "726300000001";
    private static final String MISSING_VPC = "vpc-0123456789abcdef0";
    private static final String MISSING_GATEWAY = "igw-0123456789abcdef0";
    private static final String MISSING_TABLE = "rtb-0123456789abcdef0";
    private static final String MISSING_GROUP = "sg-0123456789abcdef0";
    private static final String MISSING_RULE = "sgr-0123456789abcdef0";
    private static final String MISSING_ALLOCATION = "eipalloc-0123456789abcdef0";
    private static final String MISSING_INTERFACE = "eni-0123456789abcdef0";
    private static final String MISSING_INSTANCE = "i-0123456789abcdef0";
    private static final String MISSING_SUBNET = "subnet-0123456789abcdef0";
    private static final String MISSING_ENDPOINT = "vpce-0123456789abcdef0";
    private static final String MISSING_PEERING = "pcx-0123456789abcdef0";
    private static final String S3_SERVICE = "com.amazonaws.us-east-1.s3";
    /** A flow log of the first VPC to an S3 bucket. */
    private static final String FLOW_LOG = "ResourceType=VPC ResourceId.1={vpc} TrafficType=ALL LogDestinationType=s3"
            + " LogDestination=arn:aws:s3:::dry-run-flow-logs";
    /** A tag on create in a TagSpecification member for {@code %s}, the resource type. */
    private static final String TAG = "TagSpecification.1.ResourceType=%s TagSpecification.1.Tag.1.Key=team"
            + " TagSpecification.1.Tag.1.Value=dry-run";
    /** One TCP port from 10.0.0.0/8, in an IpPermissions member; each request below gives the port it adds. */
    private static final String PERMISSION = "IpPermissions.1.IpProtocol=tcp IpPermissions.1.FromPort=%1$d"
            + " IpPermissions.1.ToPort=%1$d IpPermissions.1.IpRanges.1.CidrIp=10.0.0.0/8";

    /** The fixture's ids by the names the requests below give them in braces, such as {vpc}. */
    private static final Map<String, String> IDS = new HashMap<>();

    /** RestAssured's port before {@link ClassFixturePort#pin}, put back once the class is done. */
    private static int previousPort;

    @TestHTTPResource("/")
    URI baseUri;

    /**
     * A VPC with two subnets, one holding a network interface; an internet gateway attached to it; a route
     * table routing 0.0.0.0/0 to the gateway and associated with the occupied subnet, and a second one with
     * neither. Beside them, an empty VPC and a gateway attached to nothing. In the first VPC, a security group
     * allowing port 22 in and port 443 out, from and to 10.0.0.0/8, and in the occupied subnet an instance with
     * a second network interface attached at index 1. An Elastic IP associated with the instance, and one
     * associated with nothing. On the first VPC, an egress-only internet gateway, and in the occupied subnet a
     * private NAT gateway. A gateway endpoint for S3 on the first VPC's table, and a peering connection from the
     * first VPC to the empty one, waiting for acceptance.
     */
    @BeforeAll
    void buildTheNetwork() {
        previousPort = ClassFixturePort.pin(baseUri);
        IDS.clear();
        IDS.put("vpc", create("CreateVpc", "vpc.vpcId", "CidrBlock", "10.0.0.0/16"));
        IDS.put("emptyVpc", create("CreateVpc", "vpc.vpcId", "CidrBlock", "10.1.0.0/16"));
        IDS.put("subnet", create("CreateSubnet", "subnet.subnetId", "VpcId", IDS.get("vpc"),
                "CidrBlock", "10.0.1.0/24"));
        IDS.put("freeSubnet", create("CreateSubnet", "subnet.subnetId", "VpcId", IDS.get("vpc"),
                "CidrBlock", "10.0.2.0/24"));
        IDS.put("networkInterface", create("CreateNetworkInterface", "networkInterface.networkInterfaceId",
                "SubnetId", IDS.get("subnet")));
        IDS.put("gateway", create("CreateInternetGateway", "internetGateway.internetGatewayId"));
        IDS.put("spareGateway", create("CreateInternetGateway", "internetGateway.internetGatewayId"));
        ec2(ACCOUNT, "AttachInternetGateway", "InternetGatewayId", IDS.get("gateway"), "VpcId", IDS.get("vpc"));
        IDS.put("table", create("CreateRouteTable", "routeTable.routeTableId", "VpcId", IDS.get("vpc")));
        IDS.put("spareTable", create("CreateRouteTable", "routeTable.routeTableId", "VpcId", IDS.get("vpc")));
        ec2(ACCOUNT, "CreateRoute", "RouteTableId", IDS.get("table"), "DestinationCidrBlock", "0.0.0.0/0",
                "GatewayId", IDS.get("gateway"));
        IDS.put("association", create("AssociateRouteTable", "associationId", "RouteTableId", IDS.get("table"),
                "SubnetId", IDS.get("subnet")));
        IDS.put("group", create("CreateSecurityGroup", "groupId", "GroupName", "dry-run",
                "GroupDescription", "dry run", "VpcId", IDS.get("vpc")));
        IDS.put("ingressRule", authorize("AuthorizeSecurityGroupIngress", 22));
        IDS.put("egressRule", authorize("AuthorizeSecurityGroupEgress", 443));
        IDS.put("instance", create("RunInstances", "instancesSet.item.instanceId", "ImageId", "ami-0abcdef1234567890",
                "InstanceType", "t3.micro", "MinCount", "1", "MaxCount", "1", "SubnetId", IDS.get("subnet")));
        await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(100)).untilAsserted(() ->
                assertEquals("running", ec2(ACCOUNT, "DescribeInstances", "InstanceId.1", IDS.get("instance"))
                        .getString("DescribeInstancesResponse.reservationSet.item.instancesSet.item.instanceState.name")));
        IDS.put("attachedInterface", create("CreateNetworkInterface", "networkInterface.networkInterfaceId",
                "SubnetId", IDS.get("subnet")));
        IDS.put("attachment", create("AttachNetworkInterface", "attachmentId",
                "NetworkInterfaceId", IDS.get("attachedInterface"), "InstanceId", IDS.get("instance"),
                "DeviceIndex", "1"));
        IDS.put("address", create("AllocateAddress", "allocationId", "Domain", "vpc"));
        IDS.put("associatedAddress", create("AllocateAddress", "allocationId", "Domain", "vpc"));
        IDS.put("addressAssociation", create("AssociateAddress", "associationId",
                "AllocationId", IDS.get("associatedAddress"), "InstanceId", IDS.get("instance")));
        IDS.put("egressOnlyGateway", create("CreateEgressOnlyInternetGateway",
                "egressOnlyInternetGateway.egressOnlyInternetGatewayId", "VpcId", IDS.get("vpc")));
        IDS.put("natGateway", create("CreateNatGateway", "natGateway.natGatewayId", "SubnetId", IDS.get("subnet"),
                "ConnectivityType", "private"));
        IDS.put("endpoint", create("CreateVpcEndpoint", "vpcEndpoint.vpcEndpointId", "VpcId", IDS.get("vpc"),
                "ServiceName", S3_SERVICE, "RouteTableId.1", IDS.get("table")));
        IDS.put("peering", create("CreateVpcPeeringConnection", "vpcPeeringConnection.vpcPeeringConnectionId",
                "VpcId", IDS.get("vpc"), "PeerVpcId", IDS.get("emptyVpc")));
    }

    @AfterAll
    void deleteTheNetwork() {
        try {
            ec2(ACCOUNT, "DeleteVpcPeeringConnection", "VpcPeeringConnectionId", IDS.get("peering"));
            ec2(ACCOUNT, "DeleteVpcEndpoints", "VpcEndpointId.1", IDS.get("endpoint"));
            ec2(ACCOUNT, "DeleteNatGateway", "NatGatewayId", IDS.get("natGateway"));
            ec2(ACCOUNT, "DeleteEgressOnlyInternetGateway", "EgressOnlyInternetGatewayId",
                    IDS.get("egressOnlyGateway"));
            ec2(ACCOUNT, "DisassociateAddress", "AssociationId", IDS.get("addressAssociation"));
            ec2(ACCOUNT, "ReleaseAddress", "AllocationId", IDS.get("associatedAddress"));
            ec2(ACCOUNT, "ReleaseAddress", "AllocationId", IDS.get("address"));
            ec2(ACCOUNT, "DetachNetworkInterface", "AttachmentId", IDS.get("attachment"));
            ec2(ACCOUNT, "DeleteNetworkInterface", "NetworkInterfaceId", IDS.get("attachedInterface"));
            ec2(ACCOUNT, "TerminateInstances", "InstanceId.1", IDS.get("instance"));
            ec2(ACCOUNT, "DeleteSecurityGroup", "GroupId", IDS.get("group"));
            ec2(ACCOUNT, "DisassociateRouteTable", "AssociationId", IDS.get("association"));
            ec2(ACCOUNT, "DeleteRouteTable", "RouteTableId", IDS.get("table"));
            ec2(ACCOUNT, "DeleteRouteTable", "RouteTableId", IDS.get("spareTable"));
            ec2(ACCOUNT, "DetachInternetGateway", "InternetGatewayId", IDS.get("gateway"), "VpcId", IDS.get("vpc"));
            ec2(ACCOUNT, "DeleteInternetGateway", "InternetGatewayId", IDS.get("gateway"));
            ec2(ACCOUNT, "DeleteInternetGateway", "InternetGatewayId", IDS.get("spareGateway"));
            ec2(ACCOUNT, "DeleteNetworkInterface", "NetworkInterfaceId", IDS.get("networkInterface"));
            ec2(ACCOUNT, "DeleteSubnet", "SubnetId", IDS.get("subnet"));
            ec2(ACCOUNT, "DeleteSubnet", "SubnetId", IDS.get("freeSubnet"));
            ec2(ACCOUNT, "DeleteVpc", "VpcId", IDS.get("vpc"));
            ec2(ACCOUNT, "DeleteVpc", "VpcId", IDS.get("emptyVpc"));
        } finally {
            ClassFixturePort.restore(previousPort);
        }
    }

    /** A request each call's real call accepts in the fixture. */
    static Stream<String[]> acceptedRequests() {
        return Stream.of(
                new String[] {"DeleteVpc", "VpcId={emptyVpc}"},
                new String[] {"CreateDefaultVpc", ""},
                new String[] {"DeleteSubnet", "SubnetId={freeSubnet}"},
                new String[] {"CreateInternetGateway", ""},
                new String[] {"AttachInternetGateway", "InternetGatewayId={spareGateway} VpcId={emptyVpc}"},
                new String[] {"DetachInternetGateway", "InternetGatewayId={gateway} VpcId={vpc}"},
                new String[] {"DeleteInternetGateway", "InternetGatewayId={spareGateway}"},
                new String[] {"CreateRouteTable", "VpcId={vpc}"},
                new String[] {"DeleteRouteTable", "RouteTableId={spareTable}"},
                new String[] {"AssociateRouteTable", "RouteTableId={spareTable} SubnetId={freeSubnet}"},
                new String[] {"DisassociateRouteTable", "AssociationId={association}"},
                new String[] {"DeleteRoute", "RouteTableId={table} DestinationCidrBlock=0.0.0.0/0"},
                new String[] {"AuthorizeSecurityGroupIngress", "GroupId={group} " + PERMISSION.formatted(8080)},
                new String[] {"AuthorizeSecurityGroupEgress", "GroupId={group} " + PERMISSION.formatted(8443)},
                new String[] {"RevokeSecurityGroupIngress", "GroupId={group} " + PERMISSION.formatted(22)},
                new String[] {"RevokeSecurityGroupIngress", "GroupId={group} SecurityGroupRuleId.1={ingressRule}"},
                new String[] {"RevokeSecurityGroupEgress", "GroupId={group} " + PERMISSION.formatted(443)},
                new String[] {"RevokeSecurityGroupEgress", "GroupId={group} SecurityGroupRuleId.1={egressRule}"},
                new String[] {"ModifySecurityGroupRules", "GroupId={group}"
                        + " SecurityGroupRule.1.SecurityGroupRuleId={ingressRule}"
                        + " SecurityGroupRule.1.SecurityGroupRule.Description=changed"},
                new String[] {"UpdateSecurityGroupRuleDescriptionsIngress", "GroupId={group} "
                        + PERMISSION.formatted(22) + " IpPermissions.1.IpRanges.1.Description=changed"},
                new String[] {"UpdateSecurityGroupRuleDescriptionsEgress", "GroupId={group} "
                        + PERMISSION.formatted(443) + " IpPermissions.1.IpRanges.1.Description=changed"},
                new String[] {"AllocateAddress", "Domain=vpc"},
                new String[] {"AllocateAddress", "Domain=vpc " + TAG.formatted("elastic-ip")},
                new String[] {"AssociateAddress", "AllocationId={address} InstanceId={instance}"},
                new String[] {"AssociateAddress", "AllocationId={address} NetworkInterfaceId={networkInterface}"},
                new String[] {"AssociateAddress", "AllocationId={associatedAddress} InstanceId={instance}"},
                new String[] {"ReleaseAddress", "AllocationId={address}"},
                new String[] {"CreateNetworkInterface", "SubnetId={freeSubnet}"},
                new String[] {"CreateNetworkInterface", "SubnetId={freeSubnet} PrivateIpAddress=10.0.2.50 "
                        + TAG.formatted("network-interface")},
                new String[] {"DeleteNetworkInterface", "NetworkInterfaceId={networkInterface}"},
                new String[] {"AttachNetworkInterface", "NetworkInterfaceId={networkInterface} InstanceId={instance}"
                        + " DeviceIndex=2"},
                new String[] {"DetachNetworkInterface", "AttachmentId={attachment}"},
                new String[] {"CreateEgressOnlyInternetGateway", "VpcId={vpc}"},
                new String[] {"CreateEgressOnlyInternetGateway", "VpcId={emptyVpc} "
                        + TAG.formatted("egress-only-internet-gateway")},
                new String[] {"DeleteEgressOnlyInternetGateway", "EgressOnlyInternetGatewayId={egressOnlyGateway}"},
                new String[] {"CreateNatGateway", "SubnetId={freeSubnet} ConnectivityType=private"},
                new String[] {"CreateNatGateway", "SubnetId={freeSubnet} AllocationId={address} "
                        + TAG.formatted("natgateway")},
                new String[] {"CreateNatGateway", "VpcId={vpc} AvailabilityMode=regional"},
                new String[] {"DeleteNatGateway", "NatGatewayId={natGateway}"},
                new String[] {"CreateFlowLogs", FLOW_LOG},
                new String[] {"CreateFlowLogs", FLOW_LOG + " " + TAG.formatted("vpc-flow-log")},
                new String[] {"CreateVpcEndpoint", "VpcId={vpc} ServiceName=" + S3_SERVICE + " RouteTableId.1={spareTable}"
                        + " " + TAG.formatted("vpc-endpoint")},
                new String[] {"ModifyVpcEndpoint", "VpcEndpointId={endpoint} AddRouteTableId.1={spareTable}"},
                new String[] {"DeleteVpcEndpoints", "VpcEndpointId.1={endpoint}"},
                new String[] {"CreateVpcPeeringConnection", "VpcId={vpc} PeerVpcId={emptyVpc} "
                        + TAG.formatted("vpc-peering-connection")},
                new String[] {"AcceptVpcPeeringConnection", "VpcPeeringConnectionId={peering}"},
                new String[] {"ModifyVpcPeeringConnectionOptions", "VpcPeeringConnectionId={peering}"
                        + " RequesterPeeringConnectionOptions.AllowDnsResolutionFromRemoteVpc=true"},
                new String[] {"DeleteVpcPeeringConnection", "VpcPeeringConnectionId={peering}"});
    }

    @ParameterizedTest
    @MethodSource("acceptedRequests")
    void aDryRunIsAnsweredWithDryRunOperationAndChangesNothing(String action, String params) {
        String before = snapshot();

        request(action, params(params)).formParam("DryRun", "true").post("/").then()
                .statusCode(412)
                .body("Response.Errors.Error.Code", equalTo("DryRunOperation"))
                .body("Response.Errors.Error.Message",
                        equalTo("Request would have succeeded, but DryRun flag is set."));

        assertEquals(before, snapshot());
    }

    @ParameterizedTest
    @MethodSource("acceptedRequests")
    void aDryRunValueThatIsNotABooleanIsRefused(String action, String params) {
        String before = snapshot();

        request(action, params(params)).formParam("DryRun", "maybe").post("/").then()
                .statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("InvalidParameterValue"))
                .body("Response.Errors.Error.Message", equalTo("DryRun is not a valid boolean."));

        assertEquals(before, snapshot());
    }

    /** The real call refuses each of these; its dry run keeps the same error, and neither changes anything. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "CreateInternetGateway | TagSpecification.1.ResourceType=internet-gateway"
                    + " TagSpecification.1.Tag.1.Key=aws:dry-run | InvalidParameterValue",
            "DetachInternetGateway | InternetGatewayId=" + MISSING_GATEWAY + " VpcId={vpc}"
                    + " | InvalidInternetGatewayID.NotFound",
            "CreateRouteTable | VpcId=" + MISSING_VPC + " | InvalidVpcID.NotFound",
            "DeleteRouteTable | RouteTableId=" + MISSING_TABLE + " | InvalidRouteTableID.NotFound",
            "AssociateRouteTable | RouteTableId=" + MISSING_TABLE + " SubnetId={freeSubnet}"
                    + " | InvalidRouteTableID.NotFound",
            "DeleteRoute | RouteTableId={table} | MissingParameter",
            "AuthorizeSecurityGroupIngress | GroupId=" + MISSING_GROUP + " IpPermissions.1.IpProtocol=-1"
                    + " | InvalidGroup.NotFound",
            "AuthorizeSecurityGroupIngress | GroupId={group} IpPermissions.1.IpProtocol=-1"
                    + " IpPermissions.1.PrefixListIds.1.PrefixListId=pl-0123456789abcdef0"
                    + " | InvalidPrefixListID.NotFound",
            "AuthorizeSecurityGroupIngress | GroupId={group} IpPermissions.1.IpProtocol=-1"
                    + " TagSpecification.1.ResourceType=security-group-rule TagSpecification.1.Tag.1.Key=aws:dry-run"
                    + " | InvalidParameter",
            "AuthorizeSecurityGroupEgress | GroupId=" + MISSING_GROUP + " IpPermissions.1.IpProtocol=-1"
                    + " | InvalidGroup.NotFound",
            "RevokeSecurityGroupIngress | GroupId=" + MISSING_GROUP + " IpPermissions.1.IpProtocol=-1"
                    + " | InvalidGroup.NotFound",
            "ModifySecurityGroupRules | GroupId=" + MISSING_GROUP + " SecurityGroupRule.1.SecurityGroupRuleId="
                    + MISSING_RULE + " | InvalidGroup.NotFound",
            "ModifySecurityGroupRules | GroupId={group} SecurityGroupRule.1.SecurityGroupRuleId=" + MISSING_RULE
                    + " SecurityGroupRule.1.SecurityGroupRule.Description=changed"
                    + " | InvalidSecurityGroupRuleId.NotFound",
            // The Elastic IP and network interface calls refuse here only what needs no lookup: a tag Floci
            // refuses, and a member the call's model marks required.
            "AllocateAddress | TagSpecification.1.ResourceType=elastic-ip TagSpecification.1.Tag.1.Key=aws:dry-run"
                    + " | InvalidParameterValue",
            "CreateNetworkInterface | Description=no-subnet | MissingParameter",
            "DetachNetworkInterface | Force=true | MissingParameter",
            "CreateEgressOnlyInternetGateway | VpcId={vpc} TagSpecification.1.ResourceType=egress-only-internet-gateway"
                    + " TagSpecification.1.Tag.1.Key=aws:dry-run | InvalidParameterValue",
            // CreateNatGateway's dry run looks up its subnet and Elastic IPs, as AWS's does (measured in us-east-1,
            // where an unknown subnet is InvalidSubnet and an unknown Elastic IP InvalidElasticIpID.NotFound, on the
            // dry run; the codes here are those Floci's real call already gives).
            "CreateNatGateway | SubnetId=" + MISSING_SUBNET + " ConnectivityType=private | InvalidSubnetID.NotFound",
            "CreateNatGateway | SubnetId={freeSubnet} AllocationId=" + MISSING_ALLOCATION
                    + " | InvalidAllocationID.NotFound",
            // A regional one names its VPC instead of a subnet.
            "CreateNatGateway | VpcId=" + MISSING_VPC + " AvailabilityMode=regional | InvalidVpcID.NotFound",
            // Floci's real call takes no flow log without a resource. (AWS's dry run refuses an unknown VPC too, as
            // InvalidVpcId.NotFound, but Floci's real call doesn't refuse one yet.)
            "CreateFlowLogs | ResourceType=VPC TrafficType=ALL | MissingParameter",
            // Measured on AWS: an unknown VPC, and an unknown route table, on the dry run.
            "CreateVpcEndpoint | VpcId=" + MISSING_VPC + " ServiceName=" + S3_SERVICE + " | InvalidVpcID.NotFound",
            "CreateVpcEndpoint | VpcId={vpc} ServiceName=" + S3_SERVICE + " RouteTableId.1=" + MISSING_TABLE
                    + " | InvalidRouteTableID.NotFound",
            // Measured on AWS: no endpoint at all, dry run or not.
            "DeleteVpcEndpoints | | InvalidParameter",
            // Measured on AWS: an unknown endpoint, and an unknown connection, on the dry run.
            "ModifyVpcEndpoint | VpcEndpointId=" + MISSING_ENDPOINT + " ResetPolicy=true"
                    + " | InvalidVpcEndpointId.NotFound",
            "AcceptVpcPeeringConnection | VpcPeeringConnectionId=" + MISSING_PEERING
                    + " | InvalidVpcPeeringConnectionID.NotFound",
            "DeleteVpcPeeringConnection | VpcPeeringConnectionId=" + MISSING_PEERING
                    + " | InvalidVpcPeeringConnectionID.NotFound",
            // Not measured: an id AWS wouldn't form keeps the error Floci's lookup gives it, on the dry run too.
            "DeleteVpc | VpcId=vpc-xyz | InvalidVpcID.NotFound",
            "DeleteSubnet | SubnetId=subnet-xyz | InvalidSubnetID.NotFound",
            "DeleteInternetGateway | InternetGatewayId=igw-xyz | InvalidInternetGatewayID.NotFound",
            "AttachInternetGateway | InternetGatewayId=igw-xyz VpcId={vpc} | InvalidInternetGatewayID.NotFound",
            "DeleteRoute | RouteTableId=rtb-xyz DestinationCidrBlock=10.9.0.0/16 | InvalidRouteTableID.NotFound",
            "RevokeSecurityGroupEgress | GroupId=sg-xyz IpPermissions.1.IpProtocol=-1"
                    + " IpPermissions.1.IpRanges.1.CidrIp=0.0.0.0/0 | InvalidGroup.NotFound"
    })
    void aDryRunTheRealCallWouldRefuseKeepsItsError(String action, String params, String code) {
        String before = snapshot();

        for (String dryRun : List.of("true", "false")) {
            request(action, params(params)).formParam("DryRun", dryRun).post("/").then()
                    .statusCode(400)
                    .body("Response.Errors.Error.Code", equalTo(code));
        }

        assertEquals(before, snapshot());
    }

    /**
     * The real call refuses each of these, but its dry run is answered with DryRunOperation, as AWS answered the
     * VPC, subnet, internet gateway, route, egress revoke, Elastic IP, network interface and peering creation and
     * options calls (measured in us-east-1): their dry run checks the caller's permission, not the resources the
     * request names, or, for a revoke naming rule ids, not the group's rules. Neither changes anything.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            // Measured on AWS: a VPC with a subnet and an attached gateway, and an unknown one.
            "DeleteVpc | VpcId={vpc} | DependencyViolation",
            "DeleteVpc | VpcId=" + MISSING_VPC + " | InvalidVpcID.NotFound",
            // Measured on AWS: an unknown subnet, and one in use.
            "DeleteSubnet | SubnetId={subnet} | DependencyViolation",
            "DeleteSubnet | SubnetId=" + MISSING_SUBNET + " | InvalidSubnetID.NotFound",
            // Measured on AWS: a gateway attached already. Not measured: an unknown VPC.
            "AttachInternetGateway | InternetGatewayId={gateway} VpcId={vpc} | Resource.AlreadyAssociated",
            "AttachInternetGateway | InternetGatewayId={spareGateway} VpcId=" + MISSING_VPC + " | InvalidVpcID.NotFound",
            // Measured on AWS: an attached gateway. Not measured: an unknown one.
            "DeleteInternetGateway | InternetGatewayId={gateway} | DependencyViolation",
            "DeleteInternetGateway | InternetGatewayId=" + MISSING_GATEWAY + " | InvalidInternetGatewayID.NotFound",
            // Measured on AWS: a route the table doesn't hold. Not measured: the local route.
            "DeleteRoute | RouteTableId={table} DestinationCidrBlock=10.9.0.0/16 | InvalidRoute.NotFound",
            "DeleteRoute | RouteTableId={table} DestinationCidrBlock=10.0.0.0/16 | InvalidParameterValue",
            // Measured on AWS: an egress revoke in an unknown group, and an ingress revoke of a rule the group doesn't
            // have; a revoke naming a rule id the group doesn't have follows from it.
            "RevokeSecurityGroupEgress | GroupId=" + MISSING_GROUP + " IpPermissions.1.IpProtocol=-1"
                    + " IpPermissions.1.IpRanges.1.CidrIp=0.0.0.0/0 | InvalidGroup.NotFound",
            "RevokeSecurityGroupIngress | GroupId={group} SecurityGroupRuleId.1={egressRule}"
                    + " | InvalidSecurityGroupRuleId.NotFound",
            "RevokeSecurityGroupEgress | GroupId={group} SecurityGroupRuleId.1=" + MISSING_RULE
                    + " | InvalidSecurityGroupRuleId.NotFound",
            // Measured on AWS: an unknown allocation, and an address in use.
            "ReleaseAddress | AllocationId=" + MISSING_ALLOCATION + " | InvalidAllocationID.NotFound",
            "ReleaseAddress | AllocationId={associatedAddress} | InvalidIPAddress.InUse",
            // Measured on AWS: an unknown allocation. (AWS answered an unknown instance so too, but Floci's real call
            // doesn't refuse one yet.)
            "AssociateAddress | AllocationId=" + MISSING_ALLOCATION + " InstanceId={instance}"
                    + " | InvalidAllocationID.NotFound",
            // Not measured: a target missing or named twice, and a private address the interface doesn't hold, which
            // the real call finds out only from the address and its target. AssociateAddress's model requires none.
            "AssociateAddress | AllocationId={address} | MissingParameter",
            "AssociateAddress | AllocationId={address} InstanceId={instance} NetworkInterfaceId={networkInterface}"
                    + " | InvalidParameterCombination",
            "AssociateAddress | AllocationId={address} NetworkInterfaceId={networkInterface}"
                    + " PrivateIpAddress=10.0.1.250 | InvalidParameterValue",
            // Measured on AWS: an unknown subnet. Not measured: an unknown security group.
            "CreateNetworkInterface | SubnetId=subnet-0123456789abcdef0 | InvalidSubnetID.NotFound",
            "CreateNetworkInterface | SubnetId={freeSubnet} SecurityGroupId.1=" + MISSING_GROUP
                    + " | InvalidSecurityGroupID.NotFound",
            // Measured on AWS: an unknown interface, and an attached one.
            "DeleteNetworkInterface | NetworkInterfaceId=" + MISSING_INTERFACE + " | InvalidNetworkInterfaceID.NotFound",
            "DeleteNetworkInterface | NetworkInterfaceId={attachedInterface} | InvalidParameterValue",
            // Measured on AWS: an unknown instance, and a device index in use. Not measured: an attached interface.
            "AttachNetworkInterface | NetworkInterfaceId={networkInterface} InstanceId=" + MISSING_INSTANCE
                    + " DeviceIndex=2 | InvalidInstanceID.NotFound",
            "AttachNetworkInterface | NetworkInterfaceId={networkInterface} InstanceId={instance} DeviceIndex=1"
                    + " | InvalidParameterValue",
            "AttachNetworkInterface | NetworkInterfaceId={attachedInterface} InstanceId={instance} DeviceIndex=2"
                    + " | InvalidNetworkInterface.InUse",
            // Measured on AWS: an unknown attachment.
            "DetachNetworkInterface | AttachmentId=eni-attach-0123456789abcdef0 | InvalidAttachmentID.NotFound",
            // Measured on AWS: an unknown VPC, and an empty one.
            "CreateEgressOnlyInternetGateway | VpcId=" + MISSING_VPC + " | InvalidVpcID.NotFound",
            "CreateEgressOnlyInternetGateway | VpcId= | MissingParameter",
            // Measured on AWS: an unknown gateway.
            "DeleteEgressOnlyInternetGateway | EgressOnlyInternetGatewayId=eigw-0123456789abcdef0"
                    + " | InvalidGatewayID.NotFound",
            "DeleteNatGateway | NatGatewayId=nat-0123456789abcdef0 | NatGatewayNotFound",
            // Measured on AWS: a secondary address count out of range, or on a public gateway, and a private address
            // outside the subnet. Not measured: a known Elastic IP on a private gateway (AWS's dry run answered an
            // unknown one with InvalidElasticIpID.NotFound, so it looks it up, but didn't refuse the pair).
            "CreateNatGateway | SubnetId={freeSubnet} ConnectivityType=private SecondaryPrivateIpAddressCount=99"
                    + " | InvalidParameterValue",
            "CreateNatGateway | SubnetId={freeSubnet} AllocationId={address} SecondaryPrivateIpAddressCount=3"
                    + " | InvalidParameterCombination",
            "CreateNatGateway | SubnetId={freeSubnet} ConnectivityType=private PrivateIpAddress=1.2.3.4"
                    + " | InvalidParameterValue",
            "CreateNatGateway | SubnetId={freeSubnet} ConnectivityType=private AllocationId={address}"
                    + " | InvalidParameterCombination",
            // Measured on AWS: an unknown requester VPC. (AWS answered an unknown peer VPC or Region so too, which
            // Floci's real call accepts, as a VPC of another account or Region it doesn't hold.)
            "CreateVpcPeeringConnection | VpcId=" + MISSING_VPC + " PeerVpcId={vpc} | InvalidVpcID.NotFound",
            // Measured on AWS: an unknown connection.
            "ModifyVpcPeeringConnectionOptions | VpcPeeringConnectionId=" + MISSING_PEERING
                    + " RequesterPeeringConnectionOptions.AllowDnsResolutionFromRemoteVpc=true"
                    + " | InvalidVpcPeeringConnectionID.NotFound"
    })
    void aDryRunTheRealCallWouldRefuseIsStillAnsweredWithDryRunOperation(String action, String params, String code) {
        String before = snapshot();

        request(action, params(params)).formParam("DryRun", "true").post("/").then()
                .statusCode(412)
                .body("Response.Errors.Error.Code", equalTo("DryRunOperation"));
        request(action, params(params)).formParam("DryRun", "false").post("/").then()
                .statusCode(400)
                .body("Response.Errors.Error.Code", equalTo(code));

        assertEquals(before, snapshot());
    }

    /**
     * Everything these calls can change in the class's account, as the describe calls report it: the VPCs
     * and what DeleteVpc removes with one (its default security group and network ACL), the subnets, the
     * network interfaces, the internet gateways, the route tables with their routes and associations, the
     * security groups with their rules, the instances, the Elastic IPs, the egress-only internet gateways, the NAT
     * gateways, the VPC endpoints, the peering connections, the flow logs and the tags.
     */
    private static String snapshot() {
        return String.join("\n",
                body(ACCOUNT, "DescribeVpcs"),
                body(ACCOUNT, "DescribeSubnets"),
                body(ACCOUNT, "DescribeNetworkInterfaces"),
                body(ACCOUNT, "DescribeSecurityGroups"),
                body(ACCOUNT, "DescribeSecurityGroupRules"),
                body(ACCOUNT, "DescribeNetworkAcls"),
                body(ACCOUNT, "DescribeInternetGateways"),
                body(ACCOUNT, "DescribeRouteTables"),
                body(ACCOUNT, "DescribeInstances"),
                body(ACCOUNT, "DescribeAddresses"),
                body(ACCOUNT, "DescribeEgressOnlyInternetGateways"),
                body(ACCOUNT, "DescribeNatGateways"),
                body(ACCOUNT, "DescribeVpcEndpoints"),
                body(ACCOUNT, "DescribeVpcPeeringConnections"),
                body(ACCOUNT, "DescribeFlowLogs"),
                body(ACCOUNT, "DescribeTags"));
    }

    /** {@code Key=Value} pairs separated by spaces, with a fixture's name in braces standing for its id. */
    private static String[] params(String spec) {
        if (spec == null || spec.isBlank()) {
            return new String[0];
        }
        return Stream.of(spec.trim().split(" +"))
                .flatMap(pair -> Stream.of(pair.split("=", 2)))
                .map(Ec2VpcDryRunIntegrationTest::withIds)
                .toArray(String[]::new);
    }

    private static String withIds(String part) {
        String result = part;
        for (Map.Entry<String, String> id : IDS.entrySet()) {
            result = result.replace("{" + id.getKey() + "}", id.getValue());
        }
        return result;
    }

    /** Adds {@code port} to the fixture's group in the direction {@code action} names, and returns the rule's id. */
    private static String authorize(String action, int port) {
        return create(action, "securityGroupRuleSet.item.securityGroupRuleId",
                params("GroupId={group} " + PERMISSION.formatted(port)));
    }

    /** Runs {@code action} and returns what its answer holds at {@code path}. */
    private static String create(String action, String path, String... params) {
        return ec2(ACCOUNT, action, params).getString(action + "Response." + path);
    }

    private static RequestSpecification request(String action, String... params) {
        return QueryRequests.request(ACCOUNT, "ec2", action, params);
    }
}
