package io.floci.aws.services.amazonmq;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.lifecycle.BackgroundRestoreStartupHook;
import io.floci.core.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.concurrent.CompletableFuture;

/**
 * Restarts the containers of the Amazon MQ brokers restored from disk.
 */
@ApplicationScoped
public class AmazonMqStartupHook extends BackgroundRestoreStartupHook {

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
    protected boolean serviceEnabled() {
        return config.services().amazonmq().enabled();
    }

    @Override
    protected CompletableFuture<Void> restorePersistedRuntime() {
        // Starts the brokers' containers in the background, failing the future with the ones it could not.
        return amazonMqService.restorePersistedRuntime();
    }

    @Override
    protected String restoreFailureMessage() {
        return "Failed to restore persisted Amazon MQ brokers at startup";
    }
}
