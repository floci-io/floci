package io.floci.aws.services.resourcegroupstagging;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.StorageFactory;

public final class ResourceGroupsTaggingFixtures {
    private ResourceGroupsTaggingFixtures() {}

    public static ResourceGroupsTaggingService usingStorage(StorageFactory storage, RegionResolver regionResolver) {
        ResourceGroupsTaggingService tagging = new ResourceGroupsTaggingService(storage, regionResolver);
        tagging.initializeStorage();
        return tagging;
    }
}
