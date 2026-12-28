package io.floci.aws.core.common;

/** The rule SQS and SNS share for a MessageGroupId and a MessageDeduplicationId. */
public final class MessagingIds {

    private static final int MAX_LENGTH = 128;

    private MessagingIds() {
    }

    /** Whether {@code id} holds 1 to 128 ASCII letters, digits and punctuation characters, and nothing else. */
    public static boolean isValid(String id) {
        return !id.isEmpty() && id.length() <= MAX_LENGTH && id.chars().allMatch(c -> '!' <= c && c <= '~');
    }
}
