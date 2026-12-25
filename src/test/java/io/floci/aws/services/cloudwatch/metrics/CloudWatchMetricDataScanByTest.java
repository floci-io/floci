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
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The order {@code ScanBy} gives the datapoints of a {@code GetMetricData} result, over JSON and Query. */
class CloudWatchMetricDataScanByTest {

    private static final String REGION = "us-east-1";
    private static final String NAMESPACE = "ScanBy";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final Instant FIRST = Instant.parse("2026-12-01T10:00:00Z");
    private static final Instant SECOND = FIRST.plusSeconds(60);
    private static final Instant THIRD = FIRST.plusSeconds(120);

    private CloudWatchMetricsJsonHandler json;
    private CloudWatchMetricsQueryHandler query;

    @BeforeEach
    void setUp() {
        CloudWatchMetricsService service = new CloudWatchMetricsService(new InMemoryStorage<>(),
                new InMemoryStorage<>(), new RegionResolver(REGION, "000000000000"));
        json = new CloudWatchMetricsJsonHandler(service, null, null, MAPPER, null, null);
        query = new CloudWatchMetricsQueryHandler(service, null, null, null, null);
        // Published out of order, so neither order can come from the order of publication.
        service.putMetricData(NAMESPACE, List.of(datum(SECOND, 5), datum(FIRST, 9), datum(THIRD, 1)), REGION);
    }

    @ParameterizedTest
    @CsvSource(nullValues = "-", value = {"true, -", "true, TimestampDescending", "false, -", "false, TimestampDescending"})
    void theNewestDatapointComesFirstByDefaultAndWithTimestampDescending(boolean overJson, String scanBy)
            throws Exception {
        for (Result result : getMetricData(overJson, scanBy)) {
            assertEquals(List.of(THIRD, SECOND, FIRST), result.timestamps(), result.id());
            assertEquals(List.of(1.0, 5.0, 9.0), result.values(), result.id());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void theOldestDatapointComesFirstWithTimestampAscending(boolean overJson) throws Exception {
        for (Result result : getMetricData(overJson, "TimestampAscending")) {
            assertEquals(List.of(FIRST, SECOND, THIRD), result.timestamps(), result.id());
            assertEquals(List.of(9.0, 5.0, 1.0), result.values(), result.id());
        }
    }

    @Test
    void aJsonNullScanByIsAnOmittedOne() throws Exception {
        ObjectNode request = request(null);
        request.putNull("ScanBy");

        for (Result result : jsonResults(request)) {
            assertEquals(List.of(THIRD, SECOND, FIRST), result.timestamps(), result.id());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anUnknownScanByIsRefused(boolean overJson) {
        AwsException refused = assertThrows(AwsException.class, () -> getMetricData(overJson, "Bogus"));

        assertEquals("ValidationError", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        assertEquals("1 validation error detected: Value 'Bogus' at 'scanBy' failed to satisfy constraint: "
                + "Member must satisfy enum value set: [TimestampAscending, TimestampDescending]",
                refused.getMessage());
    }

    private record Result(String id, List<Instant> timestamps, List<Double> values) {}

    private List<Result> getMetricData(boolean overJson, String scanBy) throws Exception {
        List<Result> results = overJson ? jsonResults(request(scanBy)) : queryResults(request(scanBy));
        assertEquals(List.of("sum", "p90"), results.stream().map(Result::id).toList());
        return results;
    }

    private List<Result> jsonResults(ObjectNode request) {
        JsonNode body = (JsonNode) json.handle("GetMetricData", request, REGION).getEntity();
        List<Result> results = new ArrayList<>();
        for (JsonNode result : body.path("MetricDataResults")) {
            List<Instant> timestamps = new ArrayList<>();
            result.path("Timestamps").forEach(time -> timestamps.add(Instant.ofEpochSecond(time.asLong())));
            List<Double> values = new ArrayList<>();
            result.path("Values").forEach(value -> values.add(value.asDouble()));
            results.add(new Result(result.path("Id").asString(), timestamps, values));
        }
        return results;
    }

    private List<Result> queryResults(ObjectNode request) throws Exception {
        List<Result> results = new ArrayList<>();
        try (Response response = query.handle("GetMetricData", CloudWatchTestRequests.toQuery(request), REGION)) {
            NodeList ids = XmlParser.parseDocument((String) response.getEntity()).getElementsByTagNameNS("*", "Id");
            for (int index = 0; index < ids.getLength(); index++) {
                Element result = (Element) ids.item(index).getParentNode();
                results.add(new Result(ids.item(index).getTextContent(),
                        members(result, "Timestamps").stream().map(Instant::parse).toList(),
                        members(result, "Values").stream().map(Double::valueOf).toList()));
            }
        }
        return results;
    }

    private static List<String> members(Element result, String list) {
        NodeList members = ((Element) result.getElementsByTagNameNS("*", list).item(0))
                .getElementsByTagNameNS("*", "member");
        List<String> texts = new ArrayList<>();
        for (int index = 0; index < members.getLength(); index++) {
            texts.add(members.item(index).getTextContent());
        }
        return texts;
    }

    /** A sum and a percentile of the same metric, which the service reads in two different ways. */
    private static ObjectNode request(String scanBy) {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("StartTime", FIRST.toString());
        request.put("EndTime", THIRD.plusSeconds(60).toString());
        if (scanBy != null) {
            request.put("ScanBy", scanBy);
        }
        request.putArray("MetricDataQueries").add(metricQuery("sum", "Sum")).add(metricQuery("p90", "p90"));
        return request;
    }

    private static ObjectNode metricQuery(String id, String stat) {
        ObjectNode metricQuery = MAPPER.createObjectNode().put("Id", id);
        ObjectNode metricStat = metricQuery.putObject("MetricStat").put("Period", 60).put("Stat", stat);
        metricStat.putObject("Metric").put("Namespace", NAMESPACE).put("MetricName", "Depth");
        return metricQuery;
    }

    private static MetricDatum datum(Instant time, double value) {
        MetricDatum datum = new MetricDatum();
        datum.setMetricName("Depth");
        datum.setTimestamp(time.getEpochSecond());
        datum.setValue(value);
        return datum;
    }
}
