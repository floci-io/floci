package io.floci.aws.core.common;

import jakarta.enterprise.inject.Instance;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/** Lazily locates the first application-scoped ARN provider for each requested service namespace. */
public final class StoredResourceArnsByNamespace {

    private final Instance<StoredResourceArns> providers;
    private final ConcurrentMap<String, StoredResourceArns> byNamespace = new ConcurrentHashMap<>();

    public StoredResourceArnsByNamespace(Instance<StoredResourceArns> providers) {
        this.providers = providers;
    }

    /** Returns null for an unregistered namespace. Only a registered provider can add a cache entry. */
    public StoredResourceArns find(String namespace) {
        if (providers == null || namespace == null) {
            return null;
        }
        StoredResourceArns cached = byNamespace.get(namespace);
        if (cached != null) {
            return cached;
        }
        if (providers.isUnsatisfied()) {
            return null;
        }
        // A provider's first method call can initialize its service. Keep that work outside the map lock.
        for (StoredResourceArns provider : providers) {
            if (namespace.equals(provider.namespace())) {
                StoredResourceArns existing = byNamespace.putIfAbsent(namespace, provider);
                return existing == null ? provider : existing;
            }
        }
        return null;
    }
}
