package io.floci.aws.services.ec2;

import io.floci.core.lifecycle.StartupHook;
import io.floci.core.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Creates {@link Ec2Service}, which restores the instances read back from disk, and seeds the default Region. A bean of
 * its own rather than the service, so the lifecycle reading its order does not create the service ahead of the storage
 * load.
 *
 * <p>It runs before the ELBv2 hook, whose health checks resolve instance targets through the service under a deadline
 * that interrupts them: the restore must not run on such a thread, or the deadline cancels it part way.
 */
@ApplicationScoped
public class Ec2StartupHook implements StartupHook {

    private final Ec2Service service;

    @Inject
    public Ec2StartupHook(Ec2Service service) {
        this.service = service;
    }

    @Override
    public String startupHookName() {
        return "EC2 runtime";
    }

    @Override
    public int startupOrder() {
        return StartupOrder.RUNTIME_RESTORE + 145;
    }

    @Override
    public void onStartup() {
        service.seedDefaultRegionIfEnabled();
    }
}
