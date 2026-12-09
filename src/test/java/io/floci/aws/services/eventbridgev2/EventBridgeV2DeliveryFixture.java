package io.floci.aws.services.eventbridgev2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.eventbridge.EventBridgeService;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.secretsmanager.SecretsManagerService;

import java.time.Clock;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The collaborators the delivery tests share, with a mocked Secrets Manager, KMS and EventBridge. */
final class EventBridgeV2DeliveryFixture {
    static final String REGION = "us-east-1";
    static final String ACCOUNT = "000000000000";
    static final String BASE_URL = "http://floci.test:4566";

    private EventBridgeV2DeliveryFixture() {
    }

    static EmulatorConfig config() {
        EmulatorConfig config = mock(EmulatorConfig.class);
        when(config.baseUrl()).thenReturn(BASE_URL);
        return config;
    }

    static EventBridgeV2DeliveryRole allowingRole() {
        EventBridgeV2DeliveryRole role = mock(EventBridgeV2DeliveryRole.class);
        when(role.mayCall(any(), any(), any())).thenReturn(true);
        return role;
    }

    static EventBridgeV2Service service(EventBridgeV2Delivery delivery, Clock clock) {
        RegionResolver regionResolver = new RegionResolver(REGION, ACCOUNT);
        EventBridgeV2EventSources eventSources = new EventBridgeV2EventSources(
                AccountAwareStorageBackend.inMemory(ACCOUNT), mock(SecretsManagerService.class), regionResolver, clock,
                BASE_URL, mock(TlsCertificateManager.class), mock(EventBridgeService.class), mock(KmsService.class));
        return new EventBridgeV2Service(AccountAwareStorageBackend.inMemory(ACCOUNT),
                AccountAwareStorageBackend.inMemory(ACCOUNT), regionResolver, delivery, eventSources, clock, true);
    }
}
