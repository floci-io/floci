package io.floci.aws.services.ec2;

import io.floci.aws.testing.QueryRequests;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.concurrent.atomic.AtomicLong;

import static io.floci.aws.services.ec2.Ec2QueryCalls.dryRun;
import static io.floci.aws.services.ec2.Ec2QueryCalls.ec2;
import static io.floci.aws.services.ec2.Ec2QueryCalls.params;
import static org.hamcrest.Matchers.equalTo;

/**
 * DryRun on the EC2 read calls is answered with DryRunOperation and HTTP 412 before any ID or filter is checked, as
 * AWS answers it (measured in us-east-1): an unknown or malformed ID, or an unknown filter name, still gets it.
 * GetSecurityGroupsForVpc is the exception: AWS looks the VPC up first; and an integer member that isn't an integer is
 * refused first.
 */
@QuarkusTest
class Ec2ReadDryRunIntegrationTest {

    private static final AtomicLong ACCOUNTS = new AtomicLong(726400000000L);
    private static final String BAD_FILTER = "Filter.1.Name=no-such-filter&Filter.1.Value.1=x";

    private final String account = Long.toString(ACCOUNTS.incrementAndGet());

    /** Measured on AWS: each is answered with DryRunOperation, for unknown and malformed IDs and filters alike. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "DescribeAddresses|",
            "DescribeAddresses|AllocationId.1=eipalloc-xyz&" + BAD_FILTER,
            "DescribeAddressesAttribute|AllocationId.1=eipalloc-0000000000000dead",
            "DescribeAvailabilityZones|ZoneName.1=us-east-1zz&" + BAD_FILTER,
            "DescribeDhcpOptions|DhcpOptionsId.1=dopt-xyz&" + BAD_FILTER,
            "DescribeEgressOnlyInternetGateways|EgressOnlyInternetGatewayId.1=eigw-xyz&" + BAD_FILTER,
            "DescribeFlowLogs|FlowLogId.1=fl-xyz",
            "DescribeImages|ImageId.1=ami-xyz&" + BAD_FILTER,
            "DescribeInstanceAttribute|InstanceId=i-xyz&Attribute=bogus",
            "DescribeInstanceStatus|InstanceId.1=i-xyz&" + BAD_FILTER,
            "DescribeInstanceTypeOfferings|" + BAD_FILTER,
            "DescribeInstances|InstanceId.1=i-0000000000000dead",
            "DescribeInstances|InstanceId.1=i-xyz&" + BAD_FILTER,
            "DescribeInternetGateways|InternetGatewayId.1=igw-xyz&" + BAD_FILTER,
            "DescribeKeyPairs|KeyName.1=no-such-key&" + BAD_FILTER,
            "DescribeLaunchTemplateVersions|LaunchTemplateId=lt-xyz",
            "DescribeLaunchTemplates|LaunchTemplateId.1=lt-xyz&" + BAD_FILTER,
            "DescribeSecurityGroupRules|SecurityGroupRuleId.1=sgr-xyz&" + BAD_FILTER,
            "DescribeSecurityGroups|GroupId.1=sg-xyz&" + BAD_FILTER,
            "DescribeSnapshots|SnapshotId.1=snap-xyz&" + BAD_FILTER,
            "DescribeSpotInstanceRequests|SpotInstanceRequestId.1=sir-xyz&" + BAD_FILTER,
            "DescribeSubnets|SubnetId.1=subnet-xyz&" + BAD_FILTER,
            "DescribeTags|" + BAD_FILTER,
            "DescribeVolumes|VolumeId.1=vol-xyz&" + BAD_FILTER,
            "DescribeVpcAttribute|VpcId=vpc-xyz&Attribute=enableDnsSupport",
            "DescribeVpcEndpoints|VpcEndpointId.1=vpce-xyz&" + BAD_FILTER,
            "DescribeVpcPeeringConnections|VpcPeeringConnectionId.1=pcx-xyz&" + BAD_FILTER,
            "DescribeVpcs|VpcId.1=vpc-0000000000000dead",
            "DescribeVpcs|VpcId.1=vpc-xyz&" + BAD_FILTER,
            "DescribeVpnGateways|VpnGatewayId.1=vgw-xyz&" + BAD_FILTER,
            "GetIpamPoolAllocations|IpamPoolId=ipam-pool-xyz",
            "GetIpamPoolCidrs|IpamPoolId=ipam-pool-0000000000000dead",
            "GetManagedPrefixListEntries|PrefixListId=pl-xyz",
            "GetTransitGatewayRouteTableAssociations|TransitGatewayRouteTableId=tgw-rtb-xyz",
            "GetTransitGatewayRouteTablePropagations|TransitGatewayRouteTableId=tgw-rtb-0000000000000dead",
            "SearchTransitGatewayRoutes|TransitGatewayRouteTableId=tgw-rtb-xyz&" + BAD_FILTER
    })
    void aDryRunIsAnsweredWithDryRunOperation(String action, String query) {
        dryRun(account, action, query).then()
                .statusCode(412)
                .body("Response.Errors.Error.Code", equalTo("DryRunOperation"))
                .body("Response.Errors.Error.Message",
                        equalTo("Request would have succeeded, but DryRun flag is set."));
    }

    /**
     * Measured on AWS: an integer member that isn't an integer is refused before the dry run is answered, with the
     * same error as the real call; one outside the call's range, or a boolean member that isn't a boolean, still gets
     * DryRunOperation.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "DescribeDhcpOptions|MaxResults=abc",
            "DescribeEgressOnlyInternetGateways|MaxResults=abc",
            "DescribeInstanceTypeOfferings|MaxResults=abc",
            "DescribeInstances|MaxResults=abc",
            "DescribeTags|MaxResults=abc",
            "GetManagedPrefixListEntries|PrefixListId=pl-xyz&TargetVersion=abc"
    })
    void aDryRunWithAnIntegerThatIsNotAnIntegerIsRefusedAsTheRealCallIs(String action, String query) {
        String code = realCallError(action, query);

        dryRun(account, action, query).then()
                .statusCode(400)
                .body("Response.Errors.Error.Code", equalTo(code));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "DescribeInstances|MaxResults=3",
            "DescribeKeyPairs|IncludePublicKey=maybe"
    })
    void aDryRunWithAnOutOfRangeOrNonBooleanMemberIsAnswered(String action, String query) {
        dryRun(account, action, query).then()
                .statusCode(412)
                .body("Response.Errors.Error.Code", equalTo("DryRunOperation"));
    }

    /** A dry run without a member the call's model marks required is refused with MissingParameter. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "DescribeInstanceAttribute|InstanceId=i-0000000000000dead",
            "DescribeVpcAttribute|Attribute=enableDnsSupport",
            "GetIpamPoolCidrs|",
            "GetManagedPrefixListEntries|",
            "SearchTransitGatewayRoutes|TransitGatewayRouteTableId=tgw-rtb-0000000000000dead",
            "GetSecurityGroupsForVpc|"
    })
    void aDryRunWithoutARequiredMemberIsRefused(String action, String query) {
        dryRun(account, action, query).then()
                .statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("MissingParameter"));
    }

    /** Measured on AWS: GetSecurityGroupsForVpc looks the VPC up before it answers a dry run. */
    @Test
    void getSecurityGroupsForVpcLooksTheVpcUpFirst() {
        dryRun(account, "GetSecurityGroupsForVpc", "VpcId=vpc-0000000000000dead").then()
                .statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("InvalidVpcID.NotFound"));

        String vpcId = ec2(account, "CreateVpc", "CidrBlock", "10.99.0.0/16").getString("CreateVpcResponse.vpc.vpcId");
        dryRun(account, "GetSecurityGroupsForVpc", "VpcId=" + vpcId).then()
                .statusCode(412)
                .body("Response.Errors.Error.Code", equalTo("DryRunOperation"));
    }

    /** The error code the real call answers with, checked to be a refusal. */
    private String realCallError(String action, String query) {
        return QueryRequests.request(account, "ec2", action).formParams(params(query)).post("/").then()
                .statusCode(400).extract().path("Response.Errors.Error.Code");
    }

    /** A DryRun that isn't a boolean is refused, as on the other EC2 calls. */
    @Test
    void aDryRunThatIsNotABooleanIsRefused() {
        QueryRequests.request(account, "ec2", "DescribeVpcs").formParam("DryRun", "maybe").post("/").then()
                .statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("InvalidParameterValue"));
    }
}
