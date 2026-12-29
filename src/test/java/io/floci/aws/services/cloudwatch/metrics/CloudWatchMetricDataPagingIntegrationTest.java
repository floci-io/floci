package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.cloudwatch.model.GetMetricDataRequest;
import software.amazon.awssdk.services.cloudwatch.model.GetMetricDataResponse;
import software.amazon.awssdk.services.cloudwatch.model.InvalidNextTokenException;
import software.amazon.awssdk.services.cloudwatch.model.MetricDataQuery;
import software.amazon.awssdk.services.cloudwatch.model.MetricDataResult;
import software.amazon.awssdk.services.cloudwatch.model.MetricDatum;
import software.amazon.awssdk.services.cloudwatch.model.ScanBy;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** How {@code GetMetricData} pages on the wire, read by the AWS SDK's paginator and over Query and JSON. */
@QuarkusTest
class CloudWatchMetricDataPagingIntegrationTest {

    private static final String SCOPE = "AWS4-HMAC-SHA256 Credential=test/20261225/us-east-1/monitoring/aws4_request";

    @TestHTTPResource
    URI endpoint;

    private final String namespace = "Paging/" + UUID.randomUUID();
    private final Instant start = Instant.now().truncatedTo(ChronoUnit.HOURS).minus(1, ChronoUnit.HOURS);

    @BeforeEach
    void publishFivePeriods() {
        try (CloudWatchClient client = client()) {
            client.putMetricData(request -> request.namespace(namespace).metricData(IntStream.range(0, 5)
                    .mapToObj(minute -> MetricDatum.builder().metricName("Depth").value((double) minute)
                            .timestamp(start.plusSeconds(60L * minute)).build()).toList()));
        }
    }

    @ParameterizedTest
    @EnumSource(value = ScanBy.class, names = "UNKNOWN_TO_SDK_VERSION", mode = EnumSource.Mode.EXCLUDE)
    void theSdkPaginatorReadsEveryDatapointOnce(ScanBy scanBy) {
        List<Double> values = scanBy == ScanBy.TIMESTAMP_ASCENDING ? List.of(0.0, 1.0, 2.0, 3.0, 4.0)
                : List.of(4.0, 3.0, 2.0, 1.0, 0.0);
        try (CloudWatchClient client = client()) {
            Map<String, List<Double>> read = new HashMap<>();
            List<Integer> sizes = new ArrayList<>();
            for (GetMetricDataResponse page : client.getMetricDataPaginator(
                    request().toBuilder().scanBy(scanBy).maxDatapoints(3).build())) {
                assertTrue(sizes.size() < 4, "the pages do not end");
                sizes.add(page.metricDataResults().stream().mapToInt(result -> result.values().size()).sum());
                for (MetricDataResult result : page.metricDataResults()) {
                    read.computeIfAbsent(result.id(), id -> new ArrayList<>()).addAll(result.values());
                }
            }
            assertEquals(List.of(3, 3, 3, 1), sizes);
            assertEquals(Map.of("sum", values, "p90", values, "empty", List.of()), read);
        }
    }

    @Test
    void theSdkReadsATokenOfAnotherRequestAsInvalidNextToken() {
        try (CloudWatchClient client = client()) {
            GetMetricDataRequest paged = request().toBuilder().maxDatapoints(3).build();
            String token = client.getMetricData(paged).nextToken();

            assertThrows(InvalidNextTokenException.class, () -> client.getMetricData(
                    paged.toBuilder().scanBy(ScanBy.TIMESTAMP_ASCENDING).nextToken(token).build()));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void queryAndJsonPageAlike(boolean json) {
        ObjectNode request = CloudWatchTestRequests.getMetricData(namespace, "Depth", start, start.plusSeconds(300),
                null, "Sum").put("MaxDatapoints", 3);

        Response first = call(json, request);
        assertEquals("PartialData", member(json, first, "StatusCode"));
        assertEquals(List.of(4.0, 3.0, 2.0), values(json, first));

        Response last = call(json, request.put("NextToken", nextToken(json, first)));
        assertEquals("Complete", member(json, last, "StatusCode"));
        assertEquals(List.of(1.0, 0.0), values(json, last));
        String end = nextToken(json, last);
        assertTrue(end == null || end.isEmpty(), end);
    }

    private static CloudWatchClient client() {
        return AwsTestClients.create(CloudWatchClient.builder(), "test", Region.US_EAST_1);
    }

    private GetMetricDataRequest request() {
        return GetMetricDataRequest.builder().startTime(start).endTime(start.plusSeconds(300))
                .metricDataQueries(query("empty", "Unpublished", "Sum"), query("sum", "Depth", "Sum"),
                        query("p90", "Depth", "p90"))
                .build();
    }

    private MetricDataQuery query(String id, String metricName, String stat) {
        return MetricDataQuery.builder().id(id).metricStat(metricStat -> metricStat
                .metric(metric -> metric.namespace(namespace).metricName(metricName)).period(60).stat(stat)).build();
    }

    private Response call(boolean json, ObjectNode request) {
        Response response = CloudWatchTestRequests.call(endpoint, SCOPE, json, "GetMetricData", request);
        response.then().statusCode(200);
        return response;
    }

    private static String nextToken(boolean json, Response page) {
        return json ? page.jsonPath().getString("NextToken")
                : page.xmlPath().getString("GetMetricDataResponse.GetMetricDataResult.NextToken");
    }

    private static String member(boolean json, Response page, String name) {
        return json ? page.jsonPath().getString("MetricDataResults[0]." + name)
                : page.xmlPath().getString("GetMetricDataResponse.GetMetricDataResult.MetricDataResults.member." + name);
    }

    private static List<Double> values(boolean json, Response page) {
        return json ? page.jsonPath().getList("MetricDataResults[0].Values", Double.class)
                : page.xmlPath().getList(
                        "GetMetricDataResponse.GetMetricDataResult.MetricDataResults.member.Values.member", Double.class);
    }
}
