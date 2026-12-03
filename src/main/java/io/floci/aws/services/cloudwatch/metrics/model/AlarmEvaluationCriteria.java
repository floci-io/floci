package io.floci.aws.services.cloudwatch.metrics.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

/** An alarm's {@code EvaluationCriteria}, a union whose one member is the PromQL criteria. */
@RegisterForReflection
public record AlarmEvaluationCriteria(AlarmPromQlCriteria promQLCriteria) {
}
