package io.floci.aws.core.common;

import java.util.List;
import java.util.Optional;
import java.util.function.Function;

/** The arithmetic of simple and step scaling policies, the same in EC2 Auto Scaling and Application Auto Scaling. */
public final class ScalingAdjustments {

    public static final String CHANGE_IN_CAPACITY = "ChangeInCapacity";
    public static final String EXACT_CAPACITY = "ExactCapacity";
    public static final String PERCENT_CHANGE_IN_CAPACITY = "PercentChangeInCapacity";

    private ScalingAdjustments() {
    }

    /**
     * Whether a step covers {@code delta}, the metric value less the breach threshold. AWS: "If the metric value is
     * above the breach threshold, the lower bound is inclusive and the upper bound is exclusive. If the metric value is
     * below the breach threshold, the lower bound is exclusive and the upper bound is inclusive." A bound that is null
     * is infinite.
     */
    public static boolean covers(Double lowerBound, Double upperBound, double delta, boolean below) {
        double lower = lowerBound != null ? lowerBound : Double.NEGATIVE_INFINITY;
        double upper = upperBound != null ? upperBound : Double.POSITIVE_INFINITY;
        return below ? delta > lower && delta <= upper : delta >= lower && delta < upper;
    }

    /** The first of {@code steps}, whose bounds {@code lower} and {@code upper} read, that covers {@code delta}. */
    public static <S> Optional<S> matchingStep(List<S> steps, Function<S, Double> lower, Function<S, Double> upper,
                                               double delta, boolean below) {
        return steps.stream().filter(step -> covers(lower.apply(step), upper.apply(step), delta, below)).findFirst();
    }

    /** The capacity {@code adjustment} makes of {@code current}, before the group's or target's own limits. */
    public static int apply(String adjustmentType, int adjustment, Integer minAdjustmentMagnitude, int current) {
        return switch (adjustmentType) {
            case EXACT_CAPACITY -> adjustment;
            case PERCENT_CHANGE_IN_CAPACITY -> {
                long magnitude = percentOf(current, adjustment);
                if (minAdjustmentMagnitude != null && Math.abs(magnitude) < minAdjustmentMagnitude) {
                    magnitude = adjustment >= 0 ? minAdjustmentMagnitude : -(long) minAdjustmentMagnitude;
                }
                yield saturated(current + magnitude);
            }
            default -> saturated((long) current + adjustment);
        };
    }

    /**
     * {@code percent} of {@code current}, rounded as AWS documents for {@code PercentChangeInCapacity}: "Values greater
     * than 1 are rounded down", "Values between 0 and 1 are rounded to 1", "Values between 0 and -1 are rounded to -1"
     * and "Values less than -1 are rounded up", so toward zero except that a change smaller than one is one.
     */
    static long percentOf(int current, int percent) {
        double change = (double) current * percent / 100;
        if (change > 0 && change < 1) {
            return 1;
        }
        if (change < 0 && change > -1) {
            return -1;
        }
        return (long) change;
    }

    private static int saturated(long capacity) {
        return Math.clamp(capacity, Integer.MIN_VALUE, Integer.MAX_VALUE);
    }
}
