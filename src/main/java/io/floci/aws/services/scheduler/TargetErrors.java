package io.floci.aws.services.scheduler;

import io.floci.aws.core.common.AwsException;

/** The errors that templated and universal targets share. */
final class TargetErrors {

    private TargetErrors() {
    }

    static AwsException wrongArnFormat(String targetArn) {
        return validation("Parameter " + targetArn + " is not valid. Reason: Provided Arn is not in correct format.");
    }

    static AwsException unsupportedService(String service) {
        return validation(service + " is not a supported service for a target.");
    }

    static AwsException validation(String message) {
        return new AwsException("ValidationException", message, 400);
    }
}
