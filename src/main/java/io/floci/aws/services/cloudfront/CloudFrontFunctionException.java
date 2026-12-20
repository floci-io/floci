package io.floci.aws.services.cloudfront;

/** A CloudFront function threw, timed out or could not be compiled. */
class CloudFrontFunctionException extends RuntimeException {

    CloudFrontFunctionException(String message) {
        super(message);
    }
}
