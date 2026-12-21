package io.floci.aws.services.cloudwatch.metrics;

import java.util.Map;
import java.util.SortedMap;

final class PutMetricDataChecks {

    private PutMetricDataChecks() {
    }

    static void check(int topLevelDatums, SortedMap<Integer, Integer> entityDatums,
                      boolean strictEntityValidationPresent, String namespace) {
        int total = topLevelDatums;
        for (Map.Entry<Integer, Integer> entry : entityDatums.entrySet()) {
            if (entry.getValue() == 0) {
                throw CloudWatchMetricsException.missingParameter(
                        "EntityMetricData.member." + entry.getKey() + ".MetricData");
            }
            total += entry.getValue();
        }
        if (!entityDatums.isEmpty() && !strictEntityValidationPresent) {
            throw CloudWatchMetricsException.invalidParameterCombination(
                    "Field StrictEntityValidation is required when setting EntityMetricData");
        }
        if (total == 0) {
            throw CloudWatchMetricsException.noMetricDatum();
        }
        if (namespace == null || namespace.isEmpty()) {
            throw CloudWatchMetricsException.missingParameter("Namespace");
        }
    }
}
