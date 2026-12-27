package io.floci.aws.services.servicequotas;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.ManualClock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class QuotaMonitoringServiceTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String NOTIFICATIONS = "arn:aws:notifications::111122223333:configuration/abc123";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final ManualClock clock = new ManualClock(Instant.parse("2026-12-26T00:00:00Z"));
    private final InMemoryStorageFactory storage = new InMemoryStorageFactory(ACCOUNT);
    private final QuotaMonitoringService monitoring = new QuotaMonitoringService(storage,
            new ServiceQuotasService(storage, mapper, ServiceQuotasServiceTest.defaultConfig()), mapper, clock);

    private static void assertRefused(String code, Executable call) {
        assertEquals(code, assertThrows(AwsException.class, call).getErrorCode());
    }

    @Test
    void settingsAreKeptUntilStopped() {
        assertEquals("{\"OptInStatus\":\"DISABLED\"}", monitoring.configuration(REGION, ACCOUNT).toString());
        assertRefused("NoSuchResourceException", () -> monitoring.stop(REGION, ACCOUNT));
        assertRefused("NoSuchResourceException",
                () -> monitoring.update(REGION, ACCOUNT, mapper.createObjectNode().put("OptInType", "NotifyOnly")));

        ObjectNode start = mapper.createObjectNode().put("OptInLevel", "ACCOUNT").put("OptInType", "NotifyOnly")
                .put("NotificationArn", NOTIFICATIONS);
        start.putObject("ExclusionList").putArray("codebuild").add("L-2DC20C30").add("L-12345678");
        monitoring.start(REGION, ACCOUNT, start);
        JsonNode stored = monitoring.configuration(REGION, ACCOUNT);
        assertEquals("ENABLED", stored.path("OptInStatus").asString());
        assertEquals(NOTIFICATIONS, stored.path("NotificationArn").asString());
        JsonNode excluded = stored.path("ExclusionList").path("codebuild");
        assertEquals("Concurrently running builds", excluded.get(0).path("QuotaName").asString());
        assertEquals("L-12345678", excluded.get(1).path("QuotaCode").asString());
        assertTrue(excluded.get(1).path("QuotaName").isMissingNode());
        assertEquals("DISABLED", monitoring.configuration("eu-west-1", ACCOUNT).path("OptInStatus").asString());

        monitoring.update(REGION, ACCOUNT, mapper.createObjectNode().put("OptInType", "NotifyAndAdjust"));
        stored = monitoring.configuration(REGION, ACCOUNT);
        assertEquals("NotifyAndAdjust", stored.path("OptInType").asString());
        assertEquals(NOTIFICATIONS, stored.path("NotificationArn").asString());
        assertEquals(2, stored.path("ExclusionList").path("codebuild").size());

        ObjectNode cleared = mapper.createObjectNode();
        cleared.putObject("ExclusionList");
        monitoring.update(REGION, ACCOUNT, cleared);
        assertTrue(monitoring.configuration(REGION, ACCOUNT).path("ExclusionList").isEmpty());

        monitoring.stop(REGION, ACCOUNT);
        assertEquals("DISABLED", monitoring.configuration(REGION, ACCOUNT).path("OptInStatus").asString());
        assertRefused("IllegalArgumentException", () -> monitoring.start(REGION, ACCOUNT,
                mapper.createObjectNode().put("OptInLevel", "ORGANIZATION").put("OptInType", "NotifyOnly")));
    }

    @Test
    void aReportIsReadInItsAccountAndRegionForFifteenMinutes() {
        String id = monitoring.startReport(REGION, ACCOUNT).path("ReportId").asString();
        JsonNode request = mapper.createObjectNode().put("ReportId", id);
        clock.advance(Duration.ofMinutes(14));
        JsonNode report = monitoring.report(REGION, ACCOUNT, request);
        assertEquals("COMPLETED", report.path("Status").asString());
        assertEquals(0, report.path("TotalCount").asInt());
        assertTrue(report.path("Quotas").isEmpty());
        assertRefused("NoSuchResourceException", () -> monitoring.report("eu-west-1", ACCOUNT, request));
        assertRefused("NoSuchResourceException", () -> monitoring.report(REGION, "111122223333", request));
        assertRefused("InvalidPaginationTokenException", () -> monitoring.report(REGION, ACCOUNT,
                mapper.createObjectNode().put("ReportId", id).put("NextToken", "MQ==")));
        clock.advance(Duration.ofMinutes(1));
        assertRefused("NoSuchResourceException", () -> monitoring.report(REGION, ACCOUNT, request));
    }

    @Test
    void aReportOutlivesARestart() {
        JsonNode request = mapper.createObjectNode()
                .set("ReportId", monitoring.startReport(REGION, ACCOUNT).path("ReportId"));
        clock.advance(Duration.ofMinutes(14));

        QuotaMonitoringService restarted = new QuotaMonitoringService(storage,
                new ServiceQuotasService(storage, mapper, ServiceQuotasServiceTest.defaultConfig()), mapper, clock);

        assertEquals("COMPLETED", restarted.report(REGION, ACCOUNT, request).path("Status").asString());
        clock.advance(Duration.ofMinutes(1));
        restarted.startReport(REGION, ACCOUNT);
        assertRefused("NoSuchResourceException", () -> restarted.report(REGION, ACCOUNT, request));
    }
}
