package io.floci.aws.services.emr;

import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.ec2.Ec2InstanceTypeCatalog;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.cloudwatch.model.Datapoint;
import software.amazon.awssdk.services.cloudwatch.model.Metric;
import software.amazon.awssdk.services.cloudwatch.model.StandardUnit;
import software.amazon.awssdk.services.cloudwatch.model.Statistic;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

import static io.floci.aws.testing.EmrRequests.emr;
import static io.floci.aws.testing.EmrRequests.terminateClusterAndAwaitCleanup;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A cluster's {@code AWS/ElasticMapReduce} metrics, as a tick at the end of five minutes publishes them, through
 * CloudWatch's API: listed on the cluster's {@code JobFlowId}, in the five-minute period they stand for, and
 * auto-termination's, and managed scaling's capacity and usage metrics, in the minute. In the {@code immediate} mode no
 * node runs, so only what Floci knows of the cluster is published.
 */
@QuarkusTest
class EmrCloudWatchMetricsIntegrationTest {

    private static final String NAMESPACE = "AWS/ElasticMapReduce";

    @Inject
    EmrService emrService;

    @Inject
    CloudWatchMetricsService metricsService;

    @Inject
    Ec2InstanceTypeCatalog instanceTypes;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aWaitingClustersMetricsAreInTheFiveMinutesTheyStandFor() {
        String clusterId = emr("RunJobFlow", "{\"Name\":\"metrics\",\"ReleaseLabel\":\"emr-7.5.0\","
                + "\"AutoTerminationPolicy\":{\"IdleTimeout\":3600},"
                + "\"Instances\":{\"KeepJobFlowAliveWhenNoSteps\":true,\"InstanceGroups\":["
                + "{\"InstanceRole\":\"MASTER\",\"InstanceType\":\"m5.xlarge\",\"InstanceCount\":1},"
                + "{\"InstanceRole\":\"CORE\",\"InstanceType\":\"m5.xlarge\",\"InstanceCount\":2}]}}")
                .then().statusCode(200).extract().jsonPath().getString("JobFlowId");
        try (CloudWatchClient cloudWatch = AwsTestClients.create(CloudWatchClient.builder(), "000000000000",
                Region.US_EAST_1)) {
            // Five minutes an hour back, which the application's own publisher, publishing those that just ended,
            // does not publish.
            Instant end = Instant.now().truncatedTo(ChronoUnit.HOURS).minus(1, ChronoUnit.HOURS);
            Instant start = end.minus(5, ChronoUnit.MINUTES);
            new EmrMetricsPublisher(emrService, metricsService, instanceTypes::defaultVcpus, Runnable::run,
                    Runnable::run, true, 0)
                    .publish(end.plusSeconds(1));

            List<String> listed = cloudWatch.listMetrics(request -> request.namespace(NAMESPACE)
                    .dimensions(filter -> filter.name("JobFlowId").value(clusterId))).metrics().stream()
                    .map(Metric::metricName).toList();
            assertTrue(listed.containsAll(List.of("IsIdle", "CoreNodesRunning", "CoreNodesPending",
                    "TotalNodesRequested", "TotalNodesRunning", "CoreNodesRequested", "AutoTerminationIsClusterIdle",
                    "TotalNotebookKernels")), listed.toString());
            assertFalse(listed.contains("AppsRunning"), listed.toString());
            assertFalse(listed.contains("TaskNodesRunning"), listed.toString());

            Datapoint idle = onlyDatapoint(cloudWatch, clusterId, "IsIdle", start, end);
            assertEquals(start, idle.timestamp());
            assertEquals(1.0, idle.maximum());
            assertEquals(StandardUnit.NONE, idle.unit());
            Datapoint core = onlyDatapoint(cloudWatch, clusterId, "CoreNodesRunning", start, end);
            assertEquals(start, core.timestamp());
            assertEquals(2.0, core.maximum());
            assertEquals(StandardUnit.COUNT, core.unit());
            // With auto-termination, the core and task nodes' capacity in nodes, as no managed scaling policy says
            // otherwise.
            assertEquals(2.0, onlyDatapoint(cloudWatch, clusterId, "TotalNodesRequested", start, end).maximum());
            assertEquals(2.0, onlyDatapoint(cloudWatch, clusterId, "TotalNodesRunning", start, end).maximum());
            // Auto-termination's one-minute metrics, in the minute that ended: idle, with no notebook kernel.
            Instant minute = end.minus(1, ChronoUnit.MINUTES);
            Datapoint autoIdle = onlyDatapoint(cloudWatch, clusterId, "AutoTerminationIsClusterIdle", minute, end, 60);
            assertEquals(minute, autoIdle.timestamp());
            assertEquals(1.0, autoIdle.maximum());
            assertEquals(0.0,
                    onlyDatapoint(cloudWatch, clusterId, "TotalNotebookKernels", minute, end, 60).maximum());
        } finally {
            terminateClusterAndAwaitCleanup(clusterId, emrService);
        }
    }

    /**
     * A cluster managed scaling resizes has its capacity and usage metrics in the minute that ended, CoreNodesRunning
     * among them, and its others in the five minutes, without those.
     */
    @Test
    void aClusterWithManagedScalingHasItsCapacityAndUsageMetricsInTheMinute() {
        String clusterId = emr("RunJobFlow", "{\"Name\":\"scaled-metrics\",\"ReleaseLabel\":\"emr-7.5.0\","
                + "\"ManagedScalingPolicy\":{\"ComputeLimits\":{\"UnitType\":\"Instances\","
                + "\"MinimumCapacityUnits\":1,\"MaximumCapacityUnits\":4}},"
                + "\"Instances\":{\"KeepJobFlowAliveWhenNoSteps\":true,\"InstanceGroups\":["
                + "{\"InstanceRole\":\"MASTER\",\"InstanceType\":\"m5.xlarge\",\"InstanceCount\":1},"
                + "{\"InstanceRole\":\"CORE\",\"InstanceType\":\"m5.xlarge\",\"InstanceCount\":2}]}}")
                .then().statusCode(200).extract().jsonPath().getString("JobFlowId");
        try (CloudWatchClient cloudWatch = AwsTestClients.create(CloudWatchClient.builder(), "000000000000",
                Region.US_EAST_1)) {
            // Two hours back, which neither the application's own publisher nor the other test publishes.
            Instant end = Instant.now().truncatedTo(ChronoUnit.HOURS).minus(2, ChronoUnit.HOURS);
            Instant start = end.minus(5, ChronoUnit.MINUTES);
            Instant minute = end.minus(1, ChronoUnit.MINUTES);
            new EmrMetricsPublisher(emrService, metricsService, instanceTypes::defaultVcpus, Runnable::run,
                    Runnable::run, true, 0)
                    .publish(end.plusSeconds(1));

            // One IsIdle in the five minutes, the minute's.
            Datapoint idle = onlyDatapoint(cloudWatch, clusterId, "IsIdle", start, end, 60);
            assertEquals(minute, idle.timestamp());
            assertEquals(1.0, idle.maximum());
            Datapoint requested = onlyDatapoint(cloudWatch, clusterId, "TotalNodesRequested", start, end, 60);
            assertEquals(minute, requested.timestamp());
            assertEquals(2.0, requested.maximum());
            assertEquals(2.0, onlyDatapoint(cloudWatch, clusterId, "CoreNodesRunning", start, end, 60).maximum());
            // The node counts that are no capacity metric stay in the five minutes.
            Datapoint pending = onlyDatapoint(cloudWatch, clusterId, "CoreNodesPending", start, end);
            assertEquals(start, pending.timestamp());
            assertEquals(0.0, pending.maximum());
        } finally {
            terminateClusterAndAwaitCleanup(clusterId, emrService);
        }
    }

    private static Datapoint onlyDatapoint(CloudWatchClient cloudWatch, String clusterId, String metric,
                                           Instant start, Instant end) {
        return onlyDatapoint(cloudWatch, clusterId, metric, start, end, 300);
    }

    private static Datapoint onlyDatapoint(CloudWatchClient cloudWatch, String clusterId, String metric,
                                           Instant start, Instant end, int period) {
        List<Datapoint> datapoints = cloudWatch.getMetricStatistics(request -> request.namespace(NAMESPACE)
                .metricName(metric).dimensions(dimension -> dimension.name("JobFlowId").value(clusterId))
                .startTime(start).endTime(end).period(period).statistics(Statistic.MAXIMUM)).datapoints();
        assertEquals(1, datapoints.size(), datapoints.toString());
        return datapoints.getFirst();
    }
}
