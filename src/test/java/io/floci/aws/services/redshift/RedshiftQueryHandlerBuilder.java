package io.floci.aws.services.redshift;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;

import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;

/**
 * Builds a {@link RedshiftQueryHandler} for a test through the constructor CDI injects. A collaborator the
 * test does not give is a mock, except the credential broker: that one is a real
 * {@link RedshiftCredentialBroker}, so the handler answers with generated credentials unless the test gives
 * its own broker. A test names only the collaborators its actions reach, and a collaborator added to the
 * handler later is added here once.
 */
final class RedshiftQueryHandlerBuilder {

    private RedshiftService service = mock(RedshiftService.class);
    private RedshiftCredentialBroker credentialBroker = new RedshiftCredentialBroker();
    private EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private RedshiftIamDbUserResolver iamDbUserResolver = mock(RedshiftIamDbUserResolver.class);
    private RegionResolver regionResolver = mock(RegionResolver.class);
    private RedshiftDynamoDbZeroEtlConsumer zeroEtlConsumer = mock(RedshiftDynamoDbZeroEtlConsumer.class);
    private RedshiftScheduledActionService scheduledActions = mock(RedshiftScheduledActionService.class);
    private RedshiftTableRestoreService tableRestores = mock(RedshiftTableRestoreService.class);
    private RedshiftUsageLimitService usageLimits = mock(RedshiftUsageLimitService.class);
    private RedshiftEndpointAccessService endpointAccess = mock(RedshiftEndpointAccessService.class);

    RedshiftQueryHandlerBuilder service(RedshiftService service) {
        this.service = service;
        return this;
    }

    RedshiftQueryHandlerBuilder credentialBroker(RedshiftCredentialBroker credentialBroker) {
        this.credentialBroker = credentialBroker;
        return this;
    }

    RedshiftQueryHandlerBuilder config(EmulatorConfig config) {
        this.config = config;
        return this;
    }

    RedshiftQueryHandlerBuilder iamDbUserResolver(RedshiftIamDbUserResolver iamDbUserResolver) {
        this.iamDbUserResolver = iamDbUserResolver;
        return this;
    }

    RedshiftQueryHandlerBuilder regionResolver(RegionResolver regionResolver) {
        this.regionResolver = regionResolver;
        return this;
    }

    RedshiftQueryHandlerBuilder zeroEtlConsumer(RedshiftDynamoDbZeroEtlConsumer zeroEtlConsumer) {
        this.zeroEtlConsumer = zeroEtlConsumer;
        return this;
    }

    RedshiftQueryHandlerBuilder scheduledActions(RedshiftScheduledActionService scheduledActions) {
        this.scheduledActions = scheduledActions;
        return this;
    }

    RedshiftQueryHandlerBuilder tableRestores(RedshiftTableRestoreService tableRestores) {
        this.tableRestores = tableRestores;
        return this;
    }

    RedshiftQueryHandlerBuilder usageLimits(RedshiftUsageLimitService usageLimits) {
        this.usageLimits = usageLimits;
        return this;
    }

    RedshiftQueryHandlerBuilder endpointAccess(RedshiftEndpointAccessService endpointAccess) {
        this.endpointAccess = endpointAccess;
        return this;
    }

    RedshiftQueryHandler build() {
        return new RedshiftQueryHandler(service, credentialBroker, config, iamDbUserResolver, regionResolver,
                zeroEtlConsumer, mock(RedshiftResourcePolicies.class), scheduledActions, tableRestores, usageLimits,
                endpointAccess);
    }
}
