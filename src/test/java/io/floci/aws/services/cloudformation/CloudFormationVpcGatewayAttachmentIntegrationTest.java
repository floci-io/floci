package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;

/**
 * End-to-end check that CloudFormation provisions AWS::EC2::VPCGatewayAttachment for real
 * (issue #1970): the internet gateway ends up attached to the VPC in Ec2Service, and
 * DeleteStack detaches it. Metadata-only resources, so the test is Docker-free.
 */
@QuarkusTest
class CloudFormationVpcGatewayAttachmentIntegrationTest {

    private static final String CFN_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/cloudformation/aws4_request";
    private static final String EC2_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/ec2/aws4_request";

    @Test
    void createStackAttachesInternetGatewayToVpc() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-vpcgw-stack-" + suffix;

        String template = """
                {
                  "Resources": {
                    "Vpc": {
                      "Type": "AWS::EC2::VPC",
                      "Properties": {"CidrBlock": "10.42.0.0/16"}
                    },
                    "Igw": {"Type": "AWS::EC2::InternetGateway"},
                    "Attachment": {
                      "Type": "AWS::EC2::VPCGatewayAttachment",
                      "Properties": {
                        "VpcId": {"Ref": "Vpc"},
                        "InternetGatewayId": {"Ref": "Igw"}
                      }
                    }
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

        String resourcesXml = given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStackResources")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().asString();

        String vpcId = physicalIdByLogicalId(resourcesXml, "Vpc");
        String igwId = physicalIdByLogicalId(resourcesXml, "Igw");

        assertThat(attachedVpcIds(igwId), hasItem(vpcId));

        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "DeleteStack")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        await("gateway " + igwId + " to detach from VPC " + vpcId)
                .atMost(Duration.ofSeconds(10)).pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(50))
                .until(() -> attachedVpcIds(igwId), not(hasItem(vpcId)));
    }

    @Test
    void updateSwappingTheGatewayMovesTheAttachment() {
        runAttachmentUpdate("Igw1", "Vpc1", "Igw2", "Vpc1");
    }

    @Test
    void updateSwappingTheVpcMovesTheAttachment() {
        runAttachmentUpdate("Igw1", "Vpc1", "Igw1", "Vpc2");
    }

    /** Creates a stack attaching the old pair, updates it to the new pair, and reads the result back. */
    private void runAttachmentUpdate(String oldIgw, String oldVpc, String newIgw, String newVpc) {
        String stackName = "cfn-vpcgw-upd-" + Long.toString(System.nanoTime(), 36);

        try {
            stackCall("CreateStack", stackName, attachmentTemplate(oldIgw, oldVpc));
            CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE", CFN_AUTH);
            stackCall("UpdateStack", stackName, attachmentTemplate(newIgw, newVpc));
            CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE", CFN_AUTH);

            String resourcesXml = given()
                .contentType("application/x-www-form-urlencoded")
                .header("Authorization", CFN_AUTH)
                .formParam("Action", "DescribeStackResources")
                .formParam("StackName", stackName)
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .extract().asString();

            String vpcId = physicalIdByLogicalId(resourcesXml, newVpc);
            String igwId = physicalIdByLogicalId(resourcesXml, newIgw);
            assertThat(attachedVpcIds(igwId), hasItem(vpcId));

            // The superseded pair is released; the superseded gateway must still exist (describe answers 200).
            if (!oldIgw.equals(newIgw)) {
                assertThat(attachedVpcIds(physicalIdByLogicalId(resourcesXml, oldIgw)), not(hasItem(vpcId)));
            } else {
                assertThat(attachedVpcIds(igwId), not(hasItem(physicalIdByLogicalId(resourcesXml, oldVpc))));
            }
        } finally {
            // Best effort: a cleanup failure must not replace the assertion failure above.
            try {
                stackCall("DeleteStack", stackName, null);
            } catch (AssertionError ignored) {
                // nothing to do
            }
        }
    }

    private static String attachmentTemplate(String igwLogicalId, String vpcLogicalId) {
        return """
                {
                  "Resources": {
                    "Vpc1": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.43.0.0/16"}},
                    "Vpc2": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.44.0.0/16"}},
                    "Igw1": {"Type": "AWS::EC2::InternetGateway"},
                    "Igw2": {"Type": "AWS::EC2::InternetGateway"},
                    "Attachment": {
                      "Type": "AWS::EC2::VPCGatewayAttachment",
                      "Properties": {
                        "VpcId": {"Ref": "%s"},
                        "InternetGatewayId": {"Ref": "%s"}
                      }
                    }
                  }
                }
                """.formatted(vpcLogicalId, igwLogicalId);
    }

    private static void stackCall(String action, String stackName, String template) {
        RequestSpecification request = given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", action)
            .formParam("StackName", stackName);
        if (template != null) {
            request = request.formParam("TemplateBody", template);
        }
        request
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    private static List<String> attachedVpcIds(String igwId) {
        return given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", EC2_AUTH)
            .formParam("Action", "DescribeInternetGateways")
            .formParam("Filter.1.Name", "internet-gateway-id")
            .formParam("Filter.1.Value.1", igwId)
            .formParam("Version", "2016-11-15")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().xmlPath().getList(
                "DescribeInternetGatewaysResponse.internetGatewaySet.item.attachmentSet.item.vpcId", String.class);
    }

    private static String physicalIdByLogicalId(String xml, String logicalId) {
        String logicalMarker = "<LogicalResourceId>" + logicalId + "</LogicalResourceId>";
        int logicalIdx = xml.indexOf(logicalMarker);
        assertThat("logical id '" + logicalId + "' present in DescribeStackResources output",
                logicalIdx, not(equalTo(-1)));
        int memberStart = xml.lastIndexOf("<member>", logicalIdx);
        int memberEnd = xml.indexOf("</member>", logicalIdx);
        String member = xml.substring(memberStart, memberEnd);
        String physicalOpen = "<PhysicalResourceId>";
        int pStart = member.indexOf(physicalOpen) + physicalOpen.length();
        int pEnd = member.indexOf("</PhysicalResourceId>");
        return member.substring(pStart, pEnd);
    }
}
