package io.floci.aws.services.opensearch;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.lifecycle.BackgroundRestoreStartupHook;
import io.floci.core.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.concurrent.CompletableFuture;

/**
 * Restarts the containers of the OpenSearch domains restored from disk.
 */
@ApplicationScoped
public class OpenSearchStartupHook extends BackgroundRestoreStartupHook {

    private final EmulatorConfig config;
    private final OpenSearchService openSearchService;

    @Inject
    public OpenSearchStartupHook(EmulatorConfig config, OpenSearchService openSearchService) {
        this.config = config;
        this.openSearchService = openSearchService;
    }

    @Override
    public String startupHookName() {
        return "OpenSearch runtime";
    }

    @Override
    public int startupOrder() {
        return StartupOrder.RUNTIME_RESTORE + 110;
    }

    @Override
    protected boolean serviceEnabled() {
        return config.services().opensearch().enabled();
    }

    @Override
    protected CompletableFuture<Void> restorePersistedRuntime() {
        // Starts the domains' containers in the background, failing the future with the ones it could not.
        return openSearchService.restorePersistedRuntime();
    }

    @Override
    protected String restoreFailureMessage() {
        return "Failed to restore persisted OpenSearch domains at startup";
    }
}
