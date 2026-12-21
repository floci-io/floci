package io.floci.aws.services.eventbridgev2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.eventbridge.EventBridgeService;
import io.floci.aws.services.eventbridgev2.model.RetainedEventV2;
import io.floci.aws.services.eventbridgev2.model.SubscriberV2;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import tools.jackson.databind.JsonNode;

import java.time.Clock;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
        when(role.mayCall(any(), any(), any(), any())).thenReturn(true);
        when(role.mayCallWithRequestKeys(any(), any(), any(), any())).thenReturn(true);
        when(role.mayPerform(any(), any(), any())).thenReturn(true);
        when(role.access(any(), any(), any())).thenReturn(EventBridgeV2DeliveryRole.Access.ALLOWED);
        return role;
    }

    /** The message of the record a delivery the subscriber's role may not make leaves, naming the target. */
    static String accessDeniedMessage(String targetArn) {
        return "EventBridge could not access " + targetArn + ". Check that it exists and that the subscriber's "
                + "delivery role is allowed to access it.";
    }

    /** The dead-letter record of a delivery the role may not make: ACCESS_DENIED, naming the target. */
    static void assertAccessDenied(JsonNode record, SubscriberV2 subscriber, String targetArn) {
        assertEquals("ACCESS_DENIED", record.path("errorCode").asString());
        assertEquals(accessDeniedMessage(targetArn), record.path("errorMessage").asString());
        assertEquals(targetArn, record.path("targetArn").asString());
        assertEquals(subscriber.getArn(), record.path("subscriberArn").asString());
        String requestId = record.at("/failedMessages/0/targetRequestId").asString();
        assertEquals(requestId, UUID.fromString(requestId).toString());
    }

    static EventBridgeV2Service service(EventBridgeV2Delivery delivery, Clock clock) {
        return service(delivery, clock, AccountAwareStorageBackend.inMemory(ACCOUNT));
    }

    static EventBridgeV2Service service(EventBridgeV2Delivery delivery, Clock clock,
            AccountAwareStorageBackend<RetainedEventV2> retained) {
        return service(delivery, clock, AccountAwareStorageBackend.inMemory(ACCOUNT), retained);
    }

    static EventBridgeV2Service service(EventBridgeV2Delivery delivery, Clock clock,
            AccountAwareStorageBackend<SubscriberV2> subscribers, AccountAwareStorageBackend<RetainedEventV2> retained) {
        RegionResolver regionResolver = new RegionResolver(REGION, ACCOUNT);
        EventBridgeV2EventSources eventSources = new EventBridgeV2EventSources(
                AccountAwareStorageBackend.inMemory(ACCOUNT), mock(SecretsManagerService.class), regionResolver, clock,
                BASE_URL, mock(TlsCertificateManager.class), mock(EventBridgeService.class), mock(KmsService.class));
        return new EventBridgeV2Service(AccountAwareStorageBackend.inMemory(ACCOUNT), subscribers, retained,
                regionResolver, delivery, eventSources, clock, true);
    }
}
