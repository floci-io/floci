package io.floci.aws.services.rds;

import io.floci.core.lifecycle.ShutdownHook;
import io.floci.core.lifecycle.ShutdownOrder;
import io.floci.core.lifecycle.StartupHook;
import io.floci.core.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Restores the RDS clusters, instances and proxies persisted on disk, first among the runtime restores, and at
 * shutdown stops the instance starts in flight before the RDS proxies and containers stop. A bean of its own rather
 * than {@link RdsService}, so the lifecycle reading its orders does not create the service early; it is created by
 * the first call either step makes, as before.
 */
@ApplicationScoped
public class RdsLifecycleHook implements StartupHook, ShutdownHook {

    private final RdsService rdsService;

    @Inject
    public RdsLifecycleHook(RdsService rdsService) {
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
        rdsService.restorePersistedRuntime();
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
