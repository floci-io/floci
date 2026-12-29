package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.AwsNamespaces;
import io.floci.aws.core.common.AwsQueryResponse;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudwatch.metrics.model.AlarmMetricDataQuery;
import io.floci.aws.services.cloudwatch.metrics.model.AnomalyDetector;
import io.floci.aws.services.cloudwatch.metrics.model.AnomalyDetector.Configuration;
import io.floci.aws.services.cloudwatch.metrics.model.AnomalyDetector.Metric;
import io.floci.aws.services.cloudwatch.metrics.model.AnomalyDetector.TimeRange;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.cloudwatch.metrics.model.InsightRule;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * The operations on anomaly detectors and Contributor Insights rules, for every protocol: a Query request is read into
 * the JSON the others send, and its answer is written from theirs.
 */
@ApplicationScoped
public class CloudWatchDetectorsAndRulesHandler {

    private static final String SINGLE_METRIC = "SingleMetricAnomalyDetector";
    private static final String METRIC_MATH = "MetricMathAnomalyDetector";
    private static final List<String> METRIC_ATTRIBUTES = List.of("Namespace", "MetricName", "Dimensions", "Stat");

    private final AnomalyDetectorService detectors;
    private final InsightRuleService insightRules;
    private final RegionResolver regionResolver;
    private final ObjectMapper mapper;

    /** What a detector watches: one of the two, the other being null. */
    private record Watched(Metric metric, List<AlarmMetricDataQuery> queries) {}

    @Inject
    public CloudWatchDetectorsAndRulesHandler(AnomalyDetectorService detectors, InsightRuleService insightRules,
                                              RegionResolver regionResolver, ObjectMapper mapper) {
        this.detectors = detectors;
        this.insightRules = insightRules;
        this.regionResolver = regionResolver;
        this.mapper = mapper;
    }

    /** The answer to a detector or rule operation, empty for any other action. */
    Optional<ObjectNode> handle(String action, JsonNode request, String region) {
        return switch (action) {
            case "PutAnomalyDetector" -> Optional.of(putAnomalyDetector(request, region));
            case "DescribeAnomalyDetectors" -> Optional.of(describeAnomalyDetectors(request, region));
            case "DeleteAnomalyDetector" -> Optional.of(deleteAnomalyDetector(request, region));
            case "PutInsightRule" -> Optional.of(putInsightRule(request, region));
            case "DescribeInsightRules" -> Optional.of(describeInsightRules(request, region));
            case "EnableInsightRules" ->
                    Optional.of(failures(insightRules.setEnabled(ruleNames(request), true, region)));
            case "DisableInsightRules" ->
                    Optional.of(failures(insightRules.setEnabled(ruleNames(request), false, region)));
            case "DeleteInsightRules" -> Optional.of(failures(insightRules.delete(ruleNames(request), region)));
            default -> Optional.empty();
        };
    }

    /** As {@link #handle}, for a Query request and its XML answer. */
    Optional<Response> handleQuery(String action, MultivaluedMap<String, String> params, String region) {
        return handle(action, CloudWatchQueryJson.read(params, mapper), region)
                .map(answer -> Response.ok(AwsQueryResponse.envelope(action, AwsNamespaces.CW,
                        CloudWatchQueryJson.toXml(answer))).build());
    }

    private ObjectNode putAnomalyDetector(JsonNode request, String region) {
        CloudWatchRequestShapes.check("PutAnomalyDetector", request);
        Watched watched = watched(request, "Input missing required parameter.");
        JsonNode spikes = request.path("MetricCharacteristics").path("PeriodicSpikes");
        AnomalyDetector detector = detectors.put(watched.metric(), watched.queries(),
                configuration(request.path("Configuration")), spikes.isBoolean() ? spikes.booleanValue() : null,
                region);
        return mapper.createObjectNode().put("AnomalyDetectorId", detector.id());
    }

    private ObjectNode describeAnomalyDetectors(JsonNode request, String region) {
        CloudWatchRequestShapes.check("DescribeAnomalyDetectors", request);
        boolean byId = request.hasNonNull("AnomalyDetectorIds");
        if (byId && Stream.of("Namespace", "MetricName", "Dimensions", "AnomalyDetectorTypes")
                .anyMatch(request::hasNonNull)) {
            throw CloudWatchMetricsException.invalidParameterCombination("AnomalyDetectorIds cannot be combined with "
                    + "metric filters (Namespace, MetricName, Dimensions, AnomalyDetectorTypes, or "
                    + "AnomalyDetectorSearchTerms). Provide either AnomalyDetectorIds for a direct lookup, or metric "
                    + "filters to list, but not both.");
        }
        AnomalyDetectorService.Filter filter = new AnomalyDetectorService.Filter(
                byId ? JsonNodes.asTexts(request.path("AnomalyDetectorIds")) : null,
                text(request, "Namespace"), text(request, "MetricName"), dimensions(request.path("Dimensions")),
                JsonNodes.asTexts(request.path("AnomalyDetectorTypes")));
        PaginatedResult<AnomalyDetector> page = detectors.describe(filter, maxResults(request), nextToken(request),
                region);
        return paged("AnomalyDetectors", page.items().stream().map(this::toJson).toList(), page.nextToken());
    }

    private ObjectNode deleteAnomalyDetector(JsonNode request, String region) {
        CloudWatchRequestShapes.check("DeleteAnomalyDetector", request);
        String id = text(request, "AnomalyDetectorId");
        if (id != null) {
            detectors.delete(id, region);
        } else {
            Watched watched = watched(request, "Either an AnomalyDetectorId or a metric definition must be provided "
                    + "to identify the anomaly detector to delete.");
            detectors.delete(watched.metric(), watched.queries(), region);
        }
        return mapper.createObjectNode();
    }

    /** What the request says to watch, in the one of the three ways it may say it. */
    private Watched watched(JsonNode request, String missing) {
        List<String> given = new ArrayList<>();
        if (METRIC_ATTRIBUTES.stream().anyMatch(request::hasNonNull)) {
            given.add("single metric attributes");
        }
        Stream.of(SINGLE_METRIC, METRIC_MATH).filter(request::hasNonNull).forEach(given::add);
        if (given.isEmpty()) {
            throw CloudWatchMetricsException.missingParameterMessage(missing);
        }
        if (given.size() > 1) {
            throw CloudWatchMetricsException.invalidParameterCombination("Either single metric attributes, "
                    + SINGLE_METRIC + " or " + METRIC_MATH + " can be set, found " + String.join(", ", given) + ".");
        }
        if (request.hasNonNull(METRIC_MATH)) {
            JsonNode queries = request.path(METRIC_MATH).path("MetricDataQueries");
            if (queries.isEmpty()) {
                throw CloudWatchMetricsException.missingParameterMessage(missing);
            }
            return new Watched(null, queries.valueStream()
                    .map(query -> mapper.treeToValue(query, AlarmMetricDataQuery.class)).toList());
        }
        JsonNode metric = request.hasNonNull(SINGLE_METRIC) ? request.path(SINGLE_METRIC) : request;
        if (!Stream.of("Namespace", "MetricName", "Stat").allMatch(metric::hasNonNull)) {
            throw CloudWatchMetricsException.missingParameterMessage(missing);
        }
        String accountId = text(metric, "AccountId");
        List<Dimension> dimensions = dimensions(metric.path("Dimensions"));
        return new Watched(new Metric(accountId == null ? regionResolver.getAccountId() : accountId,
                text(metric, "Namespace"), text(metric, "MetricName"), dimensions == null ? List.of() : dimensions,
                text(metric, "Stat")), null);
    }

    private static Configuration configuration(JsonNode node) {
        List<TimeRange> ranges = new ArrayList<>();
        for (JsonNode range : node.path("ExcludedTimeRanges")) {
            ranges.add(new TimeRange(time(range, "StartTime"), time(range, "EndTime")));
        }
        return new Configuration(ranges, text(node, "MetricTimezone"), text(node, "AdaptationSpeed"),
                text(node, "OutlierFilteringStrength"));
    }

    private static Instant time(JsonNode range, String member) {
        Instant time = CloudWatchMetricsJsonHandler.parseInstantNode(range.path(member));
        if (time == null) {
            throw CloudWatchMetricsException.invalidParameterValue(
                    "The " + member + " of an excluded time range is not a timestamp.");
        }
        return time;
    }

    private ObjectNode toJson(AnomalyDetector detector) {
        ObjectNode node = mapper.createObjectNode().put("AnomalyDetectorId", detector.id());
        Metric metric = detector.metric();
        if (metric != null) {
            putMetric(node, metric);
            putMetric(node.putObject(SINGLE_METRIC).put("AccountId", metric.accountId()), metric);
        } else {
            node.putObject(METRIC_MATH).set("MetricDataQueries", mapper.valueToTree(detector.metricDataQueries()));
        }
        Configuration configuration = detector.configuration();
        ObjectNode training = node.putObject("Configuration");
        ArrayNode ranges = training.putArray("ExcludedTimeRanges");
        for (TimeRange range : configuration.excludedTimeRanges()) {
            ranges.addObject().put("StartTime", EpochSeconds.fromInstant(range.startTime()))
                    .put("EndTime", EpochSeconds.fromInstant(range.endTime()));
        }
        putIfPresent(training, "MetricTimezone", configuration.metricTimezone());
        putIfPresent(training, "AdaptationSpeed", configuration.adaptationSpeed());
        putIfPresent(training, "OutlierFilteringStrength", configuration.outlierFilteringStrength());
        if (detector.periodicSpikes() != null) {
            node.putObject("MetricCharacteristics").put("PeriodicSpikes", detector.periodicSpikes());
        }
        return node.put("StateValue", "PENDING_TRAINING");
    }

    private static void putMetric(ObjectNode node, Metric metric) {
        node.put("Namespace", metric.namespace()).put("MetricName", metric.metricName());
        ArrayNode dimensions = node.putArray("Dimensions");
        for (Dimension dimension : metric.dimensions()) {
            dimensions.addObject().put("Name", dimension.name()).put("Value", dimension.value());
        }
        node.put("Stat", metric.stat());
    }

    private ObjectNode putInsightRule(JsonNode request, String region) {
        CloudWatchRequestShapes.check("PutInsightRule", request);
        Map<String, String> tags = new LinkedHashMap<>();
        for (JsonNode tag : request.path("Tags")) {
            tags.put(text(tag, "Key"), text(tag, "Value"));
        }
        insightRules.put(text(request, "RuleName"), text(request, "RuleState"), text(request, "RuleDefinition"),
                JsonNodes.asBoolean(request.path("ApplyOnTransformedLogs"), false), tags, region);
        return mapper.createObjectNode();
    }

    private ObjectNode describeInsightRules(JsonNode request, String region) {
        PaginatedResult<InsightRule> page = insightRules.describe(maxResults(request), nextToken(request), region);
        List<ObjectNode> rules = page.items().stream().map(rule -> mapper.createObjectNode()
                .put("Name", rule.name())
                .put("State", rule.enabled() ? "ENABLED" : "DISABLED")
                .put("Schema", rule.schema())
                .put("Definition", rule.definition())
                .put("ManagedRule", false)
                .put("ApplyOnTransformedLogs", rule.applyOnTransformedLogs())).toList();
        return paged("InsightRules", rules, page.nextToken());
    }

    /** The names of a batch, or null when the request has none. An empty list of a Query request is an empty text. */
    private static List<String> ruleNames(JsonNode request) {
        JsonNode names = request.path("RuleNames");
        if (names.isMissingNode() || names.isNull()) {
            return null;
        }
        if (names.isString() && names.stringValue().isEmpty()) {
            return List.of();
        }
        if (!names.isArray() || !names.valueStream().allMatch(JsonNode::isString)) {
            throw CloudWatchMetricsException.invalidParameterValue("RuleNames must be a list of rule names.");
        }
        return JsonNodes.asTexts(names);
    }

    private ObjectNode failures(List<InsightRuleService.Failure> failures) {
        ObjectNode answer = mapper.createObjectNode();
        ArrayNode list = answer.putArray("Failures");
        for (InsightRuleService.Failure failure : failures) {
            list.addObject().put("FailureResource", failure.ruleName())
                    .put("ExceptionType", failure.exceptionType())
                    .put("FailureCode", failure.code())
                    .put("FailureDescription", failure.description());
        }
        return answer;
    }

    private ObjectNode paged(String member, List<ObjectNode> items, String nextToken) {
        ObjectNode answer = mapper.createObjectNode();
        answer.putArray(member).addAll(items);
        putIfPresent(answer, "NextToken", nextToken);
        return answer;
    }

    private static Integer maxResults(JsonNode request) {
        JsonNode value = request.path("MaxResults");
        if (value.isMissingNode() || value.isNull()) {
            return null;
        }
        if (!value.isIntegralNumber() || !JsonNodes.canConvertToInt(value)) {
            throw CloudWatchMetricsException.invalidParameterValue("MaxResults must be an integer.");
        }
        return JsonNodes.intValue(value);
    }

    private static String nextToken(JsonNode request) {
        JsonNode value = request.path("NextToken");
        if (value.isMissingNode() || value.isNull()) {
            return null;
        }
        if (!value.isString()) {
            throw CloudWatchMetricsException.invalidParameterValue("NextToken must be a string.");
        }
        return value.stringValue();
    }

    private static List<Dimension> dimensions(JsonNode node) {
        return node.isArray() ? node.valueStream()
                .map(dimension -> new Dimension(text(dimension, "Name"), text(dimension, "Value"))).toList() : null;
    }

    private static String text(JsonNode node, String member) {
        return JsonNodes.asText(node.path(member), null);
    }

    private static void putIfPresent(ObjectNode node, String member, String value) {
        if (value != null) {
            node.put(member, value);
        }
    }
}
