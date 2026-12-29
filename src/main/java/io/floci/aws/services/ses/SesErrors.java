package io.floci.aws.services.ses;

import io.floci.aws.core.common.AwsException;

/** The errors SES v2 answers from its own checks, as opposed to those of {@code SmithyValidationErrors}. */
final class SesErrors {

    private SesErrors() {
    }

    static AwsException badRequest(String message) {
        return new AwsException("BadRequestException", message, 400);
    }
}
