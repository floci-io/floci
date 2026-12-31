package io.floci.aws.services.aps;

import io.floci.aws.services.aps.model.LabelSetLimit;
import io.floci.aws.services.aps.model.WorkspaceConfiguration;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.Yaml;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Cortex's runtime configuration file for the workspaces' configurations: each tenant's overrides of the limits
 * {@link CortexLimits} gives every tenant. Cortex rereads the file as it changes, so a workspace's retention period,
 * out-of-order time window, rule query offset and label set limits apply without a restart. A member the workspace never
 * set is left out, so the tenant keeps AMP's default for it.
 */
final class CortexRuntimeConfig {

    /** The file a Cortex is started with, before any workspace is configured. */
    static final String EMPTY = "overrides: {}\n";

    private CortexRuntimeConfig() {
    }

    /** The file for the configurations, by tenant. */
    static String render(Map<String, WorkspaceConfiguration> configurations) {
        Map<String, Object> overrides = new TreeMap<>();
        configurations.forEach((tenant, configuration) -> {
            Map<String, Object> limits = limits(configuration);
            if (!limits.isEmpty()) {
                overrides.put(tenant, limits);
            }
        });
        if (overrides.isEmpty()) {
            return EMPTY;
        }
        DumperOptions options = new DumperOptions();
        options.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        options.setWidth(Integer.MAX_VALUE);
        return new Yaml(options).dump(Map.of("overrides", overrides));
    }

    private static Map<String, Object> limits(WorkspaceConfiguration configuration) {
        Map<String, Object> limits = new LinkedHashMap<>();
        if (configuration.getRetentionPeriodInDays() != null) {
            limits.put("compactor_blocks_retention_period", configuration.getRetentionPeriodInDays() * 24 + "h");
        }
        if (configuration.getOutOfOrderTimeWindowInSeconds() != null) {
            limits.put("out_of_order_time_window", configuration.getOutOfOrderTimeWindowInSeconds() + "s");
        }
        if (configuration.getRuleQueryOffsetInSeconds() != null) {
            limits.put("ruler_query_offset", configuration.getRuleQueryOffsetInSeconds() + "s");
        }
        List<LabelSetLimit> labelSets = configuration.getLimitsPerLabelSet();
        if (labelSets != null && !labelSets.isEmpty()) {
            // Cortex, as AMP, counts the series of a label set whose limit is 0 without refusing any.
            limits.put("limits_per_label_set", labelSets.stream()
                    .map(CortexRuntimeConfig::labelSet)
                    .toList());
        }
        return limits;
    }

    /** A label set's limit, its members in a fixed order so that the file reads the same from one run to the next. */
    private static Map<String, Object> labelSet(LabelSetLimit labelSet) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("limits", Map.of("max_series", labelSet.getMaxSeries() != null ? labelSet.getMaxSeries() : 0L));
        entry.put("label_set", new TreeMap<>(labelSet.getLabelSet()));
        return entry;
    }
}
