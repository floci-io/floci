package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

@ApplicationScoped
public class ExternalCatalogRegistry extends SchemaBindingRegistry<ExternalSchemaBinding> {
    @Inject
    public ExternalCatalogRegistry(StorageFactory storageFactory) {
        super(storageFactory.<ExternalSchemaBinding>create("redshift", "redshift-external-schemas.json",
                new TypeReference<>() { }), ExternalSchemaBinding::withDatabaseName);
    }

    ExternalCatalogRegistry(AccountAwareStorageBackend<ExternalSchemaBinding> bindings) {
        super(bindings, ExternalSchemaBinding::withDatabaseName);
    }
}
