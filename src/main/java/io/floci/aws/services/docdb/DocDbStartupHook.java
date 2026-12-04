package io.floci.aws.services.docdb;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.lifecycle.EmulatorLifecycle;
import io.floci.aws.lifecycle.StartupHook;
import io.floci.aws.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

/**
 * Restarts the containers of the DocumentDB clusters restored from disk. A bean of its own rather than {@link
 * DocDbService}, so the lifecycle reading its order does not create the service ahead of the storage load; the service
 * is created by {@link #onStartup()}, as before.
 */
@ApplicationScoped
public class DocDbStartupHook implements StartupHook {

    // Logged under the lifecycle's category, where this startup restore has always logged.
    private static final Logger LOG = Logger.getLogger(EmulatorLifecycle.class);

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
    public void onStartup() {
        if (config.services().docdb().enabled()) {
            // Starts the clusters' containers in the background, failing the future with the ones it could not.
            docDbService.restorePersistedRuntime().exceptionally(ex -> {
                LOG.error("Failed to restore persisted DocumentDB clusters at startup", ex);
                return null;
            });
        }
    }
}
