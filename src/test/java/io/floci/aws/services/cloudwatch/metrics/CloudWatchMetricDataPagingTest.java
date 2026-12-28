package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.XmlParser;
import io.floci.aws.services.cloudwatch.metrics.model.MetricDatum;
import io.floci.core.storage.InMemoryStorage;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** How {@code MaxDatapoints} and {@code NextToken} page the results of {@code GetMetricData}. */
class CloudWatchMetricDataPagingTest {

    private static final String REGION = "us-east-1";
    private static final String NAMESPACE = "Paging";
    private static final int DEFAULT_MAX_DATAPOINTS = 100_800;
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final Instant START = Instant.parse("2026-12-01T00:00:00Z");

    private CloudWatchMetricsService service;
    private CloudWatchMetricsJsonHandler json;
    private CloudWatchMetricsQueryHandler query;

    @BeforeEach
    void setUp() {
        service = new CloudWatchMetricsService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver(REGION, "000000000000"));
        json = new CloudWatchMetricsJsonHandler(service, null, null, MAPPER, null, null, null, null, null);
        query = new CloudWatchMetricsQueryHandler(service, null, null, null, null, null, null, null);
    }

    @ParameterizedTest
    @CsvSource(nullValues = "-", value = {
            "true, -, 1", "true, -, 3", "true, TimestampDescending, 4", "true, TimestampAscending, 2",
            "true, TimestampAscending, 5", "false, -, 1", "false, TimestampDescending, 5",
            "false, TimestampAscending, 3"})
    void thePagesTogetherHoldEveryDatapointOnceInTheOrderOfScanBy(boolean overJson, String scanBy, int maxDatapoints)
            throws Exception {
        publish("Depth", 0, 1, 2, 3);
        publish("Age", 2, 5);
        ObjectNode request = request(scanBy);
        Map<String, String> unpaged = merge(List.of(call(overJson, request)));
        assertEquals(List.of("sum", "p90", "empty", "age"), List.copyOf(unpaged.keySet()));

        List<JsonNode> pages = pages(overJson, request.put("MaxDatapoints", maxDatapoints));

        assertEquals(unpaged, merge(pages));
        assertEquals((10 + maxDatapoints - 1) / maxDatapoints, pages.size());
        for (JsonNode page : pages.subList(0, pages.size() - 1)) {
            assertEquals(maxDatapoints, datapoints(page));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aResultIsPartialUntilThePageThatEndsIt(boolean overJson) throws Exception {
        publish("Depth", 0, 1);
        publish("Age", 0);
        List<JsonNode> pages = pages(overJson, request(null).put("MaxDatapoints", 2));

        assertEquals(List.of(
                List.of("sum PartialData [60]", "p90 PartialData [60]", "empty Complete []", "age PartialData []"),
                List.of("sum Complete [0]", "p90 Complete [0]"),
                List.of("age Complete [0]")), pages.stream().map(CloudWatchMetricDataPagingTest::layout).toList());
    }

    @Test
    void aPageTheDatapointsJustFillIsTheLast() throws Exception {
        publish("Depth", 0, 1);

        JsonNode page = call(true, request(null).put("MaxDatapoints", 4));

        assertEquals(4, datapoints(page));
        assertFalse(page.has("NextToken"));
        assertEquals(List.of("sum Complete [60, 0]", "p90 Complete [60, 0]", "empty Complete []", "age Complete []"),
                layout(page));
    }

    /** Seven statistics over ten days of minutes are 100,800 datapoints, the default, and one more metric is over it. */
    @Test
    void aPageHoldsTheDefaultWhenMaxDatapointsIsOmittedOrOutOfRange() throws Exception {
        int[] minutes = new int[DEFAULT_MAX_DATAPOINTS / 7];
        for (int minute = 0; minute < minutes.length; minute++) {
            minutes[minute] = minute;
        }
        publish("Depth", minutes);
        publish("Age", 0);
        ObjectNode request = CloudWatchTestRequests.getMetricData(NAMESPACE, "Depth", START,
                START.plusSeconds(60L * minutes.length), null,
                "Sum", "Average", "Minimum", "Maximum", "SampleCount", "p50", "p90");
        JsonNode exact = call(true, request);
        assertEquals(DEFAULT_MAX_DATAPOINTS, datapoints(exact));
        assertFalse(exact.has("NextToken"));
        addQuery(request, "age", "Age");

        for (Integer maxDatapoints : new Integer[] {null, 0, -1, DEFAULT_MAX_DATAPOINTS + 1}) {
            List<JsonNode> pages = pages(true, request.deepCopy().put("MaxDatapoints", maxDatapoints));
            assertEquals(List.of(DEFAULT_MAX_DATAPOINTS, 1),
                    pages.stream().map(CloudWatchMetricDataPagingTest::datapoints).toList());
        }
    }

    @Test
    void aDatapointPublishedBetweenPagesDoesNotRepeatAnother() throws Exception {
        publish("Depth", 0, 1, 2);
        ObjectNode request = request(null).put("MaxDatapoints", 2);
        String token = call(true, request).path("NextToken").asString();
        publish("Depth", 5);

        assertEquals(List.of("sum PartialData [60]", "p90 PartialData [60]"),
                layout(call(true, request.put("NextToken", token))));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aTokenOfAnotherRequestIsRefused(boolean overJson) throws Exception {
        publish("Depth", 0, 1, 2);
        String token = call(overJson, request(null).put("MaxDatapoints", 1)).path("NextToken").asString();
        ObjectNode otherStart = request(null).put("StartTime", START.plusSeconds(60).getEpochSecond());
        ObjectNode otherEnd = request(null).put("EndTime", START.plusSeconds(120).getEpochSecond());
        ObjectNode otherQueries = request(null);
        addQuery(otherQueries, "more", "Depth");
        ObjectNode otherStat = request(null);
        ((ObjectNode) otherStat.path("MetricDataQueries").get(0).path("MetricStat")).put("Stat", "Average");
        ObjectNode otherLabel = request(null);
        ((ObjectNode) otherLabel.path("MetricDataQueries").get(0)).put("Label", "Renamed");
        ObjectNode otherDimensions = request(null);
        ((ObjectNode) otherDimensions.path("MetricDataQueries").get(0).path("MetricStat").path("Metric"))
                .putArray("Dimensions").addObject().put("Name", "Queue").put("Value", "orders");

        for (ObjectNode other : List.of(request("TimestampAscending"), otherStart, otherEnd, otherQueries, otherStat,
                otherLabel, otherDimensions)) {
            assertInvalidToken(overJson, other, token, REGION);
        }
        assertInvalidToken(overJson, request(null), token, "eu-west-1");
        assertInvalidToken(overJson, request(null), "bogus", REGION);
        // The order it was issued for is the default one, and a page may have another size.
        assertTrue(call(overJson, request("TimestampDescending").put("MaxDatapoints", 3).put("NextToken", token))
                .has("NextToken"));
    }

    @ParameterizedTest
    @CsvSource({"true, abc", "true, 1.5", "false, abc", "false, 1.5"})
    void aMaxDatapointsThatIsNoIntegerIsRefused(boolean overJson, String maxDatapoints) {
        AwsException refused = assertThrows(AwsException.class,
                () -> call(overJson, request(null).put("MaxDatapoints", maxDatapoints)));

        assertEquals("MalformedInput", refused.getErrorCode());
        assertEquals("MaxDatapoints must be an integer.", refused.getMessage());
    }

    @Test
    void aJsonNextTokenThatIsNoStringIsRefused() {
        AwsException refused = assertThrows(AwsException.class,
                () -> call(true, request(null).put("NextToken", 5)));

        assertEquals("MalformedInput", refused.getErrorCode());
        assertEquals("NextToken must be a string.", refused.getMessage());
    }

    private void assertInvalidToken(boolean overJson, ObjectNode request, String token, String region) {
        request.put("NextToken", token);
        AwsException refused = assertThrows(AwsException.class,
                () -> call(overJson, request, region));
        assertEquals("InvalidNextToken", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        assertEquals("Invalid NextToken : " + token, refused.getMessage());
    }

    /** A sum and a percentile of Depth, a metric nothing publishes, and a sum of Age. */
    private static ObjectNode request(String scanBy) {
        ObjectNode request = CloudWatchTestRequests.getMetricData(NAMESPACE, "Depth", START, START.plusSeconds(600),
                scanBy, "Sum", "p90");
        addQuery(request, "empty", "Unpublished");
        addQuery(request, "age", "Age");
        return request;
    }

    private static void addQuery(ObjectNode request, String id, String metricName) {
        JsonNode query = CloudWatchTestRequests.getMetricData(NAMESPACE, metricName, START, START, null, "Sum")
                .path("MetricDataQueries").get(0);
        request.withArray("MetricDataQueries").add(((ObjectNode) query).put("Id", id));
    }

    /** Publishes one datum in each of the given minutes after {@link #START}, its value the minute. */
    private void publish(String metricName, int... minutes) {
        List<MetricDatum> data = new ArrayList<>();
        for (int minute : minutes) {
            MetricDatum datum = new MetricDatum();
            datum.setMetricName(metricName);
            datum.setTimestamp(START.plusSeconds(60L * minute).getEpochSecond());
            datum.setValue(minute);
            data.add(datum);
        }
        service.putMetricData(NAMESPACE, data, REGION);
    }

    private JsonNode call(boolean overJson, ObjectNode request) throws Exception {
        return call(overJson, request, REGION);
    }

    /** The response over either protocol, a Query one in the shape of the JSON one. */
    private JsonNode call(boolean overJson, ObjectNode request, String region) throws Exception {
        if (overJson) {
            return (JsonNode) json.handle("GetMetricData", request, region).getEntity();
        }
        ObjectNode page = MAPPER.createObjectNode();
        ArrayNode results = page.putArray("MetricDataResults");
        try (Response response = query.handle("GetMetricData", CloudWatchTestRequests.toQuery(request), region)) {
            Document document = XmlParser.parseDocument((String) response.getEntity());
            NodeList ids = document.getElementsByTagNameNS("*", "Id");
            for (int index = 0; index < ids.getLength(); index++) {
                Element element = (Element) ids.item(index).getParentNode();
                ObjectNode result = results.addObject().put("Id", ids.item(index).getTextContent()).put("StatusCode",
                        element.getElementsByTagNameNS("*", "StatusCode").item(0).getTextContent());
                ArrayNode timestamps = result.putArray("Timestamps");
                CloudWatchTestRequests.members(element, "Timestamps")
                        .forEach(time -> timestamps.add(Instant.parse(time).getEpochSecond()));
                ArrayNode values = result.putArray("Values");
                CloudWatchTestRequests.members(element, "Values").forEach(value -> values.add(Double.valueOf(value)));
            }
            NodeList token = document.getElementsByTagNameNS("*", "NextToken");
            if (token.getLength() > 0) {
                page.put("NextToken", token.item(0).getTextContent());
            }
        }
        return page;
    }

    /** Every page of {@code request}, as an SDK paginator reads them. */
    private List<JsonNode> pages(boolean overJson, ObjectNode request) throws Exception {
        List<JsonNode> pages = new ArrayList<>();
        ObjectNode next = request.deepCopy();
        do {
            assertTrue(pages.size() < 20, "the pages do not end");
            pages.add(call(overJson, next));
            next.set("NextToken", pages.getLast().get("NextToken"));
        } while (pages.getLast().has("NextToken"));
        return pages;
    }

    /** Each result's timestamps and values over all pages, by Id. */
    private static Map<String, String> merge(List<JsonNode> pages) {
        Map<String, String> merged = new LinkedHashMap<>();
        for (JsonNode page : pages) {
            for (JsonNode result : page.path("MetricDataResults")) {
                StringBuilder points = new StringBuilder();
                for (int index = 0; index < result.path("Timestamps").size(); index++) {
                    points.append(result.path("Timestamps").get(index)).append('=')
                            .append(result.path("Values").get(index)).append(' ');
                }
                merged.merge(result.path("Id").asString(), points.toString(), String::concat);
            }
        }
        return merged;
    }

    private static int datapoints(JsonNode page) {
        int count = 0;
        for (JsonNode result : page.path("MetricDataResults")) {
            assertEquals(result.path("Timestamps").size(), result.path("Values").size());
            count += result.path("Values").size();
        }
        return count;
    }

    /** Each result of a page as its Id, its status and the seconds after {@link #START} of its datapoints. */
    private static List<String> layout(JsonNode page) {
        return page.path("MetricDataResults").valueStream()
                .map(result -> result.path("Id").asString() + " " + result.path("StatusCode").asString() + " "
                        + result.path("Timestamps").valueStream()
                                .map(time -> time.asLong() - START.getEpochSecond()).toList())
                .toList();
    }
}
