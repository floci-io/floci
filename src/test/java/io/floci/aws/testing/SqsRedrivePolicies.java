package io.floci.aws.testing;

/** RedrivePolicy documents for SQS queues, and the messages AWS refuses one or a RedriveAllowPolicy with. */
public final class SqsRedrivePolicies {

    /** The whole {@code InvalidAttributeValue} message, which does not repeat the policy. */
    public static final String NOT_A_JSON_MAP =
            "Invalid value for the parameter RedrivePolicy. Reason: Redrive policy is not a valid JSON map.";
    public static final String MISSING_TARGET = "Dead letter target does not exist.";
    public static final String OTHER_QUEUE_TYPE = "Dead-letter queue must be same type of queue as the source..";
    public static final String NOT_AN_ARN = "Invalid value for deadLetterTargetArn.";
    public static final String NOT_A_QUEUE = "Only SQS queues are valid resources for deadLetterTargetArn.";

    /** The whole {@code InvalidAttributeValue} message for a RedriveAllowPolicy, typographic apostrophe included. */
    public static final String ALLOW_POLICY_FORMAT = "Invalid value for the parameter RedriveAllowPolicy. Reason: "
            + "Amazon SQS can't create the redrive allow policy, as it\u2019s in an unsupported format.";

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

    /** The {@code InvalidParameterValue} message for a source its dead-letter queue does not allow. */
    public static String redriveNotAllowed(String dlqArn, int maxReceiveCount) {
        return redrivePolicyRefusal(
                "RedrivePolicy(maxReceiveCount=" + maxReceiveCount + ", deadLetterTargetArn=" + dlqArn + ")",
                "The value for the dead-letter queue's RedriveAllowPolicy attribute "
                        + "prevents you from completing this request.");
    }

    /** The {@code InvalidParameterValue} message, which repeats the RedriveAllowPolicy exactly as it was sent. */
    public static String redriveAllowPolicyRefusal(String policy, String reason) {
        return "Value " + policy + " for parameter RedriveAllowPolicy is invalid. Reason: "
                + "Amazon SQS can't create the redrive allow policy. " + reason;
    }
}
