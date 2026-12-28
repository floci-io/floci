package io.floci.aws.testing;

import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.awscore.exception.AwsServiceException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Assertions on the errors an AWS SDK client throws. */
public final class AwsSdkErrors {

    private AwsSdkErrors() {
    }

    /** Asserts that {@code call} fails with the AWS error {@code code} at HTTP {@code status}, and returns it. */
    public static AwsServiceException assertAwsError(String code, int status, Executable call) {
        AwsServiceException error = assertThrows(AwsServiceException.class, call);
        return assertAwsError(code, status, error);
    }

    /** Like {@link #assertAwsError(String, int, Executable)}, and asserts that the error says {@code message}. */
    public static AwsServiceException assertAwsError(String code, int status, String message, Executable call) {
        AwsServiceException error = assertAwsError(code, status, call);
        assertEquals(message, error.awsErrorDetails().errorMessage());
        return error;
    }

    /** Checks an already caught SDK error, including errors tolerated during resource cleanup. */
    public static AwsServiceException assertAwsError(String code, int status, AwsServiceException error) {
        assertEquals(code, error.awsErrorDetails().errorCode());
        assertEquals(status, error.statusCode());
        return error;
    }
}
