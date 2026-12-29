package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudwatch.logs.model.LogEvent;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService.Datapoint;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CloudWatchLogsMetricsPublisherTest {

    private static final String ACCOUNT = "111111111111";
    private static final String OTHER_ACCOUNT = "222222222222";
    private static final String REGION = "eu-west-1";
    private static final Instant MINUTE = Instant.now().truncatedTo(ChronoUnit.MINUTES);

    private final RegionResolver resolver = new RegionResolver(REGION, ACCOUNT);
    private final CloudWatchMetricsService metrics = new CloudWatchMetricsService(new InMemoryStorageFactory(ACCOUNT), resolver);
    private final CloudWatchLogsMetricsPublisher publisher = new CloudWatchLogsMetricsPublisher(metrics, resolver, true, 1000);

    @Test
    void countsAcceptedBatchesByGroupAndAccountInTheirIngestionMinute() {
        ingest(publisher, null, REGION, "orders", MINUTE, 2);
        ingest(publisher, ACCOUNT, REGION, "orders", MINUTE.plusSeconds(59), 1);
        ingest(publisher, ACCOUNT, REGION, "carts", MINUTE, 4);
        ingest(publisher, OTHER_ACCOUNT, REGION, "orders", MINUTE, 5);
        ingest(publisher, ACCOUNT, "us-east-1", "orders", MINUTE, 6);
        ingest(publisher, ACCOUNT, REGION, "orders", MINUTE.plusSeconds(60), 8);

        publisher.publish(MINUTE.plusSeconds(61));
        assertCount("orders", MINUTE, 3);
        assertCount("carts", MINUTE, 4);
        assertCount(null, MINUTE, 7);
        assertEquals(List.of(), points("orders", MINUTE.plusSeconds(60)));

        publisher.publish(MINUTE.plusSeconds(121));
        assertCount("orders", MINUTE.plusSeconds(60), 8);
        assertCount(null, MINUTE.plusSeconds(60), 8);
    }

    @Test
    void resetAndAccountPurgeDiscardOnlyThePendingCountsTheyOwn() {
        ingest(publisher, ACCOUNT, REGION, "orders", MINUTE, 1);
        publisher.purgeAccount(OTHER_ACCOUNT);
        publisher.publish(MINUTE.plusSeconds(61));
        assertCount("orders", MINUTE, 1);

        Instant next = MINUTE.plusSeconds(60);
        ingest(publisher, ACCOUNT, REGION, "orders", next, 1);
        publisher.purgeAccount(ACCOUNT);
        publisher.publish(next.plusSeconds(61));
        assertEquals(List.of(), points(null, next));

        Instant last = next.plusSeconds(60);
        ingest(publisher, ACCOUNT, REGION, "orders", last, 1);
        publisher.clear();
        publisher.publish(last.plusSeconds(61));
        assertEquals(List.of(), points("orders", last));
    }

    @Test
    void emptyBatchesAndDisabledServicesProduceNoDatapoints() {
        ingest(publisher, ACCOUNT, REGION, "orders", MINUTE, 0);
        publisher.publish(MINUTE.plusSeconds(61));
        for (CloudWatchLogsMetricsPublisher disabled : List.of(configured(false, true, true),
                configured(true, false, true), configured(true, true, false))) {
            ingest(disabled, ACCOUNT, REGION, "orders", MINUTE, 1);
            disabled.publish(MINUTE.plusSeconds(61));
        }
        assertEquals(List.of(), points("orders", MINUTE));
        assertEquals(List.of(), points(null, MINUTE));
    }

    private CloudWatchLogsMetricsPublisher configured(boolean logs, boolean publish, boolean cloudWatch) {
        EmulatorConfig config = mock(EmulatorConfig.class, Answers.RETURNS_DEEP_STUBS);
        when(config.services().cloudwatchlogs().enabled()).thenReturn(logs);
        when(config.services().cloudwatchlogs().cloudwatchMetricsEnabled()).thenReturn(publish);
        when(config.services().cloudwatchmetrics().enabled()).thenReturn(cloudWatch);
        return new CloudWatchLogsMetricsPublisher(metrics, resolver, config);
    }

    private static void ingest(CloudWatchLogsMetricsPublisher target, String account, String region, String group,
                               Instant ingestionTime, int size) {
        LogEvent event = new LogEvent();
        event.setIngestionTime(ingestionTime.toEpochMilli());
        target.onLogEventsIngested(new LogEventsIngested(account, region, group, "stream", Collections.nCopies(size, event)));
    }

    private void assertCount(String group, Instant minute, int count) {
        List<Datapoint> points = points(group, minute);
        assertEquals(1, points.size());
        assertEquals(count, points.getFirst().sum());
        assertEquals("None", points.getFirst().unit());
    }

    private List<Datapoint> points(String group, Instant minute) {
        List<Dimension> dimensions = group == null ? List.of() : List.of(new Dimension("LogGroupName", group));
        return metrics.getMetricStatistics("AWS/Logs", "IncomingLogEvents", dimensions, minute,
                minute.plusSeconds(60), 60, List.of("Sum"), null, REGION);
    }
}
