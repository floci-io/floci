package io.floci.aws.services.applicationautoscaling;

import io.floci.aws.services.applicationautoscaling.model.ScalableTarget;
import io.floci.aws.services.applicationautoscaling.model.ScalingPolicy;
import io.floci.aws.services.applicationautoscaling.model.StepAdjustment;
import io.floci.aws.services.applicationautoscaling.model.StepScalingConfiguration;
import io.floci.aws.services.applicationautoscaling.model.TargetTrackingConfiguration;
import io.floci.aws.services.cloudwatch.metrics.AlarmActionHandler;
import io.floci.aws.services.cloudwatch.metrics.model.MetricAlarm;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Any;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Clock;

/**
 * Invokes a target-tracking or step-scaling policy when the CloudWatch alarm behind it fires.
 *
 * <p>The alarm's {@code comparisonOperator} (rather than Floci's own {@code AlarmHigh}/{@code
 * AlarmLow} naming, which only its own synthesized alarms carry) selects the
 * TargetTrackingScaling formula's fallback direction when no real datapoint is available. Every
 * other decision (suspension, cooldown, and {@code DisableScaleIn}) keys off the actual computed
 * capacity delta instead: a StepScaling alarm's matched step, or clamping to {@code
 * MaxCapacity}/{@code MinCapacity}, can both move capacity opposite to the alarm's own comparison
 * direction, so checking any of those against the alarm's labeled direction rather than the
 * resulting adjustment would let a suspended or disabled direction through.</p>
 *
 * <p>A StepScaling policy's scale-out cooldown follows the step scaling guide's "Cooldown
 * period": "the capacity added by the initiating scale-out activity is calculated as part of
 * the desired capacity for the next scale-out activity", so while it lasts the policy's step
 * counts from the capacity it counted from as the cooldown started ({@code
 * ScalingPolicy.lastScaleOutBaseCapacity}), and only a larger step adds, by the difference: AWS's
 * own example adds 2, then only 1 for a step of 3. Otherwise, and for TargetTrackingScaling,
 * cooldown gating follows AWS's documented target-tracking cooldown semantics (see "Define
 * cooldown periods" in the Application Auto Scaling user guide): a scale-out is blocked while
 * its cooldown is active <em>unless the newly computed capacity is larger than what the last
 * scale-out already applied</em>, in
 * which case it proceeds immediately — cooldown exists to stop flapping on small repeated
 * moves, not to cap a scalable target's climb toward {@code MaxCapacity} while a breach
 * persists. Scale-in has no such carve-out (AWS documents none): it is simply blocked for the
 * full cooldown window. {@code ScalingPolicy.lastScaleOutCapacity} is what "larger than"
 * compares against — a dedicated field, separate from {@code lastAppliedCapacity} (which a
 * scale-in also updates), so an intervening scale-in can't corrupt the scale-out high-water
 * mark and let a later scale-out through cooldown just because it beats the scale-in's lower
 * capacity rather than the original scale-out's. Independently, if current capacity no longer
 * matches {@code lastAppliedCapacity} at all (an operator, or another mechanism, changed it
 * since either kind of action), the carve-out is treated as satisfied unconditionally: the
 * situation has changed underneath the policy, so the "avoid flapping on our own repeated
 * moves" rationale no longer applies, and a persistent breach must not stay stuck below where
 * it belongs for a full cooldown window just because of an unrelated capacity change. Cooldown
 * defaults to 300s when unset, matching AWS's documented default for ECS services rather than
 * inventing a different value; the policies EMR attaches for its automatic scaling rules always
 * name theirs.</p>
 *
 * <p>The resource's own service may hold an activity back beyond the policy's cooldown ({@link
 * CapacityAdjuster#setCapacityForPolicy}), as EMR holds an instance group's automatic scaling rules for the CoolDown of
 * the rule that last resized it; one held back changes nothing, as one its own cooldown defers.</p>
 *
 * <p>{@link AlarmEvaluator} dispatches on every tick a breach persists, not only the first
 * transition into {@code ALARM}, so a cooldown-deferred action gets retried on a later tick
 * instead of being dropped.</p>
 */
@ApplicationScoped
public class ScalingPolicyAlarmActionHandler implements AlarmActionHandler {

    private static final Logger LOG = Logger.getLogger(ScalingPolicyAlarmActionHandler.class);

    /**
     * AWS's documented per-service default when a cooldown isn't explicitly configured: ECS's,
     * also shared by most other scalable-target types. EMR's instance groups never fall back on
     * it, as their policies always name a cooldown, 0 by EMR's own default.
     */
    private static final int DEFAULT_COOLDOWN_SECONDS = 300;

    private final ApplicationAutoScalingService service;
    private final Instance<CapacityAdjuster> adjusters;
    private final Clock clock;

    @Inject
    public ScalingPolicyAlarmActionHandler(ApplicationAutoScalingService service,
                                           @Any Instance<CapacityAdjuster> adjusters) {
        this(service, adjusters, Clock.systemUTC());
    }

    /** Reads the cooldowns' time from {@code clock}: the system clock outside tests. */
    ScalingPolicyAlarmActionHandler(ApplicationAutoScalingService service, Instance<CapacityAdjuster> adjusters,
                                    Clock clock) {
        this.service = service;
        this.adjusters = adjusters;
        this.clock = clock;
    }

    @Override
    public boolean supports(String actionArn) {
        return actionArn != null && actionArn.contains(":autoscaling:") && actionArn.contains(":scalingPolicy:");
    }

    @Override
    public void handle(String actionArn, MetricAlarm alarm, double metricValue, String region) {
        ScalingPolicy policy = service.findPolicyByArn(actionArn, region).orElse(null);
        if (policy == null) {
            LOG.debugv("No scaling policy found for alarm action {0}", actionArn);
            return;
        }
        synchronized (service.targetLock(region, policy.getServiceNamespace(), policy.getResourceId(),
                policy.getScalableDimension())) {
            ScalingPolicy currentPolicy = service.findPolicyByArn(actionArn, region).orElse(null);
            if (currentPolicy == null) {
                return;
            }
            execute(currentPolicy, alarm, metricValue, region);
        }
    }

    private void execute(ScalingPolicy policy, MetricAlarm alarm, double metricValue, String region) {
        ScalableTarget target = service.findTarget(region, policy.getServiceNamespace(),
                policy.getResourceId(), policy.getScalableDimension()).orElse(null);
        if (target == null) {
            LOG.debugv("No scalable target for policy {0}", policy.getPolicyName());
            return;
        }

        CapacityAdjuster adjuster = findAdjuster(target.getScalableDimension());
        if (adjuster == null) {
            LOG.debugv("No capacity adjuster registered for dimension {0}; policy {1} stays inert",
                    target.getScalableDimension(), policy.getPolicyName());
            return;
        }

        boolean scaleOut = isScaleOutAlarm(alarm);
        boolean stepScaling = "StepScaling".equals(policy.getPolicyType());
        int current = adjuster.getCurrentCapacity(target.getResourceId(), region);
        Integer computed = stepScaling
                ? computeStepScaling(policy, current, metricValue, alarm.getThreshold(), scaleOut)
                : computeTargetTracking(policy, current, metricValue, scaleOut);
        if (computed == null) {
            return;
        }

        int newCapacity = clamp(computed, target.getMinCapacity(), target.getMaxCapacity());
        if (newCapacity == current) {
            return;
        }
        if (newCapacity < current && isScaleInDisabled(policy)) {
            return;
        }

        boolean isScaleOutAction = newCapacity > current;
        Integer scaleOutBase = null;
        if (isScaleOutAction && stepScaling) {
            if (target.getSuspendedState().isDynamicScalingOutSuspended()) {
                return;
            }
            Integer base = policy.getLastScaleOutBaseCapacity();
            if (base == null || !withinCooldown(policy, true)) {
                scaleOutBase = current;
            } else {
                // While the cooldown lasts its step counts from where the scale-out that started it did, so only a
                // larger step than that one's scales out again, and only by the difference.
                Integer credited = computeStepScaling(policy, base, metricValue, alarm.getThreshold(), scaleOut);
                if (credited == null) {
                    return;
                }
                newCapacity = clamp(credited, target.getMinCapacity(), target.getMaxCapacity());
                if (newCapacity <= current) {
                    return;
                }
                scaleOutBase = base;
            }
        } else if (isScaleOutAction) {
            if (target.getSuspendedState().isDynamicScalingOutSuspended()) {
                return;
            }
            Integer lastApplied = policy.getLastAppliedCapacity();
            boolean driftedSinceLastAction = lastApplied != null && lastApplied != current;
            Integer lastScaleOut = policy.getLastScaleOutCapacity();
            boolean largerThanLastScaleOut = lastScaleOut == null || driftedSinceLastAction || newCapacity > lastScaleOut;
            if (!largerThanLastScaleOut && withinCooldown(policy, true)) {
                return;
            }
        } else {
            if (target.getSuspendedState().isDynamicScalingInSuspended()) {
                return;
            }
            if (withinCooldown(policy, false)) {
                return;
            }
        }

        int cooldown = cooldownSeconds(policy, isScaleOutAction);
        if (!adjuster.setCapacityForPolicy(target.getResourceId(), newCapacity, cooldown, region)) {
            LOG.debugv("Policy {0} changed nothing on {1}: its resource''s own service held it back",
                    policy.getPolicyName(), target.getResourceId());
            return;
        }
        stampCooldown(policy, isScaleOutAction);
        policy.setLastAppliedCapacity(newCapacity);
        if (isScaleOutAction) {
            policy.setLastScaleOutCapacity(newCapacity);
            policy.setLastScaleOutBaseCapacity(scaleOutBase);
        }
        service.savePolicy(policy, region);
        service.recordScalingActivity(policy,
                "Setting desired capacity to " + newCapacity,
                "monitor alarm " + alarm.getAlarmName() + " in state ALARM triggered policy "
                        + policy.getPolicyName(),
                region);
        LOG.infov("Policy {0} adjusted {1}: {2} -> {3}",
                policy.getPolicyName(), target.getResourceId(), current, newCapacity);
    }

    private CapacityAdjuster findAdjuster(String scalableDimension) {
        for (CapacityAdjuster adjuster : adjusters) {
            if (adjuster.supports(scalableDimension)) {
                return adjuster;
            }
        }
        return null;
    }

    private static boolean isScaleOutAlarm(MetricAlarm alarm) {
        String op = alarm.getComparisonOperator();
        return op != null && op.startsWith("GreaterThan");
    }

    /**
     * Mirrors the class-level note on suspension/cooldown: {@code DisableScaleIn} is checked
     * against the final, post-clamp capacity in {@link #handle}, not against the raw ratio
     * computed here. Clamping to {@code MaxCapacity} can turn a formula result that looked like
     * a scale-out (computed above {@code current}) into an actual decrease once capped — if this
     * method suppressed based on its own unclamped output, that clamp-induced decrease would
     * slip past the {@code DisableScaleIn} guard entirely.
     */
    private static Integer computeTargetTracking(ScalingPolicy policy, int current, double metricValue,
                                                  boolean scaleOut) {
        TargetTrackingConfiguration config = policy.getTargetTrackingConfiguration();
        if (config == null || config.getTargetValue() == null || config.getTargetValue() == 0) {
            return null;
        }
        return Double.isNaN(metricValue)
                ? (scaleOut ? current + 1 : current - 1)
                : (int) Math.ceil(current * metricValue / config.getTargetValue());
    }

    private static boolean isScaleInDisabled(ScalingPolicy policy) {
        TargetTrackingConfiguration config = policy.getTargetTrackingConfiguration();
        return config != null && Boolean.TRUE.equals(config.getDisableScaleIn());
    }

    /**
     * AWS resolves step adjustments by comparing {@code metricValue - threshold} against each
     * step's interval bounds, which are relative to the alarm's threshold, not absolute: "If the
     * metric value is above the breach threshold, the lower bound is inclusive and the upper bound
     * is exclusive. If the metric value is below the breach threshold, the lower bound is
     * exclusive and the upper bound is inclusive." A value right at the threshold is on the side
     * the alarm breaches, above for a {@code GreaterThan} alarm ({@code breachesAbove}) and below
     * otherwise, so a {@code LessThanOrEqualToThreshold} alarm's step up to 0 matches it. With
     * no real datapoint to compare ({@code metricValue} is {@code NaN}, see {@link
     * #computeTargetTracking}), a delta of exactly zero — sitting right at the threshold the
     * alarm itself defines — is the step scaling equivalent of that same "assume the boundary,
     * nothing more" fallback.
     */
    private static Integer computeStepScaling(ScalingPolicy policy, int current, double metricValue,
                                               double threshold, boolean breachesAbove) {
        StepScalingConfiguration config = policy.getStepScalingConfiguration();
        if (config == null || config.getStepAdjustments().isEmpty()) {
            return null;
        }
        double delta = Double.isNaN(metricValue) ? 0 : metricValue - threshold;
        boolean below = delta < 0 || (delta == 0 && !breachesAbove);
        StepAdjustment matched = null;
        for (StepAdjustment step : config.getStepAdjustments()) {
            double lower = step.getMetricIntervalLowerBound() != null
                    ? step.getMetricIntervalLowerBound() : Double.NEGATIVE_INFINITY;
            double upper = step.getMetricIntervalUpperBound() != null
                    ? step.getMetricIntervalUpperBound() : Double.POSITIVE_INFINITY;
            boolean inside = below ? delta > lower && delta <= upper : delta >= lower && delta < upper;
            if (inside) {
                matched = step;
                break;
            }
        }
        if (matched == null || matched.getScalingAdjustment() == null) {
            return null;
        }
        int adjustment = matched.getScalingAdjustment();
        String adjustmentType = config.getAdjustmentType() != null ? config.getAdjustmentType() : "ChangeInCapacity";
        return switch (adjustmentType) {
            case "ExactCapacity" -> adjustment;
            case "PercentChangeInCapacity" -> {
                int magnitude = percentOf(current, adjustment);
                if (config.getMinAdjustmentMagnitude() != null
                        && Math.abs(magnitude) < config.getMinAdjustmentMagnitude()) {
                    magnitude = adjustment >= 0
                            ? config.getMinAdjustmentMagnitude() : -config.getMinAdjustmentMagnitude();
                }
                yield current + magnitude;
            }
            default -> current + adjustment;
        };
    }

    /**
     * {@code percent} of {@code current}, rounded as AWS documents for {@code PercentChangeInCapacity}: "Values greater
     * than 1 are rounded down", "Values between 0 and 1 are rounded to 1", "Values between 0 and -1 are rounded to -1"
     * and "Values less than -1 are rounded up", so toward zero except that a change smaller than one is one.
     */
    static int percentOf(int current, int percent) {
        double change = current * percent / 100.0;
        if (change > 0 && change < 1) {
            return 1;
        }
        if (change < 0 && change > -1) {
            return -1;
        }
        return (int) change;
    }

    private boolean withinCooldown(ScalingPolicy policy, boolean scaleOut) {
        int cooldownSeconds = cooldownSeconds(policy, scaleOut);
        double last = scaleOut ? policy.getLastScaleOutTime() : policy.getLastScaleInTime();
        return last > 0 && (clock.instant().getEpochSecond() - last) < cooldownSeconds;
    }

    private static int cooldownSeconds(ScalingPolicy policy, boolean scaleOut) {
        if ("StepScaling".equals(policy.getPolicyType())) {
            StepScalingConfiguration config = policy.getStepScalingConfiguration();
            return config != null && config.getCooldown() != null ? config.getCooldown() : DEFAULT_COOLDOWN_SECONDS;
        }
        TargetTrackingConfiguration config = policy.getTargetTrackingConfiguration();
        if (config == null) {
            return DEFAULT_COOLDOWN_SECONDS;
        }
        Integer cooldown = scaleOut ? config.getScaleOutCooldown() : config.getScaleInCooldown();
        return cooldown != null ? cooldown : DEFAULT_COOLDOWN_SECONDS;
    }

    private void stampCooldown(ScalingPolicy policy, boolean scaleOut) {
        double now = clock.instant().getEpochSecond();
        if (scaleOut) {
            policy.setLastScaleOutTime(now);
        } else {
            policy.setLastScaleInTime(now);
        }
    }

    private static int clamp(int value, Integer min, Integer max) {
        int lo = min != null ? min : Integer.MIN_VALUE;
        int hi = max != null ? max : Integer.MAX_VALUE;
        return Math.max(lo, Math.min(hi, value));
    }
}
