package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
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

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.floci.aws.services.cloudwatch.metrics.CloudWatchTestRequests.assertValidationError;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A metric math alarm's {@code Metrics} excludes the single-metric members of PutMetricAlarm, as AWS answers it:
 * each one is refused with "<member> should not be set if list of Metrics is set.", the first in the API's order
 * when there are several, on either protocol, through the SDK, and from a stack, which rolls back.
 */
@QuarkusTest
class CloudWatchPutMetricAlarmMetricMathMembersIntegrationTest {

    private static final String SCOPE =
            "AWS4-HMAC-SHA256 Credential=test/20261216/us-east-1/monitoring/aws4_request";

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
        // Registered first, so the clients close only after the deletes registered later have run.
        cleanup.register(cloudWatch::close);
        cleanup.register(cfn::close);
        suffix = Long.toString(System.nanoTime(), 36);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aMetricMathAlarmAloneIsAccepted(boolean json) {
        String name = "math-only-" + suffix;
        cleanup.register(() -> cloudWatch.deleteAlarms(r -> r.alarmNames(name)));

        CloudWatchTestRequests.call(baseUri, SCOPE, json, "PutMetricAlarm", mathAlarm(json, name)).then().statusCode(200);

        assertEquals(1, cloudWatch.describeAlarms(r -> r.alarmNames(name)).metricAlarms().size());
    }

    // AWS's answers to each of these requests, as recorded: one member, or the first of several in the API's order.
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "false|ExtendedStatistic=p90|ExtendedStatistic",
            "true|ExtendedStatistic=p90|ExtendedStatistic",
            "false|Statistic=Average|Statistic",
            "true|Statistic=Average|Statistic",
            "false|MetricName=X,Namespace=Y|MetricName",
            "true|MetricName=X,Namespace=Y|MetricName",
            "true|Namespace=Y|Namespace",
            "false|Period=60|Period",
            "true|Period=60|Period",
            "true|Unit=Count|Unit",
            "true|Statistic=Average,Period=60|Statistic"})
    void eachSingleMetricMemberBesideMetricsIsRefused(boolean json, String members, String refused) {
        String name = "math-member-" + suffix;
        cleanup.register(() -> cloudWatch.deleteAlarms(r -> r.alarmNames(name)));
        Map<String, Object> body = mathAlarm(json, name);
        for (String member : members.split(",")) {
            String[] pair = member.split("=");
            body.put(pair[0], "Period".equals(pair[0]) ? Integer.parseInt(pair[1]) : pair[1]);
        }

        assertValidationError(CloudWatchTestRequests.call(baseUri, SCOPE, json, "PutMetricAlarm", body), json,
                refused + " should not be set if list of Metrics is set.");
        assertEquals(0, cloudWatch.describeAlarms(r -> r.alarmNames(name)).metricAlarms().size());
    }

    @Test
    void dimensionsBesideMetricsAreRefused() {
        String name = "math-dimensions-" + suffix;
        cleanup.register(() -> cloudWatch.deleteAlarms(r -> r.alarmNames(name)));
        Map<String, Object> body = mathAlarm(true, name);
        body.put("Dimensions", List.of(Map.of("Name", "a", "Value", "b")));

        assertValidationError(CloudWatchTestRequests.call(baseUri, SCOPE, true, "PutMetricAlarm", body), true,
                "Dimensions should not be set if list of Metrics is set.");
    }

    @Test
    void theSdkSeesTheValidationError() {
        CloudWatchException refused = assertThrows(CloudWatchException.class,
                () -> cloudWatch.putMetricAlarm(r -> r.alarmName("sdk-math-" + suffix).evaluationPeriods(1)
                        .threshold(1.0).comparisonOperator("GreaterThanThreshold").actionsEnabled(false)
                        .extendedStatistic("p90")
                        .metrics(m -> m.id("e1").expression("m1*2").returnData(true),
                                m -> m.id("m1").returnData(false).metricStat(s -> s.period(60).stat("Average")
                                        .metric(metric -> metric.namespace("AWS/EC2").metricName("CPUUtilization"))))));

        assertEquals("ValidationError", refused.awsErrorDetails().errorCode());
        assertEquals("ExtendedStatistic should not be set if list of Metrics is set.",
                refused.awsErrorDetails().errorMessage());
    }

    @Test
    void aStackWhoseAlarmSetsBothRollsBack() {
        String name = "stack-math-" + suffix;
        String stack = "math-extended-" + suffix;
        cleanup.register(() -> cfn.deleteStack(r -> r.stackName(stack)));
        cfn.createStack(r -> r.stackName(stack).templateBody("""
                {"Resources": {"Alarm": {"Type": "AWS::CloudWatch::Alarm", "Properties": {
                   "AlarmName": "%s", "EvaluationPeriods": 1, "Threshold": 1, "ActionsEnabled": false,
                   "ComparisonOperator": "GreaterThanThreshold", "ExtendedStatistic": "p90",
                   "Metrics": [{"Id": "e1", "Expression": "1", "ReturnData": true}]}}}}""".formatted(name)));

        CfnStackWaits.StackState state = CfnStackWaits.awaitTerminal(stack);

        assertEquals("ROLLBACK_COMPLETE", state.status(), state.reason());
        assertTrue(CfnStackWaits.failedResourceReason(stack)
                .contains("ExtendedStatistic should not be set if list of Metrics is set."));
        assertEquals(0, cloudWatch.describeAlarms(r -> r.alarmNames(name)).metricAlarms().size());
    }

    /** The recorded setup: one expression returning data over one metric, its Metrics nested or flattened. */
    private static Map<String, Object> mathAlarm(boolean json, String name) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("AlarmName", name);
        body.put("EvaluationPeriods", 1);
        body.put("Threshold", 1);
        body.put("ComparisonOperator", "GreaterThanThreshold");
        body.put("ActionsEnabled", false);
        Map<String, Object> metric = Map.of("Namespace", "AWS/EC2", "MetricName", "CPUUtilization");
        if (json) {
            body.put("Metrics", List.of(Map.of("Id", "e1", "Expression", "m1*2", "ReturnData", true),
                    Map.of("Id", "m1", "ReturnData", false,
                            "MetricStat", Map.of("Metric", metric, "Period", 60, "Stat", "Average"))));
        } else {
            body.put("Metrics.member.1.Id", "e1");
            body.put("Metrics.member.1.Expression", "m1*2");
            body.put("Metrics.member.1.ReturnData", true);
            body.put("Metrics.member.2.Id", "m1");
            body.put("Metrics.member.2.ReturnData", false);
            body.put("Metrics.member.2.MetricStat.Metric.Namespace", "AWS/EC2");
            body.put("Metrics.member.2.MetricStat.Metric.MetricName", "CPUUtilization");
            body.put("Metrics.member.2.MetricStat.Period", 60);
            body.put("Metrics.member.2.MetricStat.Stat", "Average");
        }
        return body;
    }
}
