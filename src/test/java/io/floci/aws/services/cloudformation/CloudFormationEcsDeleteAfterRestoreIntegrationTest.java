package io.floci.aws.services.cloudformation;

import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.emptyOrNullString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;

/**
 * Regression tests for #1634. Deleting a CloudFormation stack that tracks ECS resources must reach
 * {@code DELETE_COMPLETE} when ECS no longer has those resources (e.g. after a persistent restore
 * dropped the records while the stack still referenced their ARNs). The idempotent delete only
 * swallows the specific "already gone" error, so a genuine failure such as
 * {@code ClusterContainsTasksException} must still settle the stack into {@code DELETE_FAILED}.
 */
@QuarkusTest
class CloudFormationEcsDeleteAfterRestoreIntegrationTest {

    private static final String ECS_TARGET = "AmazonEC2ContainerServiceV20141113.";
    private static final String ECS_CONTENT_TYPE = "application/x-amz-json-1.1";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void deleteStack_withMissingEcsTaskDefinition_reachesDeleteComplete() {
        String stack = "cfn-1634-missing-td";
        String cluster = "cfn-1634-missing-td-cluster";
        String family = "cfn-1634-missing-td-family";

        String stackArn = createStack(stack, ecsTemplate(cluster, family));
        CfnStackWaits.awaitStatus(stackArn, "CREATE_COMPLETE");

        // Simulate a persistent restore that dropped the ECS task definition: deregister then delete
        // it through the ECS API so ECS no longer has the record the stack still references. These
        // run unauthenticated, like CreateStack/DeleteStack, so they share the same account namespace.
        ecs("DeregisterTaskDefinition", "{\"taskDefinition\":\"" + family + "\"}");
        // DeleteTaskDefinitions takes a revision, never a bare family.
        ecs("DeleteTaskDefinitions", "{\"taskDefinitions\":[\"" + family + ":1\"]}");

        CfnStackWaits.deleteStackAndVerifyStatus(stack, stackArn, null);
    }

    @Test
    void deleteStack_withClusterStillRunningTasks_failsAndDoesNotSwallow() {
        String stack = "cfn-1634-running-tasks";
        String cluster = "cfn-1634-running-tasks-cluster";
        String family = "cfn-1634-running-tasks-family";

        String stackArn = createStack(stack, ecsTemplate(cluster, family));
        CfnStackWaits.awaitStatus(stackArn, "CREATE_COMPLETE");

        // The cluster still has a running task at delete time (a genuine ClusterContainsTasksException),
        // which must NOT be treated as already-gone. ECS runs in mock mode under test, so the task is
        // in-memory RUNNING with no container behind it.
        ecs("RunTask", "{\"cluster\":\"" + cluster + "\",\"taskDefinition\":\"" + family + "\",\"count\":1,"
                + "\"networkConfiguration\":{\"awsvpcConfiguration\":"
                + "{\"subnets\":[\"" + Ec2Service.defaultSubnetId("us-east-1", "a", "000000000000") + "\"]}}}");

        CfnRequests.cfn("DeleteStack", stack).when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stackArn, "DELETE_FAILED");
        CfnRequests.cfn("DescribeStackResource", stackArn)
                .formParam("LogicalResourceId", "EcsCluster")
                .when().post("/").then().statusCode(200)
                .rootPath("DescribeStackResourceResponse.DescribeStackResourceResult.StackResourceDetail")
                .body("ResourceStatus", equalTo("DELETE_FAILED"))
                .body("ResourceStatusReason", containsString("contains running tasks"));
    }

    private static String ecsTemplate(String clusterName, String family) {
        return """
            {
              "Resources": {
                "EcsCluster": {
                  "Type": "AWS::ECS::Cluster",
                  "Properties": { "ClusterName": "%s" }
                },
                "TaskDef": {
                  "Type": "AWS::ECS::TaskDefinition",
                  "Properties": {
                    "Family": "%s",
                    "NetworkMode": "awsvpc",
                    "ContainerDefinitions": [
                      { "Name": "web", "Image": "nginx:latest", "Essential": true }
                    ]
                  }
                }
              }
            }
            """.formatted(clusterName, family);
    }

    private String createStack(String stackName, String template) {
        return CfnRequests.cfn("CreateStack", stackName)
                .formParam("TemplateBody", template)
                .when().post("/").then().statusCode(200)
                .body("CreateStackResponse.CreateStackResult.StackId", not(emptyOrNullString()))
                .extract().xmlPath().getString("CreateStackResponse.CreateStackResult.StackId");
    }

    private void ecs(String action, String body) {
        given()
            .contentType(ECS_CONTENT_TYPE)
            .header("X-Amz-Target", ECS_TARGET + action)
            .body(body)
        .when().post("/")
        .then().statusCode(200);
    }
}
