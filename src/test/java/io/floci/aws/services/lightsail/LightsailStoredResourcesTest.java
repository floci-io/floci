package io.floci.aws.services.lightsail;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.core.storage.StorageFactory;
import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What IAM reads of Lightsail: the resource a request names by its name, and the tags of the one an ARN names. */
class LightsailStoredResourcesTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String FOREIGN = "111111111111";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final InMemoryStorage<String, ObjectNode> stored = new InMemoryStorage<>();
    private final AccountAwareStorageBackend<ObjectNode> resources =
            new AccountAwareStorageBackend<>(stored, null, ACCOUNT);
    private final LightsailService service = service();

    /**
     * IAM finds the caller's instance, key pair or static IP by the name a request gives, in the request's Region, as
     * the ARN Lightsail stores for it; another Region, type, name or a type Floci keeps none of finds none. The tags
     * Lightsail keeps on the resource an ARN names are read in the account the ARN names; another Region, type,
     * service, id or no ARN answers none.
     */
    @Test
    void iamFindsTheResourceANameNamesAndReadsTheTagsOfTheOneItsArnNames() {
        service.createInstances(REGION, instance("web", "data"));
        service.createKeyPair(REGION, mapper.createObjectNode().put("keyPairName", "deployer")
                .set("tags", team("ops")));
        service.allocateStaticIp(REGION, "ip1");

        String instance = service.findArn(REGION, "Instance", "web").orElseThrow();
        assertEquals(JsonNodes.asText(service.getInstance(REGION, "web").path("instance").path("arn")), instance);
        String keyPair = service.findArn(REGION, "KeyPair", "deployer").orElseThrow();
        assertTrue(keyPair.contains(":KeyPair/"), keyPair);
        assertTrue(service.findArn(REGION, "StaticIp", "ip1").orElseThrow().contains(":StaticIp/"));
        assertEquals(Optional.empty(), service.findArn("us-west-2", "Instance", "web"));
        assertEquals(Optional.empty(), service.findArn(REGION, "Disk", "web"));
        assertEquals(Optional.empty(), service.findArn(REGION, "Instance", "other"));
        assertEquals(Optional.empty(), service.findArn(REGION, "Bucket", "web"));

        assertEquals(Map.of("team", "data"), service.storedTags(instance));
        assertEquals(Map.of("team", "ops"), service.storedTags(keyPair));

        String foreign = instance.replace(ACCOUNT, FOREIGN);
        assertEquals(Map.of(), service.storedTags(foreign));
        ObjectNode held = mapper.createObjectNode().put("name", "web").put("arn", foreign)
                .put("resourceType", "Instance");
        held.set("tags", team("partner"));
        resources.putForAccount(FOREIGN, REGION + ":Instance:web", held);
        assertEquals(Map.of("team", "partner"), service.storedTags(foreign));
        assertEquals(Map.of("team", "data"), service.storedTags(instance));

        assertEquals(Map.of(), service.storedTags(instance.replace(REGION, "us-west-2")));
        assertEquals(Map.of(), service.storedTags(instance.replace(":Instance/", ":Disk/")));
        assertEquals(Map.of(), service.storedTags(instance.replace(":lightsail:", ":ec2:")));
        assertEquals(Map.of(), service.storedTags(
                instance.substring(0, instance.lastIndexOf('/') + 1) + "00000000-0000-0000-0000-000000000000"));
        assertEquals(Map.of(), service.storedTags("Instance/web"));
    }

    /**
     * An instance stored before accounts, under its key alone, is the default account's: IAM finds it by its name and
     * reads its tags by its ARN, leaving it where it is, and another account finds neither.
     */
    @Test
    void iamReadsAResourceStoredBeforeAccountsWithoutMovingIt() {
        String arn = "arn:aws:lightsail:" + REGION + ":" + ACCOUNT + ":Instance/old";
        ObjectNode held = mapper.createObjectNode().put("name", "old").put("arn", arn).put("resourceType", "Instance");
        held.set("tags", team("legacy"));
        stored.put(REGION + ":Instance:old", held);
        Set<String> before = stored.keys();

        assertEquals(Optional.of(arn), service.findArn(REGION, "Instance", "old"));
        assertEquals(Map.of("team", "legacy"), service.storedTags(arn));
        assertEquals(Map.of(), service.storedTags(arn.replace(ACCOUNT, FOREIGN)));
        assertEquals(before, stored.keys());
    }

    /** CreateInstances' request: one instance of the name, tagged with the team. */
    private ObjectNode instance(String name, String team) {
        ObjectNode request = mapper.createObjectNode()
                .put("availabilityZone", REGION + "a")
                .put("blueprintId", "ubuntu_22_04")
                .put("bundleId", "nano_3_0");
        request.set("instanceNames", mapper.createArrayNode().add(name));
        request.set("tags", team(team));
        return request;
    }

    /** A tag list giving the team. */
    private ArrayNode team(String team) {
        return mapper.createArrayNode().add(mapper.createObjectNode().put("key", "team").put("value", team));
    }

    private LightsailService service() {
        StorageFactory storageFactory = new StorageFactory(null, null) {
            @Override
            @SuppressWarnings("unchecked")
            public synchronized <V> AccountAwareStorageBackend<V> create(String serviceName, String fileName,
                    TypeReference<Map<String, V>> typeReference) {
                return "lightsail-resources.json".equals(fileName)
                        ? (AccountAwareStorageBackend<V>) resources : AccountAwareStorageBackend.inMemory(ACCOUNT);
            }
        };
        return new LightsailService(storageFactory, mapper, new RegionResolver(REGION, ACCOUNT));
    }
}
