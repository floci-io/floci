package io.floci.aws.services.opensearch;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.lifecycle.EmulatorLifecycle;
import io.floci.aws.lifecycle.StartupHook;
import io.floci.aws.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

/**
 * Restarts the containers of the OpenSearch domains restored from disk. A bean of its own rather than {@link
 * OpenSearchService}, so the lifecycle reading its order does not create the service ahead of the storage load; the
 * service is created by {@link #onStartup()}, as before.
 */
@ApplicationScoped
public class OpenSearchStartupHook implements StartupHook {

    // Logged under the lifecycle's category, where this startup restore has always logged.
    private static final Logger LOG = Logger.getLogger(EmulatorLifecycle.class);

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
    public void onStartup() {
        if (config.services().opensearch().enabled()) {
            // Starts the domains' containers in the background, failing the future with the ones it could not.
            openSearchService.restorePersistedRuntime().exceptionally(ex -> {
                LOG.error("Failed to restore persisted OpenSearch domains at startup", ex);
                return null;
            });
        }
    }
}
