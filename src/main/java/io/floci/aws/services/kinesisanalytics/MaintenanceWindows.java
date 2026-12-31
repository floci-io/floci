package io.floci.aws.services.kinesisanalytics;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.VendoredResources;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.time.LocalTime;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * The 8 hour maintenance windows of applications, in UTC. The one each Region starts with is vendored by
 * {@code tools/aws/fetch_kinesisanalytics_maintenance_windows.py}.
 */
final class MaintenanceWindows {

    private static final Duration LENGTH = Duration.ofHours(8);

    private static final Map<String, String> STARTS = VendoredResources.read(
            "aws/kinesisanalytics-maintenance-windows.json", "Managed Service for Apache Flink maintenance windows",
            input -> {
                Map<String, String> starts = new HashMap<>();
                for (Map.Entry<String, JsonNode> window
                        : JacksonConfig.jsonMapper().readTree(input).path("windows").properties()) {
                    starts.put(window.getKey(), JsonNodes.asText(window.getValue()));
                }
                return Map.copyOf(starts);
            });

    private MaintenanceWindows() {
    }

    /** When the window of an application that set none starts, or empty for a Region AWS documents no window of. */
    static Optional<String> defaultStart(String region) {
        return Optional.ofNullable(STARTS.get(region));
    }

    /** When the window that starts at {@code start} ends, both {@code HH:mm}. */
    static String end(String start) {
        return LocalTime.parse(start).plus(LENGTH).toString();
    }
}
