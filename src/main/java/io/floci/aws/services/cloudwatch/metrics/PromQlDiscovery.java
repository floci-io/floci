package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.RequestContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.SortedMap;
import java.util.TreeSet;
import java.util.function.Consumer;

/**
 * CloudWatch's PromQL discovery operations over the OTLP metrics of the caller's account in the request's Region,
 * which {@link OtlpMetricsService}'s account-aware store holds apart from every other account's:
 * GetSeries ({@code /api/v1/series}) and GetLabels ({@code /api/v1/labels}, {@code /api/v1/label/<name>/values}).
 *
 * <p>The user guide caps a discovery response at 10,000 series or labels, fewer with {@code limit}: "When the matching
 * labels exceed the cap, the response is truncated and a message is included in the standard Prometheus warnings
 * field. The HTTP status code remains 200." The warning is the one Prometheus gives a discovery response its limit
 * truncated. A request whose {@code start} and {@code end} are more than 30 days apart is refused with a 422 ("Max
 * range per request"), and its read of the stored metrics is bounded as {@link PromQlScan} bounds it. Of the results,
 * it keeps only its smallest {@code limit} in Prometheus's order, so what it holds stays bounded however much is
 * stored.
 */
@ApplicationScoped
public class PromQlDiscovery {

    static final int MAX_RESULTS = 10_000;
    static final String TRUNCATED = "results truncated due to limit";
    private static final long MAX_RANGE_MILLIS = Duration.ofDays(30).toMillis();

    private final OtlpMetricsService metrics;
    private final RequestContext requestContext;
    private final PromQlScan.Limits limits;

    /** A discovery result and the warnings its envelope carries. */
    record Discovered<T>(List<T> data, List<String> warnings) {
    }

    @Inject
    public PromQlDiscovery(OtlpMetricsService metrics, RequestContext requestContext) {
        this(metrics, requestContext, PromQlScan.Limits.GUIDE);
    }

    PromQlDiscovery(OtlpMetricsService metrics, RequestContext requestContext, PromQlScan.Limits limits) {
        this.metrics = metrics;
        this.requestContext = requestContext;
        this.limits = limits;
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

    /** Hands {@code selected} each series the request selects, once. */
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
        // Closed, so the scan gives back what its bookkeeping held.
        try (PromQlScan scan = new PromQlScan(limits)) {
            scan.run(metrics.eachRequest(region), requestContext.getAccountId(), region, selectors, from, to,
                    (labels, fingerprint, first, millis, value) -> {
                        if (first) {
                            selected.accept(labels);
                        }
                    });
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

    private static boolean exceedsMaxRange(long start, long end) {
        try {
            return Math.subtractExact(end, start) > MAX_RANGE_MILLIS;
        } catch (ArithmeticException e) {
            return true;
        }
    }
}
