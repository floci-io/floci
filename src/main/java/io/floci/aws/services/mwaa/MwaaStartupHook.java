package io.floci.aws.services.mwaa;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.lifecycle.BackgroundRestoreStartupHook;
import io.floci.core.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.concurrent.CompletableFuture;

/**
 * Restarts the containers of the MWAA environments restored from disk.
 */
@ApplicationScoped
public class MwaaStartupHook extends BackgroundRestoreStartupHook {

    private final EmulatorConfig config;
    private final MwaaService mwaaService;

    @Inject
    public MwaaStartupHook(EmulatorConfig config, MwaaService mwaaService) {
        this.config = config;
        this.mwaaService = mwaaService;
    }

    @Override
    public String startupHookName() {
        return "MWAA runtime";
    }

    @Override
    public int startupOrder() {
        return StartupOrder.RUNTIME_RESTORE + 120;
    }

    @Override
    protected boolean serviceEnabled() {
        return config.services().mwaa().enabled();
    }

    @Override
    protected CompletableFuture<Void> restorePersistedRuntime() {
        // Starts the environments' containers in the background, failing the future with the ones it could not.
        return mwaaService.restorePersistedRuntime();
    }

    @Override
    protected String restoreFailureMessage() {
        return "Failed to restore persisted MWAA environments at startup";
    }
}
