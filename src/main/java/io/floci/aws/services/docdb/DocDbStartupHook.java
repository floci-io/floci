package io.floci.aws.services.docdb;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.lifecycle.BackgroundRestoreStartupHook;
import io.floci.core.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.concurrent.CompletableFuture;

/**
 * Restarts the containers of the DocumentDB clusters restored from disk.
 */
@ApplicationScoped
public class DocDbStartupHook extends BackgroundRestoreStartupHook {

    private final EmulatorConfig config;
    private final DocDbService docDbService;

    @Inject
    public DocDbStartupHook(EmulatorConfig config, DocDbService docDbService) {
        this.config = config;
        this.docDbService = docDbService;
    }

    @Override
    public String startupHookName() {
        return "DocumentDB runtime";
    }

    @Override
    public int startupOrder() {
        return StartupOrder.RUNTIME_RESTORE + 130;
    }

    @Override
    protected boolean serviceEnabled() {
        return config.services().docdb().enabled();
    }

    @Override
    protected CompletableFuture<Void> restorePersistedRuntime() {
        // Starts the clusters' containers in the background, failing the future with the ones it could not.
        return docDbService.restorePersistedRuntime();
    }

    @Override
    protected String restoreFailureMessage() {
        return "Failed to restore persisted DocumentDB clusters at startup";
    }
}
