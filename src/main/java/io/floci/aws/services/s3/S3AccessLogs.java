package io.floci.aws.services.s3;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.LogDeliveryBuffer;
import io.floci.aws.core.common.RequestScopes;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.lifecycle.ShutdownHook;
import io.floci.core.lifecycle.ShutdownOrder;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.time.Instant;
import java.util.List;

/**
 * The server access log records of the buckets that log, kept until they are delivered to each one's target bucket,
 * every {@code floci.services.s3.server-access-logs-flush-interval-seconds} and when Floci shuts down. Each delivery
 * writes a source bucket's records as log objects of at most {@value #MAX_RECORDS_PER_OBJECT} records, partitioned by
 * event time into one day each, under the key the S3 API Reference's {@code SimplePrefix} and {@code PartitionedPrefix}
 * describe. Delivery is best-effort, as S3's is: records whose target bucket is gone, or is not the source bucket
 * owner's, are dropped, and so are those beyond {@value LogDeliveryBuffer#MAX_PENDING_RECORDS} waiting for one bucket's next delivery.
 */
@ApplicationScoped
public class S3AccessLogs implements Resettable, ShutdownHook {

    static final int MAX_RECORDS_PER_OBJECT = ServerAccessLogObjects.MAX_RECORDS;

    private static final Logger LOG = Logger.getLogger(S3AccessLogs.class);

    /** The log a record goes to: a source bucket, in its account and Region, and where its logs go. */
    public record Log(String accountId, String region, String sourceBucket, S3AccessLogTarget target) {
    }

    private final S3Service s3Service;
    private final ServerAccessLogObjects objects;
    private final LogDeliveryBuffer<Log, S3AccessLogRecord> buffer;

    @Inject
    public S3AccessLogs(S3Service s3Service, EmulatorConfig config) {
        this(s3Service, config, Clock.systemUTC(), MAX_RECORDS_PER_OBJECT,
                LogDeliveryBuffer.MAX_PENDING_RECORDS);
    }

    S3AccessLogs(S3Service s3Service, EmulatorConfig config, Clock clock, int maxRecordsPerObject,
                 int maxPendingRecords) {
        this.s3Service = s3Service;
        this.objects = new ServerAccessLogObjects(s3Service, maxRecordsPerObject);
        this.buffer = new LogDeliveryBuffer<>("s3-server-access-logs",
                config.services().s3().enabled() && config.services().s3().serverAccessLogsEnabled(),
                config.services().s3().serverAccessLogsFlushIntervalSeconds(), clock, maxPendingRecords,
                log -> "server access log records of bucket " + log.sourceBucket(),
                (log, records, now) -> RequestScopes.runAs(log.accountId(), log.region(),
                        () -> deliver(log, records, now)));
    }

    void onStart(@Observes StartupEvent ignored) {
        buffer.start();
    }

    /** Keeps {@code record} for the next delivery of {@code log}. */
    void record(Log log, S3AccessLogRecord record) {
        buffer.record(log, record);
    }

    /** Delivers every record kept so far, unless a reset is under way. */
    void deliver() {
        buffer.deliver();
    }

    @Override
    public String shutdownHookName() {
        return "S3 server access logs";
    }

    // Before storage is flushed, so the log objects of the last records are persisted with everything else.
    @Override
    public int shutdownOrder() {
        return ShutdownOrder.STREAM_CONSUMERS + 40;
    }

    @Override
    public void onShutdown() {
        buffer.deliverAndStop();
    }

    @Override
    public void beforeReset() {
        buffer.pause();
    }

    // Records made before a reset would otherwise reach a target bucket of the same name created after it.
    @Override
    public void clear() {
        buffer.clear();
    }

    @Override
    public void afterReset() {
        buffer.resume();
    }

    private void deliver(Log log, List<S3AccessLogRecord> records, Instant now) {
        // The target must be the source bucket owner's own, as PutBucketLogging's InvalidTargetBucketForLogging has
        // it: a bucket of that name another account owns, reachable with globalBucketNamespace, takes no logs.
        if (!s3Service.ownsBucket(log.target().bucket())) {
            LOG.debugv("Dropped {0} server access log records of bucket {1}: account {2} has no target bucket {3}",
                    records.size(), log.sourceBucket(), log.accountId(), log.target().bucket());
            return;
        }
        objects.write(log, records, S3AccessLogRecord::time, S3AccessLogRecord::line, now, key -> true);
    }
}
