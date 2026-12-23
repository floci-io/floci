package io.floci.aws.services.pi;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsArnUtils.Arn;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestResources;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.rds.model.DbInstance;
import io.floci.aws.services.rds.telemetry.PostgresLoadSample;
import io.floci.aws.services.rds.telemetry.PostgresLoadSample.Session;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

import static io.floci.aws.services.pi.PiDimensions.INVALID_ARGUMENT;
import static io.floci.aws.services.pi.PiDimensions.invalid;

@ApplicationScoped
public class PiReports implements StoredResourceArns {

    private static final String REPORT_TYPE = "perf-reports-resource";
    private static final String METRIC_TYPE = "metric-resource";
    private static final int MAX_TAGS = 200;

    private final PiService metrics;
    private final RegionResolver scope;
    private final AccountAwareStorageBackend<Report> reports;

    @Inject
    public PiReports(PiService metrics, RegionResolver scope, StorageFactory factory) {
        this.metrics = metrics;
        this.scope = scope;
        this.reports = factory.create("rds", "rds-pi-reports.json", new TypeReference<>() {});
    }

    Map<String, Object> create(DbInstance instance, String region, JsonNode request) {
        Instant created = Instant.now();
        Instant start = PiService.Window.timestamp(request.path("StartTime"), "StartTime");
        Instant end = request.hasNonNull("EndTime")
                ? PiService.Window.timestamp(request.get("EndTime"), "EndTime") : created;
        if (!start.isBefore(end) || end.isAfter(created)) {
            throw invalid("The report requires StartTime before EndTime and EndTime at or before now");
        }
        Map<String, String> tags = request.hasNonNull("Tags") ? readTags(request.path("Tags")) : Map.of();
        String id = "report-" + UUID.randomUUID().toString().replace("-", "").substring(0, 17);
        List<PostgresLoadSample> samples = metrics.retained(instance, region, start, end);
        Report report = new Report(id, created, start, end, findings(samples), tags);
        reports.putForAccount(scope.getAccountId(), prefix(instance, region) + id, report);
        return Map.of("AnalysisReportId", id);
    }

    Map<String, Object> get(DbInstance instance, String region, JsonNode request) {
        if (!"EN_US".equals(request.path("AcceptLanguage").asString("EN_US"))
                || !List.of("PLAIN_TEXT", "MARKDOWN").contains(request.path("TextFormat").asString("PLAIN_TEXT"))) {
            throw invalid("Unsupported analysis report language or text format");
        }
        Report report = require(instance, region, request);
        Map<String, Object> result = summary(report);
        result.put("Identifier", instance.getDbiResourceId());
        result.put("ServiceType", "RDS");
        result.put("Insights", report.findings().stream().map(finding -> insight(report, finding)).toList());
        return Map.of("AnalysisReport", result);
    }

    Map<String, Object> list(DbInstance instance, String region, JsonNode request, Predicate<String> canListTags) {
        String prefix = prefix(instance, region);
        boolean listTags = request.path("ListTags").asBoolean(false);
        List<Report> matching = reports.scanForAccount(scope.getAccountId(), key -> key.startsWith(prefix));
        return PiPagination.orderedPage("AnalysisReports", matching, PiReports::reportCursor, request,
                Comparator.reverseOrder(), report -> {
                    Map<String, Object> summary = summary(report);
                    if (listTags && canListTags.test(reportArn(instance.getDbiResourceId(), report.id(), region))) {
                        summary.put("Tags", tagEntries(report.tags()));
                    }
                    return summary;
                });
    }

    private static String reportCursor(Report report) {
        return timestampCursor(report.start()) + timestampCursor(report.created()) + report.id();
    }

    private static String timestampCursor(Instant time) {
        HexFormat hex = HexFormat.of();
        return hex.toHexDigits(time.getEpochSecond() ^ Long.MIN_VALUE) + hex.toHexDigits(time.getNano());
    }

    Map<String, Object> recommendations(DbInstance instance, String region, JsonNode request) {
        Report report = require(instance, region, request);
        List<String> ids = request.hasNonNull("RecommendationIds")
                ? PiDimensions.strings(request.get("RecommendationIds"), "RecommendationIds") : List.of();
        List<Map<String, String>> recommendations = report.findings().stream().filter(finding -> finding.advice() != null)
                .map(finding -> recommendation(report, finding))
                .filter(item -> ids.isEmpty() || ids.contains(item.get("RecommendationId"))).toList();
        return PiPagination.orderedPage("Recommendations", recommendations, item -> item.get("RecommendationId"),
                request, Comparator.naturalOrder(), Function.identity());
    }

    synchronized void delete(DbInstance instance, String region, JsonNode request) {
        String id = reportId(request);
        reports.deleteForAccount(scope.getAccountId(), prefix(instance, region) + id);
    }

    Map<String, Object> listTags(JsonNode request, String region) {
        TagTarget target = tagTarget(request, region);
        Map<String, String> tags = target.reportId() == null
                ? metrics.findInstance(target.identifier(), region).map(DbInstance::getTags)
                        .orElseThrow(() -> invalid("Unknown PostgreSQL DB resource: " + target.identifier()))
                : require(target.arn().accountId(), target.key(), target.reportId()).tags();
        return Map.of("Tags", tagEntries(tags));
    }

    synchronized void tag(JsonNode request, String region) {
        TagTarget target = reportTarget(request, region);
        Map<String, String> tags = readTags(request.path("Tags"));
        updateTags(target, stored -> stored.putAll(tags));
    }

    synchronized void untag(JsonNode request, String region) {
        TagTarget target = reportTarget(request, region);
        JsonNode keys = request.path("TagKeys");
        validateTagList(keys, "tagKeys");
        List<String> names = keys.valueStream().map(key -> tagText(key, "tagKeys", 1, 128)).toList();
        updateTags(target, stored -> names.forEach(stored::remove));
    }

    private void updateTags(TagTarget target, Consumer<Map<String, String>> change) {
        String account = target.arn().accountId();
        Report report = require(account, target.key(), target.reportId());
        Map<String, String> tags = new LinkedHashMap<>(report.tags());
        change.accept(tags);
        checkTagCount("tags", tags.size());
        reports.putForAccount(account, target.key(),
                new Report(report.id(), report.created(), report.start(), report.end(), report.findings(), tags));
    }

    @Override
    public String namespace() {
        return "pi";
    }

    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    @Override
    public Optional<String> resolveStoredArn(String arn) {
        return TagTarget.parse(arn).map(TagTarget::canonicalArn);
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        return TagTarget.parse(arn).filter(target -> target.arn().accountId().equals(scope.getAccountId()))
                .map(target -> target.reportId() == null
                        ? metrics.findInstance(target.identifier(), target.arn().region())
                                .map(DbInstance::getTags).orElse(Map.of())
                        : reports.getForAccount(target.arn().accountId(), target.key())
                                .map(Report::tags).orElse(Map.of()))
                .orElse(Map.of());
    }

    private TagTarget tagTarget(JsonNode request, String region) {
        if (!"RDS".equals(request.path("ServiceType").asString(""))) {
            throw invalid("ServiceType must be RDS");
        }
        return TagTarget.parse(request.path("ResourceARN").asString(""))
                .filter(target -> target.arn().partition().equals(scope.getPartition())
                        && target.arn().region().equals(region) && target.arn().accountId().equals(scope.getAccountId()))
                .orElseThrow(() -> invalid("Invalid ResourceARN"));
    }

    private TagTarget reportTarget(JsonNode request, String region) {
        TagTarget target = tagTarget(request, region);
        if (target.reportId() == null) {
            throw invalid("ResourceARN must name a performance analysis report");
        }
        return target;
    }

    private String reportArn(String identifier, String id, String region) {
        return RequestResources.filledArn(namespace(), REPORT_TYPE,
                Map.of("ServiceType", "rds", "Identifier", identifier, "ReportId", id),
                scope.getPartition(), region, scope.getAccountId());
    }

    private static Map<String, String> readTags(JsonNode node) {
        validateTagList(node, "tags");
        Map<String, String> tags = new LinkedHashMap<>();
        for (JsonNode tag : node) {
            tags.put(tagText(tag.path("Key"), "tags.key", 1, 128),
                    tagText(tag.path("Value"), "tags.value", 0, 256));
        }
        return tags;
    }

    private static void validateTagList(JsonNode node, String field) {
        if (node.isMissingNode() || node.isNull()) {
            throw SmithyValidationErrors.exception(INVALID_ARGUMENT, SmithyValidationErrors.notNull(field));
        }
        if (!node.isArray()) {
            throw invalid(field + " must be a list");
        }
        checkTagCount(field, node.size());
    }

    private static void checkTagCount(String field, int size) {
        String violation = SmithyValidationErrors.sizeOutOfRange(field, size, 0, MAX_TAGS);
        if (violation != null) {
            throw SmithyValidationErrors.exception(INVALID_ARGUMENT, violation);
        }
    }

    private static String tagText(JsonNode node, String field, int min, int max) {
        if (node.isMissingNode() || node.isNull()) {
            throw SmithyValidationErrors.exception(INVALID_ARGUMENT, SmithyValidationErrors.notNull(field));
        }
        if (!node.isString()) {
            throw invalid(field + " must be a string");
        }
        String text = node.asString();
        String violation = SmithyValidationErrors.lengthOutOfRange(field, text, min, max);
        if (violation != null) {
            throw SmithyValidationErrors.exception(INVALID_ARGUMENT, violation);
        }
        return text;
    }

    private static List<Map<String, String>> tagEntries(Map<String, String> tags) {
        return tags.entrySet().stream().map(tag -> Map.of("Key", tag.getKey(), "Value", tag.getValue())).toList();
    }

    private Report require(DbInstance instance, String region, JsonNode request) {
        String id = reportId(request);
        return require(scope.getAccountId(), prefix(instance, region) + id, id);
    }

    private Report require(String account, String key, String id) {
        return reports.getForAccount(account, key).orElseThrow(() -> invalid("Unknown analysis report: " + id));
    }

    private static String reportId(JsonNode request) {
        String id = request.path("AnalysisReportId").asString("");
        if (!id.matches("report-[0-9a-f]{17}")) {
            throw invalid("Invalid AnalysisReportId");
        }
        return id;
    }

    private static String prefix(DbInstance instance, String region) {
        return region + "/" + instance.getDbiResourceId() + "/";
    }

    private static Map<String, Object> summary(Report report) {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("AnalysisReportId", report.id());
        summary.put("CreateTime", epoch(report.created()));
        summary.put("StartTime", epoch(report.start()));
        summary.put("EndTime", epoch(report.end()));
        summary.put("Status", "SUCCEEDED");
        return summary;
    }

    private static double epoch(Instant time) {
        return time.getEpochSecond() + time.getNano() / 1_000_000_000d;
    }

    private static Map<String, Object> insight(Report report, Finding finding) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("InsightId", report.id() + "-" + finding.type());
        result.put("InsightType", finding.type());
        result.put("Severity", finding.severity());
        result.put("Context", "CONTEXTUAL");
        result.put("Description", finding.description());
        result.put("StartTime", epoch(report.start()));
        result.put("EndTime", epoch(report.end()));
        if (finding.load() != null) {
            result.put("InsightData", List.of(Map.of("PerformanceInsightsMetric",
                    Map.of("Metric", "db.load.avg", "Value", finding.load(), "Dimensions", finding.dimensions()))));
        }
        result.put("Recommendations", finding.advice() == null ? List.of() : List.of(recommendation(report, finding)));
        return result;
    }

    private static Map<String, String> recommendation(Report report, Finding finding) {
        return Map.of("RecommendationId", report.id() + "-" + finding.type(),
                "RecommendationDescription", finding.advice());
    }

    private static List<Finding> findings(List<PostgresLoadSample> samples) {
        if (samples.isEmpty()) {
            return List.of(new Finding("NO_SAMPLES", "LOW", "No PostgreSQL samples were collected in this window.",
                    "Choose a time range with retained samples.", null, Map.of()));
        }
        long active = 0;
        long blocked = 0;
        Map<String, Long> waitCounts = new LinkedHashMap<>();
        for (PostgresLoadSample sample : samples) {
            active += sample.activeSessions();
            for (Session session : sample.sessions()) {
                if ("Lock".equals(session.waitEventType())) {
                    blocked++;
                }
                waitCounts.merge(PiDimensions.waitName(session), 1L, Long::sum);
            }
        }
        double load = (double) active / samples.size();
        List<Finding> findings = new ArrayList<>();
        findings.add(new Finding("DB_LOAD", "LOW",
                String.format(Locale.ROOT, "Average database load was %.2f active sessions across %d samples.",
                        load, samples.size()), null, load, Map.of()));
        if (blocked > 0) {
            findings.add(new Finding("LOCK_CONTENTION", "MEDIUM",
                    "PostgreSQL recorded " + blocked + " active-session observations waiting on locks.",
                    "Inspect lock snapshots for the blocking transactions and review how long they hold locks.",
                    (double) blocked / samples.size(), Map.of("db.wait_event.type", "Lock")));
        }
        waitCounts.entrySet().stream().max(Map.Entry.comparingByValue()).ifPresent(wait -> findings.add(new Finding(
                "TOP_WAIT", "LOW", "The largest sampled load contributor was " + wait.getKey() + ".",
                "Review the top SQL contributing to this wait in the same time window.",
                (double) wait.getValue() / samples.size(), Map.of("db.wait_event.name", wait.getKey()))));
        return findings;
    }

    private record TagTarget(Arn arn, String identifier, String reportId) {

        static Optional<TagTarget> parse(String value) {
            if (!AwsArnUtils.isArn(value) || value.length() > 1011) {
                return Optional.empty();
            }
            Arn arn = AwsArnUtils.parse(value);
            String type = arn.resourceType();
            String[] path = arn.resourceAfterType().split("/", -1);
            if (!"pi".equals(arn.service()) || !arn.hasPublishedPartition() || !arn.resource().startsWith(type + "/")
                    || path.length < 2 || !"rds".equalsIgnoreCase(path[0])
                    || !path[1].matches("[A-Za-z0-9-]{1,256}")) {
                return Optional.empty();
            }
            String id = arn.resourceId();
            if (path.length == 2 && "metrics".equals(type)) {
                return Optional.of(new TagTarget(arn, id, null));
            }
            if (path.length == 3 && "perf-reports".equals(type) && id.matches("report-[0-9a-f]{17}")) {
                return Optional.of(new TagTarget(arn, path[1], id));
            }
            return Optional.empty();
        }

        String key() {
            return arn.region() + "/" + identifier + "/" + reportId;
        }

        String canonicalArn() {
            Map<String, String> values = reportId == null ? Map.of("ServiceType", "rds", "Identifier", identifier)
                    : Map.of("ServiceType", "rds", "Identifier", identifier, "ReportId", reportId);
            return RequestResources.filledArn("pi", reportId == null ? METRIC_TYPE : REPORT_TYPE,
                    values, arn.partition(), arn.region(), arn.accountId());
        }
    }

    @RegisterForReflection
    public record Report(String id, Instant created, Instant start, Instant end, List<Finding> findings,
                         Map<String, String> tags) {
        public Report {
            tags = tags == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(tags));
        }
    }

    @RegisterForReflection
    public record Finding(String type, String severity, String description, String advice, Double load,
                          Map<String, String> dimensions) {}
}
