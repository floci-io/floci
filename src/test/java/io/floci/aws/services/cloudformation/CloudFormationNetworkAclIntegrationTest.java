package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;

/**
 * End-to-end check that CloudFormation provisions the network ACL family
 * (issue #2000): a custom ACL with an entry, and a subnet moved onto it via
 * SubnetNetworkAclAssociation. Metadata-only — Docker-free.
 */
@QuarkusTest
class CloudFormationNetworkAclIntegrationTest {

    private static final String CFN_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/cloudformation/aws4_request";
    private static final String EC2_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/ec2/aws4_request";

    @Test
    void aclEntryAndSubnetAssociationProvision() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-nacl-stack-" + suffix;

        String template = """
                {
                  "Resources": {
                    "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.70.0.0/16"}},
                    "Subnet": {
                      "Type": "AWS::EC2::Subnet",
                      "Properties": {"VpcId": {"Ref": "Vpc"}, "CidrBlock": "10.70.1.0/24"}
                    },
                    "Acl": {"Type": "AWS::EC2::NetworkAcl", "Properties": {"VpcId": {"Ref": "Vpc"}}},
                    "DenyAllInbound": {
                      "Type": "AWS::EC2::NetworkAclEntry",
                      "Properties": {
                        "NetworkAclId": {"Ref": "Acl"},
                        "RuleNumber": 100,
                        "Protocol": "6",
                        "RuleAction": "deny",
                        "CidrBlock": "0.0.0.0/0",
                        "PortRange": {"From": 22, "To": 22}
                      }
                    },
                    "Assoc": {
                      "Type": "AWS::EC2::SubnetNetworkAclAssociation",
                      "Properties": {
                        "SubnetId": {"Ref": "Subnet"},
                        "NetworkAclId": {"Ref": "Acl"}
                      }
                    }
                  },
                  "Outputs": {
                    "AclId": {"Value": {"Ref": "Acl"}},
                    "SubnetId": {"Value": {"Ref": "Subnet"}}
                  }
                }
                """;

        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "CreateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", template)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE", CFN_AUTH);
        XmlPath stack = given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStacks")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<StackStatus>CREATE_COMPLETE</StackStatus>"))
            .extract().xmlPath();

        String outputs = "DescribeStacksResponse.DescribeStacksResult.Stacks.member.Outputs.member";
        String aclId = stack.getString(outputs + ".find { it.OutputKey == 'AclId' }.OutputValue");
        String subnetId = stack.getString(outputs + ".find { it.OutputKey == 'SubnetId' }.OutputValue");

        // The custom ACL carries the deny entry and the subnet's association.
        describeNetworkAcl(aclId)
            .body("DescribeNetworkAclsResponse.networkAclSet.item[0].networkAclId", equalTo(aclId))
            .body(containsString("<ruleNumber>100</ruleNumber>"))
            .body(containsString("deny"))
            .body(containsString(subnetId));

        // Deleting the stack reverts the subnet to the default ACL and removes the custom one.
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "DeleteStack")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        await("network ACL " + aclId + " to be deleted").atMost(Duration.ofSeconds(5))
                .pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(50))
                .until(() -> describeNetworkAcl(aclId).extract().xmlPath()
                        .getList("DescribeNetworkAclsResponse.networkAclSet.item.networkAclId", String.class), empty());
    }

    private static ValidatableResponse describeNetworkAcl(String aclId) {
        return given()
            .formParam("Action", "DescribeNetworkAcls")
            .formParam("Filter.1.Name", "network-acl-id")
            .formParam("Filter.1.Value.1", aclId)
            .header("Authorization", EC2_AUTH)
        .when().post("/")
        .then().statusCode(200);
    }
}
