package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SdkActionCallerTest {

    private static String sdkMessage(String service, String code, String message) {
        return new SdkActionCaller.ServiceException(service, code, message, 404, "r", "x").sdkMessage();
    }

    @Test
    void theErrorOfAService_isWordedAsTheSdkWordsIt() {
        assertEquals("No table (Service: DynamoDb, Status Code: 404, Request ID: r) (SDK Attempt Count: 1)",
                sdkMessage("dynamodb", "ResourceNotFoundException", "No table"));
        assertEquals("No stream (Service: Kinesis, Status Code: 404, Request ID: r, Extended Request ID: x) "
                + "(SDK Attempt Count: 1)", sdkMessage("kinesis", "ResourceNotFoundException", "No stream"));
        assertEquals("Service returned error code ResourceNotFound (Service: CloudWatch, Status Code: 404, "
                + "Request ID: r) (SDK Attempt Count: 1)", sdkMessage("cloudwatch", "ResourceNotFound", ""));
    }

    @Test
    void anActionOfAServiceWithAModel_isSupported() {
        assertTrue(SdkActionCaller.supports("sqs", "sendMessage"));
        assertFalse(SdkActionCaller.supports("sqs", "nope"));
        assertFalse(SdkActionCaller.supports("appflow", "startFlow"));
    }
}
