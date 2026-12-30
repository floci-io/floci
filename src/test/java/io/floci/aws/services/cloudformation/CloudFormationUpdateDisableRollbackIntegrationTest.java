package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.NestedTemplates;
import io.floci.aws.testing.QueryRequests;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.LogsRequests.logs;
import static io.floci.aws.testing.SqsQueueAssertions.assertQueueAbsent;
import static io.floci.aws.testing.SqsQueueAssertions.queueUrl;
import static io.floci.aws.testing.SqsQueueAssertions.visibilityTimeout;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * What an update with {@code DisableRollback} leaves when it fails, and the ways on from there: the update that
 * retries it, and {@code RollbackStack}. Each stack has a queue updated before the resource that fails, a log group
 * whose name is taken, and a queue updated after it.
 */
@QuarkusTest
class CloudFormationUpdateDisableRollbackIntegrationTest {

    private String stackName;
    private String firstQueue;
    private String lastQueue;
    private String logGroup;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void nameResources() {
        String suffix = Long.toString(System.nanoTime(), 36);
        stackName = "update-paused-" + suffix;
        firstQueue = "update-paused-first-" + suffix;
        lastQueue = "update-paused-last-" + suffix;
        logGroup = "/update-paused/" + suffix;
    }

    @Test
    void aFailedUpdateKeepsWhatItUpdatedAndTheRetryFinishesIt() {
        try {
            pauseUpdate();

            assertEquals("60", visibilityTimeout(firstQueue));
            assertEquals("30", visibilityTimeout(lastQueue));
            assertEquals("true", CfnRequests.describe(stackName, null)
                    .getString("**.find { it.name() == 'DisableRollback' }"));
            CfnRequests.cfn("DescribeStackEvents", stackName).when().post("/").then().statusCode(200)
                    .body(not(containsString("ROLLBACK_IN_PROGRESS")));

            update(template(firstQueue, 60, true, 60), "false").statusCode(400)
                    .body(containsString("<Code>ValidationError</Code>"))
                    .body(containsString("disable-rollback"));

            deleteLogGroup();
            update(template(firstQueue, 60, true, 60), "true").statusCode(200);
            CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");

            assertEquals("60", visibilityTimeout(lastQueue));
            assertEquals(logGroup, CfnRequests.physicalIdUnauthenticated(stackName, "Taken"));

            update(template(firstQueue, 90, true, 60), "false").statusCode(200);
            CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");
        } finally {
            CfnStackWaits.deleteStack(stackName);
        }
    }

    @Test
    void rollbackStackReturnsToTheStateFromBeforeTheFailedUpdate() {
        try {
            pauseUpdate();

            rollbackStack().statusCode(200).body(containsString("<StackId>arn:"));
            CfnStackWaits.awaitStatus(stackName, "UPDATE_ROLLBACK_COMPLETE");

            assertEquals("30", visibilityTimeout(firstQueue));
            assertEquals("30", visibilityTimeout(lastQueue));
            CfnRequests.cfn("GetTemplate", stackName).when().post("/").then().statusCode(200)
                    .body(not(containsString("Taken")));

            rollbackStack().statusCode(400).body(containsString("UPDATE_ROLLBACK_COMPLETE"));
            update(template(firstQueue, 60, false, 60), "false").statusCode(200);
            CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");
        } finally {
            CfnStackWaits.deleteStack(stackName);
            deleteLogGroup();
        }
    }

    /** The queue's snapshot is from between both updates, so putting it back would not restore the stable state. */
    @Test
    void rollbackStackReportsAResourceTwoFailedUpdatesChanged() {
        try {
            pauseUpdate();
            update(template(firstQueue, 90, true, 60), "true").statusCode(200);
            CfnStackWaits.awaitStatus(stackName, "UPDATE_FAILED");

            rollbackStack().statusCode(200);
            CfnStackWaits.awaitStatus(stackName, "UPDATE_ROLLBACK_FAILED");

            assertEquals("90", visibilityTimeout(firstQueue));
            CfnStackWaits.continueUpdateRollback(stackName, null, "First");
            CfnStackWaits.awaitStatus(stackName, "UPDATE_ROLLBACK_COMPLETE");
            update(template(firstQueue, 45, false, 30), "false").statusCode(200);
            CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");
            assertEquals("45", visibilityTimeout(firstQueue));
        } finally {
            CfnStackWaits.deleteStack(stackName);
            deleteLogGroup();
        }
    }

    @Test
    void rollbackStackKeepsAResourceTheSecondFailedUpdateReturnedToItsStableState() {
        try {
            pauseUpdate();
            update(template(firstQueue, 30, true, 60), "true").statusCode(200);
            CfnStackWaits.awaitStatus(stackName, "UPDATE_FAILED");

            rollbackStack().statusCode(200);
            CfnStackWaits.awaitStatus(stackName, "UPDATE_ROLLBACK_COMPLETE");

            assertEquals("30", visibilityTimeout(firstQueue));
        } finally {
            CfnStackWaits.deleteStack(stackName);
            deleteLogGroup();
        }
    }

    /** The key's stable definition is not in the failed template, so the retry has to read it from the stable one. */
    @Test
    void aRetryClearsWhatItDropsFromAResourceTheFailedUpdateLeftOut() throws Exception {
        try {
            createStack(withKey(template(firstQueue, 30, false, 30), "\"Description\":\"stable\""));
            String keyId = CfnRequests.physicalIdUnauthenticated(stackName, "Key");
            update(template(firstQueue, 60, true, 60), "true").statusCode(200);
            CfnStackWaits.awaitStatus(stackName, "UPDATE_FAILED");
            assertEquals("stable", keyDescription(keyId));

            deleteLogGroup();
            update(withKey(template(firstQueue, 60, true, 60), "\"Enabled\":true"), "true").statusCode(200);
            CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");

            assertEquals(keyId, CfnRequests.physicalIdUnauthenticated(stackName, "Key"));
            assertEquals("", keyDescription(keyId));
        } finally {
            CfnStackWaits.deleteStack(stackName);
        }
    }

    /** The failed update was to give the last queue another name and never got there. */
    @Test
    void anUpdateBackToTheStableStateKeepsAResourceTheFailedOneDidNotReach() {
        String stable = withLastQueueName(template(firstQueue, 30, false, 30), null);
        try {
            createStack(stable);
            String queue = CfnRequests.physicalIdUnauthenticated(stackName, "Last");
            update(template(firstQueue, 30, true, 30), "true").statusCode(200);
            CfnStackWaits.awaitStatus(stackName, "UPDATE_FAILED");

            assertEquals(List.of(), replacementOfLast(stable));
            update(stable, "true").statusCode(200);
            CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");

            assertEquals(queue, CfnRequests.physicalIdUnauthenticated(stackName, "Last"));
            assertEquals("30", visibilityTimeout(queue.substring(queue.lastIndexOf('/') + 1)));
            assertQueueAbsent(lastQueue);
        } finally {
            CfnStackWaits.deleteStack(stackName);
            deleteLogGroup();
        }
    }

    /** The first failed update made the queue, the second was to rename it and did not get there. */
    @Test
    void aRetryKeepsAResourceThatOnlyAFailedUpdateMade() {
        String renamed = lastQueue + "-extra";
        String unnamed = withExtraQueue(template(firstQueue, 30, true, 30), "\"Properties\":{\"DelaySeconds\":5}");
        try {
            createStack();
            update(unnamed, "true").statusCode(200);
            CfnStackWaits.awaitStatus(stackName, "UPDATE_FAILED");
            String queue = CfnRequests.physicalIdUnauthenticated(stackName, "Extra");
            update(withExtraQueue(template(firstQueue, 30, true, 30),
                    "\"DependsOn\":\"Taken\",\"Properties\":{\"QueueName\":\"%s\"}".formatted(renamed)), "true")
                    .statusCode(200);
            CfnStackWaits.awaitStatus(stackName, "UPDATE_FAILED");

            deleteLogGroup();
            update(unnamed, "true").statusCode(200);
            CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");

            assertEquals(queue, CfnRequests.physicalIdUnauthenticated(stackName, "Extra"));
            assertQueueAbsent(renamed);
        } finally {
            CfnStackWaits.deleteStack(stackName);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aRetryReplacesAResourceTheFailedUpdateDidNotReach(boolean leftOut) {
        String renamed = lastQueue + "-renamed";
        String retry = withLastQueueName(template(firstQueue, 60, true, 30), renamed);
        try {
            createStack();
            update(leftOut ? retry.replace("\"Last\":", "\"Other\":") : retry, "true").statusCode(200);
            CfnStackWaits.awaitStatus(stackName, "UPDATE_FAILED");

            deleteLogGroup();
            assertEquals(List.of("True"), replacementOfLast(retry));
            update(retry, "true").statusCode(200);
            CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");

            assertEquals(queueUrl(renamed), CfnRequests.physicalIdUnauthenticated(stackName, "Last"));
            assertQueueAbsent(lastQueue);
        } finally {
            CfnStackWaits.deleteStack(stackName);
        }
    }

    @Test
    void aMalformedDisableRollbackIsRefusedBeforeTheUpdateStarts() {
        try {
            createStack();

            update(template(firstQueue, 60, false, 60), "yes").statusCode(400)
                    .body(containsString("<Code>MalformedInput</Code>"));

            assertEquals("30", visibilityTimeout(firstQueue));
        } finally {
            CfnStackWaits.deleteStack(stackName);
            deleteLogGroup();
        }
    }

    /** Only the child's own update disabled rollback; the parent's later one did not. */
    @Test
    void aNestedStackRollsBackWithItsParentAfterItsOwnUpdateDisabledRollback() {
        String stableBucket = stackName + "-stable";
        String failingBucket = stackName + "-failing";
        String stableUrl = NestedTemplates.host(stableBucket, template(firstQueue, 30, false, 30));
        String failingUrl = NestedTemplates.host(failingBucket, template(firstQueue, 60, true, 60));
        try {
            createStack(parentTemplate(stableUrl));
            String childName = CfnRequests.physicalIdUnauthenticated(stackName, "Child").split("/")[1];
            CfnRequests.cfn("UpdateStack", childName)
                    .formParam("TemplateBody", template(firstQueue, 45, false, 30))
                    .formParam("DisableRollback", "true")
                    .when().post("/").then().statusCode(200);
            CfnStackWaits.awaitStatus(childName, "UPDATE_COMPLETE");

            update(parentTemplate(failingUrl), "false").statusCode(200);
            CfnStackWaits.awaitStatus(stackName, "UPDATE_ROLLBACK_COMPLETE");
            CfnStackWaits.awaitStatus(childName, "UPDATE_ROLLBACK_COMPLETE");

            assertEquals("45", visibilityTimeout(firstQueue));
        } finally {
            CfnStackWaits.deleteStack(stackName);
            deleteLogGroup();
            NestedTemplates.delete(stableBucket);
            NestedTemplates.delete(failingBucket);
        }
    }

    @Test
    void anUpdateThatReplacesAResourceRollsBackAnyway() {
        String replacement = firstQueue + "-new";
        try {
            createStack();
            update(template(replacement, 30, true, 30), "true").statusCode(200);
            CfnStackWaits.awaitStatus(stackName, "UPDATE_ROLLBACK_COMPLETE");

            queueUrl(firstQueue);
            assertQueueAbsent(replacement);
        } finally {
            CfnStackWaits.deleteStack(stackName);
            deleteLogGroup();
        }
    }

    @Test
    void executeChangeSetTakesDisableRollback() {
        try {
            createStack();
            CfnRequests.cfn("CreateChangeSet", stackName)
                    .formParam("ChangeSetName", "paused")
                    .formParam("TemplateBody", template(firstQueue, 60, true, 60))
                    .when().post("/").then().statusCode(200);
            CfnRequests.cfn("ExecuteChangeSet", stackName)
                    .formParam("ChangeSetName", "paused")
                    .formParam("DisableRollback", "true")
                    .when().post("/").then().statusCode(200);
            CfnStackWaits.awaitStatus(stackName, "UPDATE_FAILED");

            assertEquals("60", visibilityTimeout(firstQueue));
        } finally {
            CfnStackWaits.deleteStack(stackName);
            deleteLogGroup();
        }
    }

    @Test
    void rollbackStackDeletesAStackThatNeverCompleted() {
        takeLogGroup();
        try {
            CfnRequests.cfn("CreateStack", stackName)
                    .formParam("TemplateBody", template(firstQueue, 30, true, 30))
                    .formParam("DisableRollback", "true")
                    .when().post("/").then().statusCode(200);
            CfnStackWaits.awaitStatus(stackName, "CREATE_FAILED");

            rollbackStack().statusCode(200);
            CfnStackWaits.awaitStackDeleted(stackName);

            assertQueueAbsent(firstQueue);
        } finally {
            CfnStackWaits.deleteStack(stackName);
            deleteLogGroup();
        }
    }

    @ParameterizedTest
    @CsvSource({"Retain, true", "RetainExceptOnCreate, false"})
    void rollbackStackOfAFailedCreateDeletesWhatThePolicyDoesNotKeep(String policy, String retainExceptOnCreate) {
        try {
            keepFailedCreate(policy);

            CfnRequests.cfn("RollbackStack", stackName)
                    .formParam("RetainExceptOnCreate", retainExceptOnCreate)
                    .when().post("/").then().statusCode(200);
            CfnStackWaits.awaitStackDeleted(stackName);

            assertQueueAbsent(firstQueue);
        } finally {
            CfnStackWaits.deleteStack(stackName);
            deleteLogGroup();
        }
    }

    @Test
    void rollbackStackOfAFailedCreateKeepsWhatRetainMarks() {
        try {
            keepFailedCreate("Retain");

            rollbackStack().statusCode(200);
            CfnStackWaits.awaitStackDeleted(stackName);

            QueryRequests.postUnsignedQuery(Map.of("Action", "DeleteQueue", "QueueUrl", queueUrl(firstQueue)));
        } finally {
            CfnStackWaits.deleteStack(stackName);
            deleteLogGroup();
        }
    }

    /** Leaves a stack in CREATE_FAILED that made the first queue, whose DeletionPolicy is {@code policy}. */
    private void keepFailedCreate(String policy) {
        takeLogGroup();
        CfnRequests.cfn("CreateStack", stackName)
                .formParam("TemplateBody", template(firstQueue, 30, true, 30)
                        .replace("\"First\":{", "\"First\":{\"DeletionPolicy\":\"" + policy + "\","))
                .formParam("DisableRollback", "true")
                .when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stackName, "CREATE_FAILED");
    }

    /** Creates the stack, then fails an update of it: the first queue is updated, the last one is not reached. */
    private void pauseUpdate() {
        createStack();
        update(template(firstQueue, 60, true, 60), "true").statusCode(200);
        CfnStackWaits.awaitStatus(stackName, "UPDATE_FAILED");
    }

    private void createStack() {
        createStack(template(firstQueue, 30, false, 30));
    }

    private void createStack(String template) {
        takeLogGroup();
        CfnRequests.cfn("CreateStack", stackName)
                .formParam("TemplateBody", template)
                .when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");
    }

    private void takeLogGroup() {
        logs("CreateLogGroup", Map.of("logGroupName", logGroup)).then().statusCode(200);
    }

    private void deleteLogGroup() {
        logs("DeleteLogGroup", Map.of("logGroupName", logGroup)).then().statusCode(200);
    }

    private ValidatableResponse update(String template, String disableRollback) {
        return CfnRequests.cfn("UpdateStack", stackName)
                .formParam("TemplateBody", template)
                .formParam("DisableRollback", disableRollback)
                .when().post("/").then();
    }

    private ValidatableResponse rollbackStack() {
        return CfnRequests.cfn("RollbackStack", stackName).when().post("/").then();
    }

    private String template(String firstQueueName, int firstTimeout, boolean withTaken, int lastTimeout) {
        String taken = withTaken ? """
                "Taken":{"Type":"AWS::Logs::LogGroup","DependsOn":"First","Properties":{"LogGroupName":"%s"}},
                """.formatted(logGroup) : "";
        return """
                {"Resources":{
                  "First":{"Type":"AWS::SQS::Queue","Properties":{"QueueName":"%s","VisibilityTimeout":%d}},
                  %s
                  "Last":{"Type":"AWS::SQS::Queue","DependsOn":"%s",
                    "Properties":{"QueueName":"%s","VisibilityTimeout":%d}}
                }}
                """.formatted(firstQueueName, firstTimeout, taken, withTaken ? "Taken" : "First", lastQueue,
                lastTimeout);
    }

    private static String withExtraQueue(String template, String members) {
        return template.replace("{\"Resources\":{", "{\"Resources\":{\"Extra\":{\"Type\":\"AWS::SQS::Queue\",%s},"
                .formatted(members));
    }

    private String withLastQueueName(String template, String name) {
        return template.replace("\"QueueName\":\"" + lastQueue + "\",",
                name == null ? "" : "\"QueueName\":\"" + name + "\",");
    }

    /** What a change set to {@code template} says of replacing the last queue, nothing when it does not change it. */
    private List<String> replacementOfLast(String template) {
        CfnRequests.cfn("CreateChangeSet", stackName).formParam("ChangeSetName", "preview")
                .formParam("ChangeSetType", "UPDATE").formParam("TemplateBody", template)
                .when().post("/").then().statusCode(200);
        return CfnRequests.cfn("DescribeChangeSet", stackName).formParam("ChangeSetName", "preview")
                .when().post("/").then().statusCode(200).extract().xmlPath()
                .getList("**.findAll { it.name() == 'ResourceChange' && it.LogicalResourceId == 'Last' }.Replacement");
    }

    private static String withKey(String template, String keyProperties) {
        return template.replace("{\"Resources\":{", """
                {"Resources":{
                  "Key":{"Type":"AWS::KMS::Key","Properties":{%s}},
                """.formatted(keyProperties));
    }

    private static String parentTemplate(String childUrl) {
        return """
                {"Resources":{"Child":{"Type":"AWS::CloudFormation::Stack","Properties":{"TemplateURL":"%s"}}}}
                """.formatted(childUrl);
    }

    private static String keyDescription(String keyId) throws Exception {
        return RestAssuredJsonUtils.awsActionJson("TrentService", "DescribeKey", "{\"KeyId\":\"%s\"}".formatted(keyId))
                .path("KeyMetadata").path("Description").asString("");
    }
}
