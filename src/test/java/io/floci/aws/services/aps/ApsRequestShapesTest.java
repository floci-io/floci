package io.floci.aws.services.aps;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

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

    private static void check(String operation, String request) {
        ApsRequestShapes.check(operation, JSON.readTree(request));
    }
}
