package io.floci.aws.services.aps;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.docker.ContainerLogSink;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.aps.model.ScraperLoggingConfiguration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ScraperLogShipperTest {

    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();
    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String SCRAPER = "s-a1b2c3d4-5678-90ab-cdef-000000000001";
    private static final String GROUP_ARN = "arn:aws:logs:us-east-1:000000000000:log-group:scrapers:*";

    // Lines as prom/prometheus:v3.17.0 --agent --log.format=json --log.level=debug logs them.
    private static final String SCRAPE_FAILED = "{\"time\":\"2026-12-20T02:02:18.647327173Z\",\"level\":\"DEBUG\","
            + "\"source\":\"scrape.go:2257\",\"msg\":\"Scrape failed\",\"component\":\"scrape manager\","
            + "\"scrape_pool\":\"pod_exporter\",\"target\":\"http://127.0.0.1:9/metrics\",\"err\":\"Get "
            + "\\\"http://127.0.0.1:9/metrics\\\": dial tcp 127.0.0.1:9: connect: connection refused\"}";
    private static final String WATCH_FAILED = "{\"time\":\"2026-12-20T01:29:01.48788242Z\",\"level\":\"ERROR\","
            + "\"source\":\"reflector.go:227\",\"msg\":\"Failed to watch\",\"component\":\"k8s_client_runtime\","
            + "\"logger\":\"UnhandledError\",\"err\":\"apiserver not ready\",\"type\":\"*v1.Node\"}";
    private static final String SEND_FAILED = "{\"time\":\"2026-12-20T02:02:22.491063791Z\",\"level\":\"WARN\","
            + "\"source\":\"queue_manager.go:2846\",\"msg\":\"Failed to send batch, retrying\",\"component\":\"remote\","
            + "\"remote_name\":\"755eb4\",\"url\":\"http://floci:4566/workspaces/ws-1/api/v1/remote_write\","
            + "\"err\":\"connection refused\"}";
    private static final String TICKED = "{\"time\":\"2026-12-20T02:02:22.459153549Z\",\"level\":\"DEBUG\","
            + "\"msg\":\"runShard timer ticked, sending buffered data\",\"component\":\"remote\"}";
    private static final String STARTED = "{\"time\":\"2026-12-20T02:02:12Z\",\"level\":\"INFO\","
            + "\"msg\":\"Starting Prometheus Agent\"}";

    // Lines as public.ecr.aws/aws-observability/aws-otel-collector:v0.51.0 logs them at debug level in JSON.
    private static final String OTEL_RESOURCE = "\"resource\":{\"service.instance.id\":\"a443a505\","
            + "\"service.name\":\"aws-otel-collector\",\"service.version\":\"v0.51.0\"}";
    private static final String OTEL_SCRAPE_FAILED = "{\"level\":\"debug\",\"ts\":\"2026-12-21T17:50:37.510Z\","
            + "\"msg\":\"Scrape failed\"," + OTEL_RESOURCE + ",\"otelcol.component.id\":\"prometheus\","
            + "\"otelcol.component.kind\":\"receiver\",\"otelcol.signal\":\"metrics\",\"scrape_pool\":\"unreachable\","
            + "\"target\":\"http://127.0.0.1:1/metrics\",\"err\":\"connect: connection refused\"}";
    private static final String OTEL_SCRAPE_WARNED = "{\"level\":\"warn\",\"ts\":\"2026-12-21T17:50:37.510Z\","
            + "\"caller\":\"internal/transaction.go:132\",\"msg\":\"Failed to scrape Prometheus endpoint\","
            + OTEL_RESOURCE + ",\"otelcol.component.id\":\"prometheus\",\"otelcol.component.kind\":\"receiver\","
            + "\"otelcol.signal\":\"metrics\",\"error\":\"connect: connection refused\","
            + "\"target_labels\":\"{instance=\\\"127.0.0.1:1\\\", job=\\\"unreachable\\\"}\"}";
    private static final String OTEL_DNS_FAILED = "{\"level\":\"error\",\"ts\":\"2026-12-21T17:50:29.678Z\","
            + "\"msg\":\"Error refreshing DNS targets\"," + OTEL_RESOURCE + ",\"otelcol.component.id\":\"prometheus\","
            + "\"otelcol.component.kind\":\"receiver\",\"otelcol.signal\":\"metrics\",\"discovery\":\"dns\","
            + "\"config\":\"dns\",\"err\":\"could not resolve\",\"stacktrace\":\"github.com/prometheus\"}";
    private static final String OTEL_EXPORT_FAILED = "{\"level\":\"error\",\"ts\":\"2026-12-21T17:50:54.351Z\","
            + "\"caller\":\"internal/queue_sender.go:50\",\"msg\":\"Exporting failed. Dropping data.\","
            + OTEL_RESOURCE + ",\"otelcol.component.id\":\"otlp_http\",\"otelcol.component.kind\":\"exporter\","
            + "\"otelcol.signal\":\"metrics\",\"error\":\"connection refused\",\"dropped_items\":5}";

    private final ContainerLogStreamer streamer = mock(ContainerLogStreamer.class);
    private final ContainerLogSink sink = mock(ContainerLogSink.class);
    private ApsScraperStore store;
    private ScraperLogShipper shipper;

    @BeforeEach
    void setUp() {
        StorageFactory storageFactory = mock(StorageFactory.class);
        when(storageFactory.create(anyString(), anyString(), any()))
                .thenAnswer(invocation -> AccountAwareStorageBackend.inMemory(ACCOUNT));
        store = new ApsScraperStore(storageFactory);
        shipper = new ScraperLogShipper(streamer, sink, store);
    }

    @Test
    void aFailedScrapeIsACollectorEventInTheShapeTheUserGuideShows() {
        configure("ACTIVE", "[{\"type\":\"COLLECTOR\"}]");

        shipper.ship(ACCOUNT, REGION, SCRAPER, SCRAPE_FAILED);

        ContainerLogSink.Event event = sent(SCRAPER);
        JsonNode body = JSON.readTree(event.message());
        assertEquals("COLLECTOR", body.path("component").asString());
        assertEquals("2026-12-20T02:02:18.647Z", body.path("timestamp").asString());
        assertEquals(SCRAPER, body.path("scrapeConfigId").asString());
        assertEquals("Scrape failed", body.path("message").path("message").asString());
        assertEquals("pod_exporter", body.path("message").path("scrape_pool").asString());
        assertEquals("http://127.0.0.1:9/metrics", body.path("message").path("target").asString());
        assertEquals("Get \"http://127.0.0.1:9/metrics\": dial tcp 127.0.0.1:9: connect: connection refused",
                body.path("message").path("error").asString());
        assertFalse(body.path("message").has("level"));
        assertFalse(body.path("message").has("source"));
        assertEquals(Instant.parse("2026-12-20T02:02:18.647327173Z").toEpochMilli(), event.timestamp());
    }

    @Test
    void aFailedWatchIsAServiceDiscoveryEventAndAFailedSendAnExporterEvent() {
        configure("ACTIVE", "[{\"type\":\"SERVICE_DISCOVERY\"},{\"type\":\"EXPORTER\"}]");

        shipper.ship(ACCOUNT, REGION, SCRAPER, WATCH_FAILED);
        shipper.ship(ACCOUNT, REGION, SCRAPER, SEND_FAILED);

        List<String> components = new ArrayList<>();
        sentEvents(2).forEach(event -> components.add(JSON.readTree(event.message()).path("component").asString()));
        assertEquals(List.of("SERVICE_DISCOVERY", "EXPORTER"), components);
    }

    @Test
    void theCloudWatchCollectorsLinesAreTheSameEventsWithoutItsOwnFields() {
        configure("ACTIVE", "[{\"type\":\"SERVICE_DISCOVERY\"},{\"type\":\"COLLECTOR\"},{\"type\":\"EXPORTER\"}]");

        shipper.ship(ACCOUNT, REGION, SCRAPER, OTEL_SCRAPE_FAILED);
        // The same failed scrape again, as a warning without its scrape pool: one event per failure, as the agent's.
        shipper.ship(ACCOUNT, REGION, SCRAPER, OTEL_SCRAPE_WARNED);
        shipper.ship(ACCOUNT, REGION, SCRAPER, OTEL_DNS_FAILED);
        shipper.ship(ACCOUNT, REGION, SCRAPER, OTEL_EXPORT_FAILED);

        List<JsonNode> events = new ArrayList<>();
        sentEvents(3).forEach(event -> events.add(JSON.readTree(event.message())));
        assertEquals(List.of("COLLECTOR", "SERVICE_DISCOVERY", "EXPORTER"),
                events.stream().map(event -> event.path("component").asString()).toList());
        JsonNode scrape = events.getFirst();
        assertEquals("2026-12-21T17:50:37.510Z", scrape.path("timestamp").asString());
        assertEquals("Scrape failed", scrape.path("message").path("message").asString());
        assertEquals("unreachable", scrape.path("message").path("scrape_pool").asString());
        assertEquals("connect: connection refused", scrape.path("message").path("error").asString());
        assertEquals(List.of("message", "scrape_pool", "target", "error"),
                List.copyOf(scrape.path("message").propertyNames()));
        assertEquals(List.of("message", "discovery", "config", "error"),
                List.copyOf(events.get(1).path("message").propertyNames()));
        assertEquals(5, events.get(2).path("message").path("dropped_items").asInt());
    }

    @Test
    void aComponentTheConfigurationDoesNotNameIsNotSent() {
        configure("ACTIVE", "[{\"type\":\"EXPORTER\"}]");

        shipper.ship(ACCOUNT, REGION, SCRAPER, SCRAPE_FAILED);

        verify(sink, never()).putEvents(anyString(), anyString(), anyString(), anyList(), anyString());
    }

    @Test
    void aConfigurationThatIsNotActiveSendsNothing() {
        configure("CREATION_FAILED", "[{\"type\":\"COLLECTOR\"}]");

        shipper.ship(ACCOUNT, REGION, SCRAPER, SCRAPE_FAILED);

        verify(sink, never()).putEvents(anyString(), anyString(), anyString(), anyList(), anyString());
    }

    @Test
    void otherDebugLinesInfoLinesAndTextAreNotSent() {
        configure("ACTIVE", "[{\"type\":\"SERVICE_DISCOVERY\"},{\"type\":\"COLLECTOR\"},{\"type\":\"EXPORTER\"}]");

        shipper.ship(ACCOUNT, REGION, SCRAPER, TICKED);
        shipper.ship(ACCOUNT, REGION, SCRAPER, STARTED);
        shipper.ship(ACCOUNT, REGION, SCRAPER, "GOMAXPROCS=16");

        verify(sink, never()).putEvents(anyString(), anyString(), anyString(), anyList(), anyString());
    }

    @Test
    void aScraperWithoutALoggingConfigurationSendsNothing() {
        shipper.ship(ACCOUNT, REGION, SCRAPER, SCRAPE_FAILED);

        verify(sink, never()).putEvents(anyString(), anyString(), anyString(), anyList(), anyString());
    }

    @Test
    void theAgentsComponentsMapToAmpsThree() {
        assertEquals("SERVICE_DISCOVERY", ScraperLogShipper.component("discovery manager scrape"));
        assertEquals("SERVICE_DISCOVERY", ScraperLogShipper.component("k8s_client_runtime"));
        assertEquals("EXPORTER", ScraperLogShipper.component("remote"));
        assertEquals("COLLECTOR", ScraperLogShipper.component("scrape manager"));
        assertNull(ScraperLogShipper.component("web"));
        assertNull(ScraperLogShipper.component(null));
    }

    @Test
    void theShipperHandsEachLineToTheWatcherAsItReadsTheCollectorsLog() {
        List<String> watched = new ArrayList<>();
        shipper.follow(ACCOUNT, REGION, SCRAPER, "collector-1", watched::add);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Consumer<String>> observer = ArgumentCaptor.forClass(Consumer.class);
        verify(streamer).observePolled(eq("collector-1"), observer.capture());
        observer.getValue().accept(STARTED);
        assertEquals(List.of(STARTED), watched);
    }

    private void configure(String status, String components) {
        ScraperLoggingConfiguration configuration = new ScraperLoggingConfiguration();
        configuration.setScraperId(SCRAPER);
        configuration.setLogGroupArn(GROUP_ARN);
        configuration.setScraperComponents(components);
        configuration.setStatus(status);
        store.logging().put(ApsScraperStore.key(REGION, SCRAPER), configuration);
    }

    private ContainerLogSink.Event sent(String stream) {
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ContainerLogSink.Event>> events = ArgumentCaptor.forClass(List.class);
        verify(sink).putEvents(eq(ACCOUNT), eq("scrapers"), eq(stream), events.capture(), eq(REGION));
        return events.getValue().getFirst();
    }

    private List<ContainerLogSink.Event> sentEvents(int count) {
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ContainerLogSink.Event>> events = ArgumentCaptor.forClass(List.class);
        verify(sink, times(count)).putEvents(eq(ACCOUNT), eq("scrapers"), eq(SCRAPER),
                events.capture(), eq(REGION));
        List<ContainerLogSink.Event> sent = new ArrayList<>();
        events.getAllValues().forEach(sent::addAll);
        return sent;
    }
}
