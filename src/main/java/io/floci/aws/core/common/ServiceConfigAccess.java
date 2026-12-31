package io.floci.aws.core.common;

import io.floci.aws.config.EmulatorConfig;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.Map;
import java.util.stream.Collectors;

@ApplicationScoped
public class ServiceConfigAccess {

    private final ResolvedServiceCatalog catalog;
    private final EmulatorConfig config;

    @Inject
    public ServiceConfigAccess(ResolvedServiceCatalog catalog, EmulatorConfig config) {
        this.catalog = catalog;
        this.config = config;
    }

    public boolean isEnabled(String externalKey) {
        return catalog.byExternalKey(externalKey)
                .map(ServiceDescriptor::enabled)
                .orElse(true);
    }

    public String storageMode(String storageKey) {
        return catalog.byStorageKey(storageKey)
                .map(ServiceDescriptor::storageMode)
                .orElse(config.storage().mode());
    }

    /** The storage mode of every service that keeps state, by its storage key. */
    public Map<String, String> storageModes() {
        return catalog.all().stream()
                .filter(ServiceDescriptor::supportsStorage)
                .collect(Collectors.toMap(ServiceDescriptor::storageKey, ServiceDescriptor::storageMode,
                        (first, last) -> first));
    }

    public long storageFlushInterval(String storageKey) {
        return catalog.byStorageKey(storageKey)
                .map(ServiceDescriptor::storageFlushIntervalMs)
                .orElse(5000L);
    }
}
