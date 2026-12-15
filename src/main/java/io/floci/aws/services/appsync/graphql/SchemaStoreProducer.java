package io.floci.aws.services.appsync.graphql;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import tools.jackson.core.type.TypeReference;

import java.util.Map;

/**
 * Produces the shared {@link AccountAwareStorageBackend} used to store compiled SDL schemas.
 * Shared between {@code AppSyncService} (reads via getIntrospectionSchema) and
 * {@code SchemaCreationWorker} (writes on successful compilation / rehydrates on boot).
 */
@ApplicationScoped
public class SchemaStoreProducer {

    private final AccountAwareStorageBackend<String> store;

    @Inject
    public SchemaStoreProducer(StorageFactory storageFactory) {
        this.store = storageFactory.create("appsync", "appsync-schemas.json",
                new TypeReference<Map<String, String>>() {});
    }

    // Singleton, not a normal scope: the store has no no-args constructor for a client proxy, and the producer
    // hands out the one store it holds either way.
    @Produces
    @Singleton
    public AccountAwareStorageBackend<String> produce() {
        return store;
    }
}
