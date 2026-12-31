package io.floci.aws.services.redshift;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.redshift.model.UsageLimit;

/**
 * The usage limit service over an in-memory store, with a mocked {@link RedshiftService} in which every
 * cluster exists in {@link #REGION} and a request scope of {@link #ACCOUNT_ID} in that Region.
 */
final class RedshiftUsageLimitFixture {

    static final String ACCOUNT_ID = RedshiftClusterOwnedFixture.ACCOUNT_ID;
    static final String REGION = RedshiftClusterOwnedFixture.REGION;

    private final RedshiftClusterOwnedFixture<UsageLimit> records =
            new RedshiftClusterOwnedFixture<>("redshift-usage-limits.json");
    private final RedshiftUsageLimitService service = new RedshiftUsageLimitService(records.storageFactory(),
            records.redshift(), records.regionResolver());

    AccountAwareStorageBackend<UsageLimit> store() {
        return records.store();
    }

    RedshiftService redshift() {
        return records.redshift();
    }

    RegionResolver regionResolver() {
        return records.regionResolver();
    }

    RedshiftUsageLimitService service() {
        return service;
    }
}
