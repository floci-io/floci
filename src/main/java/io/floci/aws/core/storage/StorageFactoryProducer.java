package io.floci.aws.core.storage;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageFactory;
import io.floci.core.storage.StorageSettings;
import io.floci.core.storage.StoreScoping;
import jakarta.enterprise.inject.Disposes;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Singleton;

/**
 * Produces floci-core's {@link StorageFactory} from {@link EmulatorConfig}, with {@code create} scoped by the calling
 * credential's account. {@code EmulatorLifecycle} loads, flushes and shuts it down; the disposer releases the data
 * directory when shutdown never ran (a failed startup).
 */
@Singleton
public class StorageFactoryProducer {

    @Produces
    @Singleton
    StorageFactory storageFactory(EmulatorConfig config, ServiceConfigAccess serviceConfigAccess,
                                  Instance<RequestContext> requestContextInstance) {
        return accountScoped(new EmulatorStorageSettings(config, serviceConfigAccess), requestContextInstance,
                config.defaultAccountId());
    }

    void releaseDataDirectory(@Disposes StorageFactory storageFactory) {
        storageFactory.releaseDataDirectory();
    }

    /**
     * floci-core's factory with AWS's settings and its {@code create} scoped by account: every store {@code create}
     * returns is an {@link AccountAwareStorageBackend} over the file's backend. A store that opens after a reset is as
     * empty as those the reset cleared: it reads no memory seed file.
     */
    public static StorageFactory accountScoped(StorageSettings settings, Instance<RequestContext> requestContextInstance,
                                               String defaultAccountId) {
        StoreScoping accounts = (backend, file) -> accountStore(backend, requestContextInstance, defaultAccountId);
        return new StorageFactory(settings, accounts, StoreScoping.unscoped()) {
            // The other clearAll comes through here too, once nothing can refuse it any more.
            @Override
            public synchronized void clearAll() {
                super.clearAll();
                if (settings instanceof EmulatorStorageSettings emulator) {
                    emulator.endSeeds();
                }
            }
        };
    }

    @SuppressWarnings("unchecked")
    private static <V> AccountAwareStorageBackend<V> accountStore(StorageBackend<String, ?> backend,
                                                                  Instance<RequestContext> requestContextInstance,
                                                                  String defaultAccountId) {
        return new AccountAwareStorageBackend<>((StorageBackend<String, V>) backend, requestContextInstance,
                defaultAccountId);
    }
}
