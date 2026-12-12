package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import static io.floci.aws.testing.CfnStackWaits.output;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * Provisions {@code AWS::CodeDeploy::DeploymentGroup} through a stack and reads the groups back
 * through CodeDeploy: the stack used to report CREATE_COMPLETE with no group behind it. {@code Ref}
 * is the name, an update rewrites the group in place and clears what the template dropped, a later
 * resource's failure puts the previous configuration back, renaming replaces the group, and
 * deleting the stack removes it.
 */
@QuarkusTest
class CodeDeployDeploymentGroupCfnIntegrationTest {

    private static final String CODEDEPLOY_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260905/us-east-1/codedeploy/aws4_request";
    private static final String ROLE = "arn:aws:iam::000000000000:role/codedeploy";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("codedeploy-group-cfn-it");

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void createUpdateRollBackReplaceAndDeleteDeploymentGroups() {
        String app = stack.name() + "-app";
        String named = stack.name() + "-named";

        Stack created = stack.create(template(app, named, FULL, "v1", false));
        assertEquals(named, output(created, "NamedRef"));
        String unnamed = output(created, "UnnamedRef");
        getGroup(app, named).statusCode(200)
            .body("deploymentGroupInfo.deploymentGroupName", equalTo(named))
            .body("deploymentGroupInfo.serviceRoleArn", equalTo(ROLE))
            .body("deploymentGroupInfo.deploymentConfigName", equalTo("CodeDeployDefault.AllAtOnce"))
            .body("deploymentGroupInfo.ec2TagFilters[0].Key", equalTo("role"))
            .body("deploymentGroupInfo.ec2TagFilters[0].Type", equalTo("KEY_AND_VALUE"))
            .body("deploymentGroupInfo.ec2TagSet.ec2TagSetList[0][0].Value", equalTo("web"))
            .body("deploymentGroupInfo.autoRollbackConfiguration.enabled", equalTo(true))
            .body("deploymentGroupInfo.autoRollbackConfiguration.events", contains("DEPLOYMENT_FAILURE"))
            .body("deploymentGroupInfo.deploymentStyle.deploymentType", equalTo("IN_PLACE"))
            .body("deploymentGroupInfo.loadBalancerInfo.targetGroupInfoList[0].name", equalTo("blue"));
        assertStageTag(app, named, "v1");
        codeDeploy("TagResource", "{\"ResourceArn\":\"" + groupArn(app, named)
                + "\",\"Tags\":[{\"Key\":\"owner\",\"Value\":\"ops\"}]}").statusCode(200);
        getGroup(app, unnamed).statusCode(200)
            .body("deploymentGroupInfo.deploymentGroupName", startsWith(stack.name() + "-Unnamed-"))
            .body("deploymentGroupInfo.deploymentConfigName", equalTo("CodeDeployDefault.OneAtATime"));

        Stack updated = stack.update(template(app, named, MINIMAL, "v2", false), "UPDATE_COMPLETE");
        assertEquals(unnamed, output(updated, "UnnamedRef"));
        getGroup(app, named).statusCode(200)
            .body("deploymentGroupInfo.deploymentConfigName", equalTo("CodeDeployDefault.OneAtATime"))
            .body("deploymentGroupInfo.ec2TagFilters", nullValue())
            .body("deploymentGroupInfo.autoRollbackConfiguration", nullValue())
            .body("deploymentGroupInfo.loadBalancerInfo", nullValue());
        assertStageTag(app, named, "v2");
        tags(app, named).body("Tags.find { it.Key == 'owner' }.Value", equalTo("ops"));

        stack.update(template(app, named, FULL, "v3", true), "UPDATE_ROLLBACK_COMPLETE");
        getGroup(app, named).statusCode(200)
            .body("deploymentGroupInfo.deploymentConfigName", equalTo("CodeDeployDefault.OneAtATime"))
            .body("deploymentGroupInfo.ec2TagFilters", nullValue());
        assertStageTag(app, named, "v2");

        // DeploymentGroupName is create-only: a new name replaces the group, and the committed
        // update deletes the old one.
        String renamed = named + "-2";
        Stack replaced = stack.update(template(app, renamed, MINIMAL, "v2", false), "UPDATE_COMPLETE");
        assertEquals(renamed, output(replaced, "NamedRef"));
        getGroup(app, renamed).statusCode(200);
        getGroup(app, named).statusCode(400).body("__type", equalTo("DeploymentGroupDoesNotExistException"));

        // A later resource's failure removes the replacement and leaves the group it displaced.
        String abandoned = named + "-3";
        stack.update(template(app, abandoned, MINIMAL, "v2", true), "UPDATE_ROLLBACK_COMPLETE");
        getGroup(app, renamed).statusCode(200);
        getGroup(app, abandoned).statusCode(400).body("__type", equalTo("DeploymentGroupDoesNotExistException"));

        // ApplicationName is create-only too: a new application replaces the groups in the old one.
        String otherApp = app + "-b";
        String movedNamed = named + "-4";
        Stack moved = stack.update(template(otherApp, movedNamed, MINIMAL, "v2", false), "UPDATE_COMPLETE");
        String movedUnnamed = output(moved, "UnnamedRef");
        assertNotEquals(unnamed, movedUnnamed);
        getGroup(otherApp, movedNamed).statusCode(200);
        getGroup(otherApp, movedUnnamed).statusCode(200);
        getApplication(app).statusCode(400).body("__type", equalTo("ApplicationDoesNotExistException"));

        CfnStackWaits.deleteStack(stack.name());
        getApplication(otherApp).statusCode(400).body("__type", equalTo("ApplicationDoesNotExistException"));
    }

    private static final String FULL = """
        "DeploymentConfigName": "CodeDeployDefault.AllAtOnce",
        "Ec2TagFilters": [{"Key": "role", "Value": "web", "Type": "KEY_AND_VALUE"}],
        "Ec2TagSet": {"Ec2TagSetList": [{"Ec2TagGroup": [{"Key": "tier", "Value": "web", "Type": "KEY_AND_VALUE"}]}]},
        "AutoRollbackConfiguration": {"Enabled": "true", "Events": ["DEPLOYMENT_FAILURE"]},
        "DeploymentStyle": {"DeploymentType": "IN_PLACE", "DeploymentOption": "WITHOUT_TRAFFIC_CONTROL"},
        "LoadBalancerInfo": {"TargetGroupInfoList": [{"Name": "blue"}]},
        """;
    private static final String MINIMAL = "";

    private static String template(String app, String named, String extra, String stage, boolean laterFails) {
        return """
            {
              "Resources": {
                "App": {"Type": "AWS::CodeDeploy::Application", "Properties": {"ApplicationName": "%s"}},
                "Named": {
                  "Type": "AWS::CodeDeploy::DeploymentGroup",
                  "Properties": {
                    %s
                    "ApplicationName": {"Ref": "App"},
                    "DeploymentGroupName": "%s",
                    "ServiceRoleArn": "%s",
                    "Tags": [{"Key": "stage", "Value": "%s"}]
                  }
                },
                "Unnamed": {
                  "Type": "AWS::CodeDeploy::DeploymentGroup",
                  "Properties": {"ApplicationName": {"Ref": "App"}, "ServiceRoleArn": "%s"}
                }%s
              },
              "Outputs": {
                "NamedRef": {"Value": {"Ref": "Named"}},
                "UnnamedRef": {"Value": {"Ref": "Unnamed"}}
              }
            }
            """.formatted(app, extra, named, ROLE, stage, ROLE,
                laterFails ? CfnStackWaits.failingResourceAfter("Named") : "");
    }

    private static void assertStageTag(String app, String group, String value) {
        tags(app, group).body("Tags.find { it.Key == 'stage' }.Value", equalTo(value));
    }

    private static ValidatableResponse tags(String app, String group) {
        return codeDeploy("ListTagsForResource", "{\"ResourceArn\":\"" + groupArn(app, group) + "\"}").statusCode(200);
    }

    private static String groupArn(String app, String group) {
        return "arn:aws:codedeploy:us-east-1:000000000000:deploymentgroup:" + app + "/" + group;
    }

    private static ValidatableResponse getGroup(String app, String group) {
        return codeDeploy("GetDeploymentGroup",
                "{\"applicationName\":\"" + app + "\",\"deploymentGroupName\":\"" + group + "\"}");
    }

    private static ValidatableResponse getApplication(String name) {
        return codeDeploy("GetApplication", "{\"applicationName\":\"" + name + "\"}");
    }

    private static ValidatableResponse codeDeploy(String action, String body) {
        return given()
            .header("Authorization", CODEDEPLOY_AUTH)
            .header("X-Amz-Target", "CodeDeploy_20141006." + action)
            .contentType("application/x-amz-json-1.1")
            .body(body)
        .when().post("/").then();
    }
}
