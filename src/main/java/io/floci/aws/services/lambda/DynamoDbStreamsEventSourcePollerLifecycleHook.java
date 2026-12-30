package io.floci.aws.services.lambda;

import io.floci.core.lifecycle.ShutdownHook;
import io.floci.core.lifecycle.ShutdownOrder;
import io.floci.core.lifecycle.StartupHook;
import io.floci.core.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Resumes polling for the DynamoDB Streams event source mappings restored from disk once the DynamoDB backend is up,
 * and stops it first at shutdown, so the storage flush holds the last checkpoints. A bean of its own rather than
 * {@link DynamoDbStreamsEventSourcePoller}, so the lifecycle reading its orders does not create the poller early; it
 * is created by the first call either step makes, as before.
 */
@ApplicationScoped
public class DynamoDbStreamsEventSourcePollerLifecycleHook implements StartupHook, ShutdownHook {

    private final DynamoDbStreamsEventSourcePoller dynamodbStreamsPoller;

    @Inject
    public DynamoDbStreamsEventSourcePollerLifecycleHook(DynamoDbStreamsEventSourcePoller dynamodbStreamsPoller) {
        this.dynamodbStreamsPoller = dynamodbStreamsPoller;
    }

    @Override
    public String startupHookName() {
        return "DynamoDB Streams pollers";
    }

    @Override
    public int startupOrder() {
        return StartupOrder.STREAM_CONSUMERS + 30;
    }

    @Override
    public void onStartup() {
        dynamodbStreamsPoller.startPersistedPollers();
    }

    @Override
    public String shutdownHookName() {
        return "DynamoDB Streams poller";
    }

    @Override
    public int shutdownOrder() {
        return ShutdownOrder.STREAM_CONSUMERS + 10;
    }

    @Override
    public void onShutdown() {
        dynamodbStreamsPoller.shutdown();
    }
}
