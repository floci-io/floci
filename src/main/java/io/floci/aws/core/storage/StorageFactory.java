package io.floci.aws.core.storage;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.ServiceConfigAccess;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

import java.util.IdentityHashMap;
import java.util.Map;

/**
 * The storage factory AWS services use. Each store comes from the generic
 * {@link io.floci.aws.core.storage.base.StorageFactory}, which owns the files, the storage mode and the
 * lifecycle, wrapped in an {@link AccountAwareStorageBackend} so its keys are namespaced by the account ID
 * of the calling credential ({@code <account>/<key>}), with unprefixed keys from before multi-account
 * support migrated on read.
 *
 * <p>A file path names one store, and every caller of that path shares one account view of it, as the
 * generic factory hands every caller of a path the same store.
 */
@ApplicationScoped
public class StorageFactory {

    // Qualified here and below: the generic factory in core.storage.base has this class's simple name.
    private final io.floci.aws.core.storage.base.StorageFactory base;
    private final Instance<RequestContext> requestContextInstance;
    private final EmulatorConfig config;
    private final Map<StorageBackend<?, ?>, AccountAwareStorageBackend<?>> views = new IdentityHashMap<>();

    @Inject
    public StorageFactory(io.floci.aws.core.storage.base.StorageFactory base,
                          Instance<RequestContext> requestContextInstance, EmulatorConfig config) {
        this.base = base;
        this.requestContextInstance = requestContextInstance;
        this.config = config;
    }

    /**
     * A factory over a generic factory of its own, outside any request: every store uses the configured
     * default account unless a caller names one.
     */
    public StorageFactory(EmulatorConfig config, ServiceConfigAccess serviceConfigAccess) {
        this(new io.floci.aws.core.storage.base.StorageFactory(config, serviceConfigAccess), null, config);
    }

    /**
     * Create an account-aware storage backend for the given service.
     * All keys are automatically prefixed with the current account ID derived from
     * the request credential. Async workers should use the {@code *ForAccount} overloads
     * on {@link AccountAwareStorageBackend} with the account ID stored on the resource model.
     *
     * @param serviceName   the service name (ssm, sqs, s3, …)
     * @param fileName      the JSON file name for persistent storage
     * @param typeReference Jackson type reference for deserialization
     */
    public <V> AccountAwareStorageBackend<V> create(String serviceName, String fileName,
                                                    TypeReference<Map<String, V>> typeReference) {
        return create(serviceName, fileName, typeReference, WriteProfile.DEFAULT);
    }

    /**
     * Create an account-aware storage backend for the given service with a write profile; see
     * {@link io.floci.aws.core.storage.base.StorageFactory#create(String, String, TypeReference, WriteProfile)}.
     */
    public <V> AccountAwareStorageBackend<V> create(String serviceName, String fileName,
                                                    TypeReference<Map<String, V>> typeReference,
                                                    WriteProfile profile) {
        return accountView(base.create(serviceName, fileName, typeReference, profile));
    }

    /**
     * Create an account-aware store whose values are maps, persisted one shard file per key; see
     * {@link io.floci.aws.core.storage.base.StorageFactory#createPartitioned}. Writers that change one map
     * entry at a time use {@link AccountAwareStorageBackend#putEntry} and
     * {@link AccountAwareStorageBackend#removeEntry} when {@link AccountAwareStorageBackend#writesEntries()}
     * is true.
     */
    public <E> AccountAwareStorageBackend<Map<String, E>> createPartitioned(
            String serviceName, String fileName, TypeReference<Map<String, Map<String, E>>> typeReference,
            Class<E> entryType, int shardCount) {
        return accountView(base.createPartitioned(serviceName, fileName, typeReference, entryType, shardCount));
    }

    /** Load every store that has not been loaded yet; see the generic factory. */
    public void loadAll() {
        base.loadAll();
    }

    /** Flush every store; see the generic factory. */
    public void flushAll() {
        base.flushAll();
    }

    /** Clear every store; see the generic factory. */
    public void clearAll() {
        base.clearAll();
    }

    /** Shut every store down; see the generic factory. */
    public void shutdownAll() {
        base.shutdownAll();
    }

    private synchronized <V> AccountAwareStorageBackend<V> accountView(StorageBackend<String, V> store) {
        @SuppressWarnings("unchecked")
        AccountAwareStorageBackend<V> view = (AccountAwareStorageBackend<V>) views.computeIfAbsent(store,
                ignored -> new AccountAwareStorageBackend<>(store, requestContextInstance, config.defaultAccountId()));
        return view;
    }
}
