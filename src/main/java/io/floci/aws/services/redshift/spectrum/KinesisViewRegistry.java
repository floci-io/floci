package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

/** The streaming materialized views over Kinesis streams, keyed by cluster, database, schema and view name. */
@ApplicationScoped
public class KinesisViewRegistry extends SchemaBindingRegistry<KinesisViewBinding> {

    @Inject
    public KinesisViewRegistry(StorageFactory storageFactory) {
        super(storageFactory.<KinesisViewBinding>create("redshift", "redshift-kinesis-views.json",
                new TypeReference<>() { }), KinesisViewBinding::withDatabaseName);
    }

    KinesisViewRegistry(AccountAwareStorageBackend<KinesisViewBinding> bindings) {
        super(bindings, KinesisViewBinding::withDatabaseName);
    }
}
