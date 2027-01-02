package io.floci.aws.services.fis;

import io.floci.aws.core.common.AwsException;

import java.util.Arrays;
import java.util.Optional;
import java.util.Set;

/**
 * One running {@code aws:kinesis:stream-*} action that fails calls.
 *
 * @param kind       the error the action injects, and the operations it injects it into
 * @param percentage the share of matching calls, from 1 to 100, that fail
 * @param streamArns the streams whose calls it impairs, from the action's resolved {@code KinesisStreams} target
 */
record FisStreamFault(Kind kind, int percentage, Set<String> streamArns) {

    static boolean isStreamAction(String actionId) {
        return Kind.find(actionId).isPresent();
    }

    boolean matches(String operation, String streamArn) {
        return kind.operations.contains(operation) && streamArns.contains(streamArn);
    }

    /** An action, with the operations AWS's action reference lists for it. */
    enum Kind {
        THROUGHPUT_EXCEEDED("aws:kinesis:stream-provisioned-throughput-exception",
                Set.of("GetRecords", "GetShardIterator", "PutRecord", "PutRecords"),
                "ProvisionedThroughputExceededException",
                "The request rate for the stream is too high, or the requested data is too large for the "
                        + "available throughput. Reduce the frequency or size of your requests."),
        EXPIRED_ITERATOR("aws:kinesis:stream-expired-iterator-exception",
                Set.of("GetRecords"),
                "ExpiredIteratorException",
                "The provided iterator exceeds the maximum age allowed.");

        private final String actionId;
        private final Set<String> operations;
        private final String errorCode;
        private final String message;

        Kind(String actionId, Set<String> operations, String errorCode, String message) {
            this.actionId = actionId;
            this.operations = operations;
            this.errorCode = errorCode;
            this.message = message;
        }

        static Kind of(String actionId) {
            return find(actionId).orElseThrow(
                    () -> new IllegalArgumentException("Not a Kinesis stream action: " + actionId));
        }

        private static Optional<Kind> find(String actionId) {
            return Arrays.stream(values()).filter(kind -> kind.actionId.equals(actionId)).findFirst();
        }

        /** Whether any of the actions impairs {@code operation}. */
        static boolean anyImpairs(String operation) {
            return Arrays.stream(values()).anyMatch(kind -> kind.operations.contains(operation));
        }

        String actionId() {
            return actionId;
        }

        AwsException error() {
            return new AwsException(errorCode, message, 400);
        }
    }
}
