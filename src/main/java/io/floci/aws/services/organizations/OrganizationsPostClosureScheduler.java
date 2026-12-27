package io.floci.aws.services.organizations;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.SweepScheduler;
import io.floci.aws.core.common.SweepWorker;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/** Permanently closes closed accounts once their post-closure period has ended. */
@ApplicationScoped
public class OrganizationsPostClosureScheduler extends SweepScheduler {
    private static final long SWEEP_INTERVAL_SECONDS = 60;

    @Inject
    public OrganizationsPostClosureScheduler(OrganizationsService service, EmulatorConfig config) {
        super(new SweepWorker("organizations-post-closure", config.services().organizations().enabled(),
                SWEEP_INTERVAL_SECONDS, false, service::endPostClosurePeriods));
    }
}
