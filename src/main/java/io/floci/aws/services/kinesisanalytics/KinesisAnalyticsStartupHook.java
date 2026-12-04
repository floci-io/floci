package io.floci.aws.services.kinesisanalytics;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.lifecycle.EmulatorLifecycle;
import io.floci.aws.lifecycle.StartupHook;
import io.floci.aws.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

/**
 * Restarts the Flink clusters of the Kinesis Analytics V2 applications restored from disk. A bean of its own rather
 * than {@link KinesisAnalyticsV2Service}, so the lifecycle reading its order does not create the service ahead of the
 * storage load; the service is created by {@link #onStartup()}, as before.
 */
@ApplicationScoped
public class KinesisAnalyticsStartupHook implements StartupHook {

    // Logged under the lifecycle's category, where this startup restore has always logged.
    private static final Logger LOG = Logger.getLogger(EmulatorLifecycle.class);

    private final EmulatorConfig config;
    private final KinesisAnalyticsV2Service kinesisAnalyticsService;

    @Inject
    public KinesisAnalyticsStartupHook(EmulatorConfig config, KinesisAnalyticsV2Service kinesisAnalyticsService) {
        this.config = config;
        this.kinesisAnalyticsService = kinesisAnalyticsService;
    }

    @Override
    public String startupHookName() {
        return "Kinesis Analytics runtime";
    }

    @Override
    public int startupOrder() {
        return StartupOrder.RUNTIME_RESTORE + 100;
    }

    @Override
    public void onStartup() {
        if (config.services().kinesisAnalytics().enabled()) {
            // Starts the applications' Flink clusters in the background, failing the future with the ones it could not.
            kinesisAnalyticsService.restorePersistedRuntime().exceptionally(ex -> {
                LOG.error("Failed to restore persisted Kinesis Analytics V2 applications at startup", ex);
                return null;
            });
        }
    }
}
