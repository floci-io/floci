package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

@ApplicationScoped
public class MskSchemaRegistry extends SchemaBindingRegistry<MskSchemaBinding> {
    @Inject
    public MskSchemaRegistry(StorageFactory storageFactory) {
        super(storageFactory.<MskSchemaBinding>create("redshift", "redshift-msk-schemas.json",
                new TypeReference<>() { }), MskSchemaBinding::withDatabaseName);
    }

    MskSchemaRegistry(AccountAwareStorageBackend<MskSchemaBinding> bindings) {
        super(bindings, MskSchemaBinding::withDatabaseName);
    }
}
