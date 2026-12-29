package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.NestedTemplates;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.floci.aws.testing.LogsRequests.logs;
import static io.floci.aws.testing.SqsQueueAssertions.assertQueueAbsent;
import static io.floci.aws.testing.SqsQueueAssertions.queueUrl;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** What {@code CreateStack}'s {@code DisableRollback} and {@code OnFailure} leave of a create that fails. */
@QuarkusTest
class CloudFormationCreateOnFailureIntegrationTest {

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void disableRollbackKeepsTheResourcesOfAFailedCreate() {
        assertFailedCreateKeepsItsResources("DisableRollback", "true");
    }

    @Test
    void onFailureDoNothingKeepsTheResourcesOfAFailedCreate() {
        assertFailedCreateKeepsItsResources("OnFailure", "DO_NOTHING");
    }

    @Test
    void onFailureDeleteDeletesTheStackAndItsResources() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "on-failure-delete-" + suffix;
        String queueName = "on-failure-delete-q-" + suffix;

        createStack(stackName, queueName, "OnFailure", "DELETE").statusCode(200);

        CfnStackWaits.awaitStackDeleted(stackName);
        assertQueueAbsent(queueName);
    }

    @Test
    void onFailureDeleteKeepsAStackWithTerminationProtection() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "on-failure-protected-" + suffix;
        String queueName = "on-failure-protected-q-" + suffix;
        try {
            CfnRequests.cfn("CreateStack", stackName)
                .formParam("TemplateBody", failingTemplate(queueName))
                .formParam("OnFailure", "DELETE")
                .formParam("EnableTerminationProtection", "true")
            .when()
                .post("/")
            .then()
                .statusCode(200);
            CfnStackWaits.awaitStatus(stackName, "CREATE_FAILED");

            queueUrl(queueName);
            CfnRequests.cfn("DescribeStackEvents", stackName)
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .body(not(containsString("DELETE_IN_PROGRESS")));
        } finally {
            CfnRequests.cfn("UpdateTerminationProtection", stackName)
                .formParam("EnableTerminationProtection", "false")
            .when()
                .post("/")
            .then()
                .statusCode(200);
            CfnStackWaits.deleteStack(stackName);
        }
        assertQueueAbsent(queueName);
    }

    @Test
    void onFailureAndDisableRollbackAreRefusedTogether() {
        String suffix = Long.toString(System.nanoTime(), 36);

        CfnRequests.cfn("CreateStack", "on-failure-both-" + suffix)
            .formParam("TemplateBody", failingTemplate("on-failure-both-q-" + suffix))
            .formParam("OnFailure", "DO_NOTHING")
            .formParam("DisableRollback", "false")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body(containsString("<Code>ValidationError</Code>"));
    }

    @Test
    void anUnknownOnFailureIsRefused() {
        String suffix = Long.toString(System.nanoTime(), 36);

        createStack("on-failure-unknown-" + suffix, "on-failure-unknown-q-" + suffix, "OnFailure", "RETRY")
            .statusCode(400)
            .body(containsString("<Code>ValidationError</Code>"))
            .body(containsString("onFailure"))
            .body(containsString("[ROLLBACK, DELETE, DO_NOTHING]"));
    }

    /** The delete of a kept create rolls nothing back, so it keeps what {@code RetainExceptOnCreate} marks. */
    @Test
    void deletingAKeptCreateRetainsWhatItsNestedStackMarksRetainExceptOnCreate() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "keep-nested-" + suffix;
        String queueName = "keep-nested-q-" + suffix;
        String bucket = "keep-nested-" + suffix;
        String child = failingTemplate(queueName).replace("\"Type\":\"AWS::SQS::Queue\"",
                "\"Type\":\"AWS::SQS::Queue\",\"DeletionPolicy\":\"RetainExceptOnCreate\"");

        String parent = """
                {"Resources":{"Child":{"Type":"AWS::CloudFormation::Stack","Properties":{"TemplateURL":"%s"}}}}
                """.formatted(NestedTemplates.host(bucket, child));
        try {
            CfnRequests.cfn("CreateStack", stackName)
                .formParam("TemplateBody", parent)
                .formParam("DisableRollback", "true")
            .when()
                .post("/")
            .then()
                .statusCode(200);
            assertEquals("CREATE_FAILED", CfnStackWaits.awaitTerminal(stackName).status());

            CfnStackWaits.deleteStack(stackName);
            given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "DeleteQueue")
                .formParam("QueueUrl", queueUrl(queueName))
            .when()
                .post("/")
            .then()
                .statusCode(200);
        } finally {
            CfnStackWaits.deleteStack(stackName);
            NestedTemplates.delete(bucket);
        }
    }

    /** "Resources that failed to create or update will be retried" (CloudFormation User Guide, stack failure options). */
    @Test
    void anUpdateWithTheSameTemplateCreatesTheResourceThatFailed() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "retry-same-" + suffix;
        String logGroup = "/retry-same/" + suffix;
        String template = logGroupTemplate("retry-same-q-" + suffix, 30, logGroup, "");
        try {
            createWithTakenLogGroup(stackName, template, logGroup);
            String queueUrl = CfnRequests.physicalIdUnauthenticated(stackName, "Kept");
            deleteLogGroup(logGroup);

            update(stackName, template, "UPDATE_COMPLETE");

            assertEquals(logGroup, CfnRequests.physicalIdUnauthenticated(stackName, "Retried"));
            assertEquals(queueUrl, CfnRequests.physicalIdUnauthenticated(stackName, "Kept"));
            assertEquals(1, logGroupCount(logGroup));
            CfnRequests.cfn("DescribeStackResource", stackName)
                .formParam("LogicalResourceId", "Retried")
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .body(containsString("<ResourceStatus>CREATE_COMPLETE</ResourceStatus>"));
        } finally {
            CfnStackWaits.deleteStack(stackName);
        }
        assertEquals(0, logGroupCount(logGroup));
    }

    @Test
    void anUpdateOfAnotherResourceAlsoCreatesTheOneThatFailed() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "retry-other-" + suffix;
        String queueName = "retry-other-q-" + suffix;
        String logGroup = "/retry-other/" + suffix;
        try {
            createWithTakenLogGroup(stackName, logGroupTemplate(queueName, 30, logGroup, ""), logGroup);
            deleteLogGroup(logGroup);

            update(stackName, logGroupTemplate(queueName, 60, logGroup, ""), "UPDATE_COMPLETE");

            assertEquals(1, logGroupCount(logGroup));
        } finally {
            CfnStackWaits.deleteStack(stackName);
        }
    }

    /** The rollback deletes what the retry created, and the next update creates it once more. */
    @Test
    void aRetryThatRollsBackCanBeRetriedAgain() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "retry-rollback-" + suffix;
        String queueName = "retry-rollback-q-" + suffix;
        String logGroup = "/retry-rollback/" + suffix;
        String template = logGroupTemplate(queueName, 30, logGroup, "");
        String failsLater = logGroupTemplate(queueName, 30, logGroup,
                CfnStackWaits.failingResourceAfter("Retried"));
        try {
            createWithTakenLogGroup(stackName, template, logGroup);
            deleteLogGroup(logGroup);

            update(stackName, failsLater, "UPDATE_ROLLBACK_COMPLETE");
            assertEquals(0, logGroupCount(logGroup));

            update(stackName, template, "UPDATE_COMPLETE");
            assertEquals(1, logGroupCount(logGroup));
        } finally {
            CfnStackWaits.deleteStack(stackName);
        }
    }

    @Test
    void removingTheResourceThatFailedLeavesTheEntityItCollidedWith() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "retry-removed-" + suffix;
        String queueName = "retry-removed-q-" + suffix;
        String logGroup = "/retry-removed/" + suffix;
        try {
            createWithTakenLogGroup(stackName, logGroupTemplate(queueName, 30, logGroup, ""), logGroup);

            update(stackName, """
                    {"Resources":{
                      "Kept":{"Type":"AWS::SQS::Queue","Properties":{"QueueName":"%s","VisibilityTimeout":30}}
                    }}
                    """.formatted(queueName), "UPDATE_COMPLETE");

            assertEquals(1, logGroupCount(logGroup));
        } finally {
            CfnStackWaits.deleteStack(stackName);
            deleteLogGroup(logGroup);
        }
    }

    /** Creates {@code logGroup} outside the stack, so the stack's own fails on the name and the create is kept. */
    private static void createWithTakenLogGroup(String stackName, String template, String logGroup) {
        logs("CreateLogGroup", Map.of("logGroupName", logGroup)).then().statusCode(200);
        CfnRequests.cfn("CreateStack", stackName)
            .formParam("TemplateBody", template)
            .formParam("DisableRollback", "true")
        .when()
            .post("/")
        .then()
            .statusCode(200);
        CfnStackWaits.awaitStatus(stackName, "CREATE_FAILED");
    }

    private static void update(String stackName, String template, String expectedStatus) {
        CfnRequests.cfn("UpdateStack", stackName)
            .formParam("TemplateBody", template)
        .when()
            .post("/")
        .then()
            .statusCode(200);
        CfnStackWaits.awaitStatus(stackName, expectedStatus);
    }

    private static void deleteLogGroup(String logGroup) {
        logs("DeleteLogGroup", Map.of("logGroupName", logGroup)).then().statusCode(200);
    }

    private static int logGroupCount(String logGroup) {
        return logs("DescribeLogGroups", Map.of("logGroupNamePrefix", logGroup)).then().statusCode(200)
                .extract().path("logGroups.size()");
    }

    private static String logGroupTemplate(String queueName, int visibilityTimeout, String logGroup, String later) {
        return """
                {"Resources":{
                  "Kept":{"Type":"AWS::SQS::Queue","Properties":{"QueueName":"%s","VisibilityTimeout":%d}},
                  "Retried":{"Type":"AWS::Logs::LogGroup","DependsOn":"Kept","Properties":{"LogGroupName":"%s"}}%s
                }}
                """.formatted(queueName, visibilityTimeout, logGroup, later);
    }

    private void assertFailedCreateKeepsItsResources(String parameter, String value) {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "keep-on-failure-" + suffix;
        String queueName = "keep-on-failure-q-" + suffix;

        createStack(stackName, queueName, parameter, value).statusCode(200);

        try {
            CfnStackWaits.StackState state = CfnStackWaits.awaitTerminal(stackName);
            assertEquals("CREATE_FAILED", state.status(), state.reason());
            assertFalse(state.reason().contains("Rollback requested"), state.reason());
            assertEquals("true", CfnRequests.describe(stackName, null)
                    .getString("**.find { it.name() == 'DisableRollback' }"));
            CfnRequests.cfn("DescribeStackEvents", stackName)
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .body(not(containsString("ROLLBACK_IN_PROGRESS")));
            queueUrl(queueName);
        } finally {
            CfnStackWaits.deleteStack(stackName);
        }
        assertQueueAbsent(queueName);
    }

    private static ValidatableResponse createStack(String stackName, String queueName, String parameter, String value) {
        return CfnRequests.cfn("CreateStack", stackName)
            .formParam("TemplateBody", failingTemplate(queueName))
            .formParam(parameter, value)
        .when()
            .post("/")
        .then();
    }

    private static String failingTemplate(String queueName) {
        return """
                {"Resources":{
                  "Kept":{"Type":"AWS::SQS::Queue","Properties":{"QueueName":"%s"}},
                  "Broken":{"Type":"AWS::CloudFormation::Stack","DependsOn":"Kept","Properties":{}}
                }}
                """.formatted(queueName);
    }
}
