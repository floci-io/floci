package io.floci.aws.services.cloudwatch.metrics;

import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The warnings and informational annotations a query's evaluation gives, as Prometheus's {@code util/annotations} keeps
 * and renders them: one for each message, the last place it was given at kept, each written {@code PromQL warning:
 * <message> (<line>:<column>)} or {@code PromQL info: ...} with the place of the expression it is about, and at most
 * 10 of each in a response, then how many more there were.
 */
final class PromQlAnnotations {

    /** The warnings, and the infos, a response carries at most, as Prometheus's API passes them. */
    static final int MAX_INFOS = 10;

    private final String query;
    private final Map<PromQlExpr, Integer> starts;
    private final Map<String, Integer> infos = new LinkedHashMap<>();
    private final Map<String, Integer> warnings = new LinkedHashMap<>();
    /** The details of the infos that merge each time they are given into one, by message. */
    private final Map<String, Merged> merged = new HashMap<>();
    /** The scan whose budget each message kept is counted against, once the query has one. */
    private PromQlScan scan;

    PromQlAnnotations(String query, Map<PromQlExpr, Integer> starts) {
        this.query = query;
        this.starts = starts;
    }

    /** The annotations of a query nothing records the places of, as in a test's own evaluation. */
    static PromQlAnnotations none() {
        return new PromQlAnnotations("", new IdentityHashMap<>());
    }

    /** Counts each message kept from now on against {@code scan}'s budget, as the query holds it until it ends. */
    void chargeTo(PromQlScan scan) {
        this.scan = scan;
    }

    /** An informational annotation, {@code message} about the expression {@code at}. */
    void info(String message, PromQlExpr at) {
        add(infos, message, at);
    }

    /** A warning, {@code message} about the expression {@code at}. */
    void warning(String message, PromQlExpr at) {
        add(warnings, message, at);
    }

    /**
     * The info {@code histogram_quantile} gives when it raised a classic histogram's bucket counts to never fall, for
     * the expression {@code at} at {@code millis}: given again, it keeps its first place and adds the time, the bounds
     * raised and the most a count was raised by to those before, and counts the samples, as Prometheus merges its
     * {@code histogramQuantileForcedMonotonicityErr}.
     */
    void forcedMonotonicity(PromQlExpr at, long millis, double minBucket, double maxBucket, double maxDiff) {
        String message = "input to histogram_quantile needed to be fixed for monotonicity (see "
                + "https://prometheus.io/docs/prometheus/latest/querying/functions/#histogram_quantile)";
        Merged before = merged.get(message);
        if (before == null) {
            add(infos, message, at);
            merged.put(message, new Merged(millis, millis, minBucket, maxBucket, maxDiff, 0));
            return;
        }
        merged.put(message, new Merged(Math.min(before.minMillis(), millis), Math.max(before.maxMillis(), millis),
                minBucket < before.minBucket() ? minBucket : before.minBucket(),
                maxBucket > before.maxBucket() ? maxBucket : before.maxBucket(),
                maxDiff > before.maxDiff() ? maxDiff : before.maxDiff(), before.merges() + 1));
    }

    /** What a merging info has gathered: its times, the bounds raised, the most raised by, and how often merged. */
    private record Merged(long minMillis, long maxMillis, double minBucket, double maxBucket, double maxDiff,
                          int merges) {

        /** How Prometheus writes the details after the message, for a query it knows. */
        String details() {
            return ", from buckets " + PromQlHistogram.goG(minBucket) + " to " + PromQlHistogram.goG(maxBucket)
                    + ", with a max diff of " + PromQlHistogram.goG(maxDiff, 2) + ", over " + (merges + 1)
                    + " samples from " + rfc3339(minMillis) + " to " + rfc3339(maxMillis);
        }

        private static String rfc3339(long millis) {
            return DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochSecond(millis / 1000));
        }
    }

    private void add(Map<String, Integer> annotations, String message, PromQlExpr at) {
        // Prometheus keys an annotation by its message, so the same message again keeps only its last place.
        if (annotations.remove(message) == null && scan != null) {
            scan.hold(0, PromQlScan.ENTRY_BYTES + 2L * message.length());
        }
        annotations.put(message, starts.getOrDefault(at, -1));
    }

    /** The infos as a response gives them. */
    List<String> infos() {
        return rendered(infos, "PromQL info: ", " more info annotations omitted");
    }

    /** The warnings as a response gives them. */
    List<String> warnings() {
        return rendered(warnings, "PromQL warning: ", " more warning annotations omitted");
    }

    private List<String> rendered(Map<String, Integer> annotations, String prefix, String omitted) {
        List<String> rendered = new ArrayList<>();
        int skipped = 0;
        for (Map.Entry<String, Integer> annotation : annotations.entrySet()) {
            if (rendered.size() < MAX_INFOS) {
                Merged details = merged.get(annotation.getKey());
                rendered.add(prefix + annotation.getKey() + (details == null || query.isEmpty() ? ""
                        : details.details()) + place(annotation.getValue()));
            } else {
                skipped++;
            }
        }
        if (skipped > 0) {
            rendered.add(skipped + omitted);
        }
        return rendered;
    }

    /** {@code " (<line>:<column>)"} of a place in the query, as Prometheus's {@code StartPosInput} writes it. */
    private String place(int start) {
        if (start < 0 || query.isEmpty() || start > query.length()) {
            return "";
        }
        int line = 1;
        int lastBreak = -1;
        for (int i = 0; i < start; i++) {
            if (query.charAt(i) == '\n') {
                line++;
                lastBreak = i;
            }
        }
        return " (" + line + ":" + (start - lastBreak) + ")";
    }
}
