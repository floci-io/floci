package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.cloudwatch.model.CloudWatchException;
import software.amazon.awssdk.services.cloudwatch.model.MetricAlarm;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An {@code EvaluationInterval} belongs to a PromQL alarm, as AWS answers PutMetricAlarm: refused without
 * {@code EvaluationCriteria}, so a stack that sets it on any other alarm rolls back, taken with them and echoed back.
 */
@QuarkusTest
class CloudWatchPutMetricAlarmEvaluationIntervalIntegrationTest {

    private static final String SCOPE =
            "AWS4-HMAC-SHA256 Credential=test/20261117/us-east-1/monitoring/aws4_request";
    private static final String REQUIRED = "EvaluationCriteria is required when EvaluationInterval is specified";

    @TestHTTPResource
    URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private CloudWatchClient cloudWatch;
    private CloudFormationClient cfn;
    private String suffix;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void setUp() {
        cloudWatch = AwsTestClients.create(CloudWatchClient.builder(), "test", Region.US_EAST_1);
        cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
        suffix = Long.toString(System.nanoTime(), 36);
    }

    @AfterEach
    void closeClients() {
        cloudWatch.close();
        cfn.close();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void bothProtocolsRefuseTheIntervalOnAMetricNameAlarm(boolean json) {
        String name = "wire-interval-" + suffix;
        cleanup.register(() -> cloudWatch.deleteAlarms(r -> r.alarmNames(name)));
        Map<String, Object> body = new LinkedHashMap<>(Map.of("AlarmName", name, "Namespace", "MyApp",
                "MetricName", "MyMetric", "Statistic", "Sum", "Period", 60, "EvaluationPeriods", 1, "Threshold", 1,
                "ComparisonOperator", "GreaterThanOrEqualToThreshold", "EvaluationInterval", 60));

        assertRefused(CloudWatchTestRequests.call(baseUri, SCOPE, json, "PutMetricAlarm", body), json, REQUIRED);
        assertEquals(0, cloudWatch.describeAlarms(r -> r.alarmNames(name)).metricAlarms().size());
    }

    // AWS's answers to each of these requests, as recorded.
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "false|60|MetricName|Unnecessary parameters provided for Alarm configured on PromQL Criteria: [metricName]",
            "true|60|MetricName|Unnecessary parameters provided for Alarm configured on PromQL Criteria: [metricName]",
            "false|60|Threshold|Unnecessary parameters provided for Alarm configured on PromQL Criteria: [threshold]",
            "true|60|Threshold|Unnecessary parameters provided for Alarm configured on PromQL Criteria: [threshold]",
            "false|45|-|EvaluationInterval must be 10, 20, 30 or a multiple of 60",
            "true|45|-|EvaluationInterval must be 10, 20, 30 or a multiple of 60"})
    void bothProtocolsRefuseWhatAPromQlAlarmCannotTake(boolean json, int interval, String member, String message) {
        String name = "wire-promql-" + suffix;
        cleanup.register(() -> cloudWatch.deleteAlarms(r -> r.alarmNames(name)));
        Map<String, Object> body = promQlAlarm(json, name, "up > 1", interval);
        if ("MetricName".equals(member)) {
            body.put("MetricName", "Requests");
        } else if ("Threshold".equals(member)) {
            body.put("Threshold", 1.0);
        }

        assertRefused(CloudWatchTestRequests.call(baseUri, SCOPE, json, "PutMetricAlarm", body), json, message);
        assertEquals(0, cloudWatch.describeAlarms(r -> r.alarmNames(name)).metricAlarms().size());
    }

    @Test
    void theSdkSeesAValidationErrorForTheIntervalOnAMetricNameAlarm() {
        CloudWatchException refused = assertThrows(CloudWatchException.class,
                () -> cloudWatch.putMetricAlarm(r -> r.alarmName("sdk-interval-" + suffix).metricName("MyMetric")
                        .namespace("MyApp").statistic("Sum").period(60).evaluationPeriods(1).threshold(1.0)
                        .comparisonOperator("GreaterThanOrEqualToThreshold").evaluationInterval(60)));

        assertEquals("ValidationError", refused.awsErrorDetails().errorCode());
        assertEquals(REQUIRED, refused.awsErrorDetails().errorMessage());
    }

    @Test
    void aPromQlAlarmTakesItsIntervalAndIsEchoedBackInOkAsAwsAnswers() {
        String name = "sdk-interval-criteria-" + suffix;
        cleanup.register(() -> cloudWatch.deleteAlarms(r -> r.alarmNames(name)));

        cloudWatch.putMetricAlarm(r -> r.alarmName(name).evaluationInterval(30)
                .evaluationCriteria(c -> c.promQLCriteria(p -> p.query("up > 1"))));

        MetricAlarm stored = cloudWatch.describeAlarms(r -> r.alarmNames(name)).metricAlarms().getFirst();
        assertEquals(30, stored.evaluationInterval());
        assertEquals("up > 1", stored.evaluationCriteria().promQLCriteria().query());
        assertNull(stored.evaluationCriteria().promQLCriteria().pendingPeriod());
        assertEquals("OK", stored.stateValueAsString());
        assertEquals("No time series evaluated to ALARM", stored.stateReason());
        assertEquals(stored.stateUpdatedTimestamp(), stored.stateTransitionedTimestamp());
        assertNull(stored.evaluationPeriods());
        assertNull(stored.threshold());
        assertNull(stored.period());
        assertFalse(stored.hasDimensions());
        assertNull(stored.evaluationStateAsString());
    }

    @Test
    void aStackCreatesAPromQlAlarmWithItsCriteria() {
        String name = "stack-promql-" + suffix;
        String stack = "promql-create-" + suffix;

        CfnStackWaits.StackState state = deploy(stack, """
                {"Resources": {"Alarm": {"Type": "AWS::CloudWatch::Alarm", "Properties": {
                   "AlarmName": "%s", "EvaluationInterval": 60, "EvaluationCriteria": {"PromQLCriteria": {
                     "Query": "up > 1", "PendingPeriod": 120, "RecoveryPeriod": 300}}}}}}""".formatted(name));

        assertEquals("CREATE_COMPLETE", state.status(), state.reason());
        MetricAlarm stored = cloudWatch.describeAlarms(r -> r.alarmNames(name)).metricAlarms().getFirst();
        assertEquals(120, stored.evaluationCriteria().promQLCriteria().pendingPeriod());
        assertEquals(300, stored.evaluationCriteria().promQLCriteria().recoveryPeriod());
        assertEquals(60, stored.evaluationInterval());
    }

    @ParameterizedTest
    @ValueSource(strings = {"60", "99999999999"})
    void aStackWhoseAlarmSetsTheIntervalRollsBackWithTheReason(String interval) {
        String name = "stack-interval-" + suffix;
        String stack = "interval-create-" + suffix;
        String reason = "60".equals(interval) ? REQUIRED : "Value '" + interval + "' at 'evaluationInterval' "
                + "failed to satisfy constraint: Member must have value less than or equal to 3600";

        CfnStackWaits.StackState state = deploy(stack, alarmTemplate(name, 1, interval));

        assertEquals("ROLLBACK_COMPLETE", state.status());
        assertEquals(0, cloudWatch.describeAlarms(r -> r.alarmNames(name)).metricAlarms().size());
        assertTrue(cfn.describeStackEvents(r -> r.stackName(stack)).stackEvents().stream()
                .anyMatch(e -> "CREATE_FAILED".equals(e.resourceStatusAsString())
                        && e.resourceStatusReason().contains(reason)), "no CREATE_FAILED event with: " + reason);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "[{\"Id\":\"e1\",\"Expression\":\"1\"}]",
            "{\"Fn::If\":[\"On\",[{\"Id\":\"e1\",\"Expression\":\"1\"}],{\"Ref\":\"AWS::NoValue\"}]}",
            "{\"Fn::If\":[\"Off\",[{\"Id\":\"e1\",\"Expression\":\"1\"}],{\"Ref\":\"AWS::NoValue\"}]}"})
    void anIntervalWithoutCriteriaRollsTheStackBackWhateverItsMetrics(String metrics) {
        String name = "stack-metrics-interval-" + suffix;
        String stack = "metrics-interval-" + suffix;

        CfnStackWaits.StackState state = deploy(stack, """
                {"Conditions": {"On": {"Fn::Equals": ["a", "a"]}, "Off": {"Fn::Equals": ["a", "b"]}},
                 "Resources": {"Alarm": {"Type": "AWS::CloudWatch::Alarm", "Properties": {
                   "AlarmName": "%s", "EvaluationPeriods": 1, "Threshold": 1, "EvaluationInterval": 60,
                   "ComparisonOperator": "GreaterThanOrEqualToThreshold",
                   "Metrics": %s}}}}""".formatted(name, metrics));

        assertEquals("ROLLBACK_COMPLETE", state.status(), state.reason());
        assertEquals(0, cloudWatch.describeAlarms(r -> r.alarmNames(name)).metricAlarms().size());
        assertTrue(CfnStackWaits.failedResourceReason(stack).contains(REQUIRED));
    }

    @Test
    void anUpdateThatAddsTheIntervalRollsBackAndLeavesTheAlarmAsItWas() {
        String name = "stack-interval-update-" + suffix;
        String stack = "interval-update-" + suffix;
        CfnStackWaits.StackState created = deploy(stack, alarmTemplate(name, 1, null));
        assertEquals("CREATE_COMPLETE", created.status(), created.reason());

        CfnStackWaits.updateStack(cfn, stack, alarmTemplate(name, 5, "60"), "UPDATE_ROLLBACK_COMPLETE");

        assertTrue(CfnStackWaits.failedResourceReason(stack).contains(REQUIRED));
        assertEquals(1.0, cloudWatch.describeAlarms(r -> r.alarmNames(name)).metricAlarms().getFirst().threshold());
    }

    /** A PromQL alarm's request, its criteria nested for JSON and flattened for the Query protocol. */
    private static Map<String, Object> promQlAlarm(boolean json, String name, String query, int interval) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("AlarmName", name);
        if (json) {
            body.put("EvaluationCriteria", Map.of("PromQLCriteria", Map.of("Query", query)));
        } else {
            body.put("EvaluationCriteria.PromQLCriteria.Query", query);
        }
        body.put("EvaluationInterval", interval);
        return body;
    }

    /** A refusal as either protocol carries it: a ValidationError with {@code message}, the code in the header for JSON. */
    private static void assertRefused(Response refused, boolean json, String message) {
        refused.then().statusCode(400);
        assertEquals("ValidationError", json ? refused.header("x-amzn-query-error").split(";")[0]
                : refused.xmlPath().getString("ErrorResponse.Error.Code"));
        assertEquals(message, json ? refused.jsonPath().getString("message")
                : refused.xmlPath().getString("ErrorResponse.Error.Message"));
    }

    private CfnStackWaits.StackState deploy(String stack, String template) {
        cleanup.register(() -> cfn.deleteStack(r -> r.stackName(stack)));
        cfn.createStack(r -> r.stackName(stack).templateBody(template));
        return CfnStackWaits.awaitTerminal(stack);
    }

    private static String alarmTemplate(String name, int threshold, String interval) {
        return """
                {"Resources": {"Alarm": {"Type": "AWS::CloudWatch::Alarm", "Properties": {
                   "AlarmName": "%s", "Namespace": "MyApp", "MetricName": "MyMetric",
                   "Statistic": "Sum", "Period": 60, "EvaluationPeriods": 1, "Threshold": %d,
                   "ComparisonOperator": "GreaterThanOrEqualToThreshold"%s}}}}""".formatted(name, threshold,
                interval == null ? "" : ", \"EvaluationInterval\": " + interval);
    }
}
