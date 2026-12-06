package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.cloudwatch.model.AlarmContributor;
import software.amazon.awssdk.services.cloudwatch.model.AlarmHistoryItem;
import software.amazon.awssdk.services.cloudwatch.model.MetricAlarm;

import java.time.Instant;
import java.util.List;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * A PromQL alarm over metrics ingested at the OTLP endpoint, run by the evaluator: the series its query returns are its
 * contributors, which DescribeAlarmContributors and DescribeAlarmHistory show, and it recovers once its query no longer
 * returns them.
 */
@QuarkusTest
class PromQlAlarmIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final AwsRequestSigner SIGNER = AwsRequestSigner.signedAs("test", "test", "monitoring")
            .inRegion(REGION);

    @Inject
    AlarmEvaluator evaluator;

    @Inject
    CloudWatchMetricsService metricsService;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private CloudWatchClient cloudWatch;
    private String suffix;

    @BeforeEach
    void setUp() {
        cloudWatch = AwsTestClients.create(CloudWatchClient.builder(), "test", Region.US_EAST_1);
        suffix = Long.toString(System.nanoTime(), 36);
    }

    @AfterEach
    void closeClient() {
        cloudWatch.close();
    }

    @Test
    void theSeriesItsQueryReturnsAreItsContributorsUntilItNoLongerReturnsThem() {
        String metric = "queue.depth." + suffix;
        long seconds = Instant.now().getEpochSecond() - 1;
        ingest(metric, seconds, 40, 2);
        String name = "promql-" + suffix;
        cleanup.register(() -> cloudWatch.deleteAlarms(r -> r.alarmNames(name)));
        cloudWatch.putMetricAlarm(r -> r.alarmName(name).evaluationInterval(10)
                .evaluationCriteria(c -> c.promQLCriteria(p -> p.query("{\"" + metric + "\"} > 10"))));
        long now = (seconds + 1) * 1000;

        evaluate(name, now);

        MetricAlarm alarm = cloudWatch.describeAlarms(r -> r.alarmNames(name)).metricAlarms().getFirst();
        assertEquals("ALARM", alarm.stateValueAsString());
        assertEquals("1 time series evaluated to ALARM", alarm.stateReason());
        List<AlarmContributor> contributors = cloudWatch.describeAlarmContributors(r -> r.alarmName(name))
                .alarmContributors();
        assertEquals(1, contributors.size());
        AlarmContributor contributor = contributors.getFirst();
        assertTrue(contributor.contributorId().matches("[0-9a-f]{16}"), contributor.contributorId());
        assertEquals("a", contributor.contributorAttributes().get("host"));
        assertEquals("checkout", contributor.contributorAttributes().get("@resource.service.name"));
        assertFalse(contributor.contributorAttributes().containsKey("__name__"), "an alert's labels lose the name");
        List<AlarmHistoryItem> history = cloudWatch.describeAlarmHistory(r -> r.alarmName(name)
                .alarmContributorId(contributor.contributorId())).alarmHistoryItems();
        assertEquals(1, history.size());
        assertEquals("AlarmContributorStateUpdate", history.getFirst().historyItemTypeAsString());
        assertEquals(contributor.contributorAttributes(), history.getFirst().alarmContributorAttributes());

        ingest(metric, seconds + 1, 1, 2);
        evaluate(name, now + 10_000);

        MetricAlarm recovered = cloudWatch.describeAlarms(r -> r.alarmNames(name)).metricAlarms().getFirst();
        assertEquals("OK", recovered.stateValueAsString());
        assertEquals("No time series evaluated to ALARM", recovered.stateReason());
        assertTrue(cloudWatch.describeAlarmContributors(r -> r.alarmName(name)).alarmContributors().isEmpty());
        assertEquals(2, cloudWatch.describeAlarmHistory(r -> r.alarmName(name)
                .alarmContributorId(contributor.contributorId())).alarmHistoryItems().size());
    }

    @Test
    void aQueryThatDoesNotReturnAVectorIsAnEvaluationError() {
        String name = "promql-scalar-" + suffix;
        cleanup.register(() -> cloudWatch.deleteAlarms(r -> r.alarmNames(name)));
        cloudWatch.putMetricAlarm(r -> r.alarmName(name).evaluationInterval(10)
                .evaluationCriteria(c -> c.promQLCriteria(p -> p.query("1 > bool 0"))));

        evaluate(name, Instant.now().toEpochMilli());

        MetricAlarm alarm = cloudWatch.describeAlarms(r -> r.alarmNames(name)).metricAlarms().getFirst();
        assertEquals("EVALUATION_ERROR", alarm.evaluationStateAsString());
        assertEquals("OK", alarm.stateValueAsString());
        assertEquals("The query must return a result of vector type.", alarm.stateReason());
    }

    /** Runs the evaluator over the alarm at {@code now}, as the account that owns it, as its tick does. */
    private void evaluate(String name, long now) {
        metricsService.metricAlarmsInEveryAccount().stream()
                .filter(e -> name.equals(e.value().getAlarmName()) && REGION.equals(e.value().getRegion()))
                .findFirst()
                .ifPresentOrElse(entry -> RequestScopes.runAs(entry.accountId(), REGION,
                        () -> evaluator.evaluatePromQl(entry.value(), now)), () -> fail("no alarm " + name));
    }

    /** A gauge with a series for host {@code a} and one for host {@code b}, at {@code seconds}. */
    private static void ingest(String metric, long seconds, int a, int b) {
        long nanos = seconds * 1_000_000_000L;
        String json = """
                {"resourceMetrics":[{"resource":{"attributes":[
                {"key":"service.name","value":{"stringValue":"checkout"}}]},
                "scopeMetrics":[{"scope":{"name":"otel-go/metrics"},"metrics":[{"name":"%s","gauge":{"dataPoints":[
                {"timeUnixNano":"%d","asInt":"%d","attributes":[{"key":"host","value":{"stringValue":"a"}}]},
                {"timeUnixNano":"%d","asInt":"%d","attributes":[{"key":"host","value":{"stringValue":"b"}}]}]}}]}]}]}
                """.formatted(metric, nanos, a, nanos, b);
        given().filter(SIGNER).contentType("application/json").body(json).post("/v1/metrics").then().statusCode(200);
    }
}
