package io.floci.aws.services.elasticache;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.lifecycle.BackgroundRestoreStartupHook;
import io.floci.core.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.concurrent.CompletableFuture;

/**
 * Restarts the containers and proxies of the ElastiCache replication groups restored from disk.
 */
@ApplicationScoped
public class ElastiCacheStartupHook extends BackgroundRestoreStartupHook {

    private final EmulatorConfig config;
    private final ElastiCacheService elastiCacheService;

    @Inject
    public ElastiCacheStartupHook(EmulatorConfig config, ElastiCacheService elastiCacheService) {
        this.config = config;
        this.elastiCacheService = elastiCacheService;
    }

    @Override
    public String startupHookName() {
        return "ElastiCache runtime";
    }

    @Override
    public int startupOrder() {
        return StartupOrder.RUNTIME_RESTORE + 60;
    }

    @Override
    protected boolean serviceEnabled() {
        return config.services().elasticache().enabled();
    }

    @Override
    protected CompletableFuture<Void> restorePersistedRuntime() {
        return elastiCacheService.restorePersistedRuntime();
    }

    @Override
    protected String restoreFailureMessage() {
        return "ElastiCache replication group restore failed";
    }

    @Override
    protected void logRestoreFailure(Throwable failure) {
        LOG.warnv("{0}: {1}", restoreFailureMessage(), failure.getMessage());
    }
}
