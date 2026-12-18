package io.floci.aws.services.scheduler;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.sqs.SqsService;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

import static io.floci.aws.services.scheduler.SchedulerTestHarness.REGION;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.atExpression;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.uniqueName;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class SchedulerUniversalCloudWatchIntegrationTest {

    private static final String UNIVERSAL_PUT_METRIC_DATA = "arn:aws:scheduler:::aws-sdk:cloudwatch:putMetricData";

    @Inject
    ScheduleInvoker scheduleInvoker;

    @Inject
    SchedulerService schedulerService;

    @Inject
    SqsService sqsService;

    @Inject
    CloudWatchMetricsService metricsService;

    @Inject
    EmulatorConfig config;

    private SchedulerTestHarness harness;

    @BeforeEach
    void createHarness() {
        harness = new SchedulerTestHarness(schedulerService, scheduleInvoker, sqsService, config);
    }

    @AfterEach
    void cleanUp() {
        harness.cleanUp();
    }

    @Test
    void metricDataOfAFiredScheduleCanBeReadBack() {
        String namespace = uniqueName("ucw");

        fire("{\"Namespace\":\"" + namespace + "\",\"MetricData\":[{\"MetricName\":\"hits\",\"Value\":3.0}]}");

        List<CloudWatchMetricsService.MetricIdentity> metrics =
                metricsService.listMetricsPage(namespace, null, List.of(), null, REGION).items();
        assertEquals(1, metrics.size());
        assertEquals("hits", metrics.get(0).metricName());
    }

    private void fire(String input) {
        String scheduleName = uniqueName("ucw");
        Instant fireAt = Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        harness.createSchedule(scheduleName, atExpression(fireAt), "ENABLED", UNIVERSAL_PUT_METRIC_DATA, input);
        harness.dispatcherFor(scheduleName).tick(fireAt.plusSeconds(5));
    }
}
