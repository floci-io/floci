package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.MinuteMetricsPublisher;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.cloudwatch.metrics.model.MetricDatum;
import io.floci.aws.services.cloudwatch.metrics.model.VendedResource;
import io.floci.core.lifecycle.Resettable;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/** Publishes accepted log event counts by ingestion minute, for each log group and its account in the Region. */
@Singleton
public class CloudWatchLogsMetricsPublisher extends MinuteMetricsPublisher<CloudWatchLogsMetricsPublisher.Count>
        implements Resettable, AccountPurgeable {

    private final RegionResolver regionResolver;
    private final boolean enabled;
    private final Map<Bucket, Long> pending = new HashMap<>();
    private boolean resetting;

    record Bucket(String accountId, String region, List<Dimension> dimensions, long minute) {}
    record Count(Bucket bucket, long events) {}

    @Inject
    public CloudWatchLogsMetricsPublisher(CloudWatchMetricsService metrics, RegionResolver regionResolver,
                                          EmulatorConfig config) {
        this(metrics, regionResolver, config.services().cloudwatchlogs().enabled()
                && config.services().cloudwatchlogs().cloudwatchMetricsEnabled()
                && config.services().cloudwatchmetrics().enabled(),
                config.services().cloudwatchmetrics().maxStoredDatapoints());
    }

    CloudWatchLogsMetricsPublisher(CloudWatchMetricsService metrics, RegionResolver regionResolver,
                                   boolean enabled, int maxStoredDatapoints) {
        super(metrics, "AWS/Logs", enabled, maxStoredDatapoints);
        this.regionResolver = regionResolver;
        this.enabled = enabled;
    }

    void onStart(@Observes StartupEvent ignored) {
        start();
    }

    void onStop(@Observes @Priority(1000) ShutdownEvent ignored) {
        stop();
    }

    void onLogEventsIngested(@Observes LogEventsIngested batch) {
        if (!enabled || batch.events().isEmpty()) {
            return;
        }
        String account = batch.accountId() == null || batch.accountId().isBlank()
                ? regionResolver.getAccountId() : batch.accountId();
        // PutLogEvents assigns one ingestion time to the entire accepted batch.
        long minute = Instant.ofEpochMilli(batch.events().getFirst().getIngestionTime())
                .truncatedTo(ChronoUnit.MINUTES).getEpochSecond();
        long size = batch.events().size();
        List<Dimension> dimensions = List.of(new Dimension("LogGroupName", batch.logGroupName()));
        Bucket group = new Bucket(account, batch.region(), dimensions, minute);
        Bucket total = new Bucket(account, batch.region(), List.of(), minute);
        synchronized (pending) {
            pending.merge(group, size, Long::sum);
            pending.merge(total, size, Long::sum);
        }
    }

    @Override
    public synchronized void publish(Instant now) {
        if (!resetting) {
            super.publish(now);
        }
    }

    @Override
    protected List<Count> collectTargets(Instant now) {
        long lastMinute = endedMinute(now);
        List<Count> counts = new ArrayList<>();
        synchronized (pending) {
            Iterator<Map.Entry<Bucket, Long>> entries = pending.entrySet().iterator();
            while (entries.hasNext()) {
                Map.Entry<Bucket, Long> entry = entries.next();
                if (entry.getKey().minute() <= lastMinute) {
                    counts.add(new Count(entry.getKey(), entry.getValue()));
                    entries.remove();
                }
            }
        }
        return counts;
    }

    @Override
    protected List<MetricDatum> collectDatums(Count count, long timestampSeconds) {
        Bucket bucket = count.bucket();
        return List.of(MetricDatum.of("IncomingLogEvents", "None", count.events(), bucket.dimensions(), bucket.minute()));
    }

    @Override
    protected String accountId(Count count) {
        return count.bucket().accountId();
    }

    @Override
    protected String region(Count count) {
        return count.bucket().region();
    }

    @Override
    protected String targetName(Count count) {
        return count.bucket().dimensions().toString();
    }

    @Override
    protected VendedResource resource(Count count) {
        return null;
    }

    /** Wait for an active tick before the reset controller wipes storage. */
    @Override
    public synchronized void beforeReset() {
        resetting = true;
    }

    @Override
    public synchronized void clear() {
        synchronized (pending) {
            pending.clear();
        }
    }

    @Override
    public synchronized void afterReset() {
        resetting = false;
    }

    @Override
    public synchronized void purgeAccount(String accountId) {
        synchronized (pending) {
            pending.keySet().removeIf(bucket -> accountId.equals(bucket.accountId()));
        }
    }
}
