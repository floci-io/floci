package io.floci.aws.services.rum;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.rum.model.RumMetricDefinition;
import io.floci.aws.services.rum.model.RumMetricsDestination;
import io.floci.aws.testing.ManualClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.spy;

class RumMetricsServiceTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String NAME = "shop";
    private static final Instant NOW = Instant.parse("2026-12-01T00:00:00Z");
    private static final String EXPERIMENT = "arn:aws:evidently:us-east-1:000000000000:project/p/experiment/";
    private static final String ROLE = "arn:aws:iam::000000000000:role/rum";
    private static final String NAVIGATION = "com.amazon.rum.performance_navigation_event";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private StorageFactory storage;
    private CloudWatchMetricsService cloudWatch;
    private RumService monitors;
    private RumMetricsService metrics;
    private RumDataService data;
    private String monitorId;

    @BeforeEach
    void setUp() {
        storage = new InMemoryStorageFactory(ACCOUNT);
        RegionResolver regions = new RegionResolver(REGION, ACCOUNT);
        cloudWatch = new CloudWatchMetricsService(storage, regions);
        monitors = new RumService(storage, regions);
        metrics = new RumMetricsService(storage, monitors, cloudWatch);
        data = new RumDataService(storage, monitors, metrics, mapper, new ManualClock(NOW));
        monitorId = createMonitor();
    }

    @Test
    void anExtendedMetricIsSentToTheRumNamespaceWithItsDimensions() {
        metrics.putDestination(REGION, NAME, cloudWatchRequest());
        assertTrue(create(definition("PerformanceNavigationDuration", "event_details.duration",
                "{'event_type':['" + NAVIGATION + "'],'metadata':{'browserName':['Chrome','Safari']}}",
                "metadata.browserName", "BrowserName").put("UnitLabel", "Milliseconds")).failures().isEmpty());

        send(NAVIGATION, "{'browserName':'Chrome'}", "{'duration':120}");
        send(NAVIGATION, "{'browserName':'Chrome'}", "{'duration':80}");
        send(NAVIGATION, "{'browserName':'Firefox'}", "{'duration':10}");
        send("com.amazon.rum.page_view_event", "{'browserName':'Chrome'}", "{'duration':10}");

        CloudWatchMetricsService.Datapoint point = sum("AWS/RUM", "PerformanceNavigationDuration",
                new Dimension("application_name", NAME), new Dimension("BrowserName", "Chrome"));
        assertEquals(200, point.sum());
        assertEquals(2, point.sampleCount());
        assertEquals("Milliseconds", point.unit());
        assertEquals(1, cloudWatch.listMetrics("AWS/RUM", null, null, REGION).size());
    }

    @Test
    void aCustomMetricCountsItsEventsInItsOwnNamespace() {
        metrics.putDestination(REGION, NAME, cloudWatchRequest());
        create(definition("Visits", null,
                "{'event_type':['my_event'],'event_details':{'url':['amazonaws.com']}}", "event_details.url", "URL")
                .put("Namespace", "PageVisit"));
        create(definition("Clicks", "event_details.clicks", null).put("Namespace", "PageVisit"));

        send("my_event", "{}", "{'url':'amazonaws.com','clicks':3}");
        send("my_event", "{}", "{'url':'amazonaws.com','clicks':'many'}");

        assertEquals(2, sum("RUM/CustomMetrics/PageVisit", "Visits", new Dimension("URL", "amazonaws.com")).sum());
        assertEquals(3, sum("RUM/CustomMetrics/PageVisit", "Clicks").sum());
    }

    @Test
    void aBatchSentAgainIsNotCountedAgain() {
        metrics.putDestination(REGION, NAME, cloudWatchRequest());
        create(definition("All", null, null).put("Namespace", "Mine"));
        ObjectNode batch = batch("my_event", "{}", "{}");
        data.putRumEvents(REGION, monitorId, batch);
        data.putRumEvents(REGION, monitorId, batch);
        assertEquals(1, sum("RUM/CustomMetrics/Mine", "All").sum());
    }

    @Test
    void aBatchSentAgainAfterAMetricFailedIsCountedOnceInEveryMetric() {
        CloudWatchMetricsService failing = spy(cloudWatch);
        metrics = new RumMetricsService(storage, monitors, failing);
        data = new RumDataService(storage, monitors, metrics, mapper, new ManualClock(NOW));
        metrics.putDestination(REGION, NAME, cloudWatchRequest());
        create(definition("First", null, null).put("Namespace", "Mine"),
                definition("Second", null, null).put("Namespace", "Mine"));
        doCallRealMethod().doThrow(new IllegalStateException("no write")).doCallRealMethod().when(failing)
                .publishMetricForAccount(anyString(), anyString(), any(), anyString(), anyString());
        ObjectNode batch = batch("my_event", "{}", "{}");

        assertThrows(IllegalStateException.class, () -> data.putRumEvents(REGION, monitorId, batch));
        data.putRumEvents(REGION, monitorId, batch);

        assertEquals(1, sum("RUM/CustomMetrics/Mine", "First").sum());
        assertEquals(1, sum("RUM/CustomMetrics/Mine", "Second").sum());
    }

    @Test
    void eachDefinitionOfABatchIsCreatedOrRefusedOnItsOwn() {
        metrics.putDestination(REGION, NAME, cloudWatchRequest());
        String errors = "{'event_type':['com.amazon.rum.js_error_event']}";
        String custom = "{'event_type':['e'],'event_details':{'a':['b']}}";
        List<ObjectNode> refused = List.of(
                definition("Visits", null, errors),
                definition("JsErrorCount", null, null),
                definition("JsErrorCount", "event_details.value", errors),
                definition("JsErrorCount", null, "{'event_type':['com.amazon.rum.http_event']}"),
                definition("JsErrorCount", null, errors, "metadata.browserName", "BrowserName"),
                definition("JsErrorCount", null, "{'event_type':['com.amazon.rum.js_error_event'],"
                        + "'metadata':{'browserName':['Chrome']}}", "metadata.browserName", "Browser"),
                definition("JsErrorCount", null, "not json"),
                definition("NavigationToleratedTransaction", null, "{'event_type':['" + NAVIGATION + "']}"),
                definition("A", null, custom).put("Namespace", "AWS/Mine"),
                definition("A", "details.a", custom).put("Namespace", "Mine"),
                definition("A", null, custom, "details.a", "A").put("Namespace", "Mine"),
                definition("A", null, custom, "event_details.b", "B").put("Namespace", "Mine"),
                definition("A", null, "{'details':['b']}").put("Namespace", "Mine"),
                definition("A", null, "{'event_details':{'a':['b']}}").put("Namespace", "Mine"),
                definition("A", null, "{'event_type':['a','b']}").put("Namespace", "Mine"),
                definition("A", null, "['a']").put("Namespace", "Mine"),
                definition("A", null, "{'event_type':['e'],'event_details':{'a':[{'numeric':['gt',1]}]}}")
                        .put("Namespace", "Mine"),
                definition("A", null, "{'event_type':['e'],'event_details':{'a':[{'bogus':1}]}}")
                        .put("Namespace", "Mine"),
                definition("", null, null).put("Namespace", "Mine"),
                mapper.createObjectNode().put("Namespace", "Mine"));
        for (ObjectNode definition : refused) {
            RumMetricsService.BatchResult result = create(definition,
                    definition("JsErrorCount", null, errors).put("Namespace", "AWS/RUM"));
            assertEquals(List.of("ValidationException"),
                    result.failures().stream().map(RumMetricsService.Failure::code).toList(), definition.toString());
            assertEquals(definition, result.failures().getFirst().item());
            assertEquals(1, result.definitions().size());
        }
        assertEquals(refused.size(), definitions().size());
    }

    @Test
    void theTransactionMetricsNeedTheirDurationRange() {
        metrics.putDestination(REGION, NAME, cloudWatchRequest());
        String pattern = "{'event_type':['" + NAVIGATION + "'],'event_details':{'duration':[{'numeric':[%s]}]}}";
        assertTrue(create(
                definition("NavigationSatisfiedTransaction", null, pattern.formatted("'<',2000")),
                definition("NavigationToleratedTransaction", null, pattern.formatted("'>=',2000,'<',8000")),
                definition("NavigationFrustratedTransaction", null, pattern.formatted("'>=',8000")))
                .failures().isEmpty());
        send(NAVIGATION, "{}", "{'duration':2000}");
        assertEquals(List.of("NavigationToleratedTransaction"), cloudWatch.listMetrics("AWS/RUM", null, null, REGION)
                .stream().map(CloudWatchMetricsService.MetricIdentity::metricName).toList());
    }

    @Test
    void definitionsAreUpdatedDeletedAndListedInPages() {
        metrics.putDestination(REGION, NAME, cloudWatchRequest());
        String id = create(definition("A", null, null).put("Namespace", "Mine"),
                definition("B", null, null).put("Namespace", "Mine"),
                definition("C", null, null).put("Namespace", "Mine")).definitions().getFirst().id();
        assertEquals(3, definitions().size());

        ObjectNode update = cloudWatchRequest().put("MetricDefinitionId", id);
        update.set("MetricDefinition", definition("D", null, null).put("Namespace", "Mine"));
        metrics.updateDefinition(REGION, NAME, update);
        assertEquals(List.of("B", "C", "D"), definitions().stream()
                .map(definition -> definition.definition().get("Name").stringValue()).sorted().toList());
        assertCode("ValidationException", () -> metrics.updateDefinition(REGION, NAME, withDefinition(id,
                definition("D", null, null))));
        assertCode("ResourceNotFoundException", () -> metrics.updateDefinition(REGION, NAME, withDefinition("none",
                definition("D", null, null).put("Namespace", "Mine"))));

        // Writing the destination again keeps its definitions.
        metrics.putDestination(REGION, NAME, cloudWatchRequest());
        ObjectNode delete = cloudWatchRequest();
        delete.putArray("MetricDefinitionIds").add(id).add("none");
        RumMetricsService.BatchResult deleted = metrics.deleteDefinitions(REGION, NAME, delete);
        assertEquals(List.of(id), deleted.definitions().stream().map(RumMetricDefinition::id).toList());
        assertEquals("ResourceNotFoundException", deleted.failures().getFirst().code());
        assertEquals(2, definitions().size());
    }

    @Test
    void aDestinationHoldsTwoThousandDefinitionsAndABatchTwoHundred() {
        metrics.putDestination(REGION, NAME, cloudWatchRequest());
        for (int i = 0; i < 10; i++) {
            create(many(200));
        }
        assertCode("ServiceQuotaExceededException", () -> create(many(1)));
        assertCode("ValidationException", () -> create(many(201)));
    }

    @Test
    void destinationsNeedTheMembersOfTheirKind() {
        assertCode("ResourceNotFoundException", () -> create(definition("A", null, null).put("Namespace", "Mine")));
        assertCode("ResourceNotFoundException",
                () -> metrics.deleteDestination(REGION, NAME, cloudWatchRequest()));
        assertCode("ResourceNotFoundException",
                () -> metrics.putDestination(REGION, "another", cloudWatchRequest()));
        assertCode("ValidationException", () -> metrics.putDestination(REGION, NAME, mapper.createObjectNode()));
        assertCode("ValidationException",
                () -> metrics.putDestination(REGION, NAME, cloudWatchRequest().put("IamRoleArn", ROLE)));
        assertCode("ValidationException",
                () -> metrics.putDestination(REGION, NAME, cloudWatchRequest().put("DestinationArn", EXPERIMENT + 1)));
        assertCode("ValidationException",
                () -> metrics.putDestination(REGION, NAME, evidently(1)));
        ObjectNode noArn = evidently(1).put("IamRoleArn", ROLE);
        noArn.remove("DestinationArn");
        assertCode("ValidationException", () -> metrics.putDestination(REGION, NAME, noArn));

        metrics.putDestination(REGION, NAME, evidently(2).put("IamRoleArn", ROLE));
        metrics.putDestination(REGION, NAME, evidently(1).put("IamRoleArn", ROLE));
        metrics.putDestination(REGION, NAME, cloudWatchRequest());
        ObjectNode page = mapper.createObjectNode().put("MaxResults", 2);
        PaginatedResult<RumMetricsDestination> first = metrics.listDestinations(REGION, NAME, page);
        assertEquals(2, first.items().size());
        PaginatedResult<RumMetricsDestination> second = metrics.listDestinations(REGION, NAME,
                page.put("NextToken", first.nextToken()));
        assertEquals(EXPERIMENT + 2, second.items().getFirst().arn());

        metrics.deleteDestination(REGION, NAME, evidently(2));
        assertEquals(2, metrics.listDestinations(REGION, NAME, mapper.createObjectNode()).items().size());
    }

    @Test
    void deletingAMonitorRemovesItsDestinations() {
        metrics.putDestination(REGION, NAME, cloudWatchRequest());
        data.deleteAppMonitor(REGION, NAME);
        createMonitor();
        assertTrue(metrics.listDestinations(REGION, NAME, mapper.createObjectNode()).items().isEmpty());
    }

    private String createMonitor() {
        return monitors.createAppMonitor(REGION, mapper.createObjectNode().put("Name", NAME)
                .put("Domain", "example.com")).getId();
    }

    private List<RumMetricDefinition> definitions() {
        List<RumMetricDefinition> all = new ArrayList<>();
        ObjectNode request = cloudWatchRequest().put("MaxResults", 2);
        String token;
        do {
            PaginatedResult<RumMetricDefinition> page = metrics.getDefinitions(REGION, NAME, request);
            all.addAll(page.items());
            token = page.nextToken();
            request.put("NextToken", token);
        } while (token != null);
        return all;
    }

    private RumMetricsService.BatchResult create(ObjectNode... definitions) {
        ObjectNode request = cloudWatchRequest();
        ArrayNode array = request.putArray("MetricDefinitions");
        List.of(definitions).forEach(array::add);
        return metrics.createDefinitions(REGION, NAME, request);
    }

    private ObjectNode[] many(int count) {
        ObjectNode[] definitions = new ObjectNode[count];
        for (int i = 0; i < count; i++) {
            definitions[i] = definition("A", null, null).put("Namespace", "Mine");
        }
        return definitions;
    }

    private ObjectNode withDefinition(String id, ObjectNode definition) {
        ObjectNode request = cloudWatchRequest().put("MetricDefinitionId", id);
        request.set("MetricDefinition", definition);
        return request;
    }

    private ObjectNode cloudWatchRequest() {
        return mapper.createObjectNode().put("Destination", "CloudWatch");
    }

    private ObjectNode evidently(int experiment) {
        return mapper.createObjectNode().put("Destination", "Evidently").put("DestinationArn", EXPERIMENT + experiment);
    }

    /** A definition of the values that are not null, its pattern written with single quotes. */
    private ObjectNode definition(String name, String valueKey, String pattern, String... dimension) {
        ObjectNode definition = mapper.createObjectNode().put("Name", name);
        if (valueKey != null) {
            definition.put("ValueKey", valueKey);
        }
        if (pattern != null) {
            definition.put("EventPattern", quoted(pattern));
        }
        if (dimension.length > 0) {
            definition.putObject("DimensionKeys").put(dimension[0], dimension[1]);
        }
        return definition;
    }

    private void send(String type, String metadata, String details) {
        data.putRumEvents(REGION, monitorId, batch(type, metadata, details));
    }

    private ObjectNode batch(String type, String metadata, String details) {
        ObjectNode request = mapper.createObjectNode().put("BatchId", UUID.randomUUID().toString());
        request.putObject("AppMonitorDetails");
        request.putObject("UserDetails");
        request.putArray("RumEvents").addObject().put("id", UUID.randomUUID().toString())
                .put("timestamp", NOW.getEpochSecond()).put("type", type).put("metadata", quoted(metadata))
                .put("details", quoted(details));
        return request;
    }

    private CloudWatchMetricsService.Datapoint sum(String namespace, String metric, Dimension... dimensions) {
        List<CloudWatchMetricsService.Datapoint> points = cloudWatch.getMetricStatistics(namespace, metric,
                List.of(dimensions), NOW.minusSeconds(60), NOW.plusSeconds(60), 60, List.of("Sum", "SampleCount"), null, REGION);
        assertEquals(1, points.size(), metric);
        return points.getFirst();
    }

    private static String quoted(String json) {
        return json.replace('\'', '"');
    }

    private static void assertCode(String code, Executable call) {
        assertEquals(code, assertThrows(AwsException.class, call).getErrorCode());
    }
}
