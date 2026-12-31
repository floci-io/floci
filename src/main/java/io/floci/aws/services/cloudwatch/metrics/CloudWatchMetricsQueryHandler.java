package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsNamespaces;
import io.floci.aws.core.common.AwsQueryLists;
import io.floci.aws.core.common.AwsQueryResponse;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.QueryConstraintCheck;
import io.floci.aws.core.common.XmlBuilder;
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
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@ApplicationScoped
public class CloudWatchMetricsQueryHandler {

    private static final Logger LOG = Logger.getLogger(CloudWatchMetricsQueryHandler.class);
    private static final Pattern ENTITY_METRIC_DATA_MEMBER = Pattern.compile("EntityMetricData\\.member\\.(\\d+)\\.");

    private static final Pattern METRIC_DATA_MEMBER = Pattern.compile(
            "(MetricData|EntityMetricData\\.member\\.\\d+\\.MetricData)\\.member\\.(\\d+)\\.");

    private CloudWatchMetricsService metricsService;
    private final CloudWatchDashboardsService dashboardsService;
    private final CloudWatchMetricStreamsService metricStreamsService;
    private final OTelEnrichmentService otelEnrichment;
    private final ResourceMetricsConfigurationService resourceMetrics;
    private final InsightRuleReportService insightRuleReports;
    private final CloudWatchDetectorsAndRulesHandler detectorsAndRules;
    private final InsightRuleService insightRules;

    @Inject
    public CloudWatchMetricsQueryHandler(CloudWatchMetricsService metricsService,
                                         CloudWatchDashboardsService dashboardsService,
                                         CloudWatchMetricStreamsService metricStreamsService,
                                         OTelEnrichmentService otelEnrichment,
                                         ResourceMetricsConfigurationService resourceMetrics,
                                         InsightRuleReportService insightRuleReports,
                                         CloudWatchDetectorsAndRulesHandler detectorsAndRules,
                                         InsightRuleService insightRules) {
        this.metricsService = metricsService;
        this.dashboardsService = dashboardsService;
        this.metricStreamsService = metricStreamsService;
        this.otelEnrichment = otelEnrichment;
        this.resourceMetrics = resourceMetrics;
        this.insightRuleReports = insightRuleReports;
        this.detectorsAndRules = detectorsAndRules;
        this.insightRules = insightRules;
    }

    public Response handle(String action, MultivaluedMap<String, String> params, String region) {
        String normalizedAction = action.substring(0, 1).toUpperCase() + action.substring(1);
        return switch (normalizedAction) {
            case "PutMetricData" -> handlePutMetricData(params, region);
            case "ListMetrics" -> handleListMetrics(params, region);
            case "GetMetricStatistics" -> handleGetMetricStatistics(params, region);
            case "GetMetricData" -> handleGetMetricData(params, region);
            case "GetInsightRuleReport" -> handleGetInsightRuleReport(params, region);
            case "PutMetricAlarm" -> handlePutMetricAlarm(params, region);
            case "PutCompositeAlarm" -> handlePutCompositeAlarm(params, region);
            case "DescribeAlarms" -> handleDescribeAlarms(params, region);
            case "DescribeAlarmsForMetric" -> handleDescribeAlarmsForMetric(params, region);
            case "DeleteAlarms" -> handleDeleteAlarms(params, region);
            case "DisableAlarmActions" -> handleAlarmActions(params, region, false);
            case "EnableAlarmActions" -> handleAlarmActions(params, region, true);
            case "SetAlarmState" -> handleSetAlarmState(params, region);
            case "DescribeAlarmHistory" -> handleDescribeAlarmHistory(params, region);
            case "DescribeAlarmContributors" -> handleDescribeAlarmContributors(params, region);
            case "ListTagsForResource" -> handleListTagsForResource(params, region);
            case "TagResource" -> handleTagResource(params, region);
            case "UntagResource" -> handleUntagResource(params, region);
            case "PutDashboard" -> handlePutDashboard(params, region);
            case "GetDashboard" -> handleGetDashboard(params, region);
            case "ListDashboards" -> handleListDashboards(params, region);
            case "DeleteDashboards" -> handleDeleteDashboards(params, region);
            case "PutMetricStream" -> handlePutMetricStream(params, region);
            case "GetMetricStream" -> handleGetMetricStream(params, region);
            case "ListMetricStreams" -> handleListMetricStreams(params, region);
            case "DeleteMetricStream" -> handleDeleteMetricStream(params, region);
            case "StartMetricStreams" -> handleStartMetricStreams(params, region);
            case "StopMetricStreams" -> handleStopMetricStreams(params, region);
            case "GetOTelEnrichment" -> handleGetOTelEnrichment(region);
            case "StartOTelEnrichment" -> handleStartOTelEnrichment(params, region);
            case "UpdateOTelEnrichment" -> handleUpdateOTelEnrichment(params, region);
            case "StopOTelEnrichment" -> handleStopOTelEnrichment(region);
            case "CreateResourceMetricsConfiguration" -> resourceMetricsConfigurationResponse(action,
                    resourceMetrics.create(region, params.getFirst("ResourceArn"), metricSelections(params)));
            case "GetResourceMetricsConfiguration" -> resourceMetricsConfigurationResponse(action,
                    resourceMetrics.get(region, params.getFirst("ResourceArn")));
            case "UpdateResourceMetricsConfiguration" -> resourceMetricsConfigurationResponse(action,
                    resourceMetrics.update(region, params.getFirst("ResourceArn"), metricSelections(params)));
            case "DeleteResourceMetricsConfiguration" -> handleDeleteResourceMetricsConfiguration(params, region);
            default -> detectorsAndRules.handleQuery(normalizedAction, params, region)
                    .orElseGet(() -> AwsQueryResponse.error("UnsupportedOperation",
                            "Operation " + action + " is not supported by CloudWatch Query.", AwsNamespaces.CW, 400));
        };
    }

    private Response handlePutMetricData(MultivaluedMap<String, String> params, String region) {
        String namespace = params.getFirst("Namespace");
        List<MetricDatum> datums = parseMetricData(params);
        metricsService.putMetricData(namespace, datums, region);
        return Response.ok(AwsQueryResponse.envelopeNoResult("PutMetricData", null)).build();
    }

    private Response handleListMetrics(MultivaluedMap<String, String> params, String region) {
        String namespace = params.getFirst("Namespace");
        String metricName = params.getFirst("MetricName");
        List<Dimension> dimensions = parseDimensionFilters(params);

        PaginatedResult<CloudWatchMetricsService.MetricIdentity> page =
                metricsService.listMetricsPage(namespace, metricName, dimensions, params.getFirst("NextToken"), region);

        XmlBuilder xml = new XmlBuilder().start("Metrics");
        for (CloudWatchMetricsService.MetricIdentity m : page.items()) {
            XmlBuilder member = xml.start("member")
                    .elem("Namespace", m.namespace())
                    .elem("MetricName", m.metricName())
                    .start("Dimensions");
            for (Dimension d : m.dimensions()) {
                xml.start("member")
                        .elem("Name", d.name())
                        .elem("Value", d.value())
                        .end("member");
            }
            xml.end("Dimensions").end("member");
        }
        xml.end("Metrics");
        if (page.nextToken() != null) {
            xml.elem("NextToken", page.nextToken());
        }
        return Response.ok(AwsQueryResponse.envelope("ListMetrics", null, xml.build())).build();
    }

    private Response handleGetMetricStatistics(MultivaluedMap<String, String> params, String region) {
        String namespace = params.getFirst("Namespace");
        String metricName = params.getFirst("MetricName");
        List<Dimension> dimensions = parseDimensionFilters(params);
        int period = parseIntParam(params, "Period", 60);
        String unit = params.getFirst("Unit");

        Instant startTime = parseInstant(params.getFirst("StartTime"));
        Instant endTime = parseInstant(params.getFirst("EndTime"));

        List<String> statistics = memberValues(params, params.keySet(), "Statistics");
        List<String> extendedStatistics = memberValues(params, params.keySet(), "ExtendedStatistics");

        List<CloudWatchMetricsService.Datapoint> datapoints =
                metricsService.getMetricStatistics(namespace, metricName, dimensions,
                        startTime, endTime, period, statistics, unit, region);
        Map<Instant, Map<String, Double>> extended = metricsService.getMetricExtendedStatistics(namespace,
                metricName, dimensions, startTime, endTime, period, extendedStatistics, unit, region);

        DateTimeFormatter fmt = DateTimeFormatter.ISO_INSTANT;
        XmlBuilder xml = new XmlBuilder()
                .elem("Label", metricName)
                .start("Datapoints");
        for (CloudWatchMetricsService.Datapoint dp : datapoints) {
            Map<String, Double> percentiles = extended.get(dp.timestamp());
            // A period with none of the requested statistics has no datapoint.
            if (statistics.isEmpty() && percentiles == null) {
                continue;
            }
            xml.start("member").elem("Timestamp", fmt.format(dp.timestamp()));
            if (statistics.contains("Average")) {
                xml.elem("Average", String.valueOf(dp.average()));
            }
            if (statistics.contains("Sum")) {
                xml.elem("Sum", String.valueOf(dp.sum()));
            }
            if (statistics.contains("Minimum")) {
                xml.elem("Minimum", String.valueOf(dp.minimum()));
            }
            if (statistics.contains("Maximum")) {
                xml.elem("Maximum", String.valueOf(dp.maximum()));
            }
            if (statistics.contains("SampleCount")) {
                xml.elem("SampleCount", String.valueOf(dp.sampleCount()));
            }
            xml.elem("Unit", dp.unit());
            if (percentiles != null) {
                xml.start("ExtendedStatistics");
                percentiles.forEach((statistic, value) -> xml.start("entry").elem("key", statistic)
                        .elem("value", String.valueOf(value)).end("entry"));
                xml.end("ExtendedStatistics");
            }
            xml.end("member");
        }
        xml.end("Datapoints");
        return Response.ok(AwsQueryResponse.envelope("GetMetricStatistics",
                AwsNamespaces.CW, xml.build())).build();
    }

    private Response handleGetMetricData(MultivaluedMap<String, String> params, String region) {
        Instant startTime = parseInstant(params.getFirst("StartTime"));
        Instant endTime = parseInstant(params.getFirst("EndTime"));

        List<CloudWatchMetricsService.MetricDataQuery> queries = parseMetricDataQueries(params);

        PaginatedResult<CloudWatchMetricsService.MetricDataResult> page =
                metricsService.getMetricData(queries, startTime, endTime, params.getFirst("ScanBy"),
                        Pagination.parseMaxResults(params.getFirst("MaxDatapoints"), "MaxDatapoints", "MalformedInput"),
                        params.getFirst("NextToken"), region);

        DateTimeFormatter fmt = DateTimeFormatter.ISO_INSTANT;
        XmlBuilder xml = new XmlBuilder().start("MetricDataResults");
        for (CloudWatchMetricsService.MetricDataResult r : page.items()) {
            xml.start("member")
                    .elem("Id", r.id())
                    .elem("Label", r.label())
                    .elem("StatusCode", r.statusCode());

            xml.start("Timestamps");
            for (Instant ts : r.timestamps()) {
                xml.elem("member", fmt.format(ts));
            }
            xml.end("Timestamps");

            xml.start("Values");
            for (Double v : r.values()) {
                xml.elem("member", String.valueOf(v));
            }
            xml.end("Values");

            xml.end("member");
        }
        xml.end("MetricDataResults");
        if (page.nextToken() != null) {
            xml.elem("NextToken", page.nextToken());
        }
        return Response.ok(AwsQueryResponse.envelope("GetMetricData", AwsNamespaces.CW, xml.build())).build();
    }

    private List<CloudWatchMetricsService.MetricDataQuery> parseMetricDataQueries(
            MultivaluedMap<String, String> params) {
        List<CloudWatchMetricsService.MetricDataQuery> queries = new ArrayList<>();
        for (Map.Entry<String, List<String>> query
                : AwsQueryLists.keysByMember(params.keySet(), "MetricDataQueries").entrySet()) {
            String prefix = query.getKey();
            String id = params.getFirst(prefix + ".Id");
            if (id == null) {
                continue;
            }

            String expression = params.getFirst(prefix + ".Expression");
            String label = params.getFirst(prefix + ".Label");
            boolean returnData = !"false".equals(params.getFirst(prefix + ".ReturnData"));

            CloudWatchMetricsService.MetricStat metricStat = null;
            String msNamespace = params.getFirst(prefix + ".MetricStat.Metric.Namespace");
            if (msNamespace != null) {
                String msMetricName = params.getFirst(prefix + ".MetricStat.Metric.MetricName");
                int msPeriod = parseIntParam(params, prefix + ".MetricStat.Period", 60);
                String msStat = params.getFirst(prefix + ".MetricStat.Stat");
                String msUnit = params.getFirst(prefix + ".MetricStat.Unit");

                List<Dimension> dims = parseDimensions(params, query.getValue(),
                        prefix + ".MetricStat.Metric.Dimensions");

                metricStat = new CloudWatchMetricsService.MetricStat(
                        msNamespace, msMetricName, dims, msPeriod, msStat, msUnit);
            }

            queries.add(new CloudWatchMetricsService.MetricDataQuery(
                    id, metricStat, expression, label, returnData));
        }
        return queries;
    }

    private Response handlePutMetricAlarm(MultivaluedMap<String, String> params, String region) {
        MetricAlarm alarm = parseAlarm(params);
        String criteria = "EvaluationCriteria.PromQLCriteria.";
        CloudWatchMetricsService.PromQlCriteria promQl = params.keySet().stream().anyMatch(k -> k.startsWith(criteria))
                ? new CloudWatchMetricsService.PromQlCriteria(params.getFirst(criteria + "Query"),
                        parseInteger(params, criteria + "PendingPeriod", "PendingPeriod", 0, 86400),
                        parseInteger(params, criteria + "RecoveryPeriod", "RecoveryPeriod", 0, 86400))
                : null;
        Set<String> members = new HashSet<>();
        for (String member : CloudWatchMetricsService.PROMQL_EXCLUDED_MEMBERS) {
            if (params.containsKey(member) || params.keySet().stream().anyMatch(k -> k.startsWith(member + "."))) {
                members.add(member);
            }
        }
        metricsService.putMetricAlarm(alarm, region, new CloudWatchMetricsService.AlarmEvaluation(
                parseInteger(params, "EvaluationInterval", "EvaluationInterval", 10, 3600), promQl, members));
        return Response.ok(AwsQueryResponse.envelopeNoResult("PutMetricAlarm", null)).build();
    }

    private Response handlePutCompositeAlarm(MultivaluedMap<String, String> params, String region) {
        if (params.containsKey("ActionsSuppressor") || params.containsKey("ActionsSuppressorWaitPeriod")
                || params.containsKey("ActionsSuppressorExtensionPeriod")) {
            throw new AwsException("ValidationError", "Composite action suppression is not supported", 400);
        }
        CompositeAlarm alarm = new CompositeAlarm();
        parseAlarmFields(params, alarm);
        alarm.setAlarmRule(params.getFirst("AlarmRule"));
        metricsService.putCompositeAlarm(alarm, region);
        return Response.ok(AwsQueryResponse.envelopeNoResult("PutCompositeAlarm", null)).build();
    }

    /**
     * The values of the members of {@code list} among {@code keys}, every index the request numbered, in order, as
     * {@link AwsQueryLists#members} reads them.
     */
    private static List<String> memberValues(MultivaluedMap<String, String> params, Collection<String> keys,
                                             String list) {
        List<String> values = new ArrayList<>();
        for (AwsQueryLists.IndexedMember member : AwsQueryLists.members(keys, list, null)) {
            String value = params.getFirst(member.prefix());
            if (value != null) {
                values.add(value);
            }
        }
        return values;
    }

    /** The tags {@code Tags} carries, each member that has a key, in order. */
    private static Map<String, String> parseTags(MultivaluedMap<String, String> params) {
        Map<String, String> tags = new LinkedHashMap<>();
        for (AwsQueryLists.IndexedMember member : AwsQueryLists.members(params, "Tags", null)) {
            String key = params.getFirst(member.prefix() + ".Key");
            if (key != null) {
                tags.put(key, params.getFirst(member.prefix() + ".Value"));
            }
        }
        return tags;
    }

    /** The dimensions {@code list} carries among {@code keys}, each member that has a name, in order. */
    private static List<Dimension> parseDimensions(MultivaluedMap<String, String> params, Collection<String> keys,
                                                   String list) {
        List<Dimension> dimensions = new ArrayList<>();
        for (AwsQueryLists.IndexedMember member : AwsQueryLists.members(keys, list, null)) {
            String name = params.getFirst(member.prefix() + ".Name");
            if (name != null) {
                dimensions.add(new Dimension(name, params.getFirst(member.prefix() + ".Value")));
            }
        }
        return dimensions;
    }

    private Response handleDescribeAlarms(MultivaluedMap<String, String> params, String region) {
        List<String> alarmNames = memberValues(params, params.keySet(), "AlarmNames");
        String childrenOf = params.getFirst("ChildrenOfAlarmName");
        String parentsOf = params.getFirst("ParentsOfAlarmName");
        CloudWatchMetricsService.DescribedAlarms alarms = metricsService.describeAlarms(
                new CloudWatchMetricsService.AlarmFilter(alarmNames, params.getFirst("AlarmNamePrefix"),
                        memberValues(params, params.keySet(), "AlarmTypes"), params.getFirst("StateValue"),
                        params.getFirst("ActionPrefix"), childrenOf, parentsOf),
                Pagination.parseMaxResults(params.getFirst("MaxRecords"), "MaxRecords", "MalformedInput"),
                params.getFirst("NextToken"), region);
        boolean related = childrenOf != null || parentsOf != null;

        XmlBuilder xml = new XmlBuilder().start("MetricAlarms");
        for (MetricAlarm a : alarms.metricAlarms()) {
            if (related) {
                relatedAlarmXml(xml, a, childrenOf != null);
            } else {
                toAlarmXml(xml, a);
            }
        }
        xml.end("MetricAlarms").start("CompositeAlarms");
        for (CompositeAlarm alarm : alarms.compositeAlarms()) {
            if (related) {
                relatedAlarmXml(xml, alarm, childrenOf != null);
            } else {
                xml.start("member");
                describeAlarmFields(xml, alarm);
                xml.elem("AlarmRule", alarm.getAlarmRule()).end("member");
            }
        }
        xml.end("CompositeAlarms").start("LogAlarms").end("LogAlarms");
        if (alarms.nextToken() != null) {
            xml.elem("NextToken", alarms.nextToken());
        }
        return Response.ok(AwsQueryResponse.envelope("DescribeAlarms", null, xml.build())).build();
    }

    private Response handleDescribeAlarmsForMetric(MultivaluedMap<String, String> params, String region) {
        // A Period that is not a number is not a filter, as the JSON handler reads it.
        int period = parseIntParam(params, "Period", -1);
        List<MetricAlarm> alarms = metricsService.describeAlarmsForMetric(
                new CloudWatchMetricsService.MetricAlarmFilter(params.getFirst("Namespace"),
                        params.getFirst("MetricName"), parseDimensionFilters(params), params.getFirst("Statistic"),
                        params.getFirst("ExtendedStatistic"), period < 0 ? null : Integer.valueOf(period),
                        params.getFirst("Unit")), region);
        XmlBuilder xml = new XmlBuilder().start("MetricAlarms");
        for (MetricAlarm alarm : alarms) {
            toAlarmXml(xml, alarm);
        }
        xml.end("MetricAlarms");
        return Response.ok(AwsQueryResponse.envelope("DescribeAlarmsForMetric", null, xml.build())).build();
    }

    /**
     * An alarm as DescribeAlarms lists it for ChildrenOfAlarmName, with only its name, ARN, state value and
     * state update time, or for ParentsOfAlarmName, with only its name and ARN.
     */
    private void relatedAlarmXml(XmlBuilder xml, Alarm a, boolean withState) {
        xml.start("member").elem("AlarmName", a.getAlarmName()).elem("AlarmArn", a.getAlarmArn());
        if (withState) {
            xml.elem("StateValue", a.getStateValue())
                    .elem("StateUpdatedTimestamp", Instant.ofEpochSecond(a.getStateUpdatedTimestamp()).toString());
        }
        xml.end("member");
    }

    private Response handleDeleteAlarms(MultivaluedMap<String, String> params, String region) {
        List<String> alarmNames = memberValues(params, params.keySet(), "AlarmNames");
        metricsService.deleteAlarms(alarmNames, region);
        return Response.ok(AwsQueryResponse.envelopeNoResult("DeleteAlarms", null)).build();
    }

    private Response handleAlarmActions(MultivaluedMap<String, String> params, String region, boolean enabled) {
        List<AwsQueryLists.IndexedMember> members = AwsQueryLists.members(params, "AlarmNames", null);
        List<String> names = new ArrayList<>();
        for (AwsQueryLists.IndexedMember member : members) {
            names.add(params.getFirst(member.prefix()));
        }
        boolean supplied = params.containsKey("AlarmNames") || !members.isEmpty();
        metricsService.setAlarmActionsEnabled(supplied ? names : null, enabled, region);
        String action = enabled ? "EnableAlarmActions" : "DisableAlarmActions";
        return Response.ok(AwsQueryResponse.envelopeNoResult(action, null)).build();
    }

    private Response handleSetAlarmState(MultivaluedMap<String, String> params, String region) {
        String name = params.getFirst("AlarmName");
        String state = params.getFirst("StateValue");
        String reason = params.getFirst("StateReason");
        String reasonData = params.getFirst("StateReasonData");
        metricsService.forceAlarmState(name, state, reason, reasonData, region);
        return Response.ok(AwsQueryResponse.envelopeNoResult("SetAlarmState", null)).build();
    }

    private Response handleDescribeAlarmHistory(MultivaluedMap<String, String> params, String region) {
        PaginatedResult<AlarmHistoryItem> page = metricsService.describeAlarmHistory(params.getFirst("AlarmName"),
                params.getFirst("AlarmContributorId"), memberValues(params, params.keySet(), "AlarmTypes"),
                params.getFirst("HistoryItemType"),
                parseInstant(params.getFirst("StartDate")), parseInstant(params.getFirst("EndDate")),
                Pagination.parseMaxResults(params.getFirst("MaxRecords"), "MalformedInput"),
                params.getFirst("NextToken"), params.getFirst("ScanBy"), region);
        XmlBuilder xml = new XmlBuilder().start("AlarmHistoryItems");
        for (AlarmHistoryItem item : page.items()) {
            xml.start("member")
                    .elem("AlarmName", item.alarmName())
                    .elem("AlarmContributorId", item.alarmContributorId())
                    .elem("AlarmType", item.alarmType())
                    .elem("HistoryData", item.historyData())
                    .elem("HistoryItemType", item.historyItemType())
                    .elem("HistorySummary", item.historySummary())
                    .elem("Timestamp", Instant.ofEpochMilli(item.timestamp()).toString());
            if (item.alarmContributorAttributes() != null) {
                attributesXml(xml, "AlarmContributorAttributes", item.alarmContributorAttributes());
            }
            xml.end("member");
        }
        xml.end("AlarmHistoryItems");
        if (page.nextToken() != null) {
            xml.elem("NextToken", page.nextToken());
        }
        return Response.ok(AwsQueryResponse.envelope("DescribeAlarmHistory", AwsNamespaces.CW, xml.build())).build();
    }

    private Response handleDescribeAlarmContributors(MultivaluedMap<String, String> params, String region) {
        List<AlarmContributor> contributors = metricsService.describeAlarmContributors(params.getFirst("AlarmName"),
                params.getFirst("NextToken"), region);
        XmlBuilder xml = new XmlBuilder().start("AlarmContributors");
        for (AlarmContributor contributor : contributors) {
            xml.start("member").elem("ContributorId", contributor.id());
            attributesXml(xml, "ContributorAttributes", contributor.attributes());
            // Required, and PromQL alarms give their contributors no reason, as their notifications carry none.
            xml.elem("StateReason", "")
                    .elem("StateTransitionedTimestamp", Instant.ofEpochMilli(contributor.transitionedAt()).toString())
                    .end("member");
        }
        xml.end("AlarmContributors");
        return Response.ok(AwsQueryResponse.envelope("DescribeAlarmContributors", AwsNamespaces.CW, xml.build()))
                .build();
    }

    /**
     * A contributor's attributes, a map, as the Query protocol writes one: an entry of a key and a value each. They are
     * the labels of the series an alarm's query returned, which may carry what XML cannot, so they are cleaned.
     */
    private static void attributesXml(XmlBuilder xml, String element, Map<String, String> attributes) {
        xml.start(element);
        attributes.forEach((key, value) -> xml.start("entry").elem("key", XmlBuilder.cleaned(key))
                .elem("value", XmlBuilder.cleaned(value)).end("entry"));
        xml.end(element);
    }

    private Response handleListTagsForResource(MultivaluedMap<String, String> params, String region) {
        String arn = params.getFirst("ResourceARN");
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
        XmlBuilder xml = new XmlBuilder().start("Tags");
        tags.forEach((k, v) -> xml.start("member").elem("Key", k).elem("Value", v).end("member"));
        xml.end("Tags");
        return Response.ok(AwsQueryResponse.envelope("ListTagsForResource", null, xml.build())).build();
    }

    private Response handleTagResource(MultivaluedMap<String, String> params, String region) {
        String arn = params.getFirst("ResourceARN");
        Map<String, String> tags = parseTags(params);
        if (CloudWatchDashboardsService.isDashboardArn(arn)) {
            dashboardsService.tagResource(arn, tags, region);
        } else if (CloudWatchMetricStreamsService.isMetricStreamArn(arn)) {
            metricStreamsService.tagResource(arn, tags, region);
        } else if (InsightRuleService.isInsightRuleArn(arn)) {
            insightRules.tagResource(arn, tags, region);
        } else {
            metricsService.tagResource(arn, tags, region);
        }
        // TagResourceOutput is an empty structure with a declared resultWrapper, so the
        // wrapper element must be present. The AWS Go SDK v2 unmarshaler, behind the
        // Terraform AWS provider, fails on a response without it.
        return Response.ok(AwsQueryResponse.envelopeEmptyResult("TagResource", null)).build();
    }

    private Response handleUntagResource(MultivaluedMap<String, String> params, String region) {
        String arn = params.getFirst("ResourceARN");
        List<String> keys = memberValues(params, params.keySet(), "TagKeys");
        if (CloudWatchDashboardsService.isDashboardArn(arn)) {
            dashboardsService.untagResource(arn, keys, region);
        } else if (CloudWatchMetricStreamsService.isMetricStreamArn(arn)) {
            metricStreamsService.untagResource(arn, keys, region);
        } else if (InsightRuleService.isInsightRuleArn(arn)) {
            insightRules.untagResource(arn, keys, region);
        } else {
            metricsService.untagResource(arn, keys, region);
        }
        return Response.ok(AwsQueryResponse.envelopeEmptyResult("UntagResource", null)).build();
    }

    // ──────────────────────────── Dashboards ────────────────────────────

    private Response handlePutDashboard(MultivaluedMap<String, String> params, String region) {
        Map<String, String> tags = parseTags(params);
        dashboardsService.putDashboard(params.getFirst("DashboardName"),
                params.getFirst("DashboardBody"), tags, region);
        // DashboardValidationMessages is optional on the response shape, but AWS always
        // sends the list. It stays empty: the body is stored opaquely, so nothing here
        // inspects it and no validation warning can be produced.
        String xml = new XmlBuilder()
                .start("DashboardValidationMessages").end("DashboardValidationMessages")
                .build();
        return Response.ok(AwsQueryResponse.envelope("PutDashboard", null, xml)).build();
    }

    private Response handleGetDashboard(MultivaluedMap<String, String> params, String region) {
        Dashboard dashboard = dashboardsService.getDashboard(params.getFirst("DashboardName"), region);
        String xml = new XmlBuilder()
                .elem("DashboardArn", dashboard.getDashboardArn())
                .elem("DashboardName", dashboard.getDashboardName())
                .elem("DashboardBody", dashboard.getDashboardBody())
                .build();
        return Response.ok(AwsQueryResponse.envelope("GetDashboard", null, xml)).build();
    }

    private Response handleListDashboards(MultivaluedMap<String, String> params, String region) {
        PaginatedResult<Dashboard> page = dashboardsService.listDashboardsPage(
                params.getFirst("DashboardNamePrefix"), params.getFirst("NextToken"), region);

        DateTimeFormatter fmt = DateTimeFormatter.ISO_INSTANT;
        XmlBuilder xml = new XmlBuilder().start("DashboardEntries");
        for (Dashboard d : page.items()) {
            xml.start("member")
                    .elem("DashboardName", d.getDashboardName())
                    .elem("DashboardArn", d.getDashboardArn())
                    .elem("LastModified", fmt.format(Instant.ofEpochSecond(d.getLastModified())))
                    .elem("Size", d.getSize())
                    .end("member");
        }
        xml.end("DashboardEntries");
        if (page.nextToken() != null) {
            xml.elem("NextToken", page.nextToken());
        }
        return Response.ok(AwsQueryResponse.envelope("ListDashboards", null, xml.build())).build();
    }

    private Response handleDeleteDashboards(MultivaluedMap<String, String> params, String region) {
        List<String> names = memberValues(params, params.keySet(), "DashboardNames");
        dashboardsService.deleteDashboards(names, region);
        return Response.ok(AwsQueryResponse.envelopeEmptyResult("DeleteDashboards", null)).build();
    }

    // ──────────────────────────── Metric Streams ────────────────────────────

    private Response handlePutMetricStream(MultivaluedMap<String, String> params, String region) {
        MetricStream stream = new MetricStream();
        stream.setName(params.getFirst("Name"));
        stream.setFirehoseArn(params.getFirst("FirehoseArn"));
        stream.setRoleArn(params.getFirst("RoleArn"));
        stream.setOutputFormat(params.getFirst("OutputFormat"));
        stream.setIncludeLinkedAccountsMetrics(
                Boolean.parseBoolean(params.getFirst("IncludeLinkedAccountsMetrics")));
        stream.setIncludeFilters(parseStreamFilters(params, "IncludeFilters"));
        stream.setExcludeFilters(parseStreamFilters(params, "ExcludeFilters"));
        stream.setStatisticsConfigurations(parseStatisticsConfigurations(params));
        stream.setTags(parseTags(params));

        MetricStream stored = metricStreamsService.putMetricStream(stream, region);
        String xml = new XmlBuilder().elem("Arn", stored.getArn()).build();
        return Response.ok(AwsQueryResponse.envelope("PutMetricStream", null, xml)).build();
    }

    private Response handleGetMetricStream(MultivaluedMap<String, String> params, String region) {
        MetricStream stream = metricStreamsService.getMetricStream(params.getFirst("Name"), region);
        DateTimeFormatter fmt = DateTimeFormatter.ISO_INSTANT;
        XmlBuilder xml = new XmlBuilder()
                .elem("Arn", stream.getArn())
                .elem("Name", stream.getName())
                .elem("FirehoseArn", stream.getFirehoseArn())
                .elem("RoleArn", stream.getRoleArn())
                .elem("State", stream.getState())
                .elem("OutputFormat", stream.getOutputFormat())
                .elem("CreationDate", fmt.format(Instant.ofEpochSecond(stream.getCreationDate())))
                .elem("LastUpdateDate", fmt.format(Instant.ofEpochSecond(stream.getLastUpdateDate())))
                .elem("IncludeLinkedAccountsMetrics", stream.isIncludeLinkedAccountsMetrics());
        appendStreamFilters(xml, "IncludeFilters", stream.getIncludeFilters());
        appendStreamFilters(xml, "ExcludeFilters", stream.getExcludeFilters());
        appendStatisticsConfigurations(xml, stream.getStatisticsConfigurations());
        return Response.ok(AwsQueryResponse.envelope("GetMetricStream", null, xml.build())).build();
    }

    private Response handleListMetricStreams(MultivaluedMap<String, String> params, String region) {
        PaginatedResult<MetricStream> page = metricStreamsService.listMetricStreams(
                Pagination.parseMaxResults(params.getFirst("MaxResults"), "InvalidParameterValue"),
                params.getFirst("NextToken"), region);
        DateTimeFormatter fmt = DateTimeFormatter.ISO_INSTANT;
        XmlBuilder xml = new XmlBuilder().start("Entries");
        for (MetricStream stream : page.items()) {
            xml.start("member")
                    .elem("Arn", stream.getArn())
                    .elem("Name", stream.getName())
                    .elem("FirehoseArn", stream.getFirehoseArn())
                    .elem("State", stream.getState())
                    .elem("OutputFormat", stream.getOutputFormat())
                    .elem("CreationDate", fmt.format(Instant.ofEpochSecond(stream.getCreationDate())))
                    .elem("LastUpdateDate", fmt.format(Instant.ofEpochSecond(stream.getLastUpdateDate())))
                    .end("member");
        }
        xml.end("Entries");
        if (page.nextToken() != null) {
            xml.elem("NextToken", page.nextToken());
        }
        return Response.ok(AwsQueryResponse.envelope("ListMetricStreams", null, xml.build())).build();
    }

    private Response handleDeleteMetricStream(MultivaluedMap<String, String> params, String region) {
        metricStreamsService.deleteMetricStream(params.getFirst("Name"), region);
        return Response.ok(AwsQueryResponse.envelopeEmptyResult("DeleteMetricStream", null)).build();
    }

    private Response handleStartMetricStreams(MultivaluedMap<String, String> params, String region) {
        metricStreamsService.startMetricStreams(parseNames(params), region);
        return Response.ok(AwsQueryResponse.envelopeEmptyResult("StartMetricStreams", null)).build();
    }

    private Response handleStopMetricStreams(MultivaluedMap<String, String> params, String region) {
        metricStreamsService.stopMetricStreams(parseNames(params), region);
        return Response.ok(AwsQueryResponse.envelopeEmptyResult("StopMetricStreams", null)).build();
    }

    private Response handleGetOTelEnrichment(String region) {
        // A stopped enrichment answers its status alone: AWS omits the rest while it is stopped.
        XmlBuilder xml = otelEnrichment.get(region)
                .map(running -> otelEnrichmentXml(new XmlBuilder().elem("Status", "Running"), running))
                .orElseGet(() -> new XmlBuilder().elem("Status", "Stopped"));
        return Response.ok(AwsQueryResponse.envelope("GetOTelEnrichment", AwsNamespaces.CW, xml.build())).build();
    }

    private Response handleStartOTelEnrichment(MultivaluedMap<String, String> params, String region) {
        OTelEnrichment started = otelEnrichment.start(region, parseStreamFilters(params, "IncludeFilters"),
                parseStreamFilters(params, "ExcludeFilters"), optionalBoolean(params, "EnableTagEnrichment"));
        return Response.ok(AwsQueryResponse.envelope("StartOTelEnrichment", AwsNamespaces.CW,
                otelEnrichmentXml(new XmlBuilder(), started).build())).build();
    }

    private Response handleUpdateOTelEnrichment(MultivaluedMap<String, String> params, String region) {
        OTelEnrichment updated = otelEnrichment.update(region, parseStreamFilters(params, "IncludeFilters"),
                parseStreamFilters(params, "ExcludeFilters"), optionalBoolean(params, "EnableTagEnrichment"));
        return Response.ok(AwsQueryResponse.envelope("UpdateOTelEnrichment", AwsNamespaces.CW,
                otelEnrichmentXml(new XmlBuilder(), updated).build())).build();
    }

    private Response handleStopOTelEnrichment(String region) {
        otelEnrichment.stop(region);
        return Response.ok(AwsQueryResponse.envelopeEmptyResult("StopOTelEnrichment", AwsNamespaces.CW)).build();
    }

    private Response handleDeleteResourceMetricsConfiguration(MultivaluedMap<String, String> params, String region) {
        resourceMetrics.delete(region, params.getFirst("ResourceArn"));
        return Response.ok(AwsQueryResponse.envelopeEmptyResult("DeleteResourceMetricsConfiguration",
                AwsNamespaces.CW)).build();
    }

    /**
     * The selections a request carries, null when it leaves them out: "all available detailed metrics". Every index is
     * read, gaps included, as Query lists are read elsewhere. A list sent empty, {@code MetricSelections=}, is an empty
     * list, and so is a selection's {@code IncludeMetrics=}; a selection without {@code IncludeMetrics} has none.
     */
    private static List<ResourceMetricSelection> metricSelections(MultivaluedMap<String, String> params) {
        List<AwsQueryLists.IndexedMember> members = AwsQueryLists.members(params, "MetricSelections", null);
        if (members.isEmpty() && !params.containsKey("MetricSelections")) {
            return null;
        }
        List<ResourceMetricSelection> selections = new ArrayList<>();
        for (AwsQueryLists.IndexedMember member : members) {
            String includeMetrics = member.prefix() + ".IncludeMetrics";
            List<AwsQueryLists.IndexedMember> names = AwsQueryLists.members(params, includeMetrics, null);
            selections.add(new ResourceMetricSelection(names.isEmpty() && !params.containsKey(includeMetrics) ? null
                    : names.stream().map(name -> params.getFirst(name.prefix())).toList()));
        }
        return selections;
    }

    /** A configuration in the model's member order, its selections left out when it names none. */
    private static Response resourceMetricsConfigurationResponse(String action,
                                                                 ResourceMetricsConfiguration configuration) {
        XmlBuilder xml = new XmlBuilder().start("ResourceMetricsConfiguration")
                .elem("ResourceArn", XmlBuilder.cleaned(configuration.resourceArn()))
                .elem("CreatedAt", DateTimeFormatter.ISO_INSTANT.format(configuration.createdAt()))
                .elem("UpdatedAt", DateTimeFormatter.ISO_INSTANT.format(configuration.updatedAt()));
        if (configuration.metricSelections() != null) {
            xml.start("MetricSelections");
            for (ResourceMetricSelection selection : configuration.metricSelections()) {
                xml.start("member").start("IncludeMetrics");
                selection.includeMetrics().forEach(name -> xml.elem("member", XmlBuilder.cleaned(name)));
                xml.end("IncludeMetrics").end("member");
            }
            xml.end("MetricSelections");
        }
        xml.end("ResourceMetricsConfiguration");
        return Response.ok(AwsQueryResponse.envelope(action, AwsNamespaces.CW, xml.build())).build();
    }

    /** The members a running enrichment answers with, an empty filter list being left out as AWS omits it. */
    private XmlBuilder otelEnrichmentXml(XmlBuilder xml, OTelEnrichment enrichment) {
        appendStreamFilters(xml, "IncludeFilters", enrichment.includeFilters());
        appendStreamFilters(xml, "ExcludeFilters", enrichment.excludeFilters());
        return xml.elem("CreatedAt", DateTimeFormatter.ISO_INSTANT.format(enrichment.createdAt()))
                .elem("UpdatedAt", DateTimeFormatter.ISO_INSTANT.format(enrichment.updatedAt()))
                .elem("EnableTagEnrichment", enrichment.enableTagEnrichment());
    }

    private static Boolean optionalBoolean(MultivaluedMap<String, String> params, String member) {
        String value = params.getFirst(member);
        return value == null ? null : Boolean.parseBoolean(value);
    }

    /** Null when Names is absent, so the service can refuse it while accepting an empty list. */
    private List<String> parseNames(MultivaluedMap<String, String> params) {
        List<String> names = memberValues(params, params.keySet(), "Names");
        return names.isEmpty() && !params.containsKey("Names") ? null : names;
    }

    /**
     * The filters of a metric stream or of OTel enrichment. A character in a name that XML 1.0 cannot carry, which
     * nothing refuses, is written as U+FFFD so the response stays well-formed.
     */
    private void appendStreamFilters(XmlBuilder xml, String element, List<MetricStreamFilter> filters) {
        if (filters.isEmpty()) {
            return;
        }
        xml.start(element);
        for (MetricStreamFilter filter : filters) {
            xml.start("member").elem("Namespace", XmlBuilder.cleaned(filter.getNamespace()));
            if (!filter.getMetricNames().isEmpty()) {
                xml.start("MetricNames");
                for (String metricName : filter.getMetricNames()) {
                    xml.elem("member", XmlBuilder.cleaned(metricName));
                }
                xml.end("MetricNames");
            }
            xml.end("member");
        }
        xml.end(element);
    }

    private void appendStatisticsConfigurations(XmlBuilder xml,
                                                List<MetricStreamStatisticsConfiguration> configurations) {
        if (configurations.isEmpty()) {
            return;
        }
        xml.start("StatisticsConfigurations");
        for (MetricStreamStatisticsConfiguration configuration : configurations) {
            xml.start("member").start("IncludeMetrics");
            for (MetricStreamStatisticsConfiguration.IncludeMetric metric : configuration.getIncludeMetrics()) {
                xml.start("member")
                        .elem("Namespace", metric.namespace())
                        .elem("MetricName", metric.metricName())
                        .end("member");
            }
            xml.end("IncludeMetrics").start("AdditionalStatistics");
            for (String stat : configuration.getAdditionalStatistics()) {
                xml.elem("member", stat);
            }
            xml.end("AdditionalStatistics").end("member");
        }
        xml.end("StatisticsConfigurations");
    }

    /**
     * The filters a list carries: every member carrying a namespace or a metric name, whatever its index. A member
     * naming metrics without a namespace is a filter all the same, its namespace null, so the operation refuses it
     * rather than the list reading as empty.
     */
    private List<MetricStreamFilter> parseStreamFilters(MultivaluedMap<String, String> params, String prefix) {
        List<MetricStreamFilter> filters = new ArrayList<>();
        for (Map.Entry<String, List<String>> filter : AwsQueryLists.keysByMember(params.keySet(), prefix).entrySet()) {
            String base = filter.getKey();
            String namespace = params.getFirst(base + ".Namespace");
            List<String> metricNames = memberValues(params, filter.getValue(), base + ".MetricNames");
            if (namespace != null || !metricNames.isEmpty()) {
                filters.add(new MetricStreamFilter(namespace, metricNames));
            }
        }
        return filters;
    }

    private List<MetricStreamStatisticsConfiguration> parseStatisticsConfigurations(
            MultivaluedMap<String, String> params) {
        List<MetricStreamStatisticsConfiguration> configurations = new ArrayList<>();
        for (Map.Entry<String, List<String>> member
                : AwsQueryLists.keysByMember(params.keySet(), "StatisticsConfigurations").entrySet()) {
            String base = member.getKey();
            List<MetricStreamStatisticsConfiguration.IncludeMetric> includeMetrics = new ArrayList<>();
            for (AwsQueryLists.IndexedMember include
                    : AwsQueryLists.members(member.getValue(), base + ".IncludeMetrics", null)) {
                String namespace = params.getFirst(include.prefix() + ".Namespace");
                if (namespace != null) {
                    includeMetrics.add(new MetricStreamStatisticsConfiguration.IncludeMetric(namespace,
                            params.getFirst(include.prefix() + ".MetricName")));
                }
            }
            List<String> additionalStatistics = memberValues(params, member.getValue(),
                    base + ".AdditionalStatistics");
            if (includeMetrics.isEmpty() && additionalStatistics.isEmpty()) {
                continue;
            }
            MetricStreamStatisticsConfiguration configuration = new MetricStreamStatisticsConfiguration();
            configuration.setIncludeMetrics(includeMetrics);
            configuration.setAdditionalStatistics(additionalStatistics);
            configurations.add(configuration);
        }
        return configurations;
    }

    // ──────────────────────────── Parsing Helpers ────────────────────────────

    private List<MetricDatum> parseMetricData(MultivaluedMap<String, String> params) {
        Map<String, Set<AwsQueryLists.IndexedMember>> membersByList = new HashMap<>();
        Map<String, Map<String, List<String>>> fieldsByDatum = new HashMap<>();
        Set<String> statisticPrefixes = new HashSet<>();
        Set<AwsQueryLists.IndexedMember> entityMembers = new HashSet<>();
        for (String key : params.keySet()) {
            Matcher member = METRIC_DATA_MEMBER.matcher(key);
            if (member.lookingAt()) {
                String prefix = member.group();
                membersByList.computeIfAbsent(member.group(1), ignored -> new HashSet<>())
                        .add(indexedMember(prefix, member.group(2)));
                fieldsByDatum.computeIfAbsent(prefix, ignored -> new HashMap<>()).put(key, params.get(key));
                if (key.startsWith(prefix + "StatisticValues.")) {
                    statisticPrefixes.add(prefix);
                }
            }
            Matcher matcher = ENTITY_METRIC_DATA_MEMBER.matcher(key);
            if (matcher.lookingAt()) {
                entityMembers.add(indexedMember(matcher.group(), matcher.group(1)));
            }
        }
        Map<String, Integer> datumCountByEntity = new HashMap<>();
        for (AwsQueryLists.IndexedMember entity : inIndexOrder(entityMembers)) {
            datumCountByEntity.put(entity.prefix(),
                    byPosition(membersByList.get(entity.prefix() + ".MetricData")).size());
        }
        List<AwsQueryLists.IndexedMember> entities = AwsQueryLists.byPosition(inIndexOrder(entityMembers));
        int topLevelCount = byPosition(membersByList.get("MetricData")).size();
        SortedMap<Integer, Integer> entityDatums = new TreeMap<>();
        for (int index = 1; index <= entities.size(); index++) {
            AwsQueryLists.IndexedMember entity = entities.get(index - 1);
            int datumCount = entity == null ? 0 : datumCountByEntity.get(entity.prefix());
            entityDatums.put(index, datumCount);
            if (datumCount == 0) {
                break;
            }
        }
        PutMetricDataChecks.check(topLevelCount, entityDatums, params.getFirst("StrictEntityValidation") != null,
                params.getFirst("Namespace"));
        List<MetricDatum> datums = parseMetricData(params, "MetricData", topLevelCount,
                fieldsByDatum, statisticPrefixes);
        for (int index = 1; index <= entities.size(); index++) {
            String listPrefix = "EntityMetricData.member." + index + ".MetricData";
            datums.addAll(parseMetricData(params, listPrefix, entityDatums.get(index),
                    fieldsByDatum, statisticPrefixes));
        }
        LOG.debugv("Query PutMetricData parsed {0} datums", datums.size());
        return datums;
    }

    private static AwsQueryLists.IndexedMember indexedMember(String prefixWithDot, String index) {
        return new AwsQueryLists.IndexedMember(prefixWithDot.substring(0, prefixWithDot.length() - 1), index);
    }

    private static List<AwsQueryLists.IndexedMember> inIndexOrder(Set<AwsQueryLists.IndexedMember> members) {
        return members.stream()
                .sorted(Comparator.comparingInt(member -> AwsQueryLists.memberIndex(member.prefix())))
                .toList();
    }

    private static List<AwsQueryLists.IndexedMember> byPosition(Set<AwsQueryLists.IndexedMember> members) {
        return members == null ? List.of() : AwsQueryLists.byPosition(inIndexOrder(members));
    }

    private List<MetricDatum> parseMetricData(MultivaluedMap<String, String> params, String listPrefix,
                                             int lastIndex,
                                             Map<String, Map<String, List<String>>> fieldsByDatum,
                                             Set<String> statisticPrefixes) {
        List<MetricDatum> datums = new ArrayList<>();
        for (int i = 1; i <= lastIndex; i++) {
            String memberPrefix = listPrefix + ".member." + i + ".";
            String metricName = params.getFirst(memberPrefix + "MetricName");
            if (metricName == null || metricName.isEmpty()) {
                throw CloudWatchMetricsException.missingParameter(memberPrefix + "MetricName");
            }
            MetricDatum datum = new MetricDatum();
            datum.setMetricName(metricName);
            datum.setUnit(params.getFirst(listPrefix + ".member." + i + ".Unit"));

            String valueStr = params.getFirst(listPrefix + ".member." + i + ".Value");
            if (valueStr != null) {
                datum.setValue(MetricNumberValidation.parse(valueStr, memberPrefix + "Value"));
            }

            String tsStr = params.getFirst(listPrefix + ".member." + i + ".Timestamp");
            if (tsStr != null) {
                Instant ts = parseInstant(tsStr);
                datum.setTimestamp(ts != null ? ts.getEpochSecond() : 0);
            }

            // StatisticValues
            String statsPrefix = memberPrefix + "StatisticValues.";
            if (statisticPrefixes.contains(memberPrefix)) {
                if (valueStr != null) {
                    throw CloudWatchMetricsException.valueWithStatisticValues(listPrefix + ".member." + i);
                }
                datum.setSampleCount(MetricNumberValidation.parse(params.getFirst(statsPrefix + "SampleCount"), statsPrefix + "SampleCount"));
                datum.setSum(MetricNumberValidation.parse(params.getFirst(statsPrefix + "Sum"), statsPrefix + "Sum"));
                datum.setMinimum(MetricNumberValidation.parse(params.getFirst(statsPrefix + "Minimum"), statsPrefix + "Minimum"));
                datum.setMaximum(MetricNumberValidation.parse(params.getFirst(statsPrefix + "Maximum"), statsPrefix + "Maximum"));
            }

            // The datum's own keys, so a batch of many datums is not read again for each one's dimensions.
            datum.setDimensions(parseDimensions(params, fieldsByDatum.get(memberPrefix).keySet(),
                    memberPrefix + "Dimensions"));

            datums.addAll(MetricValues.fromQuery(fieldsByDatum.get(memberPrefix), memberPrefix, datum));
        }
        return datums;
    }

    private List<Dimension> parseDimensionFilters(MultivaluedMap<String, String> params) {
        return parseDimensions(params, params.keySet(), "Dimensions");
    }

    private MetricAlarm parseAlarm(MultivaluedMap<String, String> params) {
        MetricAlarm a = new MetricAlarm();
        parseAlarmFields(params, a);
        a.setMetricName(params.getFirst("MetricName"));
        a.setNamespace(params.getFirst("Namespace"));
        a.setStatistic(params.getFirst("Statistic"));
        a.setExtendedStatistic(params.getFirst("ExtendedStatistic"));
        a.setMetrics(parseAlarmMetricQueries(params));
        a.setPeriod(a.getMetrics().isEmpty() ? parseIntParam(params, "Period", 60) : null);
        a.setUnit(params.getFirst("Unit"));
        a.setEvaluationPeriods(parseIntParam(params, "EvaluationPeriods", 1));
        String datapointsToAlarm = params.getFirst("DatapointsToAlarm");
        a.setDatapointsToAlarm(datapointsToAlarm == null || datapointsToAlarm.isBlank()
                ? null : Integer.parseInt(datapointsToAlarm));
        a.setThreshold(parseDouble(params.getFirst("Threshold"), 0));
        a.setComparisonOperator(params.getFirst("ComparisonOperator"));
        a.setTreatMissingData(params.getFirst("TreatMissingData"));
        a.setEvaluateLowSampleCountPercentile(params.getFirst("EvaluateLowSampleCountPercentile"));

        a.setDimensions(parseDimensionFilters(params));

        return a;
    }

    private void parseAlarmFields(MultivaluedMap<String, String> params, Alarm alarm) {
        alarm.setAlarmName(params.getFirst("AlarmName"));
        alarm.setAlarmDescription(params.getFirst("AlarmDescription"));
        String actionsEnabled = params.getFirst("ActionsEnabled");
        alarm.setActionsEnabled(actionsEnabled == null || Boolean.parseBoolean(actionsEnabled));
        alarm.setAlarmActions(memberValues(params, params.keySet(), "AlarmActions"));
        alarm.setOkActions(memberValues(params, params.keySet(), "OKActions"));
        alarm.setInsufficientDataActions(memberValues(params, params.keySet(), "InsufficientDataActions"));
        alarm.setTags(parseTags(params));
    }

    private List<AlarmMetricDataQuery> parseAlarmMetricQueries(MultivaluedMap<String, String> params) {
        List<AlarmMetricDataQuery> queries = new ArrayList<>();
        for (Map.Entry<String, List<String>> query
                : AwsQueryLists.keysByMember(params.keySet(), "Metrics").entrySet()) {
            String prefix = query.getKey();
            String id = params.getFirst(prefix + ".Id");
            if (id == null) {
                continue;
            }
            AlarmMetricDataQuery.MetricStat metricStat = null;
            String metricPrefix = prefix + ".MetricStat.Metric";
            if (params.getFirst(metricPrefix + ".Namespace") != null) {
                List<AlarmMetricDataQuery.MetricDimension> dimensions = null;
                for (AwsQueryLists.IndexedMember dimension
                        : AwsQueryLists.members(query.getValue(), metricPrefix + ".Dimensions", null)) {
                    String dimensionPrefix = dimension.prefix();
                    String name = params.getFirst(dimensionPrefix + ".Name");
                    if (name == null) {
                        continue;
                    }
                    if (dimensions == null) {
                        dimensions = new ArrayList<>();
                    }
                    dimensions.add(new AlarmMetricDataQuery.MetricDimension(
                            name, params.getFirst(dimensionPrefix + ".Value")));
                }
                AlarmMetricDataQuery.Metric metric = new AlarmMetricDataQuery.Metric(
                        params.getFirst(metricPrefix + ".Namespace"),
                        params.getFirst(metricPrefix + ".MetricName"), dimensions);
                metricStat = new AlarmMetricDataQuery.MetricStat(metric,
                        optionalInteger(params.getFirst(prefix + ".MetricStat.Period")),
                        params.getFirst(prefix + ".MetricStat.Stat"), params.getFirst(prefix + ".MetricStat.Unit"));
            }
            String returnData = params.getFirst(prefix + ".ReturnData");
            queries.add(new AlarmMetricDataQuery(id, params.getFirst(prefix + ".Expression"),
                    params.getFirst(prefix + ".Label"), returnData == null ? null : Boolean.valueOf(returnData),
                    optionalInteger(params.getFirst(prefix + ".Period")),
                    params.getFirst(prefix + ".AccountId"), metricStat));
        }
        return queries;
    }

    private static Integer optionalInteger(String value) {
        return value == null ? null : Integer.valueOf(value);
    }

    private void toAlarmXml(XmlBuilder xml, MetricAlarm a) {
        xml.start("member");
        describeAlarmFields(xml, a);
        AlarmPromQlCriteria promQl = a.promQlCriteria();
        if (promQl != null) {
            // A PromQL alarm as AWS echoes it: its criteria and interval, without the members of an alarm on a metric.
            xml.start("EvaluationCriteria").start("PromQLCriteria").elem("Query", XmlBuilder.cleaned(promQl.query()));
            if (promQl.pendingPeriod() != null) {
                xml.elem("PendingPeriod", promQl.pendingPeriod());
            }
            if (promQl.recoveryPeriod() != null) {
                xml.elem("RecoveryPeriod", promQl.recoveryPeriod());
            }
            xml.end("PromQLCriteria").end("EvaluationCriteria")
                    .elem("EvaluationInterval", a.getEvaluationInterval())
                    .elem("TreatMissingData", a.getTreatMissingData())
                    .elem("EvaluationState", a.getEvaluationState())
                    .end("member");
            return;
        }
        if (!a.getMetrics().isEmpty()) {
            toAlarmMetricsXml(xml, a.getMetrics());
        } else {
            xml.start("Dimensions");
            for (Dimension d : a.getDimensions()) {
                xml.start("member").elem("Name", d.name()).elem("Value", d.value()).end("member");
            }
            xml.end("Dimensions")
                    .elem("MetricName", a.getMetricName())
                    .elem("Namespace", a.getNamespace())
                    .elem("Statistic", a.getStatistic())
                    .elem("ExtendedStatistic", a.getExtendedStatistic())
                    .elem("Period", a.getPeriod() == null ? null : a.getPeriod().toString())
                    .elem("Unit", a.getUnit());
        }

        xml.elem("EvaluationPeriods", String.valueOf(a.getEvaluationPeriods()))
                .elem("Threshold", String.valueOf(a.getThreshold()))
                .elem("ComparisonOperator", a.getComparisonOperator())
                .elem("TreatMissingData", a.getTreatMissingData())
                .elem("EvaluateLowSampleCountPercentile", a.getEvaluateLowSampleCountPercentile());
        // Only an alarm the caller gave an M for carries the member, matching what AWS returns.
        if (a.getDatapointsToAlarm() != null) {
            xml.elem("DatapointsToAlarm", String.valueOf(a.getDatapointsToAlarm()));
        }

        xml.end("member");
    }

    private void describeAlarmFields(XmlBuilder xml, Alarm a) {
        xml.elem("AlarmName", a.getAlarmName())
                .elem("AlarmArn", a.getAlarmArn())
                .elem("AlarmDescription", a.getAlarmDescription());
        xml.start("AlarmActions");
        a.getAlarmActions().forEach(act -> xml.elem("member", act));
        xml.end("AlarmActions")
                .elem("AlarmConfigurationUpdatedTimestamp", Instant.ofEpochSecond(a.getAlarmConfigurationUpdatedTimestamp()).toString())
                .elem("ActionsEnabled", String.valueOf(a.isActionsEnabled()));

        xml.start("OKActions");
        a.getOkActions().forEach(act -> xml.elem("member", act));
        xml.end("OKActions");
        xml.start("InsufficientDataActions");
        a.getInsufficientDataActions().forEach(act -> xml.elem("member", act));
        xml.end("InsufficientDataActions");
        xml.elem("StateValue", a.getStateValue())
                .elem("StateReason", a.getStateReason())
                .elem("StateReasonData", a.getStateReasonData())
                .elem("StateUpdatedTimestamp", Instant.ofEpochSecond(a.getStateUpdatedTimestamp()).toString())
                .elem("StateTransitionedTimestamp", Instant.ofEpochSecond(a.lastTransitionTimestamp()).toString());
    }

    private void toAlarmMetricsXml(XmlBuilder xml, List<AlarmMetricDataQuery> metrics) {
        xml.start("Metrics");
        for (AlarmMetricDataQuery query : metrics) {
            xml.start("member").elem("Id", query.id()).elem("Expression", query.expression())
                    .elem("Label", query.label()).elem("AccountId", query.accountId())
                    .elem("Period", query.period() == null ? null : query.period().toString())
                    .elem("ReturnData", query.returnData() == null ? null : query.returnData().toString());
            AlarmMetricDataQuery.MetricStat stat = query.metricStat();
            if (stat != null) {
                xml.start("MetricStat");
                AlarmMetricDataQuery.Metric metric = stat.metric();
                if (metric != null) {
                    xml.start("Metric").elem("Namespace", metric.namespace()).elem("MetricName", metric.metricName());
                    if (metric.dimensions() != null) {
                        xml.start("Dimensions");
                        for (AlarmMetricDataQuery.MetricDimension dimension : metric.dimensions()) {
                            xml.start("member").elem("Name", dimension.name()).elem("Value", dimension.value())
                                    .end("member");
                        }
                        xml.end("Dimensions");
                    }
                    xml.end("Metric");
                }
                xml.elem("Period", stat.period() == null ? null : stat.period().toString())
                        .elem("Stat", stat.stat()).elem("Unit", stat.unit()).end("MetricStat");
            }
            xml.end("member");
        }
        xml.end("Metrics");
    }

    private Response handleGetInsightRuleReport(MultivaluedMap<String, String> params, String region) {
        InsightRuleReportService.Report report = insightRuleReports.report(new InsightRuleReportService.ReportRequest(
                params.getFirst("RuleName"), reportTime(params, "StartTime"), reportTime(params, "EndTime"),
                parseInteger(params, "Period", "Period", 1, Integer.MAX_VALUE),
                parseInteger(params, "MaxContributorCount", "MaxContributorCount", 1, 100),
                memberValues(params, params.keySet(), "Metrics"), params.getFirst("OrderBy")), region);
        XmlBuilder xml = new XmlBuilder().start("KeyLabels");
        report.keyLabels().forEach(label -> xml.elem("member", label));
        xml.end("KeyLabels")
                .elem("AggregationStatistic", report.aggregationStatistic())
                .elem("AggregateValue", String.valueOf(report.aggregateValue()))
                .elem("ApproximateUniqueCount", String.valueOf(report.uniqueCount()))
                .start("Contributors");
        for (InsightRuleReportService.Contributor contributor : report.contributors()) {
            xml.start("member").start("Keys");
            contributor.keys().forEach(key -> xml.elem("member", XmlBuilder.cleaned(key)));
            xml.end("Keys")
                    .elem("ApproximateAggregateValue", String.valueOf(contributor.value()))
                    .start("Datapoints");
            contributor.datapoints().forEach((timestamp, value) -> xml.start("member")
                    .elem("Timestamp", timestamp.toString())
                    .elem("ApproximateValue", String.valueOf(value)).end("member"));
            xml.end("Datapoints").end("member");
        }
        xml.end("Contributors");
        if (report.metricDatapoints() != null) {
            xml.start("MetricDatapoints");
            for (InsightRuleReportService.MetricDatapoint datapoint : report.metricDatapoints()) {
                xml.start("member").elem("Timestamp", datapoint.timestamp().toString());
                datapoint.statistics().forEach((statistic, value) -> xml.elem(statistic, String.valueOf(value)));
                xml.end("member");
            }
            xml.end("MetricDatapoints");
        }
        return Response.ok(AwsQueryResponse.envelope("GetInsightRuleReport", AwsNamespaces.CW, xml.build())).build();
    }

    /** A time of GetInsightRuleReport, which its reference also shows without a zone: 2019-07-01T23:59:59. */
    private Instant reportTime(MultivaluedMap<String, String> params, String name) {
        String value = params.getFirst(name);
        Instant time = parseInstant(value);
        if (time != null || value == null || value.isBlank()) {
            return time;
        }
        try {
            return LocalDateTime.parse(value).toInstant(ZoneOffset.UTC);
        } catch (DateTimeParseException ignored) {
            // As in the other operations, a time that cannot be read counts as missing.
            return null;
        }
    }

    private Instant parseInstant(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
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

    private int parseIntParam(MultivaluedMap<String, String> params, String name, int defaultValue) {
        String value = params.getFirst(name);
        if (value == null) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    /**
     * The integer {@code key} holds, of any size, or none if absent or empty; a value that is no integer is an
     * InvalidParameterValue, as in PutMetricData, naming the member and its range.
     */
    private static BigInteger parseInteger(MultivaluedMap<String, String> params, String key, String member,
                                           int min, int max) {
        String value = params.getFirst(key);
        if (value == null || value.isEmpty()) {
            return null;
        }
        if (!QueryConstraintCheck.isInteger(value)) {
            throw CloudWatchMetricsException.invalidParameterValue(
                    member + " must be an integer between " + min + " and " + max + ".");
        }
        return new BigInteger(value.trim());
    }

    private double parseDouble(String value, double defaultValue) {
        if (value == null) {
            return defaultValue;
        }
        try {
            return Double.parseDouble(value);
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }
}
