package io.floci.aws.services.imagebuilder;

import io.floci.aws.core.common.AwsException;

/** The errors EC2 Image Builder answers with, in its own words. */
final class ImageBuilderErrors {

    private ImageBuilderErrors() {
    }

    static AwsException missing(String field) {
        return new AwsException("InvalidRequestException", "Your request is invalid. Request must contain ['" + field
                + "'] properties. Verify your request and try again.", 400);
    }

    static AwsException invalid(String parameter, String reason) {
        return new AwsException("InvalidParameterValueException",
                "The value supplied for parameter '" + parameter + "' is not valid. " + reason, 400);
    }

    static AwsException invalidCombination(String parameters, String reason) {
        return new AwsException("InvalidParameterCombinationException",
                "The value supplied for parameter " + parameters + " is not valid. " + reason, 400);
    }

    static AwsException notFound(String resource, String arn) {
        return new AwsException("ResourceNotFoundException",
                "The following required resource '" + resource + "' cannot be found: '" + arn + "'.", 404);
    }

    static AwsException alreadyExists(String resource, String arn) {
        return new AwsException("ResourceAlreadyExistsException",
                "The following resource '" + resource + "' already exists: '" + arn + "'.", 400);
    }

    static AwsException idempotentMismatch() {
        return new AwsException("IdempotentParameterMismatchException",
                "The request parameters do not match those in the original idempotent request.", 400);
    }

    static AwsException dryRun() {
        return new AwsException("DryRunOperationException",
                "Request would have succeeded, but dryRun flag is set.", 412);
    }
}
