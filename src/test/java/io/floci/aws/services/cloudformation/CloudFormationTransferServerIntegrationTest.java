package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.XmlParser;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.SecurityGroupIdentifier;

import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class CloudFormationTransferServerIntegrationTest {

    @Inject
    CloudFormationService cloudFormationService;

    private static final String CFN_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20261001/us-east-1/cloudformation/aws4_request";
    private static final String TRANSFER_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20261001/us-east-1/transfer/aws4_request";
    private static final String WEST_CFN_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20261001/us-west-2/cloudformation/aws4_request";
    private static final String WEST_TRANSFER_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20261001/us-west-2/transfer/aws4_request";
    private static final String STACK = "cfn-transfer-server-integration";
    private static final String ROLLBACK_STACK = "cfn-transfer-server-rollback-integration";
    private static final String WEST_STACK = "cfn-transfer-server-west-integration";
    private static final String LEGACY_STACK = "cfn-transfer-server-legacy-integration";
    private static final String VPC_STACK = "cfn-transfer-server-vpc-integration";
    private static final String VPC_ROLLBACK_STACK = "cfn-transfer-server-vpc-rollback-integration";

    private static final String TEMPLATE = """
            {
              "Resources": {
                "Server": {
                  "Type": "AWS::Transfer::Server",
                  "Properties": {
                    %s
                  }
                },
                "Defaulted": {"Type": "AWS::Transfer::Server"}
              },
              "Outputs": {
                "ServerRef": {"Value": {"Ref": "Server"}},
                "ServerId": {"Value": {"Fn::GetAtt": ["Server", "ServerId"]}},
                "ServerArn": {"Value": {"Fn::GetAtt": ["Server", "Arn"]}},
                "ServerState": {"Value": {"Fn::GetAtt": ["Server", "State"]}},
                "DefaultedRef": {"Value": {"Ref": "Defaulted"}},
                "DefaultedId": {"Value": {"Fn::GetAtt": ["Defaulted", "ServerId"]}}
              }
            }
            """;
    private static final String ROLLBACK_TEMPLATE = """
            {
              "Resources": {
                "Server": {"Type":"AWS::Transfer::Server", "Properties":{
                  "LoggingRole":"%s", "Tags":[{"Key":"stage","Value":"%s"}]
                }}%s
              },
              "Outputs": {
                "ServerRef":{"Value":{"Ref":"Server"}},
                "ServerId":{"Value":{"Fn::GetAtt":["Server","ServerId"]}},
                "ServerArn":{"Value":{"Fn::GetAtt":["Server","Arn"]}},
                "ServerState":{"Value":{"Fn::GetAtt":["Server","State"]}}
              }
            }
            """;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void createUpdateAndDeleteBackedServers() {
        cloudFormation("CreateStack", template("role-1", "TransferSecurityPolicy-2023-05", "first"));
        Map<String, String> outputs = outputs("CREATE_COMPLETE");
        String serverId = outputs.get("ServerId");
        String serverArn = outputs.get("ServerArn");
        String defaultedId = outputs.get("DefaultedId");
        assertEquals(serverArn, outputs.get("ServerRef"));
        assertTrue(serverArn.endsWith("server/" + serverId));
        assertTrue(outputs.get("DefaultedRef").endsWith("server/" + defaultedId));
        assertEquals("ONLINE", outputs.get("ServerState"));
        describeServer(serverId)
                .body("Server.ServerId", equalTo(serverId))
                .body("Server.Arn", equalTo(outputs.get("ServerArn")))
                .body("Server.LoggingRole", equalTo("role-1"))
                .body("Server.Tags[0].Key", equalTo("stage"))
                .body("Server.Tags[0].Value", equalTo("first"));
        describeServer(defaultedId)
                .body("Server.Domain", equalTo("S3"))
                .body("Server.EndpointType", equalTo("PUBLIC"))
                .body("Server.IdentityProviderType", equalTo("SERVICE_MANAGED"))
                .body("Server.Protocols", hasItem("SFTP"));
        tagServer(outputs.get("ServerArn"), "external", "keep");

        cloudFormation("UpdateStack", template("role-2", "TransferSecurityPolicy-2020-06", "second"));
        Map<String, String> updatedOutputs = outputs("UPDATE_COMPLETE");
        assertEquals(serverId, updatedOutputs.get("ServerId"));
        assertEquals(serverArn, updatedOutputs.get("ServerRef"));
        assertEquals("ONLINE", updatedOutputs.get("ServerState"));
        StackResource updated = cloudFormationService.describeStackResources(STACK, "us-east-1").stream()
                .filter(resource -> "Server".equals(resource.getLogicalId()))
                .findFirst().orElseThrow();
        assertNull(updated.getAttributes().get("__FlociTransferServerUpdateSnapshot"));
        describeServer(serverId)
                .body("Server.LoggingRole", equalTo("role-2"))
                .body("Server.SecurityPolicyName", equalTo("TransferSecurityPolicy-2020-06"))
                .body("Server.Tags.find { it.Key == 'stage' }.Value", equalTo("second"))
                .body("Server.Tags.find { it.Key == 'external' }.Value", equalTo("keep"));

        cloudFormation("UpdateStack", TEMPLATE.formatted("\"Protocols\": [\"SFTP\"]"));
        assertEquals(serverArn, outputs("UPDATE_COMPLETE").get("ServerRef"));
        describeServer(serverId)
                .body("Server.LoggingRole", nullValue())
                .body("Server.Tags.find { it.Key == 'stage' }", nullValue())
                .body("Server.Tags.find { it.Key == 'external' }.Value", equalTo("keep"))
                .body("Server.SecurityPolicyName", equalTo("TransferSecurityPolicy-2020-06"));

        cloudFormation("DeleteStack", null);
        CfnStackWaits.awaitStackDeleted(STACK);
        describeServer(serverId).statusCode(404);
        describeServer(defaultedId).statusCode(404);
    }

    @Test
    void laterResourceFailureRestoresServerSettings() {
        cloudFormation(ROLLBACK_STACK, "CreateStack",
                ROLLBACK_TEMPLATE.formatted("original-role", "original", ""));
        Map<String, String> created = outputs(ROLLBACK_STACK, "CREATE_COMPLETE");
        String serverId = created.get("ServerId");
        String serverArn = created.get("ServerArn");
        assertEquals(serverArn, created.get("ServerRef"));
        describeServer(serverId).body("Server.Tags.find { it.Key == 'stage' }.Value", equalTo("original"));
        String failingResource = """
                , "BadServer": {
                    "Type":"AWS::Transfer::Server", "DependsOn":"Server",
                    "Properties":{"WorkflowDetails":{}}
                  }
                """;

        cloudFormation(ROLLBACK_STACK, "UpdateStack",
                ROLLBACK_TEMPLATE.formatted("changed-role", "changed", failingResource));
        Map<String, String> restored = outputs(ROLLBACK_STACK, "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(serverArn, restored.get("ServerRef"));
        assertEquals(serverId, restored.get("ServerId"));
        assertEquals("ONLINE", restored.get("ServerState"));
        describeServer(serverId)
                .body("Server.LoggingRole", equalTo("original-role"))
                .body("Server.Tags.find { it.Key == 'stage' }.Value", equalTo("original"));

        cloudFormation(ROLLBACK_STACK, "UpdateStack",
                ROLLBACK_TEMPLATE.formatted("retry-role", "retry", ""));
        Map<String, String> retried = outputs(ROLLBACK_STACK, "UPDATE_COMPLETE");
        assertEquals(serverArn, retried.get("ServerRef"));
        assertEquals(serverId, retried.get("ServerId"));
        describeServer(serverId)
                .body("Server.LoggingRole", equalTo("retry-role"))
                .body("Server.Tags.find { it.Key == 'stage' }.Value", equalTo("retry"));

        cloudFormation(ROLLBACK_STACK, "DeleteStack", null);
        CfnStackWaits.awaitStackDeleted(ROLLBACK_STACK);
        describeServer(serverId).statusCode(404);
    }

    @Test
    void serverFollowsNonDefaultStackRegionThroughLifecycle() {
        cloudFormation(WEST_STACK, "CreateStack", TEMPLATE.formatted("\"LoggingRole\":\"west-original\""),
                WEST_CFN_AUTH);
        Map<String, String> created = outputs(WEST_STACK, "CREATE_COMPLETE", WEST_CFN_AUTH);
        String serverId = created.get("ServerId");
        String serverArn = created.get("ServerArn");
        assertEquals(serverArn, created.get("ServerRef"));
        assertTrue(serverArn.contains(":us-west-2:"));
        assertEquals("ONLINE", created.get("ServerState"));
        describeServer(serverId, WEST_TRANSFER_AUTH)
                .statusCode(200)
                .body("Server.LoggingRole", equalTo("west-original"));
        describeServer(serverId).statusCode(404);

        cloudFormation(WEST_STACK, "UpdateStack", TEMPLATE.formatted("\"LoggingRole\":\"west-updated\""),
                WEST_CFN_AUTH);
        assertEquals(serverArn, outputs(WEST_STACK, "UPDATE_COMPLETE", WEST_CFN_AUTH).get("ServerRef"));
        describeServer(serverId, WEST_TRANSFER_AUTH)
                .statusCode(200)
                .body("Server.LoggingRole", equalTo("west-updated"));
        describeServer(serverId).statusCode(404);

        cloudFormation(WEST_STACK, "DeleteStack", null, WEST_CFN_AUTH);
        CfnStackWaits.awaitStackDeleted(WEST_STACK, WEST_CFN_AUTH);
        describeServer(serverId, WEST_TRANSFER_AUTH).statusCode(404);
    }

    @Test
    void legacyServerIdCanUpdateAndDeleteWithArnRef() {
        cloudFormation(LEGACY_STACK, "CreateStack", TEMPLATE.formatted("\"LoggingRole\":\"legacy-role\""));
        Map<String, String> created = outputs(LEGACY_STACK, "CREATE_COMPLETE");
        String serverId = created.get("ServerId");
        String serverArn = created.get("ServerArn");
        StackResource legacy = cloudFormationService.describeStackResources(LEGACY_STACK, "us-east-1").stream()
                .filter(resource -> "Server".equals(resource.getLogicalId()))
                .findFirst().orElseThrow();
        legacy.setPhysicalId(serverId);
        legacy.getAttributes().remove("State");

        cloudFormation(LEGACY_STACK, "UpdateStack", TEMPLATE.formatted("\"LoggingRole\":\"updated-role\""));
        Map<String, String> updated = outputs(LEGACY_STACK, "UPDATE_COMPLETE");
        assertEquals(serverId, updated.get("ServerId"));
        assertEquals(serverArn, updated.get("ServerRef"));
        assertEquals(serverArn, updated.get("ServerArn"));
        assertEquals("ONLINE", updated.get("ServerState"));
        describeServer(serverId).body("Server.LoggingRole", equalTo("updated-role"));

        cloudFormation(LEGACY_STACK, "DeleteStack", null);
        CfnStackWaits.awaitStackDeleted(LEGACY_STACK);
        describeServer(serverId).statusCode(404);
    }

    @Test
    void stackUpdateMovesTheVpcEndpointToTheTemplatesSecurityGroups() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "000000000000", Region.US_EAST_1)) {
            Network network = network(ec2, "10.93", "update");
            try {
                cloudFormation(VPC_STACK, "CreateStack", vpcTemplate(network, network.first(), ""));
                String serverId = outputs(VPC_STACK, "CREATE_COMPLETE").get("ServerId");
                String endpointId = describeServer(serverId).statusCode(200)
                        .extract().path("Server.EndpointDetails.VpcEndpointId");

                cloudFormation(VPC_STACK, "UpdateStack", vpcTemplate(network, network.second(), ""));
                outputs(VPC_STACK, "UPDATE_COMPLETE");

                describeServer(serverId).statusCode(200)
                        .body("Server.EndpointDetails.VpcEndpointId", equalTo(endpointId));
                assertEquals(List.of(network.second()), endpointGroups(ec2, endpointId));
            } finally {
                deleteNetwork(ec2, VPC_STACK, network);
            }
        }
    }

    @Test
    void stackUpdateRollbackRestoresTheVpcEndpointsSecurityGroups() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "000000000000", Region.US_EAST_1)) {
            Network network = network(ec2, "10.94", "rollback");
            try {
                cloudFormation(VPC_ROLLBACK_STACK, "CreateStack", vpcTemplate(network, null, ""));
                String serverId = outputs(VPC_ROLLBACK_STACK, "CREATE_COMPLETE").get("ServerId");
                String endpointId = describeServer(serverId).statusCode(200)
                        .extract().path("Server.EndpointDetails.VpcEndpointId");
                List<String> originalGroups = endpointGroups(ec2, endpointId);
                assertFalse(originalGroups.contains(network.first()));

                cloudFormation(VPC_ROLLBACK_STACK, "UpdateStack", vpcTemplate(network, network.first(), """
                        , "BadServer": {
                            "Type":"AWS::Transfer::Server", "DependsOn":"Server",
                            "Properties":{"WorkflowDetails":{}}
                          }
                        """));
                outputs(VPC_ROLLBACK_STACK, "UPDATE_ROLLBACK_COMPLETE");

                assertEquals(originalGroups, endpointGroups(ec2, endpointId));
            } finally {
                deleteNetwork(ec2, VPC_ROLLBACK_STACK, network);
            }
        }
    }

    private record Network(String vpcId, String subnetId, String first, String second) {
    }

    private static Network network(Ec2Client ec2, String prefix, String name) {
        String vpcId = ec2.createVpc(request -> request.cidrBlock(prefix + ".0.0/16")).vpc().vpcId();
        String subnetId = ec2.createSubnet(request -> request.vpcId(vpcId).cidrBlock(prefix + ".1.0/24"))
                .subnet().subnetId();
        String first = ec2.createSecurityGroup(request -> request.vpcId(vpcId)
                .groupName("cfn-transfer-" + name + "-first").description("first")).groupId();
        String second = ec2.createSecurityGroup(request -> request.vpcId(vpcId)
                .groupName("cfn-transfer-" + name + "-second").description("second")).groupId();
        return new Network(vpcId, subnetId, first, second);
    }

    private static void deleteNetwork(Ec2Client ec2, String stack, Network network) {
        CfnStackWaits.deleteStack(stack, CFN_AUTH);
        ec2.deleteSecurityGroup(request -> request.groupId(network.first()));
        ec2.deleteSecurityGroup(request -> request.groupId(network.second()));
        ec2.deleteSubnet(request -> request.subnetId(network.subnetId()));
        ec2.deleteVpc(request -> request.vpcId(network.vpcId()));
    }

    private static String vpcTemplate(Network network, String groupId, String extraResources) {
        String groups = groupId == null ? "" : ", \"SecurityGroupIds\": [\"" + groupId + "\"]";
        return """
                {
                  "Resources": {
                    "Server": {"Type":"AWS::Transfer::Server", "Properties":{
                      "EndpointType":"VPC",
                      "EndpointDetails":{"VpcId":"%s", "SubnetIds":["%s"]%s}
                    }}%s
                  },
                  "Outputs": {"ServerId":{"Value":{"Fn::GetAtt":["Server","ServerId"]}}}
                }
                """.formatted(network.vpcId(), network.subnetId(), groups, extraResources);
    }

    private static List<String> endpointGroups(Ec2Client ec2, String endpointId) {
        return ec2.describeVpcEndpoints(request -> request.vpcEndpointIds(endpointId)).vpcEndpoints().getFirst()
                .groups().stream().map(SecurityGroupIdentifier::groupId).toList();
    }

    private static String template(String role, String policy, String stage) {
        return TEMPLATE.formatted("\"Protocols\": [\"SFTP\"], "
                + "\"LoggingRole\": \"" + role + "\", "
                + "\"SecurityPolicyName\": \"" + policy + "\", "
                + "\"Tags\": [{\"Key\":\"stage\",\"Value\":\"" + stage + "\"}]");
    }

    private static void cloudFormation(String action, String template) {
        cloudFormation(STACK, action, template);
    }

    private static void cloudFormation(String stack, String action, String template) {
        cloudFormation(stack, action, template, CFN_AUTH);
    }

    private static void cloudFormation(String stack, String action, String template, String authorization) {
        RequestSpecification request = given()
                .contentType("application/x-www-form-urlencoded")
                .header("Authorization", authorization)
                .formParam("Action", action)
                .formParam("StackName", stack);
        if (template != null) {
            request.formParam("TemplateBody", template);
        }
        request.when().post("/").then().statusCode(200);
    }

    private static Map<String, String> outputs(String expectedStatus) {
        return outputs(STACK, expectedStatus);
    }

    private static Map<String, String> outputs(String stack, String expectedStatus) {
        return outputs(stack, expectedStatus, CFN_AUTH);
    }

    private static Map<String, String> outputs(String stack, String expectedStatus, String authorization) {
        CfnStackWaits.StackState state = CfnStackWaits.awaitTerminal(stack, authorization);
        assertEquals(expectedStatus, state.status(), state.reason());
        String xml = given()
                .contentType("application/x-www-form-urlencoded")
                .header("Authorization", authorization)
                .formParam("Action", "DescribeStacks")
                .formParam("StackName", stack)
                .when().post("/").then().statusCode(200).extract().asString();
        return XmlParser.extractPairs(xml, "Outputs", "OutputKey", "OutputValue");
    }

    private static ValidatableResponse describeServer(String serverId) {
        return describeServer(serverId, TRANSFER_AUTH);
    }

    private static ValidatableResponse describeServer(String serverId, String authorization) {
        return given()
                .header("Authorization", authorization)
                .header("X-Amz-Target", "TransferService.DescribeServer")
                .contentType("application/x-amz-json-1.1")
                .body("{\"ServerId\":\"" + serverId + "\"}")
                .when().post("/").then();
    }

    private static void tagServer(String arn, String key, String value) {
        given()
                .header("Authorization", TRANSFER_AUTH)
                .header("X-Amz-Target", "TransferService.TagResource")
                .contentType("application/x-amz-json-1.1")
                .body("{\"Arn\":\"" + arn + "\",\"Tags\":[{\"Key\":\"" + key
                        + "\",\"Value\":\"" + value + "\"}]}")
                .when().post("/").then().statusCode(200);
    }
}
