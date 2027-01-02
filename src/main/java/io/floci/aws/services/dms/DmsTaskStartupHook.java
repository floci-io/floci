package io.floci.aws.services.dms;

import io.floci.aws.config.EmulatorConfig;
import io.floci.core.lifecycle.StartupHook;
import io.floci.core.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

/**
 * Settles the replication tasks a restart left starting, running or stopping, once the RDS and Redshift runtimes
 * their workers read and write are restored. A bean of its own rather than {@link DmsService}, so the lifecycle
 * reading its order does not create the service ahead of the storage load.
 */
@ApplicationScoped
public class DmsTaskStartupHook implements StartupHook {

    private static final Logger LOG = Logger.getLogger(DmsTaskStartupHook.class);

    private final DmsService dmsService;
    private final EmulatorConfig config;

    @Inject
    public DmsTaskStartupHook(DmsService dmsService, EmulatorConfig config) {
        this.dmsService = dmsService;
        this.config = config;
    }

    @Override
    public String startupHookName() {
        return "DMS replication tasks";
    }

    @Override
    public int startupOrder() {
        return StartupOrder.RUNTIME_RESTORE + 190;
    }

    @Override
    public void onStartup() {
        if (!config.services().dms().enabled()) {
            return;
        }
        try {
            dmsService.resumeInterruptedTasks();
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not resume the replication tasks a restart interrupted");
        }
    }
}
