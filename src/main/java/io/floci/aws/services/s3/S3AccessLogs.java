package io.floci.aws.services.s3;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.LogDeliveryBuffer;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.Resettable;
import io.floci.aws.lifecycle.ShutdownHook;
import io.floci.aws.lifecycle.ShutdownOrder;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * The server access log records of the buckets that log, kept until they are delivered to each one's target bucket,
 * every {@code floci.services.s3.server-access-logs-flush-interval-seconds} and when Floci shuts down. Each delivery
 * writes a source bucket's records as log objects of at most {@value #MAX_RECORDS_PER_OBJECT} records, partitioned by
 * event time into one day each, under the key the S3 API Reference's {@code SimplePrefix} and {@code PartitionedPrefix}
 * describe. Delivery is best-effort, as S3's is: records whose target bucket is gone, or is not the source bucket
 * owner's, are dropped, and so are those beyond {@value #MAX_PENDING_RECORDS} waiting for one bucket's next delivery.
 */
@ApplicationScoped
public class S3AccessLogs implements Resettable, ShutdownHook {

    static final int MAX_RECORDS_PER_OBJECT = 1_000;
    static final int MAX_PENDING_RECORDS = 100_000;

    private static final Logger LOG = Logger.getLogger(S3AccessLogs.class);
    private static final DateTimeFormatter KEY_TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd-HH-mm-ss").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter PARTITION_DATE =
            DateTimeFormatter.ofPattern("yyyy/MM/dd").withZone(ZoneOffset.UTC);

    /** The log a record goes to: a source bucket, in its account and Region, and where its logs go. */
    record Log(String accountId, String region, String sourceBucket, S3AccessLogTarget target) {
    }

    private final S3Service s3Service;
    private final int maxRecordsPerObject;
    private final LogDeliveryBuffer<Log, S3AccessLogRecord> buffer;

    @Inject
    public S3AccessLogs(S3Service s3Service, EmulatorConfig config) {
        this(s3Service, config, Clock.systemUTC(), MAX_RECORDS_PER_OBJECT, MAX_PENDING_RECORDS);
    }

    S3AccessLogs(S3Service s3Service, EmulatorConfig config, Clock clock, int maxRecordsPerObject,
                 int maxPendingRecords) {
        this.s3Service = s3Service;
        this.maxRecordsPerObject = maxRecordsPerObject;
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
        if (log.target().keyFormat() != S3AccessLogTarget.KeyFormat.EVENT_TIME) {
            write(log, now, records);
            return;
        }
        // One object per day the requests were made, keyed at that day's midnight, as EventTime partitions.
        Map<LocalDate, List<S3AccessLogRecord>> byDay = new TreeMap<>();
        records.forEach(record -> byDay.computeIfAbsent(LocalDate.ofInstant(record.time(), ZoneOffset.UTC),
                ignored -> new ArrayList<>()).add(record));
        byDay.forEach((day, dayRecords) -> write(log, day.atStartOfDay(ZoneOffset.UTC).toInstant(), dayRecords));
    }

    private void write(Log log, Instant keyTime, List<S3AccessLogRecord> records) {
        for (int from = 0; from < records.size(); from += maxRecordsPerObject) {
            List<S3AccessLogRecord> batch = records.subList(from, Math.min(records.size(), from + maxRecordsPerObject));
            StringBuilder body = new StringBuilder();
            batch.forEach(record -> body.append(record.line()).append('\n'));
            try {
                s3Service.putObject(log.target().bucket(), key(log, keyTime),
                        body.toString().getBytes(StandardCharsets.UTF_8), "text/plain", Map.of());
            } catch (RuntimeException e) {
                LOG.warnv(e, "Dropped {0} server access log records of bucket {1}: target bucket {2} took none",
                        batch.size(), log.sourceBucket(), log.target().bucket());
            }
        }
    }

    /** The key of a log object of {@code log} at {@code time}, in the target's key format. */
    static String key(Log log, Instant time) {
        S3AccessLogTarget target = log.target();
        String unique = String.format("%016X", ThreadLocalRandom.current().nextLong());
        String name = KEY_TIME.format(time) + "-" + unique;
        if (target.keyFormat() == S3AccessLogTarget.KeyFormat.SIMPLE) {
            return target.prefix() + name;
        }
        return target.prefix() + log.accountId() + "/" + log.region() + "/" + log.sourceBucket() + "/"
                + PARTITION_DATE.format(time) + "/" + name;
    }
}
