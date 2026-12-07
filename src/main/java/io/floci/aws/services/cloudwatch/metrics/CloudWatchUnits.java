package io.floci.aws.services.cloudwatch.metrics;

import java.util.Set;

/** The units CloudWatch gives a metric, as its StandardUnit writes them. */
public final class CloudWatchUnits {

    public static final Set<String> ALL = Set.of("Seconds", "Microseconds", "Milliseconds", "Bytes", "Kilobytes",
            "Megabytes", "Gigabytes", "Terabytes", "Bits", "Kilobits", "Megabits", "Gigabits", "Terabits", "Percent",
            "Count", "Bytes/Second", "Kilobytes/Second", "Megabytes/Second", "Gigabytes/Second", "Terabytes/Second",
            "Bits/Second", "Kilobits/Second", "Megabits/Second", "Gigabits/Second", "Terabits/Second", "Count/Second",
            "None");

    private CloudWatchUnits() {
    }
}
