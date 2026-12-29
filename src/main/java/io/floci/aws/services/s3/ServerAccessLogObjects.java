package io.floci.aws.services.s3;

import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Writes a source bucket's server access log records to its target bucket as log objects of a limited number of
 * records, under the key the target's format gives: S3 buckets' logs and S3 Vectors' share both. With {@code EventTime}
 * the records are partitioned into one object per day, keyed at that day's midnight.
 */
public final class ServerAccessLogObjects {

    /** The most records one log object holds. */
    public static final int MAX_RECORDS = 1_000;

    private static final Logger LOG = Logger.getLogger(ServerAccessLogObjects.class);
    private static final DateTimeFormatter KEY_TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd-HH-mm-ss").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter PARTITION_DATE =
            DateTimeFormatter.ofPattern("yyyy/MM/dd").withZone(ZoneOffset.UTC);

    private final S3Service s3Service;
    private final int maxRecords;

    public ServerAccessLogObjects(S3Service s3Service, int maxRecords) {
        this.s3Service = s3Service;
        this.maxRecords = maxRecords;
    }

    /**
     * Writes {@code records}, delivered at {@code now}, to the target of {@code log}. Those of an object whose key
     * {@code permitted} refuses are dropped, and so are those the target bucket does not take.
     */
    public <R> void write(S3AccessLogs.Log log, List<R> records, Function<R, Instant> time, Function<R, String> line,
                          Instant now, Predicate<String> permitted) {
        if (log.target().keyFormat() != S3AccessLogTarget.KeyFormat.EVENT_TIME) {
            writeObjects(log, now, records, line, permitted);
            return;
        }
        Map<LocalDate, List<R>> byDay = new TreeMap<>();
        records.forEach(record -> byDay.computeIfAbsent(LocalDate.ofInstant(time.apply(record), ZoneOffset.UTC),
                ignored -> new ArrayList<>()).add(record));
        byDay.forEach((day, dayRecords) ->
                writeObjects(log, day.atStartOfDay(ZoneOffset.UTC).toInstant(), dayRecords, line, permitted));
    }

    private <R> void writeObjects(S3AccessLogs.Log log, Instant keyTime, List<R> records, Function<R, String> line,
                                  Predicate<String> permitted) {
        String target = log.target().bucket();
        for (int from = 0; from < records.size(); from += maxRecords) {
            List<R> batch = records.subList(from, Math.min(records.size(), from + maxRecords));
            String key = key(log, keyTime);
            if (!permitted.test(key)) {
                LOG.debugv("Dropped {0} server access log records of bucket {1}: target bucket {2} does not let {3} be "
                        + "written", batch.size(), log.sourceBucket(), target, key);
                continue;
            }
            StringBuilder body = new StringBuilder();
            batch.forEach(record -> body.append(line.apply(record)).append('\n'));
            try {
                s3Service.putObject(target, key, body.toString().getBytes(StandardCharsets.UTF_8), "text/plain",
                        Map.of());
            } catch (RuntimeException e) {
                LOG.warnv(e, "Dropped {0} server access log records of bucket {1}: target bucket {2} took none",
                        batch.size(), log.sourceBucket(), target);
            }
        }
    }

    /** The key of a log object of {@code log} at {@code time}, in the target's key format. */
    static String key(S3AccessLogs.Log log, Instant time) {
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
