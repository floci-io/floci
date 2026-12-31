package io.floci.aws.services.eventbridgev2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.SweepScheduler;
import io.floci.aws.core.common.SweepWorker;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

@ApplicationScoped
public class EventBridgeV2DeduplicationSweepScheduler extends SweepScheduler {
    private static final long SWEEP_INTERVAL_SECONDS = 60;

    @Inject
    public EventBridgeV2DeduplicationSweepScheduler(EventBridgeV2Service service, EmulatorConfig config) {
        super(new SweepWorker("eventbridgev2-deduplication-sweep", config.services().eventbridgev2().enabled(),
                SWEEP_INTERVAL_SECONDS, false, ignored -> service.forgetExpiredDeduplication()));
    }
}
