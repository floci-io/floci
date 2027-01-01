package io.floci.aws.services.lambda;

import io.floci.core.lifecycle.StartupHook;
import io.floci.core.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Resumes polling for the SQS event source mappings restored from disk. A bean of its own rather than {@link
 * SqsEventSourcePoller}, so the lifecycle reading its order does not create the poller ahead of the storage load; the
 * poller is created by {@link #onStartup()}, as before. The poller stops through its own {@code @PreDestroy}.
 */
@ApplicationScoped
public class SqsEventSourcePollerStartupHook implements StartupHook {

    private final SqsEventSourcePoller sqsPoller;

    @Inject
    public SqsEventSourcePollerStartupHook(SqsEventSourcePoller sqsPoller) {
        this.sqsPoller = sqsPoller;
    }

    @Override
    public String startupHookName() {
        return "SQS pollers";
    }

    @Override
    public int startupOrder() {
        return StartupOrder.STREAM_CONSUMERS + 10;
    }

    @Override
    public void onStartup() {
        sqsPoller.startPersistedPollers();
    }
}
