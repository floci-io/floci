package io.floci.aws.services.memorydb;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.lifecycle.BackgroundRestoreStartupHook;
import io.floci.core.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.concurrent.CompletableFuture;

/**
 * Restarts the containers and proxies of the MemoryDB clusters restored from disk.
 */
@ApplicationScoped
public class MemoryDbStartupHook extends BackgroundRestoreStartupHook {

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
    protected boolean serviceEnabled() {
        return config.services().memorydb().enabled();
    }

    @Override
    protected CompletableFuture<Void> restorePersistedRuntime() {
        return memoryDbService.restorePersistedRuntime();
    }

    @Override
    protected String restoreFailureMessage() {
        return "MemoryDB runtime restoration failed";
    }

    @Override
    protected void logRestoreFailure(Throwable failure) {
        LOG.warn(restoreFailureMessage(), failure);
    }
}
