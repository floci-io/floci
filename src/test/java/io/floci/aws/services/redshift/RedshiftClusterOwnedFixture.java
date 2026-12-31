package io.floci.aws.services.redshift;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.core.storage.InMemoryStorage;
import jakarta.enterprise.inject.Instance;
import tools.jackson.core.type.TypeReference;

import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * What a service of cluster-owned records is built on in a plain test: an in-memory store behind a mocked
 * {@link StorageFactory}, a request scope of {@link #ACCOUNT_ID} in {@link #REGION}, and a mocked
 * {@link RedshiftService} in which every cluster exists in that Region.
 */
final class RedshiftClusterOwnedFixture<T> {

    static final String ACCOUNT_ID = "123456789012";
    static final String REGION = "us-east-1";

    private final AccountAwareStorageBackend<T> store;
    private final StorageFactory storageFactory;
    private final RedshiftService redshift;
    private final RegionResolver regionResolver;
    private final Instance<RequestContext> requestContext;

    /** A fixture whose service keeps its records in the Redshift store file {@code storeFileName}. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    RedshiftClusterOwnedFixture(String storeFileName) {
        regionResolver = mock(RegionResolver.class);
        when(regionResolver.getAccountId()).thenReturn(ACCOUNT_ID);
        when(regionResolver.getRegion()).thenReturn(REGION);
        RequestContext context = mock(RequestContext.class);
        when(context.getAccountId()).thenAnswer(call -> regionResolver.getAccountId());
        requestContext = mock(Instance.class);
        when(requestContext.isResolvable()).thenReturn(true);
        when(requestContext.get()).thenReturn(context);
        store = new AccountAwareStorageBackend<>(new InMemoryStorage<String, T>(), requestContext, ACCOUNT_ID);
        storageFactory = mock(StorageFactory.class);
        when(storageFactory.create(eq("redshift"), eq(storeFileName), any(TypeReference.class)))
                .thenReturn((AccountAwareStorageBackend) store);
        redshift = mock(RedshiftService.class);
        when(redshift.clusterRegion(anyString(), anyString())).thenReturn(Optional.of(REGION));
    }

    AccountAwareStorageBackend<T> store() {
        return store;
    }

    Instance<RequestContext> requestContext() {
        return requestContext;
    }

    StorageFactory storageFactory() {
        return storageFactory;
    }

    RedshiftService redshift() {
        return redshift;
    }

    RegionResolver regionResolver() {
        return regionResolver;
    }
}
