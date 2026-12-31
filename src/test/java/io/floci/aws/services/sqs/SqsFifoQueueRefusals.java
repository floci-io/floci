package io.floci.aws.services.sqs;

/** The messages AWS was recorded giving when it refuses a FIFO queue attribute. */
final class SqsFifoQueueRefusals {

    /** With InvalidAttributeName, for a standard queue. */
    static final String UNKNOWN_ATTRIBUTE = "Unknown Attribute FifoQueue.";
    /** With InvalidAttributeValue, when SetQueueAttributes would make a FIFO queue standard. */
    static final String TYPE_CHANGE =
            "Invalid value for the parameter FifoQueue. Reason: Modifying queue type is not supported.";

    static final String THROUGHPUT_PAIR =
            "Invalid value for the parameter FifoThroughputLimit. Reason: To set FifoThroughputLimit to "
                    + "perMessageGroupId, the DeduplicationScope must be messageGroup.";

    private SqsFifoQueueRefusals() {
    }
}
