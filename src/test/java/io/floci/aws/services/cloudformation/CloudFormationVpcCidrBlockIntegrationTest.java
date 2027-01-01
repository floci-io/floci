package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.CidrCanonicalizer;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.CloudFormationException;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Subnet;
import software.amazon.awssdk.services.ec2.model.Vpc;
import software.amazon.awssdk.services.ec2.model.VpcCidrBlockAssociation;
import software.amazon.awssdk.services.ec2.model.VpcIpv6CidrBlockAssociation;

import java.util.List;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code AWS::EC2::VPCCidrBlock} associates its block with the VPC, through stacks and reads made with the AWS SDK.
 * The VPC is created outside the stack, so what a delete or a rollback leaves on it can still be read afterwards.
 */
@QuarkusTest
class CloudFormationVpcCidrBlockIntegrationTest {

    private static final String PRIMARY = "10.96.0.0/16";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-vpc-cidr-block");

    private Ec2Client ec2;
    private String vpcId;

    @BeforeEach
    void createVpc() {
        ec2 = stack.client(Ec2Client.builder());
        vpcId = ec2.createVpc(request -> request.cidrBlock(PRIMARY)).vpc().vpcId();
    }

    @AfterEach
    void deleteVpc() {
        CfnStackWaits.deleteStack(stack.name());
        ec2.deleteVpc(request -> request.vpcId(vpcId));
    }

    @Test
    void aSubnetFitsInTheSecondaryIpv4BlockAndTheStackDeleteTakesTheBlockAway() {
        Stack created = stack.create("""
                {"Resources": {
                  "Pods": {"Type": "AWS::EC2::VPCCidrBlock",
                    "Properties": {"VpcId": "%1$s", "CidrBlock": "100.64.0.0/16"}},
                  "PodSubnet": {"Type": "AWS::EC2::Subnet", "DependsOn": "Pods",
                    "Properties": {"VpcId": "%1$s", "CidrBlock": "100.64.1.0/24"}}
                }, "Outputs": {
                  "Ref": {"Value": {"Ref": "Pods"}},
                  "Id": {"Value": {"Fn::GetAtt": ["Pods", "Id"]}},
                  "PodSubnet": {"Value": {"Ref": "PodSubnet"}}
                }}
                """.formatted(vpcId));

        VpcCidrBlockAssociation secondary = secondaryBlocks().getFirst();
        assertEquals("100.64.0.0/16", secondary.cidrBlock());
        assertEquals("associated", secondary.cidrBlockState().stateAsString());
        assertEquals(secondary.associationId(), output(created, "Ref"));
        assertEquals(secondary.associationId(), output(created, "Id"));
        String subnetId = output(created, "PodSubnet");
        Subnet subnet = ec2.describeSubnets(request -> request.subnetIds(subnetId)).subnets().getFirst();
        assertEquals("100.64.1.0/24", subnet.cidrBlock());

        CfnStackWaits.deleteStack(stack.name());

        assertEquals(List.of(PRIMARY), ipv4Blocks());
    }

    @Test
    void anAmazonProvidedIpv6BlockIsAssociatedAndDisassociated() {
        Stack created = stack.create("""
                {"Resources": {
                  "Ipv6": {"Type": "AWS::EC2::VPCCidrBlock",
                    "Properties": {"VpcId": "%s", "AmazonProvidedIpv6CidrBlock": true}}
                }, "Outputs": {
                  "Ref": {"Value": {"Ref": "Ipv6"}},
                  "Id": {"Value": {"Fn::GetAtt": ["Ipv6", "Id"]}},
                  "IpSource": {"Value": {"Fn::GetAtt": ["Ipv6", "IpSource"]}},
                  "AddressAttribute": {"Value": {"Fn::GetAtt": ["Ipv6", "Ipv6AddressAttribute"]}}
                }}
                """.formatted(vpcId));

        List<VpcIpv6CidrBlockAssociation> blocks = vpc().ipv6CidrBlockAssociationSet();
        assertEquals(1, blocks.size());
        assertTrue(blocks.getFirst().ipv6CidrBlock().endsWith("/56"), blocks.getFirst().ipv6CidrBlock());
        assertEquals(blocks.getFirst().associationId(), output(created, "Ref"));
        assertEquals(blocks.getFirst().associationId(), output(created, "Id"));
        assertEquals("amazon", output(created, "IpSource"));
        assertEquals("public", output(created, "AddressAttribute"));
        assertEquals(List.of(PRIMARY), ipv4Blocks());

        CfnStackWaits.deleteStack(stack.name());

        assertEquals(List.of(), vpc().ipv6CidrBlockAssociationSet());
    }

    @Test
    void cidrSplitsTheAmazonProvidedIpv6BlockAndALiteralOne() {
        String template = """
                {"Resources": {
                  "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.97.0.0/16",
                    "Tags": [{"Key": "deployment", "Value": "%s"}]}},
                  "Ipv6": {"Type": "AWS::EC2::VPCCidrBlock",
                    "Properties": {"VpcId": {"Ref": "Vpc"}, "AmazonProvidedIpv6CidrBlock": true}}
                }, "Outputs": {
                  "Vpc": {"Value": {"Ref": "Vpc"}},
                  "Literal": {"Value": {"Fn::Join": [",", {"Fn::Cidr": ["2001:db8:1234:1a00::/56", 2, 64]}]}}%s
                }}
                """;
        Stack created = stack.create(template.formatted("one", ""));
        assertEquals("2001:db8:1234:1a00:0:0:0:0/64,2001:db8:1234:1a01:0:0:0:0/64", output(created, "Literal"));

        // The VPC's Ipv6CidrBlocks shows the block once an update changes the VPC.
        Stack updated = stack.update(template.formatted("two", """
                , "Second": {"Value": {"Fn::Select": [1, {"Fn::Cidr": [
                    {"Fn::Select": [0, {"Fn::GetAtt": ["Vpc", "Ipv6CidrBlocks"]}]}, 256, 64]}]}}"""), "UPDATE_COMPLETE");

        String stackVpc = output(created, "Vpc");
        String block = ec2.describeVpcs(request -> request.vpcIds(stackVpc)).vpcs().getFirst()
                .ipv6CidrBlockAssociationSet().getFirst().ipv6CidrBlock();
        String second = output(updated, "Second");
        assertTrue(second.endsWith(":0:0:0:0/64"), second);
        assertTrue(CidrCanonicalizer.contains(block, second.substring(0, second.indexOf('/'))), second);
    }

    /** As AWS's emulator evaluation suite records it: the call is refused, and there is no stack. */
    @Test
    void aCidrCountPastTheLimitRefusesCreateStack() {
        String template = """
                {"Resources": {
                  "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.98.0.0/16"}},
                  "Subnet": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"}, "CidrBlock":
                    {"Fn::Select": [299, {"Fn::Cidr": [{"Fn::GetAtt": ["Vpc", "CidrBlock"]}, 300, 8]}]}}}
                }}
                """;
        CloudFormationClient cloudFormation = stack.client(CloudFormationClient.builder());

        CloudFormationException refused = assertThrows(CloudFormationException.class, () -> cloudFormation.createStack(
                request -> request.stackName(stack.name()).templateBody(template)));

        assertEquals(400, refused.statusCode());
        assertEquals("ValidationError", refused.awsErrorDetails().errorCode());
        assertEquals("Template error: Template error: invalid count (300) of subnets requested. Count must be 1 to 256",
                refused.awsErrorDetails().errorMessage());
        CloudFormationException missing = assertThrows(CloudFormationException.class, () -> cloudFormation
                .describeStacks(request -> request.stackName(stack.name())));
        assertEquals("Stack with id " + stack.name() + " does not exist", missing.awsErrorDetails().errorMessage());
    }

    @Test
    void anUnchangedBlockIsKeptAndAChangedOneReplacesIt() {
        String first = output(stack.create(blockTemplate("100.64.0.0/16", "one", "")), "Ref");

        assertEquals(first, output(stack.update(blockTemplate("100.64.0.0/16", "two", ""), "UPDATE_COMPLETE"), "Ref"));
        assertEquals(List.of(PRIMARY, "100.64.0.0/16"), ipv4Blocks());

        String second = output(stack.update(blockTemplate("100.65.0.0/16", "two", ""), "UPDATE_COMPLETE"), "Ref");
        assertNotEquals(first, second);
        assertEquals(List.of(PRIMARY, "100.65.0.0/16"), ipv4Blocks());
        assertEquals(second, secondaryBlocks().getFirst().associationId());
    }

    @Test
    void aFailedCreateTakesTheBlockAwayAndAFailedUpdateKeepsThePriorOne() {
        String failing = CfnStackWaits.failingResourceAfter("Block");
        stack.create(blockTemplate("100.64.0.0/16", "one", failing), "ROLLBACK_COMPLETE");
        assertEquals(List.of(PRIMARY), ipv4Blocks());
        CfnStackWaits.deleteStack(stack.name());

        String first = output(stack.create(blockTemplate("100.64.0.0/16", "one", "")), "Ref");
        stack.update(blockTemplate("100.65.0.0/16", "one", failing), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(List.of(PRIMARY, "100.64.0.0/16"), ipv4Blocks());
        assertEquals(first, secondaryBlocks().getFirst().associationId());
    }

    @Test
    void aBlockAssociateVpcCidrBlockRefusesFailsTheResourceWithItsMessage() {
        stack.create(blockTemplate("192.168.0.0/16", "one", ""), "ROLLBACK_COMPLETE");

        String reason = CfnStackWaits.failedResourceReason(stack.name());
        assertTrue(reason.contains("The CIDR '192.168.0.0/16' is restricted."), reason);
        assertEquals(List.of(PRIMARY), ipv4Blocks());
    }

    private String blockTemplate(String cidrBlock, String parameterValue, String more) {
        return """
                {"Resources": {
                  "Block": {"Type": "AWS::EC2::VPCCidrBlock", "Properties": {"VpcId": "%s", "CidrBlock": "%s"}},
                  "Other": {"Type": "AWS::SSM::Parameter", "Properties": {"Type": "String", "Value": "%s"}}%s
                }, "Outputs": {"Ref": {"Value": {"Ref": "Block"}}}}
                """.formatted(vpcId, cidrBlock, parameterValue, more);
    }

    private Vpc vpc() {
        return ec2.describeVpcs(request -> request.vpcIds(vpcId)).vpcs().getFirst();
    }

    private List<String> ipv4Blocks() {
        return vpc().cidrBlockAssociationSet().stream().map(VpcCidrBlockAssociation::cidrBlock).toList();
    }

    private List<VpcCidrBlockAssociation> secondaryBlocks() {
        return vpc().cidrBlockAssociationSet().stream()
                .filter(association -> !PRIMARY.equals(association.cidrBlock())).toList();
    }
}
