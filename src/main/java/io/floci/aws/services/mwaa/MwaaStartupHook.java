package io.floci.aws.services.mwaa;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.lifecycle.EmulatorLifecycle;
import io.floci.aws.lifecycle.StartupHook;
import io.floci.aws.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

/**
 * Restarts the containers of the MWAA environments restored from disk. A bean of its own rather than {@link
 * MwaaService}, so the lifecycle reading its order does not create the service ahead of the storage load; the service
 * is created by {@link #onStartup()}, as before.
 */
@ApplicationScoped
public class MwaaStartupHook implements StartupHook {

    // Logged under the lifecycle's category, where this startup restore has always logged.
    private static final Logger LOG = Logger.getLogger(EmulatorLifecycle.class);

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
    public void onStartup() {
        if (config.services().mwaa().enabled()) {
            // Starts the environments' containers in the background, failing the future with the ones it could not.
            mwaaService.restorePersistedRuntime().exceptionally(ex -> {
                LOG.error("Failed to restore persisted MWAA environments at startup", ex);
                return null;
            });
        }
    }
}
