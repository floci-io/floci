package io.floci.aws.services.ec2;

import io.floci.aws.testing.QueryRequests;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.concurrent.atomic.AtomicLong;

import static io.floci.aws.services.ec2.Ec2QueryCalls.body;
import static io.floci.aws.services.ec2.Ec2QueryCalls.dryRun;
import static io.floci.aws.services.ec2.Ec2QueryCalls.ec2;
import static io.floci.aws.services.ec2.Ec2QueryCalls.params;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * DryRun on the EBS encryption defaults, Transit Gateway, Client VPN, key pair, launch template, image and
 * describe calls is answered with DryRunOperation and HTTP 412 before the resource is resolved, so a
 * well-formed id that does not exist still gets it, and the request changes nothing.
 */
@QuarkusTest
class Ec2ControlPlaneDryRunIntegrationTest {

    private static final AtomicLong ACCOUNTS = new AtomicLong(726200000000L);
    private static final String TGW = "tgw-0123456789abcdef0";
    private static final String ATTACHMENT = "tgw-attach-0123456789abcdef0";
    private static final String ROUTE_TABLE = "tgw-rtb-0123456789abcdef0";
    private static final String CLIENT_VPN = "cvpn-endpoint-0123456789abcdef0";
    private static final String CERTIFICATE = "arn:aws:acm:us-east-1:000000000000:certificate/dry-run";
    /** A Client VPN endpoint's required members, with a certificate ACM doesn't hold. */
    private static final String NEW_CLIENT_VPN = "ServerCertificateArn=" + CERTIFICATE
            + "&Authentication.1.Type=certificate-authentication"
            + "&Authentication.1.MutualAuthentication.ClientRootCertificateChainArn=" + CERTIFICATE
            + "&ConnectionLogOptions.Enabled=false";
    /** Base64 of text that isn't a public key, which AWS's ImportKeyPair dry run still answers. */
    private static final String NOT_A_KEY = "bm90IGEga2V5";

    private final String account = Long.toString(ACCOUNTS.incrementAndGet());

    /** Calls with nothing to resolve, and calls AWS answers before it looks the resource up. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "GetEbsEncryptionByDefault|",
            "GetEbsDefaultKmsKeyId|",
            "DescribeAccountAttributes|",
            "DescribeCapacityReservations|",
            "DescribeTransitGateways|",
            "DescribeTransitGatewayAttachments|",
            "DescribeTransitGatewayConnects|",
            "DescribeTransitGatewayPeeringAttachments|",
            "DescribeTransitGatewayVpcAttachments|",
            "DescribeTransitGatewayRouteTables|",
            "DescribeTransitGateways|TransitGatewayIds.1=" + TGW,
            "DescribeCapacityReservations|CapacityReservationId.1=cr-0123456789abcdef0",
            "GetCapacityReservationUsage|CapacityReservationId=cr-0123456789abcdef0",
            "DescribeNetworkInterfaces|NetworkInterfaceId.1=eni-0123456789abcdef0",
            "DescribeClientVpnEndpoints|",
            "DescribeClientVpnEndpoints|ClientVpnEndpointId.1=" + CLIENT_VPN,
            "DescribeInstanceTypes|",
            "DescribePrefixLists|",
            "DescribeManagedPrefixLists|",
            "DescribeRegions|",
            "DescribeRouteTables|",
            "DescribeVpcEndpointServices|",
            "DescribeNatGateways|",
            "DescribeNetworkAcls|",
            "DescribeNetworkInterfaces|",
            "DeleteKeyPair|KeyName=no-such-key",
            "DisassociateAddress|AssociationId=eipassoc-0123456789abcdef0",
            "DeleteFlowLogs|FlowLogId.1=fl-0123456789abcdef0",
            "AcceptTransitGatewayPeeringAttachment|TransitGatewayAttachmentId=" + ATTACHMENT,
            "AcceptTransitGatewayVpcAttachment|TransitGatewayAttachmentId=" + ATTACHMENT,
            "RejectTransitGatewayVpcAttachment|TransitGatewayAttachmentId=" + ATTACHMENT,
            // Measured on AWS: answered before any lookup, for unknown or malformed resources and destinations.
            "CreateTransitGateway|",
            "CreateTransitGateway|Options.AmazonSideAsn=1",
            "ModifyTransitGateway|TransitGatewayId=" + TGW + "&Description=d",
            "ModifyTransitGateway|TransitGatewayId=tgw-xyz",
            "CreateTransitGatewayRouteTable|TransitGatewayId=" + TGW,
            "DeleteTransitGatewayRouteTable|TransitGatewayRouteTableId=" + ROUTE_TABLE,
            "DeleteTransitGatewayRouteTable|TransitGatewayRouteTableId=tgw-rtb-xyz",
            "CreateTransitGatewayPeeringAttachment|TransitGatewayId=" + TGW
                    + "&PeerTransitGatewayId=tgw-0123456789abcdef1&PeerAccountId=000000000000&PeerRegion=us-west-2",
            "DeleteTransitGatewayPeeringAttachment|TransitGatewayAttachmentId=" + ATTACHMENT,
            "DeleteTransitGatewayPeeringAttachment|TransitGatewayAttachmentId=not-an-attachment",
            "ModifyTransitGatewayVpcAttachment|TransitGatewayAttachmentId=" + ATTACHMENT
                    + "&AddSubnetIds.1=subnet-0123456789abcdef0",
            "DeleteTransitGatewayVpcAttachment|TransitGatewayAttachmentId=" + ATTACHMENT,
            "DeleteTransitGatewayVpcAttachment|TransitGatewayAttachmentId=tgw-attach-xyz",
            "DisassociateTransitGatewayRouteTable|TransitGatewayRouteTableId=" + ROUTE_TABLE
                    + "&TransitGatewayAttachmentId=" + ATTACHMENT,
            "EnableTransitGatewayRouteTablePropagation|TransitGatewayRouteTableId=" + ROUTE_TABLE
                    + "&TransitGatewayAttachmentId=" + ATTACHMENT,
            "ReplaceTransitGatewayRoute|TransitGatewayRouteTableId=" + ROUTE_TABLE
                    + "&DestinationCidrBlock=10.0.0.0/16&Blackhole=true",
            "ReplaceTransitGatewayRoute|TransitGatewayRouteTableId=" + ROUTE_TABLE
                    + "&DestinationCidrBlock=nope&Blackhole=true",
            "DeleteTransitGatewayRoute|TransitGatewayRouteTableId=" + ROUTE_TABLE + "&DestinationCidrBlock=10.0.0.0/16",
            "DeleteTransitGatewayRoute|TransitGatewayRouteTableId=" + ROUTE_TABLE + "&DestinationCidrBlock=nope",
            "ApplySecurityGroupsToClientVpnTargetNetwork|ClientVpnEndpointId=" + CLIENT_VPN
                    + "&VpcId=vpc-0123456789abcdef0&SecurityGroupId.1=sg-0123456789abcdef0",
            "DescribeClientVpnTargetNetworks|ClientVpnEndpointId=" + CLIENT_VPN,
            "DescribeClientVpnAuthorizationRules|ClientVpnEndpointId=" + CLIENT_VPN,
            "DescribeClientVpnRoutes|ClientVpnEndpointId=" + CLIENT_VPN,
            // Measured on AWS (us-east-1): an unknown or malformed source image, instance or snapshot, an unknown
            // Region, an image with no root device, a template's unknown image, material that isn't a key, a /30 client
            // block, and an unknown or malformed Client VPN endpoint are all answered with DryRunOperation.
            "CopyImage|Name=copy&SourceImageId=ami-0123456789abcdef0&SourceRegion=us-east-1",
            "CopyImage|Name=copy&SourceImageId=ami-xyz&SourceRegion=xx-nowhere-1",
            "CreateImage|InstanceId=i-0123456789abcdef0&Name=image",
            "RegisterImage|Name=registered&RootDeviceName=/dev/xvda&BlockDeviceMapping.1.DeviceName=/dev/xvda"
                    + "&BlockDeviceMapping.1.Ebs.SnapshotId=snap-0123456789abcdef0",
            "RegisterImage|Name=registered",
            "CreateLaunchTemplate|LaunchTemplateName=dry-run-new&LaunchTemplateData.ImageId=ami-0123456789abcdef0",
            "ImportKeyPair|KeyName=dry-run-import&PublicKeyMaterial=" + NOT_A_KEY,
            "CreateClientVpnEndpoint|ClientCidrBlock=10.100.0.0/22&" + NEW_CLIENT_VPN,
            "CreateClientVpnEndpoint|ClientCidrBlock=10.100.0.0/30&" + NEW_CLIENT_VPN,
            "AssociateClientVpnTargetNetwork|ClientVpnEndpointId=" + CLIENT_VPN + "&SubnetId=subnet-0123456789abcdef0",
            "AssociateClientVpnTargetNetwork|ClientVpnEndpointId=cvpn-endpoint-xyz&SubnetId=subnet-0123456789abcdef0",
            "CreateClientVpnRoute|ClientVpnEndpointId=" + CLIENT_VPN + "&DestinationCidrBlock=0.0.0.0/0"
                    + "&TargetVpcSubnetId=subnet-0123456789abcdef0",
            "RevokeClientVpnIngress|ClientVpnEndpointId=" + CLIENT_VPN + "&TargetNetworkCidr=10.0.0.0/16"
                    + "&RevokeAllGroups=true",
            // Measured on AWS: answered without a subnet, a client CIDR block, or with a malformed CIDR.
            "AssociateClientVpnTargetNetwork|ClientVpnEndpointId=" + CLIENT_VPN,
            "CreateClientVpnRoute|ClientVpnEndpointId=" + CLIENT_VPN + "&DestinationCidrBlock=10.9.0.0/16",
            "RevokeClientVpnIngress|ClientVpnEndpointId=" + CLIENT_VPN + "&TargetNetworkCidr=not-a-cidr"
                    + "&RevokeAllGroups=true",
            "CreateClientVpnEndpoint|" + NEW_CLIENT_VPN,
            // Measured on AWS: answered with launch template data the real call refuses.
            "CreateLaunchTemplate|LaunchTemplateName=dry-run-new&LaunchTemplateData.InstanceType=t3.micro"
                    + "&LaunchTemplateData.InstanceRequirements.VCpuCount.Min=1"
                    + "&LaunchTemplateData.InstanceRequirements.MemoryMiB.Min=512"
    })
    void aDryRunIsAnsweredWithDryRunOperation(String action, String query) {
        dryRun(account, action, query).then()
                .statusCode(412)
                .body("Response.Errors.Error.Code", equalTo("DryRunOperation"))
                .body("Response.Errors.Error.Message",
                        equalTo("Request would have succeeded, but DryRun flag is set."));
    }

    /** A dry run the real call would refuse keeps the real call's error. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "DeleteTransitGateway|TransitGatewayId=" + TGW + "|InvalidTransitGatewayID.NotFound",
            "AssociateTransitGatewayRouteTable|TransitGatewayRouteTableId=" + ROUTE_TABLE
                    + "&TransitGatewayAttachmentId=" + ATTACHMENT + "|InvalidRouteTableID.NotFound",
            "DisableTransitGatewayRouteTablePropagation|TransitGatewayRouteTableId=" + ROUTE_TABLE
                    + "&TransitGatewayAttachmentId=" + ATTACHMENT + "|InvalidRouteTableID.NotFound",
            "CreateTransitGatewayRoute|TransitGatewayRouteTableId=" + ROUTE_TABLE
                    + "&DestinationCidrBlock=10.0.0.0/16&TransitGatewayAttachmentId=" + ATTACHMENT
                    + "|InvalidRouteTableID.NotFound",
            "AcceptTransitGatewayPeeringAttachment|TransitGatewayAttachmentId=not-an-attachment"
                    + "|InvalidTransitGatewayAttachmentID.Malformed",
            "AcceptTransitGatewayVpcAttachment|TransitGatewayAttachmentId=not-an-attachment"
                    + "|InvalidTransitGatewayAttachmentID.Malformed",
            "RejectTransitGatewayVpcAttachment||MissingParameter",
            // Measured on AWS: a malformed gateway, or none, is refused first.
            "CreateTransitGatewayRouteTable|TransitGatewayId=tgw-xyz|InvalidTransitGatewayID.Malformed",
            "CreateTransitGatewayRouteTable||MissingParameter",
            "CreateTransitGatewayPeeringAttachment|TransitGatewayId=tgw-xyz&PeerTransitGatewayId=" + TGW
                    + "&PeerAccountId=000000000000|MissingParameter",
            // Measured on AWS: an option that isn't a number is refused first.
            "ModifyTransitGateway|TransitGatewayId=" + TGW + "&Options.AmazonSideAsn=abc|InvalidParameterValue",
            "CreateTransitGateway|Options.AmazonSideAsn=abc|InvalidParameterValue",
            "CreateTransitGatewayPeeringAttachment|TransitGatewayId=tgw-xyz&PeerTransitGatewayId=" + TGW
                    + "&PeerAccountId=000000000000&PeerRegion=us-west-2|InvalidTransitGatewayID.Malformed",
            // Measured on AWS: CreateTransitGatewayVpcAttachment looks its subnets up first, before the gateway.
            "CreateTransitGatewayVpcAttachment|TransitGatewayId=" + TGW + "&VpcId=vpc-0123456789abcdef0"
                    + "&SubnetIds.1=subnet-0123456789abcdef0|InvalidSubnetID.NotFound",
            "ModifyClientVpnEndpoint|ClientVpnEndpointId=" + CLIENT_VPN + "&Description=d"
                    + "|InvalidClientVpnEndpointId.NotFound",
            "DeleteClientVpnEndpoint|ClientVpnEndpointId=" + CLIENT_VPN + "|InvalidClientVpnEndpointId.NotFound",
            "DisassociateClientVpnTargetNetwork|ClientVpnEndpointId=" + CLIENT_VPN
                    + "&AssociationId=cvpn-assoc-0123456789abcdef0|InvalidClientVpnEndpointId.NotFound",
            "AuthorizeClientVpnIngress|ClientVpnEndpointId=" + CLIENT_VPN
                    + "&TargetNetworkCidr=10.0.0.0/16&AuthorizeAllGroups=true|InvalidClientVpnEndpointId.NotFound",
            "DeleteClientVpnRoute|ClientVpnEndpointId=" + CLIENT_VPN
                    + "&DestinationCidrBlock=10.0.0.0/16|InvalidClientVpnEndpointId.NotFound",
            "ExportClientVpnClientConfiguration|ClientVpnEndpointId=" + CLIENT_VPN
                    + "|InvalidClientVpnEndpointId.NotFound",
            "DescribeClientVpnTargetNetworks|ClientVpnEndpointId=not-an-endpoint|InvalidParameterValue",
            "DeleteLaunchTemplate|LaunchTemplateName=no-such-template|InvalidLaunchTemplateName.NotFoundException",
            "ModifyCapacityReservation|CapacityReservationId=cr-0123456789abcdef0&InstanceCount=2"
                    + "|InvalidCapacityReservationId.NotFound",
            "DeleteKeyPair||MissingParameter",
            "ExportTransitGatewayRoutes|TransitGatewayRouteTableId=" + ROUTE_TABLE + "&S3Bucket=b"
                    + "|InvalidRouteTableID.NotFound",
            // Measured on AWS: CreateLaunchTemplateVersion looks its template up first.
            "CreateLaunchTemplateVersion|LaunchTemplateName=no-such-template&LaunchTemplateData.InstanceType=t3.micro"
                    + "|InvalidLaunchTemplateName.NotFoundException",
            "ImportKeyPair|KeyName=dry-run-import|MissingParameter",
            // Measured on AWS: CreateClientVpnEndpoint needs its authentication and connection log options.
            "CreateClientVpnEndpoint|ClientCidrBlock=10.100.0.0/22&ServerCertificateArn=" + CERTIFICATE
                    + "&ConnectionLogOptions.Enabled=false|MissingParameter",
            "CreateClientVpnEndpoint|ClientCidrBlock=10.100.0.0/22&ServerCertificateArn=" + CERTIFICATE
                    + "&Authentication.1.Type=certificate-authentication"
                    + "&Authentication.1.MutualAuthentication.ClientRootCertificateChainArn=" + CERTIFICATE
                    + "|MissingParameter",
            // Measured on AWS: a member that isn't a number is refused first.
            "CreateLaunchTemplate|LaunchTemplateName=dry-run-new&LaunchTemplateData.CpuOptions.CoreCount=abc"
                    + "|InvalidParameterValue",
            "RegisterImage|Name=dry-run-register&RootDeviceName=/dev/xvda&BlockDeviceMapping.1.DeviceName=/dev/xvda"
                    + "&BlockDeviceMapping.1.Ebs.SnapshotId=snap-0123456789abcdef0"
                    + "&BlockDeviceMapping.1.Ebs.VolumeSize=abc|InvalidParameterValue"
    })
    void aDryRunTheRealCallWouldRefuseKeepsItsError(String action, String query, String errorCode) {
        dryRun(account, action, query).then()
                .statusCode(400)
                .body("Response.Errors.Error.Code", equalTo(errorCode));
        // The real call, without DryRun, is refused the same way.
        QueryRequests.request(account, "ec2", action).formParams(params(query)).post("/").then()
                .statusCode(400)
                .body("Response.Errors.Error.Code", equalTo(errorCode));
    }

    /** A DryRun value that is not a boolean is refused as one. */
    @ParameterizedTest
    @CsvSource({
            "DeleteTransitGateway, maybe",
            "DeleteTransitGateway, ''",
            "CreateTransitGateway, maybe",
            "ModifyTransitGateway, ''",
            "CreateTransitGatewayRouteTable, maybe",
            "DeleteKeyPair, maybe",
            "DeleteLaunchTemplate, ''",
            "DescribeRegions, maybe",
            "DescribeNatGateways, ''",
            "ModifyClientVpnEndpoint, maybe",
            "CreateImage, maybe",
            "ImportKeyPair, ''",
            "RevokeClientVpnIngress, maybe"
    })
    void aDryRunValueThatIsNotABooleanIsRefused(String action, String value) {
        QueryRequests.request(account, "ec2", action).formParam("DryRun", value)
                .formParam("TransitGatewayId", TGW).formParam("KeyName", "k")
                .formParam("LaunchTemplateName", "t").formParam("ClientVpnEndpointId", CLIENT_VPN)
                .formParam("InstanceId", "i-0123456789abcdef0").formParam("Name", "n")
                .formParam("PublicKeyMaterial", NOT_A_KEY).formParam("TargetNetworkCidr", "10.0.0.0/16")
                .post("/").then()
                .statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("InvalidParameterValue"))
                .body("Response.Errors.Error.Message", equalTo("DryRun is not a valid boolean."));
    }

    @Test
    void aDryRunDeleteLeavesTheTransitGatewayAvailable() {
        String id = ec2(account, "CreateTransitGateway")
                .getString("CreateTransitGatewayResponse.transitGateway.transitGatewayId");
        dryRun(account, "DeleteTransitGateway", "TransitGatewayId=" + id).then().statusCode(412);
        assertEquals("available", ec2(account, "DescribeTransitGateways", "TransitGatewayId.1", id)
                .getString("DescribeTransitGatewaysResponse.transitGatewaySet.item.state"));
    }

    @Test
    void aDryRunDeleteLeavesTheKeyPairAndTheLaunchTemplate() {
        ec2(account, "CreateKeyPair", "KeyName", "dry-run-key");
        dryRun(account, "DeleteKeyPair", "KeyName=dry-run-key").then().statusCode(412);
        assertEquals("dry-run-key", ec2(account, "DescribeKeyPairs", "KeyName.1", "dry-run-key")
                .getString("DescribeKeyPairsResponse.keySet.item.keyName"));

        ec2(account, "CreateLaunchTemplate", "LaunchTemplateName", "dry-run-template",
                "LaunchTemplateData.InstanceType", "t3.micro");
        dryRun(account, "DeleteLaunchTemplate", "LaunchTemplateName=dry-run-template").then().statusCode(412);
        assertEquals("dry-run-template", ec2(account, "DescribeLaunchTemplates",
                "LaunchTemplateName.1", "dry-run-template")
                .getString("DescribeLaunchTemplatesResponse.launchTemplates.item.launchTemplateName"));
    }

    @Test
    void aDryRunAssociateLeavesTheAttachmentUnassociated() {
        String gateway = ec2(account, "CreateTransitGateway", "Options.DefaultRouteTableAssociation", "disable",
                "Options.DefaultRouteTablePropagation", "disable")
                .getString("CreateTransitGatewayResponse.transitGateway.transitGatewayId");
        String attachment = vpcAttachment(gateway, "10.40");
        String routeTable = ec2(account, "CreateTransitGatewayRouteTable", "TransitGatewayId", gateway)
                .getString("CreateTransitGatewayRouteTableResponse.transitGatewayRouteTable"
                        + ".transitGatewayRouteTableId");

        dryRun(account, "AssociateTransitGatewayRouteTable", "TransitGatewayRouteTableId=" + routeTable
                + "&TransitGatewayAttachmentId=" + attachment).then().statusCode(412);

        assertEquals(0, ec2(account, "GetTransitGatewayRouteTableAssociations",
                "TransitGatewayRouteTableId", routeTable)
                .getList("GetTransitGatewayRouteTableAssociationsResponse.associations.item").size());
    }

    @Test
    void aDryRunCreateRouteWritesNoRoute() {
        String gateway = ec2(account, "CreateTransitGateway")
                .getString("CreateTransitGatewayResponse.transitGateway.transitGatewayId");
        String routeTable = ec2(account, "CreateTransitGatewayRouteTable", "TransitGatewayId", gateway)
                .getString("CreateTransitGatewayRouteTableResponse.transitGatewayRouteTable"
                        + ".transitGatewayRouteTableId");

        dryRun(account, "CreateTransitGatewayRoute", "TransitGatewayRouteTableId=" + routeTable
                + "&DestinationCidrBlock=10.50.0.0/16&Blackhole=true").then().statusCode(412);

        assertEquals(0, ec2(account, "SearchTransitGatewayRoutes", "TransitGatewayRouteTableId", routeTable,
                "Filter.1.Name", "type", "Filter.1.Value.1", "static")
                .getList("SearchTransitGatewayRoutesResponse.routeSet.item").size());
    }

    @Test
    void aDryRunModifyAndDeleteLeaveTheClientVpnEndpointAsItWas() {
        String endpoint = ec2(account, "CreateClientVpnEndpoint", "ClientCidrBlock", "10.100.0.0/16",
                "ServerCertificateArn", "arn:aws:acm:us-east-1:000000000000:certificate/dry-run",
                "Authentication.1.Type", "certificate-authentication",
                "Authentication.1.MutualAuthentication.ClientRootCertificateChainArn",
                "arn:aws:acm:us-east-1:000000000000:certificate/dry-run-client",
                "ConnectionLogOptions.Enabled", "false", "Description", "original")
                .getString("CreateClientVpnEndpointResponse.clientVpnEndpointId");

        dryRun(account, "ModifyClientVpnEndpoint", "ClientVpnEndpointId=" + endpoint + "&Description=changed")
                .then().statusCode(412);
        dryRun(account, "DeleteClientVpnEndpoint", "ClientVpnEndpointId=" + endpoint).then().statusCode(412);

        XmlPath described = ec2(account, "DescribeClientVpnEndpoints", "ClientVpnEndpointId.1", endpoint);
        assertEquals("original", described.getString("DescribeClientVpnEndpointsResponse.clientVpnEndpoint"
                + ".item.description"));
        assertEquals(endpoint, described.getString("DescribeClientVpnEndpointsResponse.clientVpnEndpoint"
                + ".item.clientVpnEndpointId"));
    }

    @Test
    void aDryRunModifyLeavesTheStoredCapacityReservationAsItWas() {
        String reservation = ec2(account, "CreateCapacityReservation", "InstanceType", "t3.micro", "InstancePlatform",
                "Linux/UNIX", "AvailabilityZone", "us-east-1a", "InstanceCount", "1")
                .getString("CreateCapacityReservationResponse.capacityReservation.capacityReservationId");

        dryRun(account, "ModifyCapacityReservation", "CapacityReservationId=" + reservation + "&InstanceCount=5")
                .then().statusCode(412);

        assertEquals("1", ec2(account, "DescribeCapacityReservations", "CapacityReservationId.1", reservation)
                .getString("DescribeCapacityReservationsResponse.capacityReservationSet.item.totalInstanceCount"));
    }

    @Test
    void aDryRunDisassociateLeavesTheAddressAssociated() {
        String allocation = ec2(account, "AllocateAddress").getString("AllocateAddressResponse.allocationId");
        String instance = ec2(account, "RunInstances", "ImageId", "ami-0abcdef1234567890", "InstanceType", "t3.micro",
                "MinCount", "1", "MaxCount", "1").getString("RunInstancesResponse.instancesSet.item.instanceId");
        String association = ec2(account, "AssociateAddress", "AllocationId", allocation, "InstanceId", instance)
                .getString("AssociateAddressResponse.associationId");

        dryRun(account, "DisassociateAddress", "AssociationId=" + association).then().statusCode(412);

        assertEquals(association, ec2(account, "DescribeAddresses", "AllocationId.1", allocation)
                .getString("DescribeAddressesResponse.addressesSet.item.associationId"));
    }

    @Test
    void aDryRunDeleteLeavesTheFlowLog() {
        String vpc = ec2(account, "CreateVpc", "CidrBlock", "10.41.0.0/16").getString("CreateVpcResponse.vpc.vpcId");
        String flowLog = ec2(account, "CreateFlowLogs", "ResourceType", "VPC", "ResourceId.1", vpc,
                "TrafficType", "ALL", "LogDestinationType", "s3", "LogDestination", "arn:aws:s3:::dry-run-flow-logs")
                .getString("CreateFlowLogsResponse.flowLogIdSet.item");

        dryRun(account, "DeleteFlowLogs", "FlowLogId.1=" + flowLog).then().statusCode(412);

        assertEquals(flowLog, ec2(account, "DescribeFlowLogs", "FlowLogId.1", flowLog)
                .getString("DescribeFlowLogsResponse.flowLogSet.item.flowLogId"));
    }

    @Test
    void aDryRunDisableLeavesThePropagationEnabled() {
        String gateway = ec2(account, "CreateTransitGateway", "Options.DefaultRouteTableAssociation", "disable",
                "Options.DefaultRouteTablePropagation", "disable")
                .getString("CreateTransitGatewayResponse.transitGateway.transitGatewayId");
        String attachment = vpcAttachment(gateway, "10.42");
        String routeTable = ec2(account, "CreateTransitGatewayRouteTable", "TransitGatewayId", gateway)
                .getString("CreateTransitGatewayRouteTableResponse.transitGatewayRouteTable"
                        + ".transitGatewayRouteTableId");
        ec2(account, "EnableTransitGatewayRouteTablePropagation", "TransitGatewayRouteTableId", routeTable,
                "TransitGatewayAttachmentId", attachment);

        dryRun(account, "DisableTransitGatewayRouteTablePropagation", "TransitGatewayRouteTableId=" + routeTable
                + "&TransitGatewayAttachmentId=" + attachment).then().statusCode(412);

        assertEquals(attachment, ec2(account, "GetTransitGatewayRouteTablePropagations", "TransitGatewayRouteTableId",
                routeTable).getString("GetTransitGatewayRouteTablePropagationsResponse"
                + ".transitGatewayRouteTablePropagations.item.transitGatewayAttachmentId"));
    }

    @Test
    void aDryRunAcceptLeavesThePeeringPendingAcceptance() {
        String gateway = ec2(account, "CreateTransitGateway")
                .getString("CreateTransitGatewayResponse.transitGateway.transitGatewayId");
        String peer = ec2(account, "CreateTransitGateway")
                .getString("CreateTransitGatewayResponse.transitGateway.transitGatewayId");
        String attachment = ec2(account, "CreateTransitGatewayPeeringAttachment", "TransitGatewayId", gateway,
                "PeerTransitGatewayId", peer, "PeerAccountId", account, "PeerRegion", "us-east-1")
                .getString("CreateTransitGatewayPeeringAttachmentResponse"
                        + ".transitGatewayPeeringAttachment.transitGatewayAttachmentId");

        dryRun(account, "AcceptTransitGatewayPeeringAttachment", "TransitGatewayAttachmentId=" + attachment)
                .then().statusCode(412);

        assertEquals("pendingAcceptance", ec2(account, "DescribeTransitGatewayPeeringAttachments",
                "TransitGatewayAttachmentIds.1", attachment).getString(
                "DescribeTransitGatewayPeeringAttachmentsResponse.transitGatewayPeeringAttachments.item.state"));
    }

    @Test
    void aDryRunTransitGatewayCallLeavesTheGatewayAsItWas() {
        String gateway = ec2(account, "CreateTransitGateway", "Options.DefaultRouteTableAssociation", "disable",
                "Options.DefaultRouteTablePropagation", "disable")
                .getString("CreateTransitGatewayResponse.transitGateway.transitGatewayId");
        String peer = ec2(account, "CreateTransitGateway")
                .getString("CreateTransitGatewayResponse.transitGateway.transitGatewayId");
        String attachment = vpcAttachment(gateway, "10.44");
        // Not yet propagated, so a dry run that enabled its propagation would show.
        String unpropagated = vpcAttachment(gateway, "10.46");
        String routeTable = ec2(account, "CreateTransitGatewayRouteTable", "TransitGatewayId", gateway)
                .getString("CreateTransitGatewayRouteTableResponse.transitGatewayRouteTable"
                        + ".transitGatewayRouteTableId");
        ec2(account, "AssociateTransitGatewayRouteTable", "TransitGatewayRouteTableId", routeTable,
                "TransitGatewayAttachmentId", attachment);
        ec2(account, "EnableTransitGatewayRouteTablePropagation", "TransitGatewayRouteTableId", routeTable,
                "TransitGatewayAttachmentId", attachment);
        ec2(account, "CreateTransitGatewayRoute", "TransitGatewayRouteTableId", routeTable,
                "DestinationCidrBlock", "10.60.0.0/16", "TransitGatewayAttachmentId", attachment);
        String peering = ec2(account, "CreateTransitGatewayPeeringAttachment", "TransitGatewayId", gateway,
                "PeerTransitGatewayId", peer, "PeerAccountId", account, "PeerRegion", "us-east-1")
                .getString("CreateTransitGatewayPeeringAttachmentResponse"
                        + ".transitGatewayPeeringAttachment.transitGatewayAttachmentId");
        String spareVpc = ec2(account, "CreateVpc", "CidrBlock", "10.45.0.0/16")
                .getString("CreateVpcResponse.vpc.vpcId");
        String spareSubnet = ec2(account, "CreateSubnet", "VpcId", spareVpc, "CidrBlock", "10.45.1.0/24",
                "AvailabilityZone", "us-east-1a").getString("CreateSubnetResponse.subnet.subnetId");
        String before = transitGatewaySnapshot(routeTable);

        String table = "TransitGatewayRouteTableId=" + routeTable;
        for (String[] call : new String[][]{
                {"CreateTransitGateway", "Description=dry"},
                {"ModifyTransitGateway", "TransitGatewayId=" + gateway + "&Description=changed"},
                {"CreateTransitGatewayRouteTable", "TransitGatewayId=" + gateway},
                {"CreateTransitGatewayVpcAttachment", "TransitGatewayId=" + gateway + "&VpcId=" + spareVpc
                        + "&SubnetIds.1=" + spareSubnet},
                {"ModifyTransitGatewayVpcAttachment", "TransitGatewayAttachmentId=" + attachment
                        + "&Options.DnsSupport=disable"},
                {"DeleteTransitGatewayVpcAttachment", "TransitGatewayAttachmentId=" + attachment},
                {"CreateTransitGatewayPeeringAttachment", "TransitGatewayId=" + gateway + "&PeerTransitGatewayId="
                        + peer + "&PeerAccountId=" + account + "&PeerRegion=us-east-1"},
                {"DeleteTransitGatewayPeeringAttachment", "TransitGatewayAttachmentId=" + peering},
                {"DisassociateTransitGatewayRouteTable", table + "&TransitGatewayAttachmentId=" + attachment},
                {"EnableTransitGatewayRouteTablePropagation", table + "&TransitGatewayAttachmentId=" + unpropagated},
                {"ReplaceTransitGatewayRoute", table + "&DestinationCidrBlock=10.60.0.0/16&Blackhole=true"},
                {"DeleteTransitGatewayRoute", table + "&DestinationCidrBlock=10.60.0.0/16"},
                {"DeleteTransitGatewayRouteTable", table}}) {
            dryRun(account, call[0], call[1]).then().statusCode(412)
                    .body("Response.Errors.Error.Code", equalTo("DryRunOperation"));
        }
        // As on AWS, an attachment's dry run looks its subnets up first.
        dryRun(account, "CreateTransitGatewayVpcAttachment", "TransitGatewayId=" + gateway + "&VpcId=" + spareVpc
                + "&SubnetIds.1=subnet-0123456789abcdef0").then().statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("InvalidSubnetID.NotFound"));

        assertEquals(before, transitGatewaySnapshot(routeTable));
    }

    /** Every transit gateway resource of this test's account, and the route table's associations and routes. */
    private String transitGatewaySnapshot(String routeTable) {
        return String.join("\n",
                body(account, "DescribeTransitGateways"),
                body(account, "DescribeTransitGatewayAttachments"),
                body(account, "DescribeTransitGatewayVpcAttachments"),
                body(account, "DescribeTransitGatewayPeeringAttachments"),
                body(account, "DescribeTransitGatewayRouteTables"),
                body(account, "GetTransitGatewayRouteTableAssociations", "TransitGatewayRouteTableId", routeTable),
                body(account, "GetTransitGatewayRouteTablePropagations", "TransitGatewayRouteTableId", routeTable),
                body(account, "SearchTransitGatewayRoutes", "TransitGatewayRouteTableId", routeTable,
                        "Filter.1.Name", "type", "Filter.1.Value.1", "static"));
    }

    @Test
    void aDryRunClientVpnCallLeavesTheEndpointAsItWas() {
        String vpc = ec2(account, "CreateVpc", "CidrBlock", "10.43.0.0/16").getString("CreateVpcResponse.vpc.vpcId");
        String subnet = ec2(account, "CreateSubnet", "VpcId", vpc, "CidrBlock", "10.43.1.0/24", "AvailabilityZone",
                "us-east-1a").getString("CreateSubnetResponse.subnet.subnetId");
        String group = ec2(account, "CreateSecurityGroup", "GroupName", "dry-run-sg", "GroupDescription", "d",
                "VpcId", vpc)
                .getString("CreateSecurityGroupResponse.groupId");
        String arn = "arn:aws:acm:us-east-1:000000000000:certificate/dry-run";
        String endpoint = ec2(account, "CreateClientVpnEndpoint", "ClientCidrBlock", "10.101.0.0/16",
                "ServerCertificateArn", arn, "Authentication.1.Type", "certificate-authentication",
                "Authentication.1.MutualAuthentication.ClientRootCertificateChainArn", arn,
                "ConnectionLogOptions.Enabled", "false", "VpcId", vpc)
                .getString("CreateClientVpnEndpointResponse.clientVpnEndpointId");
        String association = ec2(account, "AssociateClientVpnTargetNetwork", "ClientVpnEndpointId", endpoint,
                "SubnetId", subnet).getString("AssociateClientVpnTargetNetworkResponse.associationId");
        ec2(account, "CreateClientVpnRoute", "ClientVpnEndpointId", endpoint, "DestinationCidrBlock", "192.168.0.0/16",
                "TargetVpcSubnetId", subnet);
        ec2(account, "AuthorizeClientVpnIngress", "ClientVpnEndpointId", endpoint, "TargetNetworkCidr", "10.43.5.0/24",
                "AuthorizeAllGroups", "true");
        String spareSubnet = ec2(account, "CreateSubnet", "VpcId", vpc, "CidrBlock", "10.43.2.0/24", "AvailabilityZone",
                "us-east-1b").getString("CreateSubnetResponse.subnet.subnetId");
        String before = clientVpnState(endpoint);

        String id = "ClientVpnEndpointId=" + endpoint;
        dryRun(account, "AuthorizeClientVpnIngress", id + "&TargetNetworkCidr=10.43.0.0/16&AuthorizeAllGroups=true")
                .then().statusCode(412);
        dryRun(account, "DeleteClientVpnRoute", id + "&DestinationCidrBlock=192.168.0.0/16&TargetVpcSubnetId=" + subnet)
                .then().statusCode(412);
        dryRun(account, "ApplySecurityGroupsToClientVpnTargetNetwork",
                id + "&VpcId=" + vpc + "&SecurityGroupId.1=" + group)
                .then().statusCode(412);
        dryRun(account, "DisassociateClientVpnTargetNetwork",
                id + "&AssociationId=" + association).then().statusCode(412);
        dryRun(account, "AssociateClientVpnTargetNetwork", id + "&SubnetId=" + spareSubnet).then().statusCode(412);
        dryRun(account, "CreateClientVpnRoute", id + "&DestinationCidrBlock=172.16.0.0/16&TargetVpcSubnetId=" + subnet)
                .then().statusCode(412);
        dryRun(account, "RevokeClientVpnIngress", id + "&TargetNetworkCidr=10.43.5.0/24&RevokeAllGroups=true")
                .then().statusCode(412);

        assertEquals(before, clientVpnState(endpoint));
        assertEquals(1, ec2(account, "DescribeClientVpnTargetNetworks", "ClientVpnEndpointId", endpoint)
                .getList("DescribeClientVpnTargetNetworksResponse.clientVpnTargetNetworks.item").size());
    }

    /**
     * A dry run of a call that creates something leaves the account as it was: no image, launch template, template
     * version, key pair or Client VPN endpoint appears, from requests the real call would carry out.
     */
    @Test
    void aDryRunCreateAddsNothing() {
        String instance = ec2(account, "RunInstances", "ImageId", "ami-0abcdef1234567890", "InstanceType", "t3.micro",
                "MinCount", "1", "MaxCount", "1").getString("RunInstancesResponse.instancesSet.item.instanceId");
        String template = ec2(account, "CreateLaunchTemplate", "LaunchTemplateName", "dry-run-existing",
                "LaunchTemplateData.InstanceType", "t3.micro")
                .getString("CreateLaunchTemplateResponse.launchTemplate.launchTemplateId");
        String before = String.join("\n",
                body(account, "DescribeImages", "Owner.1", "self"),
                body(account, "DescribeLaunchTemplates"),
                body(account, "DescribeLaunchTemplateVersions", "LaunchTemplateId", template),
                body(account, "DescribeKeyPairs"),
                body(account, "DescribeClientVpnEndpoints"));

        dryRun(account, "CreateImage", "InstanceId=" + instance + "&Name=dry-run-image").then().statusCode(412);
        dryRun(account, "RegisterImage", "Name=dry-run-registered&RootDeviceName=/dev/xvda").then().statusCode(412);
        dryRun(account, "CopyImage", "Name=dry-run-copy&SourceImageId=ami-0abcdef1234567890&SourceRegion=us-east-1")
                .then().statusCode(412);
        dryRun(account, "CreateLaunchTemplate",
                "LaunchTemplateName=dry-run-new&LaunchTemplateData.InstanceType=t3.micro")
                .then().statusCode(412);
        dryRun(account, "CreateLaunchTemplateVersion", "LaunchTemplateId=" + template
                + "&LaunchTemplateData.InstanceType=t3.small").then().statusCode(412);
        dryRun(account, "ImportKeyPair",
                "KeyName=dry-run-import&PublicKeyMaterial=" + NOT_A_KEY).then().statusCode(412);
        dryRun(account, "CreateClientVpnEndpoint",
                "ClientCidrBlock=10.102.0.0/22&" + NEW_CLIENT_VPN).then().statusCode(412);

        assertEquals(before, String.join("\n",
                body(account, "DescribeImages", "Owner.1", "self"),
                body(account, "DescribeLaunchTemplates"),
                body(account, "DescribeLaunchTemplateVersions", "LaunchTemplateId", template),
                body(account, "DescribeKeyPairs"),
                body(account, "DescribeClientVpnEndpoints")));
    }

    /** The endpoint, its security groups, authorization rules and routes, without the request ids. */
    private String clientVpnState(String endpoint) {
        return String.join("\n",
                body(account, "DescribeClientVpnEndpoints", "ClientVpnEndpointId.1", endpoint),
                body(account, "DescribeClientVpnTargetNetworks", "ClientVpnEndpointId", endpoint),
                body(account, "DescribeClientVpnAuthorizationRules", "ClientVpnEndpointId", endpoint),
                body(account, "DescribeClientVpnRoutes", "ClientVpnEndpointId", endpoint));
    }

    private String vpcAttachment(String gateway, String prefix) {
        String vpc = ec2(account, "CreateVpc", "CidrBlock",
                prefix + ".0.0/16").getString("CreateVpcResponse.vpc.vpcId");
        String subnet = ec2(account, "CreateSubnet", "VpcId", vpc, "CidrBlock", prefix + ".1.0/24", "AvailabilityZone",
                "us-east-1a").getString("CreateSubnetResponse.subnet.subnetId");
        return ec2(account, "CreateTransitGatewayVpcAttachment", "TransitGatewayId", gateway, "VpcId", vpc,
                "SubnetIds.1", subnet).getString("CreateTransitGatewayVpcAttachmentResponse"
                + ".transitGatewayVpcAttachment.transitGatewayAttachmentId");
    }
}
