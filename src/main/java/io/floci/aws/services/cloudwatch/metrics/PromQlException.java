package io.floci.aws.services.cloudwatch.metrics;

/**
 * A request CloudWatch's Prometheus-compatible API refuses, answered in the Prometheus error envelope with its HTTP
 * status and {@code errorType}: {@code bad_data} for a parameter or selector it cannot use (400), {@code execution} for
 * a request beyond a limit the user guide gives a 422 (the 30-day range), and {@code unavailable} for one past the
 * guide's per-account concurrency, which it gives a 429.
 */
final class PromQlException extends RuntimeException {

    static final String BAD_DATA = "bad_data";
    static final String EXECUTION = "execution";
    static final String UNAVAILABLE = "unavailable";

    private final int status;
    private final String errorType;

    PromQlException(int status, String errorType, String message) {
        super(message);
        this.status = status;
        this.errorType = errorType;
    }

    static PromQlException badData(String message) {
        return new PromQlException(400, BAD_DATA, message);
    }

    int status() {
        return status;
    }

    String errorType() {
        return errorType;
    }
}
