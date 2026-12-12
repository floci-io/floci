package io.floci.aws.services.ecs;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.ecs.model.CapacityProvider;
import io.floci.core.storage.StorageBatch;

import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/** Custom providers share one durable store. Only live names enter the per-account, per-region listing index. */
final class EcsCapacityProviderStore {

    private static final String RESOURCE_PREFIX = "capacity-provider/";

    private record Scope(String account, String region) {}

    private final RegionResolver regions;
    private final AccountAwareStorageBackend<CapacityProvider> backend;
    private final Map<String, CapacityProvider> inMemory = new HashMap<>();
    private final Map<Scope, Set<String>> activeNames = new HashMap<>();

    EcsCapacityProviderStore(RegionResolver regions, AccountAwareStorageBackend<CapacityProvider> backend) {
        this.regions = regions;
        this.backend = backend;
    }

    /** Reads both key formats without migrating data, including when IAM asks for the tags of a retained record. */
    synchronized CapacityProvider find(String nameOrArn, String region) {
        if (nameOrArn == null) {
            return null;
        }
        boolean byArn = AwsArnUtils.looksLikeArn(nameOrArn);
        String name;
        if (byArn) {
            String resource = AwsArnUtils.resourceIfArnFor(nameOrArn, "ecs").orElse("");
            if (!resource.startsWith(RESOURCE_PREFIX)) {
                return null;
            }
            name = resource.substring(RESOURCE_PREFIX.length());
        } else {
            name = nameOrArn;
        }
        String account = regions.getAccountId();
        CapacityProvider provider = AccountAwareStorageBackend.readInAccount(
                        backend, inMemory, account, key(region, name))
                .or(() -> AccountAwareStorageBackend.readInAccount(backend, inMemory, account, name))
                .orElse(null);
        if (provider == null || !name.equals(provider.getName())
                || !region.equals(regions.regionOf(provider.getCapacityProviderArn()))) {
            return null;
        }
        return byArn && !nameOrArn.equals(provider.getCapacityProviderArn()) ? null : provider;
    }

    synchronized List<CapacityProvider> listActive(String region) {
        Scope scope = new Scope(regions.getAccountId(), region);
        Set<String> names = activeNames.computeIfAbsent(scope, this::loadActiveNames);
        return names.stream().map(name -> find(name, region))
                .filter(provider -> provider != null && !provider.deleted()).toList();
    }

    private Set<String> loadActiveNames(Scope scope) {
        Set<String> names = new LinkedHashSet<>();
        Collection<CapacityProvider> records = backend == null ? inMemory.values()
                : AccountAwareStorageBackend.readAllInAccount(backend, scope.account(),
                        key -> key.startsWith(scope.region() + "::") || !key.contains("::"));
        for (CapacityProvider provider : records) {
            if (!provider.deleted() && scope.region().equals(regions.regionOf(provider.getCapacityProviderArn()))) {
                names.add(provider.getName());
            }
        }
        return names;
    }

    /** Re-files a matching bare-name record in the same storage batch as its regional replacement. */
    synchronized void save(CapacityProvider provider) {
        String name = provider.getName();
        String region = regions.regionOf(provider.getCapacityProviderArn());
        String regionalKey = key(region, name);
        if (backend == null) {
            inMemory.put(regionalKey, provider);
        } else {
            saveToBackend(provider, regionalKey);
        }
        Set<String> names = activeNames.get(new Scope(regions.getAccountId(), region));
        if (names != null) {
            if (provider.deleted()) {
                names.remove(name);
            } else {
                names.add(name);
            }
        }
    }

    private void saveToBackend(CapacityProvider provider, String regionalKey) {
        String account = regions.getAccountId();
        String name = provider.getName();
        String arn = provider.getCapacityProviderArn();
        Predicate<CapacityProvider> sameArn = prior -> arn.equals(prior.getCapacityProviderArn());
        Set<String> oldNames = backend.getForAccount(account, name).filter(sameArn).isPresent()
                ? Set.of(name) : Set.of();
        Set<String> rawKeys = new LinkedHashSet<>();
        for (String key : List.of(name, regionalKey)) {
            if (backend.getLegacyForAccount(account, key).filter(sameArn).isPresent()) {
                rawKeys.add(key);
            }
        }
        backend.applyRemovingLegacy(account, StorageBatch.of(Map.of(regionalKey, provider), oldNames), rawKeys);
    }

    synchronized void clearIndex() {
        activeNames.clear();
    }

    private static String key(String region, String name) {
        return region + "::" + name;
    }
}
