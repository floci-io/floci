package io.floci.aws.core.storage;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.core.storage.StorageSettings;
import io.floci.core.storage.WalDialect;

import java.time.Duration;
import java.util.Optional;

/**
 * floci-core's {@link StorageSettings} read from {@link EmulatorConfig} ({@code floci.storage.*}), each service's mode
 * and flush interval resolved through {@link ServiceConfigAccess} as the service catalog sets them.
 */
public final class EmulatorStorageSettings implements StorageSettings {

    static final String CONFIG_PREFIX = "floci";

    private final EmulatorConfig config;
    private final ServiceConfigAccess serviceConfigAccess;

    public EmulatorStorageSettings(EmulatorConfig config, ServiceConfigAccess serviceConfigAccess) {
        this.config = config;
        this.serviceConfigAccess = serviceConfigAccess;
    }

    @Override
    public String persistentPath() {
        return config.storage().persistentPath();
    }

    @Override
    public String mode() {
        return config.storage().mode();
    }

    /** The service's mode as the catalog resolves it, falling back to {@link #mode()} for a key it does not know. */
    @Override
    public Optional<String> serviceMode(String service) {
        return Optional.of(serviceConfigAccess.storageMode(service));
    }

    /** The service's flush interval as the catalog resolves it, 5000 ms for a key it does not know. */
    @Override
    public Optional<Duration> serviceFlushInterval(String service) {
        return Optional.of(Duration.ofMillis(serviceConfigAccess.storageFlushInterval(service)));
    }

    @Override
    public long walCompactionIntervalMs() {
        return config.storage().wal().compactionIntervalMs();
    }

    @Override
    public WalDialect walDialect() {
        return WalDialect.AWS_CBOR;
    }

    @Override
    public String configPrefix() {
        return CONFIG_PREFIX;
    }
}
