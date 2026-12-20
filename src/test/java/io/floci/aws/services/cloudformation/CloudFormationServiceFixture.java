package io.floci.aws.services.cloudformation;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cloudformation.provisioners.CfnDynamicReferences;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.ssm.SsmService;
import io.floci.aws.testing.InMemoryStorageFactory;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;

import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A real {@link CloudFormationService} over in-memory storage, shared by the tests that need one. */
public final class CloudFormationServiceFixture {

    private static final String ACCOUNT = "000000000000";

    private CloudFormationServiceFixture() {
    }

    public static CloudFormationService create(CfnResourceDispatcher dispatcher) {
        return create(dispatcher, mock(S3Service.class), Clock.systemUTC(), new InMemoryStorageFactory(ACCOUNT));
    }

    public static CloudFormationService create(CfnResourceDispatcher dispatcher, S3Service s3Service, Clock clock,
            StorageFactory storageFactory) {
        return create(dispatcher, s3Service, clock, storageFactory, null);
    }

    static CloudFormationService create(CfnResourceDispatcher dispatcher, S3Service s3Service, Clock clock,
            StorageFactory storageFactory, CloudFormationEventPublisher eventPublisher) {
        ObjectMapper objectMapper = JacksonConfig.jsonMapper();
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.defaultAccountId()).thenReturn(ACCOUNT);
        RegionResolver regionResolver = mock(RegionResolver.class);
        when(regionResolver.getAccountId()).thenReturn(ACCOUNT);
        return new CloudFormationService(dispatcher, s3Service, mock(SsmService.class),
                mock(GetStackOutputRoleAuthorizer.class), new CfnDynamicReferences(null, null, objectMapper),
                objectMapper, config, regionResolver, clock, storageFactory, eventPublisher,
                new WaitConditionSignals());
    }
}
