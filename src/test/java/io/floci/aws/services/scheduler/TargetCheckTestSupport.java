package io.floci.aws.services.scheduler;

import io.floci.aws.core.common.AwsException;
import org.junit.jupiter.api.function.Executable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Shared by the tests of what CreateSchedule and UpdateSchedule check of a target. */
final class TargetCheckTestSupport {

    private TargetCheckTestSupport() {
    }

    /** The ARN of {@code target}, a service and its resource such as {@code sqs:q}, in us-east-1. */
    static String targetArn(String target) {
        String[] parts = target.split(":", 2);
        return "arn:aws:" + parts[0] + ":us-east-1:000000000000:" + parts[1];
    }

    static void assertValidationException(String message, Executable check) {
        AwsException refused = assertThrows(AwsException.class, check);
        assertEquals("ValidationException", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        assertEquals(message, refused.getMessage());
    }
}
