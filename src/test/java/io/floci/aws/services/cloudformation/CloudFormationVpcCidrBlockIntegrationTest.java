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
import software.amazon.awssdk.services.ssm.SsmClient;

import java.util.List;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
        assertEquals("100.64.1.0/24", subnet(subnetId).cidrBlock());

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

    /** The VPC and the block of the dual-stack example in the Fn::Cidr reference, read by a rule and the outputs. */
    @Test
    void aCreateReadsTheVpcBlocksItAssociated() {
        Stack created = stack.create("""
                {"Resources": {
                  "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.97.0.0/16"}},
                  "Ipv6": {"Type": "AWS::EC2::VPCCidrBlock",
                    "Properties": {"VpcId": {"Ref": "Vpc"}, "AmazonProvidedIpv6CidrBlock": true}},
                  "Pods": {"Type": "AWS::EC2::VPCCidrBlock",
                    "Properties": {"VpcId": {"Ref": "Vpc"}, "CidrBlock": "100.64.0.0/16"}},
                  "Group": {"Type": "AWS::EC2::SecurityGroup",
                    "Properties": {"GroupDescription": "dual-stack", "VpcId": {"Ref": "Vpc"}}},
                  "Rule": {"Type": "AWS::EC2::SecurityGroupIngress", "DependsOn": "Ipv6",
                    "Properties": {"GroupId": {"Fn::GetAtt": ["Group", "GroupId"]}, "IpProtocol": "-1",
                      "CidrIpv6": {"Fn::Select": [0, {"Fn::GetAtt": ["Vpc", "Ipv6CidrBlocks"]}]}}}
                }, "Outputs": {
                  "Vpc": {"Value": {"Ref": "Vpc"}},
                  "Rule": {"Value": {"Ref": "Rule"}},
                  "Block": {"Value": {"Fn::Select": [0, {"Fn::GetAtt": ["Vpc", "Ipv6CidrBlocks"]}]}},
                  "Associations": {"Value": {"Fn::Join": [",", {"Fn::GetAtt": ["Vpc", "CidrBlockAssociations"]}]}},
                  "Second": {"Value": {"Fn::Select": [1, {"Fn::Cidr": [
                    {"Fn::Select": [0, {"Fn::GetAtt": ["Vpc", "Ipv6CidrBlocks"]}]}, 256, 64]}]}},
                  "Literal": {"Value": {"Fn::Join": [",", {"Fn::Cidr": ["2001:db8:1234:1a00::/56", 2, 64]}]}}
                }}
                """);

        Vpc stackVpc = ec2.describeVpcs(request -> request.vpcIds(output(created, "Vpc"))).vpcs().getFirst();
        String block = stackVpc.ipv6CidrBlockAssociationSet().getFirst().ipv6CidrBlock();
        assertEquals(block, output(created, "Block"));
        assertEquals(block, ec2.describeSecurityGroupRules(request -> request.securityGroupRuleIds(
                output(created, "Rule"))).securityGroupRules().getFirst().cidrIpv6());
        assertEquals(2, stackVpc.cidrBlockAssociationSet().size());
        assertEquals(stackVpc.cidrBlockAssociationSet().stream().map(VpcCidrBlockAssociation::associationId)
                .toList(), List.of(output(created, "Associations").split(",")));
        String second = output(created, "Second");
        assertTrue(second.endsWith(":0:0:0:0/64"), second);
        assertTrue(CidrCanonicalizer.contains(block, second.substring(0, second.indexOf('/'))), second);
        assertEquals("2001:db8:1234:1a00:0:0:0:0/64,2001:db8:1234:1a01:0:0:0:0/64", output(created, "Literal"));
    }

    /** The dual-stack subnet of the Fn::Cidr reference, whose block a later update changes and then removes. */
    @Test
    void aSubnetTakesAnIpv6BlockOfTheVpcAndUpdatesKeepTheSubnet() {
        String template = """
                {"Resources": {
                  "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.97.0.0/16"}},
                  "Ipv6": {"Type": "AWS::EC2::VPCCidrBlock",
                    "Properties": {"VpcId": {"Ref": "Vpc"}, "AmazonProvidedIpv6CidrBlock": true}},
                  "Subnet": {"Type": "AWS::EC2::Subnet", "DependsOn": "Ipv6",
                    "Properties": {"VpcId": {"Ref": "Vpc"}, "CidrBlock": "10.97.1.0/24"%s}}
                }, "Outputs": {
                  "Subnet": {"Value": {"Ref": "Subnet"}},
                  "VpcBlock": {"Value": {"Fn::Select": [0, {"Fn::GetAtt": ["Vpc", "Ipv6CidrBlocks"]}]}},
                  "Blocks": {"Value": {"Fn::Join": [",", {"Fn::GetAtt": ["Subnet", "Ipv6CidrBlocks"]}]}}
                }}
                """;
        String ipv6 = """
                , "AssignIpv6AddressOnCreation": true, "Ipv6CidrBlock": {"Fn::Select": [%d, {"Fn::Cidr": [
                    {"Fn::Select": [0, {"Fn::GetAtt": ["Vpc", "Ipv6CidrBlocks"]}]}, 4, 64]}]}""";

        Stack created = stack.create(template.formatted(ipv6.formatted(1)));
        String first = assertSubnetBlock(created);

        Stack changed = stack.update(template.formatted(ipv6.formatted(2)), "UPDATE_COMPLETE");
        assertEquals(output(created, "Subnet"), output(changed, "Subnet"));
        assertNotEquals(first, assertSubnetBlock(changed));

        Stack removed = stack.update(template.formatted(""), "UPDATE_COMPLETE");
        Subnet subnet = subnet(output(removed, "Subnet"));
        assertEquals(output(created, "Subnet"), subnet.subnetId());
        assertEquals(List.of(), subnet.ipv6CidrBlockAssociationSet());
        assertFalse(subnet.assignIpv6AddressOnCreation());
    }

    /** The one block of the stack's subnet, which is in the VPC's, and which {@code Fn::GetAtt} returns. */
    private String assertSubnetBlock(Stack deployed) {
        Subnet subnet = subnet(output(deployed, "Subnet"));
        assertTrue(subnet.assignIpv6AddressOnCreation());
        assertEquals(1, subnet.ipv6CidrBlockAssociationSet().size());
        String block = subnet.ipv6CidrBlockAssociationSet().getFirst().ipv6CidrBlock();
        assertTrue(block.endsWith("::/64"), block);
        assertTrue(CidrCanonicalizer.containsBlock(output(deployed, "VpcBlock"), block), block);
        assertEquals(block, output(deployed, "Blocks"));
        return block;
    }

    private Subnet subnet(String subnetId) {
        return ec2.describeSubnets(request -> request.subnetIds(subnetId)).subnets().getFirst();
    }

    @Test
    void anUpdateThatAddsABlockToAnUnchangedVpcShowsItInTheOutputs() {
        String template = """
                {"Resources": {
                  "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.97.0.0/16"}}%s
                }, "Outputs": {
                  "Vpc": {"Value": {"Ref": "Vpc"}},
                  "Block": {"Value": {"Fn::Join": [",", {"Fn::GetAtt": ["Vpc", "Ipv6CidrBlocks"]}]}}
                }}
                """;
        Stack created = stack.create(template.formatted(""));

        Stack updated = stack.update(template.formatted("""
                , "Ipv6": {"Type": "AWS::EC2::VPCCidrBlock",
                    "Properties": {"VpcId": {"Ref": "Vpc"}, "AmazonProvidedIpv6CidrBlock": true}}"""), "UPDATE_COMPLETE");

        assertEquals(output(created, "Vpc"), output(updated, "Vpc"));
        assertEquals(ec2.describeVpcs(request -> request.vpcIds(output(created, "Vpc"))).vpcs().getFirst()
                .ipv6CidrBlockAssociationSet().getFirst().ipv6CidrBlock(), output(updated, "Block"));
    }

    /** Nothing orders the parameter and the block, and neither update changes the parameter itself. */
    @Test
    void aParameterThatReadsTheVpcBlocksFollowsAnUpdateThatAddsOne() {
        String template = """
                {"Resources": {
                  "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.97.0.0/16",
                    "Tags": [{"Key": "stage", "Value": "%s"}]}},
                  "Reader": {"Type": "AWS::SSM::Parameter", "Properties": {"Type": "String",
                    "Value": {"Fn::Join": [",", {"Fn::GetAtt": ["Vpc", "CidrBlockAssociations"]}]}}}%s
                }, "Outputs": {"Vpc": {"Value": {"Ref": "Vpc"}}, "Reader": {"Value": {"Ref": "Reader"}}}}
                """;
        String pods = """
                , "Pods": {"Type": "AWS::EC2::VPCCidrBlock",
                    "Properties": {"VpcId": {"Ref": "Vpc"}, "CidrBlock": "100.64.0.0/16"}}""";
        Stack created = stack.create(template.formatted("one", ""));

        stack.update(template.formatted("one", pods), "UPDATE_COMPLETE");
        assertParameterHoldsBothAssociations(created);

        stack.update(template.formatted("two", pods), "UPDATE_COMPLETE");
        assertParameterHoldsBothAssociations(created);
    }

    private void assertParameterHoldsBothAssociations(Stack created) {
        List<String> associations = ec2.describeVpcs(request -> request.vpcIds(output(created, "Vpc"))).vpcs()
                .getFirst().cidrBlockAssociationSet().stream().map(VpcCidrBlockAssociation::associationId).toList();
        assertEquals(2, associations.size());
        assertEquals(associations, List.of(stack.client(SsmClient.builder())
                .getParameter(request -> request.name(output(created, "Reader"))).parameter().value().split(",")));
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
        assertEquals(CloudFormationServiceFixture.cidrCountRefusal("300"),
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
