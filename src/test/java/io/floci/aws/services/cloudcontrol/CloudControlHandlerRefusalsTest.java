package io.floci.aws.services.cloudcontrol;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudcontrol.CloudControlHandlerRequests.Account;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CloudControlHandlerRefusalsTest {

    private static final String UUID = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";

    @Test
    void aHandlerStatingItsOwnSentenceNamesTheOperationOfItsCall() {
        assertEquals("Error occurred during operation 'DeleteParameter'.",
                CloudControlHandlerRefusals.failedCall("ssm:DeleteParameter"));
        assertEquals("Error occurred during operation 'PutParameter'.",
                CloudControlHandlerRefusals.deniedCreate("ssm:PutParameter", null, "User: x is not authorized"));
    }

    @Test
    void aCreateRelaysTheRefusalInTheRenderingOfTheClientItsHandlerRelays() {
        String relayed = CloudControlHandlerRefusals.deniedCreate("sqs:CreateQueue", "Sqs",
                "User: x is not authorized");

        assertTrue(relayed.matches("User: x is not authorized \\(Service: Sqs, Status Code: 403, Request ID: " + UUID
                + "\\) \\(SDK Attempt Count: 1\\)"), relayed);
    }

    @Test
    void eachPathReportsADeniedCallUnderTheCodeTheEmulatorGivesIt() {
        assertEquals("AccessDenied", CloudControlHandlerRefusals.createCode());
        assertEquals("GeneralServiceException", CloudControlHandlerRefusals.failedCallCode());
    }

    @Test
    void aReadNamesTheDeniedCallInTheEnvelopeOfASynchronousVerdict() {
        AwsException read = CloudControlHandlerRefusals.deniedRead("AWS::Logs::LogGroup", "logs:DescribeLogGroups");

        assertEquals("AccessDeniedException", read.getErrorCode());
        assertEquals(403, read.getHttpStatus());
        assertTrue(read.getMessage().matches("AWS::Logs::LogGroup Handler returned status FAILED: Access denied for"
                + " operation 'logs:DescribeLogGroups'\\. \\(HandlerErrorCode: AccessDenied, RequestToken: " + UUID
                + "\\)"), read.getMessage());
    }

    @Test
    void aListingRelaysTheRefusalInTheAccountItsHandlerGivesOrStatesItsOwnSentence() {
        AwsException relayed = CloudControlHandlerRefusals.deniedListing("AWS::Logs::LogGroup",
                "logs:DescribeLogGroups", new Account("CloudWatchLogs", 400), "User: x is not authorized");

        assertEquals("InvalidRequestException", relayed.getErrorCode());
        assertEquals(400, relayed.getHttpStatus());
        assertTrue(relayed.getMessage().matches("AWS::Logs::LogGroup Handler returned status FAILED: User: x is not"
                + " authorized \\(Service: CloudWatchLogs, Status Code: 400, Request ID: " + UUID + "\\) \\(SDK Attempt"
                + " Count: 1\\) \\(HandlerErrorCode: InvalidRequest, RequestToken: " + UUID + "\\)"),
                relayed.getMessage());
        assertTrue(CloudControlHandlerRefusals.deniedListing("AWS::Test::Thing", "test:ListThings", null, "User: x")
                .getMessage().startsWith("AWS::Test::Thing Handler returned status FAILED: Error occurred during"
                        + " operation 'ListThings'. (HandlerErrorCode: InvalidRequest, "));
    }

    @Test
    void aRolesSessionIsNamedByATokenMintedForEachRequest() {
        String first = CloudControlHandlerRefusals.sessionName().orElseThrow();
        String second = CloudControlHandlerRefusals.sessionName().orElseThrow();
        assertTrue(first.matches("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[0-9a-f]{4}-[0-9a-f]{12}"), first);
        assertTrue(!first.equals(second), first);
    }

    @Test
    void aRoleCloudFormationCannotAssumeIsRefusedAsTheSuiteRecordsIt() {
        String role = "arn:aws:iam::123456789012:role/handlers";
        AwsException refusal = CloudControlHandlerRefusals.unassumableRole(role);
        assertEquals("AccessDeniedException", refusal.getErrorCode());
        assertEquals("Unable to assume role " + role + ": the role is either invalid or does not grant CloudFormation "
                + "permission to assume it", refusal.getMessage());
        assertEquals(403, refusal.getHttpStatus());
    }

    @Test
    void aTableWordingNoSentenceFailsToLoad() {
        assertThrows(IllegalStateException.class, () -> CloudControlHandlerRefusals.vendored(json("""
                {"refusals": {"downstreamFailure": "x", "deniedCall": "y", "handlerFailure": "z",
                  "deniedCallStatus": 403, "relayedAttempts": 1}}""")));
        assertThrows(IllegalStateException.class, () -> CloudControlHandlerRefusals.vendored(json("""
                {"refusals": {"downstreamFailure": "x", "deniedCall": "y", "handlerFailure": "z", "relayed": "r",
                  "deniedCallStatus": "403", "relayedAttempts": 1}}""")));
        assertThrows(IllegalStateException.class, () -> CloudControlHandlerRefusals.vendored(json("""
                {"refusals": {"downstreamFailure": "x", "deniedCall": "y", "handlerFailure": "z", "relayed": "r",
                  "deniedCallStatus": 403, "relayedAttempts": 1, "createCode": "AccessDenied"}}""")));
    }

    private static ByteArrayInputStream json(String text) {
        return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }
}
