package io.floci.aws.services.ecs;

import io.floci.aws.config.EmulatorConfig;
import io.floci.core.lifecycle.StartupHook;
import io.floci.core.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Restarts the tasks of the ECS services restored from disk. A bean of its own rather than {@link EcsService}, so the
 * lifecycle reading its order does not create the service ahead of the storage load; the service is created by {@link
 * #onStartup()}, as before.
 *
 * <p>It runs after the ELBv2 and ELB hooks: the reconciler registers the tasks it starts as their targets.
 */
@ApplicationScoped
public class EcsStartupHook implements StartupHook {

    private final EmulatorConfig config;
    private final EcsService ecsService;

    @Inject
    public EcsStartupHook(EmulatorConfig config, EcsService ecsService) {
        this.config = config;
        this.ecsService = ecsService;
    }

    @Override
    public String startupHookName() {
        return "ECS runtime";
    }

    @Override
    public int startupOrder() {
        return StartupOrder.RUNTIME_RESTORE + 170;
    }

    @Override
    public void onStartup() {
        if (config.services().ecs().enabled()) {
            ecsService.restorePersistedRuntime();
        }
    }
}
