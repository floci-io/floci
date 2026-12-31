package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.XmlParser;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.floci.aws.testing.CfnRequests.cfn;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code AWS::EC2::EgressOnlyInternetGateway}: the stack creates a real gateway attached to its VPC, {@code Ref}
 * and {@code Fn::GetAtt Id} are its id, a route can target it, a tag change is applied in place, a changed
 * {@code VpcId} (createOnly) replaces it and removes the displaced one, and {@code DeleteStack} removes it.
 */
@QuarkusTest
class CloudFormationEgressOnlyInternetGatewayIntegrationTest {

    private static final String CFN_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260907/us-east-1/cloudformation/aws4_request";
    private static final String EC2_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260907/us-east-1/ec2/aws4_request";
    private static final String STACK = "ec2-egress-only-igw-it";

    private static String template(String vpcId, String tier) {
        return """
        {
          "Resources": {
            "Eigw": {"Type": "AWS::EC2::EgressOnlyInternetGateway",
                     "Properties": {"VpcId": "%1$s", "Tags": [{"Key": "tier", "Value": "%2$s"}]}},
            "Rt": {"Type": "AWS::EC2::RouteTable", "Properties": {"VpcId": "%1$s"}},
            "Ipv6Route": {"Type": "AWS::EC2::Route",
                          "Properties": {"RouteTableId": {"Ref": "Rt"}, "DestinationIpv6CidrBlock": "::/0",
                                         "EgressOnlyInternetGatewayId": {"Ref": "Eigw"}}}
          },
          "Outputs": {
            "EigwRef": {"Value": {"Ref": "Eigw"}},
            "EigwId": {"Value": {"Fn::GetAtt": ["Eigw", "Id"]}}
          }
        }
        """.formatted(vpcId, tier);
    }

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void theGatewayIsRealTaggedRoutableReplacedWithItsVpcAndDeletedWithTheStack() {
        String vpcId = between(ec2("CreateVpc", Map.of("CidrBlock", "10.46.0.0/16")), "<vpcId>", "</vpcId>");
        String otherVpcId = null;
        try {
            otherVpcId = between(ec2("CreateVpc", Map.of("CidrBlock", "10.47.0.0/16")), "<vpcId>", "</vpcId>");
            cloudFormation("CreateStack", template(vpcId, "web"));
            Map<String, String> out = outputs("CREATE_COMPLETE");
            String eigwId = out.get("EigwRef");
            assertTrue(eigwId.startsWith("eigw-"), "Ref must be the gateway id: " + eigwId);
            assertEquals(eigwId, out.get("EigwId"), "Fn::GetAtt Id must be the gateway id");
            String created = describe(eigwId);
            assertTrue(created.contains("<vpcId>" + vpcId + "</vpcId>"), "the gateway must be in its VPC: " + created);
            assertTrue(created.contains("<key>tier</key>") && created.contains("<value>web</value>"),
                    "the template's tags must reach EC2: " + created);
            assertTrue(ec2("DescribeRouteTables", Map.of()).contains(eigwId), "the route must target the gateway");

            cloudFormation("UpdateStack", template(vpcId, "data"));
            assertEquals(eigwId, outputs("UPDATE_COMPLETE").get("EigwRef"), "a tag change must keep the gateway");
            String retagged = describe(eigwId);
            assertTrue(retagged.contains("<value>data</value>") && !retagged.contains("<value>web</value>"),
                    "the tag must change in place: " + retagged);

            cloudFormation("UpdateStack", template(otherVpcId, "data"));
            String replacedId = outputs("UPDATE_COMPLETE").get("EigwRef");
            assertNotEquals(eigwId, replacedId, "a changed VpcId must replace the gateway");
            assertTrue(describe(replacedId).contains("<vpcId>" + otherVpcId + "</vpcId>"));
            assertFalse(describe(eigwId).contains(eigwId), "the displaced gateway must be gone");

            cloudFormation("DeleteStack", null);
            CfnStackWaits.awaitStackDeleted(STACK);
            assertFalse(describe(replacedId).contains(replacedId), "stack delete must remove the gateway");
        } finally {
            // The VPCs go even when the stack cleanup fails, and the second even when the first cannot.
            try {
                cloudFormation("DeleteStack", null);
                CfnStackWaits.awaitStackDeleted(STACK);
            } finally {
                try {
                    ec2("DeleteVpc", Map.of("VpcId", vpcId));
                } finally {
                    if (otherVpcId != null) {
                        ec2("DeleteVpc", Map.of("VpcId", otherVpcId));
                    }
                }
            }
        }
    }

    private static String describe(String eigwId) {
        return ec2("DescribeEgressOnlyInternetGateways", Map.of("EgressOnlyInternetGatewayId.1", eigwId));
    }

    private static Map<String, String> outputs(String expectedStatus) {
        CfnStackWaits.awaitStatus(STACK, expectedStatus);
        String stacks = cfn("DescribeStacks", STACK)
            .header("Authorization", CFN_AUTH)
        .when().post("/").then().statusCode(200)
            .body(containsString("<StackStatus>" + expectedStatus + "</StackStatus>"))
            .extract().asString();
        return XmlParser.extractPairs(stacks, "Outputs", "OutputKey", "OutputValue");
    }

    private static String between(String haystack, String open, String close) {
        int start = haystack.indexOf(open);
        int end = haystack.indexOf(close, start);
        assertTrue(start >= 0 && end > start, "missing " + open + " in " + haystack);
        return haystack.substring(start + open.length(), end);
    }

    private static void cloudFormation(String action, String templateBody) {
        RequestSpecification request = cfn(action, STACK).header("Authorization", CFN_AUTH);
        if (templateBody != null) {
            request.formParam("TemplateBody", templateBody);
        }
        request.when().post("/").then().statusCode(200);
    }

    private static String ec2(String action, Map<String, String> params) {
        RequestSpecification request = given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", EC2_AUTH)
            .formParam("Action", action)
            .formParam("Version", "2016-11-15");
        params.forEach(request::formParam);
        return request.when().post("/").then().statusCode(200).extract().asString();
    }
}
