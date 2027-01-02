package io.floci.aws.services.sqs;

/** The messages a send is refused with, as AWS was recorded giving them unless noted. */
final class SqsFifoSendRefusals {

    static final String INVALID_PARAMETER_TYPE = "com.amazon.coral.service#InvalidParameterValueException";

    /** With MissingParameter for SendMessage, and InvalidParameterValue for a whole SendMessageBatch. */
    static final String MISSING_GROUP_ID = "The request must contain the parameter MessageGroupId.";
    static final String MISSING_DEDUPLICATION_ID = "The queue should either have ContentBasedDeduplication enabled or "
            + "MessageDeduplicationId provided explicitly";

    static final String WRONG_QUEUE_TYPE = "The request include parameter that is not valid for this queue type";

    static String standardQueue(String id) {
        return "Value " + id + " for parameter MessageDeduplicationId is invalid. Reason: " + WRONG_QUEUE_TYPE + ".";
    }

    private SqsFifoSendRefusals() {
    }

    /** For a whole SendMessageBatch. Recorded for an empty MessageDeduplicationId, inferred for other invalid IDs. */
    static String invalidInBatch(String parameter) {
        return parameter + " can only include alphanumeric and punctuation characters. 1 to 128 in length";
    }

    /** For SendMessage. */
    static String invalid(String parameter, String value) {
        return "Value " + value + " for parameter " + parameter + " is invalid. Reason: " + invalidInBatch(parameter)
                + ".";
    }
}
