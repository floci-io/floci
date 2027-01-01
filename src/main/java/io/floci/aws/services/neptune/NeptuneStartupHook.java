package io.floci.aws.services.neptune;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.lifecycle.BackgroundRestoreStartupHook;
import io.floci.core.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.concurrent.CompletableFuture;

/**
 * Restarts the containers and proxies of the Neptune clusters restored from disk.
 */
@ApplicationScoped
public class NeptuneStartupHook extends BackgroundRestoreStartupHook {

    private final EmulatorConfig config;
    private final NeptuneService neptuneService;

    @Inject
    public NeptuneStartupHook(EmulatorConfig config, NeptuneService neptuneService) {
        this.config = config;
        this.neptuneService = neptuneService;
    }

    @Override
    public String startupHookName() {
        return "Neptune runtime";
    }

    @Override
    public int startupOrder() {
        return StartupOrder.RUNTIME_RESTORE + 140;
    }

    @Override
    protected boolean serviceEnabled() {
        return config.services().neptune().enabled();
    }

    @Override
    protected CompletableFuture<Void> restorePersistedRuntime() {
        // Starts the clusters' containers and proxies in the background, failing the future with the ones it
        // could not.
        return neptuneService.restorePersistedRuntime();
    }

    @Override
    protected String restoreFailureMessage() {
        return "Failed to restore persisted Neptune clusters at startup";
    }
}
