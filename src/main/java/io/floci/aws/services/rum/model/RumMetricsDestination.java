package io.floci.aws.services.rum.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;

/**
 * Where an app monitor sends its extended and custom metrics, and the definitions of those it sends there.
 *
 * @param arn the Evidently experiment, null for CloudWatch
 * @param iamRoleArn the role that writes to the experiment, null for CloudWatch
 */
@RegisterForReflection
public record RumMetricsDestination(String destination, String arn, String iamRoleArn,
                                    List<RumMetricDefinition> definitions) {
}
