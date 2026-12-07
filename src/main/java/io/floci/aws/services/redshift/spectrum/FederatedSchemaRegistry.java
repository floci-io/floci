package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

@ApplicationScoped
public class FederatedSchemaRegistry extends SchemaBindingRegistry<FederatedSchemaBinding> {
    @Inject
    public FederatedSchemaRegistry(StorageFactory storageFactory) {
        super(storageFactory.<FederatedSchemaBinding>create("redshift", "redshift-federated-schemas.json",
                new TypeReference<>() { }));
    }

    FederatedSchemaRegistry(AccountAwareStorageBackend<FederatedSchemaBinding> bindings) {
        super(bindings);
    }

    /** Moves the schemas of a renamed database to its new name, so the connections to it find them. */
    public synchronized void renameDatabase(String accountId, String clusterKey, String from, String to) {
        for (FederatedSchemaBinding binding : list(accountId, clusterKey, from)) {
            unbind(accountId, clusterKey, from, binding.schemaName());
            replace(binding.withDatabaseName(to));
        }
    }
}
