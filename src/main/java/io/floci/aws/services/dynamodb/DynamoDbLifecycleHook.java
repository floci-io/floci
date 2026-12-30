package io.floci.aws.services.dynamodb;

import io.floci.core.lifecycle.ShutdownHook;
import io.floci.core.lifecycle.ShutdownOrder;
import io.floci.core.lifecycle.StartupHook;
import io.floci.core.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Starts the selected DynamoDB backend before any persisted stream consumer reads it, and stops it once nothing uses
 * it, just before the final storage shutdown. A bean of its own rather than {@link DynamoDbRuntime}, so the lifecycle
 * reading its orders does not create the runtime early; it is created by the first call either step makes, as before.
 * The runtime does nothing while DynamoDB is disabled.
 */
@ApplicationScoped
public class DynamoDbLifecycleHook implements StartupHook, ShutdownHook {

    private final DynamoDbRuntime dynamoDbRuntime;

    @Inject
    public DynamoDbLifecycleHook(DynamoDbRuntime dynamoDbRuntime) {
        this.dynamoDbRuntime = dynamoDbRuntime;
    }

    @Override
    public String startupHookName() {
        return "DynamoDB backend";
    }

    @Override
    public int startupOrder() {
        return StartupOrder.BACKENDS;
    }

    @Override
    public void onStartup() {
        dynamoDbRuntime.start();
    }

    @Override
    public String shutdownHookName() {
        return "DynamoDB backend";
    }

    @Override
    public int shutdownOrder() {
        return ShutdownOrder.BACKENDS + 10;
    }

    @Override
    public void onShutdown() {
        dynamoDbRuntime.stop();
    }
}
