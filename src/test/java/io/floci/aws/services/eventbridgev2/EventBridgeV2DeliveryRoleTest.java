package io.floci.aws.services.eventbridgev2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.services.eventbridgev2.model.SubscriberV2;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class EventBridgeV2DeliveryRoleTest {

    private static final String SUBSCRIBER_ARN = "arn:aws:events:eu-west-1:111122223333:subscriber/s/abc";
    private static final String ROLE_ARN = "arn:aws:iam::111122223333:role/Delivery";
    private static final String QUEUE_ARN = "arn:aws:sqs:eu-west-1:111122223333:target";
    private static final String OPERATION = "sqs:SendMessageBatch";
    private static final String DEAD_LETTER_ARN = "arn:aws:sqs:eu-west-1:111122223333:dead";
    private static final String DEAD_LETTER_ACTION = IamAuthorizedActions.subscriberDelivery().deadLetter();
    private static final ObjectNode REQUEST = JacksonConfig.jsonMapper().createObjectNode()
            .put("QueueUrl", "https://sqs.eu-west-1.amazonaws.com/111122223333/target");

    private EmulatorConfig config;
    private ServiceRoleAuthorizer serviceRoles;
    private RoleResourceAccessAuthorizer roleAccess;
    private EventBridgeV2DeliveryRole role;
    private SubscriberV2 subscriber;

    @BeforeEach
    void setUp() {
        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        serviceRoles = mock(ServiceRoleAuthorizer.class);
        roleAccess = mock(RoleResourceAccessAuthorizer.class);
        role = new EventBridgeV2DeliveryRole(config, serviceRoles, roleAccess);
        ObjectNode invoke = JacksonConfig.jsonMapper().createObjectNode();
        invoke.put("TargetArn", QUEUE_ARN);
        invoke.put("RoleArn", ROLE_ARN);
        subscriber = new SubscriberV2();
        subscriber.setArn(SUBSCRIBER_ARN);
        subscriber.setInvokeConfiguration(invoke);
        when(serviceRoles.refusal(any(), any(), any(), any(), any())).thenReturn(Optional.empty());
        when(roleAccess.requestRefusal(any(), any(), any(), any(), any(), any())).thenReturn(Optional.empty());
    }

    @Test
    void mayCall_enforcementOff_answersTrueAndAsksNeither() {
        when(config.services().iam().enforcementEnabled()).thenReturn(false);

        assertTrue(role.mayCall(subscriber, OPERATION, REQUEST));

        verifyNoInteractions(serviceRoles, roleAccess);
    }

    @Test
    void mayCall_trustRefused_answersFalseAndSkipsTheResourceCheck() {
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        when(serviceRoles.refusal(any(), any(), any(), any(), any())).thenReturn(Optional.of("no trust"));

        assertFalse(role.mayCall(subscriber, OPERATION, REQUEST));

        verifyNoInteractions(roleAccess);
    }

    @Test
    void mayForward_asksWithEachRequestTheEventIsReadAs() {
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        ObjectNode raw = JacksonConfig.jsonMapper().createObjectNode().put("EventBusArn", "bus");
        ObjectNode putEvents = JacksonConfig.jsonMapper().createObjectNode().put("EventBusArn", "bus");
        putEvents.putArray("Entries").addObject().put("Source", "com.shop");
        Map<String, SentRequest> forms = Map.of("events:PutRawEvents", SentRequest.json(raw).sentTo("eventsv2"),
                "events:PutEvents", SentRequest.json(putEvents).sentTo("eventsv2"));
        when(roleAccess.forwardedEventRefusal(ROLE_ARN, "events:PutRawEvents", forms, "aws", "us-east-1",
                "111122223333", null)).thenReturn(Optional.of("no access"));

        assertFalse(role.mayForward(subscriber, "events:PutRawEvents", forms, "us-east-1"));
        assertTrue(role.mayCall(subscriber, "events:PutRawEvents", raw, "us-east-1"));
    }

    @Test
    void mayCall_accessRefused_answersFalse() {
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        when(roleAccess.requestRefusal(any(), any(), any(), any(), any(), any())).thenReturn(Optional.of("no access"));

        assertFalse(role.mayCall(subscriber, OPERATION, REQUEST));
    }

    @Test
    void mayCall_bothAllowed_answersTrueAskingAboutTheRequestInTheSubscribersPartitionRegionAndAccount() {
        when(config.services().iam().enforcementEnabled()).thenReturn(true);

        assertTrue(role.mayCall(subscriber, OPERATION, REQUEST));

        verify(serviceRoles).refusal(ROLE_ARN, "111122223333", "events.amazonaws.com", SUBSCRIBER_ARN, List.of());
        verify(roleAccess).requestRefusal(ROLE_ARN, OPERATION, SentRequest.json(REQUEST), "aws", "eu-west-1",
                "111122223333");
    }

    @Test
    void mayCall_inAnotherRegion_asksAboutTheRequestInThatRegionAndKeepsTheTrustCheck() {
        when(config.services().iam().enforcementEnabled()).thenReturn(true);

        assertTrue(role.mayCall(subscriber, OPERATION, REQUEST, "ap-northeast-1"));

        verify(serviceRoles).refusal(ROLE_ARN, "111122223333", "events.amazonaws.com", SUBSCRIBER_ARN, List.of());
        verify(roleAccess).requestRefusal(ROLE_ARN, OPERATION, SentRequest.json(REQUEST), "aws", "ap-northeast-1",
                "111122223333");
    }

    @Test
    void mayPerform_asksAboutTheActionOnTheResourceInTheSubscribersRegionAfterTheTrustCheck() {
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        when(roleAccess.resourceRefusal(any(), any(), any(), any())).thenReturn(Optional.empty());

        assertTrue(role.mayPerform(subscriber, DEAD_LETTER_ACTION, DEAD_LETTER_ARN));

        verify(serviceRoles).refusal(ROLE_ARN, "111122223333", "events.amazonaws.com", SUBSCRIBER_ARN, List.of());
        verify(roleAccess).resourceRefusal(ROLE_ARN, DEAD_LETTER_ACTION, DEAD_LETTER_ARN, "eu-west-1");
    }

    @Test
    void mayPerform_refusedOrUntrusted_answersFalse() {
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        when(roleAccess.resourceRefusal(any(), any(), any(), any())).thenReturn(Optional.of("no access"));

        assertFalse(role.mayPerform(subscriber, DEAD_LETTER_ACTION, DEAD_LETTER_ARN));

        when(serviceRoles.refusal(any(), any(), any(), any(), any())).thenReturn(Optional.of("no trust"));
        assertFalse(role.mayPerform(subscriber, DEAD_LETTER_ACTION, DEAD_LETTER_ARN));
    }

    @Test
    void mayPerform_enforcementOff_answersTrueAndAsksNeither() {
        when(config.services().iam().enforcementEnabled()).thenReturn(false);

        assertTrue(role.mayPerform(subscriber, DEAD_LETTER_ACTION, DEAD_LETTER_ARN));

        verifyNoInteractions(serviceRoles, roleAccess);
    }
}
