package io.floci.aws.services.amazonmq;

import io.floci.aws.core.common.AwsException;

import java.util.Map;

/** Amazon MQ's errors, each naming the request member at fault in {@code errorAttribute}. */
final class AmazonMqErrors {

    private static final String ERROR_ATTRIBUTE = "errorAttribute";

    private AmazonMqErrors() {
    }

    static AwsException badRequest(String message, String attribute) {
        return new AwsException("BadRequestException", message, 400, Map.of(ERROR_ATTRIBUTE, attribute));
    }

    static AwsException notFound(String message, String attribute) {
        return new AwsException("NotFoundException", message, 404, Map.of(ERROR_ATTRIBUTE, attribute));
    }

    static AwsException conflict(String message, String attribute) {
        return new AwsException("ConflictException", message, 409, Map.of(ERROR_ATTRIBUTE, attribute));
    }

    static AwsException unparsed(String reason) {
        return badRequest("The specified configuration data could not be parsed for reason [" + reason
                + "]. Check your syntax.", "data");
    }

    /** A tag request naming a resource Amazon MQ never had. */
    static AwsException resourceNotFound() {
        return notFound("Resource was not found", "resource-arn");
    }
}
