package io.floci.aws.services.stepfunctions;

import io.floci.aws.services.stepfunctions.model.Execution;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

/** Whether an execution can be redriven, by the guide's "Redrive eligibility for unsuccessful executions". */
final class RedriveEligibility {

    /** "The execution event history count is less than 24,999." */
    private static final int HISTORY_LIMIT = 24_999;
    /** "The workflow execution hasn't exceeded the redrivable period of 14 days", from the day it ended. */
    private static final Duration REDRIVABLE_PERIOD = Duration.ofDays(14);
    /** "The workflow execution hasn't exceeded the maximum open time of one year." */
    private static final Duration MAX_OPEN_TIME = Duration.ofDays(365);

    private RedriveEligibility() {
    }

    /** Why {@code execution} cannot be redriven at {@code nowMillis}, or empty when it can as far as it alone tells. */
    static Optional<String> problem(Execution execution, long nowMillis) {
        String status = execution.getStatus();
        if (List.of("RUNNING", "SUCCEEDED").contains(status)) {
            return Optional.of("Execution is " + status + " and cannot be redriven");
        }
        if (execution.getHistory().size() >= HISTORY_LIMIT) {
            return Optional.of("Execution has exceeded the maximum history event limit");
        }
        if (nowMillis - execution.getStartDate() * 1000 > MAX_OPEN_TIME.toMillis()) {
            return Optional.of("Execution has exceeded the max execution time");
        }
        if (execution.getStopDate() != null
                && nowMillis - execution.getStopDate() * 1000 > REDRIVABLE_PERIOD.toMillis()) {
            return Optional.of("Execution redrivable period exceeded");
        }
        return Optional.empty();
    }

    /** The {@code redriveStatus} of an execution with that {@link #problem}, null for none. */
    static String status(String problem) {
        return problem == null ? "REDRIVABLE" : "NOT_REDRIVABLE";
    }
}
