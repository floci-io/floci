package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static io.floci.aws.testing.SqsQueueAssertions.assertQueueAbsent;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A stack is held to the resource types its create or update names in {@code ResourceTypes}, as the API reference
 * says: "If the list of resource types doesn't include a resource that you're creating, the stack creation fails",
 * and an update's "stack update fails". The list is the one IAM's {@code cloudformation:ResourceTypes} reads, so a
 * request cannot name allowed types and deploy others.
 */
@QuarkusTest
class CloudFormationResourceTypesIntegrationTest {

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aCreateFailsForAResourceOfATypeItsResourceTypesLeaveOut() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-rt-create-" + suffix;
        String queueName = "cfn-rt-create-" + suffix;
        try {
            cfn("CreateStack", stackName)
                .formParam("TemplateBody", queueTemplate(queueName))
                .formParam("ResourceTypes.member.1", "AWS::SNS::Topic")
            .when().post("/").then().statusCode(200);

            CfnStackWaits.StackState state = CfnStackWaits.awaitTerminal(stackName);
            assertEquals("ROLLBACK_COMPLETE", state.status(), state.reason());
            assertTrue(state.reason().contains("AWS::SQS::Queue"), state.reason());
            assertQueueAbsent(queueName);
        } finally {
            CfnStackWaits.deleteStack(stackName);
        }
    }

    @Test
    void aCreateNamingTheTypeByAWildcardAboveItSucceeds() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-rt-wildcard-" + suffix;
        String queueName = "cfn-rt-wildcard-" + suffix;
        try {
            cfn("CreateStack", stackName)
                .formParam("TemplateBody", queueTemplate(queueName))
                .formParam("ResourceTypes.member.1", "AWS::SNS::Topic")
                .formParam("ResourceTypes.member.2", "AWS::SQS::*")
            .when().post("/").then().statusCode(200);

            CfnStackWaits.StackState state = CfnStackWaits.awaitTerminal(stackName);
            assertEquals("CREATE_COMPLETE", state.status(), state.reason());
        } finally {
            CfnStackWaits.deleteStack(stackName);
        }
    }

    @Test
    void anUpdateAddingAResourceOfATypeLeftOutRollsBack() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-rt-update-" + suffix;
        String queueName = "cfn-rt-update-" + suffix;
        String withTopic = """
                {
                  "Resources": {
                    "Queue": {"Type": "AWS::SQS::Queue", "Properties": {"QueueName": "%s"}},
                    "Topic": {"Type": "AWS::SNS::Topic", "Properties": {"TopicName": "%s"}}
                  }
                }
                """.formatted(queueName, queueName);
        try {
            cfn("CreateStack", stackName)
                .formParam("TemplateBody", queueTemplate(queueName))
            .when().post("/").then().statusCode(200);
            assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stackName).status());

            cfn("UpdateStack", stackName)
                .formParam("TemplateBody", withTopic)
                .formParam("ResourceTypes.member.1", "AWS::SQS::*")
            .when().post("/").then().statusCode(200);

            CfnStackWaits.StackState state = CfnStackWaits.awaitTerminal(stackName);
            assertEquals("UPDATE_ROLLBACK_COMPLETE", state.status(), state.reason());
            cfn("DescribeStackResources", stackName)
            .when().post("/").then().statusCode(200)
                .body(containsString("<LogicalResourceId>Queue</LogicalResourceId>"))
                .body(not(containsString("<LogicalResourceId>Topic</LogicalResourceId>")));
        } finally {
            CfnStackWaits.deleteStack(stackName);
        }
    }

    @Test
    void anExecutedChangeSetIsHeldToTheTypesItsRequestNamed() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-rt-changeset-" + suffix;
        String queueName = "cfn-rt-changeset-" + suffix;
        try {
            cfn("CreateChangeSet", stackName)
                .formParam("ChangeSetName", "only-topics")
                .formParam("ChangeSetType", "CREATE")
                .formParam("TemplateBody", queueTemplate(queueName))
                .formParam("ResourceTypes.member.1", "AWS::SNS::Topic")
            .when().post("/").then().statusCode(200);
            cfn("ExecuteChangeSet", stackName)
                .formParam("ChangeSetName", "only-topics")
            .when().post("/").then().statusCode(200);

            CfnStackWaits.StackState state = CfnStackWaits.awaitTerminal(stackName);
            assertEquals("ROLLBACK_COMPLETE", state.status(), state.reason());
            assertQueueAbsent(queueName);
        } finally {
            CfnStackWaits.deleteStack(stackName);
        }
    }

    private static String queueTemplate(String queueName) {
        return """
                {"Resources": {"Queue": {"Type": "AWS::SQS::Queue", "Properties": {"QueueName": "%s"}}}}
                """.formatted(queueName);
    }

    private static RequestSpecification cfn(String action, String stackName) {
        return given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", action)
            .formParam("StackName", stackName);
    }
}
