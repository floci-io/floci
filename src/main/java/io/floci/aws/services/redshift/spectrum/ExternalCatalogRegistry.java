package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.core.storage.StorageFactory;
import jakarta.enterprise.context.ApplicationScoped;
import tools.jackson.core.type.TypeReference;

@ApplicationScoped
public class ExternalCatalogRegistry extends SchemaBindingRegistry<ExternalSchemaBinding> {
    public ExternalCatalogRegistry(StorageFactory storageFactory) {
        super(storageFactory.<ExternalSchemaBinding>create("redshift", "redshift-external-schemas.json",
                new TypeReference<>() { }));
    }
}
