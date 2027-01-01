package io.floci.aws.services.lambda;

import io.floci.core.lifecycle.ShutdownHook;
import io.floci.core.lifecycle.ShutdownOrder;
import io.floci.core.lifecycle.StartupHook;
import io.floci.core.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Resumes polling for the Kinesis event source mappings restored from disk once the backends are up, and stops it
 * before the storage flush, so the flush holds the last checkpoints. A bean of its own rather than {@link
 * KinesisEventSourcePoller}, so the lifecycle reading its orders does not create the poller early; it is created by
 * the first call either step makes, as before.
 */
@ApplicationScoped
public class KinesisEventSourcePollerLifecycleHook implements StartupHook, ShutdownHook {

    private final KinesisEventSourcePoller kinesisPoller;

    @Inject
    public KinesisEventSourcePollerLifecycleHook(KinesisEventSourcePoller kinesisPoller) {
        this.kinesisPoller = kinesisPoller;
    }

    @Override
    public String startupHookName() {
        return "Kinesis pollers";
    }

    @Override
    public int startupOrder() {
        return StartupOrder.STREAM_CONSUMERS + 20;
    }

    @Override
    public void onStartup() {
        kinesisPoller.startPersistedPollers();
    }

    @Override
    public String shutdownHookName() {
        return "Kinesis poller";
    }

    @Override
    public int shutdownOrder() {
        return ShutdownOrder.STREAM_CONSUMERS + 20;
    }

    @Override
    public void onShutdown() {
        kinesisPoller.shutdown();
    }
}
