package io.floci.aws.services.ec2;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.floci.aws.core.common.InstanceTypeFamilies;
import io.floci.aws.core.common.JacksonConfig;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.enterprise.context.ApplicationScoped;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

@ApplicationScoped
public class Ec2InstanceTypeCatalog {

    private static final String CATALOG_RESOURCE_NAME = "ec2/instance-type-catalog.yaml";
    private static final ObjectMapper YAML_MAPPER = JacksonConfig.yamlMapper();

    /**
     * The burstable performance families and the credit option each one launches with when the
     * request names none. AWS documents t2 as standard and t3, t3a and t4g as unlimited; every
     * other family, t1 included, has no credit model at all. The EC2 model's own InstanceType
     * enum lists t1, t2, t3, t3a and t4g as the only T families, so this table is complete.
     *
     * <p>Family derivation rather than a per-type catalog entry, because the catalog holds only
     * the sizes Floci ships metadata for while a launch may name any size of a burstable family.
     */
    private static final Map<String, String> DEFAULT_CPU_CREDITS_BY_FAMILY = Map.of(
            "t2", "standard",
            "t3", "unlimited",
            "t3a", "unlimited",
            "t4g", "unlimited");

    private volatile Loaded loaded;
    private volatile Map<String, Integer> defaultVcpus;
    private volatile Map<String, Integer> gpuCounts;

    public Ec2InstanceTypeCatalog() {
        // Load lazily so tests and mock-mode paths that do not need instance type
        // metadata are not coupled to resource loading during bean construction.
    }

    Ec2InstanceTypeCatalog(Catalog catalog) {
        this.loaded = new Loaded(catalog);
    }

    public List<CatalogInstanceType> instanceTypes() {
        return loaded().instanceTypes;
    }

    public Optional<CatalogInstanceType> find(String instanceType) {
        if (instanceType == null || instanceType.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(loaded().instanceTypesByName.get(instanceType));
    }

    /** Default hardware vCPUs for quota accounting, independently of the full network catalog. */
    public Optional<Integer> defaultVcpus(String instanceType) {
        Optional<CatalogInstanceType> full = find(instanceType);
        if (full.isPresent()) {
            return Optional.of(full.get().vcpu);
        }
        Map<String, Integer> values = defaultVcpus;
        if (values == null) {
            synchronized (this) {
                values = defaultVcpus;
                if (values == null) {
                    VcpuCatalog catalog = readResource("ec2/instance-type-vcpus.yaml", VcpuCatalog.class);
                    if (catalog.defaultVcpus == null || catalog.defaultVcpus.isEmpty()
                            || catalog.defaultVcpus.entrySet().stream().anyMatch(entry ->
                            entry.getKey() == null || entry.getKey().isBlank()
                                    || entry.getValue() == null || entry.getValue() <= 0)) {
                        throw new IllegalStateException("EC2 vCPU catalog must contain positive default vCPU counts");
                    }
                    values = Map.copyOf(catalog.defaultVcpus);
                    defaultVcpus = values;
                }
            }
        }
        return instanceType == null ? Optional.empty() : Optional.ofNullable(values.get(instanceType));
    }

    /**
     * How many GPUs the type has on AWS, or empty when {@code ec2/instance-type-gpus.yaml} does
     * not list it. Empty is not "no GPU": see {@link #isAcceleratorFamily(String)}.
     */
    public Optional<Integer> gpuCount(String instanceType) {
        Map<String, Integer> values = gpuCounts;
        if (values == null) {
            synchronized (this) {
                values = gpuCounts;
                if (values == null) {
                    GpuCatalog catalog = readResource("ec2/instance-type-gpus.yaml", GpuCatalog.class);
                    if (catalog.gpuCounts == null || catalog.gpuCounts.isEmpty()
                            || catalog.gpuCounts.entrySet().stream().anyMatch(entry ->
                            entry.getKey() == null || entry.getKey().isBlank()
                                    || entry.getValue() == null || entry.getValue() <= 0)) {
                        throw new IllegalStateException("EC2 GPU catalog must contain positive GPU counts");
                    }
                    values = Map.copyOf(catalog.gpuCounts);
                    gpuCounts = values;
                }
            }
        }
        return instanceType == null ? Optional.empty() : Optional.ofNullable(values.get(instanceType));
    }

    /**
     * Whether the type belongs to one of the accelerated {@link InstanceTypeFamilies}, whether or not
     * {@link #gpuCount(String)} lists this size. Case sensitive, like {@link #find(String)}.
     * Floci has no device to attach for Inferentia or Trainium, so those are never listed and are
     * always refused while the feature is on.
     */
    public static boolean isAcceleratorFamily(String instanceType) {
        return instanceType != null && InstanceTypeFamilies.isAccelerated(InstanceTypeFamilies.of(instanceType));
    }

    /**
     * The credit option a launch of this instance type gets when it names no CreditSpecification,
     * or empty when the type has no burstable credit model.
     */
    public static Optional<String> defaultCpuCredits(String instanceType) {
        return Optional.ofNullable(DEFAULT_CPU_CREDITS_BY_FAMILY.get(InstanceTypeFamilies.of(instanceType)));
    }

    public static boolean isBurstablePerformanceType(String instanceType) {
        return DEFAULT_CPU_CREDITS_BY_FAMILY.containsKey(InstanceTypeFamilies.of(instanceType));
    }

    private Loaded loaded() {
        Loaded result = loaded;
        if (result == null) {
            synchronized (this) {
                result = loaded;
                if (result == null) {
                    result = new Loaded(readResource(CATALOG_RESOURCE_NAME, Catalog.class));
                    loaded = result;
                }
            }
        }
        return result;
    }

    private static <T> T readResource(String resourceName, Class<T> type) {
        ClassLoader loader = Thread.currentThread().getContextClassLoader();
        try (InputStream input = loader.getResourceAsStream(resourceName)) {
            if (input == null) {
                throw new IllegalStateException("Missing EC2 instance type catalog resource: " + resourceName);
            }
            return YAML_MAPPER.readValue(input, type);
        } catch (JacksonException | IOException e) {
            throw new IllegalStateException("Failed to load EC2 instance type catalog resource: " + resourceName, e);
        }
    }

    private static final class Loaded {
        private final List<CatalogInstanceType> instanceTypes;
        private final Map<String, CatalogInstanceType> instanceTypesByName;

        Loaded(Catalog catalog) {
            this.instanceTypes = List.copyOf(catalog.instanceTypes == null ? List.of() : catalog.instanceTypes);
            if (this.instanceTypes.isEmpty()) {
                throw new IllegalStateException("EC2 instance type catalog has no instance types: " + CATALOG_RESOURCE_NAME);
            }
            this.instanceTypesByName = indexInstanceTypes(this.instanceTypes);
        }
    }

    private static Map<String, CatalogInstanceType> indexInstanceTypes(List<CatalogInstanceType> instanceTypes) {
        Map<String, CatalogInstanceType> index = new LinkedHashMap<>();
        for (CatalogInstanceType instanceType : instanceTypes) {
            String name = require(instanceType.instanceType, "instanceType");
            if (instanceType.vcpu <= 0) {
                throw new IllegalStateException("EC2 instance type catalog entry has invalid vcpu: " + name);
            }
            if (instanceType.memoryMib <= 0) {
                throw new IllegalStateException("EC2 instance type catalog entry has invalid memoryMib: " + name);
            }
            if (instanceType.supportedArchitectures == null || instanceType.supportedArchitectures.isEmpty()) {
                throw new IllegalStateException("EC2 instance type catalog entry is missing supportedArchitectures: " + name);
            }
            if (instanceType.supportedUsageClasses == null || instanceType.supportedUsageClasses.isEmpty()) {
                throw new IllegalStateException("EC2 instance type catalog entry is missing supportedUsageClasses: " + name);
            }
            if (instanceType.encryptionInTransitSupported == null) {
                throw new IllegalStateException(
                        "EC2 instance type catalog entry is missing encryptionInTransitSupported: " + name);
            }
            validateNetworkInfo(instanceType, name);
            // Keep the total available to catalog callers for both per-disk and total-only entries.
            instanceType.localStorageGiB = instanceType.instanceStorageSizeInGB();
            CatalogInstanceType previous = index.putIfAbsent(name, instanceType);
            if (previous != null) {
                throw new IllegalStateException("Duplicate EC2 instance type catalog entry: " + name);
            }
        }
        return Map.copyOf(index);
    }

    private static void validateNetworkInfo(CatalogInstanceType instanceType, String name) {
        if (instanceType.defaultNetworkCardIndex == null || instanceType.defaultNetworkCardIndex < 0) {
            throw new IllegalStateException("EC2 instance type catalog entry has invalid defaultNetworkCardIndex: " + name);
        }
        if (instanceType.ipv4AddressesPerInterface == null || instanceType.ipv4AddressesPerInterface <= 0) {
            throw new IllegalStateException("EC2 instance type catalog entry has invalid ipv4AddressesPerInterface: " + name);
        }
        if (instanceType.networkCards == null || instanceType.networkCards.isEmpty()) {
            throw new IllegalStateException("EC2 instance type catalog entry is missing networkCards: " + name);
        }
        if (instanceType.defaultNetworkCardIndex >= instanceType.networkCards.size()) {
            throw new IllegalStateException("EC2 instance type catalog entry has defaultNetworkCardIndex outside networkCards: " + name);
        }
        Set<Integer> cardIndexes = new HashSet<>();
        for (int position = 0; position < instanceType.networkCards.size(); position++) {
            CatalogNetworkCard card = instanceType.networkCards.get(position);
            if (card == null || card.networkCardIndex == null || card.networkCardIndex != position
                    || !cardIndexes.add(card.networkCardIndex)) {
                throw new IllegalStateException("EC2 instance type catalog entry has invalid networkCardIndex: " + name);
            }
            if (card.maximumNetworkInterfaces == null || card.maximumNetworkInterfaces <= 0) {
                throw new IllegalStateException(
                        "EC2 instance type catalog entry has invalid maximumNetworkInterfaces: " + name);
            }
        }
    }

    private static String require(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("EC2 instance type catalog entry is missing required field: " + field);
        }
        return value;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @RegisterForReflection
    public static final class VcpuCatalog {
        public Map<String, Integer> defaultVcpus = Map.of();
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @RegisterForReflection
    public static final class GpuCatalog {
        public Map<String, Integer> gpuCounts = Map.of();
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @RegisterForReflection
    public static final class Catalog {
        public List<CatalogInstanceType> instanceTypes = List.of();
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @RegisterForReflection
    public static final class CatalogInstanceType {
        public String instanceType;
        public int vcpu;
        public int memoryMib;
        public int localStorageGiB;
        public String instanceStoreNvmeSupport;
        public List<CatalogDisk> disks = List.of();
        public List<String> supportedArchitectures = List.of();
        public String processorManufacturer;
        public List<String> supportedUsageClasses = List.of("on-demand", "spot");
        public Boolean currentGeneration;
        public Boolean encryptionInTransitSupported;
        public Integer defaultNetworkCardIndex;
        public Integer ipv4AddressesPerInterface;
        public List<CatalogNetworkCard> networkCards = List.of();

        int instanceStorageSizeInGB() {
            return disks.isEmpty() ? localStorageGiB
                    : disks.stream().mapToInt(disk -> disk.count() * disk.sizeInGB()).sum();
        }

        int maximumNetworkCards() {
            return networkCards.size();
        }

        int maximumNetworkInterfaces() {
            return networkCards.stream().mapToInt(card -> card.maximumNetworkInterfaces).sum();
        }

        boolean isCurrentGeneration() {
            return currentGeneration == null || currentGeneration;
        }

        boolean supportsBurstablePerformance() {
            return isBurstablePerformanceType(instanceType);
        }

        public Map<String, Object> toResponseMap() {
            Map<String, Object> type = new LinkedHashMap<>();
            type.put("instanceType", instanceType);
            type.put("vcpu", vcpu);
            type.put("memoryMib", memoryMib);
            int storageGB = instanceStorageSizeInGB();
            type.put("instanceStorageSupported", storageGB > 0);
            type.put("localStorageGiB", storageGB);
            type.put("instanceStoreNvmeSupport", instanceStoreNvmeSupport);
            type.put("disks", disks);
            type.put("supportedArchitectures", List.copyOf(supportedArchitectures));
            type.put("processorManufacturer", processorManufacturer);
            type.put("supportedUsageClasses", List.copyOf(supportedUsageClasses));
            type.put("currentGeneration", isCurrentGeneration());
            type.put("burstablePerformanceSupported", supportsBurstablePerformance());
            Map<String, Object> networkInfo = new LinkedHashMap<>();
            networkInfo.put("encryptionInTransitSupported", encryptionInTransitSupported);
            networkInfo.put("defaultNetworkCardIndex", defaultNetworkCardIndex);
            networkInfo.put("ipv4AddressesPerInterface", ipv4AddressesPerInterface);
            networkInfo.put("maximumNetworkCards", maximumNetworkCards());
            networkInfo.put("maximumNetworkInterfaces", maximumNetworkInterfaces());
            networkInfo.put("networkCards", networkCards.stream()
                    .map(CatalogNetworkCard::toResponseMap)
                    .toList());
            type.put("networkInfo", networkInfo);
            return type;
        }
    }

    @RegisterForReflection
    public record CatalogDisk(int count, int sizeInGB, String type) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @RegisterForReflection
    public static final class CatalogNetworkCard {
        public Integer networkCardIndex;
        public Integer maximumNetworkInterfaces;

        public Map<String, Object> toResponseMap() {
            Map<String, Object> card = new LinkedHashMap<>();
            card.put("networkCardIndex", networkCardIndex);
            card.put("maximumNetworkInterfaces", maximumNetworkInterfaces);
            return card;
        }
    }
}
