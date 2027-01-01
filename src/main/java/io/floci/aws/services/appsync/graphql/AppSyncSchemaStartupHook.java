package io.floci.aws.services.appsync.graphql;

import io.floci.core.lifecycle.StartupHook;
import io.floci.core.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Fails the schema creations a restart interrupted, then compiles the schemas loaded from disk again. A bean of its
 * own rather than {@link SchemaCreationWorker}, so the lifecycle reading its order does not create the worker ahead
 * of the storage load; the worker is created by {@link #onStartup()}, as before.
 */
@ApplicationScoped
public class AppSyncSchemaStartupHook implements StartupHook {

    private final SchemaCreationWorker schemaCreationWorker;

    @Inject
    public AppSyncSchemaStartupHook(SchemaCreationWorker schemaCreationWorker) {
        this.schemaCreationWorker = schemaCreationWorker;
    }

    @Override
    public String startupHookName() {
        return "AppSync schemas";
    }

    @Override
    public int startupOrder() {
        return StartupOrder.STATE_RECOVERY + 30;
    }

    @Override
    public void onStartup() {
        schemaCreationWorker.recoverOrphans();
        schemaCreationWorker.rehydrateSchemas();
    }
}
