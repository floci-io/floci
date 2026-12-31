package io.floci.aws.services.ec2;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import org.junit.jupiter.api.Test;

import java.util.List;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Revoking a rule by permission takes it out of DescribeSecurityGroupRules too, and an all-protocol rule is
 * described with ports of -1: Terraform's aws_security_group revokes the default allow-all egress rule by
 * permission, and then lists the group's rules to confirm it is gone.
 */
@QuarkusTest
class Ec2SecurityGroupRevokeRulesIntegrationTest {

    private static final String AUTH_HEADER =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/ec2/aws4_request";

    private String createGroup() {
        String vpcId = given().formParam("Action", "CreateVpc").formParam("CidrBlock", "10.0.0.0/16")
                .header("Authorization", AUTH_HEADER).when().post("/").then().statusCode(200)
                .extract().path("CreateVpcResponse.vpc.vpcId");
        return given().formParam("Action", "CreateSecurityGroup").formParam("GroupName", "revoke-" + System.nanoTime())
                .formParam("GroupDescription", "revoke").formParam("VpcId", vpcId)
                .header("Authorization", AUTH_HEADER).when().post("/").then().statusCode(200)
                .extract().path("CreateSecurityGroupResponse.groupId");
    }

    private XmlPath describeRules(String groupId) {
        return given().formParam("Action", "DescribeSecurityGroupRules")
                .formParam("Filter.1.Name", "group-id").formParam("Filter.1.Value.1", groupId)
                .header("Authorization", AUTH_HEADER).when().post("/").then().statusCode(200)
                .extract().xmlPath();
    }

    private static final String RULES = "DescribeSecurityGroupRulesResponse.securityGroupRuleSet.item";

    /** The ids of every rule the group lists, in order. */
    private List<String> ruleIds(String groupId) {
        return describeRules(groupId).getList(RULES + ".securityGroupRuleId");
    }

    /** The {@code fromPort} of each rule of one direction, sorted. */
    private List<String> fromPorts(String groupId, boolean egress) {
        return describeRules(groupId).<String>getList(RULES + ".findAll { it.isEgress == '" + egress + "' }.fromPort")
                .stream().sorted().toList();
    }

    private List<String> toPorts(String groupId, boolean egress) {
        return describeRules(groupId).<String>getList(RULES + ".findAll { it.isEgress == '" + egress + "' }.toPort")
                .stream().sorted().toList();
    }

    @Test
    void revokingTheDefaultEgressRuleByPermissionRemovesItFromTheRuleList() {
        String groupId = createGroup();
        assertEquals(1, fromPorts(groupId, true).size());

        given().formParam("Action", "RevokeSecurityGroupEgress").formParam("GroupId", groupId)
                .formParam("IpPermissions.1.IpProtocol", "-1")
                .formParam("IpPermissions.1.FromPort", "0").formParam("IpPermissions.1.ToPort", "0")
                .formParam("IpPermissions.1.IpRanges.1.CidrIp", "0.0.0.0/0")
                .header("Authorization", AUTH_HEADER).when().post("/").then().statusCode(200);

        assertEquals(List.of(), fromPorts(groupId, true));
    }

    @Test
    void revokingOneIngressRuleLeavesTheOther() {
        String groupId = createGroup();
        for (String port : new String[] {"80", "443"}) {
            given().formParam("Action", "AuthorizeSecurityGroupIngress").formParam("GroupId", groupId)
                    .formParam("IpPermissions.1.IpProtocol", "tcp")
                    .formParam("IpPermissions.1.FromPort", port).formParam("IpPermissions.1.ToPort", port)
                    .formParam("IpPermissions.1.IpRanges.1.CidrIp", "10.0.0.0/8")
                    .header("Authorization", AUTH_HEADER).when().post("/").then().statusCode(200);
        }

        given().formParam("Action", "RevokeSecurityGroupIngress").formParam("GroupId", groupId)
                .formParam("IpPermissions.1.IpProtocol", "tcp")
                .formParam("IpPermissions.1.FromPort", "80").formParam("IpPermissions.1.ToPort", "80")
                .formParam("IpPermissions.1.IpRanges.1.CidrIp", "10.0.0.0/8")
                .header("Authorization", AUTH_HEADER).when().post("/").then().statusCode(200);

        assertEquals(List.of("443"), fromPorts(groupId, false));
    }

    @Test
    void anAllProtocolRuleIsDescribedWithPortsOfMinusOne() {
        String groupId = createGroup();
        given().formParam("Action", "AuthorizeSecurityGroupIngress").formParam("GroupId", groupId)
                .formParam("IpPermissions.1.IpProtocol", "-1")
                .formParam("IpPermissions.1.IpRanges.1.CidrIp", "10.2.0.0/16")
                .header("Authorization", AUTH_HEADER).when().post("/").then().statusCode(200);

        // the ingress rule itself, not the default all-protocol egress rule that has ports of -1 whatever happens here
        assertEquals(List.of("-1"), fromPorts(groupId, false));
        assertEquals(List.of("-1"), toPorts(groupId, false));
    }

    @Test
    void anAllProtocolRuleAuthorizedWithPortsOfZeroIsDescribedWithPortsOfMinusOne() {
        String groupId = createGroup();
        given().formParam("Action", "AuthorizeSecurityGroupIngress").formParam("GroupId", groupId)
                .formParam("IpPermissions.1.IpProtocol", "-1")
                .formParam("IpPermissions.1.FromPort", "0").formParam("IpPermissions.1.ToPort", "0")
                .formParam("IpPermissions.1.IpRanges.1.CidrIp", "10.3.0.0/16")
                .header("Authorization", AUTH_HEADER).when().post("/").then().statusCode(200);

        assertEquals(List.of("-1"), fromPorts(groupId, false));
        assertEquals(List.of("-1"), toPorts(groupId, false));
    }

    @Test
    void aRuleRevokedByPermissionTakesItsTagsWithIt() {
        String groupId = createGroup();
        given().formParam("Action", "AuthorizeSecurityGroupIngress").formParam("GroupId", groupId)
                .formParam("IpPermissions.1.IpProtocol", "tcp")
                .formParam("IpPermissions.1.FromPort", "8080").formParam("IpPermissions.1.ToPort", "8080")
                .formParam("IpPermissions.1.IpRanges.1.CidrIp", "10.0.0.0/8")
                .header("Authorization", AUTH_HEADER).when().post("/").then().statusCode(200);
        String ruleId = describeRules(groupId).<String>getList(RULES + ".findAll { it.isEgress == 'false' }.securityGroupRuleId").getFirst();
        given().formParam("Action", "CreateTags").formParam("ResourceId.1", ruleId)
                .formParam("Tag.1.Key", "owner").formParam("Tag.1.Value", "team")
                .header("Authorization", AUTH_HEADER).when().post("/").then().statusCode(200);
        assertEquals(List.of("owner"), tagKeysOf(ruleId));

        given().formParam("Action", "RevokeSecurityGroupIngress").formParam("GroupId", groupId)
                .formParam("IpPermissions.1.IpProtocol", "tcp")
                .formParam("IpPermissions.1.FromPort", "8080").formParam("IpPermissions.1.ToPort", "8080")
                .formParam("IpPermissions.1.IpRanges.1.CidrIp", "10.0.0.0/8")
                .header("Authorization", AUTH_HEADER).when().post("/").then().statusCode(200);

        assertEquals(List.of(), tagKeysOf(ruleId));
    }

    private List<String> tagKeysOf(String resourceId) {
        return given().formParam("Action", "DescribeTags")
                .formParam("Filter.1.Name", "resource-id").formParam("Filter.1.Value.1", resourceId)
                .header("Authorization", AUTH_HEADER).when().post("/").then().statusCode(200)
                .extract().xmlPath().getList("DescribeTagsResponse.tagSet.item.key");
    }

    @Test
    void aRevokeThatMatchesNothingLeavesEveryRule() {
        String groupId = createGroup();
        List<String> before = ruleIds(groupId);

        given().formParam("Action", "RevokeSecurityGroupEgress").formParam("GroupId", groupId)
                .formParam("IpPermissions.1.IpProtocol", "tcp")
                .formParam("IpPermissions.1.FromPort", "443").formParam("IpPermissions.1.ToPort", "443")
                .formParam("IpPermissions.1.IpRanges.1.CidrIp", "192.168.0.0/16")
                .header("Authorization", AUTH_HEADER).when().post("/").then().statusCode(200);

        assertEquals(before, ruleIds(groupId));
    }

    @Test
    void revokingARuleOfOneGroupLeavesTheSameRuleOfAnother() {
        String first = createGroup();
        String second = createGroup();
        for (String groupId : new String[] {first, second}) {
            given().formParam("Action", "AuthorizeSecurityGroupIngress").formParam("GroupId", groupId)
                    .formParam("IpPermissions.1.IpProtocol", "tcp")
                    .formParam("IpPermissions.1.FromPort", "22").formParam("IpPermissions.1.ToPort", "22")
                    .formParam("IpPermissions.1.IpRanges.1.CidrIp", "10.0.0.0/8")
                    .header("Authorization", AUTH_HEADER).when().post("/").then().statusCode(200);
        }

        given().formParam("Action", "RevokeSecurityGroupIngress").formParam("GroupId", first)
                .formParam("IpPermissions.1.IpProtocol", "tcp")
                .formParam("IpPermissions.1.FromPort", "22").formParam("IpPermissions.1.ToPort", "22")
                .formParam("IpPermissions.1.IpRanges.1.CidrIp", "10.0.0.0/8")
                .header("Authorization", AUTH_HEADER).when().post("/").then().statusCode(200);

        assertEquals(List.of(), fromPorts(first, false));
        assertEquals(List.of("22"), fromPorts(second, false));
    }
}
