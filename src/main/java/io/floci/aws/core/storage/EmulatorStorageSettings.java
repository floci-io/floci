package io.floci.aws.core.storage;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.core.config.ConfigStorageSettings;
import io.floci.core.storage.StorageSettings;

import java.time.Duration;
import java.util.Optional;

/**
 * floci-core's {@link StorageSettings}: core's storage keys ({@code floci.storage.*}), with each service's mode and
 * flush interval resolved through {@link ServiceConfigAccess} as the service catalog sets them.
 */
public final class EmulatorStorageSettings extends ConfigStorageSettings {

    private final ServiceConfigAccess serviceConfigAccess;

    public EmulatorStorageSettings(EmulatorConfig config, ServiceConfigAccess serviceConfigAccess) {
        super(config);
        this.serviceConfigAccess = serviceConfigAccess;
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
}
