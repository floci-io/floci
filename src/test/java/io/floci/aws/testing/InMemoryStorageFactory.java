package io.floci.aws.testing;

import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.core.storage.WriteProfile;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.inject.Instance;
import tools.jackson.core.type.TypeReference;

import java.util.HashMap;
import java.util.Map;

/**
 * Test {@link StorageFactory} that hands out in-memory stores so a service can be constructed
 * without touching disk.
 *
 * <p>Stores are keyed by file name and shared, mirroring the runtime factory where two services
 * created on the same factory see each other's writes. Every store is scoped to the account id
 * passed to the constructor, so a service that reads through {@link AccountAwareStorageBackend}
 * behaves as it does under the emulator.
 *
 * <p>This is the shared replacement for the private in-memory {@code StorageFactory} copies that
 * individual service tests used to define; migrating those to it is a separate follow-up.
 */
public final class InMemoryStorageFactory extends StorageFactory {

    private final String accountId;
    private final Instance<RequestContext> requestContexts;
    private final Map<String, StorageBackend<String, ?>> stores = new HashMap<>();
    private final Map<String, AccountAwareStorageBackend<?>> regionalStores = new HashMap<>();

    public InMemoryStorageFactory(String accountId) {
        this(accountId, null);
    }

    /**
     * Stores read and written in the account of the request {@code requestContexts} resolves to, as under the
     * emulator, for a test that calls a service as several accounts; outside a request, in {@code accountId}.
     */
    public InMemoryStorageFactory(String accountId, Instance<RequestContext> requestContexts) {
        super(null, null);
        this.accountId = accountId;
        this.requestContexts = requestContexts;
    }

    /** Registers a backing store before constructing the services that use this factory. */
    public <V> InMemoryStorageFactory withStore(String fileName, StorageBackend<String, V> store) {
        stores.put(fileName, store instanceof AccountAwareStorageBackend<V> scoped
                ? scoped : new AccountAwareStorageBackend<>(store, requestContexts, accountId));
        return this;
    }

    /** Empties every store, as the state reset does. */
    @Override
    public void clearAll() {
        stores.values().forEach(StorageBackend::clear);
    }

    @Override
    public <V> AccountAwareStorageBackend<V> create(String serviceName, String fileName,
                                                    TypeReference<Map<String, V>> typeReference) {
        return create(serviceName, fileName, typeReference, WriteProfile.DEFAULT);
    }

    @Override
    @SuppressWarnings("unchecked")
    public <V> AccountAwareStorageBackend<V> create(String serviceName, String fileName,
                                                    TypeReference<Map<String, V>> typeReference,
                                                    WriteProfile profile) {
        return (AccountAwareStorageBackend<V>) stores.computeIfAbsent(fileName,
                ignored -> new AccountAwareStorageBackend<>(new InMemoryStorage<>(), requestContexts, accountId));
    }
    @Override
    @SuppressWarnings("unchecked")
    public <V> AccountAwareStorageBackend<V> createRegional(String service, String file,
            TypeReference<Map<String, V>> type, WriteProfile profile, String defaultRegion) {
        return (AccountAwareStorageBackend<V>) regionalStores.computeIfAbsent(file, ignored ->
                regionalInMemory(create(service, file, type, profile), requestContexts, accountId,
                        defaultRegion == null ? "us-east-1" : defaultRegion));
    }

}
