package io.floci.aws.services.rds.integration;

import io.floci.core.lifecycle.StartupHook;
import io.floci.core.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Starts again the replication of each RDS zero-ETL destination whose initial load completed, after the interrupted
 * loads are resumed. A bean of its own rather than {@link RdsIntegrationReplicator}, so the lifecycle reading its
 * order does not create the replicator ahead of the storage load; the replicator is created by {@link #onStartup()},
 * as before.
 */
@ApplicationScoped
public class RdsIntegrationReplicatorStartupHook implements StartupHook {

    private final RdsIntegrationReplicator rdsIntegrationReplicator;

    @Inject
    public RdsIntegrationReplicatorStartupHook(RdsIntegrationReplicator rdsIntegrationReplicator) {
        this.rdsIntegrationReplicator = rdsIntegrationReplicator;
    }

    @Override
    public String startupHookName() {
        return "RDS integration replication";
    }

    @Override
    public int startupOrder() {
        return StartupOrder.RUNTIME_RESTORE + 30;
    }

    @Override
    public void onStartup() {
        rdsIntegrationReplicator.resumeReplication();
    }
}
