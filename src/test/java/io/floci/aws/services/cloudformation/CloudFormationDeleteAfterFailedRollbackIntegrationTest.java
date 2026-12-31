package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.XmlParser;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.mockito.InjectSpy;
import io.restassured.RestAssured;
import io.restassured.config.EncoderConfig;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;

/**
 * DeleteStack deletes every resource the stack manages, whatever status the last operation left it
 * in. A failed update whose rollback cannot restore a resource leaves it {@code UPDATE_FAILED} with
 * its physical id, and the stack in {@code UPDATE_ROLLBACK_FAILED}; deleting that stack must still
 * delete the resource rather than report {@code DELETE_COMPLETE} and leave it behind
 * (floci-io/floci#4467).
 */
@QuarkusTest
class CloudFormationDeleteAfterFailedRollbackIntegrationTest {

    private static final String CFN_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260926/us-east-1/cloudformation/aws4_request";
    private static final String IAM_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260926/us-east-1/iam/aws4_request";
    private static final String LOGS_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260926/us-east-1/logs/aws4_request";

    @InjectSpy
    CloudWatchLogsService logsService;

    @Test
    void deleteStackAfterUpdateRollbackFailedDeletesUpdateFailedResources() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "delete-after-rollback-failed-" + suffix;
        String userName = "delete-after-rollback-failed-user-" + suffix;
        String logGroup = "/delete-after-rollback-failed/" + suffix + "/lg";
        String outsideGroup = "/delete-after-rollback-failed/" + suffix + "/outside";

        logs("CreateLogGroup", "{\"logGroupName\":\"" + outsideGroup + "\"}").then().statusCode(200);
        try {
            String stackId = XmlParser.extractFirst(
                    cfn("CreateStack", stackName, template(userName, logGroup, null)).then().statusCode(200)
                            .extract().asString(),
                    "StackId", null);
            assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stackName).status());

            // User and LogGroup both change, then Dup collides with the group created outside the stack.
            // The rollback refuses to restore the user's inline policy, which Overlap wrote over after the
            // update, and CloudWatch Logs refuses to put the log group back, so both are left UPDATE_FAILED
            // with their physical ids.
            doThrow(new IllegalStateException("simulated restore failure"))
                    .when(logsService).deleteRetentionPolicy(eq(logGroup), anyString());
            cfn("UpdateStack", stackName, template(userName, logGroup, outsideGroup)).then().statusCode(200);
            assertEquals("UPDATE_ROLLBACK_FAILED", CfnStackWaits.awaitTerminal(stackName).status());
            Map<String, String> statuses = resourceStatuses(stackName);
            assertEquals("UPDATE_FAILED", statuses.get("User"), statuses.toString());
            assertEquals("UPDATE_FAILED", statuses.get("LogGroup"), statuses.toString());

            cfn("DeleteStack", stackName, null).then().statusCode(200);
            CfnStackWaits.awaitStackDeleted(stackName);

            given()
                .contentType("application/x-www-form-urlencoded")
                .header("Authorization", IAM_AUTH)
                .formParam("Action", "GetUser")
                .formParam("UserName", userName)
            .when()
                .post("/")
            .then()
                .statusCode(404)
                .body(containsString("<Code>NoSuchEntity</Code>"));
            logs("DescribeLogGroups", "{\"logGroupNamePrefix\":\"" + logGroup + "\"}").then()
                .statusCode(200)
                .body(not(containsString(logGroup)));
            // The group Dup collided with was never the stack's, so it survives.
            logs("DescribeLogGroups", "{\"logGroupNamePrefix\":\"" + outsideGroup + "\"}").then()
                .statusCode(200)
                .body(containsString(outsideGroup));

            List<Map<String, String>> events = XmlParser.extractGroups(
                    cfn("DescribeStackEvents", stackId, null).then().statusCode(200).extract().asString(),
                    "member");
            assertDeleteComplete(events, "User", userName);
            assertDeleteComplete(events, "LogGroup", logGroup);
        } finally {
            // Best effort and unchecked, so a failed assertion above is not masked. The user and log
            // group are deleted directly because a regression would leave them behind DeleteStack.
            cfn("DeleteStack", stackName, null);
            given()
                .contentType("application/x-www-form-urlencoded")
                .header("Authorization", IAM_AUTH)
                .formParam("Action", "DeleteUser")
                .formParam("UserName", userName)
            .when()
                .post("/");
            logs("DeleteLogGroup", "{\"logGroupName\":\"" + logGroup + "\"}");
            logs("DeleteLogGroup", "{\"logGroupName\":\"" + outsideGroup + "\"}");
        }
    }

    private static void assertDeleteComplete(List<Map<String, String>> events, String logicalId,
                                             String physicalId) {
        boolean found = events.stream().anyMatch(event -> logicalId.equals(event.get("LogicalResourceId"))
                && physicalId.equals(event.get("PhysicalResourceId"))
                && "DELETE_COMPLETE".equals(event.get("ResourceStatus")));
        assertTrue(found, "no DELETE_COMPLETE event for " + logicalId + " (" + physicalId + ") in " + events);
    }

    private static Map<String, String> resourceStatuses(String stackName) {
        String body = cfn("DescribeStackResources", stackName, null).then().statusCode(200).extract().asString();
        return XmlParser.extractPairs(body, "StackResources", "LogicalResourceId", "ResourceStatus");
    }

    /**
     * The user and log group, changed and joined by a second writer of the user's inline policy and a
     * colliding log group when outsideGroup is set.
     */
    private static String template(String userName, String logGroup, String outsideGroup) {
        String action = outsideGroup == null ? "s3:GetObject" : "s3:PutObject";
        String groupExtra = outsideGroup == null ? "" : ", \"RetentionInDays\": 7";
        String dup = outsideGroup == null ? "" : """
                ,
                "Overlap": {
                  "Type": "AWS::IAM::Policy",
                  "Properties": {
                    "PolicyName": "app",
                    "PolicyDocument": {"Version": "2012-10-17",
                      "Statement": [{"Effect": "Allow", "Action": "s3:ListBucket", "Resource": "*"}]},
                    "Users": [{"Ref": "User"}]
                  }
                },
                "Dup": {
                  "Type": "AWS::Logs::LogGroup",
                  "DependsOn": ["Overlap", "LogGroup"],
                  "Properties": {"LogGroupName": "%s"}
                }""".formatted(outsideGroup);
        return """
                {
                  "Resources": {
                    "User": {
                      "Type": "AWS::IAM::User",
                      "Properties": {
                        "UserName": "%s",
                        "Policies": [{"PolicyName": "app", "PolicyDocument": {"Version": "2012-10-17",
                          "Statement": [{"Effect": "Allow", "Action": "%s", "Resource": "*"}]}}]
                      }
                    },
                    "LogGroup": {
                      "Type": "AWS::Logs::LogGroup",
                      "Properties": {"LogGroupName": "%s"%s}
                    }%s
                  }
                }
                """.formatted(userName, action, logGroup, groupExtra, dup);
    }

    private static Response cfn(String action, String stackName, String templateBody) {
        RequestSpecification request = given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", action)
            .formParam("StackName", stackName);
        if (templateBody != null) {
            request.formParam("TemplateBody", templateBody)
                .formParam("Capabilities.member.1", "CAPABILITY_NAMED_IAM");
        }
        return request.when().post("/");
    }

    private static Response logs(String target, String body) {
        return given()
            .config(RestAssured.config().encoderConfig(EncoderConfig.encoderConfig()
                    .encodeContentTypeAs("application/x-amz-json-1.1", ContentType.TEXT)))
            .header("Authorization", LOGS_AUTH)
            .header("X-Amz-Target", "Logs_20140328." + target)
            .contentType("application/x-amz-json-1.1")
            .body(body)
        .when()
            .post("/");
    }
}
