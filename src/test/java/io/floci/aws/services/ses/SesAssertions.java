package io.floci.aws.services.ses;

import io.floci.aws.core.common.AwsException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

final class SesAssertions {

    private SesAssertions() {
    }

    static void assertBadRequest(String message, Runnable call) {
        AwsException e = assertThrows(AwsException.class, call::run);
        assertEquals("BadRequestException", e.getErrorCode());
        assertEquals(400, e.getHttpStatus());
        assertEquals(message, e.getMessage());
    }
}
