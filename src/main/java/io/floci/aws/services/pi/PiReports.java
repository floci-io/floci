package io.floci.aws.services.pi;

import io.floci.aws.core.common.RegionResolver;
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
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.services.pi.PiDimensions.invalid;

@ApplicationScoped
public class PiReports {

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
        if (request.hasNonNull("Tags") && (!request.get("Tags").isArray() || !request.get("Tags").isEmpty())) {
            throw invalid("Performance analysis report tagging is unavailable");
        }
        String id = "report-" + UUID.randomUUID().toString().replace("-", "").substring(0, 17);
        List<PostgresLoadSample> samples = metrics.retained(instance, region, start, end);
        Report report = new Report(id, created, start, end, findings(samples));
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

    Map<String, Object> list(DbInstance instance, String region, JsonNode request) {
        String prefix = prefix(instance, region);
        boolean listTags = request.path("ListTags").asBoolean(false);
        List<Map<String, Object>> summaries = reports.scanForAccount(scope.getAccountId(), key -> key.startsWith(prefix))
                .stream().sorted(Comparator.comparing(Report::start).thenComparing(Report::created)
                        .thenComparing(Report::id).reversed())
                .map(report -> {
                    Map<String, Object> summary = summary(report);
                    if (listTags) {
                        summary.put("Tags", List.of());
                    }
                    return summary;
                }).toList();
        Map<String, Object> response = new LinkedHashMap<>();
        PiService.page(response, "AnalysisReports", summaries, request, 25);
        return response;
    }

    Map<String, Object> recommendations(DbInstance instance, String region, JsonNode request) {
        Report report = require(instance, region, request);
        List<String> ids = request.hasNonNull("RecommendationIds")
                ? PiDimensions.strings(request.get("RecommendationIds"), "RecommendationIds") : List.of();
        List<Map<String, String>> recommendations = report.findings().stream().filter(finding -> finding.advice() != null)
                .map(finding -> recommendation(report, finding))
                .filter(item -> ids.isEmpty() || ids.contains(item.get("RecommendationId"))).toList();
        Map<String, Object> response = new LinkedHashMap<>();
        PiService.page(response, "Recommendations", recommendations, request, 25);
        return response;
    }

    void delete(DbInstance instance, String region, JsonNode request) {
        String id = reportId(request);
        reports.deleteForAccount(scope.getAccountId(), prefix(instance, region) + id);
    }

    private Report require(DbInstance instance, String region, JsonNode request) {
        String id = reportId(request);
        return reports.getForAccount(scope.getAccountId(), prefix(instance, region) + id)
                .orElseThrow(() -> invalid("Unknown analysis report: " + id));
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
            for (Session session : sample.sessions()) {
                active++;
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

    @RegisterForReflection
    public record Report(String id, Instant created, Instant start, Instant end, List<Finding> findings) {}

    @RegisterForReflection
    public record Finding(String type, String severity, String description, String advice, Double load,
                          Map<String, String> dimensions) {}
}
