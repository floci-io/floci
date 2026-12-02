package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.RequestContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * CloudWatch's PromQL discovery operations over the OTLP metrics of the caller's account in the request's Region,
 * which {@link OtlpMetricsService}'s account-aware store holds apart from every other account's:
 * GetSeries ({@code /api/v1/series}) and GetLabels ({@code /api/v1/labels}, {@code /api/v1/label/<name>/values}).
 *
 * <p>The user guide caps a discovery response at 10,000 series or labels, fewer with {@code limit}: "When the matching
 * labels exceed the cap, the response is truncated and a message is included in the standard Prometheus warnings
 * field. The HTTP status code remains 200." The warning is the one Prometheus gives a discovery response its limit
 * truncated. A request whose {@code start} and {@code end} are more than 30 days apart is refused with a 422 ("Max
 * range per request"), as is one that would scan more than 100,000 series or 300,000,000 samples in a 24-hour window
 * ("Max series scanned per 24h window", "Max samples scanned per 24h window"), the windows being UTC days, and one
 * still running after 20 seconds ("Execution timeout"), whatever it selects.
 *
 * <p>The stored requests are read one at a time, and what a request keeps stays bounded however much is stored: the
 * results it may answer with, its smallest {@code limit} in Prometheus's order, and fingerprints of the label sets it
 * counts toward the scan limits and of those its selectors were matched against: 128 bits of a SHA-256 digest, which
 * no two label sets can be made to share.
 */
@ApplicationScoped
public class PromQlDiscovery {

    static final int MAX_RESULTS = 10_000;
    static final String TRUNCATED = "results truncated due to limit";
    static final int MAX_SERIES_PER_WINDOW = 100_000;
    static final long MAX_SAMPLES_PER_WINDOW = 300_000_000L;
    static final Duration EXECUTION_TIMEOUT = Duration.ofSeconds(20);
    private static final long MAX_RANGE_MILLIS = Duration.ofDays(30).toMillis();
    private static final long WINDOW_MILLIS = Duration.ofDays(1).toMillis();
    /** How many units of work, a data point read or a matcher evaluated, pass between two looks at the clock. */
    private static final int CLOCK_INTERVAL = 16;

    private final OtlpMetricsService metrics;
    private final RequestContext requestContext;
    private final int maxSeriesPerWindow;
    private final long maxSamplesPerWindow;
    private final Duration executionTimeout;
    private final LongSupplier nanoTime;

    /** A discovery result and the warnings its envelope carries. */
    record Discovered<T>(List<T> data, List<String> warnings) {
    }

    /** The first 128 bits of the SHA-256 digest of a label set ({@link Scan#fingerprint}). */
    record Fingerprint(long high, long low) {
    }

    @Inject
    public PromQlDiscovery(OtlpMetricsService metrics, RequestContext requestContext) {
        this(metrics, requestContext, MAX_SERIES_PER_WINDOW, MAX_SAMPLES_PER_WINDOW, EXECUTION_TIMEOUT,
                System::nanoTime);
    }

    PromQlDiscovery(OtlpMetricsService metrics, RequestContext requestContext, int maxSeriesPerWindow,
                    long maxSamplesPerWindow, Duration executionTimeout, LongSupplier nanoTime) {
        this.metrics = metrics;
        this.requestContext = requestContext;
        this.maxSeriesPerWindow = maxSeriesPerWindow;
        this.maxSamplesPerWindow = maxSamplesPerWindow;
        this.executionTimeout = executionTimeout;
        this.nanoTime = nanoTime;
    }

    /**
     * The label sets of the series any of {@code selectors} matches with a sample from {@code start} to {@code end},
     * in Prometheus's order.
     */
    Discovered<SortedMap<String, String>> series(List<PromQlSelector> selectors, long start, long end, Integer limit) {
        Smallest<SortedMap<String, String>> found = new Smallest<>(PromQlSeries.ORDER, limit);
        scan(selectors, start, end, found::offer);
        return found.discovered();
    }

    /** The label names of the series any of {@code selectors}, or none, matches, in Prometheus's sorted order. */
    Discovered<String> labels(List<PromQlSelector> selectors, Long start, Long end, Integer limit) {
        Smallest<String> found = new Smallest<>(Comparator.naturalOrder(), limit);
        scan(selectors, start, end, labels -> labels.keySet().forEach(found::offer));
        return found.discovered();
    }

    /** The values of label {@code name} on the series any of {@code selectors}, or none, matches, sorted. */
    Discovered<String> labelValues(String name, List<PromQlSelector> selectors, Long start, Long end, Integer limit) {
        PromQlSelector.checkLength("label name", name);
        Smallest<String> found = new Smallest<>(Comparator.naturalOrder(), limit);
        scan(selectors, start, end, labels -> {
            String value = PromQlSeries.label(labels, name);
            if (value != null) {
                found.offer(value);
            }
        });
        return found.discovered();
    }

    /** Hands {@code selected} each series the request selects, once, counting what it scans against the limits. */
    private void scan(List<PromQlSelector> selectors, Long start, Long end,
                      Consumer<SortedMap<String, String>> selected) {
        long from = start == null ? Long.MIN_VALUE : start;
        long to = end == null ? Long.MAX_VALUE : end;
        if (to < from) {
            throw PromQlException.badData("end timestamp must not be before start time");
        }
        if (start != null && end != null && exceedsMaxRange(start, end)) {
            throw new PromQlException(422, PromQlException.EXECUTION,
                    "the time range between start and end exceeds the maximum of 30 days");
        }
        String region = requestContext.getRegion();
        Scan scan = new Scan();
        PromQlSeries.forEachPoint(metrics.eachRequest(region), requestContext.getAccountId(), region,
                (labels, millis, value) -> {
                    scan.work();
                    if (millis < from || millis > to) {
                        return;
                    }
                    Fingerprint fingerprint = scan.fingerprint(labels);
                    if (scan.selects(selectors, labels, fingerprint) && scan.count(fingerprint, millis)) {
                        selected.accept(labels);
                    }
                });
    }

    /** The series and samples a request has scanned, in all and in each 24-hour window, and the time it may run. */
    private final class Scan {

        private final Set<Fingerprint> selected = new HashSet<>();
        private final Map<Fingerprint, Boolean> decided = new HashMap<>();
        private final Map<Long, Set<Fingerprint>> seriesByWindow = new HashMap<>();
        private final Map<Long, long[]> samplesByWindow = new HashMap<>();
        private final long started = nanoTime.getAsLong();
        private final MessageDigest digest = sha256();
        private final byte[] length = new byte[Integer.BYTES];
        private int sinceClock;

        /** The fingerprint of a label set: its names and values, each its UTF-8 bytes after their length. */
        Fingerprint fingerprint(SortedMap<String, String> labels) {
            for (Map.Entry<String, String> label : labels.entrySet()) {
                update(label.getKey());
                update(label.getValue());
            }
            ByteBuffer hash = ByteBuffer.wrap(digest.digest());
            return new Fingerprint(hash.getLong(), hash.getLong());
        }

        private void update(String text) {
            byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
            ByteBuffer.wrap(length).putInt(bytes.length);
            digest.update(length);
            digest.update(bytes);
        }

        /** Counts a unit of work, and refuses the request once it has run past the execution timeout. */
        void work() {
            if (++sinceClock < CLOCK_INTERVAL) {
                return;
            }
            sinceClock = 0;
            if (nanoTime.getAsLong() - started > executionTimeout.toNanos()) {
                throw new PromQlException(422, PromQlException.EXECUTION, "the query exceeded the execution "
                        + "timeout of " + executionTimeout.toSeconds() + " seconds");
            }
        }

        /**
         * Whether any of {@code selectors}, or none given, selects a series, each matcher a unit of work. A series is
         * matched once, however many data points it has, while the decisions kept stay within the series a window
         * may scan; past that, each data point is matched again.
         */
        boolean selects(List<PromQlSelector> selectors, SortedMap<String, String> labels, Fingerprint fingerprint) {
            if (selectors.isEmpty()) {
                return true;
            }
            Boolean known = decided.get(fingerprint);
            if (known != null) {
                return known;
            }
            boolean matched = false;
            for (PromQlSelector selector : selectors) {
                if (selector.matches(labels, this::work)) {
                    matched = true;
                    break;
                }
            }
            if (decided.size() < maxSeriesPerWindow) {
                decided.put(fingerprint, matched);
            }
            return matched;
        }

        /**
         * Counts a sample of a selected series in its window, refusing the request past the window's limits, and
         * whether the series is selected for the first time.
         */
        boolean count(Fingerprint fingerprint, long millis) {
            long window = Math.floorDiv(millis, WINDOW_MILLIS);
            if (++samplesByWindow.computeIfAbsent(window, ignored -> new long[1])[0] > maxSamplesPerWindow) {
                throw new PromQlException(422, PromQlException.EXECUTION, "the query would scan more than "
                        + maxSamplesPerWindow + " samples in a 24-hour window");
            }
            Set<Fingerprint> series = seriesByWindow.computeIfAbsent(window, ignored -> new HashSet<>());
            if (series.add(fingerprint) && series.size() > maxSeriesPerWindow) {
                throw new PromQlException(422, PromQlException.EXECUTION, "the query would scan more than "
                        + maxSeriesPerWindow + " series in a 24-hour window");
            }
            return selected.add(fingerprint);
        }
    }

    /** The smallest {@code limit} values offered, in order, and whether any other was offered. */
    private static final class Smallest<T> {

        private final TreeSet<T> kept;
        private final int limit;
        private boolean truncated;

        Smallest(Comparator<? super T> order, Integer limit) {
            this.kept = new TreeSet<>(order);
            this.limit = limit == null ? MAX_RESULTS : limit;
        }

        void offer(T value) {
            if (kept.add(value) && kept.size() > limit) {
                kept.pollLast();
                truncated = true;
            }
        }

        Discovered<T> discovered() {
            return new Discovered<>(new ArrayList<>(kept), truncated ? List.of(TRUNCATED) : List.of());
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    private static boolean exceedsMaxRange(long start, long end) {
        try {
            return Math.subtractExact(end, start) > MAX_RANGE_MILLIS;
        } catch (ArithmeticException e) {
            return true;
        }
    }
}
