package io.floci.aws.services.resourcegroupstagging;

import io.floci.aws.core.storage.StorageFactory;

public final class ResourceGroupsTaggingFixtures {
    private ResourceGroupsTaggingFixtures() {}

    public static ResourceGroupsTaggingService usingStorage(StorageFactory storage) {
        ResourceGroupsTaggingService tagging = new ResourceGroupsTaggingService(storage);
        tagging.initializeStorage();
        return tagging;
    }
}
