package io.floci.aws.services.codedeploy;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.*;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.codedeploy.CodeDeployClient;
import software.amazon.awssdk.services.codedeploy.model.InvalidNextTokenException;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.RestAssuredJsonUtils.awsAction;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class CodeDeployServerIntegrationTest {

    private static final String CT = "application/x-amz-json-1.1";
    private static final String EC2_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/ec2/aws4_request";
    private static final String CODEDEPLOY_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/codedeploy/aws4_request";

    private static String deploymentId;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    // ── On-premises instance CRUD ──────────────────────────────────────────

    @Test
    @Order(1)
    void registerOnPremisesInstance() {
        given()
                .contentType(CT)
                .header("X-Amz-Target", "CodeDeploy_20141006.RegisterOnPremisesInstance")
                .body("""
                        {
                          "instanceName": "on-prem-test-1",
                          "iamUserArn": "arn:aws:iam::000000000000:user/codedeploy-agent"
                        }
                        """)
                .when().post("/")
                .then().statusCode(200);
    }

    @Test
    @Order(2)
    void getOnPremisesInstance() {
        given()
                .contentType(CT)
                .header("X-Amz-Target", "CodeDeploy_20141006.GetOnPremisesInstance")
                .body("{\"instanceName\":\"on-prem-test-1\"}")
                .when().post("/")
                .then().statusCode(200)
                .body("instanceInfo.instanceName", equalTo("on-prem-test-1"))
                .body("instanceInfo.registrationStatus", equalTo("Registered"))
                .body("instanceInfo.iamUserArn", equalTo("arn:aws:iam::000000000000:user/codedeploy-agent"));
    }

    @Test
    @Order(3)
    void addTagsToOnPremisesInstance() {
        given()
                .contentType(CT)
                .header("X-Amz-Target", "CodeDeploy_20141006.AddTagsToOnPremisesInstances")
                .body("""
                        {
                          "instanceNames": ["on-prem-test-1"],
                          "tags": [{"Key": "Env", "Value": "test"}, {"Key": "Role", "Value": "web"}]
                        }
                        """)
                .when().post("/")
                .then().statusCode(200);
    }

    @Test
    @Order(4)
    void listOnPremisesInstancesRegistered() {
        given()
                .contentType(CT)
                .header("X-Amz-Target", "CodeDeploy_20141006.ListOnPremisesInstances")
                .body("{\"registrationStatus\":\"Registered\"}")
                .when().post("/")
                .then().statusCode(200)
                .body("instanceNames", hasItem("on-prem-test-1"));
    }

    @Test
    @Order(5)
    void batchGetOnPremisesInstances() {
        given()
                .contentType(CT)
                .header("X-Amz-Target", "CodeDeploy_20141006.BatchGetOnPremisesInstances")
                .body("{\"instanceNames\":[\"on-prem-test-1\",\"gone\"]}")
                .when().post("/")
                .then().statusCode(200)
                .body("keySet()", contains("instanceInfos"))
                .body("instanceInfos", hasSize(1))
                .body("instanceInfos[0].instanceName", equalTo("on-prem-test-1"))
                .body("instanceInfos[0].registrationStatus", equalTo("Registered"));
    }

    @Test
    @Order(6)
    void removeTagsFromOnPremisesInstance() {
        given()
                .contentType(CT)
                .header("X-Amz-Target", "CodeDeploy_20141006.RemoveTagsFromOnPremisesInstances")
                .body("""
                        {
                          "instanceNames": ["on-prem-test-1"],
                          "tags": [{"Key": "Role", "Value": "web"}]
                        }
                        """)
                .when().post("/")
                .then().statusCode(200);
    }

    // ── Server platform deployment ─────────────────────────────────────────

    @Test
    @Order(7)
    void createServerApplication() {
        given()
                .contentType(CT)
                .header("X-Amz-Target", "CodeDeploy_20141006.CreateApplication")
                .body("{\"applicationName\":\"server-test-app\",\"computePlatform\":\"Server\"}")
                .when().post("/")
                .then().statusCode(200)
                .body("applicationId", notNullValue());
    }

    @Test
    @Order(8)
    void createServerDeploymentGroup() {
        given()
                .contentType(CT)
                .header("X-Amz-Target", "CodeDeploy_20141006.CreateDeploymentGroup")
                .body("""
                        {
                          "applicationName": "server-test-app",
                          "deploymentGroupName": "server-test-group",
                          "deploymentConfigName": "CodeDeployDefault.AllAtOnce",
                          "serviceRoleArn": "arn:aws:iam::000000000000:role/CodeDeployRole",
                          "onPremisesInstanceTagFilters": [{"Key": "Env", "Value": "test", "Type": "KEY_AND_VALUE"}]
                        }
                        """)
                .when().post("/")
                .then().statusCode(200)
                .body("deploymentGroupId", notNullValue());
    }

    @Test
    @Order(9)
    void createServerDeployment() {
        // on-prem-test-1 is not SSM-registered, so this AppSpec declares no hooks to run.
        String appSpec = """
                os: linux
                """;

        String escapedAppSpec = appSpec.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");

        deploymentId = given()
                .contentType(CT)
                .header("X-Amz-Target", "CodeDeploy_20141006.CreateDeployment")
                .body("""
                        {
                          "applicationName": "server-test-app",
                          "deploymentGroupName": "server-test-group",
                          "description": "Test server deployment",
                          "revision": {
                            "revisionType": "AppSpecContent",
                            "appSpecContent": {
                              "content": "%s"
                            }
                          }
                        }
                        """.formatted(escapedAppSpec))
                .when().post("/")
                .then().statusCode(200)
                .body("deploymentId", notNullValue())
                .extract().jsonPath().getString("deploymentId");
    }

    @Test
    @Order(10)
    void getServerDeploymentCompletesSuccessfully() {
        CodeDeployTestWaits.awaitTerminal(deploymentId, Duration.ofSeconds(5))
                .then().body("deploymentInfo.status", equalTo("Succeeded"));
    }

    @Test
    @Order(11)
    void listDeploymentTargetsForServerDeployment() {
        given()
                .contentType(CT)
                .header("X-Amz-Target", "CodeDeploy_20141006.ListDeploymentTargets")
                .body("{\"deploymentId\":\"" + deploymentId + "\"}")
                .when().post("/")
                .then().statusCode(200)
                .body("targetIds", hasItem("on-prem-test-1"));

        try (CodeDeployClient client = AwsTestClients.create(CodeDeployClient.builder(), "test", Region.US_EAST_1)) {
            assertEquals(List.of(), client.listDeploymentTargets(request -> request.deploymentId(deploymentId)
                    .targetFiltersWithStrings(Map.of("TargetStatus", List.of("Failed")))).targetIds());
            assertThrows(InvalidNextTokenException.class, () -> client.listDeploymentTargets(request ->
                    request.deploymentId(deploymentId).nextToken("broken")));
        }
    }

    @Test
    @Order(12)
    void batchGetDeploymentTargetsForServer() {
        given()
                .contentType(CT)
                .header("X-Amz-Target", "CodeDeploy_20141006.BatchGetDeploymentTargets")
                .body("""
                        {
                          "deploymentId": "%s",
                          "targetIds": ["on-prem-test-1"]
                        }
                        """.formatted(deploymentId))
                .when().post("/")
                .then().statusCode(200)
                .body("deploymentTargets", hasSize(1))
                .body("deploymentTargets[0].deploymentTargetType", equalTo("InstanceTarget"))
                .body("deploymentTargets[0].instanceTarget.targetId", equalTo("on-prem-test-1"))
                .body("deploymentTargets[0].instanceTarget.status", equalTo("Succeeded"));

        awsAction("CodeDeploy_20141006", "GetDeploymentTarget",
                "{\"deploymentId\":\"" + deploymentId + "\",\"targetId\":\"on-prem-test-1\"}")
                .then().statusCode(200)
                .body("deploymentTarget.deploymentTargetType", equalTo("InstanceTarget"))
                .body("deploymentTarget.instanceTarget.deploymentId", equalTo(deploymentId))
                .body("deploymentTarget.instanceTarget.targetId", equalTo("on-prem-test-1"))
                .body("deploymentTarget.instanceTarget.status", equalTo("Succeeded"));
    }

    @Test
    @Order(13)
    void serverDeploymentWithUnreachableHookScriptFailsClosed() {
        given()
                .contentType(CT)
                .header("X-Amz-Target", "CodeDeploy_20141006.CreateApplication")
                .body("{\"applicationName\":\"server-test-app-hook\",\"computePlatform\":\"Server\"}")
                .when().post("/")
                .then().statusCode(200);

        given()
                .contentType(CT)
                .header("X-Amz-Target", "CodeDeploy_20141006.CreateDeploymentGroup")
                .body("""
                        {
                          "applicationName": "server-test-app-hook",
                          "deploymentGroupName": "server-test-group-hook",
                          "deploymentConfigName": "CodeDeployDefault.AllAtOnce",
                          "serviceRoleArn": "arn:aws:iam::000000000000:role/CodeDeployRole",
                          "onPremisesInstanceTagFilters": [{"Key": "Env", "Value": "test", "Type": "KEY_AND_VALUE"}]
                        }
                        """)
                .when().post("/")
                .then().statusCode(200);

        String appSpec = """
                os: linux
                hooks:
                  ApplicationStart:
                    - location: scripts/start_server.sh
                      timeout: 30
                """;
        String escapedAppSpec = appSpec.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");

        String hookDeploymentId = given()
                .contentType(CT)
                .header("X-Amz-Target", "CodeDeploy_20141006.CreateDeployment")
                .body("""
                        {
                          "applicationName": "server-test-app-hook",
                          "deploymentGroupName": "server-test-group-hook",
                          "description": "Test server deployment with unreachable hook",
                          "revision": {
                            "revisionType": "AppSpecContent",
                            "appSpecContent": {
                              "content": "%s"
                            }
                          }
                        }
                        """.formatted(escapedAppSpec))
                .when().post("/")
                .then().statusCode(200)
                .body("deploymentId", notNullValue())
                .extract().jsonPath().getString("deploymentId");

        CodeDeployTestWaits.awaitTerminal(hookDeploymentId, Duration.ofSeconds(5))
                .then()
                .body("deploymentInfo.status", equalTo("Failed"))
                .body("deploymentInfo.errorInformation.code", equalTo("HEALTH_CONSTRAINTS"));

        given()
                .contentType(CT)
                .header("X-Amz-Target", "CodeDeploy_20141006.BatchGetDeploymentTargets")
                .body("""
                        {
                          "deploymentId": "%s",
                          "targetIds": ["on-prem-test-1"]
                        }
                        """.formatted(hookDeploymentId))
                .when().post("/")
                .then().statusCode(200)
                .body("deploymentTargets[0].instanceTarget.status", equalTo("Failed"))
                .body("deploymentTargets[0].instanceTarget.lifecycleEvents.find { it.lifecycleEventName == 'ApplicationStart' }.status",
                        equalTo("Failed"))
                .body("deploymentTargets[0].instanceTarget.lifecycleEvents.find { it.lifecycleEventName == 'ApplicationStart' }.diagnostics.errorCode",
                        equalTo("UnknownError"));
    }

    @Test
    @Order(14)
    void deregisterOnPremisesInstance() {
        given()
                .contentType(CT)
                .header("X-Amz-Target", "CodeDeploy_20141006.DeregisterOnPremisesInstance")
                .body("{\"instanceName\":\"on-prem-test-1\"}")
                .when().post("/")
                .then().statusCode(200);

        given()
                .contentType(CT)
                .header("X-Amz-Target", "CodeDeploy_20141006.GetOnPremisesInstance")
                .body("{\"instanceName\":\"on-prem-test-1\"}")
                .when().post("/")
                .then().statusCode(400)
                .body("__type", containsString("InstanceNotRegisteredException"))
                .body("message", equalTo("The requested host does not exist. Host: on-prem-test-1"));
    }

    @Test
    @Order(15)
    void listOnPremisesInstancesDeregistered() {
        given()
                .contentType(CT)
                .header("X-Amz-Target", "CodeDeploy_20141006.ListOnPremisesInstances")
                .body("{\"registrationStatus\":\"Deregistered\"}")
                .when().post("/")
                .then().statusCode(200)
                .body("instanceNames", not(hasItem("on-prem-test-1")));
    }

    @Test
    @Order(16)
    void ec2DeploymentGroupMatchesAnyTagFilter() {
        List<String> instanceIds = given().header("Authorization", EC2_AUTH)
                .formParam("Action", "RunInstances")
                .formParam("ImageId", "ami-amazonlinux2023")
                .formParam("InstanceType", "t2.micro")
                .formParam("MinCount", "4")
                .formParam("MaxCount", "4")
                .post("/").then().statusCode(200)
                .extract().xmlPath().getList("RunInstancesResponse.instancesSet.item.instanceId", String.class);

        tagEc2Instance(instanceIds.get(0), "codedeploy-ec2-team", "red");
        tagEc2Instance(instanceIds.get(1), "codedeploy-ec2-role", "web");
        tagEc2Instance(instanceIds.get(2), "codedeploy-ec2-team", "red");
        tagEc2Instance(instanceIds.get(2), "codedeploy-ec2-role", "web");
        tagEc2Instance(instanceIds.get(3), "codedeploy-ec2-env", "qa");

        given().contentType(CT).header("Authorization", CODEDEPLOY_AUTH)
                .header("X-Amz-Target", "CodeDeploy_20141006.CreateApplication")
                .body("{\"applicationName\":\"ec2-tag-filter-any-app\",\"computePlatform\":\"Server\"}")
                .post("/").then().statusCode(200);
        given().contentType(CT).header("Authorization", CODEDEPLOY_AUTH)
                .header("X-Amz-Target", "CodeDeploy_20141006.CreateDeploymentGroup")
                .body("""
                        {
                          "applicationName": "ec2-tag-filter-any-app",
                          "deploymentGroupName": "group",
                          "serviceRoleArn": "arn:aws:iam::000000000000:role/CodeDeployRole",
                          "ec2TagFilters": [
                            {"Key": "codedeploy-ec2-team", "Value": "red", "Type": "KEY_AND_VALUE"},
                            {"Key": "codedeploy-ec2-role", "Value": "web", "Type": "KEY_AND_VALUE"}
                          ]
                        }
                        """)
                .post("/").then().statusCode(200);
        String deploymentId = given().contentType(CT).header("Authorization", CODEDEPLOY_AUTH)
                .header("X-Amz-Target", "CodeDeploy_20141006.CreateDeployment")
                .body("""
                        {
                          "applicationName": "ec2-tag-filter-any-app",
                          "deploymentGroupName": "group",
                          "revision": {"revisionType": "AppSpecContent", "appSpecContent": {"content": "os: linux"}}
                        }
                        """)
                .post("/").then().statusCode(200)
                .extract().jsonPath().getString("deploymentId");

        given().contentType(CT).header("Authorization", CODEDEPLOY_AUTH)
                .header("X-Amz-Target", "CodeDeploy_20141006.ListDeploymentTargets")
                .body("{\"deploymentId\":\"" + deploymentId + "\"}")
                .post("/").then().statusCode(200)
                .body("targetIds", containsInAnyOrder(instanceIds.get(0), instanceIds.get(1), instanceIds.get(2)));
    }

    private void tagEc2Instance(String instanceId, String key, String value) {
        given().header("Authorization", EC2_AUTH)
                .formParam("Action", "CreateTags")
                .formParam("ResourceId.1", instanceId)
                .formParam("Tag.1.Key", key)
                .formParam("Tag.1.Value", value)
                .post("/").then().statusCode(200);
    }
}
