package io.floci.aws.services.pi;

import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestResources;
import io.floci.aws.services.pi.PiDimensions.Group;
import io.floci.aws.services.pi.PiPagination.Item;
import io.floci.aws.services.pi.PiPagination.Key;
import io.floci.aws.services.pi.PiPagination.RankedRequest;
import io.floci.aws.services.pi.PiPagination.Scope;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.model.DatabaseEngine;
import io.floci.aws.services.rds.model.DbInstance;
import io.floci.aws.services.rds.telemetry.PostgresLoadHistory;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.LongSummaryStatistics;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.Predicate;

import static io.floci.aws.services.pi.PiDimensions.invalid;

@ApplicationScoped
public class PiService implements Resettable, AccountPurgeable {

    private static final List<String> METRICS = List.of("db.load", "db.sampledload");
    private static final List<Integer> PERIODS = List.of(1, 60, 300, 3600, 86400);
    private static final Group ALL_SESSIONS = new Group(List.of(), 1);

    private final RdsService rds;
    private final PostgresLoadHistory history;
    private final RegionResolver regionResolver;
    private final PiPagination pagination = new PiPagination();

    @Inject
    public PiService(RdsService rds, PostgresLoadHistory history, RegionResolver regionResolver) {
        this.rds = rds;
        this.history = history;
        this.regionResolver = regionResolver;
    }

    @Override
    public void clear() {
        pagination.clear();
    }

    @Override
    public void purgeAccount(String accountId) {
        pagination.purgeAccount(accountId);
    }

    DbInstance instance(JsonNode request, String region) {
        String id = request.path("Identifier").asString("");
        if (!"RDS".equals(request.path("ServiceType").asString("")) || !id.matches("[A-Za-z0-9-]{1,256}")) {
            throw invalid("ServiceType must be RDS and Identifier must be a DbiResourceId");
        }
        return rds.listDbInstancesByDbiResourceIds(List.of(id), region).stream()
                .filter(instance -> instance.getEngine() == DatabaseEngine.POSTGRES)
                .findFirst().orElseThrow(() -> invalid("Unknown PostgreSQL DB resource: " + id));
    }

    Map<String, Object> metrics(DbInstance instance, String region, JsonNode request) {
        Window window = Window.from(request);
        String alignment = request.path("PeriodAlignment").asString("END_TIME");
        if (!List.of("START_TIME", "END_TIME").contains(alignment)) {
            throw invalid("Invalid PeriodAlignment");
        }
        JsonNode queries = request.path("MetricQueries");
        if (!queries.isArray() || queries.isEmpty() || queries.size() > 15) {
            throw invalid("MetricQueries must contain between 1 and 15 queries");
        }
        List<MetricQuery> parsed = new ArrayList<>();
        for (JsonNode query : queries) {
            parsed.add(MetricQuery.from(query));
        }

        RankedRequest page = pagination.rankedRequest("MetricList", request, scope(instance, region));
        List<Sample> samples = samples(instance, region, window);
        Map<Long, Integer> bucketSizes = new TreeMap<>();
        samples.forEach(sample -> bucketSizes.merge(window.bucket(sample.timestamp()), 1, Integer::sum));
        List<Item> series = new ArrayList<>();
        for (int index = 0; index < parsed.size(); index++) {
            int queryIndex = index;
            MetricQuery query = parsed.get(index);
            Map<Map<String, String>, Map<Long, LongSummaryStatistics>> grouped = new LinkedHashMap<>();
            boolean unfilteredTotal = query.group().dimensions().isEmpty() && query.filter().isEmpty();
            for (Sample sample : samples) {
                Map<Map<String, String>, Long> counts = new LinkedHashMap<>();
                if (unfilteredTotal) {
                    counts.put(Map.of(), sample.activeSessions());
                } else {
                    for (Map<String, String> values : sample.dimensions()) {
                        if (matches(values, query.filter())) {
                            Map<String, String> key = query.group().select(values);
                            if (key != null) {
                                counts.merge(key, 1L, Long::sum);
                            }
                        }
                    }
                }
                counts.forEach((key, count) -> grouped.computeIfAbsent(key, ignored -> new LinkedHashMap<>())
                        .computeIfAbsent(window.bucket(sample.timestamp()), ignored -> new LongSummaryStatistics())
                        .accept(count));
            }
            if (query.group().dimensions().isEmpty()) {
                grouped.computeIfAbsent(Map.of(), ignored -> Map.of());
            }
            grouped.entrySet().stream()
                    .map(entry -> Map.entry(new Key(queryIndex,
                                    entry.getValue().values().stream().mapToLong(LongSummaryStatistics::getSum).sum(),
                                    PiPagination.dimensionsKey(entry.getKey())), entry))
                    .filter(entry -> page.includes(entry.getKey()))
                    .sorted(Map.Entry.comparingByKey())
                    .limit(query.group().limit())
                    .map(ranked -> new Item(ranked.getKey(), () -> {
                        Map.Entry<Map<String, String>, Map<Long, LongSummaryStatistics>> entry = ranked.getValue();
                        Map<String, Object> key = new LinkedHashMap<>();
                        key.put("Metric", query.name());
                        if (!entry.getKey().isEmpty()) {
                            key.put("Dimensions", entry.getKey());
                        }
                        List<Map<String, Object>> points = bucketSizes.entrySet().stream().map(bucket -> {
                            long timestamp = bucket.getKey() + ("END_TIME".equals(alignment) ? window.period() : 0);
                            double value = query.value(entry.getValue().get(bucket.getKey()), bucket.getValue());
                            return Map.<String, Object>of("Timestamp", timestamp, "Value", value);
                        }).toList();
                        return Map.of("Key", key, "DataPoints", points);
                    })).forEach(series::add);
        }
        Map<String, Object> response = alignedResponse(instance, window);
        pagination.rankedPage(response, series, page);
        return response;
    }

    Map<String, Object> describe(DbInstance instance, String region, JsonNode request) {
        Window window = Window.from(request);
        MetricQuery query = MetricQuery.from(request);
        if (!query.name().endsWith(".avg") || query.group().dimensions().isEmpty()) {
            throw invalid("DescribeDimensionKeys requires a load average and a dimension group");
        }
        if (request.hasNonNull("AdditionalMetrics")) {
            throw invalid("Additional SQL statistics are unavailable");
        }
        Group partition = request.hasNonNull("PartitionBy") ? PiDimensions.group(request.get("PartitionBy")) : null;
        RankedRequest page = pagination.rankedRequest("Keys", request, scope(instance, region));
        List<Sample> samples = samples(instance, region, window);
        Map<Map<String, String>, DimensionTotal> totals = new LinkedHashMap<>();
        Map<Map<String, String>, Long> partitionTotals = new LinkedHashMap<>();
        for (Sample sample : samples) {
            for (Map<String, String> values : sample.dimensions()) {
                if (!matches(values, query.filter())) {
                    continue;
                }
                Map<String, String> key = query.group().select(values);
                if (key == null) {
                    continue;
                }
                DimensionTotal total = totals.computeIfAbsent(key, ignored -> new DimensionTotal());
                total.count++;
                if (partition != null) {
                    Map<String, String> part = partition.select(values);
                    if (part != null) {
                        total.partitions.merge(part, 1L, Long::sum);
                        partitionTotals.merge(part, 1L, Long::sum);
                    }
                }
            }
        }
        List<Map<String, String>> partitions = partition == null ? List.of() : partitionTotals.entrySet().stream()
                .sorted(Map.Entry.<Map<String, String>, Long>comparingByValue().reversed())
                .limit(partition.limit()).map(Map.Entry::getKey).toList();
        int sampleCount = samples.size();
        List<Item> keys = totals.entrySet().stream()
                .map(entry -> Map.entry(new Key(0, entry.getValue().count, PiPagination.dimensionsKey(entry.getKey())),
                        entry))
                .filter(entry -> page.includes(entry.getKey()))
                .sorted(Map.Entry.comparingByKey())
                .limit(query.group().limit())
                .map(ranked -> new Item(ranked.getKey(), () -> {
                    Map.Entry<Map<String, String>, DimensionTotal> entry = ranked.getValue();
                    Map<String, Object> result = new LinkedHashMap<>();
                    DimensionTotal total = entry.getValue();
                    result.put("Dimensions", entry.getKey());
                    result.put("Total", (double) total.count / sampleCount);
                    if (partition != null) {
                        result.put("Partitions", partitions.stream()
                                .map(key -> (double) total.partitions.getOrDefault(key, 0L) / sampleCount).toList());
                    }
                    return result;
                })).toList();
        Map<String, Object> response = alignedResponse(instance, window);
        response.remove("Identifier");
        if (partition != null) {
            response.put("PartitionKeys", partitions.stream().map(key -> Map.of("Dimensions", key)).toList());
        }
        pagination.rankedPage(response, keys, page);
        return response;
    }

    Map<String, Object> details(DbInstance instance, String region, JsonNode request) {
        String id = request.path("GroupIdentifier").asString("");
        if (!PiDimensions.SQL.equals(request.path("Group").asString("")) || id.isBlank()) {
            throw invalid("GetDimensionKeyDetails requires db.sql and a SQL ID");
        }
        if (request.hasNonNull("RequestedDimensions") && !PiDimensions.strings(
                request.get("RequestedDimensions"), "RequestedDimensions").stream()
                .map(dimension -> "statement".equals(dimension) ? PiDimensions.STATEMENT : dimension)
                .allMatch(PiDimensions.STATEMENT::equals)) {
            throw invalid("The available detail dimension is " + PiDimensions.STATEMENT);
        }
        String statement = history.read(regionResolver.getAccountId(), region, instance.getDbiResourceId(),
                        Instant.MIN, Instant.MAX).reversed().stream()
                .flatMap(sample -> sample.sessions().stream())
                .map(session -> session.sql())
                .filter(Objects::nonNull)
                .filter(sql -> PiDimensions.digest(sql).equals(id))
                .findFirst().orElse(null);
        Map<String, String> detail = new LinkedHashMap<>();
        detail.put("Dimension", PiDimensions.STATEMENT);
        detail.put("Status", statement == null ? "UNAVAILABLE" : "AVAILABLE");
        if (statement != null) {
            detail.put("Value", statement);
        }
        return Map.of("Dimensions", List.of(detail));
    }

    Map<String, Object> metadata(DbInstance instance) {
        boolean enabled = rds.effectivePerformanceInsights(instance).enabled();
        return Map.of("Identifier", instance.getDbiResourceId(),
                "Features", Map.of("PERFORMANCE_INSIGHTS", Map.of("Status", enabled ? "ENABLED" : "DISABLED"),
                        "SQL_DIGEST_STATISTICS", Map.of("Status", "UNSUPPORTED")));
    }

    Map<String, Object> availableMetrics(JsonNode request) {
        List<String> types = PiDimensions.strings(request.path("MetricTypes"), "MetricTypes");
        if (!List.of("db", "os", "db.sql.stats", "db.sql_tokenized.stats").containsAll(types)) {
            throw invalid("Unsupported MetricTypes");
        }
        List<Map<String, String>> metrics = types.contains("db") ? List.of(
                Map.of("Metric", "db.load", "Description", "Database load", "Unit", "Active sessions"),
                Map.of("Metric", "db.sampledload", "Description", "Sampled database load", "Unit", "Active sessions"))
                : List.of();
        Map<String, Object> response = new LinkedHashMap<>();
        PiPagination.orderedPage(response, "Metrics", metrics, request);
        return response;
    }

    Map<String, Object> availableDimensions(JsonNode request, Predicate<DimensionPermission> allowed) {
        List<String> metrics = PiDimensions.strings(request.path("Metrics"), "Metrics");
        if (!METRICS.containsAll(metrics)) {
            throw invalid("Unsupported Metrics");
        }
        JsonNode requestedActions = request.path("AuthorizedActions");
        List<String> actions = requestedActions.isMissingNode() || requestedActions.isNull()
                || (requestedActions.isArray() && requestedActions.isEmpty())
                ? List.of() : PiDimensions.strings(requestedActions, "AuthorizedActions").stream()
                        .map(action -> "pi:" + action).toList();
        if (!RequestResources.responseActions("pi:ListAvailableResourceDimensions").keySet().containsAll(actions)) {
            throw invalid("Unsupported AuthorizedActions");
        }
        List<Map<String, Object>> groups = new ArrayList<>();
        PiDimensions.GROUPS.forEach((group, names) -> {
            List<Map<String, String>> dimensions = names.stream().filter(name -> actions.stream().allMatch(action ->
                            allowed.test(new DimensionPermission(action, name))))
                    .map(name -> Map.of("Identifier", name)).toList();
            if (!dimensions.isEmpty()) {
                groups.add(Map.of("Group", group, "Dimensions", dimensions));
            }
        });
        List<Map<String, Object>> results = metrics.stream()
                .map(metric -> Map.<String, Object>of("Metric", metric, "Groups", groups)).toList();
        Map<String, Object> response = new LinkedHashMap<>();
        PiPagination.orderedPage(response, "MetricDimensions", results, request);
        return response;
    }

    private Scope scope(DbInstance instance, String region) {
        return new Scope(regionResolver.getAccountId(), region, instance.getDbiResourceId());
    }

    private List<Sample> samples(DbInstance instance, String region, Window window) {
        return history.read(regionResolver.getAccountId(), region, instance.getDbiResourceId(),
                        window.start(), window.end()).stream()
                .map(sample -> new Sample(sample.sampledAt(), sample.activeSessions(), sample.sessions().stream()
                        .map(PiDimensions::values).toList()))
                .toList();
    }

    private static boolean matches(Map<String, String> values, Map<String, String> filter) {
        return values.entrySet().containsAll(filter.entrySet());
    }

    private static Map<String, Object> alignedResponse(DbInstance instance, Window window) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("Identifier", instance.getDbiResourceId());
        response.put("AlignedStartTime", window.bucket(window.start()));
        long lastBucket = window.bucket(window.end().minusNanos(1));
        response.put("AlignedEndTime", lastBucket + window.period());
        return response;
    }

    static int integer(JsonNode request, String field, int fallback, int min, int max) {
        JsonNode node = request.path(field);
        if (node.isMissingNode() || node.isNull()) {
            return fallback;
        }
        int value = node.asInt(-1);
        if (!node.isIntegralNumber() || !node.canConvertToInt() || value < min || value > max) {
            throw invalid("Invalid " + field);
        }
        return value;
    }

    private record Window(Instant start, Instant end, int period) {
        static Window from(JsonNode request) {
            Instant start = timestamp(request.path("StartTime"), "StartTime");
            Instant end = timestamp(request.path("EndTime"), "EndTime");
            if (!start.isBefore(end)) {
                throw invalid("StartTime must be earlier than EndTime");
            }
            long span = Duration.between(start, end).toSeconds();
            int fallback = PERIODS.stream().filter(period -> span / period <= 200).findFirst().orElse(86400);
            int period = integer(request, "PeriodInSeconds", fallback, 1, 86400);
            if (!PERIODS.contains(period)) {
                throw invalid("Unsupported PeriodInSeconds");
            }
            return new Window(start, end, period);
        }

        long bucket(Instant timestamp) {
            return Math.floorDiv(timestamp.getEpochSecond(), period) * period;
        }

        private static Instant timestamp(JsonNode node, String field) {
            try {
                if (node.isNumber()) {
                    double seconds = node.asDouble();
                    if (Double.isFinite(seconds)) {
                        long wholeSeconds = (long) seconds;
                        return Instant.ofEpochSecond(wholeSeconds, Math.round((seconds - wholeSeconds) * 1_000_000_000));
                    }
                }
                if (node.isString()) {
                    return Instant.parse(node.asString());
                }
            } catch (DateTimeException | ArithmeticException e) {
                throw invalid("Invalid " + field);
            }
            throw invalid("Invalid " + field);
        }
    }

    private record MetricQuery(String name, String aggregate, Group group, Map<String, String> filter) {
        static MetricQuery from(JsonNode node) {
            String metric = node.path("Metric").asString("");
            int dot = metric.lastIndexOf('.');
            if (dot <= 0 || !METRICS.contains(metric.substring(0, dot))) {
                throw invalid("Unsupported Metric: " + metric);
            }
            String aggregate = metric.substring(dot + 1);
            if (!List.of("avg", "min", "max", "sum").contains(aggregate)) {
                throw invalid("Unsupported metric aggregation: " + aggregate);
            }
            Group group = node.hasNonNull("GroupBy") ? PiDimensions.group(node.get("GroupBy")) : ALL_SESSIONS;
            return new MetricQuery(metric, aggregate, group, PiDimensions.filter(node.path("Filter")));
        }

        double value(LongSummaryStatistics observed, int samples) {
            if (observed == null) {
                return 0;
            }
            return switch (aggregate) {
                case "min" -> observed.getCount() < samples ? 0 : observed.getMin();
                case "max" -> observed.getMax();
                case "sum" -> observed.getSum();
                default -> (double) observed.getSum() / samples;
            };
        }
    }

    record DimensionPermission(String action, String dimension) {}

    private record Sample(Instant timestamp, long activeSessions, List<Map<String, String>> dimensions) {}

    private static final class DimensionTotal {
        private long count;
        private final Map<Map<String, String>, Long> partitions = new LinkedHashMap<>();
    }
}
