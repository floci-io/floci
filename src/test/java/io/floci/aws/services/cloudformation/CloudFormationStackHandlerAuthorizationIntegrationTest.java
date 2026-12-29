package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.xml.element.Node;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.util.List;
import java.util.regex.Pattern;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * With IAM enforcement on, the call a stack resource's handler makes to the service behind it is made with the
 * stack's role, or with its caller's credentials when it has none, and a refused call fails the resource with the
 * reason CloudFormation gives. The answers are the ones AWS's evaluation suite records
 * ({@code behavioral/cloudformation__iam__sqs}, {@code __sns}, {@code __logs}).
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationStackHandlerAuthorizationIntegrationTest {

    private static final String ACCOUNT = "434343434343";
    private static final String REGION = "us-east-1";
    private static final String CFN = auth(ACCOUNT, REGION, "cloudformation");
    private static final String TRUST = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
              "Principal":{"Service":"cloudformation.amazonaws.com"},"Action":"sts:AssumeRole"}]}""";
    private static final String ID = "[0-9a-f-]{36}";
    private static final String TOKEN = "\\(RequestToken: " + ID + ", HandlerErrorCode: AccessDenied\\)";
    private static final String TAGGING_TOKEN = "\\(RequestToken: " + ID
            + ", HandlerErrorCode: UnauthorizedTaggingOperation\\)";
    private static final String TAGGING = Pattern.quote("Encountered a permissions error performing a tagging"
            + " operation, please add required tag permissions. See"
            + " https://repost.aws/knowledge-center/cloudformation-tagging-permission-error for how to resolve."
            + " Resource handler returned message: \"");
    /** AWS::SQS::Queue's create, update and delete handler permissions, as the suite's check grants them. */
    private static final List<String> QUEUE_HANDLERS = List.of("sqs:CreateQueue", "sqs:GetQueueUrl",
            "sqs:GetQueueAttributes", "sqs:ListQueueTags", "sqs:TagQueue", "sqs:SetQueueAttributes",
            "sqs:UntagQueue", "sqs:DeleteQueue");

    @TestHTTPResource
    URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String suffix = Long.toString(System.nanoTime(), 36);

    @Test
    void aRoleMissingTheQueuesCreateCallFailsItAsCloudFormationReportsIt() {
        String queue = name("q-denied");
        String denied = role("q-denied", "sqs:GetQueueUrl", "sqs:DeleteQueue");
        String stack = createStack("q-denied", queue(queue), denied, true);

        assertEquals("CREATE_FAILED", CfnStackWaits.awaitTerminal(stack, CFN).status());
        assertReason(CfnStackWaits.failedResourceReason(stack, CFN), "User: " + Pattern.quote(session(denied))
                + " is not authorized to perform: sqs:createqueue on resource: "
                + Pattern.quote(queueArn(queue)) + " because no identity-based policy allows the sqs:createqueue"
                + " action \\(Service: Sqs, Status Code: 403, Request ID: " + ID + "\\) \\(SDK Attempt Count: 1\\)\" "
                + TOKEN);
        assertEquals(400, queueUrl(queue).extract().statusCode(), "the refused queue was created");

        String allowed = role("q-allowed", "sqs:CreateQueue", "sqs:GetQueueUrl", "sqs:DeleteQueue");
        String created = createStack("q-allowed", queue(name("q-allowed")), allowed, false);
        assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(created, CFN).status());
        assertEquals(allowed, describe(created).extract().xmlPath()
                .getString("DescribeStacksResponse.DescribeStacksResult.Stacks.member.RoleARN"));
    }

    @Test
    void aTopicsRefusalSpellsTheActionAsSnsDoes() {
        String topic = name("t-denied");
        String denied = role("t-denied", "sns:DeleteTopic");
        String stack = createStack("t-denied", """
                {"Resources":{"Topic":{"Type":"AWS::SNS::Topic","Properties":{"TopicName":"%s"}}}}"""
                .formatted(topic), denied, true);

        assertEquals("CREATE_FAILED", CfnStackWaits.awaitTerminal(stack, CFN).status());
        assertReason(CfnStackWaits.failedResourceReason(stack, CFN), "User: " + Pattern.quote(session(denied))
                + " is not authorized to perform: SNS:CreateTopic on resource: "
                + Pattern.quote("arn:aws:sns:" + REGION + ":" + ACCOUNT + ":" + topic)
                + " because no identity-based policy allows the SNS:CreateTopic action \\(Service: Sns, Status Code:"
                + " 403, Request ID: " + ID + "\\) \\(SDK Attempt Count: 1\\)\" " + TOKEN);
    }

    @Test
    void aLogGroupsRefusalCarriesTheStatusCloudWatchLogsAnswersWith() {
        String group = name("lg-denied");
        String denied = role("lg-denied", "logs:DeleteLogGroup");
        String stack = createStack("lg-denied", """
                {"Resources":{"Group":{"Type":"AWS::Logs::LogGroup","Properties":{"LogGroupName":"%s"}}}}"""
                .formatted(group), denied, true);

        assertEquals("CREATE_FAILED", CfnStackWaits.awaitTerminal(stack, CFN).status());
        assertReason(CfnStackWaits.failedResourceReason(stack, CFN), "User: " + Pattern.quote(session(denied))
                + " is not authorized to perform: logs:CreateLogGroup on resource: "
                + Pattern.quote("arn:aws:logs:" + REGION + ":" + ACCOUNT + ":log-group:" + group)
                + " because no identity-based policy allows the logs:CreateLogGroup action \\(Service: CloudWatchLogs,"
                + " Status Code: 400, Request ID: " + ID + "\\) \\(SDK Attempt Count: 1\\)\" " + TOKEN);
    }

    @Test
    void aDeleteTheStacksRoleMayNotMakeFailsAndAnotherRoleThenDeletes() {
        String queue = name("q-delete");
        String denied = role("q-delete", "sqs:CreateQueue", "sqs:GetQueueUrl");
        String stack = createStack("q-delete", queue(queue), denied, false);
        assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stack, CFN).status());

        // A delete naming no role is made with the stack's.
        cfn(CFN, "DeleteStack", "StackName", stack).statusCode(200);
        assertEquals("DELETE_FAILED", CfnStackWaits.awaitTerminal(stack, CFN).status());
        assertReason(eventReason(stack, "Queue", "DELETE_FAILED"), "User: " + Pattern.quote(session(denied))
                + " is not authorized to perform: sqs:deletequeue on resource: " + Pattern.quote(queueArn(queue))
                + " because no identity-based policy allows the sqs:deletequeue action \\(Service: Sqs, Status Code:"
                + " 403, Request ID: " + ID + "\\) \\(SDK Attempt Count: 1\\)\" " + TOKEN);
        assertEquals(200, queueUrl(queue).extract().statusCode(), "the queue refused its delete is gone");

        String allowed = role("q-delete-ok", "sqs:DeleteQueue");
        cfn(CFN, "DeleteStack", "StackName", stack, "RoleARN", allowed).statusCode(200);
        CfnStackWaits.awaitStackDeleted(stack, CFN);
        assertEquals(400, queueUrl(queue).extract().statusCode(), "the deleted queue is still there");
    }

    @Test
    void anUpdateAndItsRollbackTheRoleMayNotMakeFailAndAnotherRoleRollsBack() {
        String queue = name("q-update");
        String allowed = role("q-update-ok", "sqs:CreateQueue", "sqs:GetQueueUrl", "sqs:SetQueueAttributes",
                "sqs:DeleteQueue");
        String stack = createStack("q-update", queue(queue, 30), allowed, false);
        assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stack, CFN).status());

        // The update's call is refused, and so is the rollback's own property restore, which calls it again.
        String denied = role("q-update-denied", "sqs:CreateQueue", "sqs:GetQueueUrl", "sqs:DeleteQueue");
        cfn(CFN, "UpdateStack", "StackName", stack, "TemplateBody", queue(queue, 60), "RoleARN", denied)
                .statusCode(200);
        assertEquals("UPDATE_ROLLBACK_FAILED", CfnStackWaits.awaitTerminal(stack, CFN).status());
        List<String> refusals = eventReasons(stack, "Queue", "UPDATE_FAILED");
        assertEquals(2, refusals.size(), refusals.toString());
        for (String reason : refusals) {
            assertReason(reason, "User: " + Pattern.quote(session(denied))
                    + " is not authorized to perform: sqs:setqueueattributes on resource: "
                    + Pattern.quote(queueArn(queue)) + " because no identity-based policy allows the"
                    + " sqs:setqueueattributes action \\(Service: Sqs, Status Code: 403, Request ID: " + ID
                    + "\\) \\(SDK Attempt Count: 1\\)\" " + TOKEN);
        }
        assertEquals("30", visibilityTimeout(queue), "the refused update changed the queue");

        cfn(CFN, "ContinueUpdateRollback", "StackName", stack, "RoleARN", allowed).statusCode(200);
        assertEquals("UPDATE_ROLLBACK_COMPLETE", CfnStackWaits.awaitTerminal(stack, CFN).status());
        assertEquals("30", visibilityTimeout(queue));
    }

    @Test
    void anUpdateAddingATagTheRoleMayNotTagFailsAsATaggingOperationAndRollsBack() {
        String queue = name("q-tag");
        String denied = role("q-tag", QUEUE_HANDLERS.stream().filter(action -> !action.equals("sqs:TagQueue"))
                .toArray(String[]::new));
        String stack = createStack("q-tag", queue(queue), denied, false);
        assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stack, CFN).status());

        cfn(CFN, "UpdateStack", "StackName", stack, "TemplateBody", taggedQueue(queue, "after"), "RoleARN", denied)
                .statusCode(200);

        assertEquals("UPDATE_ROLLBACK_COMPLETE", CfnStackWaits.awaitTerminal(stack, CFN).status());
        assertReason(eventReason(stack, "Queue", "UPDATE_FAILED"), TAGGING + "User: " + Pattern.quote(session(denied))
                + " is not authorized to perform: sqs:tagqueue on resource: " + Pattern.quote(queueArn(queue))
                + " because no identity-based policy allows the sqs:tagqueue action \\(Service: Sqs, Status Code: 403,"
                + " Request ID: " + ID + "\\) \\(SDK Attempt Count: 1\\)\"\" " + TAGGING_TOKEN);
        assertEquals(1, eventReasons(stack, "Queue", "UPDATE_COMPLETE").size(), "the rollback's restore");
        assertEquals(0, queueTagCount(queue), "the refused update tagged the queue");
    }

    @Test
    void anUpdateDroppingATagTheRoleMayNotUntagFailsAsATaggingOperation() {
        String queue = name("q-untag");
        String allowed = role("q-untag-ok", QUEUE_HANDLERS.toArray(String[]::new));
        String stack = createStack("q-untag", taggedQueue(queue, "before"), allowed, false);
        assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stack, CFN).status());

        String denied = role("q-untag", QUEUE_HANDLERS.stream().filter(action -> !action.equals("sqs:UntagQueue"))
                .toArray(String[]::new));
        cfn(CFN, "UpdateStack", "StackName", stack, "TemplateBody", queue(queue), "RoleARN", denied)
                .statusCode(200);

        assertEquals("UPDATE_ROLLBACK_COMPLETE", CfnStackWaits.awaitTerminal(stack, CFN).status());
        assertReason(eventReason(stack, "Queue", "UPDATE_FAILED"), TAGGING + "User: " + Pattern.quote(session(denied))
                + " is not authorized to perform: sqs:untagqueue on resource: " + Pattern.quote(queueArn(queue))
                + " because no identity-based policy allows the sqs:untagqueue action \\(Service: Sqs, Status Code:"
                + " 403, Request ID: " + ID + "\\) \\(SDK Attempt Count: 1\\)\"\" " + TAGGING_TOKEN);
        assertEquals(1, queueTagCount(queue), "the refused update untagged the queue");
    }

    @Test
    void aGeneratedNameIsDecidedAsTheQueueIsCreatedUnderIt() {
        String stack = name("gen");
        String prefix = "arn:aws:sqs:" + REGION + ":" + ACCOUNT + ":" + stack + "-Queue-";
        String elsewhere = role("gen-elsewhere", "{\"Effect\":\"Allow\",\"Action\":\"sqs:CreateQueue\","
                + "\"Resource\":\"arn:aws:sqs:" + REGION + ":" + ACCOUNT + ":other-*\"}");
        createStack(stack, "gen", "{\"Resources\":{\"Queue\":{\"Type\":\"AWS::SQS::Queue\"}}}", elsewhere, true);
        assertEquals("CREATE_FAILED", CfnStackWaits.awaitTerminal(stack, CFN).status());
        assertReason(CfnStackWaits.failedResourceReason(stack, CFN), "User: " + Pattern.quote(session(elsewhere))
                + " is not authorized to perform: sqs:createqueue on resource: " + Pattern.quote(prefix)
                + "[0-9a-f]{12} because .*");

        String generated = name("gen-ok");
        String matching = role("gen-matching", "{\"Effect\":\"Allow\",\"Action\":\"sqs:CreateQueue\","
                + "\"Resource\":\"arn:aws:sqs:" + REGION + ":" + ACCOUNT + ":" + generated + "-Queue-*\"},"
                + "{\"Effect\":\"Allow\",\"Action\":\"sqs:DeleteQueue\",\"Resource\":\"*\"}");
        createStack(generated, "gen-ok", "{\"Resources\":{\"Queue\":{\"Type\":\"AWS::SQS::Queue\"}}}", matching,
                false);
        assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(generated, CFN).status());
    }

    @Test
    void withNoRoleTheCallIsTheCallersOwn() {
        String user = name("caller");
        String key = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"), user)
                .accessKeyId();
        String caller = auth(key, REGION, "cloudformation");
        String stacks = "{\"Effect\":\"Allow\",\"Action\":\"cloudformation:*\",\"Resource\":\"*\"}";
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), user, "p", policy(stacks));
        String queue = name("q-caller");
        String stack = name("caller");
        cfn(caller, "CreateStack", "StackName", stack, "TemplateBody", queue(queue), "DisableRollback", "true")
                .statusCode(200);
        cleanup.register(() -> {
            cfn(CFN, "DeleteStack", "StackName", stack);
            CfnStackWaits.awaitStackDeleted(stack, CFN);
        });

        assertEquals("CREATE_FAILED", CfnStackWaits.awaitTerminal(stack, CFN).status());
        assertReason(CfnStackWaits.failedResourceReason(stack, CFN), "User: " + Pattern.quote(
                "arn:aws:iam::" + ACCOUNT + ":user/" + user) + " is not authorized to perform: sqs:createqueue on"
                + " resource: " + Pattern.quote(queueArn(queue)) + " because no identity-based policy allows the"
                + " sqs:createqueue action \\(Service: Sqs, Status Code: 403, Request ID: " + ID + "\\) \\(SDK Attempt"
                + " Count: 1\\)\" " + TOKEN);
    }

    /**
     * With no role, a resource whose properties hand its service a role is created only if the caller may pass that
     * role, to the service the resource's calls pass it to; with a role, the role it names is not decided as the
     * caller's. The refusal fails the resource as AWS's emulator reports it ({@code pass_role.rs}).
     */
    @Test
    void withNoRoleTheCallerMustBeAllowedToPassTheRoleAResourceHandsItsService() {
        String user = name("passer");
        String key = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"), user)
                .accessKeyId();
        String caller = auth(key, REGION, "cloudformation");
        String machineRole = EnforcementFixtures.createRole(cleanup, baseUri.getPort(), ACCOUNT, "/",
                name("machine"), TRUST.replace("cloudformation.amazonaws.com", "states.amazonaws.com"),
                policy("{\"Effect\":\"Allow\",\"Action\":\"logs:*\",\"Resource\":\"*\"}"));
        String calls = "{\"Effect\":\"Allow\",\"Action\":[\"cloudformation:*\",\"states:*\"],\"Resource\":\"*\"}";
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), user, "p", policy(calls));

        String refusal = "User: " + Pattern.quote("arn:aws:iam::" + ACCOUNT + ":user/" + user) + " is not authorized"
                + " to perform: iam:PassRole on resource: " + Pattern.quote(machineRole) + " because no identity-based"
                + " policy allows the iam:PassRole action\" " + TOKEN;
        String denied = callerStack(caller, "pass-denied", machine(name("m-denied"), machineRole));
        assertEquals("CREATE_FAILED", CfnStackWaits.awaitTerminal(denied, CFN).status());
        assertReason(CfnStackWaits.failedResourceReason(denied, CFN), refusal);

        String elsewhere = "{\"Effect\":\"Allow\",\"Action\":\"iam:PassRole\",\"Resource\":\"" + machineRole
                + "\",\"Condition\":{\"StringEquals\":{\"iam:PassedToService\":\"lambda.amazonaws.com\"}}}";
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), user, "p",
                policy(calls + "," + elsewhere));
        String toLambda = callerStack(caller, "pass-lambda", machine(name("m-lambda"), machineRole));
        assertEquals("CREATE_FAILED", CfnStackWaits.awaitTerminal(toLambda, CFN).status());
        assertReason(CfnStackWaits.failedResourceReason(toLambda, CFN), refusal);

        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), user, "p",
                policy(calls + "," + elsewhere.replace("lambda.amazonaws.com", "states.amazonaws.com")));
        String passed = callerStack(caller, "pass-allowed", machine(name("m-allowed"), machineRole));
        assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(passed, CFN).status());

        String asRole = name("pass-role");
        cfn(CFN, "CreateStack", "StackName", asRole, "TemplateBody", machine(name("m-role"), machineRole), "RoleARN",
                role("pass-role", "states:*"), "DisableRollback", "true").statusCode(200);
        cleanup.register(() -> {
            cfn(CFN, "DeleteStack", "StackName", asRole);
            CfnStackWaits.awaitStackDeleted(asRole, CFN);
        });
        assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(asRole, CFN).status());
    }

    /**
     * A nested stack handed a role in its parameters is decided as any resource is, before its template is read, and
     * its refusal is reported as it reads, as CloudFormation reports a type it provisions itself.
     */
    @Test
    void aNestedStackHandedARoleTheCallerMayNotPassReportsTheRefusalAsItReads() {
        String user = name("nester");
        String key = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"), user)
                .accessKeyId();
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), user, "p",
                policy("{\"Effect\":\"Allow\",\"Action\":\"cloudformation:*\",\"Resource\":\"*\"}"));
        String handed = role("handed", "logs:*");
        String stack = callerStack(auth(key, REGION, "cloudformation"), "nested", """
                {"Resources":{"Child":{"Type":"AWS::CloudFormation::Stack","Properties":{
                  "TemplateURL":"https://s3.amazonaws.com/nowhere/child.json",
                  "Parameters":{"ExecutionRoleArn":"%s"}}}}}""".formatted(handed));

        assertEquals("CREATE_FAILED", CfnStackWaits.awaitTerminal(stack, CFN).status());
        assertEquals("User: arn:aws:iam::" + ACCOUNT + ":user/" + user + " is not authorized to perform: iam:PassRole"
                + " on resource: " + handed + " because no identity-based policy allows the iam:PassRole action",
                CfnStackWaits.failedResourceReason(stack, CFN));
    }

    /** The stack {@code base} names, created by {@code caller} with no role from {@code template}. */
    private String callerStack(String caller, String base, String template) {
        String stack = name(base);
        cfn(caller, "CreateStack", "StackName", stack, "TemplateBody", template, "DisableRollback", "true")
                .statusCode(200);
        cleanup.register(() -> {
            cfn(CFN, "DeleteStack", "StackName", stack);
            CfnStackWaits.awaitStackDeleted(stack, CFN);
        });
        return stack;
    }

    private static String machine(String name, String roleArn) {
        String definition = "{\"StartAt\":\"Done\",\"States\":{\"Done\":{\"Type\":\"Pass\",\"End\":true}}}";
        return """
                {"Resources":{"Machine":{"Type":"AWS::StepFunctions::StateMachine","Properties":{
                  "StateMachineName":"%s","RoleArn":"%s","DefinitionString":"%s"}}}}"""
                .formatted(name, roleArn, definition.replace("\"", "\\\""));
    }

    private void assertReason(String reason, String quotedMessage) {
        assertTrue(reason.matches("Resource handler returned message: \"" + quotedMessage), reason);
    }

    private String name(String base) {
        return "cfn-hp-" + base + "-" + suffix;
    }

    private static String queueArn(String queue) {
        return "arn:aws:sqs:" + REGION + ":" + ACCOUNT + ":" + queue;
    }

    private static String session(String roleArn) {
        return "arn:aws:sts::" + ACCOUNT + ":assumed-role/" + roleArn.substring(roleArn.lastIndexOf('/') + 1)
                + "/AWSCloudFormation";
    }

    private static String queue(String queue) {
        return "{\"Resources\":{\"Queue\":{\"Type\":\"AWS::SQS::Queue\",\"Properties\":{\"QueueName\":\"" + queue
                + "\"}}}}";
    }

    private static String queue(String queue, int visibilityTimeout) {
        return "{\"Resources\":{\"Queue\":{\"Type\":\"AWS::SQS::Queue\",\"Properties\":{\"QueueName\":\"" + queue
                + "\",\"VisibilityTimeout\":" + visibilityTimeout + "}}}}";
    }

    @Test
    void aRoleCloudFormationCannotAssumeIsRefusedBeforeTheStackIsCreated() {
        String untrusted = EnforcementFixtures.createRole(cleanup, baseUri.getPort(), ACCOUNT, "/", name("untrusted"),
                TRUST.replace("cloudformation.amazonaws.com", "lambda.amazonaws.com"),
                policy("{\"Effect\":\"Allow\",\"Action\":\"*\",\"Resource\":\"*\"}"));
        String stack = name("untrusted");

        cfn(CFN, "CreateStack", "StackName", stack, "TemplateBody", queue(name("q-untrusted")), "RoleARN", untrusted)
                .statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("ValidationError"))
                .body("ErrorResponse.Error.Message", equalTo("Role " + untrusted + " is invalid or cannot be assumed"));
        cfn(CFN, "DescribeStacks", "StackName", stack).statusCode(400);

        String kept = name("kept");
        cfn(CFN, "CreateStack", "StackName", kept, "TemplateBody", queue(name("q-kept"))).statusCode(200);
        cleanup.register(() -> cfn(CFN, "DeleteStack", "StackName", kept));
        for (String operation : List.of("UpdateStack", "CreateChangeSet", "DeleteStack", "RollbackStack",
                "ContinueUpdateRollback")) {
            cfn(CFN, operation, "StackName", kept, "UsePreviousTemplate", "true", "ChangeSetName", name("cs"),
                    "RoleARN", untrusted)
                    .statusCode(400)
                    .body("ErrorResponse.Error.Code", equalTo("ValidationError"))
                    .body("ErrorResponse.Error.Message",
                            equalTo("Role " + untrusted + " is invalid or cannot be assumed"));
        }
        cfn(CFN, "DescribeStacks", "StackName", kept).statusCode(200).body(not(containsString(untrusted)));
    }

    @Test
    void aStackSetsAdministrationRoleCloudFormationCannotAssumeIsRefused() {
        String untrusted = EnforcementFixtures.createRole(cleanup, baseUri.getPort(), ACCOUNT, "/",
                name("ss-untrusted"), TRUST.replace("cloudformation.amazonaws.com", "lambda.amazonaws.com"),
                policy("{\"Effect\":\"Allow\",\"Action\":\"*\",\"Resource\":\"*\"}"));
        String stackSet = name("ss");
        String refused = "Role " + untrusted + " is invalid or cannot be assumed";

        cfn(CFN, "CreateStackSet", "StackSetName", stackSet, "TemplateBody", queue(name("q-ss")),
                "AdministrationRoleARN", untrusted)
                .statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("ValidationError"))
                .body("ErrorResponse.Error.Message", equalTo(refused));
        cfn(CFN, "DescribeStackSet", "StackSetName", stackSet).statusCode(404);

        cfn(CFN, "CreateStackSet", "StackSetName", stackSet, "TemplateBody", queue(name("q-ss"))).statusCode(200);
        cleanup.register(() -> cfn(CFN, "DeleteStackSet", "StackSetName", stackSet));
        cfn(CFN, "UpdateStackSet", "StackSetName", stackSet, "TemplateBody", queue(name("q-ss2")),
                "AdministrationRoleARN", untrusted)
                .statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("ValidationError"))
                .body("ErrorResponse.Error.Message", equalTo(refused));
    }

    private static String taggedQueue(String queue, String stage) {
        return "{\"Resources\":{\"Queue\":{\"Type\":\"AWS::SQS::Queue\",\"Properties\":{\"QueueName\":\"" + queue
                + "\",\"Tags\":[{\"Key\":\"stage\",\"Value\":\"" + stage + "\"}]}}}}";
    }

    private static String policy(String statements) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + statements + "]}";
    }

    /** A role trusting CloudFormation, allowed each of {@code grants}: an action on any resource, or a statement. */
    private String role(String base, String... grants) {
        StringBuilder statements = new StringBuilder();
        for (String grant : grants) {
            statements.append(statements.isEmpty() ? "" : ",").append(grant.startsWith("{") ? grant
                    : "{\"Effect\":\"Allow\",\"Action\":\"" + grant + "\",\"Resource\":\"*\"}");
        }
        return EnforcementFixtures.createRole(cleanup, baseUri.getPort(), ACCOUNT, "/", name(base), TRUST,
                policy(statements.toString()));
    }

    private String createStack(String base, String template, String roleArn, boolean disableRollback) {
        String stack = name(base);
        createStack(stack, base, template, roleArn, disableRollback);
        return stack;
    }

    private void createStack(String stack, String base, String template, String roleArn, boolean disableRollback) {
        cfn(CFN, "CreateStack", "StackName", stack, "TemplateBody", template, "RoleARN", roleArn,
                "DisableRollback", Boolean.toString(disableRollback)).statusCode(200);
        String cleanupRole = role(base + "-cleanup", "sqs:*", "sns:*", "logs:*");
        cleanup.register(() -> {
            cfn(CFN, "DeleteStack", "StackName", stack, "RoleARN", cleanupRole);
            CfnStackWaits.awaitStackDeleted(stack, CFN);
        });
    }

    private ValidatableResponse describe(String stack) {
        return cfn(CFN, "DescribeStacks", "StackName", stack).statusCode(200);
    }

    /** The reason of the newest event of {@code logicalId} in {@code status}. */
    private String eventReason(String stack, String logicalId, String status) {
        List<String> reasons = eventReasons(stack, logicalId, status);
        if (reasons.isEmpty()) {
            fail(stack + " has no " + status + " event of " + logicalId);
        }
        return reasons.getFirst();
    }

    /** The reasons of the events of {@code logicalId} in {@code status}, the newest first. */
    private List<String> eventReasons(String stack, String logicalId, String status) {
        List<Node> newestFirst = cfn(CFN, "DescribeStackEvents", "StackName", stack).statusCode(200).extract()
                .xmlPath().getList("**.findAll { it.name() == 'member' }", Node.class);
        return newestFirst.stream()
                .filter(event -> logicalId.equals(event.getNode("LogicalResourceId").value())
                        && status.equals(event.getNode("ResourceStatus").value()))
                .map(event -> event.getNode("ResourceStatusReason").value())
                .toList();
    }

    private static String visibilityTimeout(String queue) {
        String url = queueUrl(queue).statusCode(200).extract().xmlPath()
                .getString("GetQueueUrlResponse.GetQueueUrlResult.QueueUrl");
        return given().header("Authorization", auth(ACCOUNT, REGION, "sqs"))
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "GetQueueAttributes").formParam("QueueUrl", url)
                .formParam("AttributeName.1", "VisibilityTimeout")
                .post("/").then().statusCode(200).extract().xmlPath()
                .getString("GetQueueAttributesResponse.GetQueueAttributesResult.Attribute.find { it.Name =="
                        + " 'VisibilityTimeout' }.Value");
    }

    private static int queueTagCount(String queue) {
        String url = queueUrl(queue).statusCode(200).extract().xmlPath()
                .getString("GetQueueUrlResponse.GetQueueUrlResult.QueueUrl");
        return given().header("Authorization", auth(ACCOUNT, REGION, "sqs"))
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "ListQueueTags").formParam("QueueUrl", url)
                .post("/").then().statusCode(200).extract().xmlPath()
                .getList("ListQueueTagsResponse.ListQueueTagsResult.Tag").size();
    }

    private static ValidatableResponse queueUrl(String queue) {
        return given().header("Authorization", auth(ACCOUNT, REGION, "sqs"))
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "GetQueueUrl").formParam("QueueName", queue)
                .post("/").then();
    }

    private static ValidatableResponse cfn(String authorization, String action, String... params) {
        RequestSpecification request = given().header("Authorization", authorization)
                .contentType("application/x-www-form-urlencoded").formParam("Action", action);
        for (int i = 0; i < params.length; i += 2) {
            request.formParam(params[i], params[i + 1]);
        }
        return request.post("/").then();
    }
}
