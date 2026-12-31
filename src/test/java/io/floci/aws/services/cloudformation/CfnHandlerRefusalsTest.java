package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnHandlerPermissions.Handler;
import io.floci.aws.services.iam.IamAuthorizedActions;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The reasons CloudFormation gives a resource whose handler's call was refused, as the vendored
 * {@code aws/cfn-handler-refusals.json} words them. The SQS, SNS, Logs and tagging forms are the ones AWS's evaluation
 * suite records ({@code behavioral/cloudformation__iam__*}).
 */
class CfnHandlerRefusalsTest {

    private static final String CALLER = "arn:aws:sts::123456789012:assumed-role/deployer/AWSCloudFormation";
    private static final String UUID = "[0-9a-f-]{36}";

    @Test
    void handlersMakeTheirCallsUnderCloudFormationsSession() {
        assertEquals("AWSCloudFormation", CfnHandlerRefusals.sessionName());
    }

    @Test
    void aQueuesRefusalWritesTheActionInLowerCase() {
        String resource = "arn:aws:sqs:us-east-1:123456789012:q";
        assertReason(CfnHandlerRefusals.reason(List.of("sqs"), "CreateQueue", refused("sqs:CreateQueue", resource)),
                quoted(refused("sqs:createqueue", resource)) + " \\(Service: Sqs, Status Code: 403, Request ID: "
                        + UUID + "\\) \\(SDK Attempt Count: 1\\)", "AccessDenied");
    }

    @Test
    void aTopicsRefusalWritesItsServiceInUpperCase() {
        String resource = "arn:aws:sns:us-east-1:123456789012:t";
        assertReason(CfnHandlerRefusals.reason(List.of("sns"), "CreateTopic", refused("sns:CreateTopic", resource)),
                quoted(refused("SNS:CreateTopic", resource)) + " \\(Service: Sns, Status Code: 403, Request ID: "
                        + UUID + "\\) \\(SDK Attempt Count: 1\\)", "AccessDenied");
    }

    @Test
    void aLogGroupsRefusalCarriesTheStatusAwsWasRecordedWith() {
        String resource = "arn:aws:logs:us-east-1:123456789012:log-group:g";
        String message = refused("logs:CreateLogGroup", resource);
        assertReason(CfnHandlerRefusals.reason(List.of("logs"), "CreateLogGroup", message), quoted(message)
                + " \\(Service: CloudWatchLogs, Status Code: 400, Request ID: " + UUID + "\\) \\(SDK Attempt Count:"
                + " 1\\)", "AccessDenied");
    }

    @Test
    void aCallIsNamedAsTheProviderMakingItSignsIt() {
        List<String> signingNames = IamAuthorizedActions.scopesOf("cloudwatch");
        assertEquals("cloudwatch", signingNames.getFirst());
        assertTrue(signingNames.contains("monitoring"), signingNames::toString);
        String resource = "arn:aws:cloudwatch:us-east-1:123456789012:alarm:a";

        String alarm = refused("cloudwatch:PutMetricAlarm", resource);
        assertReason(CfnHandlerRefusals.reason(signingNames, "PutMetricAlarm", alarm), quoted(alarm)
                + " \\(Service: CloudWatch, Status Code: 403, Request ID: " + UUID + "\\) \\(SDK Attempt Count: 1\\)",
                "AccessDenied");
        String delete = refused("cloudwatch:DeleteAlarms", resource);
        assertReason(CfnHandlerRefusals.reason(signingNames, "DeleteAlarms", delete), quoted(delete)
                + " \\(Service: AmazonCloudWatch; Status Code: 403; Error Code: AccessDeniedException; Request ID: "
                + UUID + "; Proxy: null\\)", "AccessDenied");
    }

    @Test
    void anS3RefusalCarriesTheExtendedRequestId() {
        String message = refused("s3:CreateBucket", "arn:aws:s3:::b");
        assertReason(CfnHandlerRefusals.reason(List.of("s3"), "CreateBucket", message), quoted(message)
                + " \\(Service: S3, Status Code: 403, Request ID: [0-9A-F]{16}, Extended Request ID: [0-9a-f]{64}\\)"
                + " \\(SDK Attempt Count: 1\\)", "AccessDenied");
    }

    @Test
    void aRefusedTaggingCallIsReportedAsItsOwnClass() {
        String resource = "arn:aws:sqs:us-east-1:123456789012:q";
        String reason = CfnHandlerRefusals.reason(List.of("sqs"), "TagQueue", refused("sqs:TagQueue", resource));
        assertTrue(reason.matches("Resource handler returned message: \"Encountered a permissions error performing a"
                + " tagging operation, please add required tag permissions\\. See https://repost\\.aws/knowledge-center"
                + "/cloudformation-tagging-permission-error for how to resolve\\. Resource handler returned message: \""
                + Pattern.quote(refused("sqs:tagqueue", resource)) + " \\(Service: Sqs, Status Code: 403, Request ID: "
                + UUID + "\\) \\(SDK Attempt Count: 1\\)\"\" \\(RequestToken: " + UUID
                + ", HandlerErrorCode: UnauthorizedTaggingOperation\\)"), reason);
    }

    @Test
    void aServiceTheTableDoesNotNameRelaysTheRefusalAlone() {
        String message = refused("dynamodb:CreateTable", "arn:aws:dynamodb:us-east-1:123456789012:table/t");
        assertReason(CfnHandlerRefusals.reason(List.of("dynamodb"), "CreateTable", message), quoted(message),
                "AccessDenied");
    }

    @Test
    void aRoleCloudFormationCannotAssumeIsRefusedAsTheEmulatorAnswersIt() {
        String role = "arn:aws:iam::123456789012:role/deployer";
        AwsException refusal = CfnHandlerRefusals.unassumableRole(role);
        assertEquals("ValidationError", refusal.getErrorCode());
        assertEquals("Role " + role + " is invalid or cannot be assumed", refusal.getMessage());
        assertEquals(400, refusal.getHttpStatus());
    }

    @Test
    void eachOperationRefusesTheRoleOfTheMemberItsHandlerReads() {
        assertEquals(Optional.of("RoleARN"), CfnHandlerRefusals.unassumableRoleMember("DeleteStack"));
        assertEquals(Optional.of("AdministrationRoleARN"), CfnHandlerRefusals.unassumableRoleMember("UpdateStackSet"));
        assertEquals(Optional.empty(), CfnHandlerRefusals.unassumableRoleMember("DescribeStacks"));
    }

    @Test
    void aResourceHandsItsServiceEachRoleAPropertyNamedForOneHolds() {
        String role = "arn:aws:iam::123456789012:role/";
        ObjectNode properties = JacksonConfig.jsonMapper().createObjectNode()
                .put("Role", role + "a")
                .put("ExecutionRoleArn", role + "b")
                .put("TaskRoleARN", role + "a")
                .put("RoleName", "c")
                .put("UserArn", role + "d")
                .put("LambdaRole", "arn:aws:iam::123456789012:user/e");
        properties.putObject("Settings").put("ServiceRole", role + "f");
        properties.putArray("Targets").addObject().put("RoleArn", role + "g");

        assertEquals(List.of(role + "a", role + "b", role + "f", role + "g"),
                CfnHandlerRefusals.passedRoles(properties));
    }

    @Test
    void aRoleNestedPastTheWalksDepthIsNotRead() {
        assertEquals(List.of("arn:aws:iam::123456789012:role/r"), CfnHandlerRefusals.passedRoles(nested(8)));
        assertEquals(List.of(), CfnHandlerRefusals.passedRoles(nested(9)));
    }

    @Test
    void theRolesAreDecidedAsTheCallerBeforeACreateOrAnUpdate() {
        assertEquals("iam:PassRole", CfnHandlerRefusals.passRoleAction());
        assertTrue(CfnHandlerRefusals.passesRoles(Handler.CREATE, true));
        assertTrue(CfnHandlerRefusals.passesRoles(Handler.UPDATE, true));
        assertFalse(CfnHandlerRefusals.passesRoles(Handler.DELETE, true));
        assertFalse(CfnHandlerRefusals.passesRoles(Handler.CREATE, false));
    }

    @Test
    void aRoleTheCallerMayNotPassIsReportedWithNoCallsDiagnostic() {
        String message = refused("iam:PassRole", "arn:aws:iam::123456789012:role/r");
        assertReason(CfnHandlerRefusals.passRoleReason("AWS::StepFunctions::StateMachine", message), quoted(message),
                "AccessDenied");
    }

    @Test
    void aTypeCloudFormationProvisionsItselfReportsTheRefusalAsItReads() {
        String message = refused("iam:PassRole", "arn:aws:iam::123456789012:role/r");
        assertEquals(message, CfnHandlerRefusals.passRoleReason("AWS::CloudFormation::Stack", message));
        assertEquals(message, CfnHandlerRefusals.passRoleReason("AWS::AccessAnalyzer::Analyzer", message));
    }

    @Test
    void aFileWithoutTheEnvelopeIsRefused() {
        String file = "{\"shapes\":{\"Attempts\":{\"template\":\"{attempts}\"}}}";
        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> CfnHandlerRefusals.vendored(
                new ByteArrayInputStream(file.getBytes(StandardCharsets.UTF_8))));
        assertEquals("aws/cfn-handler-refusals.json gives no envelope shape", failure.getMessage());
    }

    private static void assertReason(String reason, String message, String errorClass) {
        assertTrue(reason.matches("Resource handler returned message: \"" + message + "\" \\(RequestToken: " + UUID
                + ", HandlerErrorCode: " + errorClass + "\\)"), reason);
    }

    private static String refused(String action, String resource) {
        return "User: " + CALLER + " is not authorized to perform: " + action + " on resource: " + resource
                + " because no identity-based policy allows the " + action + " action";
    }

    /** Properties holding a role in an object {@code depth} levels below them. */
    private static ObjectNode nested(int depth) {
        ObjectNode properties = JacksonConfig.jsonMapper().createObjectNode();
        ObjectNode inner = properties;
        for (int level = 0; level < depth; level++) {
            inner = inner.putObject("Level");
        }
        inner.put("Role", "arn:aws:iam::123456789012:role/r");
        return properties;
    }

    private static String quoted(String message) {
        return Pattern.quote(message);
    }
}
