package io.floci.aws.services.cloudwatch.metrics.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * A PromQL alarm's {@code EvaluationCriteria.PromQLCriteria}: the instant query whose series are its contributors, how
 * long, in seconds, a contributor breaches before it is in {@code ALARM}, and how long it is absent before it is back
 * in {@code OK}. A period the caller did not set is null, and evaluates as zero.
 */
@RegisterForReflection
public record AlarmPromQlCriteria(String query, Integer pendingPeriod, Integer recoveryPeriod) {

    public long pendingSeconds() {
        return pendingPeriod == null ? 0 : pendingPeriod;
    }

    public long recoverySeconds() {
        return recoveryPeriod == null ? 0 : recoveryPeriod;
    }
}
