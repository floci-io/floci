package io.floci.aws.services.kinesisanalytics;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.lifecycle.BackgroundRestoreStartupHook;
import io.floci.core.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.concurrent.CompletableFuture;

/**
 * Restarts the Flink clusters of the Kinesis Analytics V2 applications restored from disk.
 */
@ApplicationScoped
public class KinesisAnalyticsStartupHook extends BackgroundRestoreStartupHook {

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
    protected boolean serviceEnabled() {
        return config.services().kinesisAnalytics().enabled();
    }

    @Override
    protected CompletableFuture<Void> restorePersistedRuntime() {
        // Starts the applications' Flink clusters in the background, failing the future with the ones it could not.
        return kinesisAnalyticsService.restorePersistedRuntime();
    }

    @Override
    protected String restoreFailureMessage() {
        return "Failed to restore persisted Kinesis Analytics V2 applications at startup";
    }
}
