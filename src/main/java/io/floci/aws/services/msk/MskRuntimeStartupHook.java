package io.floci.aws.services.msk;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.lifecycle.BackgroundRestoreStartupHook;
import io.floci.core.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.concurrent.CompletableFuture;

/**
 * Restarts the brokers of the MSK clusters restored from disk, after {@link MskStartupHook} took up the relays an
 * earlier Floci left, which a restarted broker is served through again.
 */
@ApplicationScoped
public class MskRuntimeStartupHook extends BackgroundRestoreStartupHook {

    private final EmulatorConfig config;
    private final MskService mskService;

    @Inject
    public MskRuntimeStartupHook(EmulatorConfig config, MskService mskService) {
        this.config = config;
        this.mskService = mskService;
    }

    @Override
    public String startupHookName() {
        return "MSK runtime";
    }

    @Override
    public int startupOrder() {
        return StartupOrder.RUNTIME_RESTORE + 205;
    }

    @Override
    protected boolean serviceEnabled() {
        return config.services().msk().enabled();
    }

    @Override
    protected CompletableFuture<Void> restorePersistedRuntime() {
        // Starts the clusters' brokers in the background, failing the future with the ones it could not.
        return mskService.restorePersistedRuntime();
    }

    @Override
    protected String restoreFailureMessage() {
        return "Failed to restore persisted MSK clusters at startup";
    }
}
