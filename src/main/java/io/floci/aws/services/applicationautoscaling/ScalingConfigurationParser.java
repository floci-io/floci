package io.floci.aws.services.applicationautoscaling;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.applicationautoscaling.model.PredefinedMetricSpecification;
import io.floci.aws.services.applicationautoscaling.model.PredictiveScalingConfiguration;
import io.floci.aws.services.applicationautoscaling.model.StepAdjustment;
import io.floci.aws.services.applicationautoscaling.model.StepScalingConfiguration;
import io.floci.aws.services.applicationautoscaling.model.TargetTrackingConfiguration;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;

/**
 * Reads the three scaling-policy configuration blocks out of JSON.
 *
 * <p>Shared by {@link ApplicationAutoScalingJsonHandler} and the CloudFormation provisioner,
 * because {@code AWS::ApplicationAutoScaling::ScalingPolicy} spells
 * {@code TargetTrackingScalingPolicyConfiguration}, {@code StepScalingPolicyConfiguration}
 * and {@code PredictiveScalingPolicyConfiguration} with the same member names
 * {@code PutScalingPolicy} does. One parser means a template and an API call cannot disagree
 * about what a policy means.
 */
public final class ScalingConfigurationParser {

    private static final Logger LOG = Logger.getLogger(ScalingConfigurationParser.class);

    private ScalingConfigurationParser() {
    }

    public static TargetTrackingConfiguration parseTargetTracking(JsonNode node, ObjectMapper mapper) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        TargetTrackingConfiguration config = new TargetTrackingConfiguration();
        if (node.hasNonNull("TargetValue")) {
            config.setTargetValue(JsonNodes.asDouble(node.get("TargetValue"), 0.0));
        }
        JsonNode predefined = node.path("PredefinedMetricSpecification");
        if (predefined.isObject()) {
            PredefinedMetricSpecification spec = new PredefinedMetricSpecification();
            spec.setPredefinedMetricType(text(predefined, "PredefinedMetricType"));
            spec.setResourceLabel(text(predefined, "ResourceLabel"));
            config.setPredefinedMetricSpecification(spec);
        }
        JsonNode customized = node.path("CustomizedMetricSpecification");
        if (customized.isObject()) {
            config.setCustomizedMetricSpecification(mapper.convertValue(customized, new TypeReference<>() {}));
        }
        if (node.hasNonNull("DisableScaleIn")) {
            config.setDisableScaleIn(JsonNodes.asBoolean(node.get("DisableScaleIn"), false));
        }
        if (node.hasNonNull("ScaleInCooldown")) {
            config.setScaleInCooldown(JsonNodes.asInt(node.get("ScaleInCooldown"), 0));
        }
        if (node.hasNonNull("ScaleOutCooldown")) {
            config.setScaleOutCooldown(JsonNodes.asInt(node.get("ScaleOutCooldown"), 0));
        }
        return config;
    }

    public static StepScalingConfiguration parseStepScaling(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        StepScalingConfiguration config = new StepScalingConfiguration();
        config.setAdjustmentType(text(node, "AdjustmentType"));
        config.setMetricAggregationType(text(node, "MetricAggregationType"));
        if (node.hasNonNull("Cooldown")) {
            config.setCooldown(JsonNodes.asInt(node.get("Cooldown"), 0));
        }
        if (node.hasNonNull("MinAdjustmentMagnitude")) {
            config.setMinAdjustmentMagnitude(JsonNodes.asInt(node.get("MinAdjustmentMagnitude"), 0));
        }
        List<StepAdjustment> steps = new ArrayList<>();
        for (JsonNode stepNode : node.path("StepAdjustments")) {
            StepAdjustment step = new StepAdjustment();
            if (stepNode.hasNonNull("MetricIntervalLowerBound")) {
                step.setMetricIntervalLowerBound(JsonNodes.asDouble(stepNode.get("MetricIntervalLowerBound"), 0.0));
            }
            if (stepNode.hasNonNull("MetricIntervalUpperBound")) {
                step.setMetricIntervalUpperBound(JsonNodes.asDouble(stepNode.get("MetricIntervalUpperBound"), 0.0));
            }
            if (stepNode.hasNonNull("ScalingAdjustment")) {
                step.setScalingAdjustment(JsonNodes.asInt(stepNode.get("ScalingAdjustment"), 0));
            }
            steps.add(step);
        }
        config.setStepAdjustments(steps);
        return config;
    }

    public static PredictiveScalingConfiguration parsePredictiveScaling(JsonNode node, ObjectMapper mapper) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        try {
            return mapper.convertValue(node, PredictiveScalingConfiguration.class);
        } catch (IllegalArgumentException | JacksonException e) {
            LOG.debugv(e, "Unreadable predictive scaling configuration");
            throw new AwsException("SerializationException",
                    "PredictiveScalingPolicyConfiguration has a value of the wrong type.", 400);
        }
    }

    private static String text(JsonNode node, String field) {
        return node.hasNonNull(field) ? JsonNodes.asText(node.get(field)) : null;
    }
}
