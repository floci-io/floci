package io.floci.aws.services.redshift;

import io.floci.core.lifecycle.ShutdownHook;
import io.floci.core.lifecycle.ShutdownOrder;
import io.floci.core.lifecycle.StartupHook;
import io.floci.core.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Starts the DynamoDB zero-ETL integrations restored from disk once the DynamoDB backend is up, and stops them before
 * the storage flush, so the flush holds their last checkpoints. A bean of its own rather than {@link
 * RedshiftDynamoDbZeroEtlConsumer}, so the lifecycle reading its orders does not create the consumer early; it is
 * created by the first call either step makes, as before.
 */
@ApplicationScoped
public class RedshiftZeroEtlLifecycleHook implements StartupHook, ShutdownHook {

    private final RedshiftDynamoDbZeroEtlConsumer redshiftZeroEtlConsumer;

    @Inject
    public RedshiftZeroEtlLifecycleHook(RedshiftDynamoDbZeroEtlConsumer redshiftZeroEtlConsumer) {
        this.redshiftZeroEtlConsumer = redshiftZeroEtlConsumer;
    }

    @Override
    public String startupHookName() {
        return "Redshift zero-ETL consumer";
    }

    @Override
    public int startupOrder() {
        return StartupOrder.STREAM_CONSUMERS + 50;
    }

    @Override
    public void onStartup() {
        redshiftZeroEtlConsumer.startPersistedIntegrations();
    }

    @Override
    public String shutdownHookName() {
        return "Redshift zero-ETL consumer";
    }

    @Override
    public int shutdownOrder() {
        return ShutdownOrder.STREAM_CONSUMERS + 30;
    }

    @Override
    public void onShutdown() {
        redshiftZeroEtlConsumer.shutdown();
    }
}
