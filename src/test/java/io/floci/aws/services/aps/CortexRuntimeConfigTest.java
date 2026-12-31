package io.floci.aws.services.aps;

import io.floci.aws.services.aps.model.LabelSetLimit;
import io.floci.aws.services.aps.model.WorkspaceConfiguration;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CortexRuntimeConfigTest {

    @Test
    void eachConfiguredWorkspaceOverridesItsTenantsLimits() {
        WorkspaceConfiguration configured = new WorkspaceConfiguration();
        configured.setRetentionPeriodInDays(30);
        configured.setOutOfOrderTimeWindowInSeconds(120);
        configured.setRuleQueryOffsetInSeconds(0);
        configured.setLimitsPerLabelSet(List.of(new LabelSetLimit(Map.of("team", "yes"), 10L),
                new LabelSetLimit(Map.of(), null)));
        Map<String, WorkspaceConfiguration> configurations = new LinkedHashMap<>();
        configurations.put("111111111111_ws-a", configured);
        configurations.put("111111111111_ws-b", new WorkspaceConfiguration());

        Map<String, Object> file = new Yaml().load(CortexRuntimeConfig.render(configurations));

        assertEquals(Map.of("overrides", Map.of("111111111111_ws-a", Map.of(
                "compactor_blocks_retention_period", "720h",
                "out_of_order_time_window", "120s",
                "ruler_query_offset", "0s",
                // A label value that YAML would read as true is quoted, so Cortex reads the text.
                "limits_per_label_set", List.of(
                        Map.of("limits", Map.of("max_series", 10), "label_set", Map.of("team", "yes")),
                        Map.of("limits", Map.of("max_series", 0), "label_set", Map.of()))))), file);
    }

    @Test
    void noConfiguredWorkspaceLeavesEveryTenantAtTheDefaults() {
        assertEquals(CortexRuntimeConfig.EMPTY, CortexRuntimeConfig.render(Map.of()));
        assertEquals(CortexRuntimeConfig.EMPTY,
                CortexRuntimeConfig.render(Map.of("111111111111_ws-a", new WorkspaceConfiguration())));
    }
}
