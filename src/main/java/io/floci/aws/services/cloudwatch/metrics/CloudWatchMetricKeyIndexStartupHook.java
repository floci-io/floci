package io.floci.aws.services.cloudwatch.metrics;

import io.floci.core.lifecycle.StartupHook;
import io.floci.core.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Rebuilds the metric key index from the metrics loaded from disk. A bean of its own rather than {@link
 * CloudWatchMetricsService}, so the lifecycle reading its order does not create the service ahead of the storage
 * load; the service is created by {@link #onStartup()}, as before.
 */
@ApplicationScoped
public class CloudWatchMetricKeyIndexStartupHook implements StartupHook {

    private final CloudWatchMetricsService cloudWatchMetricsService;

    @Inject
    public CloudWatchMetricKeyIndexStartupHook(CloudWatchMetricsService cloudWatchMetricsService) {
        this.cloudWatchMetricsService = cloudWatchMetricsService;
    }

    @Override
    public String startupHookName() {
        return "CloudWatch metric key index";
    }

    @Override
    public int startupOrder() {
        return StartupOrder.STATE_RECOVERY + 10;
    }

    @Override
    public void onStartup() {
        cloudWatchMetricsService.buildMetricKeyIndex();
    }
}
