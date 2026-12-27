package io.floci.aws.services.sqs;

/** The messages AWS was recorded giving with InvalidParameterValue when CreateQueue refuses a queue name. */
final class SqsQueueNameRefusals {

    static final String STANDARD =
            "Can only include alphanumeric characters, hyphens, or underscores. 1 to 80 in length";
    static final String FIFO =
            "The name of a FIFO queue can only include alphanumeric characters, hyphens, or underscores, "
                    + "must end with .fifo suffix and be 1 to 80 in length.";
    static final String MISSING = "Value for parameter QueueName is invalid. Reason: Must specify a queue name.";
    static final String EMPTY = "Queue name cannot be empty";

    private SqsQueueNameRefusals() {
    }
}
