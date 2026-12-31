package io.floci.aws.services.rum;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.rum.model.RumEvent;
import io.floci.aws.testing.KeptPrincipalFixture;
import io.floci.aws.testing.ManualClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RumDataServiceTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String NAME = "shop";
    private static final Instant NOW = Instant.parse("2026-12-01T00:00:00Z");
    private static final String POLICY = "{\"Version\":\"2012-10-17\",\"Statement\":[]}";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final ManualClock clock = new ManualClock(NOW);
    private RumService monitors;
    private RumDataService data;
    private String monitorId;

    @BeforeEach
    void setUp() {
        StorageFactory storage = new InMemoryStorageFactory(ACCOUNT);
        RegionResolver regions = new RegionResolver(REGION, ACCOUNT);
        monitors = new RumService(storage, regions);
        data = new RumDataService(storage, monitors, new RumMetricsService(storage, monitors,
                new CloudWatchMetricsService(storage, regions)), mapper, clock);
        monitorId = monitors.createAppMonitor(REGION, mapper.createObjectNode().put("Name", NAME)
                .put("Domain", "example.com")).getId();
    }

    @Test
    void anEventCarriesTheBatchsAttributesUnlessItsOwnMetadataHasThem() {
        ObjectNode batch = batch(event("page_view", NOW, "{\"browserName\":\"Firefox\"}"));
        batch.put("SessionMetadata", "{\"browserName\":\"Chrome\",\"osName\":\"Linux\"}");
        data.putRumEvents(REGION, monitorId, batch);

        RumEvent stored = read(mapper.createObjectNode()).items().getFirst();
        assertEquals("{\"browserName\":\"Firefox\",\"osName\":\"Linux\"}", stored.event().get("metadata").toString());
        assertEquals("page_view", stored.event().get("event_type").stringValue());
        assertEquals(NOW.toEpochMilli(), stored.event().get("event_timestamp").longValue());
        assertEquals(monitorId, stored.event().get("application_id").stringValue());
        assertEquals("{\"duration\":12}", stored.event().get("event_details").toString());
    }

    @Test
    void filtersMatchAnyOfTheirValuesAndInvertExcludes() {
        data.putRumEvents(REGION, monitorId, batch(
                event("page_view", NOW, "{\"browserName\":\"Chrome\",\"countryCode\":\"US\"}"),
                event("page_view", NOW, "{\"browserName\":\"Firefox\",\"countryCode\":\"US\"}"),
                event("js_error", NOW, "{\"browserName\":\"Safari\",\"countryCode\":\"DE\"}")));

        assertEquals(List.of("Chrome", "Firefox"), browsers(filter("Browser", "Chrome", "Firefox")));
        assertEquals(List.of("Safari"), browsers(filter("EventType", "js_error")));
        assertEquals(List.of("Firefox", "Safari"), browsers(filter("Invert", "Chrome")));
        ObjectNode both = filter("Country", "US");
        both.withArray("Filters").addObject().put("Name", "Invert").putArray("Values").add("Chrome");
        assertEquals(List.of("Firefox"), browsers(both));
        assertCode("ValidationException", () -> read(filter("Colour", "red")));
    }

    @Test
    void eventsArePagedInTimeOrderWithinTheRange() {
        for (int minute = 4; minute >= 0; minute--) {
            data.putRumEvents(REGION, monitorId, batch(event("e" + minute, NOW.minusSeconds(60L * minute), "{}")));
        }
        List<String> types = new ArrayList<>();
        ObjectNode request = mapper.createObjectNode().put("MaxResults", 2);
        String token;
        do {
            PaginatedResult<RumEvent> page = read(request);
            page.items().forEach(event -> types.add(event.event().get("event_type").stringValue()));
            token = page.nextToken();
            request.put("NextToken", token);
        } while (token != null);
        assertEquals(List.of("e4", "e3", "e2", "e1", "e0"), types);

        ObjectNode range = mapper.createObjectNode();
        range.putObject("TimeRange").put("After", NOW.minusSeconds(180).toEpochMilli())
                .put("Before", NOW.minusSeconds(60).toEpochMilli());
        assertEquals(3, data.getAppMonitorData(REGION, NAME, range).items().size());
    }

    @Test
    void eventsAreKeptForThirtyDays() {
        data.putRumEvents(REGION, monitorId, batch(event("old", NOW, "{}")));
        clock.advance(Duration.ofDays(30));
        assertEquals(1, read(mapper.createObjectNode()).items().size());
        assertEquals(0, data.deleteExpiredEvents());
        clock.advance(Duration.ofMillis(1));
        assertTrue(read(mapper.createObjectNode()).items().isEmpty());
        assertEquals(1, data.deleteExpiredEvents());

        data.putRumEvents(REGION, monitorId, batch(event("late", NOW, "{}")));
        assertEquals(0, data.deleteExpiredEvents());
    }

    @Test
    void anEventIsReplacedOnlyByItsOwnBatchSentAgain() {
        ObjectNode event = event("page_view", NOW, "{}");
        ObjectNode batch = batch(event);
        data.putRumEvents(REGION, monitorId, batch);
        data.putRumEvents(REGION, monitorId, batch);
        assertEquals(1, read(mapper.createObjectNode()).items().size());
        data.putRumEvents(REGION, monitorId, batch(event));
        assertEquals(2, read(mapper.createObjectNode()).items().size());
    }

    @Test
    void aBatchForAnUnknownMonitorOrWithABadEventStoresNothing() {
        assertCode("ResourceNotFoundException", () -> data.putRumEvents(REGION, UUID.randomUUID().toString(),
                batch(event("page_view", NOW, "{}"))));
        assertCode("ValidationException", () -> data.putRumEvents(REGION, monitorId,
                batch(event("page_view", NOW, "{}"), event("page_view", NOW, "not json"))));
        assertTrue(read(mapper.createObjectNode()).items().isEmpty());
    }

    /** An app monitor policy keeps each role or user it names by unique id ({@link KeptPrincipalFixture}). */
    @Test
    void anAppMonitorPolicyKeepsItsPrincipalsByUniqueId(@TempDir Path dir) {
        KeptPrincipalFixture fixture = new KeptPrincipalFixture(dir);
        data.useIamService(fixture.iam());
        String document = KeptPrincipalFixture.policy("rum:PutRumEvents", "*");
        assertEquals(document, data.putResourcePolicy(REGION, NAME, policy(document)).document());

        String kept = fixture.recreateRole(document);
        assertEquals(kept, data.getResourcePolicy(REGION, NAME).document());
        assertEquals(kept, data.deleteResourcePolicy(REGION, NAME, null).document());
    }

    @Test
    void anAssignedPolicyRevisionGuardsLaterChanges() {
        assertCode("PolicyNotFoundException", () -> data.getResourcePolicy(REGION, NAME));
        assertNull(data.putResourcePolicy(REGION, NAME, policy(POLICY)).revisionId());
        data.putResourcePolicy(REGION, NAME, policy(POLICY).put("PolicyRevisionId", "one"));

        assertCode("InvalidPolicyRevisionIdException", () -> data.putResourcePolicy(REGION, NAME, policy(POLICY)));
        assertCode("InvalidPolicyRevisionIdException", () -> data.deleteResourcePolicy(REGION, NAME, "two"));
        assertEquals("one", data.getResourcePolicy(REGION, NAME).revisionId());
        data.deleteResourcePolicy(REGION, NAME, "one");
        assertCode("PolicyNotFoundException", () -> data.deleteResourcePolicy(REGION, NAME, null));
    }

    @Test
    void aMalformedOrOversizedPolicyIsRefused() {
        for (String document : List.of("not json", "[]", "{}", "{\"Statement\":null}", "{\"Statement\":\"all\"}",
                "{\"Statement\":[\"all\"]}")) {
            assertCode("MalformedPolicyDocumentException",
                    () -> data.putResourcePolicy(REGION, NAME, policy(document)));
        }
        assertCode("PolicySizeLimitExceededException",
                () -> data.putResourcePolicy(REGION, NAME, policy(POLICY + " ".repeat(4096))));
    }

    @Test
    void deletingAMonitorRemovesItsEventsAndPolicy() {
        data.putRumEvents(REGION, monitorId, batch(event("page_view", NOW, "{}")));
        data.putResourcePolicy(REGION, NAME, policy(POLICY));
        data.deleteAppMonitor(REGION, NAME);
        monitors.createAppMonitor(REGION, mapper.createObjectNode().put("Name", NAME).put("Domain", "example.com"));

        assertTrue(read(mapper.createObjectNode()).items().isEmpty());
        assertCode("PolicyNotFoundException", () -> data.getResourcePolicy(REGION, NAME));
    }

    @Test
    void tagsAreChangedByTheMonitorsOwnArn() {
        String arn = monitors.findAppMonitorArn(REGION, monitorId).orElseThrow();
        assertEquals("arn:aws:rum:us-east-1:000000000000:appmonitor/shop", arn);
        assertEquals(Map.of(), monitors.listTags(REGION, arn));
        monitors.tagResource(REGION, arn, Map.of("team", "web", "stage", "dev"));
        monitors.untagResource(REGION, arn, List.of("stage"));
        assertEquals(Map.of("team", "web"), monitors.listTags(REGION, arn));
        assertCode("ResourceNotFoundException", () -> monitors.listTags(REGION, arn.replace(ACCOUNT, "111111111111")));
    }

    private PaginatedResult<RumEvent> read(ObjectNode request) {
        if (!request.has("TimeRange")) {
            request.putObject("TimeRange").put("After", 0);
        }
        return data.getAppMonitorData(REGION, NAME, request);
    }

    private List<String> browsers(ObjectNode request) {
        return read(request).items().stream()
                .map(event -> event.event().at("/metadata/browserName").stringValue()).sorted().toList();
    }

    private ObjectNode filter(String name, String... values) {
        ObjectNode request = mapper.createObjectNode();
        ObjectNode filter = request.putArray("Filters").addObject().put("Name", name);
        List.of(values).forEach(filter.putArray("Values")::add);
        return request;
    }

    private ObjectNode policy(String document) {
        return mapper.createObjectNode().put("PolicyDocument", document);
    }

    private ObjectNode batch(ObjectNode... events) {
        ObjectNode request = mapper.createObjectNode().put("BatchId", UUID.randomUUID().toString());
        request.putObject("AppMonitorDetails").put("version", "1.0.0");
        request.putObject("UserDetails").put("sessionId", UUID.randomUUID().toString());
        List.of(events).forEach(request.putArray("RumEvents")::add);
        return request;
    }

    private ObjectNode event(String type, Instant time, String metadata) {
        return mapper.createObjectNode().put("id", UUID.randomUUID().toString())
                .put("timestamp", time.getEpochSecond()).put("type", type).put("metadata", metadata)
                .put("details", "{\"duration\":12}");
    }

    private static void assertCode(String code, Executable call) {
        assertEquals(code, assertThrows(AwsException.class, call).getErrorCode());
    }
}
