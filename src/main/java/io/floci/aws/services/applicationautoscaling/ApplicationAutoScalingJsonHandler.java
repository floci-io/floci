package io.floci.aws.services.applicationautoscaling;

import io.floci.aws.core.common.AwsErrorResponse;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.services.applicationautoscaling.model.Alarm;
import io.floci.aws.services.applicationautoscaling.model.PredefinedMetricSpecification;
import io.floci.aws.services.applicationautoscaling.model.ScalableTarget;
import io.floci.aws.services.applicationautoscaling.model.ScalingActivity;
import io.floci.aws.services.applicationautoscaling.model.ScalingPolicy;
import io.floci.aws.services.applicationautoscaling.model.ScheduledAction;
import io.floci.aws.services.applicationautoscaling.model.StepAdjustment;
import io.floci.aws.services.applicationautoscaling.model.StepScalingConfiguration;
import io.floci.aws.services.applicationautoscaling.model.SuspendedState;
import io.floci.aws.services.applicationautoscaling.model.TargetTrackingConfiguration;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * JSON 1.1 handler for the Application Auto Scaling API.
 *
 * <p>Requests arrive with the {@code AnyScaleFrontendService.} target prefix and are signed
 * with the {@code application-autoscaling} credential scope.</p>
 *
 * @see <a href="https://docs.aws.amazon.com/autoscaling/application/APIReference/Welcome.html">Application Auto Scaling API Reference</a>
 */
@ApplicationScoped
public class ApplicationAutoScalingJsonHandler {

    private static final Logger LOG = Logger.getLogger(ApplicationAutoScalingJsonHandler.class);

    private final ApplicationAutoScalingService service;
    private final ObjectMapper objectMapper;
    /** Refuses a string where the API has a number, which a template may give. */
    private final ObjectMapper strictMapper;

    @Inject
    public ApplicationAutoScalingJsonHandler(ApplicationAutoScalingService service, ObjectMapper objectMapper) {
        this.service = service;
        this.objectMapper = objectMapper;
        this.strictMapper = objectMapper.rebuild().disable(MapperFeature.ALLOW_COERCION_OF_SCALARS).build();
    }

    public Response handle(String action, JsonNode request, String region) {
        return switch (action) {
            case "RegisterScalableTarget" -> handleRegisterScalableTarget(request, region);
            case "DescribeScalableTargets" -> handleDescribeScalableTargets(request, region);
            case "DeregisterScalableTarget" -> handleDeregisterScalableTarget(request, region);
            case "PutScheduledAction" -> handlePutScheduledAction(request, region);
            case "DescribeScheduledActions" -> handleDescribeScheduledActions(request, region);
            case "DeleteScheduledAction" -> handleDeleteScheduledAction(request, region);
            case "PutScalingPolicy" -> handlePutScalingPolicy(request, region);
            case "DescribeScalingPolicies" -> handleDescribeScalingPolicies(request, region);
            case "DeleteScalingPolicy" -> handleDeleteScalingPolicy(request, region);
            case "GetPredictiveScalingForecast" -> handleGetPredictiveScalingForecast(request, region);
            case "DescribeScalingActivities" -> handleDescribeScalingActivities(request, region);
            case "ListTagsForResource" -> handleListTagsForResource(request, region);
            case "TagResource" -> handleTagResource(request, region);
            case "UntagResource" -> handleUntagResource(request, region);
            default -> Response.status(400)
                    .entity(new AwsErrorResponse("UnsupportedOperation",
                            "Operation " + action + " is not supported."))
                    .build();
        };
    }

    // ---------------------------------------------------------------- scalable targets

    private Response handleRegisterScalableTarget(JsonNode request, String region) {
        ScalableTarget target = service.registerScalableTarget(
                text(request, "ServiceNamespace"),
                text(request, "ResourceId"),
                text(request, "ScalableDimension"),
                integer(request, "MinCapacity"),
                integer(request, "MaxCapacity"),
                text(request, "RoleARN"),
                parseSuspendedState(request.path("SuspendedState")),
                parseTags(request.path("Tags")),
                region);

        ObjectNode response = objectMapper.createObjectNode();
        response.put("ScalableTargetARN", target.getScalableTargetArn());
        return Response.ok(response).build();
    }

    private Response handleDescribeScalableTargets(JsonNode request, String region) {
        PaginatedResult<ScalableTarget> result = service.describeScalableTargets(
                text(request, "ServiceNamespace"),
                stringList(request.path("ResourceIds")),
                text(request, "ScalableDimension"),
                optionalMaxResults(request),
                text(request, "NextToken"),
                region);

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode array = response.putArray("ScalableTargets");
        result.items().forEach(t -> array.add(scalableTargetJson(t)));
        if (result.nextToken() != null) {
            response.put("NextToken", result.nextToken());
        }
        return Response.ok(response).build();
    }

    private Response handleDeregisterScalableTarget(JsonNode request, String region) {
        service.deregisterScalableTarget(
                text(request, "ServiceNamespace"),
                text(request, "ResourceId"),
                text(request, "ScalableDimension"),
                region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handlePutScheduledAction(JsonNode request, String region) {
        JsonNode action = request.get("ScalableTargetAction");
        if (action != null && !action.isObject()) {
            throw new AwsException("ValidationException", "ScalableTargetAction must be an object.", 400);
        }
        service.putScheduledAction(text(request, "ServiceNamespace"), text(request, "ResourceId"),
                text(request, "ScalableDimension"), text(request, "ScheduledActionName"),
                strictText(request, "Schedule"), action != null,
                strictInteger(action, "MinCapacity"), strictInteger(action, "MaxCapacity"),
                strictText(request, "Timezone"), epochSeconds(request, "StartTime"), epochSeconds(request, "EndTime"),
                region, Instant.now());
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleDeleteScheduledAction(JsonNode request, String region) {
        service.deleteScheduledAction(text(request, "ServiceNamespace"), text(request, "ResourceId"),
                text(request, "ScalableDimension"), text(request, "ScheduledActionName"), region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleDescribeScheduledActions(JsonNode request, String region) {
        PaginatedResult<ScheduledAction> result = service.describeScheduledActions(text(request, "ServiceNamespace"),
                text(request, "ResourceId"), text(request, "ScalableDimension"),
                scheduledActionNames(request.get("ScheduledActionNames")), optionalMaxResults(request), text(request, "NextToken"), region);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode actions = response.putArray("ScheduledActions");
        for (ScheduledAction action : result.items()) {
            ObjectNode node = actions.addObject();
            node.put("ServiceNamespace", action.getServiceNamespace());
            node.put("ResourceId", action.getResourceId());
            node.put("ScalableDimension", action.getScalableDimension());
            node.put("ScheduledActionName", action.getScheduledActionName());
            node.put("ScheduledActionARN", action.getScheduledActionArn());
            node.put("Schedule", action.getSchedule());
            node.put("CreationTime", action.getCreationTime());
            if (action.getTimezone() != null) {
                node.put("Timezone", action.getTimezone());
            }
            if (action.getStartTime() != null) {
                node.put("StartTime", action.getStartTime());
            }
            if (action.getEndTime() != null) {
                node.put("EndTime", action.getEndTime());
            }
            ObjectNode bounds = node.putObject("ScalableTargetAction");
            if (action.getMinCapacity() != null) {
                bounds.put("MinCapacity", action.getMinCapacity());
            }
            if (action.getMaxCapacity() != null) {
                bounds.put("MaxCapacity", action.getMaxCapacity());
            }
        }
        if (result.nextToken() != null) {
            response.put("NextToken", result.nextToken());
        }
        return Response.ok(response).build();
    }

    private static List<String> scheduledActionNames(JsonNode value) {
        if (value == null || value.isNull()) {
            return List.of();
        }
        if (!value.isArray()) {
            throw new AwsException("ValidationException", "ScheduledActionNames must be an array of strings.", 400);
        }
        List<String> names = new ArrayList<>();
        for (JsonNode name : value) {
            if (!name.isString()) {
                throw new AwsException("ValidationException", "ScheduledActionNames must contain only strings.", 400);
            }
            names.add(name.stringValue(null));
        }
        return names;
    }

    private static String strictText(JsonNode request, String field) {
        JsonNode value = request.get(field);
        if (value == null) {
            return null;
        }
        if (!value.isString()) {
            throw new AwsException("ValidationException", field + " must be a string.", 400);
        }
        return value.stringValue(null);
    }

    private static Double epochSeconds(JsonNode request, String field) {
        JsonNode value = request.get(field);
        if (value == null) {
            return null;
        }
        if (!value.isNumber()) {
            throw new AwsException("ValidationException", field + " must be a timestamp.", 400);
        }
        return value.doubleValue();
    }

    private static Integer strictInteger(JsonNode request, String field) {
        JsonNode value = request == null ? null : request.get(field);
        if (value == null) {
            return null;
        }
        if (!value.isIntegralNumber() || !JsonNodes.canConvertToInt(value)) {
            throw new AwsException("ValidationException", field + " must be an integer.", 400);
        }
        return JsonNodes.intValue(value);
    }

    // ---------------------------------------------------------------- scaling policies

    private Response handlePutScalingPolicy(JsonNode request, String region) {
        ScalingPolicy policy = service.putScalingPolicy(
                text(request, "PolicyName"),
                text(request, "PolicyType"),
                text(request, "ServiceNamespace"),
                text(request, "ResourceId"),
                text(request, "ScalableDimension"),
                parseTargetTracking(request.path("TargetTrackingScalingPolicyConfiguration")),
                parseStepScaling(request.path("StepScalingPolicyConfiguration")),
                ScalingConfigurationParser.parsePredictiveScaling(
                        request.path("PredictiveScalingPolicyConfiguration"), strictMapper),
                region);

        ObjectNode response = objectMapper.createObjectNode();
        response.put("PolicyARN", policy.getPolicyArn());
        ArrayNode alarms = response.putArray("Alarms");
        policy.getAlarms().forEach(a -> alarms.add(alarmJson(a)));
        return Response.ok(response).build();
    }

    private Response handleDescribeScalingPolicies(JsonNode request, String region) {
        PaginatedResult<ScalingPolicy> result = service.describeScalingPolicies(
                text(request, "ServiceNamespace"),
                text(request, "ResourceId"),
                text(request, "ScalableDimension"),
                stringList(request.path("PolicyNames")),
                optionalMaxResults(request),
                text(request, "NextToken"),
                region);

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode array = response.putArray("ScalingPolicies");
        result.items().forEach(p -> array.add(scalingPolicyJson(p)));
        if (result.nextToken() != null) {
            response.put("NextToken", result.nextToken());
        }
        return Response.ok(response).build();
    }

    private Response handleDeleteScalingPolicy(JsonNode request, String region) {
        service.deleteScalingPolicy(
                text(request, "PolicyName"),
                text(request, "ServiceNamespace"),
                text(request, "ResourceId"),
                text(request, "ScalableDimension"),
                region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleGetPredictiveScalingForecast(JsonNode request, String region) {
        Instant now = Instant.now();
        PredictiveScalingForecaster.Forecast forecast = service.predictiveScalingForecast(
                text(request, "PolicyName"),
                text(request, "ServiceNamespace"),
                text(request, "ResourceId"),
                text(request, "ScalableDimension"),
                epochSeconds(request, "StartTime"),
                epochSeconds(request, "EndTime"),
                region, now);

        ObjectNode response = objectMapper.createObjectNode();
        ObjectNode load = response.putArray("LoadForecast").addObject();
        putSeries(load, forecast.timestamps(), forecast.load());
        load.set("MetricSpecification", objectMapper.valueToTree(forecast.specification()));
        putSeries(response.putObject("CapacityForecast"), forecast.timestamps(), forecast.capacity());
        response.put("UpdateTime", now.toEpochMilli() / 1000.0);
        return Response.ok(response).build();
    }

    private static void putSeries(ObjectNode node, List<Instant> timestamps, List<Double> values) {
        ArrayNode times = node.putArray("Timestamps");
        timestamps.forEach(timestamp -> times.add(timestamp.getEpochSecond()));
        ArrayNode numbers = node.putArray("Values");
        values.forEach(numbers::add);
    }

    private Response handleDescribeScalingActivities(JsonNode request, String region) {
        List<ScalingActivity> found = service.describeScalingActivities(
                text(request, "ServiceNamespace"),
                text(request, "ResourceId"),
                text(request, "ScalableDimension"),
                region);

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode array = response.putArray("ScalingActivities");
        found.forEach(a -> array.add(scalingActivityJson(a)));
        return Response.ok(response).build();
    }

    // ---------------------------------------------------------------- tagging

    private Response handleListTagsForResource(JsonNode request, String region) {
        Map<String, String> tags = service.listTagsForResource(text(request, "ResourceARN"), region);
        ObjectNode response = objectMapper.createObjectNode();
        ObjectNode node = response.putObject("Tags");
        tags.forEach(node::put);
        return Response.ok(response).build();
    }

    private Response handleTagResource(JsonNode request, String region) {
        service.tagResource(text(request, "ResourceARN"), parseTags(request.path("Tags")), region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleUntagResource(JsonNode request, String region) {
        service.untagResource(text(request, "ResourceARN"), stringList(request.path("TagKeys")), region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    // ---------------------------------------------------------------- serialization

    private ObjectNode scalableTargetJson(ScalableTarget t) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("ServiceNamespace", t.getServiceNamespace());
        node.put("ResourceId", t.getResourceId());
        node.put("ScalableDimension", t.getScalableDimension());
        node.put("MinCapacity", t.getMinCapacity());
        node.put("MaxCapacity", t.getMaxCapacity());
        node.put("RoleARN", t.getRoleArn());
        node.put("ScalableTargetARN", t.getScalableTargetArn());
        node.put("CreationTime", t.getCreationTime());

        SuspendedState state = t.getSuspendedState();
        ObjectNode suspended = node.putObject("SuspendedState");
        suspended.put("DynamicScalingInSuspended", state.isDynamicScalingInSuspended());
        suspended.put("DynamicScalingOutSuspended", state.isDynamicScalingOutSuspended());
        suspended.put("ScheduledScalingSuspended", state.isScheduledScalingSuspended());
        return node;
    }

    private ObjectNode scalingPolicyJson(ScalingPolicy p) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("PolicyARN", p.getPolicyArn());
        node.put("PolicyName", p.getPolicyName());
        node.put("PolicyType", p.getPolicyType());
        node.put("ServiceNamespace", p.getServiceNamespace());
        node.put("ResourceId", p.getResourceId());
        node.put("ScalableDimension", p.getScalableDimension());
        node.put("CreationTime", p.getCreationTime());

        ArrayNode alarms = node.putArray("Alarms");
        p.getAlarms().forEach(a -> alarms.add(alarmJson(a)));

        if (p.getTargetTrackingConfiguration() != null) {
            node.set("TargetTrackingScalingPolicyConfiguration",
                    targetTrackingJson(p.getTargetTrackingConfiguration()));
        }
        if (p.getStepScalingConfiguration() != null) {
            node.set("StepScalingPolicyConfiguration", stepScalingJson(p.getStepScalingConfiguration()));
        }
        if (p.getPredictiveScalingConfiguration() != null) {
            node.set("PredictiveScalingPolicyConfiguration",
                    objectMapper.valueToTree(p.getPredictiveScalingConfiguration()));
        }
        return node;
    }

    /**
     * Emits only the fields that were supplied. Defaulting absent optionals here would make
     * Terraform see a value it never configured and report perpetual drift.
     */
    private ObjectNode targetTrackingJson(TargetTrackingConfiguration config) {
        ObjectNode node = objectMapper.createObjectNode();
        if (config.getTargetValue() != null) {
            node.put("TargetValue", config.getTargetValue());
        }
        if (config.getPredefinedMetricSpecification() != null) {
            PredefinedMetricSpecification spec = config.getPredefinedMetricSpecification();
            ObjectNode specNode = node.putObject("PredefinedMetricSpecification");
            specNode.put("PredefinedMetricType", spec.getPredefinedMetricType());
            if (spec.getResourceLabel() != null) {
                specNode.put("ResourceLabel", spec.getResourceLabel());
            }
        }
        if (config.getCustomizedMetricSpecification() != null) {
            node.set("CustomizedMetricSpecification",
                    objectMapper.valueToTree(config.getCustomizedMetricSpecification()));
        }
        if (config.getDisableScaleIn() != null) {
            node.put("DisableScaleIn", config.getDisableScaleIn());
        }
        if (config.getScaleInCooldown() != null) {
            node.put("ScaleInCooldown", config.getScaleInCooldown());
        }
        if (config.getScaleOutCooldown() != null) {
            node.put("ScaleOutCooldown", config.getScaleOutCooldown());
        }
        return node;
    }

    private ObjectNode stepScalingJson(StepScalingConfiguration config) {
        ObjectNode node = objectMapper.createObjectNode();
        if (config.getAdjustmentType() != null) {
            node.put("AdjustmentType", config.getAdjustmentType());
        }
        if (config.getCooldown() != null) {
            node.put("Cooldown", config.getCooldown());
        }
        if (config.getMetricAggregationType() != null) {
            node.put("MetricAggregationType", config.getMetricAggregationType());
        }
        if (config.getMinAdjustmentMagnitude() != null) {
            node.put("MinAdjustmentMagnitude", config.getMinAdjustmentMagnitude());
        }
        if (!config.getStepAdjustments().isEmpty()) {
            ArrayNode steps = node.putArray("StepAdjustments");
            for (StepAdjustment step : config.getStepAdjustments()) {
                ObjectNode stepNode = steps.addObject();
                if (step.getMetricIntervalLowerBound() != null) {
                    stepNode.put("MetricIntervalLowerBound", step.getMetricIntervalLowerBound());
                }
                if (step.getMetricIntervalUpperBound() != null) {
                    stepNode.put("MetricIntervalUpperBound", step.getMetricIntervalUpperBound());
                }
                if (step.getScalingAdjustment() != null) {
                    stepNode.put("ScalingAdjustment", step.getScalingAdjustment());
                }
            }
        }
        return node;
    }

    private ObjectNode scalingActivityJson(ScalingActivity a) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("ActivityId", a.getActivityId());
        node.put("ServiceNamespace", a.getServiceNamespace());
        node.put("ResourceId", a.getResourceId());
        node.put("ScalableDimension", a.getScalableDimension());
        node.put("Description", a.getDescription());
        node.put("Cause", a.getCause());
        node.put("StartTime", a.getStartTime());
        node.put("EndTime", a.getEndTime());
        node.put("StatusCode", a.getStatusCode());
        if (a.getStatusMessage() != null) {
            node.put("StatusMessage", a.getStatusMessage());
        }
        return node;
    }

    private ObjectNode alarmJson(Alarm alarm) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("AlarmName", alarm.getAlarmName());
        node.put("AlarmARN", alarm.getAlarmArn());
        return node;
    }

    // ---------------------------------------------------------------- parsing

    private SuspendedState parseSuspendedState(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        SuspendedState state = new SuspendedState();
        state.setDynamicScalingInSuspended(JsonNodes.asBoolean(node.path("DynamicScalingInSuspended"), false));
        state.setDynamicScalingOutSuspended(JsonNodes.asBoolean(node.path("DynamicScalingOutSuspended"), false));
        state.setScheduledScalingSuspended(JsonNodes.asBoolean(node.path("ScheduledScalingSuspended"), false));
        return state;
    }

    private TargetTrackingConfiguration parseTargetTracking(JsonNode node) {
        return ScalingConfigurationParser.parseTargetTracking(node, objectMapper);
    }

    private StepScalingConfiguration parseStepScaling(JsonNode node) {
        return ScalingConfigurationParser.parseStepScaling(node);
    }

    private Map<String, String> parseTags(JsonNode node) {
        if (node == null || !node.isObject()) {
            return null;
        }
        Map<String, String> tags = new HashMap<>();
        Iterator<Map.Entry<String, JsonNode>> fields = node.properties().iterator();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            tags.put(entry.getKey(), JsonNodes.asText(entry.getValue()));
        }
        return tags;
    }

    private static List<String> stringList(JsonNode node) {
        if (node == null || !node.isArray()) {
            return List.of();
        }
        List<String> values = new ArrayList<>();
        node.forEach(item -> values.add(JsonNodes.asText(item)));
        return values;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isMissingNode() || value.isNull() ? null : JsonNodes.asText(value);
    }

    private static Integer integer(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isMissingNode() || value.isNull() ? null : JsonNodes.asInt(value, 0);
    }

    private static Integer optionalMaxResults(JsonNode request) {
        JsonNode value = request.get("MaxResults");
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isIntegralNumber() || !JsonNodes.canConvertToInt(value)) {
            throw new AwsException("ValidationException", "MaxResults must be an integer.", 400);
        }
        return JsonNodes.intValue(value);
    }
}
