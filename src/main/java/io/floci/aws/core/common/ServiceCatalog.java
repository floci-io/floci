package io.floci.aws.core.common;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public class ServiceCatalog {

    private final List<ServiceDescriptor> all;
    private final List<ServiceDescriptor> statusDescriptors;
    private final Map<String, ServiceDescriptor> byExternalKey;
    private final Map<String, ServiceDescriptor> byStorageKey;
    private final Map<String, ServiceDescriptor> byCredentialScope;
    private final Map<Class<?>, List<ServiceDescriptor>> servicesByResourceClass;
    private final Map<String, ServiceDescriptor> byCborSdkServiceId;
    private final List<Map.Entry<String, ServiceDescriptor>> targetPrefixes;

    public ServiceCatalog(List<ServiceDescriptor> descriptors) {
        this.all = List.copyOf(descriptors);

        Map<String, ServiceDescriptor> external = new LinkedHashMap<>();
        Map<String, ServiceDescriptor> storage = new LinkedHashMap<>();
        Map<String, ServiceDescriptor> credentialScopes = new LinkedHashMap<>();
        Map<Class<?>, List<ServiceDescriptor>> resourceClasses = new LinkedHashMap<>();
        Map<String, ServiceDescriptor> cborSdkServiceIds = new LinkedHashMap<>();
        List<Map.Entry<String, ServiceDescriptor>> targets = new ArrayList<>();
        List<ServiceDescriptor> status = new ArrayList<>();

        for (ServiceDescriptor descriptor : descriptors) {
            external.put(descriptor.externalKey(), descriptor);
            if (descriptor.includeInStatus()) {
                status.add(descriptor);
            }
            if (descriptor.storageKey() != null) {
                storage.put(descriptor.storageKey(), descriptor);
            }
            for (String scope : descriptor.credentialScopes()) {
                credentialScopes.put(scope, descriptor);
            }
            for (Class<?> resourceClass : descriptor.resourceClasses()) {
                resourceClasses.computeIfAbsent(resourceClass, key -> new ArrayList<>()).add(descriptor);
            }
            for (String serviceId : descriptor.cborSdkServiceIds()) {
                cborSdkServiceIds.put(serviceId, descriptor);
            }
            for (String prefix : descriptor.targetPrefixes()) {
                targets.add(Map.entry(prefix, descriptor));
                // The smithy-rpc-v2 request path is /service/{serviceName}/operation/{op},
                // where {serviceName} is the Smithy service shape name — for AWS services
                // this equals the X-Amz-Target prefix without its trailing dot (verified
                // against aws-sdk-java-v2 SmithyRpcV2CborProtocolProcessor and live
                // CloudWatch traffic). Explicit cborSdkServiceIds take precedence.
                String rpcV2ServiceName = prefix.endsWith(".")
                        ? prefix.substring(0, prefix.length() - 1)
                        : prefix;
                if (!descriptor.jsonOnlyTargetPrefixes().contains(prefix)) {
                    cborSdkServiceIds.putIfAbsent(rpcV2ServiceName, descriptor);
                }
            }
        }
        targets.sort(Comparator.comparingInt((Map.Entry<String, ServiceDescriptor> entry) -> entry.getKey().length())
                .reversed());

        this.statusDescriptors = List.copyOf(status);
        this.byExternalKey = Map.copyOf(external);
        this.byStorageKey = Map.copyOf(storage);
        this.byCredentialScope = Map.copyOf(credentialScopes);
        resourceClasses.replaceAll((resourceClass, services) -> List.copyOf(services));
        this.servicesByResourceClass = Map.copyOf(resourceClasses);
        this.byCborSdkServiceId = Map.copyOf(cborSdkServiceIds);
        this.targetPrefixes = List.copyOf(targets);
    }

    public Optional<ServiceDescriptor> byExternalKey(String externalKey) {
        return Optional.ofNullable(byExternalKey.get(externalKey));
    }

    public Optional<ServiceDescriptor> byStorageKey(String storageKey) {
        return Optional.ofNullable(byStorageKey.get(storageKey));
    }

    public Optional<ServiceDescriptor> byCredentialScope(String credentialScope) {
        return Optional.ofNullable(byCredentialScope.get(credentialScope));
    }

    /**
     * The service whose routes the resource class serves; empty for a class several services share, whose request is
     * the service's it is signed for ({@link #servicesOf}).
     */
    public Optional<ServiceDescriptor> byResourceClass(Class<?> resourceClass) {
        List<ServiceDescriptor> services = servicesOf(resourceClass);
        return services.size() == 1 ? Optional.of(services.getFirst()) : Optional.empty();
    }

    /** Every service whose routes the resource class serves: GuardDuty, Macie and Security Hub share one. */
    public List<ServiceDescriptor> servicesOf(Class<?> resourceClass) {
        return resourceClass == null ? List.of() : servicesByResourceClass.getOrDefault(resourceClass, List.of());
    }

    public Optional<ServiceDescriptor> byCborSdkServiceId(String serviceId) {
        return Optional.ofNullable(byCborSdkServiceId.get(serviceId));
    }

    public Optional<TargetMatch> matchTarget(String target) {
        if (target == null) {
            return Optional.empty();
        }
        for (Map.Entry<String, ServiceDescriptor> entry : targetPrefixes) {
            if (target.startsWith(entry.getKey())) {
                return Optional.of(new TargetMatch(
                        entry.getValue(),
                        entry.getKey(),
                        target.substring(entry.getKey().length())
                ));
            }
        }
        return Optional.empty();
    }

    public Optional<ServiceDescriptor> byTarget(String target) {
        return matchTarget(target).map(TargetMatch::descriptor);
    }

    /** Targeted application/json requests are accepted only by descriptors declaring that format. */
    public Optional<TargetMatch> matchPlainJsonTarget(String target) {
        return matchTarget(target)
                .filter(match -> match.descriptor().supportsProtocol(ServiceProtocol.PLAIN_JSON));
    }

    public List<ServiceDescriptor> all() {
        return all;
    }

    public List<ServiceDescriptor> allStatusDescriptors() {
        return statusDescriptors;
    }

    public record TargetMatch(ServiceDescriptor descriptor, String prefix, String action) {
        public boolean jsonOnly() {
            return descriptor.jsonOnlyTargetPrefixes().contains(prefix);
        }
    }
}
