package io.floci.aws.services.redshift;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.redshift.model.UsageLimit;
import io.floci.core.storage.InMemoryStorage;
import tools.jackson.core.type.TypeReference;

import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The usage limit service over an in-memory store, with a mocked {@link RedshiftService} in which every
 * cluster exists in {@link #REGION} and a request scope of {@link #ACCOUNT_ID} in that Region.
 */
final class RedshiftUsageLimitFixture {

    static final String ACCOUNT_ID = "123456789012";
    static final String REGION = "us-east-1";

    private final AccountAwareStorageBackend<UsageLimit> store;
    private final RedshiftService redshift;
    private final RegionResolver regionResolver;
    private final RedshiftUsageLimitService service;

    @SuppressWarnings({"unchecked", "rawtypes"})
    RedshiftUsageLimitFixture() {
        store = new AccountAwareStorageBackend<>(new InMemoryStorage<String, UsageLimit>(), null, ACCOUNT_ID);
        StorageFactory storageFactory = mock(StorageFactory.class);
        when(storageFactory.create(eq("redshift"), eq("redshift-usage-limits.json"),
                any(TypeReference.class))).thenReturn((AccountAwareStorageBackend) store);
        redshift = mock(RedshiftService.class);
        when(redshift.clusterRegion(anyString(), anyString())).thenReturn(Optional.of(REGION));
        regionResolver = mock(RegionResolver.class);
        when(regionResolver.getAccountId()).thenReturn(ACCOUNT_ID);
        when(regionResolver.getRegion()).thenReturn(REGION);
        service = new RedshiftUsageLimitService(storageFactory, redshift, regionResolver);
    }

    AccountAwareStorageBackend<UsageLimit> store() {
        return store;
    }

    RedshiftService redshift() {
        return redshift;
    }

    RegionResolver regionResolver() {
        return regionResolver;
    }

    RedshiftUsageLimitService service() {
        return service;
    }
}
