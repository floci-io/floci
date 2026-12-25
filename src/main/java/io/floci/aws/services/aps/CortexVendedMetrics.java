package io.floci.aws.services.aps;

import io.floci.aws.services.aps.PrometheusTextFormat.Sample;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The AMP metrics of the CloudWatch metrics page that Cortex counts for each of its tenants: read once a minute from
 * Cortex's own {@code /metrics}, which holds every tenant's series under its {@code user} label. Each metric is read
 * from the Cortex series that counts what the page describes, as Cortex v1.22.0 names it:
 * <ul>
 *   <li>a rule group's evaluations, failed evaluations, missed iterations and last evaluation's duration, from the
 *       ruler's {@code cortex_prometheus_rule_*} series, by their {@code rule_group} label;</li>
 *   <li>the alerts the Alertmanager received, the notifications it failed to send and those its rate limits held
 *       back, from {@code cortex_alertmanager_alerts_received_total} (the valid alerts: invalid ones are counted
 *       apart), {@code cortex_alertmanager_notifications_failed_total} and
 *       {@code cortex_alertmanager_notification_rate_limited_total}, summed over their integrations;</li>
 *   <li>the discarded samples by reason, of the workspace and of each label set, from
 *       {@code cortex_discarded_samples_total} and {@code cortex_discarded_samples_per_labelset_total};</li>
 *   <li>each label set's active series and their limit, from the ingester's {@code cortex_ingester_usage_per_labelset}
 *       and {@code cortex_ingester_limits_per_labelset} series of the {@code max_series} limit, and its ingestion
 *       rate from the distributor's {@code cortex_distributor_received_samples_per_labelset_total};</li>
 *   <li>the query samples processed, the {@code totalQueryableSamples} the AMP user guide bills by, from the query
 *       frontend's {@code cortex_query_samples_scanned_total}, which counts Prometheus's total samples.</li>
 * </ul>
 * A counter gives the minute what it counted since the last read, and a gauge its value. A counter Cortex has reset,
 * as it does for a tenant whose rules or Alertmanager stop and start again, counts again from zero. A Cortex this
 * reader has not read before is read from zero when Floci started it, as it then counted only since; one given by
 * {@value CortexSidecarManager#URL_ENV} has its counts at the first read taken as where they stand, and only what it
 * counts after is sent.
 */
@ApplicationScoped
public class CortexVendedMetrics {

    /** What a Cortex series is: a counter, whose increase is sent, a gauge, whose value is, or a rate per second. */
    enum Kind {
        COUNT, GAUGE, RATE
    }

    /**
     * A Cortex series that gives an AMP metric.
     *
     * @param series the Cortex series' name
     * @param metric the AMP metric's name, as the page gives it
     * @param kind   how the series' samples give the metric's value
     * @param only   the label values a sample must have to count, such as the ingester's {@code limit}
     * @param labels the Cortex labels the metric keeps, as {@link #DIMENSIONS} names its dimensions; the others are
     *               summed over
     */
    record Source(String series, String metric, Kind kind, Map<String, String> only, List<String> labels) {
    }

    /**
     * A metric's value for the minute.
     *
     * @param tenant     the Cortex tenant, whose workspace it is
     * @param metric     the AMP metric's name
     * @param dimensions its dimensions besides the workspace's
     * @param namespace  the rule groups namespace whose rule group it is, or null for the workspace's own metrics
     * @param value      its value
     */
    record Reading(String tenant, String metric, Map<String, String> dimensions, String namespace, double value) {
    }

    static final String RULE_GROUP = "rule_group";
    /** The Cortex labels a metric keeps, and the dimensions CloudWatch's OTel enrichment page names them. */
    static final Map<String, String> DIMENSIONS = Map.of(
            RULE_GROUP, "RuleGroup",
            "reason", "Reason",
            "labelset", "LabelSet");
    private static final String USER = "user";
    private static final String LABEL_SET = "labelset";

    static final List<Source> SOURCES = List.of(
            new Source("cortex_prometheus_rule_evaluations_total", "RuleEvaluations", Kind.COUNT, Map.of(),
                    List.of(RULE_GROUP)),
            new Source("cortex_prometheus_rule_evaluation_failures_total", "RuleEvaluationFailures", Kind.COUNT,
                    Map.of(), List.of(RULE_GROUP)),
            new Source("cortex_prometheus_rule_group_iterations_missed_total", "RuleGroupIterationsMissed", Kind.COUNT,
                    Map.of(), List.of(RULE_GROUP)),
            new Source("cortex_prometheus_rule_group_last_duration_seconds", "RuleGroupLastEvaluationDuration",
                    Kind.GAUGE, Map.of(), List.of(RULE_GROUP)),
            new Source("cortex_alertmanager_alerts_received_total", "AlertManagerAlertsReceived", Kind.COUNT,
                    Map.of(), List.of()),
            new Source("cortex_alertmanager_notifications_failed_total", "AlertManagerNotificationsFailed",
                    Kind.COUNT, Map.of(), List.of()),
            new Source("cortex_alertmanager_notification_rate_limited_total", "AlertManagerNotificationsThrottled",
                    Kind.COUNT, Map.of(), List.of()),
            new Source("cortex_discarded_samples_total", "DiscardedSamples", Kind.COUNT, Map.of(),
                    List.of("reason")),
            new Source("cortex_discarded_samples_per_labelset_total", "DiscardedSamplesPerLabelSet", Kind.COUNT,
                    Map.of(), List.of(LABEL_SET, "reason")),
            new Source("cortex_ingester_usage_per_labelset", "ActiveSeriesPerLabelSet", Kind.GAUGE,
                    Map.of("limit", "max_series"), List.of(LABEL_SET)),
            new Source("cortex_ingester_limits_per_labelset", "ActiveSeriesLimitPerLabelSet", Kind.GAUGE,
                    Map.of("limit", "max_series"), List.of(LABEL_SET)),
            new Source("cortex_distributor_received_samples_per_labelset_total", "IngestionRatePerLabelSet",
                    Kind.RATE, Map.of(), List.of(LABEL_SET)),
            new Source("cortex_query_samples_scanned_total", "QuerySamplesProcessed", Kind.COUNT, Map.of(),
                    List.of()));

    private static final Map<String, Source> BY_SERIES = SOURCES.stream()
            .collect(Collectors.toUnmodifiableMap(Source::series, source -> source));
    /** How long a minute's rate is averaged over when no earlier read says. */
    private static final long MINUTE_MILLIS = 60_000;

    private final CortexAdminClient cortex;

    private long generation = -1;
    private String url;
    /** The counters' values at the last read, by series name and labels. */
    private Map<Series, Double> counters = Map.of();
    private long readMillis;

    /** A rule group: the namespace it is in and its name. */
    record RuleGroup(String namespace, String name) {
    }

    private record Series(String name, Map<String, String> labels) {
    }

    private record Key(String tenant, String metric, Map<String, String> dimensions, String namespace) {
    }

    @Inject
    public CortexVendedMetrics(CortexAdminClient cortex) {
        this.cortex = cortex;
    }

    /**
     * The minute's readings of the Cortex in use, read at {@code nowMillis}; none while no Cortex is, when it does not
     * give its metrics, whose counts the next read then adds to its own minute, or when another replaced it meanwhile.
     * Never starts a Cortex.
     */
    synchronized List<Reading> read(long nowMillis) {
        Optional<CortexSidecarManager.InUse> inUse = cortex.inUse();
        if (inUse.isEmpty()) {
            url = null;
            counters = Map.of();
            return List.of();
        }
        Optional<String> body = cortex.metrics(inUse.get().url());
        // A Cortex replaced while it was read may have answered as the next one, whose counts the next read takes.
        if (body.isEmpty() || !inUse.equals(cortex.inUse())) {
            return List.of();
        }
        return readings(inUse.get(), body.get(), nowMillis);
    }

    /** The readings of {@code body}, the metrics {@code inUse} gave at {@code nowMillis}. */
    synchronized List<Reading> readings(CortexSidecarManager.InUse inUse, String body, long nowMillis) {
        boolean known = inUse.generation() == generation && inUse.url().equals(url);
        // A Cortex not read before: one Floci started counted from zero, another's counts so far are not this minute's.
        boolean countsFromZero = known || inUse.startedHere();
        long elapsedMillis = known ? Math.max(1, nowMillis - readMillis) : MINUTE_MILLIS;
        Map<Series, Double> before = known ? counters : Map.of();
        Map<Series, Double> after = new HashMap<>();
        Map<Key, Double> values = new LinkedHashMap<>();
        Set<Key> rates = new HashSet<>();
        for (Sample sample : PrometheusTextFormat.parse(body, BY_SERIES.keySet())) {
            Source source = BY_SERIES.get(sample.name());
            Key key = key(source, sample.labels());
            if (key == null) {
                continue;
            }
            double value = sample.value();
            if (source.kind() == Kind.GAUGE && Double.isNaN(value)) {
                continue;
            }
            if (source.kind() != Kind.GAUGE) {
                Series series = new Series(sample.name(), sample.labels());
                if (Double.isNaN(value)) {
                    // Not readable this time, but not removed: its last value stays where the next read counts from.
                    Double last = before.get(series);
                    if (last != null) {
                        after.put(series, last);
                    }
                    continue;
                }
                after.put(series, value);
                if (!countsFromZero) {
                    continue;
                }
                double previous = before.getOrDefault(series, 0.0);
                // A counter below its last value was reset, and has counted all it holds since.
                value = value >= previous ? value - previous : value;
                if (source.kind() == Kind.RATE) {
                    rates.add(key);
                }
            }
            values.merge(key, value, Double::sum);
        }
        generation = inUse.generation();
        url = inUse.url();
        // A series a read lacks is one Cortex removed: Prometheus' rule manager deletes a removed group's series, and
        // Cortex a tenant's with its registry. One that comes back counts from zero, so it keeps no baseline. One
        // whose value a read could not take is kept above.
        counters = Map.copyOf(after);
        readMillis = nowMillis;
        List<Reading> readings = new ArrayList<>();
        values.forEach((key, total) -> {
            double value = rates.contains(key) ? total * 1000 / elapsedMillis : total;
            // The page notes that a missing metric is the same as 0, so 0 is not sent.
            if (value != 0 && Double.isFinite(value)) {
                readings.add(new Reading(key.tenant(), key.metric(), key.dimensions(), key.namespace(), value));
            }
        });
        return readings;
    }

    // The metric, tenant and dimensions a sample counts towards, or null when it counts towards none.
    private static Key key(Source source, Map<String, String> labels) {
        String tenant = labels.get(USER);
        if (tenant == null || tenant.isEmpty()) {
            return null;
        }
        for (Map.Entry<String, String> only : source.only().entrySet()) {
            if (!only.getValue().equals(labels.get(only.getKey()))) {
                return null;
            }
        }
        Map<String, String> dimensions = new LinkedHashMap<>();
        String namespace = null;
        for (String label : source.labels()) {
            String value = labels.get(label);
            if (value == null) {
                return null;
            }
            if (RULE_GROUP.equals(label)) {
                Optional<RuleGroup> group = ruleGroup(value);
                if (group.isEmpty()) {
                    return null;
                }
                namespace = group.get().namespace();
                value = namespace + ";" + group.get().name();
            }
            dimensions.put(DIMENSIONS.get(label), value);
        }
        return new Key(tenant, source.metric(), Map.copyOf(dimensions), namespace);
    }

    /**
     * The namespace and the group's name in the {@code rule_group} label Cortex's ruler gives a group: the file the
     * ruler wrote the namespace to, {@code <rule path>/<tenant>/<namespace>} with the namespace path-escaped, then
     * {@code ;} and the group's name, as Prometheus keys a group by its file and name. The page notes the
     * {@code RuleGroup} dimension is {@code RuleGroupNamespace;RuleGroup}. Path escaping escapes {@code ;} and
     * {@code /}, so the first {@code ;} ends the file and its last {@code /} starts the namespace.
     */
    static Optional<RuleGroup> ruleGroup(String label) {
        int separator = label.indexOf(';');
        if (separator < 0) {
            return Optional.empty();
        }
        String file = label.substring(0, separator);
        String escaped = file.substring(file.lastIndexOf('/') + 1);
        if (escaped.isEmpty()) {
            return Optional.empty();
        }
        try {
            // Path escaping leaves '+' as it is, which form decoding would read as a space.
            String namespace = URLDecoder.decode(escaped.replace("+", "%2B"), StandardCharsets.UTF_8);
            return Optional.of(new RuleGroup(namespace, label.substring(separator + 1)));
        } catch (IllegalArgumentException ignored) {
            // Not a path-escaped name, so not a file the ruler wrote: the series counts towards no rule group.
            return Optional.empty();
        }
    }
}
