package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.autoscaling.AutoScalingService;
import io.floci.aws.services.autoscaling.model.ScalingPolicy;
import io.floci.aws.services.cloudformation.model.StackResource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * CloudFormation provisioning for {@code AWS::AutoScaling::ScalingPolicy}, backed by
 * {@link AutoScalingService}. {@code Ref} and {@code Fn::GetAtt Arn} are the policy ARN and
 * {@code Fn::GetAtt PolicyName} the generated name, matching AWS, which offers no PolicyName
 * property and names the policy after the stack and logical id.
 *
 * <p>PutScalingPolicy is an upsert keyed by group and name, so an update reuses the name recorded
 * at create time and rewrites the policy in place. AutoScalingGroupName is createOnly: moving the
 * policy to another group is refused as a replacement rather than left behind on the old group.
 * The customized-metric and DisableScaleIn parts of TargetTrackingConfiguration are accepted without effect.
 * A failed stack update rolls the policy back by rewriting the previous template's properties.
 */
@ApplicationScoped
public class AutoScalingScalingPolicyCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::AutoScaling::ScalingPolicy";
    /** The Auto Scaling API's limit on a policy name. */
    private static final int POLICY_NAME_MAX = 255;

    private final AutoScalingService autoScalingService;

    @Inject
    public AutoScalingScalingPolicyCfnProvisioner(AutoScalingService autoScalingService) {
        this.autoScalingService = autoScalingService;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        String asgName = ctx.resolveOptional(props, "AutoScalingGroupName");
        String policyName = priorAttribute(r, ctx, "PolicyName");
        if (policyName != null) {
            // Identity comes from the group recorded at create time, not from finding the name on
            // the group the template now asks for. A same-named policy already on the destination
            // group is somebody else's: reading it as this resource would overwrite it and orphan
            // the original. A resource provisioned before this attribute existed has no prior group
            // and keeps the old behaviour of trusting the template.
            String priorAsgName = priorAttribute(r, ctx, "AutoScalingGroupName");
            if (priorAsgName != null && !priorAsgName.equals(asgName)) {
                throw new AwsException("ValidationError",
                        "Updating AutoScalingGroupName requires resource replacement, which is not supported.", 400);
            }
        } else {
            policyName = ctx.generatePhysicalName(r.getLogicalId(), POLICY_NAME_MAX, false);
        }

        ScalingPolicy policy = autoScalingService.putScalingPolicy(ctx.region(), asgName, policyName,
                ctx.resolveOptional(props, "PolicyType"),
                ctx.resolveOptional(props, "AdjustmentType"),
                nullableInt(ctx.resolveOptional(props, "ScalingAdjustment")),
                nullableInt(ctx.resolveOptional(props, "Cooldown")),
                nullableInt(ctx.resolveOptional(props, "EstimatedInstanceWarmup")),
                targetTracking(props, ctx),
                new ScalingPolicy.Steps(stepAdjustments(props, ctx),
                        nullableInt(ctx.resolveOptional(props, "MinAdjustmentMagnitude")),
                        ctx.resolveOptional(props, "MetricAggregationType"), null),
                AutoScalingService.predictiveScalingConfiguration(
                        ctx.engine().resolveNode(props.path("PredictiveScalingConfiguration"))));

        r.setPhysicalId(policy.getPolicyArn());
        r.getAttributes().put("Arn", policy.getPolicyArn());
        r.getAttributes().put("PolicyName", policyName);
        // Not a Fn::GetAtt attribute of the type. It is the record of which group owns this policy,
        // which the next update needs to tell a rewrite from a move.
        r.getAttributes().put("AutoScalingGroupName", asgName);
    }

    /**
     * An attribute this resource recorded on an earlier provision, or null on a first create. The
     * name and the group are read from here rather than parsed out of the ARN, so the ARN's shape
     * stays the service's business. Generating a fresh name on every UpdateStack would put a second
     * policy on the group and orphan the first, which then outlives the stack.
     */
    private static String priorAttribute(StackResource r, ProvisionContext ctx, String name) {
        if (!ctx.isUpdate() || r.getAttributes() == null) {
            return null;
        }
        String prior = r.getAttributes().get(name);
        return prior == null || prior.isBlank() ? null : prior;
    }

    private static ScalingPolicy.TargetTrackingConfiguration targetTracking(JsonNode props, ProvisionContext ctx) {
        if (props == null || !props.hasNonNull("TargetTrackingConfiguration")) {
            return null;
        }
        JsonNode node = ctx.engine().resolveNode(props.get("TargetTrackingConfiguration"));
        if (node == null || node.isNull()) {
            return null;
        }
        ScalingPolicy.TargetTrackingConfiguration configuration = new ScalingPolicy.TargetTrackingConfiguration();
        String targetValue = ctx.engine().resolve(node.path("TargetValue"));
        if (targetValue != null && !targetValue.isBlank()) {
            configuration.setTargetValue(Double.parseDouble(targetValue));
        }
        JsonNode predefined = node.get("PredefinedMetricSpecification");
        if (predefined != null && !predefined.isNull()) {
            ScalingPolicy.PredefinedMetricSpecification specification = new ScalingPolicy.PredefinedMetricSpecification();
            specification.setPredefinedMetricType(ctx.engine().resolve(predefined.path("PredefinedMetricType")));
            configuration.setPredefinedMetricSpecification(specification);
        }
        return configuration;
    }

    private static List<ScalingPolicy.StepAdjustment> stepAdjustments(JsonNode props, ProvisionContext ctx) {
        if (props == null || !props.hasNonNull("StepAdjustments")) {
            return List.of();
        }
        List<ScalingPolicy.StepAdjustment> steps = new ArrayList<>();
        for (JsonNode step : ctx.engine().resolveNode(props.get("StepAdjustments"))) {
            steps.add(new ScalingPolicy.StepAdjustment(
                    nullableDouble(ctx.resolveOptional(step, "MetricIntervalLowerBound")),
                    nullableDouble(ctx.resolveOptional(step, "MetricIntervalUpperBound")),
                    nullableInt(ctx.resolveOptional(step, "ScalingAdjustment"))));
        }
        return steps;
    }

    private static Double nullableDouble(String value) {
        return value == null || value.isBlank() ? null : Double.valueOf(value.trim());
    }

    private static Integer nullableInt(String value) {
        return value == null || value.isBlank() ? null : Integer.valueOf(value.trim());
    }

    /**
     * Without this the policy outlives its stack and keeps showing up in DescribePolicies. The
     * service matches by name or ARN and already treats a missing policy as nothing to do.
     */
    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (physicalId == null || physicalId.isBlank()) {
            return;
        }
        autoScalingService.deletePolicy(region, null, physicalId);
    }
}
