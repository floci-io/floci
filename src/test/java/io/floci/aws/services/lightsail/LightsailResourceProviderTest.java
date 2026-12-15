package io.floci.aws.services.lightsail;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.resource.ExplorerResource;
import io.floci.aws.core.resource.SupportedResourceType;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static io.floci.aws.testing.TestPatterns.UUID_PATTERN;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LightsailResourceProviderTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    /** The ARN of a resource in the Region and account, carrying the id Lightsail mints for it, as AWS's do. */
    private static final Pattern MINTED = Pattern.compile("arn:aws:lightsail:" + REGION + ":" + ACCOUNT
            + ":(Instance|Disk|StaticIp|KeyPair)/" + UUID_PATTERN);

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private LightsailService service;

    @BeforeEach
    void setUp() {
        StorageFactory storageFactory = new StorageFactory(null, null) {
            @Override
            public synchronized <V> AccountAwareStorageBackend<V> create(String serviceName, String fileName,
                    TypeReference<Map<String, V>> typeReference) {
                return AccountAwareStorageBackend.inMemory(ACCOUNT);
            }
        };
        service = new LightsailService(storageFactory, mapper, new RegionResolver(REGION, ACCOUNT));
    }

    @Nested
    class GetResources {

        @Test
        void emptyWhenNothingStored() {
            assertTrue(service.getResources().isEmpty());
        }

        @Test
        void surfacesInstanceWithArnTypeRegionAccountAndTags() {
            ObjectNode request = mapper.createObjectNode()
                    .put("availabilityZone", REGION + "a")
                    .put("blueprintId", "ubuntu_22_04")
                    .put("bundleId", "nano_3_0");
            request.set("instanceNames", mapper.createArrayNode().add("web"));
            request.set("tags", mapper.createArrayNode()
                    .add(mapper.createObjectNode().put("key", "env").put("value", "prod")));
            service.createInstances(REGION, request);

            ExplorerResource instance = only(service.getResources(), "lightsail:Instance");
            assertTrue(MINTED.matcher(instance.arn()).matches(), instance.arn());
            assertTrue(instance.arn().contains(":Instance/"), instance.arn());
            assertEquals("lightsail", instance.service());
            assertEquals(REGION, instance.region());
            assertEquals(ACCOUNT, instance.owningAccountId());
            assertEquals(Map.of("env", "prod"), instance.tags());
        }

        @Test
        void surfacesDiskInstanceStaticIpAndKeyPairTypes() {
            service.createInstances(REGION, mapper.createObjectNode()
                    .put("availabilityZone", REGION + "a")
                    .put("blueprintId", "ubuntu_22_04")
                    .put("bundleId", "nano_3_0")
                    .set("instanceNames", mapper.createArrayNode().add("web")));
            service.createDisk(REGION, mapper.createObjectNode()
                    .put("diskName", "data")
                    .put("availabilityZone", REGION + "a")
                    .put("sizeInGb", 32));
            service.allocateStaticIp(REGION, "ip1");
            service.createKeyPair(REGION, mapper.createObjectNode().put("keyPairName", "kp1"));

            Set<String> types = service.getResources().stream()
                    .map(ExplorerResource::resourceType)
                    .collect(Collectors.toSet());
            assertEquals(Set.of("lightsail:Instance", "lightsail:Disk",
                    "lightsail:StaticIp", "lightsail:KeyPair"), types);
            for (ExplorerResource resource : service.getResources()) {
                assertTrue(MINTED.matcher(resource.arn()).matches(), resource.arn());
                assertTrue(resource.arn().contains(":" + resource.resourceType().substring("lightsail:".length())
                        + "/"), resource.arn());
            }
        }

        @Test
        void resourceWithoutTagsYieldsEmptyMapNotNull() {
            service.allocateStaticIp(REGION, "ip1");
            ExplorerResource ip = only(service.getResources(), "lightsail:StaticIp");
            assertEquals(Map.of(), ip.tags());
        }
    }

    @Nested
    class Arns {

        /**
         * A resource's ARN carries an id Lightsail mints rather than its name, as AWS's do, so an instance made again
         * under a name a deleted one had gets an ARN of its own; a tag call naming that ARN finds the instance by it.
         */
        @Test
        void carryAnIdLightsailMintsWhichATagCallFindsTheResourceBy() {
            String first = instanceArn("web");
            service.deleteInstance(REGION, "web");
            String second = instanceArn("web");
            assertNotEquals(first, second);

            ObjectNode tag = mapper.createObjectNode().put("resourceArn", second);
            tag.set("tags", mapper.createArrayNode()
                    .add(mapper.createObjectNode().put("key", "team").put("value", "data")));
            service.tagResource(REGION, tag);
            assertEquals(Map.of("team", "data"), only(service.getResources(), "lightsail:Instance").tags());
        }

        /** The ARN GetInstance answers for an instance made under the name. */
        private String instanceArn(String name) {
            service.createInstances(REGION, mapper.createObjectNode()
                    .put("availabilityZone", REGION + "a")
                    .put("blueprintId", "ubuntu_22_04")
                    .put("bundleId", "nano_3_0")
                    .set("instanceNames", mapper.createArrayNode().add(name)));
            return JsonNodes.asText(service.getInstance(REGION, name).path("instance").path("arn"));
        }
    }

    @Nested
    class GetSupportedResourceTypes {

        @Test
        void advertisesFourLightsailTypesAllUnderLightsailService() {
            Set<SupportedResourceType> types = service.getSupportedResourceTypes();
            assertEquals(Set.of("lightsail:Instance", "lightsail:Disk",
                            "lightsail:StaticIp", "lightsail:KeyPair"),
                    types.stream().map(SupportedResourceType::resourceType).collect(Collectors.toSet()));
            assertTrue(types.stream().allMatch(t -> t.service().equals("lightsail")));
        }
    }

    private static ExplorerResource only(List<ExplorerResource> resources, String resourceType) {
        return resources.stream()
                .filter(r -> r.resourceType().equals(resourceType))
                .reduce((a, b) -> { throw new AssertionError("expected exactly one " + resourceType); })
                .orElseThrow(() -> new AssertionError("no " + resourceType + " resource"));
    }
}
