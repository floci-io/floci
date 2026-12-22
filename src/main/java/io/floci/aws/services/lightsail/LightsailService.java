package io.floci.aws.services.lightsail;

import io.floci.aws.core.common.AvailabilityZones;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsPartitions;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.resource.ExplorerResource;
import io.floci.aws.core.resource.ResourceProvider;
import io.floci.aws.core.resource.SupportedResourceType;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@ApplicationScoped
public class LightsailService implements ResourceProvider {

    private static final String SERVICE = "lightsail";
    private static final String RESOURCE_INSTANCE = "Instance";
    private static final String RESOURCE_DISK = "Disk";
    private static final String RESOURCE_STATIC_IP = "StaticIp";
    private static final String RESOURCE_KEY_PAIR = "KeyPair";
    private static final Set<String> RESOURCE_TYPES =
            Set.of(RESOURCE_INSTANCE, RESOURCE_DISK, RESOURCE_STATIC_IP, RESOURCE_KEY_PAIR);

    private final StorageBackend<String, ObjectNode> resourceStore;
    private final StorageBackend<String, ObjectNode> operationStore;
    private final ObjectMapper mapper;
    private final RegionResolver regionResolver;

    @Inject
    public LightsailService(StorageFactory storageFactory, ObjectMapper mapper, RegionResolver regionResolver) {
        this.resourceStore = storageFactory.create(SERVICE, "lightsail-resources.json",
                new TypeReference<Map<String, ObjectNode>>() {});
        this.operationStore = storageFactory.create(SERVICE, "lightsail-operations.json",
                new TypeReference<Map<String, ObjectNode>>() {});
        this.mapper = mapper;
        this.regionResolver = regionResolver;
    }

    public ObjectNode createInstances(String region, JsonNode request) {
        requireArray(request, "instanceNames");
        requireText(request, "availabilityZone");
        String blueprintId = requireText(request, "blueprintId");
        String bundleId = requireText(request, "bundleId");
        String availabilityZone = JsonNodes.asText(request.path("availabilityZone"));
        ArrayNode operations = mapper.createArrayNode();

        for (JsonNode nameNode : request.path("instanceNames")) {
            String name = JsonNodes.asText(nameNode, null);
            requireName(name, "instanceNames");
            ensureNotExists(region, RESOURCE_INSTANCE, name);

            ObjectNode instance = baseResource(region, availabilityZone, RESOURCE_INSTANCE, name);
            instance.put("blueprintId", blueprintId);
            instance.put("blueprintName", blueprintName(blueprintId));
            instance.put("bundleId", bundleId);
            instance.set("addOns", mapper.createArrayNode());
            instance.put("isStaticIp", false);
            instance.put("privateIpAddress", privateIpFor(name));
            instance.put("publicIpAddress", publicIpFor(name));
            instance.set("ipv6Addresses", mapper.createArrayNode());
            instance.put("ipAddressType", JsonNodes.asText(request.path("ipAddressType"), "ipv4"));
            instance.set("hardware", hardware(bundleId));
            instance.set("networking", defaultNetworking());
            instance.set("state", instanceState("running"));
            instance.put("username", defaultUsername(blueprintId));
            if (request.hasNonNull("keyPairName")) {
                instance.put("sshKeyName", JsonNodes.asText(request.path("keyPairName")));
            }
            instance.set("tags", tags(request.path("tags")));
            instance.set("metadataOptions", mapper.createObjectNode()
                    .put("state", "applied")
                    .put("httpTokens", "optional")
                    .put("httpEndpoint", "enabled")
                    .put("httpPutResponseHopLimit", 1));

            resourceStore.put(resourceKey(region, RESOURCE_INSTANCE, name), instance);
            operations.add(operation(region, RESOURCE_INSTANCE, name, "CreateInstance"));
        }

        return mapper.createObjectNode().set("operations", operations);
    }

    public ObjectNode getInstances(String region) {
        ObjectNode response = mapper.createObjectNode();
        ArrayNode instances = response.putArray("instances");
        listResources(region, RESOURCE_INSTANCE).forEach(instances::add);
        return response;
    }

    public ObjectNode getInstance(String region, String name) {
        return mapper.createObjectNode().set("instance", requireResource(region, RESOURCE_INSTANCE, name));
    }

    public ObjectNode deleteInstance(String region, String name) {
        requireResource(region, RESOURCE_INSTANCE, name);
        resourceStore.delete(resourceKey(region, RESOURCE_INSTANCE, name));
        detachStaticIpsFrom(name);
        detachDisksFrom(name);
        return operations(region, RESOURCE_INSTANCE, name, "DeleteInstance");
    }

    public ObjectNode startInstance(String region, String name) {
        ObjectNode instance = requireResource(region, RESOURCE_INSTANCE, name);
        instance.set("state", instanceState("running"));
        resourceStore.put(resourceKey(region, RESOURCE_INSTANCE, name), instance);
        return operations(region, RESOURCE_INSTANCE, name, "StartInstance");
    }

    public ObjectNode stopInstance(String region, String name) {
        ObjectNode instance = requireResource(region, RESOURCE_INSTANCE, name);
        instance.set("state", instanceState("stopped"));
        resourceStore.put(resourceKey(region, RESOURCE_INSTANCE, name), instance);
        return operations(region, RESOURCE_INSTANCE, name, "StopInstance");
    }

    public ObjectNode rebootInstance(String region, String name) {
        ObjectNode instance = requireResource(region, RESOURCE_INSTANCE, name);
        instance.set("state", instanceState("running"));
        resourceStore.put(resourceKey(region, RESOURCE_INSTANCE, name), instance);
        return operations(region, RESOURCE_INSTANCE, name, "RebootInstance");
    }

    public ObjectNode getInstanceState(String region, String name) {
        ObjectNode instance = requireResource(region, RESOURCE_INSTANCE, name);
        return mapper.createObjectNode().set("state", instance.path("state").deepCopy());
    }

    public ObjectNode getInstancePortStates(String region, String name) {
        ObjectNode instance = requireResource(region, RESOURCE_INSTANCE, name);
        ObjectNode response = mapper.createObjectNode();
        ArrayNode states = response.putArray("portStates");
        for (JsonNode port : instance.path("networking").path("ports")) {
            ObjectNode state = (ObjectNode) port.deepCopy();
            state.put("state", "open");
            states.add(state);
        }
        return response;
    }

    public ObjectNode putInstancePorts(String region, String name, JsonNode request, boolean merge) {
        ObjectNode instance = requireResource(region, RESOURCE_INSTANCE, name);
        ArrayNode ports = mapper.createArrayNode();
        if (merge) {
            instance.path("networking").path("ports").forEach(port -> ports.add(port.deepCopy()));
        }
        JsonNode portInfos = request.path("portInfos");
        if (portInfos.isMissingNode() && request.has("portInfo")) {
            portInfos = mapper.createArrayNode().add(request.path("portInfo"));
        }
        if (portInfos.isMissingNode() || !portInfos.isArray()) {
            throw new AwsException("InvalidInputException", "portInfo or portInfos is required", 400);
        }
        for (JsonNode portInfo : portInfos) {
            ports.add(portInfo.deepCopy());
        }
        ((ObjectNode) instance.path("networking")).set("ports", ports);
        resourceStore.put(resourceKey(region, RESOURCE_INSTANCE, name), instance);
        return mapper.createObjectNode().set("operation", operation(region, RESOURCE_INSTANCE, name,
                merge ? "OpenInstancePublicPorts" : "PutInstancePublicPorts"));
    }

    public ObjectNode closeInstancePorts(String region, String name, JsonNode request) {
        ObjectNode instance = requireResource(region, RESOURCE_INSTANCE, name);
        JsonNode target = request.path("portInfo");
        if (target.isMissingNode()) {
            throw new AwsException("InvalidInputException", "portInfo is required", 400);
        }
        ArrayNode remaining = mapper.createArrayNode();
        for (JsonNode port : instance.path("networking").path("ports")) {
            if (!samePort(port, target)) {
                remaining.add(port.deepCopy());
            }
        }
        ((ObjectNode) instance.path("networking")).set("ports", remaining);
        resourceStore.put(resourceKey(region, RESOURCE_INSTANCE, name), instance);
        return mapper.createObjectNode().set("operation", operation(region, RESOURCE_INSTANCE, name,
                "CloseInstancePublicPorts"));
    }

    public ObjectNode createDisk(String region, JsonNode request) {
        String name = requireText(request, "diskName");
        String availabilityZone = requireText(request, "availabilityZone");
        ensureNotExists(region, RESOURCE_DISK, name);

        ObjectNode disk = baseResource(region, availabilityZone, RESOURCE_DISK, name);
        disk.set("addOns", mapper.createArrayNode());
        disk.put("sizeInGb", JsonNodes.asInt(request.path("sizeInGb"), 8));
        disk.put("isSystemDisk", false);
        disk.put("iops", Math.max(100, JsonNodes.asInt(request.path("sizeInGb"), 8) * 3));
        disk.put("path", "/dev/xvdf");
        disk.put("state", "available");
        disk.put("isAttached", false);
        disk.put("attachmentState", "detached");
        disk.put("gbInUse", 0);
        disk.put("autoMountStatus", "NotMounted");
        disk.set("tags", tags(request.path("tags")));
        resourceStore.put(resourceKey(region, RESOURCE_DISK, name), disk);
        return operations(region, RESOURCE_DISK, name, "CreateDisk");
    }

    public ObjectNode getDisks(String region) {
        ObjectNode response = mapper.createObjectNode();
        ArrayNode disks = response.putArray("disks");
        listResources(region, RESOURCE_DISK).forEach(disks::add);
        return response;
    }

    public ObjectNode getDisk(String region, String name) {
        return mapper.createObjectNode().set("disk", requireResource(region, RESOURCE_DISK, name));
    }

    public ObjectNode attachDisk(String region, JsonNode request) {
        String diskName = requireText(request, "diskName");
        String instanceName = requireText(request, "instanceName");
        ObjectNode disk = requireResource(region, RESOURCE_DISK, diskName);
        requireResource(region, RESOURCE_INSTANCE, instanceName);
        if (JsonNodes.asBoolean(disk.path("isAttached"), false)) {
            throw new AwsException("InvalidInputException",
                    "Disk " + diskName + " is already attached to instance "
                            + JsonNodes.asText(disk.path("attachedTo")) + ".",
                    400);
        }
        disk.put("attachedTo", instanceName);
        disk.put("isAttached", true);
        disk.put("attachmentState", "attached");
        disk.put("state", "in-use");
        disk.put("path", JsonNodes.asText(request.path("diskPath"), "/dev/xvdf"));
        resourceStore.put(resourceKey(region, RESOURCE_DISK, diskName), disk);
        return operations(region, RESOURCE_DISK, diskName, "AttachDisk");
    }

    public ObjectNode detachDisk(String region, String name) {
        ObjectNode disk = requireResource(region, RESOURCE_DISK, name);
        if (!JsonNodes.asBoolean(disk.path("isAttached"), false)) {
            throw new AwsException("InvalidInputException",
                    "Disk " + name + " is not attached to any instance.",
                    400);
        }
        disk.remove("attachedTo");
        disk.put("isAttached", false);
        disk.put("attachmentState", "detached");
        disk.put("state", "available");
        resourceStore.put(resourceKey(region, RESOURCE_DISK, name), disk);
        return operations(region, RESOURCE_DISK, name, "DetachDisk");
    }

    public ObjectNode deleteDisk(String region, String name) {
        ObjectNode disk = requireResource(region, RESOURCE_DISK, name);
        if (JsonNodes.asBoolean(disk.path("isAttached"), false)) {
            throw new AwsException("InvalidInputException",
                    "Disk " + name + " is attached to instance " + JsonNodes.asText(disk.path("attachedTo"))
                            + " and cannot be deleted. Detach the disk first and then try again.",
                    400);
        }
        resourceStore.delete(resourceKey(region, RESOURCE_DISK, name));
        return operations(region, RESOURCE_DISK, name, "DeleteDisk");
    }

    public ObjectNode allocateStaticIp(String region, String name) {
        requireName(name, "staticIpName");
        ensureNotExists(region, RESOURCE_STATIC_IP, name);
        ObjectNode ip = baseResource(region, AvailabilityZones.first(region), RESOURCE_STATIC_IP, name);
        ip.put("ipAddress", publicIpFor(name));
        ip.put("isAttached", false);
        resourceStore.put(resourceKey(region, RESOURCE_STATIC_IP, name), ip);
        return operations(region, RESOURCE_STATIC_IP, name, "AllocateStaticIp");
    }

    public ObjectNode getStaticIps(String region) {
        ObjectNode response = mapper.createObjectNode();
        ArrayNode ips = response.putArray("staticIps");
        listResources(region, RESOURCE_STATIC_IP).forEach(ips::add);
        return response;
    }

    public ObjectNode getStaticIp(String region, String name) {
        return mapper.createObjectNode().set("staticIp", requireResource(region, RESOURCE_STATIC_IP, name));
    }

    public ObjectNode attachStaticIp(String region, JsonNode request) {
        String staticIpName = requireText(request, "staticIpName");
        String instanceName = requireText(request, "instanceName");
        ObjectNode ip = requireResource(region, RESOURCE_STATIC_IP, staticIpName);
        ObjectNode instance = requireResource(region, RESOURCE_INSTANCE, instanceName);
        if (JsonNodes.asBoolean(ip.path("isAttached"), false)) {
            throw new AwsException("InvalidInputException",
                    "StaticIp " + staticIpName + " is already attached to instance "
                            + JsonNodes.asText(ip.path("attachedTo")) + ".",
                    400);
        }
        ip.put("attachedTo", instanceName);
        ip.put("isAttached", true);
        instance.put("publicIpAddress", JsonNodes.asText(ip.path("ipAddress")));
        instance.put("isStaticIp", true);
        resourceStore.put(resourceKey(region, RESOURCE_STATIC_IP, staticIpName), ip);
        resourceStore.put(resourceKey(region, RESOURCE_INSTANCE, instanceName), instance);
        return operations(region, RESOURCE_STATIC_IP, staticIpName, "AttachStaticIp");
    }

    public ObjectNode detachStaticIp(String region, String name) {
        ObjectNode ip = requireResource(region, RESOURCE_STATIC_IP, name);
        String instanceName = JsonNodes.asText(ip.path("attachedTo"), null);
        if (instanceName != null) {
            resourceStore.get(resourceKey(region, RESOURCE_INSTANCE, instanceName)).ifPresent(instance -> {
                instance.put("isStaticIp", false);
                instance.put("publicIpAddress", publicIpFor(instanceName));
                resourceStore.put(resourceKey(region, RESOURCE_INSTANCE, instanceName), instance);
            });
        }
        ip.remove("attachedTo");
        ip.put("isAttached", false);
        resourceStore.put(resourceKey(region, RESOURCE_STATIC_IP, name), ip);
        return operations(region, RESOURCE_STATIC_IP, name, "DetachStaticIp");
    }

    public ObjectNode releaseStaticIp(String region, String name) {
        ObjectNode ip = requireResource(region, RESOURCE_STATIC_IP, name);
        String instanceName = JsonNodes.asText(ip.path("attachedTo"), null);
        if (instanceName != null) {
            resourceStore.get(resourceKey(region, RESOURCE_INSTANCE, instanceName)).ifPresent(instance -> {
                instance.put("isStaticIp", false);
                instance.put("publicIpAddress", publicIpFor(instanceName));
                resourceStore.put(resourceKey(region, RESOURCE_INSTANCE, instanceName), instance);
            });
        }
        resourceStore.delete(resourceKey(region, RESOURCE_STATIC_IP, name));
        return operations(region, RESOURCE_STATIC_IP, name, "ReleaseStaticIp");
    }

    public ObjectNode createKeyPair(String region, JsonNode request) {
        String name = requireText(request, "keyPairName");
        ensureNotExists(region, RESOURCE_KEY_PAIR, name);
        ObjectNode keyPair = keyPair(region, name, JsonNodes.asText(request.path("publicKeyBase64"), null), tags(request.path("tags")));
        resourceStore.put(resourceKey(region, RESOURCE_KEY_PAIR, name), keyPair);

        ObjectNode response = mapper.createObjectNode();
        response.set("keyPair", keyPair.deepCopy());
        response.put("publicKeyBase64", JsonNodes.asText(keyPair.path("publicKeyBase64")));
        response.put("privateKeyBase64", privateKeyBase64(name));
        response.set("operation", operation(region, RESOURCE_KEY_PAIR, name, "CreateKeyPair"));
        return response;
    }

    public ObjectNode importKeyPair(String region, JsonNode request) {
        String name = requireText(request, "keyPairName");
        String publicKey = requireText(request, "publicKeyBase64");
        ensureNotExists(region, RESOURCE_KEY_PAIR, name);
        ObjectNode keyPair = keyPair(region, name, publicKey, mapper.createArrayNode());
        resourceStore.put(resourceKey(region, RESOURCE_KEY_PAIR, name), keyPair);
        return mapper.createObjectNode().set("operation", operation(region, RESOURCE_KEY_PAIR, name, "ImportKeyPair"));
    }

    public ObjectNode downloadDefaultKeyPair(String region) {
        String name = "LightsailDefaultKeyPair";
        resourceStore.get(resourceKey(region, RESOURCE_KEY_PAIR, name))
                .orElseGet(() -> {
                    ObjectNode created = keyPair(region, name, null, mapper.createArrayNode());
                    resourceStore.put(resourceKey(region, RESOURCE_KEY_PAIR, name), created);
                    return created;
                });
        ObjectNode response = mapper.createObjectNode();
        response.put("publicKeyBase64", publicKeyBase64(name));
        response.put("privateKeyBase64", privateKeyBase64(name));
        response.put("createdAt", EpochSeconds.fromInstant(Instant.now()));
        return response;
    }

    public ObjectNode getKeyPairs(String region) {
        ObjectNode response = mapper.createObjectNode();
        ArrayNode keyPairs = response.putArray("keyPairs");
        listResources(region, RESOURCE_KEY_PAIR).forEach(keyPair -> {
            ObjectNode copy = keyPair.deepCopy();
            copy.remove(List.of("publicKeyBase64", "privateKeyBase64"));
            keyPairs.add(copy);
        });
        return response;
    }

    public ObjectNode getKeyPair(String region, String name) {
        ObjectNode keyPair = requireResource(region, RESOURCE_KEY_PAIR, name).deepCopy();
        keyPair.remove(List.of("publicKeyBase64", "privateKeyBase64"));
        return mapper.createObjectNode().set("keyPair", keyPair);
    }

    public ObjectNode deleteKeyPair(String region, String name) {
        requireResource(region, RESOURCE_KEY_PAIR, name);
        resourceStore.delete(resourceKey(region, RESOURCE_KEY_PAIR, name));
        return mapper.createObjectNode().set("operation", operation(region, RESOURCE_KEY_PAIR, name, "DeleteKeyPair"));
    }

    public ObjectNode getRegions(JsonNode request) {
        boolean includeAzs = JsonNodes.asBoolean(request.path("includeAvailabilityZones"), false);
        ObjectNode response = mapper.createObjectNode();
        ArrayNode regions = response.putArray("regions");
        // Lightsail exists only in the commercial partition (endpoints.json lists it nowhere else).
        if (!AwsPartitions.forRegionOrCommercial(regionResolver.getRegion()).offers("lightsail")) {
            return response;
        }
        regions.add(regionNode("us-east-1", "Virginia", "United States", includeAzs)); // partition-literal: commercial Lightsail region
        regions.add(regionNode("us-west-2", "Oregon", "United States", includeAzs)); // partition-literal: commercial Lightsail region
        regions.add(regionNode("eu-central-1", "Frankfurt", "Europe", includeAzs)); // partition-literal: commercial Lightsail region
        regions.add(regionNode("eu-west-1", "Ireland", "Europe", includeAzs)); // partition-literal: commercial Lightsail region
        return response;
    }

    public ObjectNode getBlueprints() {
        ObjectNode response = mapper.createObjectNode();
        ArrayNode blueprints = response.putArray("blueprints");
        blueprints.add(blueprint("ubuntu_22_04", "Ubuntu", "linux", "Ubuntu 22.04 LTS"));
        blueprints.add(blueprint("ubuntu_24_04", "Ubuntu", "linux", "Ubuntu 24.04 LTS"));
        blueprints.add(blueprint("amazon_linux_2023", "Amazon Linux", "linux", "Amazon Linux 2023"));
        blueprints.add(blueprint("wordpress", "WordPress", "wordpress", "WordPress"));
        return response;
    }

    public ObjectNode getBundles() {
        ObjectNode response = mapper.createObjectNode();
        ArrayNode bundles = response.putArray("bundles");
        bundles.add(bundle("nano_3_0", "Nano", 1, 0.5, 20, 1024, 3.50));
        bundles.add(bundle("micro_3_0", "Micro", 2, 1.0, 40, 2048, 5.00));
        bundles.add(bundle("small_3_0", "Small", 2, 2.0, 60, 3072, 10.00));
        bundles.add(bundle("medium_3_0", "Medium", 2, 4.0, 80, 4096, 20.00));
        return response;
    }

    public ObjectNode tagResource(String region, JsonNode request) {
        String name = textOrNull(request, "resourceName");
        String arn = textOrNull(request, "resourceArn");
        ObjectNode resource = requireAnyResource(region, name, arn);
        mergeTags((ArrayNode) resource.withArray("tags"), tags(request.path("tags")));
        resourceStore.put(resourceKey(region, JsonNodes.asText(resource.path("resourceType")), JsonNodes.asText(resource.path("name"))), resource);
        return operations(region, JsonNodes.asText(resource.path("resourceType")), JsonNodes.asText(resource.path("name")), "TagResource");
    }

    public ObjectNode untagResource(String region, JsonNode request) {
        String name = textOrNull(request, "resourceName");
        String arn = textOrNull(request, "resourceArn");
        ObjectNode resource = requireAnyResource(region, name, arn);
        JsonNode tagKeys = request.path("tagKeys");
        if (!tagKeys.isArray()) {
            throw new AwsException("InvalidInputException", "tagKeys is required", 400);
        }
        ArrayNode tags = mapper.createArrayNode();
        for (JsonNode tag : resource.path("tags")) {
            if (!containsText(tagKeys, JsonNodes.asText(tag.path("key")))) {
                tags.add(tag.deepCopy());
            }
        }
        resource.set("tags", tags);
        resourceStore.put(resourceKey(region, JsonNodes.asText(resource.path("resourceType")), JsonNodes.asText(resource.path("name"))), resource);
        return operations(region, JsonNodes.asText(resource.path("resourceType")), JsonNodes.asText(resource.path("name")), "UntagResource");
    }

    public ObjectNode getActiveNames(String region) {
        ObjectNode response = mapper.createObjectNode();
        ArrayNode names = response.putArray("activeNames");
        listResources(region, null).stream()
                .map(resource -> JsonNodes.asText(resource.path("name")))
                .sorted()
                .forEach(names::add);
        return response;
    }

    public ObjectNode getOperations(String region) {
        ObjectNode response = mapper.createObjectNode();
        ArrayNode operations = response.putArray("operations");
        listOperations(region).forEach(operations::add);
        return response;
    }

    public ObjectNode getOperationsForResource(String region, String resourceName) {
        ObjectNode response = mapper.createObjectNode();
        ArrayNode operations = response.putArray("operations");
        listOperations(region).stream()
                .filter(operation -> resourceName.equals(JsonNodes.asText(operation.path("resourceName"))))
                .forEach(operations::add);
        return response;
    }

    public ObjectNode getOperation(String region, String operationId) {
        return mapper.createObjectNode().set("operation", operationStore.get(operationKey(region, operationId))
                .orElseThrow(() -> new AwsException("NotFoundException", "Operation " + operationId + " was not found", 400)));
    }

    public ObjectNode emptyList(String fieldName) {
        ObjectNode response = mapper.createObjectNode();
        response.set(fieldName, mapper.createArrayNode());
        return response;
    }

    public ObjectNode isVpcPeered() {
        return mapper.createObjectNode().put("isPeered", false);
    }

    @Override
    public List<ExplorerResource> getResources() {
        List<ExplorerResource> resources = new ArrayList<>();
        for (ObjectNode node : resourceStore.scan(key -> true)) {
            String arn = JsonNodes.asText(node.path("arn"), null);
            if (arn == null) {
                continue;
            }
            AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
            resources.add(new ExplorerResource(
                    arn,
                    SERVICE + ":" + JsonNodes.asText(node.path("resourceType")),
                    SERVICE,
                    parsed.region(),
                    parsed.accountId(),
                    reportedAt(node),
                    tagsOf(node)));
        }
        return resources;
    }

    @Override
    public Set<SupportedResourceType> getSupportedResourceTypes() {
        return Set.of(
                new SupportedResourceType(SERVICE + ":" + RESOURCE_INSTANCE, SERVICE, true),
                new SupportedResourceType(SERVICE + ":" + RESOURCE_DISK, SERVICE, true),
                new SupportedResourceType(SERVICE + ":" + RESOURCE_KEY_PAIR, SERVICE, true),
                // Lightsail static IPs are not taggable in AWS.
                new SupportedResourceType(SERVICE + ":" + RESOURCE_STATIC_IP, SERVICE, false));
    }

    /**
     * The ARN of the caller's instance, disk, static IP or key pair of the name in the Region, the resource a request
     * naming it so acts on, as its handler finds it, read without moving it; empty for none, or for a type Floci keeps
     * none of.
     */
    public Optional<String> findArn(String region, String resourceType, String name) {
        if (!RESOURCE_TYPES.contains(resourceType) || name == null || name.isBlank()) {
            return Optional.empty();
        }
        return AccountAwareStorageBackend.readInAccount(resourceStore, regionResolver.getAccountId(),
                        resourceKey(region, resourceType, name))
                .map(resource -> JsonNodes.asText(resource.path("arn"), null))
                .filter(Objects::nonNull);
    }

    /**
     * The tags Lightsail keeps on the instance, disk, static IP or key pair {@code arn} names, read in the account and
     * Region the ARN names without moving it, a pre-multi-account one of the default account included, and matched on
     * the whole ARN; none for an ARN naming nothing it keeps. IAM reads them for an {@code aws:ResourceTag} condition.
     */
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, SERVICE)) {
            return Map.of();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        int slash = parsed.resource().indexOf('/');
        String resourceType = slash < 0 ? "" : parsed.resource().substring(0, slash);
        if (!RESOURCE_TYPES.contains(resourceType)) {
            return Map.of();
        }
        String prefix = resourceKeyPrefix(parsed.region(), resourceType);
        return AccountAwareStorageBackend.readAllInAccount(resourceStore, parsed.accountId(),
                        key -> key.startsWith(prefix)).stream()
                .filter(resource -> arn.equals(JsonNodes.asText(resource.path("arn"), null)))
                .findFirst()
                .map(LightsailService::tagsOf)
                .orElse(Map.of());
    }

    private static Instant reportedAt(ObjectNode node) {
        double createdAt = JsonNodes.asDouble(node.path("createdAt"), 0);
        return createdAt > 0 ? Instant.ofEpochMilli(Math.round(createdAt * 1000)) : Instant.now();
    }

    private static Map<String, String> tagsOf(ObjectNode node) {
        Map<String, String> tags = new LinkedHashMap<>();
        for (JsonNode tag : node.path("tags")) {
            String key = JsonNodes.asText(tag.path("key"), null);
            if (key != null) {
                tags.put(key, JsonNodes.asText(tag.path("value"), ""));
            }
        }
        return tags;
    }

    private ObjectNode baseResource(String region, String availabilityZone, String resourceType, String name) {
        Instant now = Instant.now();
        ObjectNode resource = mapper.createObjectNode();
        resource.put("name", name);
        resource.put("arn", arn(region, resourceType, UUID.randomUUID().toString()));
        resource.put("supportCode", region + "/" + name);
        resource.put("createdAt", EpochSeconds.fromInstant(now));
        resource.set("location", location(region, availabilityZone));
        resource.put("resourceType", resourceType);
        return resource;
    }

    private ObjectNode operation(String region, String resourceType, String resourceName, String operationType) {
        Instant now = Instant.now();
        String id = UUID.randomUUID().toString();
        ObjectNode operation = mapper.createObjectNode();
        operation.put("id", id);
        operation.put("resourceName", resourceName);
        operation.put("resourceType", resourceType);
        operation.put("createdAt", EpochSeconds.fromInstant(now));
        operation.set("location", location(region, AvailabilityZones.first(region)));
        operation.put("isTerminal", true);
        operation.put("operationDetails", operationType + " completed locally");
        operation.put("operationType", operationType);
        operation.put("status", "Succeeded");
        operation.put("statusChangedAt", EpochSeconds.fromInstant(now));
        operationStore.put(operationKey(region, id), operation);
        return operation;
    }

    private ObjectNode operations(String region, String resourceType, String resourceName, String operationType) {
        ObjectNode response = mapper.createObjectNode();
        response.putArray("operations").add(operation(region, resourceType, resourceName, operationType));
        return response;
    }

    private ObjectNode requireResource(String region, String resourceType, String name) {
        requireName(name, "resourceName");
        return resourceStore.get(resourceKey(region, resourceType, name))
                .orElseThrow(() -> new AwsException("NotFoundException",
                        resourceType + " " + name + " was not found", 400));
    }

    private ObjectNode requireAnyResource(String region, String name, String arn) {
        if (arn != null && !arn.isBlank()) {
            return listResources(region, null).stream()
                    .filter(resource -> arn.equals(JsonNodes.asText(resource.path("arn"))))
                    .findFirst()
                    .orElseThrow(() -> new AwsException("NotFoundException", "Resource " + arn + " was not found", 400));
        }
        if (name == null || name.isBlank()) {
            throw new AwsException("InvalidInputException", "resourceName is required", 400);
        }
        return listResources(region, null).stream()
                .filter(resource -> name.equals(JsonNodes.asText(resource.path("name"))))
                .findFirst()
                .orElseThrow(() -> new AwsException("NotFoundException", "Resource " + name + " was not found", 400));
    }

    private List<ObjectNode> listResources(String region, String resourceType) {
        String prefix = region + ":";
        return resourceStore.scan(key -> key.startsWith(prefix)
                        && (resourceType == null || key.startsWith(resourceKeyPrefix(region, resourceType))))
                .stream()
                .map(ObjectNode::deepCopy)
                .sorted(Comparator.comparing(node -> JsonNodes.asText(node.path("name"))))
                .toList();
    }

    private List<ObjectNode> listOperations(String region) {
        String prefix = region + ":";
        return operationStore.scan(key -> key.startsWith(prefix)).stream()
                .map(ObjectNode::deepCopy)
                .sorted(Comparator.comparing(node -> JsonNodes.asDouble(node.path("createdAt"), 0.0)))
                .toList();
    }

    private void ensureNotExists(String region, String resourceType, String name) {
        if (resourceStore.get(resourceKey(region, resourceType, name)).isPresent()) {
            throw new AwsException("InvalidInputException", resourceType + " " + name + " already exists", 400);
        }
    }

    private void detachStaticIpsFrom(String instanceName) {
        for (String key : new ArrayList<>(resourceStore.keys())) {
            if (key.contains(":" + RESOURCE_STATIC_IP + ":")) {
                resourceStore.get(key).ifPresent(ip -> {
                    if (instanceName.equals(JsonNodes.asText(ip.path("attachedTo"), null))) {
                        ip.remove("attachedTo");
                        ip.put("isAttached", false);
                        resourceStore.put(key, ip);
                    }
                });
            }
        }
    }

    private void detachDisksFrom(String instanceName) {
        for (String key : new ArrayList<>(resourceStore.keys())) {
            if (key.contains(":" + RESOURCE_DISK + ":")) {
                resourceStore.get(key).ifPresent(disk -> {
                    if (instanceName.equals(JsonNodes.asText(disk.path("attachedTo"), null))) {
                        disk.remove("attachedTo");
                        disk.put("isAttached", false);
                        disk.put("attachmentState", "detached");
                        disk.put("state", "available");
                        resourceStore.put(key, disk);
                    }
                });
            }
        }
    }

    private ObjectNode keyPair(String region, String name, String publicKeyBase64, ArrayNode tags) {
        ObjectNode keyPair = baseResource(region, AvailabilityZones.first(region), RESOURCE_KEY_PAIR, name);
        keyPair.set("tags", tags);
        keyPair.put("fingerprint", Base64.getEncoder().encodeToString(("fingerprint:" + name).getBytes(StandardCharsets.UTF_8)));
        keyPair.put("publicKeyBase64", publicKeyBase64 == null ? publicKeyBase64(name) : publicKeyBase64);
        return keyPair;
    }

    private ObjectNode regionNode(String name, String displayName, String continentCode, boolean includeAzs) {
        ObjectNode region = mapper.createObjectNode();
        region.put("continentCode", continentCode);
        region.put("description", displayName);
        region.put("displayName", displayName);
        region.put("name", name);
        if (includeAzs) {
            ArrayNode zones = region.putArray("availabilityZones");
            zones.add(availabilityZone(name + "a", name));
            zones.add(availabilityZone(name + "b", name));
            region.set("relationalDatabaseAvailabilityZones", zones.deepCopy());
        }
        return region;
    }

    private ObjectNode availabilityZone(String zoneName, String regionName) {
        return mapper.createObjectNode()
                .put("zoneName", zoneName)
                .put("state", "available")
                .put("regionName", regionName);
    }

    private ObjectNode blueprint(String id, String name, String group, String description) {
        return mapper.createObjectNode()
                .put("blueprintId", id)
                .put("name", name)
                .put("group", group)
                .put("type", "os")
                .put("description", description)
                .put("isActive", true)
                .put("minPower", 0)
                .put("version", "latest")
                .put("versionCode", "1")
                .put("productUrl", "https://aws.amazon.com/lightsail/")
                .put("platform", "LINUX_UNIX")
                .put("appCategory", "LfR");
    }

    private ObjectNode bundle(String id, String name, int cpu, double ram, int disk, int transfer, double price) {
        ObjectNode bundle = mapper.createObjectNode();
        bundle.put("price", price);
        bundle.put("cpuCount", cpu);
        bundle.put("diskSizeInGb", disk);
        bundle.put("bundleId", id);
        bundle.put("instanceType", "lightsail." + id);
        bundle.put("isActive", true);
        bundle.put("name", name);
        bundle.put("power", cpu * 100);
        bundle.put("ramSizeInGb", ram);
        bundle.put("transferPerMonthInGb", transfer);
        bundle.putArray("supportedPlatforms").add("LINUX_UNIX").add("WINDOWS");
        bundle.putArray("supportedAppCategories").add("LfR");
        bundle.put("publicIpv4AddressCount", 1);
        return bundle;
    }

    private ObjectNode hardware(String bundleId) {
        ObjectNode hardware = mapper.createObjectNode();
        int cpu = switch (bundleId) {
            case "nano_3_0" -> 1;
            default -> 2;
        };
        double ram = switch (bundleId) {
            case "nano_3_0" -> 0.5;
            case "micro_3_0" -> 1.0;
            case "small_3_0" -> 2.0;
            case "medium_3_0" -> 4.0;
            default -> 1.0;
        };
        hardware.put("cpuCount", cpu);
        hardware.set("disks", mapper.createArrayNode());
        hardware.put("ramSizeInGb", ram);
        return hardware;
    }

    private ObjectNode defaultNetworking() {
        ObjectNode networking = mapper.createObjectNode();
        ArrayNode ports = networking.putArray("ports");
        ObjectNode ssh = mapper.createObjectNode();
        ssh.put("fromPort", 22);
        ssh.put("toPort", 22);
        ssh.put("protocol", "tcp");
        ssh.putArray("cidrs").add("0.0.0.0/0");
        ssh.putArray("ipv6Cidrs");
        ssh.putArray("cidrListAliases");
        ports.add(ssh);
        networking.set("monthlyTransfer", mapper.createObjectNode()
                .put("gbPerMonthAllocated", 1024));
        return networking;
    }

    private ObjectNode instanceState(String state) {
        ObjectNode node = mapper.createObjectNode();
        node.put("name", state);
        node.put("code", "running".equals(state) ? 16 : 80);
        return node;
    }

    private ObjectNode location(String region, String availabilityZone) {
        return mapper.createObjectNode()
                .put("availabilityZone", availabilityZone)
                .put("regionName", region);
    }

    private ArrayNode tags(JsonNode tagsNode) {
        ArrayNode tags = mapper.createArrayNode();
        if (tagsNode != null && tagsNode.isArray()) {
            for (JsonNode tag : tagsNode) {
                String key = textOrNull(tag, "key");
                if (key == null) {
                    key = textOrNull(tag, "Key");
                }
                if (key != null) {
                    ObjectNode tagNode = mapper.createObjectNode();
                    tagNode.put("key", key);
                    String value = textOrNull(tag, "value");
                    if (value == null) {
                        value = textOrNull(tag, "Value");
                    }
                    if (value != null) {
                        tagNode.put("value", value);
                    }
                    tags.add(tagNode);
                }
            }
        }
        return tags;
    }

    private void mergeTags(ArrayNode existing, ArrayNode updates) {
        for (JsonNode update : updates) {
            String key = JsonNodes.asText(update.path("key"));
            boolean replaced = false;
            for (int i = 0; i < existing.size(); i++) {
                if (key.equals(JsonNodes.asText(existing.get(i).path("key")))) {
                    existing.set(i, update.deepCopy());
                    replaced = true;
                    break;
                }
            }
            if (!replaced) {
                existing.add(update.deepCopy());
            }
        }
    }

    private boolean samePort(JsonNode left, JsonNode right) {
        return JsonNodes.asInt(left.path("fromPort"), -1) == JsonNodes.asInt(right.path("fromPort"), -2)
                && JsonNodes.asInt(left.path("toPort"), -1) == JsonNodes.asInt(right.path("toPort"), -2)
                && JsonNodes.asText(left.path("protocol"), "").equals(JsonNodes.asText(right.path("protocol"), ""));
    }

    private boolean containsText(JsonNode array, String value) {
        for (JsonNode node : array) {
            if (value.equals(JsonNodes.asText(node))) {
                return true;
            }
        }
        return false;
    }

    /**
     * The ARN of a resource of the type, carrying the id Lightsail mints for it rather than its name, as AWS's do
     * ({@code Instance/244ad76f-8aad-4741-809f-12345EXAMPLE}); a request names the resource by its name, and a tag call
     * by either.
     */
    private String arn(String region, String resourceType, String id) {
        return regionResolver.buildArn("lightsail", region, resourceType + "/" + id);
    }

    private static String requireText(JsonNode request, String field) {
        String value = JsonNodes.asText(request.path(field), null);
        if (value == null || value.isBlank()) {
            throw new AwsException("InvalidInputException", field + " is required", 400);
        }
        return value;
    }

    private static void requireArray(JsonNode request, String field) {
        if (!request.has(field) || !request.path(field).isArray() || request.path(field).isEmpty()) {
            throw new AwsException("InvalidInputException", field + " is required", 400);
        }
    }

    private static void requireName(String name, String field) {
        if (name == null || name.isBlank()) {
            throw new AwsException("InvalidInputException", field + " is required", 400);
        }
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return value == null || value.isNull() ? null : JsonNodes.asText(value);
    }

    private static String resourceKey(String region, String resourceType, String name) {
        return resourceKeyPrefix(region, resourceType) + name;
    }

    private static String resourceKeyPrefix(String region, String resourceType) {
        return region + ":" + resourceType + ":";
    }

    private static String operationKey(String region, String operationId) {
        return region + ":" + operationId;
    }

    private static String privateIpFor(String name) {
        int value = Math.floorMod(name.hashCode(), 200) + 20;
        return "10.0.0." + value;
    }

    private static String publicIpFor(String name) {
        int value = Math.floorMod(name.hashCode(), 200) + 20;
        return "203.0.113." + value;
    }

    private static String blueprintName(String blueprintId) {
        return switch (blueprintId) {
            case "ubuntu_24_04" -> "Ubuntu 24.04 LTS";
            case "ubuntu_22_04" -> "Ubuntu 22.04 LTS";
            case "amazon_linux_2023" -> "Amazon Linux 2023";
            case "wordpress" -> "WordPress";
            default -> blueprintId;
        };
    }

    private static String defaultUsername(String blueprintId) {
        return blueprintId != null && blueprintId.startsWith("amazon_linux") ? "ec2-user" : "ubuntu";
    }

    private static String publicKeyBase64(String name) {
        return Base64.getEncoder().encodeToString(("ssh-rsa FLOCI-" + name).getBytes(StandardCharsets.UTF_8));
    }

    private static String privateKeyBase64(String name) {
        return Base64.getEncoder().encodeToString(("-----BEGIN PRIVATE KEY-----\nfloci-" + name
                + "\n-----END PRIVATE KEY-----\n").getBytes(StandardCharsets.UTF_8));
    }
}
