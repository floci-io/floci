package io.floci.aws.services.elasticache;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.lifecycle.EmulatorLifecycle;
import io.floci.aws.lifecycle.StartupHook;
import io.floci.aws.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

/**
 * Restarts the containers and proxies of the ElastiCache replication groups restored from disk. A bean of its own
 * rather than {@link ElastiCacheService}, so the lifecycle reading its order does not create the service ahead of the
 * storage load; the service is created by {@link #onStartup()}, as before.
 */
@ApplicationScoped
public class ElastiCacheStartupHook implements StartupHook {

    // Logged under the lifecycle's category, where this startup restore has always logged.
    private static final Logger LOG = Logger.getLogger(EmulatorLifecycle.class);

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
    public void onStartup() {
        if (config.services().elasticache().enabled()) {
            elastiCacheService.restorePersistedRuntime().exceptionally(ex -> {
                LOG.warnv("ElastiCache replication group restore failed: {0}", ex.getMessage());
                return null;
            });
        }
    }
}
