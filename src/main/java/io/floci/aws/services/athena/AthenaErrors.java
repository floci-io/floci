package io.floci.aws.services.athena;

import io.floci.aws.core.common.AwsException;

import java.util.Map;

/** Athena's {@code InvalidRequestException} for a request it could read but not accept. */
final class AthenaErrors {

    private static final String INVALID_INPUT = "INVALID_INPUT";

    private AthenaErrors() {
    }

    static AwsException invalidInput(String message) {
        return new AwsException("InvalidRequestException", message, 400,
                Map.of("AthenaErrorCode", INVALID_INPUT, "ErrorCode", INVALID_INPUT));
    }
}
