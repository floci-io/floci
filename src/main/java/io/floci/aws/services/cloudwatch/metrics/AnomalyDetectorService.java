package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SignedMarkers;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cloudwatch.metrics.model.AlarmMetricDataQuery;
import io.floci.aws.services.cloudwatch.metrics.model.AnomalyDetector;
import io.floci.aws.services.cloudwatch.metrics.model.AnomalyDetector.Configuration;
import io.floci.aws.services.cloudwatch.metrics.model.AnomalyDetector.Metric;
import io.floci.aws.services.cloudwatch.metrics.model.AnomalyDetector.TimeRange;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

import java.nio.charset.StandardCharsets;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

/**
 * The anomaly detection models of an account's Region. A metric and statistic, or a metric math expression, has one
 * model at most: putting it again replaces how the model is trained and keeps its ID. No model is trained.
 */
@ApplicationScoped
public class AnomalyDetectorService {

    private static final int MAX_EXCLUDED_RANGES = 10;
    private static final int MAX_PAGE = 100;

    private final StorageBackend<String, AnomalyDetector> detectors;
    private final RegionResolver regionResolver;
    private final SignedMarkers markers = new SignedMarkers();

    /** What a request says of the metrics it wants the detectors of. A member it left out is null. */
    record Filter(List<String> ids, String namespace, String metricName, List<Dimension> dimensions,
                  List<String> types) {

        private boolean matches(AnomalyDetector detector) {
            if (ids != null) {
                return ids.contains(detector.id());
            }
            Metric metric = detector.metric();
            if (metric == null) {
                return types != null && types.contains("METRIC_MATH");
            }
            return (types == null || types.isEmpty() || types.contains("SINGLE_METRIC"))
                    && (namespace == null || namespace.equals(metric.namespace()))
                    && (metricName == null || metricName.equals(metric.metricName()))
                    && (dimensions == null || metric.dimensions().containsAll(dimensions));
        }
    }

    @Inject
    public AnomalyDetectorService(StorageFactory storageFactory, RegionResolver regionResolver) {
        this.detectors = storageFactory.create("cloudwatchmetrics", "cw-anomaly-detectors.json",
                new TypeReference<Map<String, AnomalyDetector>>() {});
        this.regionResolver = regionResolver;
    }

    /** The detector of one of the two, the other being null. */
    synchronized AnomalyDetector put(Metric metric, List<AlarmMetricDataQuery> queries, Configuration configuration,
                                     Boolean periodicSpikes, String region) {
        requireOneSeries(queries);
        requireRanges(configuration.excludedTimeRanges());
        AnomalyDetector detector = new AnomalyDetector(idOf(metric, queries), metric, queries, configuration,
                periodicSpikes);
        detectors.put(key(region, detector.id()), detector);
        return detector;
    }

    PaginatedResult<AnomalyDetector> describe(Filter filter, Integer maxResults, String nextToken, String region) {
        if (maxResults != null && maxResults > MAX_PAGE) {
            throw CloudWatchMetricsException.invalidParameterValue(
                    "MaxResults must be less than or equal to " + MAX_PAGE + ".");
        }
        List<AnomalyDetector> found = detectors.scan(key -> key.startsWith(region + "::")).stream()
                .filter(filter::matches)
                .toList();
        return Pagination.paginate(found, AnomalyDetector::id, maxResults == null ? MAX_PAGE : maxResults, nextToken,
                markers, regionResolver.getAccountId() + ":" + region + ":" + filter,
                token -> CloudWatchMetricsException.invalidNextToken("Invalid NextToken"));
    }

    synchronized void delete(Metric metric, List<AlarmMetricDataQuery> queries, String region) {
        delete(idOf(metric, queries), region);
    }

    synchronized void delete(String id, String region) {
        String key = key(region, id);
        if (detectors.get(key).isEmpty()) {
            throw new AwsException("ResourceNotFoundException", "Anomaly detector not found", 404);
        }
        detectors.delete(key);
    }

    /**
     * The ID AWS gives a metric's detector is a digest of 32 digits, the statistic, a period of 60 seconds and no unit,
     * like {@code 0C4BD615CDFF60BD66E5A6C8B91B73B2-Average-60-None}. What the digest is taken of is not documented,
     * nor is the ID of an expression's detector, which is the digest alone here.
     */
    private static String idOf(Metric metric, List<AlarmMetricDataQuery> queries) {
        if (metric == null) {
            return digest(queries.stream().map(AlarmMetricDataQuery::withDefaults)
                    .map(JacksonConfig.jsonMapper()::writeValueAsString));
        }
        return digest(Stream.concat(Stream.of(metric.accountId(), metric.namespace(), metric.metricName()),
                metric.dimensions().stream()
                        .sorted(Comparator.comparing(Dimension::name).thenComparing(Dimension::value))
                        .flatMap(dimension -> Stream.of(dimension.name(), dimension.value())))) + "-" + metric.stat() + "-60-None";
    }

    private static String digest(Stream<String> parts) {
        String text = String.join("\n", parts.map(part -> part.length() + ":" + part).toList());
        return Digests.md5Hex(text.getBytes(StandardCharsets.UTF_8)).toUpperCase(Locale.ROOT);
    }

    private static void requireOneSeries(List<AlarmMetricDataQuery> queries) {
        if (queries == null) {
            return;
        }
        for (AlarmMetricDataQuery query : queries) {
            if ((query.metricStat() == null) == (query.expression() == null)) {
                throw CloudWatchMetricsException.invalidParameterCombination(
                        "Either MetricStat or Expression must be set on the metric data query " + query.id() + ".");
            }
        }
        if (queries.stream().filter(query -> query.withDefaults().returnData()).count() != 1) {
            throw CloudWatchMetricsException.validationError(
                    "Exactly one element of the metrics list should return data.");
        }
    }

    private static void requireRanges(List<TimeRange> ranges) {
        if (ranges.size() > MAX_EXCLUDED_RANGES) {
            throw CloudWatchMetricsException.invalidParameterValue(
                    "A configuration can have at most " + MAX_EXCLUDED_RANGES + " excluded time ranges.");
        }
        for (TimeRange range : ranges) {
            if (!range.startTime().isBefore(range.endTime())) {
                throw CloudWatchMetricsException.invalidParameterValue(
                        "The StartTime of an excluded time range must precede its EndTime.");
            }
        }
    }

    private static String key(String region, String id) {
        return region + "::" + id;
    }
}
