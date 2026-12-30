package io.floci.aws.services.elb;

import io.floci.aws.config.EmulatorConfig;
import io.floci.core.lifecycle.StartupHook;
import io.floci.core.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Brings the data plane back up for the Classic Load Balancers restored from disk. A bean of its own rather than {@link
 * ElbClassicService}, so the lifecycle reading its order does not create the service ahead of the storage load; the
 * service is created by {@link #onStartup()}, as before.
 */
@ApplicationScoped
public class ElbClassicStartupHook implements StartupHook {

    private final EmulatorConfig config;
    private final ElbClassicService elbClassicService;

    @Inject
    public ElbClassicStartupHook(EmulatorConfig config, ElbClassicService elbClassicService) {
        this.config = config;
        this.elbClassicService = elbClassicService;
    }

    @Override
    public String startupHookName() {
        return "ELB runtime";
    }

    @Override
    public int startupOrder() {
        return StartupOrder.RUNTIME_RESTORE + 160;
    }

    @Override
    public void onStartup() {
        if (config.services().elb().enabled()) {
            elbClassicService.restorePersistedRuntime();
        }
    }
}
