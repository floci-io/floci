package io.floci.aws.services.aps;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * AMP's limits as Cortex's: the quotas of the vendored table that Cortex has a per-tenant limit for, at their
 * defaults, and the defaults a new workspace's configuration has, all given to Cortex as its defaults for every
 * tenant. A workspace's own configuration then overrides its retention, out-of-order window, rule query offset and
 * label set limits through Cortex's runtime configuration.
 *
 * <p>Quotas Cortex has no limit for are applied by {@link ApsService} as it takes a request: the workspaces per Region,
 * the minimum rule evaluation interval, and the inhibition rules and routing tree nodes of an alert manager
 * definition. The API rates and the out-of-order ingestion rate are not applied. AMP counts its query limits per 24
 * hours of a range query and Cortex per query, so a query is held to the limit of one instant query.
 */
final class CortexLimits {

    /** "Metrics ingested into a workspace are stored for 150 days by default" (AMP user guide, What is AMP). */
    static final int DEFAULT_RETENTION_DAYS = 150;
    /** "All workspaces have a default out-of-order time window of 60 seconds" (AMP user guide, Configure). */
    static final int DEFAULT_OUT_OF_ORDER_SECONDS = 60;
    /** "The default value for new workspaces is 60 seconds" (AMP user guide, Configure, rule query offset). */
    static final int DEFAULT_RULE_QUERY_OFFSET_SECONDS = 60;
    /** "The maximum is 1095 days (three years)" (AMP user guide, Configure, retention period). */
    static final int MAX_RETENTION_DAYS = 1095;
    /** "The maximum value is 86,400 seconds (24 hours)" (AMP user guide, Configure, rule query offset). */
    static final int MAX_RULE_QUERY_OFFSET_SECONDS = 86_400;

    static final String OUT_OF_ORDER_WINDOW = "Out of order time window per workspace";
    static final String LABEL_SET_LIMITS = "LabelSet limits per workspace";
    static final String RULES_PER_WORKSPACE = "Rules per workspace";
    static final String RULES_FILE_SIZE = "Rule group namespace definition file size";
    static final String WORKSPACES = "Workspaces per region per account";
    static final String RULE_EVALUATION_INTERVAL = "Rule evaluation interval";
    static final String INHIBITION_RULES = "Inhibition rules in alert manager definition file";
    static final String ROUTE_NODES = "Nodes in alert manager routing tree";
    /** The page's own sentence, whose hour is the age Cortex refuses samples past. */
    static final String OLD_SAMPLES = "Metric samples older than 1 hour are refused from being ingested.";

    /** The units a quota's description gives its size in, and their bytes. */
    private static final Map<String, Long> SIZE_UNITS = Map.of("in bytes", 1L, "in kilobytes", 1L << 10,
            "in megabytes", 1L << 20, "in gigabytes", 1L << 30);
    private static final Map<String, Long> TIME_UNITS = Map.of("in seconds", 1L);

    private CortexLimits() {
    }

    /** Cortex's flags for AMP's limits. */
    static List<String> flags(ApsQuotas quotas) {
        List<String> flags = new ArrayList<>();
        // AMP's token bucket holds the ingestion rate's worth of samples and refills at that rate.
        long rate = quotas.value("Ingestion rate per workspace");
        flags.add("-distributor.ingestion-rate-limit=" + rate);
        flags.add("-distributor.ingestion-burst-size=" + rate);
        long histogramRate = quotas.value("Native Histogram ingestion rate per workspace");
        flags.add("-distributor.native-histogram-ingestion-rate-limit=" + histogramRate);
        flags.add("-distributor.native-histogram-ingestion-burst-size=" + histogramRate);
        flags.add("-ingester.max-series-per-user=" + quotas.value("Active series per workspace"));
        flags.add("-ingester.max-native-histogram-series-per-user="
                + quotas.value("Native Histogram active series per workspace"));
        flags.add("-ingester.max-metadata-per-user=" + quotas.value("Active metrics with metadata per workspace"));
        flags.add("-ingester.max-metadata-per-metric=" + quotas.value("Metadata per metric"));
        flags.add("-validation.max-label-names-per-series=" + quotas.value("Labels per metric series"));
        flags.add("-validation.max-labels-size-bytes=" + bytes(quotas, "Label size"));
        flags.add("-validation.max-metadata-length=" + bytes(quotas, "Metadata length"));
        flags.add("-validation.max-native-histogram-buckets=" + quotas.value("Max Native Histogram bucket count"));
        flags.add("-distributor.ha-tracker.max-clusters=" + quotas.value("HA tracker clusters"));
        // "The maximum request size for ingestion or query": a remote write's, and the form body of every query API,
        // which Cortex's query-frontend reads in front of the querier in a single binary.
        flags.add("-distributor.max-recv-msg-size=" + bytes(quotas, "Request size"));
        flags.add("-frontend.max-body-size=" + bytes(quotas, "Request size"));
        flags.add("-querier.max-samples=" + quotas.value("Query samples"));
        flags.add("-querier.max-fetched-series-per-query=" + quotas.value("Query series fetched"));
        flags.add("-querier.max-fetched-data-bytes-per-query=" + bytes(quotas, "Query bytes for instant queries"));
        flags.add("-store.max-query-length=" + quotas.value("Query time range in days") * 24 + "h");
        flags.add("-alertmanager.max-config-size-bytes=" + bytes(quotas, "Alert manager definition file size"));
        flags.add("-alertmanager.max-templates-count=" + quotas.value("Templates in alert manager definition file"));
        flags.add("-alertmanager.max-dispatcher-aggregation-groups="
                + quotas.value("Alert aggregation group size in alert manager definition file"));
        flags.add("-alertmanager.max-alerts-count=" + quotas.value("Alerts in Alert Manager"));
        flags.add("-alertmanager.max-alerts-size-bytes=" + bytes(quotas, "Alert payload size in Alert Manager"));
        flags.add("-alertmanager.max-silences-count=" + quotas.value("Silences per workspace"));
        if (!quotas.limitsIngestion(OLD_SAMPLES)) {
            throw new IllegalStateException(ApsQuotas.RESOURCE_NAME + " no longer says: " + OLD_SAMPLES);
        }
        flags.add("-validation.reject-old-samples=true");
        flags.add("-validation.reject-old-samples.max-age=1h");
        flags.add("-compactor.blocks-retention-period=" + DEFAULT_RETENTION_DAYS * 24 + "h");
        flags.add("-ingester.out-of-order-time-window=" + DEFAULT_OUT_OF_ORDER_SECONDS + "s");
        flags.add("-ruler.query-offset=" + DEFAULT_RULE_QUERY_OFFSET_SECONDS + "s");
        return flags;
    }

    /** A quota of time in seconds, which its description gives it in. */
    static long seconds(ApsQuotas quotas, String name) {
        return inUnits(quotas, name, TIME_UNITS, "time");
    }

    /** A size quota in bytes, in the unit its description gives it in. */
    static long bytes(ApsQuotas quotas, String name) {
        return inUnits(quotas, name, SIZE_UNITS, "size");
    }

    /**
     * The quota's value in the smallest of {@code units}, read in the one of them its description names; a description
     * naming none of them, or several, fails to load, as the page no longer gives the quota as Floci reads it.
     */
    private static long inUnits(ApsQuotas quotas, String name, Map<String, Long> units, String kind) {
        String description = quotas.quota(name).description();
        List<Long> named = units.entrySet().stream()
                .filter(unit -> description.contains(unit.getKey()))
                .map(Map.Entry::getValue)
                .toList();
        if (named.size() != 1) {
            throw new IllegalStateException(ApsQuotas.RESOURCE_NAME + " gives " + name + " in no one unit of " + kind
                    + ": " + description);
        }
        return quotas.value(name) * named.get(0);
    }
}
