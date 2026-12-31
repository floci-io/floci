package io.floci.aws.services.stepfunctions;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * The failed items a Map absorbs instead of failing with the first one's error. Either limit is null while nothing
 * declares it: neither the Map state nor, for a Map run, {@code UpdateMapRun}.
 */
record ToleratedFailures(Long count, BigDecimal percentage) {

    static final ToleratedFailures UNDECLARED = new ToleratedFailures(null, null);

    boolean declared() {
        return count != null || percentage != null;
    }

    /** What {@code DescribeMapRun} reports, which is zero for a limit that is not declared. */
    long reportedCount() {
        return count == null ? 0 : count;
    }

    double reportedPercentage() {
        return percentage == null ? 0 : percentage.doubleValue();
    }

    /** The failed items a run of {@code itemCount} absorbs: the stricter of the two limits when both are declared. */
    long threshold(int itemCount) {
        // The run fails once the failed share exceeds the percentage, so the absorbed count is the floor of
        // itemCount * percentage / 100. BigDecimal keeps a decimal percentage exact.
        long fromPercentage = percentage == null ? Long.MAX_VALUE : BigDecimal.valueOf(itemCount).multiply(percentage)
                .divide(BigDecimal.valueOf(100), 0, RoundingMode.FLOOR).longValue();
        return Math.min(count == null ? Long.MAX_VALUE : count, fromPercentage);
    }

    /** These limits with the ones given in place of their own; null keeps one as it is. */
    ToleratedFailures with(Long newCount, BigDecimal newPercentage) {
        return new ToleratedFailures(newCount == null ? count : newCount,
                newPercentage == null ? percentage : newPercentage);
    }
}
