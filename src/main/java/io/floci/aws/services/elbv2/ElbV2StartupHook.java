package io.floci.aws.services.elbv2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.core.lifecycle.StartupHook;
import io.floci.core.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Brings the data plane and health checks back up for the ELBv2 load balancers restored from disk. A bean of its own
 * rather than {@link ElbV2Service}, so the lifecycle reading its order does not create the service ahead of the storage
 * load; the service is created by {@link #onStartup()}, as before.
 *
 * <p>It runs once the service is fully created, never from its {@code @PostConstruct}, where the data plane's callback
 * would re-enter the bean's creation (#1913).
 */
@ApplicationScoped
public class ElbV2StartupHook implements StartupHook {

    private final EmulatorConfig config;
    private final ElbV2Service elbV2Service;

    @Inject
    public ElbV2StartupHook(EmulatorConfig config, ElbV2Service elbV2Service) {
        this.config = config;
        this.elbV2Service = elbV2Service;
    }

    @Override
    public String startupHookName() {
        return "ELBv2 runtime";
    }

    @Override
    public int startupOrder() {
        return StartupOrder.RUNTIME_RESTORE + 150;
    }

    @Override
    public void onStartup() {
        if (config.services().elbv2().enabled()) {
            elbV2Service.restorePersistedRuntime();
        }
    }
}
