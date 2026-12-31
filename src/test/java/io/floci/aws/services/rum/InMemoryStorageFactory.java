package io.floci.aws.services.rum;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.core.storage.WriteProfile;
import tools.jackson.core.type.TypeReference;

import java.util.Map;

/** Gives each store its own in-memory backend, in one account. */
final class InMemoryStorageFactory extends StorageFactory {

    private final String accountId;

    InMemoryStorageFactory(String accountId) {
        super(null, null);
        this.accountId = accountId;
    }

    @Override
    public <V> AccountAwareStorageBackend<V> create(String serviceName, String fileName,
                                                    TypeReference<Map<String, V>> typeReference) {
        return AccountAwareStorageBackend.inMemory(accountId);
    }

    @Override
    public <V> AccountAwareStorageBackend<V> create(String serviceName, String fileName,
                                                    TypeReference<Map<String, V>> typeReference,
                                                    WriteProfile writeProfile) {
        return AccountAwareStorageBackend.inMemory(accountId);
    }
}
