package io.floci.aws.services.memorydb;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.lifecycle.EmulatorLifecycle;
import io.floci.aws.lifecycle.StartupHook;
import io.floci.aws.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

/**
 * Restarts the containers and proxies of the MemoryDB clusters restored from disk. A bean of its own rather than {@link
 * MemoryDbService}, so the lifecycle reading its order does not create the service ahead of the storage load; the
 * service is created by {@link #onStartup()}, as before.
 */
@ApplicationScoped
public class MemoryDbStartupHook implements StartupHook {

    // Logged under the lifecycle's category, where this startup restore has always logged.
    private static final Logger LOG = Logger.getLogger(EmulatorLifecycle.class);

    private final EmulatorConfig config;
    private final MemoryDbService memoryDbService;

    @Inject
    public MemoryDbStartupHook(EmulatorConfig config, MemoryDbService memoryDbService) {
        this.config = config;
        this.memoryDbService = memoryDbService;
    }

    @Override
    public String startupHookName() {
        return "MemoryDB runtime";
    }

    @Override
    public int startupOrder() {
        return StartupOrder.RUNTIME_RESTORE + 40;
    }

    @Override
    public void onStartup() {
        if (config.services().memorydb().enabled()) {
            memoryDbService.restorePersistedRuntime().exceptionally(ex -> {
                LOG.warnv(ex, "MemoryDB runtime restoration failed");
                return null;
            });
        }
    }
}
