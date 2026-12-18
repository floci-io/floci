package io.floci.aws.services.bedrockruntime.backend;

import io.floci.aws.core.common.AwsException;

/**
 * The 400 {@code ValidationException} Bedrock Runtime answers when Converse, InvokeModel or
 * CountTokens receives a malformed request. One place holds the error code and status so every
 * request check in the service answers the same shape. {@link CliProtocol} maps the error kinds a
 * CLI backend reports through its own table, which also names each kind's stream exception.
 */
public final class BedrockValidationErrors {

    private static final String VALIDATION_EXCEPTION = "ValidationException";

    private BedrockValidationErrors() {
    }

    /** The error to throw for a request Bedrock refuses, carrying {@code message} as AWS words it. */
    public static AwsException invalid(String message) {
        return new AwsException(VALIDATION_EXCEPTION, message, 400);
    }
}
