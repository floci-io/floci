package io.floci.aws.testing;

/** RedrivePolicy documents for SQS queues, and the message AWS refuses one with. */
public final class SqsRedrivePolicies {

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

    /** The {@code InvalidParameterValue} message, which repeats {@code policy} exactly as it was sent. */
    public static String redrivePolicyRefusal(String policy, String reason) {
        return "Value " + policy + " for parameter RedrivePolicy is invalid. Reason: " + reason;
    }
}
