package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.cloudwatch.model.AnomalyDetector;
import software.amazon.awssdk.services.cloudwatch.model.InsightRule;
import software.amazon.awssdk.services.cloudwatch.model.InvalidParameterValueException;
import software.amazon.awssdk.services.cloudwatch.model.MissingRequiredParameterException;
import software.amazon.awssdk.services.cloudwatch.model.ResourceNotFoundException;
import software.amazon.awssdk.services.cloudwatch.model.SingleMetricAnomalyDetector;
import software.amazon.awssdk.services.cloudwatch.model.Tag;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.matchesPattern;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Anomaly detectors and Contributor Insights rules over CBOR, which the SDK speaks, JSON and Query. */
@QuarkusTest
class CloudWatchDetectorsAndRulesIntegrationTest {

    private static final String ACCOUNT = "464646464646";
    private static final String DEFINITION = """
            {"Schema":{"Name":"CloudWatchLogRule","Version":1},"AggregateOn":"Count","LogFormat":"JSON",\
            "Contribution":{"Keys":["$.ip"],"Filters":[]},"LogGroupNames":["/app"]}""";

    @TestHTTPResource("/")
    URI endpoint;

    @BeforeAll
    static void configureAwsJson() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void theSdkManagesADetector() {
        Instant start = Instant.parse("2026-01-03T04:00:00Z");
        Instant end = Instant.parse("2026-01-03T09:30:00Z");
        SingleMetricAnomalyDetector metric = SingleMetricAnomalyDetector.builder().namespace("App")
                .metricName("Latency").stat("p90").dimensions(d -> d.name("Fleet").value("blue")).build();
        try (CloudWatchClient client = client("eu-west-1")) {
            client.putAnomalyDetector(r -> r.singleMetricAnomalyDetector(metric)
                    .metricCharacteristics(c -> c.periodicSpikes(true))
                    .configuration(c -> c.metricTimezone("Asia/Tokyo")
                            .excludedTimeRanges(range -> range.startTime(start).endTime(end))));

            AnomalyDetector detector = client.describeAnomalyDetectors(r -> r.namespace("App")).anomalyDetectors()
                    .getFirst();
            assertEquals(metric.toBuilder().accountId(ACCOUNT).build(), detector.singleMetricAnomalyDetector());
            assertEquals("PENDING_TRAINING", detector.stateValueAsString());
            assertEquals(true, detector.metricCharacteristics().periodicSpikes());
            assertEquals("Asia/Tokyo", detector.configuration().metricTimezone());
            assertEquals(start, detector.configuration().excludedTimeRanges().getFirst().startTime());
            assertEquals(end, detector.configuration().excludedTimeRanges().getFirst().endTime());

            client.deleteAnomalyDetector(r -> r.singleMetricAnomalyDetector(metric));
            assertEquals(List.of(), client.describeAnomalyDetectors(r -> { }).anomalyDetectors());
            assertThrows(ResourceNotFoundException.class,
                    () -> client.deleteAnomalyDetector(r -> r.singleMetricAnomalyDetector(metric)));
            assertThrows(MissingRequiredParameterException.class, () -> client.putAnomalyDetector(r -> { }));
        }
    }

    @Test
    void theSdkManagesARuleAndItsTags() {
        String arn = "arn:aws:cloudwatch:eu-west-2:" + ACCOUNT + ":insight-rule/top-ips";
        try (CloudWatchClient client = client("eu-west-2")) {
            client.putInsightRule(r -> r.ruleName("top-ips").ruleDefinition(DEFINITION)
                    .tags(Tag.builder().key("team").value("web").build()));
            client.tagResource(r -> r.resourceARN(arn).tags(Tag.builder().key("env").value("test").build()));
            client.untagResource(r -> r.resourceARN(arn).tagKeys("team"));
            assertEquals(List.of(Tag.builder().key("env").value("test").build()),
                    client.listTagsForResource(r -> r.resourceARN(arn)).tags());

            assertEquals(List.of(), client.disableInsightRules(r -> r.ruleNames("top-ips")).failures());
            InsightRule rule = client.describeInsightRules(r -> { }).insightRules().getFirst();
            assertEquals("DISABLED", rule.state());
            assertEquals(DEFINITION, rule.definition());
            assertEquals("Rule missing does not exist.", client.enableInsightRules(r -> r.ruleNames("missing"))
                    .failures().getFirst().failureDescription());

            client.deleteInsightRules(r -> r.ruleNames("top-ips"));
            assertEquals(List.of(), client.describeInsightRules(r -> { }).insightRules());
            assertThrows(ResourceNotFoundException.class, () -> client.listTagsForResource(r -> r.resourceARN(arn)));
            assertThrows(InvalidParameterValueException.class,
                    () -> client.putInsightRule(r -> r.ruleName("top-ips").ruleDefinition("{}")));
        }
    }

    @Test
    void jsonNamesTheShapeOfARefusal() {
        call("eu-west-3", true, "PutAnomalyDetector", Map.of()).then().statusCode(400)
                .header("x-amzn-query-error", equalTo("MissingParameter;Sender"))
                .body("__type", equalTo("MissingRequiredParameterException"))
                .body("message", equalTo("Input missing required parameter."));
        call("eu-west-3", true, "DescribeInsightRules", Map.of("NextToken", "garbage")).then().statusCode(400)
                .body("__type", equalTo("InvalidNextToken"))
                .body("message", equalTo("INVALID_TOKEN: Unsupported token version."));
    }

    @Test
    void queryReadsAndWritesTheNestedMembers() {
        call("eu-north-1", false, "PutAnomalyDetector", Map.of(
                "SingleMetricAnomalyDetector.Namespace", "App",
                "SingleMetricAnomalyDetector.MetricName", "Latency",
                "SingleMetricAnomalyDetector.Stat", "Average",
                "SingleMetricAnomalyDetector.Dimensions.member.1.Name", "Fleet",
                "SingleMetricAnomalyDetector.Dimensions.member.1.Value", "blue",
                "Configuration.ExcludedTimeRanges.member.1.StartTime", "2026-01-03T04:00:00Z",
                "Configuration.ExcludedTimeRanges.member.1.EndTime", "2026-01-03T09:30:00Z"))
                .then().statusCode(200)
                .body("PutAnomalyDetectorResponse.PutAnomalyDetectorResult.AnomalyDetectorId",
                        matchesPattern("[0-9A-F]{32}-Average-60-None"));

        String detector = "DescribeAnomalyDetectorsResponse.DescribeAnomalyDetectorsResult.AnomalyDetectors.member.";
        call("eu-north-1", false, "DescribeAnomalyDetectors", Map.of("MaxResults", "1")).then().statusCode(200)
                .body(detector + "SingleMetricAnomalyDetector.Dimensions.member.Value", equalTo("blue"))
                .body(detector + "Configuration.ExcludedTimeRanges.member.EndTime", equalTo("2026-01-03T09:30:00Z"))
                .body(detector + "StateValue", equalTo("PENDING_TRAINING"));

        call("eu-north-1", false, "DeleteInsightRules", Map.of("RuleNames", "")).then().statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("InvalidParameterValue"))
                .body("ErrorResponse.Error.Message", equalTo("EMPTY_RULE_NAMES: RuleNames cannot be an empty array."));
        call("eu-north-1", false, "PutInsightRule", Map.of("RuleName", "top-ips", "RuleDefinition", DEFINITION,
                "ApplyOnTransformedLogs", "true")).then().statusCode(200);
        String rule = "DescribeInsightRulesResponse.DescribeInsightRulesResult.InsightRules.member.";
        call("eu-north-1", false, "DescribeInsightRules", Map.of()).then().statusCode(200)
                .body(rule + "Definition", equalTo(DEFINITION))
                .body(rule + "ApplyOnTransformedLogs", equalTo("true"));
        call("eu-north-1", false, "DeleteInsightRules", Map.of("RuleNames.member.1", "top-ips"))
                .then().statusCode(200);
    }

    private Response call(String region, boolean json, String operation, Map<String, ?> body) {
        return CloudWatchTestRequests.call(endpoint, scope(region), json, operation, body);
    }

    private static String scope(String region) {
        return "AWS4-HMAC-SHA256 Credential=" + ACCOUNT + "/20261227/" + region
                + "/monitoring/aws4_request, SignedHeaders=host, Signature=0";
    }

    private static CloudWatchClient client(String region) {
        return AwsTestClients.create(CloudWatchClient.builder(), ACCOUNT, Region.of(region));
    }
}
