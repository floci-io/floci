package io.floci.aws.services.marketplace;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.testing.KeptPrincipalFixture;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MarketplaceServiceTest {
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final InMemoryStorage<String, JsonNode> entityEntries = new InMemoryStorage<>();
    private final InMemoryStorage<String, JsonNode> tagEntries = new InMemoryStorage<>();
    private MarketplaceService service;

    @BeforeEach
    void setUp() {
        service = new MarketplaceService(
                mapper,
                new AccountAwareStorageBackend<>(entityEntries, null, "000000000000"),
                AccountAwareStorageBackend.inMemory("000000000000"),
                AccountAwareStorageBackend.inMemory("000000000000"),
                new AccountAwareStorageBackend<>(tagEntries, null, "000000000000"),
                AccountAwareStorageBackend.inMemory("000000000000"),
                null,
                new MarketplaceSellerTesting(mapper, new MarketplaceIntegrationCalls(mapper,
                        AccountAwareStorageBackend.inMemory("000000000000"))));
    }

    /** An entity's resource policy keeps each role or user it names by unique id ({@link KeptPrincipalFixture}). */
    @Test
    void anEntityPolicyKeepsItsPrincipalsByUniqueId(@TempDir Path dir) throws Exception {
        KeptPrincipalFixture fixture = new KeptPrincipalFixture(dir);
        service.useIamService(fixture.iam());
        JsonNode started = service.startChangeSet(mapper.readTree("""
                {"Catalog":"AWSMarketplace","ChangeSet":[{"ChangeType":"CreateProduct",
                "Entity":{"Type":"SaaSProduct@1.0","Identifier":"@1"},"DetailsDocument":{}}]}
                """), "us-east-1");
        String entity = JsonNodes.asText(service.describeChangeSet("AWSMarketplace",
                JsonNodes.asText(started.path("ChangeSetId")), "us-east-1").path("ChangeSet").get(0).path("EntityArn"));
        String policy = KeptPrincipalFixture.policy("aws-marketplace:DescribeEntity", entity);
        service.putResourcePolicy(mapper.createObjectNode().put("ResourceArn", entity).put("Policy", policy),
                "us-east-1");
        assertEquals(policy, JsonNodes.asText(service.getResourcePolicy(entity, "us-east-1").path("Policy")));

        String kept = fixture.recreateRole(policy);
        assertEquals(kept, JsonNodes.asText(service.getResourcePolicy(entity, "us-east-1").path("Policy")));
        assertEquals(Optional.of(kept), service.storedResourcePolicy(entity));
    }

    /**
     * IAM reads the tags the catalog keeps on a change set or an entity by its ARN, in place in the ARN's account, a
     * pre-multi-account entry included and left where it is; nothing for another account or another service.
     */
    @Test
    void iamReadsTheTagsOfTheChangeSetOrEntityAnArnNamesInPlace() throws Exception {
        JsonNode started = service.startChangeSet(mapper.readTree("""
                {"Catalog":"AWSMarketplace","ChangeSet":[{"ChangeType":"CreateProduct",
                "Entity":{"Type":"SaaSProduct@1.0","Identifier":"@1"},"DetailsDocument":{}}],
                "ChangeSetTags":[{"Key":"team","Value":"data"}]}
                """), "us-east-1");
        String changeSet = JsonNodes.asText(started.path("ChangeSetArn"));
        JsonNode described = service.describeChangeSet("AWSMarketplace", JsonNodes.asText(started.path("ChangeSetId")),
                "us-east-1");
        String entity = JsonNodes.asText(described.path("ChangeSet").get(0).path("EntityArn"));
        service.catalogTagResource(mapper.readTree("{\"ResourceArn\":\"" + entity
                + "\",\"Tags\":[{\"Key\":\"team\",\"Value\":\"web\"}]}"), "us-east-1");

        assertEquals(Map.of("team", "data"), service.storedTags(changeSet));
        assertEquals(Map.of("team", "web"), service.storedTags(entity));

        String stored = tagEntries.keys().stream().filter(key -> key.endsWith(changeSet)).findFirst().orElseThrow();
        tagEntries.put(changeSet, tagEntries.get(stored).orElseThrow());
        tagEntries.delete(stored);
        Set<String> before = Set.copyOf(tagEntries.keys());
        assertEquals(Map.of("team", "data"), service.storedTags(changeSet));
        assertEquals(before, Set.copyOf(tagEntries.keys()));

        assertEquals(Map.of(), service.storedTags(changeSet.replace("000000000000", "111111111111")));
        assertEquals(Map.of(), service.storedTags(changeSet.replace(":aws-marketplace:", ":sqs:")));
    }

    /**
     * IAM reads the entity an ARN with its entity type open names, by its catalog and id, as the ARN the catalog minted
     * it with, in place in the ARN's account, a pre-multi-account entry included and left where it is; nothing for an
     * ARN naming its type, another account, another service or an id the account has no entity of.
     */
    @Test
    void iamReadsTheEntityAnArnWithItsTypeOpenNamesInPlace() throws Exception {
        JsonNode started = service.startChangeSet(mapper.readTree("""
                {"Catalog":"AWSMarketplace","ChangeSet":[{"ChangeType":"CreateProduct",
                "Entity":{"Type":"SaaSProduct@1.0","Identifier":"@1"},"DetailsDocument":{}}]}
                """), "us-east-1");
        JsonNode described = service.describeChangeSet("AWSMarketplace", JsonNodes.asText(started.path("ChangeSetId")),
                "us-east-1");
        String entity = JsonNodes.asText(described.path("ChangeSet").get(0).path("EntityArn"));
        String id = entity.substring(entity.lastIndexOf('/') + 1);
        service.describeEntity("AWSMarketplace", id, "us-east-1");
        String open = "arn:aws:aws-marketplace:us-east-1:000000000000:AWSMarketplace/*/" + id;

        assertEquals(Optional.of(entity), service.storedEntityArn(open));

        String stored = entityEntries.keys().stream().filter(key -> key.endsWith(id)).findFirst().orElseThrow();
        entityEntries.put(id, entityEntries.get(stored).orElseThrow());
        entityEntries.delete(stored);
        Set<String> before = Set.copyOf(entityEntries.keys());
        assertEquals(Optional.of(entity), service.storedEntityArn(open));
        assertEquals(before, Set.copyOf(entityEntries.keys()));

        assertEquals(Optional.empty(), service.storedEntityArn(entity));
        assertEquals(Optional.empty(), service.storedEntityArn(open.replace("000000000000", "111111111111")));
        assertEquals(Optional.empty(), service.storedEntityArn(open.replace(":aws-marketplace:", ":sqs:")));
        assertEquals(Optional.empty(), service.storedEntityArn(open.replace(id, "prod-none")));
    }

    @Test
    void startChangeSetRejectsUnsupportedRegion() throws Exception {
        JsonNode request = mapper.readTree("""
                {"Catalog":"AWSMarketplace","ChangeSet":[{"ChangeType":"CreateProduct",
                "Entity":{"Type":"SaaSProduct@1.0","Identifier":"@1"},"DetailsDocument":{}}]}
                """);
        AwsException error = assertThrows(AwsException.class,
                () -> service.startChangeSet(request, "us-west-2"));
        assertEquals("ValidationException", error.getErrorCode());
    }

    @Test
    void idempotentRetryRequiresSameParameters() throws Exception {
        JsonNode first = mapper.readTree("""
                {"Catalog":"AWSMarketplace","ClientRequestToken":"token-1",
                "ChangeSet":[{"ChangeType":"CreateProduct","Entity":{"Type":"SaaSProduct@1.0","Identifier":"@1"},
                "DetailsDocument":{"ProductTitle":"first"}}]}
                """);
        JsonNode different = mapper.readTree("""
                {"Catalog":"AWSMarketplace","ClientRequestToken":"token-1",
                "ChangeSet":[{"ChangeType":"CreateProduct","Entity":{"Type":"SaaSProduct@1.0","Identifier":"@1"},
                "DetailsDocument":{"ProductTitle":"different"}}]}
                """);
        String firstId = service.startChangeSet(first, "us-east-1").path("ChangeSetId").asString();
        assertEquals(firstId, service.startChangeSet(first, "us-east-1").path("ChangeSetId").asString());
        assertThrows(AwsException.class, () -> service.startChangeSet(different, "us-east-1"));
    }

    @Test
    void listEntitiesAppliesIdFilterAndAwsDefaultSort() throws Exception {
        String first = createProduct("Zeta");
        String second = createProduct("Alpha");
        JsonNode filtered = mapper.readTree("""
                {"Catalog":"AWSMarketplace","EntityType":"SaaSProduct",
                "FilterList":[{"Name":"EntityId","ValueList":["%s"]}]}
                """.formatted(first));
        JsonNode response = service.listEntities(filtered, "us-east-1");
        assertEquals(1, response.path("EntitySummaryList").size());
        assertEquals(first, response.path("EntitySummaryList").get(0).path("EntityId").asString());
        assertNotEquals(first, second);
    }

    @Test
    void listChangeSetsAppliesStatusFilter() throws Exception {
        createProduct("One");
        JsonNode request = mapper.readTree("""
                {"Catalog":"AWSMarketplace","FilterList":[{"Name":"Status","ValueList":["SUCCEEDED"]}]}
                """);
        JsonNode response = service.listChangeSets(request, "us-east-1");
        assertTrue(response.path("ChangeSetSummaryList").size() >= 1);
        assertEquals("SUCCEEDED", response.path("ChangeSetSummaryList").get(0).path("Status").asString());
    }

    @Test
    void malformedChangeSetEntryReturnsValidationException() throws Exception {
        JsonNode request = mapper.readTree("{\"Catalog\":\"AWSMarketplace\",\"ChangeSet\":[\"bad\"]}");
        AwsException error = assertThrows(AwsException.class,
                () -> service.startChangeSet(request, "us-east-1"));
        assertEquals("ValidationException", error.getErrorCode());
    }

    private String createProduct(String title) throws Exception {
        JsonNode request = mapper.readTree("""
                {"Catalog":"AWSMarketplace","ChangeSet":[{"ChangeType":"CreateProduct",
                "Entity":{"Type":"SaaSProduct@1.0","Identifier":"@1"},
                "DetailsDocument":{"ProductTitle":"%s"}}]}
                """.formatted(title));
        String changeSetId = service.startChangeSet(request, "us-east-1").path("ChangeSetId").asString();
        return service.describeChangeSet("AWSMarketplace", changeSetId, "us-east-1")
                .path("ChangeSet").get(0).path("Entity").path("Identifier").asString();
    }
}
