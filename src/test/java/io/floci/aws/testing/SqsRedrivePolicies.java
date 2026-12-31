package io.floci.aws.testing;

/** RedrivePolicy documents for SQS queues, and the messages AWS refuses one with. */
public final class SqsRedrivePolicies {

    /** The whole {@code InvalidAttributeValue} message, which does not repeat the policy. */
    public static final String NOT_A_JSON_MAP =
            "Invalid value for the parameter RedrivePolicy. Reason: Redrive policy is not a valid JSON map.";
    public static final String MISSING_TARGET = "Dead letter target does not exist.";
    public static final String OTHER_QUEUE_TYPE = "Dead-letter queue must be same type of queue as the source..";
    public static final String NOT_AN_ARN = "Invalid value for deadLetterTargetArn.";
    public static final String NOT_A_QUEUE = "Only SQS queues are valid resources for deadLetterTargetArn.";

    private SqsRedrivePolicies() {
    }

    /** A policy that dead-letters after one receive. */
    public static String redrivePolicy(String dlqArn) {
        return redrivePolicy(dlqArn, 1);
    }

    /** A policy whose {@code maxReceiveCount} is a string, as the AWS CLI examples send it. */
    public static String redrivePolicy(String dlqArn, int maxReceiveCount) {
        return "{\"deadLetterTargetArn\":\"" + dlqArn + "\",\"maxReceiveCount\":\"" + maxReceiveCount + "\"}";
    }

    /** {@link #redrivePolicy(String, int)} as GetQueueAttributes returns it, with the count as a number. */
    public static String storedRedrivePolicy(String dlqArn, int maxReceiveCount) {
        return "{\"deadLetterTargetArn\":\"" + dlqArn + "\",\"maxReceiveCount\":" + maxReceiveCount + "}";
    }

    /** The reason for a {@code maxReceiveCount} outside the range. */
    public static String countOutOfRange(String count) {
        return "Invalid value for maxReceiveCount: " + count + ", valid values are from 1 to 1000 both inclusive.";
    }

    /** The {@code InvalidParameterValue} message, which repeats {@code policy} exactly as it was sent. */
    public static String redrivePolicyRefusal(String policy, String reason) {
        return "Value " + policy + " for parameter RedrivePolicy is invalid. Reason: " + reason;
    }
}
