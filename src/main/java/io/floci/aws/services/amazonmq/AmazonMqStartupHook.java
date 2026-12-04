package io.floci.aws.services.amazonmq;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.lifecycle.EmulatorLifecycle;
import io.floci.aws.lifecycle.StartupHook;
import io.floci.aws.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

/**
 * Restarts the containers of the Amazon MQ brokers restored from disk. A bean of its own rather than {@link
 * AmazonMqService}, so the lifecycle reading its order does not create the service ahead of the storage load; the
 * service is created by {@link #onStartup()}, as before.
 */
@ApplicationScoped
public class AmazonMqStartupHook implements StartupHook {

    // Logged under the lifecycle's category, where this startup restore has always logged.
    private static final Logger LOG = Logger.getLogger(EmulatorLifecycle.class);

    private final EmulatorConfig config;
    private final AmazonMqService amazonMqService;

    @Inject
    public AmazonMqStartupHook(EmulatorConfig config, AmazonMqService amazonMqService) {
        this.config = config;
        this.amazonMqService = amazonMqService;
    }

    @Override
    public String startupHookName() {
        return "Amazon MQ runtime";
    }

    @Override
    public int startupOrder() {
        return StartupOrder.RUNTIME_RESTORE + 90;
    }

    @Override
    public void onStartup() {
        if (config.services().amazonmq().enabled()) {
            // Starts the brokers' containers in the background, failing the future with the ones it could not.
            amazonMqService.restorePersistedRuntime().exceptionally(ex -> {
                LOG.error("Failed to restore persisted Amazon MQ brokers at startup", ex);
                return null;
            });
        }
    }
}
