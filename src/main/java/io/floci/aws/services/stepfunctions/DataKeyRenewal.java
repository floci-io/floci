package io.floci.aws.services.stepfunctions;

import java.time.Duration;

/**
 * What an execution under a customer managed key asks KMS for again once the data key it encrypts with has been used
 * for the key's reuse period. The model's {@code kmsDataKeyReusePeriodSeconds}: "Maximum duration that Step Functions
 * will reuse data keys. When the period expires, Step Functions will call GenerateDataKey." A key disabled or a
 * permission removed since then fails the execution at that request, as the guide says: "If a AWS KMS key is disabled
 * in AWS KMS, any related running executions will fail."
 *
 * @param reusePeriod how long one data key is used before another is asked for
 * @param request the checks of the execution's role and key its start made, which throw {@code AwsException} with the
 *        refusal
 */
record DataKeyRenewal(Duration reusePeriod, Runnable request) {

    /** An execution under no customer managed key, which never asks KMS for a data key. */
    static final DataKeyRenewal NONE = new DataKeyRenewal(Duration.ofNanos(Long.MAX_VALUE), () -> { });

    /** Whether a data key asked for at {@code requestedAtNanos} has been used for its period by {@code nowNanos}. */
    boolean dueAt(long requestedAtNanos, long nowNanos) {
        return nowNanos - requestedAtNanos >= reusePeriod.toNanos();
    }
}
