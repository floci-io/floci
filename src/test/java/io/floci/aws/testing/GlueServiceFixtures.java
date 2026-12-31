package io.floci.aws.testing;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.glue.GlueService;
import io.floci.aws.services.glue.schemaregistry.GlueSchemaRegistryService;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.resourcegroupstagging.ResourceGroupsTaggingService;

/**
 * A {@link GlueService} over in-memory storage for account 000000000000 in us-east-1, for unit tests that drive the
 * service directly.
 */
public final class GlueServiceFixtures {

    public static final String ACCOUNT = "000000000000";
    public static final String REGION = "us-east-1";

    private GlueServiceFixtures() {
    }

    /** A Glue service and the collaborators it was built with, for a test that hands those to another class too. */
    public record Wiring(GlueService glue, GlueSchemaRegistryService schemaRegistry, KmsService kms,
                         RegionResolver regions) {
    }

    public static GlueService inMemoryService() {
        return inMemory().glue();
    }

    public static Wiring inMemory() {
        StorageFactory storage = new InMemoryStorageFactory(ACCOUNT);
        RegionResolver regions = new RegionResolver(REGION, ACCOUNT);
        GlueSchemaRegistryService schemaRegistry = new GlueSchemaRegistryService(storage, regions);
        KmsService kms = new KmsService(storage, regions);
        GlueService glue = new GlueService(storage, schemaRegistry, regions,
                new ResourceGroupsTaggingService(storage, regions), kms);
        return new Wiring(glue, schemaRegistry, kms, regions);
    }
}
