package io.floci.aws.core.common;

import org.jboss.logging.Logger;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * The records of logs a service delivers on a schedule, such as S3 server access logs or load balancer access logs,
 * kept per log until its next delivery. A delivery runs every interval on a {@link SweepWorker} and once more when
 * Floci shuts down, and hands each log's records to the service's writer. At most {@code maxPendingRecords} wait for
 * one log's delivery; later ones are dropped and counted, and the count is logged when that delivery runs. The
 * service forwards its startup, shutdown and reset events here.
 *
 * @param <K> what identifies a log, such as a source bucket and its target
 * @param <R> a record
 */
public final class LogDeliveryBuffer<K, R> {

    /** The most records a service keeps for one log's next delivery. */
    public static final int MAX_PENDING_RECORDS = 100_000;

    private static final Logger LOG = Logger.getLogger(LogDeliveryBuffer.class);

    /** Writes one log's records, delivered at {@code now}. */
    @FunctionalInterface
    public interface Writer<K, R> {
        void write(K log, List<R> records, Instant now);
    }

    // The records waiting for one log's next delivery, and how many more it turned away.
    private static final class Pending<R> {
        private final List<R> records = new ArrayList<>();
        private long dropped;
    }

    private final Clock clock;
    private final int maxPendingRecords;
    private final Function<K, String> describe;
    private final Writer<K, R> writer;
    private final SweepWorker worker;
    private final Map<K, Pending<R>> pending = new ConcurrentHashMap<>();

    /**
     * @param name              the worker's name, for its thread and log messages
     * @param enabled           whether deliveries run on a schedule; {@link #deliver()} runs one either way
     * @param intervalSeconds   the time between deliveries
     * @param clock             the time a delivery is made at
     * @param maxPendingRecords the most records one log keeps for its next delivery
     * @param describe          names a log's records in the warning about dropped ones
     * @param writer            writes a log's records
     */
    public LogDeliveryBuffer(String name, boolean enabled, long intervalSeconds, Clock clock, int maxPendingRecords,
                             Function<K, String> describe, Writer<K, R> writer) {
        this.clock = clock;
        this.maxPendingRecords = maxPendingRecords;
        this.describe = describe;
        this.writer = writer;
        this.worker = new SweepWorker(name, enabled, intervalSeconds, false, this::deliver);
    }

    /** Starts the scheduled deliveries. */
    public void start() {
        worker.start();
    }

    /** Keeps {@code record} for the next delivery of {@code log}. */
    public void record(K log, R record) {
        // One atomic step: a delivery takes a log's records away whole, so a record lands in them or in the next.
        pending.compute(log, (ignored, kept) -> {
            Pending<R> logPending = kept == null ? new Pending<>() : kept;
            if (logPending.records.size() < maxPendingRecords) {
                logPending.records.add(record);
            } else {
                logPending.dropped++;
            }
            return logPending;
        });
    }

    /** Delivers every record kept so far, unless a reset is under way. */
    public void deliver() {
        worker.tick(clock.instant());
    }

    /** The last delivery, when Floci shuts down: it waits for a running delivery rather than interrupting it. */
    public void deliverAndStop() {
        worker.pause();
        try {
            deliver(clock.instant());
        } finally {
            worker.stop();
        }
    }

    /** Before a reset: waits for a running delivery and holds the next ones. */
    public void pause() {
        worker.pause();
    }

    /** Drops every record waiting for a delivery. */
    public void clear() {
        pending.clear();
    }

    /** Drops the records of the {@code unwanted} logs, once a running delivery is done with those it took. */
    public void clear(Predicate<K> unwanted) {
        worker.betweenSweeps(() -> pending.keySet().removeIf(unwanted));
    }

    /** After a reset: deliveries run again. */
    public void resume() {
        worker.resume();
    }

    private void deliver(Instant now) {
        for (K log : List.copyOf(pending.keySet())) {
            Pending<R> logPending = pending.remove(log);
            if (logPending == null) {
                continue;
            }
            if (logPending.dropped > 0) {
                LOG.warnv("Dropped {0} {1}: more than {2} waited for delivery",
                        logPending.dropped, describe.apply(log), maxPendingRecords);
            }
            if (!logPending.records.isEmpty()) {
                writer.write(log, logPending.records, now);
            }
        }
    }
}
