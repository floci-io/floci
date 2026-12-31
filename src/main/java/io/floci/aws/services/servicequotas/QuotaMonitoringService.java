package io.floci.aws.services.servicequotas;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.servicequotas.model.AutoManagement;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Automatic Management settings and quota utilization reports, both per account and Region. Floci measures no quota
 * usage: the settings are kept and nothing is notified or adjusted, and a report completes without quotas.
 */
@ApplicationScoped
public class QuotaMonitoringService implements Resettable {

    private static final Duration REPORT_LIFETIME = Duration.ofMinutes(15);

    private final AccountAwareStorageBackend<AutoManagement> settings;
    /** When each report was started, in epoch milliseconds, by its Region and ID. */
    private final AccountAwareStorageBackend<Long> reports;
    private final ServiceQuotasService quotas;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    @Inject
    public QuotaMonitoringService(StorageFactory storageFactory, ServiceQuotasService quotas,
                                  ObjectMapper objectMapper, Clock clock) {
        this.settings = storageFactory.create("servicequotas", "servicequotas-auto-management.json",
                new TypeReference<Map<String, AutoManagement>>() {});
        this.reports = storageFactory.create("servicequotas", "servicequotas-utilization-reports.json",
                new TypeReference<Map<String, Long>>() {});
        this.quotas = quotas;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    public synchronized ObjectNode start(String region, String accountId, JsonNode request) {
        ServiceQuotasRequestShapes.check("StartAutoManagement", request);
        settings.putForAccount(accountId, region, new AutoManagement(JsonNodes.asText(request.path("OptInLevel")),
                JsonNodes.asText(request.path("OptInType")), JsonNodes.asText(request.path("NotificationArn"), null),
                exclusions(request.path("ExclusionList"), Map.of())));
        return objectMapper.createObjectNode();
    }

    /** Changes the settings the request has; an empty exclusion list clears the stored one. */
    public synchronized ObjectNode update(String region, String accountId, JsonNode request) {
        ServiceQuotasRequestShapes.check("UpdateAutoManagement", request);
        AutoManagement current = settings.getForAccount(accountId, region)
                .orElseThrow(QuotaMonitoringService::notStarted);
        settings.putForAccount(accountId, region, new AutoManagement(current.optInLevel(),
                JsonNodes.asText(request.path("OptInType"), current.optInType()),
                JsonNodes.asText(request.path("NotificationArn"), current.notificationArn()),
                exclusions(request.path("ExclusionList"), current.exclusions())));
        return objectMapper.createObjectNode();
    }

    public synchronized ObjectNode stop(String region, String accountId) {
        if (settings.getForAccount(accountId, region).isEmpty()) {
            throw notStarted();
        }
        settings.deleteForAccount(accountId, region);
        return objectMapper.createObjectNode();
    }

    public ObjectNode configuration(String region, String accountId) {
        ObjectNode response = objectMapper.createObjectNode();
        AutoManagement current = settings.getForAccount(accountId, region).orElse(null);
        if (current == null) {
            return response.put("OptInStatus", "DISABLED");
        }
        response.put("OptInLevel", current.optInLevel());
        response.put("OptInType", current.optInType());
        response.put("OptInStatus", "ENABLED");
        if (current.notificationArn() != null) {
            response.put("NotificationArn", current.notificationArn());
        }
        ObjectNode exclusions = response.putObject("ExclusionList");
        current.exclusions().forEach((serviceCode, quotaCodes) -> {
            ArrayNode excluded = exclusions.putArray(serviceCode);
            for (String quotaCode : quotaCodes) {
                ObjectNode quota = excluded.addObject().put("QuotaCode", quotaCode);
                quotas.findQuota(serviceCode, quotaCode).ifPresent(found -> quota.put("QuotaName", found.quotaName()));
            }
        });
        return response;
    }

    public ObjectNode startReport(String region, String accountId) {
        removeExpiredReports();
        String reportId = UUID.randomUUID().toString();
        reports.putForAccount(accountId, region + "/" + reportId, clock.millis());
        return objectMapper.createObjectNode().put("ReportId", reportId).put("Status", "PENDING");
    }

    public ObjectNode report(String region, String accountId, JsonNode request) {
        ServiceQuotasRequestShapes.check("GetQuotaUtilizationReport", request);
        String reportId = JsonNodes.asText(request.path("ReportId"));
        long startedAt = reports.getForAccount(accountId, region + "/" + reportId).filter(started -> !expired(started))
                .orElseThrow(() -> new AwsException("NoSuchResourceException",
                        "The report does not exist or has expired.", 400));
        if (request.hasNonNull("NextToken")) {
            throw new AwsException("InvalidPaginationTokenException", "Invalid NextToken.", 400);
        }
        ObjectNode response = objectMapper.createObjectNode();
        response.put("ReportId", reportId);
        response.put("Status", "COMPLETED");
        response.put("GeneratedAt", startedAt / 1000);
        response.put("TotalCount", 0);
        response.putArray("Quotas");
        return response;
    }

    private void removeExpiredReports() {
        reports.scanAllAccountEntries(key -> true).stream().filter(report -> expired(report.value()))
                .forEach(report -> reports.deleteForAccount(report.accountId(), report.key()));
    }

    private boolean expired(long startedAt) {
        return clock.millis() - startedAt >= REPORT_LIFETIME.toMillis();
    }

    private static Map<String, List<String>> exclusions(JsonNode requested, Map<String, List<String>> current) {
        if (!requested.isObject()) {
            return current;
        }
        Map<String, List<String>> exclusions = new LinkedHashMap<>();
        requested.properties().forEach(entry -> {
            List<String> quotaCodes = new ArrayList<>();
            entry.getValue().forEach(quotaCode -> quotaCodes.add(JsonNodes.asText(quotaCode)));
            exclusions.put(entry.getKey(), quotaCodes);
        });
        return exclusions;
    }

    private static AwsException notStarted() {
        return new AwsException("NoSuchResourceException",
                "Automatic Management is not started for this account and Region.", 400);
    }

    @Override
    public void clear() {
        settings.clear();
        reports.clear();
    }
}
