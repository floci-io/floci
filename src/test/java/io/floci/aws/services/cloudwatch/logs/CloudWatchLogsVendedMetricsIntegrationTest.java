package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.TestAccounts;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.cloudwatch.model.Datapoint;
import software.amazon.awssdk.services.cloudwatch.model.Dimension;
import software.amazon.awssdk.services.cloudwatch.model.Statistic;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.cloudwatchlogs.model.InputLogEvent;
import software.amazon.awssdk.services.cloudwatchlogs.model.InvalidParameterException;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class CloudWatchLogsVendedMetricsIntegrationTest {

    @Test
    void putLogEventsPublishesAcceptedEventsToTheGroupAndAccount() {
        String account = TestAccounts.randomId();
        String group = "/incoming-events/orders";
        Instant sent = Instant.now();
        long earlier = sent.minusSeconds(600).toEpochMilli();
        InputLogEvent first = InputLogEvent.builder().timestamp(earlier).message("one").build();
        InputLogEvent second = InputLogEvent.builder().timestamp(earlier + 1).message("two").build();
        try (CloudWatchLogsClient logs = AwsTestClients.create(CloudWatchLogsClient.builder(), account, Region.US_EAST_1);
             CloudWatchClient metrics = AwsTestClients.create(CloudWatchClient.builder(), account, Region.US_EAST_1)) {
            logs.createLogGroup(request -> request.logGroupName(group));
            try {
                logs.createLogStream(request -> request.logGroupName(group).logStreamName("stream"));
                assertThrows(InvalidParameterException.class, () -> logs.putLogEvents(request -> request
                        .logGroupName(group).logStreamName("stream").logEvents(second, first)));
                logs.putLogEvents(request -> request.logGroupName(group).logStreamName("stream").logEvents(first, second));

                Dimension dimension = Dimension.builder().name("LogGroupName").value(group).build();
                await().atMost(Duration.ofSeconds(90)).pollInterval(Duration.ofSeconds(2)).untilAsserted(() -> {
                    assertEquals(2.0, count(metrics, sent, List.of(dimension)));
                    assertEquals(2.0, count(metrics, sent, List.of()));
                });
            } finally {
                logs.deleteLogGroup(request -> request.logGroupName(group));
            }
        }
    }

    private static double count(CloudWatchClient metrics, Instant sent, List<Dimension> dimensions) {
        return metrics.getMetricStatistics(request -> request.namespace("AWS/Logs").metricName("IncomingLogEvents")
                        .dimensions(dimensions).period(60).statistics(Statistic.SUM)
                        .startTime(sent.minusSeconds(60)).endTime(sent.plusSeconds(120)))
                .datapoints().stream().mapToDouble(Datapoint::sum).sum();
    }
}
