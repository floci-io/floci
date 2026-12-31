package io.floci.aws.services.aps;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static io.floci.aws.services.aps.ApsValidationAssertions.assertInvalidField;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ApsRequestShapesTest {

    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();
    private static final String GROUP_ARN = "arn:aws:logs:us-east-1:000000000000:log-group:/aws/vendedlogs/amp:*";

    @Test
    void aLogGroupArnMustNameTheGroupsStreamsAsTheModelsPatternDoes() {
        assertDoesNotThrow(() -> check("CreateLoggingConfiguration",
                "{\"workspaceId\":\"ws-1\",\"logGroupArn\":\"" + GROUP_ARN + "\"}"));

        AwsException noStreams = assertThrows(AwsException.class, () -> check("CreateLoggingConfiguration",
                "{\"workspaceId\":\"ws-1\",\"logGroupArn\":\"" + GROUP_ARN.replace(":*", "") + "\"}"));
        assertEquals("ValidationException", noStreams.getErrorCode());
        assertEquals(400, noStreams.getHttpStatus());
        assertTrue(noStreams.getMessage().contains("logGroupArn"), noStreams.getMessage());
        assertEquals("FIELD_VALIDATION_FAILED", noStreams.getExtendedData().get("reason"));
    }

    @Test
    void aQueryLoggingConfigurationHasExactlyOneDestinationWithANonNegativeThreshold() {
        String destination = "{\"cloudWatchLogs\":{\"logGroupArn\":\"" + GROUP_ARN + "\"},"
                + "\"filters\":{\"qspThreshold\":0}}";
        assertDoesNotThrow(() -> check("CreateQueryLoggingConfiguration",
                "{\"workspaceId\":\"ws-1\",\"destinations\":[" + destination + "]}"));

        for (String destinations : new String[] {"[]", "[" + destination + "," + destination + "]",
            "[" + destination.replace("\"qspThreshold\":0", "\"qspThreshold\":-1") + "]",
            "[" + destination.replace(",\"filters\":{\"qspThreshold\":0}", "") + "]"}) {
            AwsException refused = assertThrows(AwsException.class, () -> check("UpdateQueryLoggingConfiguration",
                    "{\"workspaceId\":\"ws-1\",\"destinations\":" + destinations + "}"), destinations);
            assertEquals("ValidationException", refused.getErrorCode(), destinations);
        }
    }

    @Test
    void aResourcePolicyNeedsItsDocumentAndAClientTokenIsPrintableAscii() {
        assertDoesNotThrow(() -> check("PutResourcePolicy", "{\"workspaceId\":\"ws-1\",\"policyDocument\":\"{}\"}"));

        assertEquals("ValidationException", assertThrows(AwsException.class,
                () -> check("PutResourcePolicy", "{\"workspaceId\":\"ws-1\"}")).getErrorCode());
        assertEquals("ValidationException", assertThrows(AwsException.class,
                () -> check("DeleteResourcePolicy", "{\"workspaceId\":\"ws-1\",\"clientToken\":\"a b\"}"))
                .getErrorCode());
    }

    // Catches: a member's violation without the member in fieldList, or named with the operation or a list's [].
    @Test
    void aViolationNamesItsMemberInTheFieldList() {
        assertInvalidField("logGroupArn", assertThrows(AwsException.class, () -> check("CreateLoggingConfiguration",
                "{\"workspaceId\":\"ws-1\",\"logGroupArn\":\"" + GROUP_ARN.replace(":*", "") + "\"}")));
        assertInvalidField("destinations.filters.qspThreshold", assertThrows(AwsException.class,
                () -> check("CreateQueryLoggingConfiguration", "{\"workspaceId\":\"ws-1\",\"destinations\":[{"
                        + "\"cloudWatchLogs\":{\"logGroupArn\":\"" + GROUP_ARN + "\"},"
                        + "\"filters\":{\"qspThreshold\":-1}}]}")));
    }

    // Catches: an entry of limitsPerLabelSet missing a member it requires refused as the list, not as that member.
    @Test
    void aLabelSetLimitMissingAMemberIsRefusedAsThatMember() {
        assertInvalidField("limitsPerLabelSet.labelSet", assertThrows(AwsException.class,
                () -> ApsRequestShapes.checkMember("UpdateWorkspaceConfiguration", "limitsPerLabelSet",
                        JSON.readTree("[{\"limits\": {}}]"))));
        assertInvalidField("limitsPerLabelSet.limits", assertThrows(AwsException.class,
                () -> ApsRequestShapes.checkMember("UpdateWorkspaceConfiguration", "limitsPerLabelSet",
                        JSON.readTree("[{\"labelSet\": {}}]"))));
        assertDoesNotThrow(() -> ApsRequestShapes.checkMember("UpdateWorkspaceConfiguration", "limitsPerLabelSet",
                JSON.readTree("[{\"limits\": {\"maxSeries\": 10}, \"labelSet\": {}}]")));
    }

    // Catches: a page size or token the pager refuses answered without the member it is.
    @Test
    void aPageSizeOrTokenThePagerRefusesIsRefusedAsItsMember() {
        assertInvalidField("maxResults", assertThrows(AwsException.class, () -> ApsRequestShapes.maxResults("ten")));
        assertInvalidField("maxResults", assertThrows(AwsException.class,
                () -> ApsRequestShapes.page(List.of("a"), item -> item, 0, null, 100, 1000)));
        assertInvalidField("nextToken", assertThrows(AwsException.class,
                () -> ApsRequestShapes.page(List.of("a"), item -> item, null, "!", 100, 1000)));

        assertEquals(List.of("a"), ApsRequestShapes.page(List.of("a", "b"), item -> item, 1, null, 100, 1000).items());
    }

    private static void check(String operation, String request) {
        ApsRequestShapes.check(operation, JSON.readTree(request));
    }
}
