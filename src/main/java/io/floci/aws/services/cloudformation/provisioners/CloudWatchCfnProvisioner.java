package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.model.AlarmMetricDataQuery;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.cloudwatch.metrics.model.MetricAlarm;
import jakarta.enterprise.context.ApplicationScoped;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeType;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/** Provisions {@code AWS::CloudWatch::Alarm}. */
@ApplicationScoped
public class CloudWatchCfnProvisioner implements CfnResourceProvisioner {

    private static final int ALARM_NAME_MAX_LENGTH = 255;
    private static final int DEFAULT_PERIOD_SECONDS = 60;
    private static final int DEFAULT_EVALUATION_PERIODS = 1;
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final CloudWatchMetricsService cloudWatchMetricsService;

    public CloudWatchCfnProvisioner(CloudWatchMetricsService cloudWatchMetricsService) {
        this.cloudWatchMetricsService = cloudWatchMetricsService;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of("AWS::CloudWatch::Alarm");
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        String name = ctx.stablePhysicalName(ctx.resolveOptional(props, "AlarmName"),
                r.getLogicalId(), ALARM_NAME_MAX_LENGTH, false);

        MetricAlarm alarm = new MetricAlarm();
        alarm.setAlarmName(name);
        alarm.setAlarmDescription(ctx.resolveOptional(props, "AlarmDescription"));
        alarm.setMetricName(ctx.resolveOptional(props, "MetricName"));
        alarm.setNamespace(ctx.resolveOptional(props, "Namespace"));
        alarm.setStatistic(ctx.resolveOptional(props, "Statistic"));
        alarm.setExtendedStatistic(ctx.resolveOptional(props, "ExtendedStatistic"));
        alarm.setEvaluateLowSampleCountPercentile(ctx.resolveOptional(props, "EvaluateLowSampleCountPercentile"));
        alarm.setUnit(ctx.resolveOptional(props, "Unit"));
        alarm.setComparisonOperator(ctx.resolveOptional(props, "ComparisonOperator"));
        // A metric math alarm carries its metrics, periods included, in Metrics, as PutMetricAlarm takes them.
        if (props != null && props.hasNonNull("Metrics")) {
            JsonNode queries = ctx.engine().resolveNode(props.get("Metrics"));
            CfnPropertyTypes.requireType("Metrics", queries, JsonNodeType.ARRAY);
            for (JsonNode query : queries) {
                alarm.getMetrics().add(MAPPER.convertValue(query, AlarmMetricDataQuery.class));
            }
        }
        alarm.setPeriod(alarm.getMetrics().isEmpty()
                ? parseIntProp(props, "Period", ctx, DEFAULT_PERIOD_SECONDS) : null);
        alarm.setEvaluationPeriods(parseIntProp(props, "EvaluationPeriods", ctx, DEFAULT_EVALUATION_PERIODS));
        // Left null when the template omits it, for the same reason the request handlers do: an
        // alarm that never carried an M must not report one back through DescribeAlarms.
        String datapointsToAlarm = ctx.resolveOptional(props, "DatapointsToAlarm");
        alarm.setDatapointsToAlarm(datapointsToAlarm == null || datapointsToAlarm.isBlank()
                ? null : parseIntProp(props, "DatapointsToAlarm", ctx, alarm.getEvaluationPeriods()));
        String threshold = ctx.resolveOptional(props, "Threshold");
        if (threshold != null && !threshold.isBlank()) {
            try {
                alarm.setThreshold(Double.parseDouble(threshold.trim()));
            } catch (NumberFormatException ignored) {
                // leave default
            }
        }
        String treatMissing = ctx.resolveOptional(props, "TreatMissingData");
        if (treatMissing != null && !treatMissing.isBlank()) {
            alarm.setTreatMissingData(treatMissing);
        }
        String actionsEnabled = ctx.resolveOptional(props, "ActionsEnabled");
        alarm.setActionsEnabled(actionsEnabled == null || Boolean.parseBoolean(actionsEnabled));

        if (props != null && props.has("Dimensions") && props.get("Dimensions").isArray()) {
            List<Dimension> dimensions = new ArrayList<>();
            for (JsonNode dim : props.get("Dimensions")) {
                dimensions.add(new Dimension(ctx.engine().resolve(dim.path("Name")),
                        ctx.engine().resolve(dim.path("Value"))));
            }
            alarm.setDimensions(dimensions);
        }
        addAlarmActions(props, "AlarmActions", ctx, alarm.getAlarmActions());
        addAlarmActions(props, "OKActions", ctx, alarm.getOkActions());
        addAlarmActions(props, "InsufficientDataActions", ctx, alarm.getInsufficientDataActions());

        JsonNode criteria = props == null ? null : props.path("EvaluationCriteria").path("PromQLCriteria");
        CloudWatchMetricsService.PromQlCriteria promQl = criteria != null && criteria.isObject()
                ? new CloudWatchMetricsService.PromQlCriteria(ctx.resolveOptional(criteria, "Query"),
                        ctx.resolveOptionalBigInteger(criteria, "PendingPeriod"),
                        ctx.resolveOptionalBigInteger(criteria, "RecoveryPeriod"))
                : null;
        // The template's own members, which the defaults above do not count as: the engine has dropped
        // AWS::NoValue by now.
        Set<String> members = CloudWatchMetricsService.PROMQL_EXCLUDED_MEMBERS.stream()
                .filter(member -> props != null && props.hasNonNull(member)).collect(Collectors.toSet());
        cloudWatchMetricsService.putMetricAlarm(alarm, ctx.region(), new CloudWatchMetricsService.AlarmEvaluation(
                ctx.resolveOptionalBigInteger(props, "EvaluationInterval"), promQl, members));
        // Ref returns the alarm name; Fn::GetAtt Arn returns the alarm ARN.
        r.setPhysicalId(name);
        r.getAttributes().put("Arn", alarm.getAlarmArn());
    }

    private void addAlarmActions(JsonNode props, String field, ProvisionContext ctx, List<String> target) {
        if (props != null && props.has(field) && props.get(field).isArray()) {
            for (JsonNode action : props.get(field)) {
                String resolved = ctx.engine().resolve(action);
                if (resolved != null && !resolved.isBlank()) {
                    target.add(resolved);
                }
            }
        }
    }

    /** Copied from the monolith, which still has callers for it. */
    private int parseIntProp(JsonNode props, String name, ProvisionContext ctx, int fallback) {
        String value = ctx.resolveOptional(props, name);
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        cloudWatchMetricsService.deleteAlarms(List.of(physicalId), region);
    }
}
