package io.floci.aws.core.common;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/**
 * Base exception for AWS emulator errors.
 * Maps to AWS-style error responses with code, message, and HTTP status.
 * <p>
 * Some services use different error code formats for Query (XML) and JSON protocols.
 * {@link #jsonType()} returns the JSON-protocol {@code __type} value that the AWS SDK v2
 * uses to instantiate a specific typed exception rather than falling back to a generic one.
 * <p>
 * When {@link #getExtendedData()} is non-null, the exception mapper produces an extended
 * response with a {@code reason} and {@code detail} field (e.g. {@code reason: "CODE_ERROR"}
 * with structured code errors for schema validation failures).
 */
public class AwsException extends RuntimeException {

    /**
     * Maps Query-protocol error codes to their JSON-protocol {@code __type} equivalents.
     * Codes absent from this map are used as-is for both protocols.
     */
    private static final Map<String, String> JSON_TYPE_BY_QUERY_CODE = Map.ofEntries(
            Map.entry("AWS.SimpleQueueService.NonExistentQueue", "QueueDoesNotExist"),
            Map.entry("QueueAlreadyExists", "QueueNameExists"),
            Map.entry("ReceiptHandleIsInvalid", "ReceiptHandleIsInvalid"),
            Map.entry("AWS.SimpleQueueService.TooManyEntriesInBatchRequest", "TooManyEntriesInBatchRequest"),
            Map.entry("AWS.SimpleQueueService.EmptyBatchRequest", "EmptyBatchRequest"),
            Map.entry("BatchEntryIdNotUnique", "BatchEntryIdNotDistinct"),
            Map.entry("AWS.SimpleQueueService.BatchEntryIdsNotDistinct", "BatchEntryIdsNotDistinct"),
            Map.entry("AWS.SimpleQueueService.InvalidBatchEntryId", "InvalidBatchEntryId"),
            Map.entry("AWS.SimpleQueueService.UnsupportedOperation", "UnsupportedOperation"),
            Map.entry("AWS.SimpleQueueService.BatchRequestTooLong", "BatchRequestTooLong")
    );

    private final String errorCode;
    private final int httpStatus;
    private final Map<String, Object> extendedData;

    public AwsException(String errorCode, String message, int httpStatus) {
        this(errorCode, message, httpStatus, null);
    }

    public AwsException(String errorCode, String message, int httpStatus, Map<String, Object> extendedData) {
        super(message);
        this.errorCode = errorCode;
        this.httpStatus = httpStatus;
        this.extendedData = extendedData != null ? new HashMap<>(extendedData) : null;
    }

    public String getErrorCode() {
        return errorCode;
    }

    public int getHttpStatus() {
        return httpStatus;
    }

    public boolean isThrottling() {
        String code = errorCode != null ? errorCode : "";
        return httpStatus == 429
                || code.contains("Throttl")
                || code.contains("TooManyRequests")
                || "ActiveStatementsExceededException".equals(code)
                || "ProvisionedThroughputExceededException".equals(code);
    }

    /**
     * Returns the extended data for structured error responses, or {@code null} if not present.
     * Used for schema validation errors that include {@code reason: "CODE_ERROR"} and
     * {@code detail.codeErrors}.
     */
    public Map<String, Object> getExtendedData() {
        return extendedData != null ? Collections.unmodifiableMap(extendedData) : null;
    }

    /**
     * Returns the JSON-protocol {@code __type} value for this error.
     * The AWS SDK v2 uses this to map responses to typed exception classes.
     */
    public String jsonType() {
        return JSON_TYPE_BY_QUERY_CODE.getOrDefault(errorCode, errorCode);
    }
}
