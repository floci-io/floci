package io.floci.aws.services.scheduler;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.sqs.SqsService;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static io.floci.aws.services.scheduler.SchedulerTestHarness.REGION;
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

        harness.fireOnce(UNIVERSAL_PUT_METRIC_DATA,
                "{\"Namespace\":\"" + namespace + "\",\"MetricData\":[{\"MetricName\":\"hits\",\"Value\":3.0}]}");

        List<CloudWatchMetricsService.MetricIdentity> metrics =
                metricsService.listMetricsPage(namespace, null, List.of(), null, REGION).items();
        assertEquals(1, metrics.size());
        assertEquals("hits", metrics.get(0).metricName());
    }
}
