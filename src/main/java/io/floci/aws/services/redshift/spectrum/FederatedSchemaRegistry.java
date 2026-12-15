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
                new TypeReference<>() { }), FederatedSchemaBinding::withDatabaseName);
    }

    FederatedSchemaRegistry(AccountAwareStorageBackend<FederatedSchemaBinding> bindings) {
        super(bindings, FederatedSchemaBinding::withDatabaseName);
    }
}
