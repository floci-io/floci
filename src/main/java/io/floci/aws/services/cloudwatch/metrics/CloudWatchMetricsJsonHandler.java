package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.AwsErrorResponse;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.JsonBooleanCoercion;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.services.cloudwatch.dashboards.CloudWatchDashboardsService;
import io.floci.aws.services.cloudwatch.dashboards.model.Dashboard;
import io.floci.aws.services.cloudwatch.metrics.model.Alarm;
import io.floci.aws.services.cloudwatch.metrics.model.AlarmContributor;
import io.floci.aws.services.cloudwatch.metrics.model.AlarmHistoryItem;
import io.floci.aws.services.cloudwatch.metrics.model.AlarmMetricDataQuery;
import io.floci.aws.services.cloudwatch.metrics.model.AlarmPromQlCriteria;
import io.floci.aws.services.cloudwatch.metrics.model.CompositeAlarm;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.cloudwatch.metrics.model.MetricAlarm;
import io.floci.aws.services.cloudwatch.metrics.model.MetricDatum;
import io.floci.aws.services.cloudwatch.metrics.model.OTelEnrichment;
import io.floci.aws.services.cloudwatch.metrics.model.ResourceMetricsConfiguration;
import io.floci.aws.services.cloudwatch.metrics.model.ResourceMetricsConfiguration.ResourceMetricSelection;
import io.floci.aws.services.cloudwatch.metricstreams.CloudWatchMetricStreamsService;
import io.floci.aws.services.cloudwatch.metricstreams.model.MetricStream;
import io.floci.aws.services.cloudwatch.metricstreams.model.MetricStreamFilter;
import io.floci.aws.services.cloudwatch.metricstreams.model.MetricStreamStatisticsConfiguration;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Handles CloudWatch Metrics requests via the JSON 1.0 protocol.
 * AWS SDK v3 for CloudWatch uses X-Amz-Target: GraniteServiceVersion20100801.*
 */
@ApplicationScoped
public class CloudWatchMetricsJsonHandler {

    private static final Logger LOG = Logger.getLogger(CloudWatchMetricsJsonHandler.class);

    /**
     * The operations served through the console's {@code CloudWatchVersion20130116.} target, each
     * with the request members accepted there: some of the ones this handler honours. ListMetrics
     * and DescribeAlarms page with {@code NextToken}, DescribeAlarms with {@code MaxRecords} too.
     * DescribeAlarms' {@code StateValue}, {@code ActionPrefix}, {@code ChildrenOfAlarmName} and {@code ParentsOfAlarmName}
     * stay refused here until the console's API is known to give them the same shapes.
     */
    private static final Map<String, Set<String>> CONSOLE_TARGET_OPERATIONS = Map.of(
            "PutMetricData", Set.of("Namespace", "MetricData"),
            "ListMetrics", Set.of("Namespace", "MetricName", "Dimensions", "NextToken"),
            "DescribeAlarms", Set.of("AlarmNames", "AlarmNamePrefix", "MaxRecords", "NextToken"),
            "GetMetricStatistics", Set.of("Namespace", "MetricName", "Dimensions", "StartTime", "EndTime",
                    "Period", "Statistics", "Unit"),
            "DeleteAlarms", Set.of("AlarmNames"));

    private static final Set<String> CONSOLE_METRIC_DATUM_MEMBERS = Set.of(
            "MetricName", "Dimensions", "Timestamp", "Unit", "Value", "StatisticValues");
    private static final Set<String> CONSOLE_STATISTIC_MEMBERS = Set.of(
            "SampleCount", "Sum", "Minimum", "Maximum");
    private static final Set<String> CONSOLE_DIMENSION_MEMBERS = Set.of("Name", "Value");

    private final CloudWatchMetricsService metricsService;
    private final CloudWatchDashboardsService dashboardsService;
    private final CloudWatchMetricStreamsService metricStreamsService;
    private final ObjectMapper objectMapper;
    private final OTelEnrichmentService otelEnrichment;
    private final ResourceMetricsConfigurationService resourceMetrics;
    private final InsightRuleReportService insightRuleReports;
    private final CloudWatchDetectorsAndRulesHandler detectorsAndRules;
    private final InsightRuleService insightRules;

    @Inject
    public CloudWatchMetricsJsonHandler(CloudWatchMetricsService metricsService,
                                        CloudWatchDashboardsService dashboardsService,
                                        CloudWatchMetricStreamsService metricStreamsService,
                                        ObjectMapper objectMapper,
                                        OTelEnrichmentService otelEnrichment,
                                        ResourceMetricsConfigurationService resourceMetrics,
                                        InsightRuleReportService insightRuleReports,
                                        CloudWatchDetectorsAndRulesHandler detectorsAndRules,
                                        InsightRuleService insightRules) {
        this.metricsService = metricsService;
        this.dashboardsService = dashboardsService;
        this.metricStreamsService = metricStreamsService;
        this.objectMapper = objectMapper;
        this.otelEnrichment = otelEnrichment;
        this.resourceMetrics = resourceMetrics;
        this.insightRuleReports = insightRuleReports;
        this.detectorsAndRules = detectorsAndRules;
        this.insightRules = insightRules;
    }

    public Response handle(String action, JsonNode request, String region) {
        String normalizedAction = action.substring(0, 1).toUpperCase() + action.substring(1);
        return switch (normalizedAction) {
            case "PutMetricData" -> handlePutMetricData(request, region);
            case "ListMetrics" -> handleListMetrics(request, region);
            case "GetMetricStatistics" -> handleGetMetricStatistics(request, region);
            case "GetInsightRuleReport" -> handleGetInsightRuleReport(request, region);
            case "PutMetricAlarm" -> handlePutMetricAlarm(request, region);
            case "PutCompositeAlarm" -> handlePutCompositeAlarm(request, region);
            case "DescribeAlarms" -> handleDescribeAlarms(request, region);
            case "DescribeAlarmsForMetric" -> handleDescribeAlarmsForMetric(request, region);
            case "DeleteAlarms" -> handleDeleteAlarms(request, region);
            case "DisableAlarmActions" -> handleAlarmActions(request, region, false);
            case "EnableAlarmActions" -> handleAlarmActions(request, region, true);
            case "SetAlarmState" -> handleSetAlarmState(request, region);
            case "DescribeAlarmHistory" -> handleDescribeAlarmHistory(request, region);
            case "DescribeAlarmContributors" -> handleDescribeAlarmContributors(request, region);
            case "ListTagsForResource" -> handleListTagsForResource(request, region);
            case "TagResource" -> handleTagResource(request, region);
            case "UntagResource" -> handleUntagResource(request, region);
            case "GetMetricData" -> handleGetMetricData(request, region);
            case "PutDashboard" -> handlePutDashboard(request, region);
            case "GetDashboard" -> handleGetDashboard(request, region);
            case "ListDashboards" -> handleListDashboards(request, region);
            case "DeleteDashboards" -> handleDeleteDashboards(request, region);
            case "PutMetricStream" -> handlePutMetricStream(request, region);
            case "GetMetricStream" -> handleGetMetricStream(request, region);
            case "ListMetricStreams" -> handleListMetricStreams(request, region);
            case "DeleteMetricStream" -> handleDeleteMetricStream(request, region);
            case "StartMetricStreams" -> handleStartMetricStreams(request, region);
            case "StopMetricStreams" -> handleStopMetricStreams(request, region);
            case "GetOTelEnrichment" -> handleGetOTelEnrichment(region);
            case "StartOTelEnrichment" -> handleStartOTelEnrichment(request, region);
            case "UpdateOTelEnrichment" -> handleUpdateOTelEnrichment(request, region);
            case "StopOTelEnrichment" -> handleStopOTelEnrichment(region);
            case "CreateResourceMetricsConfiguration" -> resourceMetricsConfigurationResponse(resourceMetrics.create(
                    region, resourceArn(request), metricSelections(request.path("MetricSelections"))));
            case "GetResourceMetricsConfiguration" ->
                    resourceMetricsConfigurationResponse(resourceMetrics.get(region, resourceArn(request)));
            case "UpdateResourceMetricsConfiguration" -> resourceMetricsConfigurationResponse(resourceMetrics.update(
                    region, resourceArn(request), metricSelections(request.path("MetricSelections"))));
            case "DeleteResourceMetricsConfiguration" -> handleDeleteResourceMetricsConfiguration(request, region);
            default -> detectorsAndRules.handle(normalizedAction, request, region)
                    .map(answer -> Response.ok(answer).build())
                    .orElseGet(() -> Response.status(400)
                            .entity(new AwsErrorResponse("UnsupportedOperation",
                                    "Operation " + action + " is not supported by CloudWatch JSON."))
                            .build());
        };
    }

    /**
     * Handles an operation named with the {@code CloudWatchVersion20130116.} target of the
     * CloudWatch console's API. The console's model gives many operations and members shapes of
     * their own, which this handler would silently misread or ignore, such as {@code GetMetricData}
     * with {@code Defaults} and {@code Metrics}, or {@code PutMetricAlarm} metric items with
     * {@code Alias} and {@code MetricName}. So only the operations and top-level members in
     * {@code CONSOLE_TARGET_OPERATIONS} are served: any other operation, and any other member set
     * to a value other than {@code null} or {@code false}, is refused rather than answered as if it
     * were unset, and a top-level {@code null} member is dropped. {@code PutMetricData} also checks
     * the complete batch for supported scalar or statistic-set shapes before storing any metrics;
     * {@code Values} and {@code Counts} remain outside this compatibility subset.
     * Other operations pass nested members on unchecked, nulls included. A {@code DescribeAlarms} answer that would list
     * an alarm defined with {@code Metrics} is refused too, since the console's API gives those
     * items its own shape, with {@code Alias} instead of {@code Id} and {@code MetricStat}. The
     * name matches {@code DynamoDbJsonHandler.handleLegacy}, the entry point of the other JSON-only
     * target.
     */
    public Response handleLegacy(String action, JsonNode request, String region) {
        Set<String> servedMembers = CONSOLE_TARGET_OPERATIONS.get(action);
        if (servedMembers == null) {
            return unsupportedWithConsoleTarget("Operation " + action);
        }
        ObjectNode served = objectMapper.createObjectNode();
        for (Map.Entry<String, JsonNode> member : request.properties()) {
            JsonNode value = member.getValue();
            if (value.isNull()) {
                continue;
            }
            if (servedMembers.contains(member.getKey())) {
                served.set(member.getKey(), value);
            } else if (!value.isBoolean() || value.booleanValue()) {
                return unsupportedWithConsoleTarget("Parameter " + member.getKey() + " of " + action);
            }
        }
        if ("PutMetricData".equals(action)) {
            if (!served.path("Namespace").isString() || !served.path("MetricData").isArray()
                    || served.path("MetricData").isEmpty()) {
                return unsupportedWithConsoleTarget("PutMetricData request shape");
            }
            for (JsonNode datum : served.path("MetricData")) {
                if (!isSupportedConsoleMetricDatum(datum)) {
                    return unsupportedWithConsoleTarget("PutMetricData datum shape");
                }
            }
        }
        Response response = handle(action, served, region);
        if ("DescribeAlarms".equals(action) && response.getEntity() instanceof JsonNode body) {
            for (JsonNode alarm : body.path("MetricAlarms")) {
                if (alarm.has("Metrics")) {
                    return unsupportedWithConsoleTarget("DescribeAlarms of alarm "
                            + JsonNodes.asText(alarm.path("AlarmName")) + ", which is defined with Metrics,");
                }
            }
        }
        return response;
    }

    private boolean isSupportedConsoleMetricDatum(JsonNode datum) {
        if (!hasOnlyConsoleMembers(datum, CONSOLE_METRIC_DATUM_MEMBERS)
                || !datum.path("MetricName").isString()) {
            return false;
        }
        boolean scalar = datum.hasNonNull("Value");
        boolean statistics = datum.hasNonNull("StatisticValues");
        if (scalar == statistics || scalar && !isConsoleNumber(datum.path("Value"))) {
            return false;
        }
        if (statistics) {
            JsonNode values = datum.path("StatisticValues");
            if (!hasOnlyConsoleMembers(values, CONSOLE_STATISTIC_MEMBERS)
                    || !CONSOLE_STATISTIC_MEMBERS.stream().allMatch(name -> isConsoleNumber(values.path(name)))
                    || JsonNodes.doubleValue(values.path("SampleCount")) <= 0) {
                return false;
            }
        }
        if (datum.hasNonNull("Timestamp")) {
            JsonNode timestamp = datum.path("Timestamp");
            if (!timestamp.isString() && !isConsoleNumber(timestamp)) {
                return false;
            }
            try {
                if (parseInstantNode(timestamp) == null) {
                    return false;
                }
            } catch (DateTimeException invalid) {
                LOG.debug("Refusing a console metric timestamp outside the supported range", invalid);
                return false;
            }
        }
        JsonNode dimensions = datum.path("Dimensions");
        if (!dimensions.isMissingNode() && !dimensions.isNull()) {
            if (!dimensions.isArray()) {
                return false;
            }
            for (JsonNode dimension : dimensions) {
                if (!hasOnlyConsoleMembers(dimension, CONSOLE_DIMENSION_MEMBERS)
                        || !dimension.path("Name").isString() || !dimension.path("Value").isString()) {
                    return false;
                }
            }
        }
        return !datum.hasNonNull("Unit") || datum.path("Unit").isString();
    }

    private static boolean hasOnlyConsoleMembers(JsonNode node, Set<String> supported) {
        if (!node.isObject()) {
            return false;
        }
        for (Map.Entry<String, JsonNode> member : node.properties()) {
            JsonNode value = member.getValue();
            if (!supported.contains(member.getKey()) && !value.isNull()
                    && (!value.isBoolean() || value.booleanValue())) {
                return false;
            }
        }
        return true;
    }

    private static boolean isConsoleNumber(JsonNode node) {
        return MetricNumberValidation.isValid(node);
    }

    private static Response unsupportedWithConsoleTarget(String subject) {
        return Response.status(400)
                .entity(new AwsErrorResponse("UnsupportedOperation", subject
                        + " is not supported by CloudWatch JSON with the CloudWatchVersion20130116 target."))
                .build();
    }

    private Response handlePutMetricData(JsonNode request, String region) {
        SortedMap<Integer, Integer> entityDatums = new TreeMap<>();
        int position = 0;
        for (JsonNode entityMetricData : request.path("EntityMetricData")) {
            position++;
            entityDatums.put(position, datumCount(entityMetricData.path("MetricData")));
        }
        String namespace = JsonNodes.asText(request.path("Namespace"), null);
        PutMetricDataChecks.check(datumCount(request.path("MetricData")), entityDatums,
                request.hasNonNull("StrictEntityValidation"), namespace);
        List<MetricDatum> datums = parseMetricDataJson(request.path("MetricData"), "MetricData");
        int entityIndex = 0;
        for (JsonNode entityMetricData : request.path("EntityMetricData")) {
            entityIndex++;
            datums.addAll(parseMetricDataJson(entityMetricData.path("MetricData"),
                    "EntityMetricData.member." + entityIndex + ".MetricData"));
        }
        LOG.debugv("JSON PutMetricData parsed {0} datums for namespace {1}", datums.size(), namespace);
        metricsService.putMetricData(namespace, datums, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleListMetrics(JsonNode request, String region) {
        String namespace = request.has("Namespace") ? JsonNodes.asText(request.path("Namespace")) : null;
        String metricName = request.has("MetricName") ? JsonNodes.asText(request.path("MetricName")) : null;
        List<Dimension> dimensions = parseDimensionsJson(request.path("Dimensions"));

        JsonNode tokenNode = request.get("NextToken");
        if (tokenNode != null && !tokenNode.isNull() && !tokenNode.isString()) {
            throw CloudWatchMetricsException.invalidParameterValue("Invalid NextToken.");
        }
        String nextToken = tokenNode == null || tokenNode.isNull() ? null : tokenNode.stringValue(null);
        PaginatedResult<CloudWatchMetricsService.MetricIdentity> page =
                metricsService.listMetricsPage(namespace, metricName, dimensions, nextToken, region);

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode metricsArray = response.putArray("Metrics");
        for (CloudWatchMetricsService.MetricIdentity m : page.items()) {
            ObjectNode mNode = metricsArray.addObject();
            mNode.put("Namespace", m.namespace());
            mNode.put("MetricName", m.metricName());
            ArrayNode dims = mNode.putArray("Dimensions");
            if (m.dimensions() != null) {
                for (Dimension d : m.dimensions()) {
                    dims.addObject().put("Name", d.name()).put("Value", d.value());
                }
            }
        }
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    private Response handleGetMetricStatistics(JsonNode request, String region) {
        String namespace = JsonNodes.asText(request.path("Namespace"));
        String metricName = JsonNodes.asText(request.path("MetricName"));
        List<Dimension> dimensions = parseDimensionsJson(request.path("Dimensions"));
        int period = JsonNodes.asInt(request.path("Period"), 60);
        Instant startTime = parseInstantNode(request.path("StartTime"));
        Instant endTime = parseInstantNode(request.path("EndTime"));

        List<String> statistics = new ArrayList<>();
        JsonNode statsNode = request.path("Statistics");
        if (statsNode.isArray()) {
            statsNode.forEach(s -> statistics.add(JsonNodes.asText(s)));
        }

        List<String> extendedStatistics = new ArrayList<>();
        JsonNode extendedNode = request.path("ExtendedStatistics");
        if (extendedNode.isArray()) {
            extendedNode.forEach(s -> extendedStatistics.add(JsonNodes.asText(s)));
        }

        String unit = request.hasNonNull("Unit") ? JsonNodes.asText(request.path("Unit")) : null;

        List<CloudWatchMetricsService.Datapoint> datapoints =
                metricsService.getMetricStatistics(namespace, metricName, dimensions,
                        startTime, endTime, period, statistics, unit, region);
        Map<Instant, Map<String, Double>> extended = metricsService.getMetricExtendedStatistics(namespace,
                metricName, dimensions, startTime, endTime, period, extendedStatistics, unit, region);

        ObjectNode response = objectMapper.createObjectNode();
        response.put("Label", metricName);
        ArrayNode dps = response.putArray("Datapoints");
        for (CloudWatchMetricsService.Datapoint dp : datapoints) {
            Map<String, Double> percentiles = extended.get(dp.timestamp());
            // A period with none of the requested statistics has no datapoint.
            if (statistics.isEmpty() && percentiles == null) {
                continue;
            }
            ObjectNode dpNode = dps.addObject();
            dpNode.put("Timestamp", dp.timestamp().getEpochSecond());
            if (statistics.contains("Average")) dpNode.put("Average", dp.average());
            if (statistics.contains("Sum")) dpNode.put("Sum", dp.sum());
            if (statistics.contains("Minimum")) dpNode.put("Minimum", dp.minimum());
            if (statistics.contains("Maximum")) dpNode.put("Maximum", dp.maximum());
            if (statistics.contains("SampleCount")) dpNode.put("SampleCount", dp.sampleCount());
            dpNode.put("Unit", dp.unit());
            if (percentiles != null) {
                ObjectNode extendedNodeOut = dpNode.putObject("ExtendedStatistics");
                percentiles.forEach(extendedNodeOut::put);
            }
        }
        return Response.ok(response).build();
    }

    private Response handleGetInsightRuleReport(JsonNode request, String region) {
        List<String> metrics = nameListMember(request, "Metrics");
        InsightRuleReportService.Report report = insightRuleReports.report(new InsightRuleReportService.ReportRequest(
                JsonNodes.asText(request.path("RuleName"), null), parseInstantNode(request.path("StartTime")),
                parseInstantNode(request.path("EndTime")), integer(request, "Period"),
                integer(request, "MaxContributorCount"), metrics == null ? List.of() : metrics,
                JsonNodes.asText(request.path("OrderBy"), null)), region);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode keyLabels = response.putArray("KeyLabels");
        report.keyLabels().forEach(keyLabels::add);
        response.put("AggregationStatistic", report.aggregationStatistic());
        response.put("AggregateValue", report.aggregateValue());
        response.put("ApproximateUniqueCount", report.uniqueCount());
        ArrayNode contributors = response.putArray("Contributors");
        for (InsightRuleReportService.Contributor contributor : report.contributors()) {
            ObjectNode node = contributors.addObject();
            ArrayNode keys = node.putArray("Keys");
            contributor.keys().forEach(keys::add);
            node.put("ApproximateAggregateValue", contributor.value());
            ArrayNode datapoints = node.putArray("Datapoints");
            contributor.datapoints().forEach((timestamp, value) -> datapoints.addObject()
                    .put("Timestamp", timestamp.getEpochSecond()).put("ApproximateValue", value));
        }
        if (report.metricDatapoints() != null) {
            ArrayNode datapoints = response.putArray("MetricDatapoints");
            for (InsightRuleReportService.MetricDatapoint datapoint : report.metricDatapoints()) {
                ObjectNode node = datapoints.addObject().put("Timestamp", datapoint.timestamp().getEpochSecond());
                datapoint.statistics().forEach(node::put);
            }
        }
        return Response.ok(response).build();
    }

    private Response handlePutMetricAlarm(JsonNode request, String region) {
        MetricAlarm alarm = new MetricAlarm();
        parseAlarmFields(request, alarm);
        alarm.setMetricName(JsonNodes.asText(request.path("MetricName"), null));
        alarm.setNamespace(JsonNodes.asText(request.path("Namespace"), null));
        alarm.setStatistic(JsonNodes.asText(request.path("Statistic"), null));
        alarm.setExtendedStatistic(JsonNodes.asText(request.path("ExtendedStatistic"), null));
        JsonNode metrics = request.path("Metrics");
        if (metrics.isArray()) {
            for (JsonNode query : metrics) {
                alarm.getMetrics().add(objectMapper.convertValue(query, AlarmMetricDataQuery.class));
            }
        }
        alarm.setPeriod(alarm.getMetrics().isEmpty() ? JsonNodes.asInt(request.path("Period"), 60) : null);
        alarm.setUnit(JsonNodes.asText(request.path("Unit"), null));
        alarm.setEvaluationPeriods(JsonNodes.asInt(request.path("EvaluationPeriods"), 1));
        alarm.setDatapointsToAlarm(request.hasNonNull("DatapointsToAlarm")
                ? JsonNodes.asInt(request.path("DatapointsToAlarm"), 0) : null);
        alarm.setThreshold(JsonNodes.asDouble(request.path("Threshold"), 0));
        alarm.setComparisonOperator(JsonNodes.asText(request.path("ComparisonOperator"), null));
        alarm.setTreatMissingData(JsonNodes.asText(request.path("TreatMissingData"), null));
        alarm.setEvaluateLowSampleCountPercentile(
                JsonNodes.asText(request.path("EvaluateLowSampleCountPercentile"), null));
        alarm.setDimensions(parseDimensionsJson(request.path("Dimensions")));

        JsonNode criteria = request.path("EvaluationCriteria").path("PromQLCriteria");
        CloudWatchMetricsService.PromQlCriteria promQl = criteria.isObject()
                ? new CloudWatchMetricsService.PromQlCriteria(JsonNodes.asText(criteria.path("Query"), null),
                        integer(criteria, "PendingPeriod"), integer(criteria, "RecoveryPeriod"))
                : null;
        Set<String> members = CloudWatchMetricsService.PROMQL_EXCLUDED_MEMBERS.stream()
                .filter(request::hasNonNull).collect(Collectors.toSet());
        metricsService.putMetricAlarm(alarm, region,
                new CloudWatchMetricsService.AlarmEvaluation(integer(request, "EvaluationInterval"), promQl, members));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    /** An integer member of a request: null when absent or null, an integer otherwise. */
    private static BigInteger integer(JsonNode request, String member) {
        JsonNode node = request.get(member);
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isIntegralNumber() || !JsonNodes.canConvertToInt(node)) {
            throw new AwsException("SerializationException", member + " must be an integer", 400);
        }
        return node.bigIntegerValue();
    }

    private Response handlePutCompositeAlarm(JsonNode request, String region) {
        rejectSuppressor(request);
        CompositeAlarm alarm = new CompositeAlarm();
        parseAlarmFields(request, alarm);
        alarm.setAlarmRule(JsonNodes.asText(request.path("AlarmRule"), null));
        metricsService.putCompositeAlarm(alarm, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private static void rejectSuppressor(JsonNode request) {
        if (request.has("ActionsSuppressor") || request.has("ActionsSuppressorWaitPeriod")
                || request.has("ActionsSuppressorExtensionPeriod")) {
            throw new AwsException("ValidationError", "Composite action suppression is not supported", 400);
        }
    }

    private void parseAlarmFields(JsonNode request, Alarm alarm) {
        alarm.setAlarmName(JsonNodes.asText(request.path("AlarmName")));
        alarm.setAlarmDescription(JsonNodes.asText(request.path("AlarmDescription"), null));
        alarm.setActionsEnabled(JsonNodes.asBoolean(request.path("ActionsEnabled"), true));

        JsonNode alarmActions = request.path("AlarmActions");
        if (alarmActions.isArray()) {
            alarmActions.forEach(a -> alarm.getAlarmActions().add(JsonNodes.asText(a)));
        }
        JsonNode okActions = request.path("OKActions");
        if (okActions.isArray()) {
            okActions.forEach(a -> alarm.getOkActions().add(JsonNodes.asText(a)));
        }
        JsonNode insufficientDataActions = request.path("InsufficientDataActions");
        if (insufficientDataActions.isArray()) {
            insufficientDataActions.forEach(a -> alarm.getInsufficientDataActions().add(JsonNodes.asText(a)));
        }

        JsonNode tagsNode = request.has("Tags") ? request.path("Tags") : request.path("tags");
        if (tagsNode.isArray()) {
            Map<String, String> tags = new LinkedHashMap<>();
            tagsNode.forEach(t -> tags.put(JsonNodes.asText(t.path("Key")), JsonNodes.asText(t.path("Value"))));
            alarm.setTags(tags);
        }

    }

    private Response handleDescribeAlarms(JsonNode request, String region) {
        List<String> alarmNames = new ArrayList<>();
        JsonNode namesNode = request.path("AlarmNames");
        if (namesNode.isArray()) {
            namesNode.forEach(n -> alarmNames.add(JsonNodes.asText(n)));
        }
        String prefix = JsonNodes.asText(request.path("AlarmNamePrefix"), null);

        List<String> types = new ArrayList<>();
        request.path("AlarmTypes").forEach(value -> types.add(JsonNodes.asText(value)));
        String childrenOf = JsonNodes.asText(request.path("ChildrenOfAlarmName"), null);
        String parentsOf = JsonNodes.asText(request.path("ParentsOfAlarmName"), null);
        CloudWatchMetricsService.DescribedAlarms alarms = metricsService.describeAlarms(
                new CloudWatchMetricsService.AlarmFilter(alarmNames, prefix, types,
                        JsonNodes.asText(request.path("StateValue"), null), JsonNodes.asText(request.path("ActionPrefix"), null),
                        childrenOf, parentsOf),
                Pagination.parseMaxResults(request, "MaxRecords", "MalformedInput"),
                Pagination.parseNextToken(request, "NextToken", "MalformedInput"), region);
        boolean related = childrenOf != null || parentsOf != null;

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode arr = response.putArray("MetricAlarms");
        for (MetricAlarm a : alarms.metricAlarms()) {
            ObjectNode node = arr.addObject();
            if (related) {
                relatedAlarmFields(node, a, childrenOf != null);
                continue;
            }
            metricAlarmFields(node, a);
        }
        ArrayNode composites = response.putArray("CompositeAlarms");
        for (CompositeAlarm alarm : alarms.compositeAlarms()) {
            ObjectNode node = composites.addObject();
            if (related) {
                relatedAlarmFields(node, alarm, childrenOf != null);
            } else {
                describeAlarmFields(node, alarm);
                node.put("AlarmRule", alarm.getAlarmRule());
            }
        }
        response.putArray("LogAlarms");
        if (alarms.nextToken() != null) {
            response.put("NextToken", alarms.nextToken());
        }
        return Response.ok(response).build();
    }

    /** A metric alarm as DescribeAlarms and DescribeAlarmsForMetric list it. */
    private void metricAlarmFields(ObjectNode node, MetricAlarm a) {
        describeAlarmFields(node, a);
        if (a.promQlCriteria() != null) {
            promQlAlarmFields(node, a);
            return;
        }
        if (!a.getMetrics().isEmpty()) {
            node.set("Metrics", objectMapper.valueToTree(a.getMetrics()));
        } else {
            if (a.getMetricName() != null) {
                node.put("MetricName", a.getMetricName());
            }
            if (a.getNamespace() != null) {
                node.put("Namespace", a.getNamespace());
            }
            if (a.getStatistic() != null) {
                node.put("Statistic", a.getStatistic());
            }
            if (a.getExtendedStatistic() != null) {
                node.put("ExtendedStatistic", a.getExtendedStatistic());
            }
            ArrayNode dimensions = node.putArray("Dimensions");
            a.getDimensions().forEach(d -> {
                ObjectNode dimNode = dimensions.addObject();
                dimNode.put("Name", d.name());
                dimNode.put("Value", d.value());
            });
            if (a.getPeriod() != null) {
                node.put("Period", a.getPeriod());
            }
            if (a.getUnit() != null) {
                node.put("Unit", a.getUnit());
            }
        }
        node.put("EvaluationPeriods", a.getEvaluationPeriods());
        if (a.getDatapointsToAlarm() != null) {
            node.put("DatapointsToAlarm", a.getDatapointsToAlarm());
        }
        node.put("Threshold", a.getThreshold());
        if (a.getComparisonOperator() != null) node.put("ComparisonOperator", a.getComparisonOperator());
        if (a.getTreatMissingData() != null) node.put("TreatMissingData", a.getTreatMissingData());
        if (a.getEvaluateLowSampleCountPercentile() != null) {
            node.put("EvaluateLowSampleCountPercentile", a.getEvaluateLowSampleCountPercentile());
        }
    }

    private Response handleDescribeAlarmsForMetric(JsonNode request, String region) {
        JsonNode period = request.path("Period");
        List<MetricAlarm> alarms = metricsService.describeAlarmsForMetric(
                new CloudWatchMetricsService.MetricAlarmFilter(JsonNodes.asText(request.path("Namespace"), null),
                        JsonNodes.asText(request.path("MetricName"), null),
                        parseDimensionsJson(request.path("Dimensions")),
                        JsonNodes.asText(request.path("Statistic"), null),
                        JsonNodes.asText(request.path("ExtendedStatistic"), null),
                        period.isNumber() ? Integer.valueOf(period.intValue()) : null,
                        JsonNodes.asText(request.path("Unit"), null)), region);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode metricAlarms = response.putArray("MetricAlarms");
        for (MetricAlarm alarm : alarms) {
            metricAlarmFields(metricAlarms.addObject(), alarm);
        }
        return Response.ok(response).build();
    }

    /**
     * An alarm as DescribeAlarms lists it for ChildrenOfAlarmName, with only its name, ARN, state value and
     * state update time, or for ParentsOfAlarmName, with only its name and ARN.
     */
    private static void relatedAlarmFields(ObjectNode node, Alarm a, boolean withState) {
        node.put("AlarmName", a.getAlarmName());
        if (a.getAlarmArn() != null) {
            node.put("AlarmArn", a.getAlarmArn());
        }
        if (withState) {
            if (a.getStateValue() != null) {
                node.put("StateValue", a.getStateValue());
            }
            node.put("StateUpdatedTimestamp", a.getStateUpdatedTimestamp());
        }
    }

    /**
     * What DescribeAlarms gives of a PromQL alarm beyond what every alarm has: its criteria and interval, as AWS
     * echoes them, without the members of an alarm on a metric, and how its last evaluation went when it did not
     * see or run it all.
     */
    private static void promQlAlarmFields(ObjectNode node, MetricAlarm a) {
        AlarmPromQlCriteria promQl = a.promQlCriteria();
        ObjectNode criteria = node.putObject("EvaluationCriteria").putObject("PromQLCriteria");
        criteria.put("Query", promQl.query());
        if (promQl.pendingPeriod() != null) {
            criteria.put("PendingPeriod", promQl.pendingPeriod());
        }
        if (promQl.recoveryPeriod() != null) {
            criteria.put("RecoveryPeriod", promQl.recoveryPeriod());
        }
        node.put("EvaluationInterval", a.getEvaluationInterval());
        if (a.getTreatMissingData() != null) {
            node.put("TreatMissingData", a.getTreatMissingData());
        }
        if (a.getEvaluationState() != null) {
            node.put("EvaluationState", a.getEvaluationState());
        }
    }

    private void describeAlarmFields(ObjectNode node, Alarm a) {
        node.put("AlarmName", a.getAlarmName());
        if (a.getAlarmArn() != null) {
            node.put("AlarmArn", a.getAlarmArn());
        }
        if (a.getAlarmDescription() != null) {
            node.put("AlarmDescription", a.getAlarmDescription());
        }
        ArrayNode alarmActions = node.putArray("AlarmActions");
        a.getAlarmActions().forEach(alarmActions::add);
        ArrayNode okActions = node.putArray("OKActions");
        a.getOkActions().forEach(okActions::add);
        ArrayNode insufficientDataActions = node.putArray("InsufficientDataActions");
        a.getInsufficientDataActions().forEach(insufficientDataActions::add);
        node.put("ActionsEnabled", a.isActionsEnabled());
        if (a.getStateValue() != null) {
            node.put("StateValue", a.getStateValue());
        }
        if (a.getStateReason() != null) {
            node.put("StateReason", a.getStateReason());
        }
        if (a.getStateReasonData() != null) {
            node.put("StateReasonData", a.getStateReasonData());
        }
        node.put("StateUpdatedTimestamp", a.getStateUpdatedTimestamp());
        node.put("StateTransitionedTimestamp", a.lastTransitionTimestamp());
        node.put("AlarmConfigurationUpdatedTimestamp", a.getAlarmConfigurationUpdatedTimestamp());
    }

    private Response handleDeleteAlarms(JsonNode request, String region) {
        List<String> alarmNames = new ArrayList<>();
        JsonNode namesNode = request.path("AlarmNames");
        if (namesNode.isArray()) {
            namesNode.forEach(n -> alarmNames.add(JsonNodes.asText(n)));
        }
        metricsService.deleteAlarms(alarmNames, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleAlarmActions(JsonNode request, String region, boolean enabled) {
        List<String> alarmNames = nameListMember(request, "AlarmNames");
        metricsService.setAlarmActionsEnabled(alarmNames, enabled, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleSetAlarmState(JsonNode request, String region) {
        String name = JsonNodes.asText(request.path("AlarmName"));
        String state = JsonNodes.asText(request.path("StateValue"));
        String reason = JsonNodes.asText(request.path("StateReason"), null);
        String reasonData = JsonNodes.asText(request.path("StateReasonData"), null);
        metricsService.forceAlarmState(name, state, reason, reasonData, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleDescribeAlarmHistory(JsonNode request, String region) {
        List<String> types = new ArrayList<>();
        request.path("AlarmTypes").forEach(value -> types.add(JsonNodes.asText(value)));
        PaginatedResult<AlarmHistoryItem> page = metricsService.describeAlarmHistory(
                JsonNodes.asText(request.path("AlarmName"), null),
                JsonNodes.asText(request.path("AlarmContributorId"), null), types,
                JsonNodes.asText(request.path("HistoryItemType"), null),
                parseInstantNode(request.path("StartDate")), parseInstantNode(request.path("EndDate")),
                Pagination.parseMaxResults(request, "MaxRecords", "MalformedInput"),
                JsonNodes.asText(request.path("NextToken"), null), JsonNodes.asText(request.path("ScanBy"), null), region);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode items = response.putArray("AlarmHistoryItems");
        for (AlarmHistoryItem item : page.items()) {
            ObjectNode entry = items.addObject()
                    .put("AlarmName", item.alarmName())
                    .put("AlarmType", item.alarmType())
                    .put("HistoryData", item.historyData())
                    .put("HistoryItemType", item.historyItemType())
                    .put("HistorySummary", item.historySummary())
                    .put("Timestamp", EpochSeconds.fromMillis(item.timestamp()));
            if (item.alarmContributorId() != null) {
                entry.put("AlarmContributorId", item.alarmContributorId());
                ObjectNode attributes = entry.putObject("AlarmContributorAttributes");
                item.alarmContributorAttributes().forEach(attributes::put);
            }
        }
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    private Response handleDescribeAlarmContributors(JsonNode request, String region) {
        List<AlarmContributor> contributors = metricsService.describeAlarmContributors(
                JsonNodes.asText(request.path("AlarmName"), null), JsonNodes.asText(request.path("NextToken"), null),
                region);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode items = response.putArray("AlarmContributors");
        for (AlarmContributor contributor : contributors) {
            ObjectNode item = items.addObject().put("ContributorId", contributor.id());
            ObjectNode attributes = item.putObject("ContributorAttributes");
            contributor.attributes().forEach(attributes::put);
            // Required, and PromQL alarms give their contributors no reason, as their notifications carry none.
            item.put("StateReason", "");
            item.put("StateTransitionedTimestamp", EpochSeconds.fromMillis(contributor.transitionedAt()));
        }
        return Response.ok(response).build();
    }

    private Response handleListTagsForResource(JsonNode request, String region) {
        String arn = request.has("ResourceARN") ? JsonNodes.asText(request.path("ResourceARN")) : JsonNodes.asText(request.path("ResourceArn"));
        if (arn.isEmpty()) arn = JsonNodes.asText(request.path("resourceArn"));

        Map<String, String> tags;
        if (CloudWatchDashboardsService.isDashboardArn(arn)) {
            tags = dashboardsService.listTagsForResource(arn, region);
        } else if (CloudWatchMetricStreamsService.isMetricStreamArn(arn)) {
            tags = metricStreamsService.listTagsForResource(arn, region);
        } else if (InsightRuleService.isInsightRuleArn(arn)) {
            tags = insightRules.listTagsForResource(arn, region);
        } else {
            tags = metricsService.listTagsForResource(arn, region);
        }
        ArrayNode tagsArray = objectMapper.createArrayNode();
        tags.forEach((k, v) -> tagsArray.addObject().put("Key", k).put("Value", v));
        return Response.ok(objectMapper.createObjectNode().set("Tags", tagsArray)).build();
    }

    private Response handleTagResource(JsonNode request, String region) {
        String arn = request.has("ResourceARN") ? JsonNodes.asText(request.path("ResourceARN")) : JsonNodes.asText(request.path("ResourceArn"));
        if (arn.isEmpty()) arn = JsonNodes.asText(request.path("resourceArn"));

        Map<String, String> tags = new LinkedHashMap<>();
        JsonNode tagsNode = request.has("Tags") ? request.path("Tags") : request.path("tags");
        if (tagsNode.isArray()) {
            tagsNode.forEach(t -> tags.put(JsonNodes.asText(t.path("Key")), JsonNodes.asText(t.path("Value"))));
        }
        if (CloudWatchDashboardsService.isDashboardArn(arn)) {
            dashboardsService.tagResource(arn, tags, region);
        } else if (CloudWatchMetricStreamsService.isMetricStreamArn(arn)) {
            metricStreamsService.tagResource(arn, tags, region);
        } else if (InsightRuleService.isInsightRuleArn(arn)) {
            insightRules.tagResource(arn, tags, region);
        } else {
            metricsService.tagResource(arn, tags, region);
        }
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleUntagResource(JsonNode request, String region) {
        String arn = request.has("ResourceARN") ? JsonNodes.asText(request.path("ResourceARN")) : JsonNodes.asText(request.path("ResourceArn"));
        if (arn.isEmpty()) arn = JsonNodes.asText(request.path("resourceArn"));

        List<String> keys = new ArrayList<>();
        JsonNode keysNode = request.has("TagKeys") ? request.path("TagKeys") : request.path("tagKeys");
        if (keysNode.isArray()) {
            keysNode.forEach(k -> keys.add(JsonNodes.asText(k)));
        }
        if (CloudWatchDashboardsService.isDashboardArn(arn)) {
            dashboardsService.untagResource(arn, keys, region);
        } else if (CloudWatchMetricStreamsService.isMetricStreamArn(arn)) {
            metricStreamsService.untagResource(arn, keys, region);
        } else if (InsightRuleService.isInsightRuleArn(arn)) {
            insightRules.untagResource(arn, keys, region);
        } else {
            metricsService.untagResource(arn, keys, region);
        }
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleGetMetricData(JsonNode request, String region) {
        Instant startTime = parseInstantNode(request.path("StartTime"));
        Instant endTime = parseInstantNode(request.path("EndTime"));

        List<CloudWatchMetricsService.MetricDataQuery> queries = new ArrayList<>();
        JsonNode queriesNode = request.path("MetricDataQueries");
        if (queriesNode.isArray()) {
            for (JsonNode qNode : queriesNode) {
                String id = JsonNodes.asText(qNode.path("Id"));
                String expression = qNode.has("Expression") ? JsonNodes.asText(qNode.path("Expression")) : null;
                String label = qNode.has("Label") ? JsonNodes.asText(qNode.path("Label")) : null;
                boolean returnData = JsonNodes.asBoolean(qNode.path("ReturnData"), true);

                CloudWatchMetricsService.MetricStat metricStat = null;
                JsonNode msNode = qNode.path("MetricStat");
                if (!msNode.isMissingNode()) {
                    JsonNode metricNode = msNode.path("Metric");
                    String namespace = JsonNodes.asText(metricNode.path("Namespace"));
                    String metricName = JsonNodes.asText(metricNode.path("MetricName"));
                    int period = JsonNodes.asInt(msNode.path("Period"), 60);
                    String stat = JsonNodes.asText(msNode.path("Stat"));
                    String unit = msNode.hasNonNull("Unit") ? JsonNodes.asText(msNode.path("Unit")) : null;
                    List<Dimension> dims = parseDimensionsJson(metricNode.path("Dimensions"));

                    metricStat = new CloudWatchMetricsService.MetricStat(
                            namespace, metricName, dims, period, stat, unit);
                }

                queries.add(new CloudWatchMetricsService.MetricDataQuery(
                        id, metricStat, expression, label, returnData));
            }
        }

        PaginatedResult<CloudWatchMetricsService.MetricDataResult> page =
                metricsService.getMetricData(queries, startTime, endTime,
                        JsonNodes.asText(request.path("ScanBy"), null),
                        Pagination.parseMaxResults(request, "MaxDatapoints", "MalformedInput"),
                        Pagination.parseNextToken(request, "NextToken", "MalformedInput"), region);

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode resultsArray = response.putArray("MetricDataResults");
        for (CloudWatchMetricsService.MetricDataResult r : page.items()) {
            ObjectNode rNode = resultsArray.addObject();
            rNode.put("Id", r.id());
            rNode.put("Label", r.label());
            rNode.put("StatusCode", r.statusCode());

            ArrayNode tsArray = rNode.putArray("Timestamps");
            for (Instant ts : r.timestamps()) {
                tsArray.add(ts.getEpochSecond());
            }

            ArrayNode valArray = rNode.putArray("Values");
            for (Double v : r.values()) {
                valArray.add(v);
            }
        }
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    // ──────────────────────────── Dashboards ────────────────────────────

    private Response handlePutDashboard(JsonNode request, String region) {
        Map<String, String> tags = new LinkedHashMap<>();
        JsonNode tagsNode = request.path("Tags");
        if (tagsNode.isArray()) {
            tagsNode.forEach(t -> tags.put(JsonNodes.asText(t.path("Key")), JsonNodes.asText(t.path("Value"))));
        }
        dashboardsService.putDashboard(
                JsonNodes.asText(request.path("DashboardName"), null),
                JsonNodes.asText(request.path("DashboardBody"), null),
                tags,
                region);
        // DashboardValidationMessages is optional on the response shape, but AWS always
        // sends the list. It stays empty here: the body is stored opaquely, so nothing
        // inspects it and no validation warning can be produced.
        ObjectNode response = objectMapper.createObjectNode();
        response.putArray("DashboardValidationMessages");
        return Response.ok(response).build();
    }

    private Response handleGetDashboard(JsonNode request, String region) {
        Dashboard dashboard = dashboardsService.getDashboard(
                JsonNodes.asText(request.path("DashboardName"), null), region);

        ObjectNode response = objectMapper.createObjectNode();
        response.put("DashboardArn", dashboard.getDashboardArn());
        response.put("DashboardName", dashboard.getDashboardName());
        response.put("DashboardBody", dashboard.getDashboardBody());
        return Response.ok(response).build();
    }

    private Response handleListDashboards(JsonNode request, String region) {
        String prefix = request.has("DashboardNamePrefix")
                ? JsonNodes.asText(request.path("DashboardNamePrefix")) : null;
        PaginatedResult<Dashboard> page = dashboardsService.listDashboardsPage(prefix,
                Pagination.parseNextToken(request, "NextToken", "InvalidParameterValue"), region);

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode entries = response.putArray("DashboardEntries");
        for (Dashboard d : page.items()) {
            ObjectNode node = entries.addObject();
            node.put("DashboardName", d.getDashboardName());
            node.put("DashboardArn", d.getDashboardArn());
            node.put("LastModified", d.getLastModified());
            node.put("Size", d.getSize());
        }
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    private Response handleDeleteDashboards(JsonNode request, String region) {
        List<String> names = new ArrayList<>();
        JsonNode namesNode = request.path("DashboardNames");
        if (namesNode.isArray()) {
            namesNode.forEach(n -> names.add(JsonNodes.asText(n)));
        }
        dashboardsService.deleteDashboards(names, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    // ──────────────────────────── Metric Streams ────────────────────────────

    private Response handlePutMetricStream(JsonNode request, String region) {
        MetricStream stream = new MetricStream();
        stream.setName(JsonNodes.asText(request.path("Name"), null));
        stream.setFirehoseArn(JsonNodes.asText(request.path("FirehoseArn"), null));
        stream.setRoleArn(JsonNodes.asText(request.path("RoleArn"), null));
        stream.setOutputFormat(JsonNodes.asText(request.path("OutputFormat"), null));
        stream.setIncludeLinkedAccountsMetrics(JsonNodes.asBoolean(request.path("IncludeLinkedAccountsMetrics"), false));
        stream.setIncludeFilters(parseStreamFiltersJson(request.path("IncludeFilters")));
        stream.setExcludeFilters(parseStreamFiltersJson(request.path("ExcludeFilters")));
        stream.setStatisticsConfigurations(parseStatisticsConfigurationsJson(request.path("StatisticsConfigurations")));
        JsonNode tagsNode = request.path("Tags");
        if (tagsNode.isArray()) {
            Map<String, String> tags = new LinkedHashMap<>();
            tagsNode.forEach(t -> tags.put(JsonNodes.asText(t.path("Key")), JsonNodes.asText(t.path("Value"))));
            stream.setTags(tags);
        }

        MetricStream stored = metricStreamsAsException(() -> metricStreamsService.putMetricStream(stream, region));
        return Response.ok(objectMapper.createObjectNode().put("Arn", stored.getArn())).build();
    }

    private Response handleGetMetricStream(JsonNode request, String region) {
        MetricStream stream = metricStreamsAsException(() -> metricStreamsService.getMetricStream(
                JsonNodes.asText(request.path("Name"), null), region));
        ObjectNode response = objectMapper.createObjectNode();
        response.put("Arn", stream.getArn());
        response.put("Name", stream.getName());
        response.put("FirehoseArn", stream.getFirehoseArn());
        response.put("RoleArn", stream.getRoleArn());
        response.put("State", stream.getState());
        response.put("OutputFormat", stream.getOutputFormat());
        response.put("CreationDate", stream.getCreationDate());
        response.put("LastUpdateDate", stream.getLastUpdateDate());
        response.put("IncludeLinkedAccountsMetrics", stream.isIncludeLinkedAccountsMetrics());
        if (!stream.getIncludeFilters().isEmpty()) {
            response.set("IncludeFilters", streamFiltersNode(stream.getIncludeFilters()));
        }
        if (!stream.getExcludeFilters().isEmpty()) {
            response.set("ExcludeFilters", streamFiltersNode(stream.getExcludeFilters()));
        }
        if (!stream.getStatisticsConfigurations().isEmpty()) {
            response.set("StatisticsConfigurations",
                    statisticsConfigurationsNode(stream.getStatisticsConfigurations()));
        }
        return Response.ok(response).build();
    }

    private Response handleListMetricStreams(JsonNode request, String region) {
        Integer maxResults = request.hasNonNull("MaxResults") ? JsonNodes.asInt(request.path("MaxResults"), 0) : null;
        PaginatedResult<MetricStream> page = metricStreamsService.listMetricStreams(
                maxResults, JsonNodes.asText(request.path("NextToken"), null), region);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode entries = response.putArray("Entries");
        for (MetricStream stream : page.items()) {
            ObjectNode entry = entries.addObject();
            entry.put("Arn", stream.getArn());
            entry.put("Name", stream.getName());
            entry.put("FirehoseArn", stream.getFirehoseArn());
            entry.put("State", stream.getState());
            entry.put("OutputFormat", stream.getOutputFormat());
            entry.put("CreationDate", stream.getCreationDate());
            entry.put("LastUpdateDate", stream.getLastUpdateDate());
        }
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    private Response handleDeleteMetricStream(JsonNode request, String region) {
        metricStreamsAsException(() -> metricStreamsService.deleteMetricStream(
                JsonNodes.asText(request.path("Name"), null), region));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleStartMetricStreams(JsonNode request, String region) {
        metricStreamsAsException(() -> metricStreamsService.startMetricStreams(nameListMember(request, "Names"), region));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleStopMetricStreams(JsonNode request, String region) {
        metricStreamsAsException(() -> metricStreamsService.stopMetricStreams(nameListMember(request, "Names"), region));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private static <T> T metricStreamsAsException(Supplier<T> call) {
        try {
            return call.get();
        } catch (AwsException e) {
            throw "ValidationError".equals(e.getErrorCode())
                    ? CloudWatchMetricsException.validationError(e.getMessage())
                    : e;
        }
    }

    /** The service speaks the Query protocol's ValidationError; JSON and CBOR bodies name it ValidationException. */
    private static void metricStreamsAsException(Runnable call) {
        try {
            call.run();
        } catch (AwsException e) {
            throw "ValidationError".equals(e.getErrorCode())
                    ? CloudWatchMetricsException.validationError(e.getMessage())
                    : e;
        }
    }

    private Response handleGetOTelEnrichment(String region) {
        ObjectNode response = objectMapper.createObjectNode();
        // A stopped enrichment answers its status alone: AWS omits the rest while it is stopped.
        otelEnrichment.get(region).ifPresentOrElse(running -> {
            response.put("Status", "Running");
            otelEnrichmentNode(response, running);
        }, () -> response.put("Status", "Stopped"));
        return Response.ok(response).build();
    }

    private Response handleStartOTelEnrichment(JsonNode request, String region) {
        OTelEnrichment started = otelEnrichment.start(region, parseStreamFiltersJson(request.path("IncludeFilters")),
                parseStreamFiltersJson(request.path("ExcludeFilters")), optionalBoolean(request, "EnableTagEnrichment"));
        return Response.ok(otelEnrichmentNode(objectMapper.createObjectNode(), started)).build();
    }

    private Response handleUpdateOTelEnrichment(JsonNode request, String region) {
        OTelEnrichment updated = otelEnrichment.update(region, parseStreamFiltersJson(request.path("IncludeFilters")),
                parseStreamFiltersJson(request.path("ExcludeFilters")), optionalBoolean(request, "EnableTagEnrichment"));
        return Response.ok(otelEnrichmentNode(objectMapper.createObjectNode(), updated)).build();
    }

    private Response handleStopOTelEnrichment(String region) {
        otelEnrichment.stop(region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleDeleteResourceMetricsConfiguration(JsonNode request, String region) {
        resourceMetrics.delete(region, resourceArn(request));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private static String resourceArn(JsonNode request) {
        return JsonNodes.asText(request.path("ResourceArn"), null);
    }

    /** The selections a request carries, null when it leaves them out: "all available detailed metrics". */
    private static List<ResourceMetricSelection> metricSelections(JsonNode node) {
        if (node.isMissingNode() || node.isNull()) {
            return null;
        }
        List<ResourceMetricSelection> selections = new ArrayList<>();
        for (JsonNode entry : listMember(node)) {
            JsonNode metrics = entry.path("IncludeMetrics");
            List<String> names = null;
            if (!metrics.isMissingNode() && !metrics.isNull()) {
                names = new ArrayList<>();
                for (JsonNode name : listMember(metrics)) {
                    names.add(JsonNodes.asText(name, null));
                }
            }
            selections.add(new ResourceMetricSelection(names));
        }
        return selections;
    }

    /** A configuration in the model's member order, its selections left out when it names none. */
    private Response resourceMetricsConfigurationResponse(ResourceMetricsConfiguration configuration) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("ResourceArn", configuration.resourceArn());
        node.put("CreatedAt", EpochSeconds.fromMillis(configuration.createdAt().toEpochMilli()));
        node.put("UpdatedAt", EpochSeconds.fromMillis(configuration.updatedAt().toEpochMilli()));
        if (configuration.metricSelections() != null) {
            ArrayNode selections = node.putArray("MetricSelections");
            for (ResourceMetricSelection selection : configuration.metricSelections()) {
                ArrayNode names = selections.addObject().putArray("IncludeMetrics");
                selection.includeMetrics().forEach(names::add);
            }
        }
        ObjectNode response = objectMapper.createObjectNode();
        response.set("ResourceMetricsConfiguration", node);
        return Response.ok(response).build();
    }

    /** The members a running enrichment answers with, an empty filter list being left out as AWS omits it. */
    private ObjectNode otelEnrichmentNode(ObjectNode response, OTelEnrichment enrichment) {
        if (!enrichment.includeFilters().isEmpty()) {
            response.set("IncludeFilters", streamFiltersNode(enrichment.includeFilters()));
        }
        if (!enrichment.excludeFilters().isEmpty()) {
            response.set("ExcludeFilters", streamFiltersNode(enrichment.excludeFilters()));
        }
        response.put("CreatedAt", EpochSeconds.fromMillis(enrichment.createdAt().toEpochMilli()));
        response.put("UpdatedAt", EpochSeconds.fromMillis(enrichment.updatedAt().toEpochMilli()));
        response.put("EnableTagEnrichment", enrichment.enableTagEnrichment());
        return response;
    }

    /**
     * A boolean member, null when absent: a string naming a boolean is read as one and any other value refused, as
     * AWS's JSON deserializer reads a boolean member.
     */
    private static Boolean optionalBoolean(JsonNode request, String member) {
        JsonNode value = request.path(member);
        return value.isMissingNode() || value.isNull() ? null
                : JsonBooleanCoercion.fromJson(value, "NUMBER_VALUE can not be converted to a Boolean");
    }

    /** Null when {@code member} is absent, so the service can refuse it while accepting an empty list. */
    private static List<String> nameListMember(JsonNode request, String member) {
        JsonNode node = request.path(member);
        if (node.isMissingNode() || node.isNull()) {
            return null;
        }
        if (!node.isArray()) {
            throw new AwsException("SerializationException", member + " must be an array", 400);
        }
        List<String> names = new ArrayList<>();
        for (JsonNode n : node) {
            if (!n.isString()) {
                throw new AwsException("SerializationException", member + " members must be strings", 400);
            }
            names.add(n.asString());
        }
        return names;
    }

    private ArrayNode streamFiltersNode(List<MetricStreamFilter> filters) {
        ArrayNode array = objectMapper.createArrayNode();
        for (MetricStreamFilter filter : filters) {
            ObjectNode node = array.addObject();
            node.put("Namespace", filter.getNamespace());
            if (!filter.getMetricNames().isEmpty()) {
                ArrayNode metricNames = node.putArray("MetricNames");
                filter.getMetricNames().forEach(metricNames::add);
            }
        }
        return array;
    }

    private ArrayNode statisticsConfigurationsNode(List<MetricStreamStatisticsConfiguration> configurations) {
        ArrayNode array = objectMapper.createArrayNode();
        for (MetricStreamStatisticsConfiguration configuration : configurations) {
            ObjectNode node = array.addObject();
            ArrayNode includeMetrics = node.putArray("IncludeMetrics");
            for (MetricStreamStatisticsConfiguration.IncludeMetric metric : configuration.getIncludeMetrics()) {
                includeMetrics.addObject()
                        .put("Namespace", metric.namespace())
                        .put("MetricName", metric.metricName());
            }
            ArrayNode additionalStatistics = node.putArray("AdditionalStatistics");
            configuration.getAdditionalStatistics().forEach(additionalStatistics::add);
        }
        return array;
    }

    private List<MetricStreamFilter> parseStreamFiltersJson(JsonNode node) {
        List<MetricStreamFilter> filters = new ArrayList<>();
        for (JsonNode entry : listMember(node)) {
            List<String> metricNames = new ArrayList<>();
            listMember(entry.path("MetricNames")).forEach(n -> metricNames.add(JsonNodes.asText(n)));
            filters.add(new MetricStreamFilter(JsonNodes.asText(entry.path("Namespace"), null), metricNames));
        }
        return filters;
    }

    /**
     * A list member's elements, none when it is absent. A structure or a scalar where the list belongs is refused
     * with the {@code SerializationException} AWS's JSON deserializer answers, worded as {@code RequestShapeCheck}'s
     * services record it, rather than read as an empty list.
     */
    private static Iterable<JsonNode> listMember(JsonNode node) {
        if (node.isMissingNode() || node.isNull()) {
            return List.of();
        }
        if (node.isArray()) {
            return node;
        }
        throw new AwsException("SerializationException", node.isObject()
                ? "Start of structure or map found where not expected." : "Expected list or null", 400);
    }

    private List<MetricStreamStatisticsConfiguration> parseStatisticsConfigurationsJson(JsonNode node) {
        List<MetricStreamStatisticsConfiguration> configurations = new ArrayList<>();
        if (!node.isArray()) {
            return configurations;
        }
        for (JsonNode entry : node) {
            MetricStreamStatisticsConfiguration configuration = new MetricStreamStatisticsConfiguration();
            List<MetricStreamStatisticsConfiguration.IncludeMetric> includeMetrics = new ArrayList<>();
            entry.path("IncludeMetrics").forEach(m -> includeMetrics.add(
                    new MetricStreamStatisticsConfiguration.IncludeMetric(
                            JsonNodes.asText(m.path("Namespace"), null), JsonNodes.asText(m.path("MetricName"), null))));
            configuration.setIncludeMetrics(includeMetrics);
            List<String> additionalStatistics = new ArrayList<>();
            entry.path("AdditionalStatistics").forEach(s -> additionalStatistics.add(JsonNodes.asText(s)));
            configuration.setAdditionalStatistics(additionalStatistics);
            configurations.add(configuration);
        }
        return configurations;
    }

    private static int datumCount(JsonNode node) {
        return node.isArray() ? node.size() : 0;
    }

    private List<MetricDatum> parseMetricDataJson(JsonNode node, String listPath) {
        List<MetricDatum> datums = new ArrayList<>();
        if (!node.isArray()) return datums;
        int index = 0;
        for (JsonNode item : node) {
            index++;
            JsonNode metricName = item.path("MetricName");
            if (!metricName.isString() || JsonNodes.asText(metricName).isEmpty()) {
                throw CloudWatchMetricsException.missingParameter(listPath + ".member." + index + ".MetricName");
            }
            MetricDatum datum = new MetricDatum();
            datum.setMetricName(JsonNodes.asText(metricName));
            String memberPath = listPath + ".member." + index;
            if (item.hasNonNull("Value")) {
                datum.setValue(MetricNumberValidation.parse(item.get("Value"), memberPath + ".Value"));
            }
            datum.setUnit(JsonNodes.asText(item.path("Unit"), null));
            JsonNode ts = item.path("Timestamp");
            if (!ts.isMissingNode()) {
                Instant parsed = parseInstantNode(ts);
                if (parsed != null) datum.setTimestamp(parsed.getEpochSecond());
            }
            datum.setDimensions(parseDimensionsJson(item.path("Dimensions")));

            JsonNode statsValues = item.path("StatisticValues");
            if (!statsValues.isMissingNode() && !statsValues.isNull()) {
                String statsPath = memberPath + ".StatisticValues";
                if (!statsValues.isObject()) {
                    throw CloudWatchMetricsException.invalidParameterValue(statsPath + " must be an object.");
                }
                if (item.hasNonNull("Value")) {
                    throw CloudWatchMetricsException.valueWithStatisticValues(memberPath);
                }
                datum.setSampleCount(MetricNumberValidation.parse(statsValues.path("SampleCount"), statsPath + ".SampleCount"));
                datum.setSum(MetricNumberValidation.parse(statsValues.path("Sum"), statsPath + ".Sum"));
                datum.setMinimum(MetricNumberValidation.parse(statsValues.path("Minimum"), statsPath + ".Minimum"));
                datum.setMaximum(MetricNumberValidation.parse(statsValues.path("Maximum"), statsPath + ".Maximum"));
            }

            datums.addAll(MetricValues.fromJson(item, memberPath, datum));
        }
        return datums;
    }

    private List<Dimension> parseDimensionsJson(JsonNode node) {
        List<Dimension> dims = new ArrayList<>();
        if (!node.isArray()) return dims;
        for (JsonNode d : node) {
            dims.add(new Dimension(JsonNodes.asText(d.path("Name")), JsonNodes.asText(d.path("Value"))));
        }
        return dims;
    }

    /**
     * Parse a JsonNode that may be a numeric epoch (long/double) or an ISO-8601 string.
     */
    static Instant parseInstantNode(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) return null;
        if (node.isNumber()) {
            BigDecimal seconds = node.decimalValue();
            return Instant.ofEpochSecond(seconds.longValue(),
                    seconds.remainder(BigDecimal.ONE).movePointRight(9).longValue());
        }
        return parseInstant(JsonNodes.asText(node, null));
    }

    private static Instant parseInstant(String value) {
        if (value == null || value.isBlank()) return null;
        try {
            return Instant.parse(value);
        } catch (Exception e) {
            try {
                return Instant.ofEpochSecond(Long.parseLong(value));
            } catch (Exception ex) {
                return null;
            }
        }
    }
}
