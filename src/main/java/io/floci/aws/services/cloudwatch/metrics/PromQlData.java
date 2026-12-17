package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.services.cloudwatch.metrics.PromQlValue.Series;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;

/**
 * The samples a query reads, loaded once from the stored OTLP metrics in one read of the time all its selectors
 * cover, through a {@link PromQlScan}, which bounds the read by the guide's scan limits and execution timeout and
 * counts what is loaded against what a query may hold in memory. A sample is kept only when a selector that selects
 * its series reads at its time, so two selectors reading a day apart keep only their own windows. Each selector then
 * reads its series from here, in Prometheus's order of their labels, as Prometheus's storage hands them out.
 */
final class PromQlData {

    private final List<Series> series;

    private PromQlData(List<Series> series) {
        this.series = series;
    }

    static PromQlData load(PromQlScan scan, Iterable<OtlpMetricsService.StoredRequest> requests, String account,
                           String region, List<PromQlEngine.Read> reads) {
        Map<PromQlScan.Fingerprint, SortedMap<String, String>> labels = new LinkedHashMap<>();
        Map<PromQlScan.Fingerprint, PromQlPoints> samples = new LinkedHashMap<>();
        // The times each selected series is read at, as from and to pairs, those of the reads selecting it.
        Map<PromQlScan.Fingerprint, long[]> windows = new HashMap<>();
        if (!reads.isEmpty()) {
            List<PromQlSelector> selectors = new ArrayList<>(reads.size());
            long from = Long.MAX_VALUE;
            long to = Long.MIN_VALUE;
            for (PromQlEngine.Read read : reads) {
                selectors.add(read.selector());
                from = Math.min(from, read.from());
                to = Math.max(to, read.to());
            }
            scan.run(requests, account, region, selectors, from, to,
                    (set, fingerprint, first, millis, value, histogram) -> {
                        long[] times = first ? windows(scan, reads, set) : windows.get(fingerprint);
                        if (first) {
                            windows.put(fingerprint, times);
                        }
                        if (!covers(times, millis)) {
                            return;
                        }
                        // A stored histogram is converted only once the query keeps it.
                        PromQlHistogram converted = histogram == null ? null : scan.convert(histogram);
                        if (histogram != null && converted == null) {
                            return;
                        }
                        PromQlPoints points = samples.get(fingerprint);
                        if (points == null) {
                            labels.put(fingerprint, set);
                            points = new PromQlPoints();
                            samples.put(fingerprint, points);
                            scan.hold(0, PromQlScan.SERIES_BYTES);
                            scan.labels(set);
                        }
                        points.add(millis, value, converted);
                        scan.gather();
                        if (converted != null) {
                            // A histogram's buckets beside its sample, held as the query's own.
                            scan.histogram(converted);
                        }
                    });
        }
        List<Series> loaded = new ArrayList<>(labels.size());
        labels.forEach((fingerprint, set) -> {
            PromQlPoints points = samples.get(fingerprint);
            loaded.add(points.series(set));
            scan.gathered(points.size());
        });
        loaded.sort((left, right) -> PromQlSeries.ORDER.compare(left.labels(), right.labels()));
        return new PromQlData(loaded);
    }

    /** The times the reads whose selector selects a series read it at, held as the query's own bookkeeping. */
    private static long[] windows(PromQlScan scan, List<PromQlEngine.Read> reads, SortedMap<String, String> labels) {
        long[] times = new long[2 * reads.size()];
        int count = 0;
        for (PromQlEngine.Read read : reads) {
            if (read.selector().matches(labels, scan::work)) {
                times[count++] = read.from();
                times[count++] = read.to();
            }
        }
        scan.hold(0, PromQlScan.ENTRY_BYTES + (long) Long.BYTES * count);
        return Arrays.copyOf(times, count);
    }

    private static boolean covers(long[] times, long millis) {
        for (int i = 0; i < times.length; i += 2) {
            if (millis >= times[i] && millis <= times[i + 1]) {
                return true;
            }
        }
        return false;
    }

    /** The loaded series {@code selector} selects, in order of their labels, each matcher a unit of {@code work}. */
    List<Series> select(PromQlSelector selector, Runnable work) {
        List<Series> selected = new ArrayList<>();
        for (Series loaded : series) {
            if (selector.matches(loaded.labels(), work)) {
                selected.add(loaded);
            }
        }
        return selected;
    }

    /** The index of the first sample after {@code millis}, or the sample count when none is. */
    static int after(long[] millis, long time) {
        int index = Arrays.binarySearch(millis, time);
        return index >= 0 ? index + 1 : -index - 1;
    }
}
