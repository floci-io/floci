package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.cloudwatch.model.MetricDataResult;
import software.amazon.awssdk.services.cloudwatch.model.MetricDatum;
import software.amazon.awssdk.services.cloudwatch.model.ScanBy;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The order {@code ScanBy} gives the datapoints of a {@code GetMetricData} result, on the wire. */
@QuarkusTest
class CloudWatchMetricDataScanByIntegrationTest {

    private static final String SCOPE = "AWS4-HMAC-SHA256 Credential=test/20261225/us-east-1/monitoring/aws4_request";

    @TestHTTPResource
    URI endpoint;

    private final String namespace = "ScanBy/" + UUID.randomUUID();
    private final Instant first = Instant.now().truncatedTo(ChronoUnit.HOURS).minus(1, ChronoUnit.HOURS);
    private final Instant second = first.plusSeconds(60);
    private final Instant third = first.plusSeconds(120);

    @Test
    void theSdkReadsTheNewestDatapointFirstUnlessItAsksForTimestampAscending() {
        try (CloudWatchClient client = AwsTestClients.create(CloudWatchClient.builder(), "test", Region.US_EAST_1)) {
            putThreePeriods(client);

            for (ScanBy newestFirst : new ScanBy[] {null, ScanBy.TIMESTAMP_DESCENDING}) {
                MetricDataResult result = getMetricData(client, newestFirst);
                assertEquals(List.of(third, second, first), result.timestamps());
                assertEquals(List.of(3.0, 2.0, 1.0), result.values());
            }
            MetricDataResult oldestFirst = getMetricData(client, ScanBy.TIMESTAMP_ASCENDING);
            assertEquals(List.of(first, second, third), oldestFirst.timestamps());
            assertEquals(List.of(1.0, 2.0, 3.0), oldestFirst.values());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void queryAndJsonAnswerInTheOrderOfScanBy(boolean json) {
        try (CloudWatchClient client = AwsTestClients.create(CloudWatchClient.builder(), "test", Region.US_EAST_1)) {
            putThreePeriods(client);
        }

        assertEquals(List.of(3.0, 2.0, 1.0), values(json, getMetricData(json, null)));
        assertEquals(List.of(3.0, 2.0, 1.0), values(json, getMetricData(json, "TimestampDescending")));
        assertEquals(List.of(1.0, 2.0, 3.0), values(json, getMetricData(json, "TimestampAscending")));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anUnknownScanByIsRefused(boolean json) {
        CloudWatchTestRequests.assertValidationError(getMetricData(json, "Bogus"), json,
                "1 validation error detected: Value 'Bogus' at 'scanBy' failed to satisfy constraint: "
                        + "Member must satisfy enum value set: [TimestampAscending, TimestampDescending]");
    }

    private void putThreePeriods(CloudWatchClient client) {
        client.putMetricData(request -> request.namespace(namespace).metricData(
                MetricDatum.builder().metricName("Depth").timestamp(first).value(1.0).build(),
                MetricDatum.builder().metricName("Depth").timestamp(second).value(2.0).build(),
                MetricDatum.builder().metricName("Depth").timestamp(third).value(3.0).build()));
    }

    private MetricDataResult getMetricData(CloudWatchClient client, ScanBy scanBy) {
        return client.getMetricData(request -> request.startTime(first).endTime(third.plusSeconds(60)).scanBy(scanBy)
                .metricDataQueries(query -> query.id("depth").metricStat(stat -> stat
                        .metric(metric -> metric.namespace(namespace).metricName("Depth"))
                        .period(60).stat("Sum")))).metricDataResults().getFirst();
    }

    private Response getMetricData(boolean json, String scanBy) {
        Map<String, Object> body = new HashMap<>(Map.of(
                "StartTime", json ? first.getEpochSecond() : first.toString(),
                "EndTime", json ? third.getEpochSecond() + 60 : third.plusSeconds(60).toString(),
                "MetricDataQueries", List.of(Map.of("Id", "depth", "MetricStat", Map.of(
                        "Metric", Map.of("Namespace", namespace, "MetricName", "Depth"),
                        "Period", 60, "Stat", "Sum")))));
        if (scanBy != null) {
            body.put("ScanBy", scanBy);
        }
        if (json) {
            return CloudWatchTestRequests.call(endpoint, SCOPE, true, "GetMetricData", body);
        }
        JsonNode members = JacksonConfig.jsonMapper().valueToTree(body);
        Map<String, String> parameters = new HashMap<>();
        CloudWatchTestRequests.toQuery(members).forEach((name, values) -> parameters.put(name, values.getFirst()));
        return CloudWatchTestRequests.call(endpoint, SCOPE, false, "GetMetricData", parameters);
    }

    private static List<Double> values(boolean json, Response response) {
        response.then().statusCode(200);
        return json ? response.jsonPath().getList("MetricDataResults[0].Values", Double.class)
                : response.xmlPath().getList(
                        "GetMetricDataResponse.GetMetricDataResult.MetricDataResults.member.Values.member", Double.class);
    }
}
