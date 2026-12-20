package io.floci.aws.services.rds.integration;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.lifecycle.StartupHook;
import io.floci.aws.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Restarts the RDS zero-ETL initial loads a restart interrupted, once the RDS runtime is restored. A bean of its own
 * rather than {@link RdsIntegrationLoader}, so the lifecycle reading its order does not create the loader ahead of
 * the storage load; the loader is created by {@link #onStartup()}, as before.
 */
@ApplicationScoped
public class RdsIntegrationLoaderStartupHook implements StartupHook {

    private final EmulatorConfig config;
    private final RdsIntegrationLoader rdsIntegrationLoader;

    @Inject
    public RdsIntegrationLoaderStartupHook(EmulatorConfig config, RdsIntegrationLoader rdsIntegrationLoader) {
        this.config = config;
        this.rdsIntegrationLoader = rdsIntegrationLoader;
    }

    @Override
    public String startupHookName() {
        return "RDS integration loads";
    }

    @Override
    public int startupOrder() {
        return StartupOrder.RUNTIME_RESTORE + 20;
    }

    @Override
    public void onStartup() {
        // A disabled RDS leaves its persisted integrations as they are: resuming them starts database containers.
        if (config.services().rds().enabled()) {
            rdsIntegrationLoader.resumeInterruptedLoads();
        }
    }
}
