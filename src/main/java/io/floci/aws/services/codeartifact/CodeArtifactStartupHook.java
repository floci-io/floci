package io.floci.aws.services.codeartifact;

import io.floci.aws.config.EmulatorConfig;
import io.floci.core.lifecycle.StartupHook;
import io.floci.core.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Gives every CodeArtifact domain restored from disk its root package group. A bean of its own rather than {@link
 * CodeArtifactService}, so the lifecycle reading its order does not create the service ahead of the storage load; the
 * service is created by {@link #onStartup()}, as before.
 */
@ApplicationScoped
public class CodeArtifactStartupHook implements StartupHook {

    private final EmulatorConfig config;
    private final CodeArtifactService codeArtifactService;

    @Inject
    public CodeArtifactStartupHook(EmulatorConfig config, CodeArtifactService codeArtifactService) {
        this.config = config;
        this.codeArtifactService = codeArtifactService;
    }

    @Override
    public String startupHookName() {
        return "CodeArtifact root package groups";
    }

    @Override
    public int startupOrder() {
        return StartupOrder.RUNTIME_RESTORE + 180;
    }

    @Override
    public void onStartup() {
        if (config.services().codeartifact().enabled()) {
            codeArtifactService.seedRootPackageGroups();
        }
    }
}
