package io.floci.aws.services.elasticache;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.lifecycle.EmulatorLifecycle;
import io.floci.aws.lifecycle.StartupHook;
import io.floci.aws.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

/**
 * Restarts the containers of the ElastiCache Memcached clusters restored from disk. A bean of its own rather than
 * {@link ElastiCacheMemcachedService}, so the lifecycle reading its order does not create the service ahead of the
 * storage load; the service is created by {@link #onStartup()}, as before.
 */
@ApplicationScoped
public class ElastiCacheMemcachedStartupHook implements StartupHook {

    // Logged under the lifecycle's category, where this startup restore has always logged.
    private static final Logger LOG = Logger.getLogger(EmulatorLifecycle.class);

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
    public void onStartup() {
        if (config.services().elasticache().enabled()) {
            elastiCacheMemcachedService.restorePersistedRuntime().exceptionally(ex -> {
                LOG.warnv("ElastiCache Memcached restore failed: {0}", ex.getMessage());
                return null;
            });
        }
    }
}
