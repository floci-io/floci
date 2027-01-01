package io.floci.aws.services.elasticache;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.lifecycle.BackgroundRestoreStartupHook;
import io.floci.core.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.concurrent.CompletableFuture;

/**
 * Restarts the containers of the ElastiCache Memcached clusters restored from disk.
 */
@ApplicationScoped
public class ElastiCacheMemcachedStartupHook extends BackgroundRestoreStartupHook {

    private final EmulatorConfig config;
    private final ElastiCacheMemcachedService elastiCacheMemcachedService;

    @Inject
    public ElastiCacheMemcachedStartupHook(EmulatorConfig config,
                                           ElastiCacheMemcachedService elastiCacheMemcachedService) {
        this.config = config;
        this.elastiCacheMemcachedService = elastiCacheMemcachedService;
    }

    @Override
    public String startupHookName() {
        return "ElastiCache Memcached runtime";
    }

    @Override
    public int startupOrder() {
        return StartupOrder.RUNTIME_RESTORE + 70;
    }

    @Override
    protected boolean serviceEnabled() {
        return config.services().elasticache().enabled();
    }

    @Override
    protected CompletableFuture<Void> restorePersistedRuntime() {
        return elastiCacheMemcachedService.restorePersistedRuntime();
    }

    @Override
    protected String restoreFailureMessage() {
        return "ElastiCache Memcached restore failed";
    }

    @Override
    protected void logRestoreFailure(Throwable failure) {
        LOG.warnv("{0}: {1}", restoreFailureMessage(), failure.getMessage());
    }
}
