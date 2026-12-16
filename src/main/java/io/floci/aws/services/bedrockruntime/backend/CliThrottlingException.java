package io.floci.aws.services.bedrockruntime.backend;

import io.floci.aws.core.common.AwsException;

/**
 * A ThrottlingException whose cli command said how long the caller should wait before retrying.
 * {@link CliThrottlingExceptionMapper} sends that delay as the {@code Retry-After} and
 * {@code x-amz-retry-after} headers; a throttling error without one stays a plain {@link AwsException}.
 */
public final class CliThrottlingException extends AwsException {

    private static final CliProtocol.ErrorMapping THROTTLING = CliProtocol.errorMapping(CliProtocol.THROTTLING);

    private final int retryAfterSeconds;

    CliThrottlingException(String message, int retryAfterSeconds) {
        super(THROTTLING.errorCode(), message, THROTTLING.httpStatus());
        this.retryAfterSeconds = retryAfterSeconds;
    }

    /** The delay the command asked for, in whole seconds; never negative. */
    public int retryAfterSeconds() {
        return retryAfterSeconds;
    }
}
