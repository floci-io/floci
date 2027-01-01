package io.floci.aws.services.lambda.durable;

import io.floci.aws.config.EmulatorConfig;
import io.floci.core.lifecycle.StartupHook;
import io.floci.core.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Picks the durable executions loaded from disk back up while Lambda is enabled. A bean of its own rather than
 * {@link DurableExecutionService}, so the lifecycle reading its order does not create the service ahead of the
 * storage load; the service is created by {@link #onStartup()}, as before.
 */
@ApplicationScoped
public class DurableExecutionStartupHook implements StartupHook {

    private final EmulatorConfig config;
    private final DurableExecutionService durableExecutionService;

    @Inject
    public DurableExecutionStartupHook(EmulatorConfig config, DurableExecutionService durableExecutionService) {
        this.config = config;
        this.durableExecutionService = durableExecutionService;
    }

    @Override
    public String startupHookName() {
        return "Lambda durable executions";
    }

    @Override
    public int startupOrder() {
        return StartupOrder.STATE_RECOVERY + 50;
    }

    @Override
    public void onStartup() {
        if (config.services().lambda().enabled()) {
            durableExecutionService.recoverAfterRestart();
        }
    }
}
