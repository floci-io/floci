package io.floci.aws.services.neptune;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.lifecycle.EmulatorLifecycle;
import io.floci.aws.lifecycle.StartupHook;
import io.floci.aws.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

/**
 * Restarts the containers and proxies of the Neptune clusters restored from disk. A bean of its own rather than {@link
 * NeptuneService}, so the lifecycle reading its order does not create the service ahead of the storage load; the
 * service is created by {@link #onStartup()}, as before.
 */
@ApplicationScoped
public class NeptuneStartupHook implements StartupHook {

    // Logged under the lifecycle's category, where this startup restore has always logged.
    private static final Logger LOG = Logger.getLogger(EmulatorLifecycle.class);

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
    public void onStartup() {
        if (config.services().neptune().enabled()) {
            // Starts the clusters' containers and proxies in the background, failing the future with the ones it
            // could not.
            neptuneService.restorePersistedRuntime().exceptionally(ex -> {
                LOG.error("Failed to restore persisted Neptune clusters at startup", ex);
                return null;
            });
        }
    }
}
