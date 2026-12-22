package io.floci.aws.services.rds;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.lifecycle.ShutdownHook;
import io.floci.aws.lifecycle.ShutdownOrder;
import io.floci.aws.lifecycle.StartupHook;
import io.floci.aws.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Restores the RDS clusters, instances and proxies persisted on disk, first among the runtime restores, and at
 * shutdown stops the instance starts in flight before the RDS proxies and containers stop. A bean of its own rather
 * than {@link RdsService}, so the lifecycle reading its orders does not create the service early; it is created by
 * the first call either step makes, as before. A disabled RDS restores nothing: its restore takes up the endpoint
 * relays an earlier Floci left, which lists and removes containers.
 */
@ApplicationScoped
public class RdsLifecycleHook implements StartupHook, ShutdownHook {

    private final EmulatorConfig config;
    private final RdsService rdsService;

    @Inject
    public RdsLifecycleHook(EmulatorConfig config, RdsService rdsService) {
        this.config = config;
        this.rdsService = rdsService;
    }

    @Override
    public String startupHookName() {
        return "RDS runtime";
    }

    @Override
    public int startupOrder() {
        return StartupOrder.RUNTIME_RESTORE + 10;
    }

    @Override
    public void onStartup() {
        if (config.services().rds().enabled()) {
            rdsService.restorePersistedRuntime();
        }
    }

    @Override
    public String shutdownHookName() {
        return "RDS instance starts";
    }

    @Override
    public int shutdownOrder() {
        return ShutdownOrder.SERVERS + 10;
    }

    @Override
    public void onShutdown() {
        rdsService.shutdownInstanceStarts();
    }
}
