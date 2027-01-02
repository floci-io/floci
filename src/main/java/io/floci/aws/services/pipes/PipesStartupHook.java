package io.floci.aws.services.pipes;

import io.floci.core.lifecycle.StartupHook;
import io.floci.core.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Resumes polling for the running pipes restored from disk. A bean of its own rather than {@link PipesService}, so
 * the lifecycle reading its order does not create the service, and its store, ahead of the storage load; the service
 * is created by {@link #onStartup()}, as before.
 */
@ApplicationScoped
public class PipesStartupHook implements StartupHook {

    private final PipesService pipesService;

    @Inject
    public PipesStartupHook(PipesService pipesService) {
        this.pipesService = pipesService;
    }

    @Override
    public String startupHookName() {
        return "Pipes pollers";
    }

    @Override
    public int startupOrder() {
        return StartupOrder.STREAM_CONSUMERS + 40;
    }

    @Override
    public void onStartup() {
        pipesService.startPersistedPollers();
    }
}
