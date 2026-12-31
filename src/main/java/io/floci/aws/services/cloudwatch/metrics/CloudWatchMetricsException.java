package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.AwsException;

/**
 * A CloudWatch error whose Query code and JSON shape name differ.
 *
 * <p>CloudWatch is awsQueryCompatible: the Query {@code <Code>} and the
 * {@code x-amzn-query-error} header carry the {@code awsQueryError} code
 * ({@code MissingParameter}), while a JSON 1.0 or CBOR body's {@code __type} names the
 * model shape ({@code MissingRequiredParameterException}). The AWS SDK v2 picks the typed
 * exception from {@code __type}, so the code alone yields a generic {@code CloudWatchException}.
 * Keeping {@link #getErrorCode()} as the Query code and overriding {@link #jsonType()}
 * reproduces both surfaces.
 */
class CloudWatchMetricsException extends AwsException {

    private final String jsonType;

    private CloudWatchMetricsException(String errorCode, String jsonType, String message, int httpStatus) {
        super(errorCode, message, httpStatus);
        this.jsonType = jsonType;
    }

    static CloudWatchMetricsException missingParameter(String parameter) {
        return missingParameterMessage("The parameter " + parameter + " is required.");
    }

    static CloudWatchMetricsException noMetricDatum() {
        return missingParameterMessage("At least one MetricDatum object must be present in the request.");
    }

    static CloudWatchMetricsException missingParameterMessage(String message) {
        return new CloudWatchMetricsException("MissingParameter", "MissingRequiredParameterException", message, 400);
    }

    static CloudWatchMetricsException valueWithStatisticValues(String memberPath) {
        return invalidParameterCombination("The parameters " + memberPath + ".Value and " + memberPath
                + ".StatisticValues are mutually exclusive and you have specified both.");
    }

    static CloudWatchMetricsException invalidParameterValue(String message) {
        return new CloudWatchMetricsException("InvalidParameterValue", "InvalidParameterValueException", message, 400);
    }

    /**
     * A request its operation's validation refuses, where the body names the shape in its Coral namespace,
     * {@code com.amazon.coral.validate#ValidationException}, as recorded for the resource metrics configuration
     * operations.
     */
    static CloudWatchMetricsException validationError(String message) {
        return new CloudWatchMetricsException("ValidationError", "com.amazon.coral.validate#ValidationException",
                message, 400);
    }

    static CloudWatchMetricsException invalidParameterCombination(String message) {
        return new CloudWatchMetricsException("InvalidParameterCombination", "InvalidParameterCombinationException",
                message, 400);
    }

    static CloudWatchMetricsException invalidFormat() {
        return new CloudWatchMetricsException("InvalidFormat", "InvalidFormatFault", null, 400);
    }

    static CloudWatchMetricsException invalidNextToken(String message) {
        return new CloudWatchMetricsException("InvalidNextToken", "InvalidNextToken", message, 400);
    }

    static CloudWatchMetricsException limitExceeded(String message) {
        return new CloudWatchMetricsException("LimitExceededException", "LimitExceededException", message, 400);
    }

    @Override
    public String jsonType() {
        return jsonType;
    }
}
