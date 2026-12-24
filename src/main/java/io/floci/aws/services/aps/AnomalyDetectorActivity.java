package io.floci.aws.services.aps;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * What each anomaly detector's evaluations came to since its CloudWatch metrics were last read: how many ran, how many
 * failed, how many were missed and how long each took. An evaluation is missed when a whole interval passes without
 * one starting, as when an evaluation, or one of another detector's on the same thread, runs past the interval. The
 * first is due when the evaluations are scheduled, so a detector still waiting for its first start misses intervals
 * too. Such an interval counts once it has passed, at the next start or the next read, whichever comes first, so an
 * evaluation that never ends still shows; a Put starts the count again for the revision it schedules. Detectors are
 * named by the service's schedule ID. One that publishes nothing records nothing, so a Floci whose metrics are off
 * keeps no counts.
 */
final class AnomalyDetectorActivity {

    /** What a detector's evaluations came to: counts, and the count, sum, least and most of their seconds. */
    record Snapshot(long evaluations, long failures, long missed, long durations, double durationSum,
                    double durationMinimum, double durationMaximum) {

        static final Snapshot NONE = new Snapshot(0, 0, 0, 0, 0, 0, 0);
    }

    private static final class Counts {
        private String revision;
        private long lastStartMillis;
        private long intervalMillis;
        /** The intervals since the last start already counted as missed, by a read before the next start. */
        private long missedSinceStart;
        private long evaluations;
        private long failures;
        private long missed;
        private long durations;
        private double durationSum;
        private double durationMinimum;
        private double durationMaximum;
    }

    private final boolean recording;
    private final Map<String, Counts> counts = new HashMap<>();

    AnomalyDetectorActivity(boolean recording) {
        this.recording = recording;
    }

    /**
     * The evaluations of {@code revision} of the detector {@code id} were scheduled every {@code intervalSeconds}, the
     * first due at {@code dueMillis}: each whole interval that passes after that without one starting is missed.
     */
    synchronized void scheduled(String id, String revision, long dueMillis, long intervalSeconds) {
        if (!recording) {
            return;
        }
        Counts detector = counts.computeIfAbsent(id, ignored -> new Counts());
        detector.revision = revision;
        detector.intervalMillis = intervalSeconds * 1000;
        // As if one had started an interval before the first is due, so the intervals after that are counted alike.
        detector.lastStartMillis = dueMillis - detector.intervalMillis;
        detector.missedSinceStart = 0;
    }

    /**
     * An evaluation of {@code revision} of the detector {@code id}, every {@code intervalSeconds}, starting at
     * {@code startMillis}; the intervals since its last start that saw none start are missed.
     */
    synchronized void started(String id, String revision, long startMillis, long intervalSeconds) {
        if (!recording) {
            return;
        }
        Counts detector = counts.computeIfAbsent(id, ignored -> new Counts());
        if (revision.equals(detector.revision)) {
            detector.missed += Math.max(0, missedBy(detector, startMillis) - detector.missedSinceStart);
        }
        detector.revision = revision;
        detector.lastStartMillis = startMillis;
        detector.intervalMillis = intervalSeconds * 1000;
        detector.missedSinceStart = 0;
    }

    /** The whole intervals between {@code detector}'s last start and {@code millis} that saw none start. */
    private static long missedBy(Counts detector, long millis) {
        return Math.max(0, (millis - detector.lastStartMillis) / detector.intervalMillis - 1);
    }

    /** The evaluation of the detector {@code id} last {@link #started} ended, failed or not, {@code millis} later. */
    synchronized void ended(String id, boolean failed, long millis) {
        Counts detector = counts.get(id);
        if (detector == null) {
            return;
        }
        double seconds = millis / 1000.0;
        detector.evaluations++;
        detector.failures += failed ? 1 : 0;
        detector.durationMinimum = detector.durations == 0 ? seconds : Math.min(detector.durationMinimum, seconds);
        detector.durationMaximum = detector.durations == 0 ? seconds : Math.max(detector.durationMaximum, seconds);
        detector.durations++;
        detector.durationSum += seconds;
    }

    /**
     * What each detector in {@code ids} came to since the last drain, at {@code nowMillis}, counted again from
     * nothing; the counts of a detector not in {@code ids}, one deleted since, are dropped. {@code evaluating} gives
     * the revision each detector evaluates now: the intervals that have passed without a start of that revision since
     * its last are missed, and none are for a detector not in it or since started for another revision.
     */
    synchronized Map<String, Snapshot> drain(Set<String> ids, Map<String, String> evaluating, long nowMillis) {
        counts.keySet().retainAll(ids);
        Map<String, Snapshot> drained = new HashMap<>();
        for (Map.Entry<String, Counts> entry : counts.entrySet()) {
            Counts detector = entry.getValue();
            if (detector.revision != null && detector.revision.equals(evaluating.get(entry.getKey()))) {
                long due = missedBy(detector, nowMillis);
                if (due > detector.missedSinceStart) {
                    detector.missed += due - detector.missedSinceStart;
                    detector.missedSinceStart = due;
                }
            }
            drained.put(entry.getKey(), new Snapshot(detector.evaluations, detector.failures, detector.missed,
                    detector.durations, detector.durationSum, detector.durationMinimum, detector.durationMaximum));
            detector.evaluations = 0;
            detector.failures = 0;
            detector.missed = 0;
            detector.durations = 0;
            detector.durationSum = 0;
            detector.durationMinimum = 0;
            detector.durationMaximum = 0;
        }
        return drained;
    }
}
