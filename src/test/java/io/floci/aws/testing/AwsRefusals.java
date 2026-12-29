package io.floci.aws.testing;

import io.floci.aws.core.common.AwsException;
import org.junit.jupiter.api.function.Executable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Assertions on the requests a service refuses when a test calls it directly, without an SDK client. */
public final class AwsRefusals {

    private AwsRefusals() {
    }

    /** Asserts that {@code call} is refused with {@code code} and exactly {@code message} at HTTP 400. */
    public static void assertRefused(String code, String message, Executable call) {
        assertRefused(code, 400, message, call);
    }

    /** Asserts that {@code call} is refused with {@code code} and exactly {@code message} at HTTP {@code status}. */
    public static void assertRefused(String code, int status, String message, Executable call) {
        AwsException refused = assertThrows(AwsException.class, call);
        assertEquals(code, refused.getErrorCode());
        assertEquals(message, refused.getMessage());
        assertEquals(status, refused.getHttpStatus());
    }
}
