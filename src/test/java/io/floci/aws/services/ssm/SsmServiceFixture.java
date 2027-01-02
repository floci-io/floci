package io.floci.aws.services.ssm;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.testing.InMemoryStorageFactory;

import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A real {@link SsmService} over in-memory stores, for the unit tests of other services. */
public final class SsmServiceFixture {

    private SsmServiceFixture() {
    }

    /** A service that keeps five versions of a parameter and has no image catalog, secrets or KMS keys. */
    public static SsmService service(InMemoryStorageFactory storageFactory, String region, String accountId) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().ssm().maxParameterHistory()).thenReturn(5);
        return new SsmService(storageFactory, config, new RegionResolver(region, accountId),
                null, null, mock(SsmEventPublisher.class), null);
    }
}
