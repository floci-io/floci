package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.XmlParser;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end check that CloudFormation provisions {@code AWS::Lambda::MicrovmImage} and
 * {@code AWS::Lambda::NetworkConnector} into the real MicroVMs service. The template mirrors
 * the shape chant's MicrovmApp composite emits: the image's EgressNetworkConnectors reference
 * the connector's Arn via Fn::GetAtt, and the connector's configuration nests under
 * Configuration.VpcEgressConfiguration.
 */
@QuarkusTest
class CloudFormationLambdaMicrovmsIntegrationTest {

    private static final String CFN_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/cloudformation/aws4_request";

    @ParameterizedTest
    @CsvSource(delimiter = ';', textBlock = """
            [subnet-a, subnet-b]             ; [sg-a, sg-b]
            !Split [',', 'subnet-a,subnet-b'] ; !Ref Groups
            [!Split ['|', 'subnet-a|subnet-b']] ; [!Split ['|', 'sg-a|sg-b']]
            """)
    void connectorResolvesVpcListsOnCreateAndUpdate(String subnets, String groups) {
        String stackName = "connector-lists-" + Long.toString(System.nanoTime(), 36);
        String create = connectorTemplate(stackName, subnets, groups, "[MicroVm]");
        try (CloudFormationClient client = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1)) {
            client.createStack(request -> request.stackName(stackName).templateBody(create));
            try {
                Stack created = CfnStackWaits.awaitStatus(client, stackName, "CREATE_COMPLETE");
                String arn = CfnStackWaits.output(created, "ConnectorArn");
                assertVpcLists(arn, List.of("subnet-a", "subnet-b"), List.of("sg-a", "sg-b"));

                String update = connectorTemplate(stackName, "!Ref Subnets", "!Split [',', 'sg-c,sg-d']", "[MicroVm]");
                Stack updated = CfnStackWaits.updateStack(client, stackName, update, "UPDATE_COMPLETE");
                assertEquals(arn, CfnStackWaits.output(updated, "ConnectorArn"));
                assertVpcLists(arn, List.of("subnet-c", "subnet-d"), List.of("sg-c", "sg-d"));
            } finally {
                CfnStackWaits.deleteStack(client, stackName);
            }
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = ';', textBlock = """
            subnet-a ; [sg-a] ; [MicroVm] ; Property [SubnetIds] expected type: JSONArray, found: String
            [subnet-a] ; sg-a ; [MicroVm] ; Property [SecurityGroupIds] expected type: JSONArray, found: String
            [subnet-a] ; [sg-a] ; MicroVm ; Property [AssociatedComputeResourceTypes] expected type: JSONArray, found: String
            [] ; [sg-a] ; [MicroVm] ; SubnetIds must contain between 1 and 16 entries
            !Split [',', 'a,b,c,d,e,f,g,h,i,j,k,l,m,n,o,p,q'] ; [sg-a] ; [MicroVm] ; SubnetIds must contain between 1 and 16 entries
            """)
    void connectorRejectsInvalidVpcLists(String subnets, String groups, String types, String expectedReason) {
        String stackName = "connector-invalid-" + Long.toString(System.nanoTime(), 36);
        String template = connectorTemplate(stackName, subnets, groups, types);
        try (CloudFormationClient client = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1)) {
            client.createStack(request -> request.stackName(stackName).templateBody(template));
            try {
                CfnStackWaits.awaitStatus(client, stackName, "ROLLBACK_COMPLETE");
                String reason = CfnStackWaits.failedResourceReason(stackName, CFN_AUTH);
                assertEquals(expectedReason, reason);
            } finally {
                CfnStackWaits.deleteStack(client, stackName);
            }
        }
    }

    private static String connectorTemplate(String name, String subnets, String groups, String types) {
        return """
                Parameters:
                  Subnets: {Type: CommaDelimitedList, Default: 'subnet-c,subnet-d'}
                  Groups: {Type: CommaDelimitedList, Default: 'sg-a,sg-b'}
                Resources:
                  Connector:
                    Type: AWS::Lambda::NetworkConnector
                    Properties:
                      Name: %s
                      OperatorRole: arn:aws:iam::000000000000:role/connector-operator
                      Configuration:
                        VpcEgressConfiguration:
                          NetworkProtocol: IPv4
                          AssociatedComputeResourceTypes: %s
                          SubnetIds: %s
                          SecurityGroupIds: %s
                Outputs:
                  ConnectorArn: {Value: !Ref Connector}
                """.formatted(name, types, subnets, groups);
    }

    private static void assertVpcLists(String arn, List<String> subnets, List<String> groups) {
        given().get("/2026-04-04/network-connectors/" + arn).then()
                .statusCode(200)
                .body("Configuration.VpcEgressConfiguration.SubnetIds", equalTo(subnets))
                .body("Configuration.VpcEgressConfiguration.SecurityGroupIds", equalTo(groups));
    }

    @Test
    void createStackProvisionsImageAndConnector() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String imageName = "cfn-microvm-image-" + suffix;
        String connectorName = "cfn-microvm-connector-" + suffix;
        String stackName = "cfn-microvm-stack-" + suffix;

        String template = """
                {
                  "Resources": {
                    "Connector": {
                      "Type": "AWS::Lambda::NetworkConnector",
                      "Properties": {
                        "Name": "%s",
                        "OperatorRole": "arn:aws:iam::000000000000:role/cfn-microvm-connector-operator",
                        "Configuration": {
                          "VpcEgressConfiguration": {
                            "AssociatedComputeResourceTypes": ["MicroVm"],
                            "SubnetIds": ["subnet-0cfn000000000001"],
                            "SecurityGroupIds": ["sg-0cfn000000000001"],
                            "NetworkProtocol": "IPv4"
                          }
                        }
                      }
                    },
                    "Image": {
                      "Type": "AWS::Lambda::MicrovmImage",
                      "Properties": {
                        "Name": "%s",
                        "BaseImageArn": "arn:aws:lambda:us-east-1:aws:microvm-image:al2023-1",
                        "BuildRoleArn": "arn:aws:iam::000000000000:role/cfn-microvm-build",
                        "CodeArtifact": { "Uri": "s3://cfn-bucket/context.zip" },
                        "Description": "cfn e2e image",
                        "EgressNetworkConnectors": [{"Fn::GetAtt": ["Connector", "Arn"]}],
                        "CpuConfigurations": [{"Architecture": "ARM_64"}],
                        "Resources": [{"MinimumMemoryInMiB": 2048}]
                      }
                    }
                  },
                  "Outputs": {
                    "ImageArn": {"Value": {"Fn::GetAtt": ["Image", "ImageArn"]}},
                    "ConnectorArn": {"Value": {"Fn::GetAtt": ["Connector", "Arn"]}}
                  }
                }
                """.formatted(connectorName, imageName);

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
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStacks")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<StackStatus>CREATE_COMPLETE</StackStatus>"))
            .body(containsString(":microvm-image:" + imageName))
            .body(containsString(":network-connector:nc-"));

        // Both resources really exist in the MicroVMs service.
        given()
            .when()
            .get("/2025-09-09/microvm-images/" + imageName)
            .then()
            .statusCode(200)
            .body("state", equalTo("CREATED"))
            .body("latestActiveImageVersion", equalTo("1.0"));

        // Delete the stack and both resources go away.
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "DeleteStack")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        await().untilAsserted(() ->
                given()
                        .when()
                        .get("/2025-09-09/microvm-images/" + imageName)
                        .then()
                        .statusCode(404));
    }

    @Test
    void refReturnsTheArnsAndAnUpdateKeepsTheConnector() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-microvm-ref-" + suffix;
        String connectorName = "cfn-microvm-ref-connector-" + suffix;

        cloudFormation(stackName, "CreateStack", refTemplate(connectorName, "subnet-0cfn000000000001"));
        Map<String, String> created = outputs(describeStacks(stackName, "CREATE_COMPLETE"));
        String connectorArn = created.get("ConnectorArn");
        assertTrue(connectorArn.contains(":network-connector:nc-"), connectorArn);
        assertEquals(connectorArn, created.get("ConnectorRef"), "Ref is the connector ARN, its primaryIdentifier");
        assertEquals(created.get("ImageArn"), created.get("ImageRef"), "Ref is the image ARN, its primaryIdentifier");
        assertEquals(connectorArn + ":1", created.get("ConnectorLatestVersionArn"));

        cloudFormation(stackName, "UpdateStack", refTemplate(connectorName, "subnet-0cfn000000000002"));
        Map<String, String> updated = outputs(describeStacks(stackName, "UPDATE_COMPLETE"));
        assertEquals(connectorArn, updated.get("ConnectorRef"), "a subnet change updates the connector in place");
        assertEquals(connectorArn + ":2", updated.get("ConnectorLatestVersionArn"));
        given()
            .when()
            .get("/2026-04-04/network-connectors/" + connectorArn)
            .then()
            .statusCode(200)
            .body("Name", equalTo(connectorName))
            .body("Configuration.VpcEgressConfiguration.SubnetIds[0]", equalTo("subnet-0cfn000000000002"));

        cloudFormation(stackName, "DeleteStack", null);
        await().untilAsserted(() ->
                given()
                        .when()
                        .get("/2026-04-04/network-connectors/" + connectorArn)
                        .then()
                        .statusCode(404));
    }

    @Test
    void latestVersionIsAnIntegerSoAStringOutputFailsTheStack() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-microvm-version-" + suffix;
        String connectorName = "cfn-microvm-version-connector-" + suffix;
        String template = """
                {
                  "Resources": {
                    "Connector": {
                      "Type": "AWS::Lambda::NetworkConnector",
                      "Properties": {
                        "Name": "%s",
                        "OperatorRole": "arn:aws:iam::000000000000:role/cfn-microvm-connector-operator",
                        "Configuration": {
                          "VpcEgressConfiguration": {
                            "AssociatedComputeResourceTypes": ["WebFunction"],
                            "SubnetIds": ["subnet-0cfn000000000001"],
                            "SecurityGroupIds": ["sg-0cfn000000000001"],
                            "NetworkProtocol": "IPv4"
                          }
                        }
                      }
                    }
                  },
                  "Outputs": {
                    "LatestVersion": {"Value": {"Fn::GetAtt": ["Connector", "LatestVersion"]}}
                  }
                }
                """.formatted(connectorName);

        cloudFormation(stackName, "CreateStack", template);
        CfnStackWaits.StackState state = CfnStackWaits.awaitTerminal(stackName, CFN_AUTH);
        assertEquals("ROLLBACK_COMPLETE", state.status(), state.reason());
        given()
            .when()
            .get("/2026-04-04/network-connectors/" + connectorName)
            .then()
            .statusCode(404);

        cloudFormation(stackName, "DeleteStack", null);
        CfnStackWaits.awaitStackDeleted(stackName, CFN_AUTH);
    }

    private static String refTemplate(String connectorName, String subnetId) {
        return """
                {
                  "Resources": {
                    "Connector": {
                      "Type": "AWS::Lambda::NetworkConnector",
                      "Properties": {
                        "Name": "%s",
                        "OperatorRole": "arn:aws:iam::000000000000:role/cfn-microvm-connector-operator",
                        "Configuration": {
                          "VpcEgressConfiguration": {
                            "AssociatedComputeResourceTypes": ["MicroVm"],
                            "SubnetIds": ["%s"],
                            "SecurityGroupIds": ["sg-0cfn000000000001"],
                            "NetworkProtocol": "IPv4"
                          }
                        }
                      }
                    },
                    "Image": {
                      "Type": "AWS::Lambda::MicrovmImage",
                      "Properties": {
                        "BaseImageArn": "arn:aws:lambda:us-east-1:aws:microvm-image:al2023-1",
                        "BuildRoleArn": "arn:aws:iam::000000000000:role/cfn-microvm-build",
                        "CodeArtifact": { "Uri": "s3://cfn-bucket/context.zip" },
                        "Description": "cfn ref image"
                      }
                    }
                  },
                  "Outputs": {
                    "ImageRef": {"Value": {"Ref": "Image"}},
                    "ImageArn": {"Value": {"Fn::GetAtt": ["Image", "ImageArn"]}},
                    "ConnectorRef": {"Value": {"Ref": "Connector"}},
                    "ConnectorArn": {"Value": {"Fn::GetAtt": ["Connector", "Arn"]}},
                    "ConnectorLatestVersionArn": {"Value": {"Fn::GetAtt": ["Connector", "LatestVersionArn"]}}
                  }
                }
                """.formatted(connectorName, subnetId);
    }

    private static void cloudFormation(String stackName, String action, String templateBody) {
        if (templateBody == null) {
            given()
                .contentType("application/x-www-form-urlencoded")
                .header("Authorization", CFN_AUTH)
                .formParam("Action", action)
                .formParam("StackName", stackName)
            .when().post("/").then().statusCode(200);
            return;
        }
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", action)
            .formParam("StackName", stackName)
            .formParam("TemplateBody", templateBody)
        .when().post("/").then().statusCode(200);
    }

    private static String describeStacks(String stackName, String expectedStatus) {
        CfnStackWaits.awaitStatus(stackName, expectedStatus, CFN_AUTH);
        return given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStacks")
            .formParam("StackName", stackName)
        .when().post("/").then().statusCode(200)
            .body(containsString("<StackStatus>" + expectedStatus + "</StackStatus>"))
            .extract().asString();
    }

    private static Map<String, String> outputs(String describeStacksXml) {
        return XmlParser.extractPairs(describeStacksXml, "Outputs", "OutputKey", "OutputValue");
    }
}
