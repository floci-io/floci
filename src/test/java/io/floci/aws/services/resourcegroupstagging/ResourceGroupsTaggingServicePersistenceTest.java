package io.floci.aws.services.resourcegroupstagging;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.resourcegroupstagging.model.ResourceTagMapping;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.floci.aws.services.resourcegroupstagging.ResourceGroupsTaggingFixtures.usingStorage;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies resource tag mappings survive a restart. Two service instances share the same
 * {@link StorageFactory} backend; the second simulates a process restart reloading from disk.
 */
class ResourceGroupsTaggingServicePersistenceTest {

    private static final String ARN = "arn:aws:s3:us-east-1:000000000000:bucket/persisted-bucket";
    private static final RegionResolver RESOLVER = new RegionResolver("us-east-1", "000000000000");

    @Test
    void tagMappingsSurviveRestart() {
        SharedStorageFactory storage = new SharedStorageFactory();

        ResourceGroupsTaggingService first = usingStorage(storage, RESOLVER);
        first.tagResources(List.of(ARN), Map.of("Team", "platform", "Env", "dev"), "us-east-1");

        ResourceGroupsTaggingService reloaded = usingStorage(storage, RESOLVER);
        List<ResourceTagMapping> resources =
                reloaded.getResources(List.of(), List.of(), List.of(), null, 0, "us-east-1").items();
        assertEquals(1, resources.size());
        assertEquals(ARN, resources.getFirst().getResourceArn());
        assertEquals(Map.of("Team", "platform", "Env", "dev"), resources.getFirst().getTags());
    }

    @Test
    void untaggedKeysDoNotReappearAfterRestart() {
        SharedStorageFactory storage = new SharedStorageFactory();

        ResourceGroupsTaggingService first = usingStorage(storage, RESOLVER);
        first.tagResources(List.of(ARN), Map.of("Team", "platform", "Env", "dev"), "us-east-1");
        first.untagResources(List.of(ARN), List.of("Env"), "us-east-1");

        ResourceGroupsTaggingService reloaded = usingStorage(storage, RESOLVER);
        List<ResourceTagMapping> resources =
                reloaded.getResources(List.of(), List.of(), List.of(), null, 0, "us-east-1").items();
        assertEquals(1, resources.size());
        assertEquals(Map.of("Team", "platform"), resources.getFirst().getTags());
    }

    @Test
    void deletedResourcesDoNotReappearAfterRestart() {
        SharedStorageFactory storage = new SharedStorageFactory();

        ResourceGroupsTaggingService first = usingStorage(storage, RESOLVER);
        first.tagResources(List.of(ARN), Map.of("Team", "platform"), "us-east-1");
        first.deleteResources(List.of(ARN), "us-east-1");

        ResourceGroupsTaggingService reloaded = usingStorage(storage, RESOLVER);
        assertTrue(reloaded.getResources(List.of(), List.of(), List.of(), null, 0, "us-east-1")
                .items().isEmpty());
    }

    private static final class SharedStorageFactory extends StorageFactory {
        private final Map<String, StorageBackend<String, ?>> stores = new HashMap<>();

        private SharedStorageFactory() {
            super(null, null);
        }

        @Override
        @SuppressWarnings("unchecked")
        public <V> AccountAwareStorageBackend<V> create(String serviceName,
                                                    String fileName,
                                                    TypeReference<Map<String, V>> typeReference) {
            return (AccountAwareStorageBackend<V>) stores.computeIfAbsent(fileName, ignored -> AccountAwareStorageBackend.inMemory("000000000000"));
        }
    }
}
