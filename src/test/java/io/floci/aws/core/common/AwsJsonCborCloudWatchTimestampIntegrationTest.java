package io.floci.aws.core.common;

import io.floci.aws.services.cloudwatch.metrics.CloudWatchTestRequests;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression guard for the exact bug this repo's own {@code AwsJsonCborSerializerTest}
 * originally introduced while fixing floci-io/floci#2368: scaling smithy-rpc-v2-cbor
 * timestamps to milliseconds (correct for the legacy {@code application/x-amz-cbor-1.1}
 * dialect, per the same issue) broke CloudWatch Metrics, whose {@code PutMetricData}/
 * {@code GetMetricStatistics} round-trip a {@code Timestamp} field over the
 * smithy-rpc-v2-cbor protocol - which uses RFC 8949's plain, unscaled epoch-seconds
 * tag(1) convention. A wrongly-scaled timestamp lands outside any query window, so
 * {@code GetMetricStatistics} silently returns zero datapoints (matches the real Go SDK
 * compat test failure this was caught by, {@code TestCloudWatch/GetMetricStatistics}
 * asserting {@code Datapoints} non-empty).
 * <p>
 * Drives the real HTTP endpoint end-to-end via the same {@code
 * POST /service/GraniteServiceVersion20100801/operation/{action}} routing
 * {@link SmithyRpcV2RoutingIntegrationTest#cloudWatchRoutesViaGraniteServiceName} uses,
 * with request bodies built via {@link AwsJsonCborController#nodeToSmithyCbor} - the
 * correct (unscaled) encoder for this protocol - so this test would fail the same way
 * the real regression did if that scaling were ever mistakenly reapplied here.
 */
@QuarkusTest
class AwsJsonCborCloudWatchTimestampIntegrationTest {

    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();
    private static final ObjectMapper CBOR = JacksonConfig.cborMapper();

    @Test
    void getMetricStatisticsFindsADatapointPublishedJustNow() throws Exception {
        String namespace = "CborRpcV2TimestampTest-" + System.nanoTime();
        Instant now = Instant.now();

        ObjectNode putRequest = JSON.createObjectNode();
        putRequest.put("Namespace", namespace);
        ArrayNode metricData = putRequest.putArray("MetricData");
        ObjectNode datum = metricData.addObject();
        datum.put("MetricName", "RequestCount");
        datum.put("Value", 42.0);
        datum.put("Unit", "Count");
        datum.put("Timestamp", now.getEpochSecond());
        rpcV2Call("PutMetricData", putRequest);

        ObjectNode statsRequest = JSON.createObjectNode();
        statsRequest.put("Namespace", namespace);
        statsRequest.put("MetricName", "RequestCount");
        statsRequest.put("StartTime", now.minusSeconds(300).getEpochSecond());
        statsRequest.put("EndTime", now.plusSeconds(60).getEpochSecond());
        statsRequest.put("Period", 60);
        statsRequest.putArray("Statistics").add("Sum");
        JsonNode statsResponse = rpcV2Call("GetMetricStatistics", statsRequest);

        // Before this fix, a stray millisecond-scaling of "Timestamp" here would have
        // stored the datapoint far outside [StartTime, EndTime], and this would be 0 -
        // exactly the real Go SDK compat test failure this class guards against.
        assertFalse(statsResponse.path("Datapoints").isEmpty(),
                "GetMetricStatistics must find the datapoint just published: " + statsResponse);

        // Not an exact match: CloudWatch buckets a datapoint's own returned Timestamp
        // to the start of its Period (60s here), so it legitimately differs from the
        // submitted value by up to one period - a real, unrelated behaviour, not this
        // fix's concern. What this DOES still catch: a 1000x scale error would push the
        // value thousands of years away, far outside this window.
        JsonNode datapoint = statsResponse.path("Datapoints").get(0);
        long bucketedEpochSecond = datapoint.path("Timestamp").asLong();
        long driftSeconds = Math.abs(now.getEpochSecond() - bucketedEpochSecond);
        assertTrue(driftSeconds <= 60,
                "the round-tripped Timestamp must stay in plain epoch seconds, unscaled (drifted "
                        + driftSeconds + "s): " + datapoint);
    }

    @Test
    void getMetricDataAnswersInTheOrderOfScanBy() throws Exception {
        String namespace = "CborRpcV2ScanBy-" + System.nanoTime();
        Instant older = Instant.now().truncatedTo(ChronoUnit.MINUTES).minusSeconds(600);
        Instant newer = older.plusSeconds(60);
        ObjectNode putRequest = JSON.createObjectNode();
        putRequest.put("Namespace", namespace);
        ArrayNode metricData = putRequest.putArray("MetricData");
        metricData.addObject().put("MetricName", "Depth").put("Value", 1.0).put("Timestamp", older.getEpochSecond());
        metricData.addObject().put("MetricName", "Depth").put("Value", 2.0).put("Timestamp", newer.getEpochSecond());
        rpcV2Call("PutMetricData", putRequest);

        assertDatapoints(List.of(newer, older), List.of(2.0, 1.0), rpcV2Call("GetMetricData",
                CloudWatchTestRequests.getMetricData(namespace, "Depth", older, newer.plusSeconds(60), null, "Sum")));
        assertDatapoints(List.of(older, newer), List.of(1.0, 2.0), rpcV2Call("GetMetricData",
                CloudWatchTestRequests.getMetricData(namespace, "Depth", older, newer.plusSeconds(60),
                        "TimestampAscending", "Sum")));
    }

    @Test
    void getMetricDataPagesWithMaxDatapointsAndNextToken() throws Exception {
        String namespace = "CborRpcV2Paging-" + System.nanoTime();
        Instant older = Instant.now().truncatedTo(ChronoUnit.MINUTES).minusSeconds(600);
        Instant newer = older.plusSeconds(60);
        ObjectNode putRequest = JSON.createObjectNode();
        putRequest.put("Namespace", namespace);
        ArrayNode metricData = putRequest.putArray("MetricData");
        metricData.addObject().put("MetricName", "Depth").put("Value", 1.0).put("Timestamp", older.getEpochSecond());
        metricData.addObject().put("MetricName", "Depth").put("Value", 2.0).put("Timestamp", newer.getEpochSecond());
        rpcV2Call("PutMetricData", putRequest);
        ObjectNode request = CloudWatchTestRequests.getMetricData(namespace, "Depth", older, newer.plusSeconds(60),
                null, "Sum").put("MaxDatapoints", 1);

        JsonNode first = rpcV2Call("GetMetricData", request);
        assertDatapoints(List.of(newer), List.of(2.0), first);
        assertEquals("PartialData", first.path("MetricDataResults").get(0).path("StatusCode").asString());

        JsonNode last = rpcV2Call("GetMetricData", request.put("NextToken", first.path("NextToken").asString()));
        assertDatapoints(List.of(older), List.of(1.0), last);
        assertEquals("Complete", last.path("MetricDataResults").get(0).path("StatusCode").asString());
        assertFalse(last.has("NextToken"), last.toString());
    }

    private static void assertDatapoints(List<Instant> timestamps, List<Double> values, JsonNode response) {
        JsonNode result = response.path("MetricDataResults").get(0);
        assertEquals(timestamps, result.path("Timestamps").valueStream()
                .map(time -> Instant.ofEpochSecond(time.asLong())).toList(), response.toString());
        assertEquals(values, result.path("Values").valueStream().map(JsonNode::asDouble).toList(), response.toString());
    }

    // CloudWatch is awsQueryCompatible: the header keeps the Query code while the body names
    // the model shape, which is what the AWS SDK v2 uses to pick the typed exception.
    @Test
    void putMetricDataWithoutMetricNameReturnsTheModelledExceptionShape() throws Exception {
        ObjectNode putRequest = JSON.createObjectNode();
        putRequest.put("Namespace", "CborRpcV2MissingName-" + System.nanoTime());
        putRequest.putArray("MetricData").addObject().put("Value", 1.0);

        Response response = given()
                .contentType("application/cbor")
                .accept("application/cbor")
                .header("smithy-protocol", "rpc-v2-cbor")
                .body(AwsJsonCborController.nodeToSmithyCbor(putRequest))
                .when().post("/service/GraniteServiceVersion20100801/operation/PutMetricData");

        assertEquals(400, response.statusCode());
        assertEquals("MissingParameter;Sender", response.header("x-amzn-query-error"));
        JsonNode body = CBOR.readTree(response.asByteArray());
        assertEquals("MissingRequiredParameterException", body.path("__type").asString(), body.toString());
        assertEquals("The parameter MetricData.member.1.MetricName is required.",
                body.path("message").asString(), body.toString());
    }

    private static JsonNode rpcV2Call(String action, ObjectNode body) throws Exception {
        byte[] responseCbor = given()
                .contentType("application/cbor")
                .accept("application/cbor")
                .header("smithy-protocol", "rpc-v2-cbor")
                .body(AwsJsonCborController.nodeToSmithyCbor(body))
                .when().post("/service/GraniteServiceVersion20100801/operation/" + action)
                .then().statusCode(200)
                .extract().asByteArray();
        return CBOR.readTree(responseCbor);
    }
}
