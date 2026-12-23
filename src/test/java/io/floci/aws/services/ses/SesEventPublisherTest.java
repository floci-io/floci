package io.floci.aws.services.ses;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.eventbridge.EventBridgeService;
import io.floci.aws.services.firehose.FirehoseService;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.ses.SesRecipientEvent.Cause;
import io.floci.aws.services.ses.model.ConfigurationSet;
import io.floci.aws.services.ses.model.EventBridgeDestination;
import io.floci.aws.services.ses.model.EventDestination;
import io.floci.aws.services.ses.model.KinesisFirehoseDestination;
import io.floci.aws.services.ses.model.SnsDestination;
import io.floci.aws.services.sns.SnsService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit tests for {@link SesEventPublisher}'s PutEvents entry construction.
 *
 * <p>The integration suite ({@link SesEventPublishingV2IntegrationTest}) cannot
 * distinguish the with-fix and without-fix shapes of the EventBridge entry, because
 * {@code EventBridgeService.buildEventEnvelope} defensively defaults
 * a missing {@code Resources} entry to an empty {@code ArrayNode} when assembling
 * the delivered envelope. These mock-based tests inspect the entry handed to
 * {@code eventBridgeService.putEvents} directly so we can pin the publisher's
 * contract regardless of downstream defaulting.
 */
@ExtendWith(MockitoExtension.class)
class SesEventPublisherTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String DEFAULT_BUS_ARN =
            "arn:aws:events:us-east-1:000000000000:event-bus/default";
    private static final String ACCOUNT = "111122223333";
    private static final String TOPIC_ARN = "arn:aws:sns:us-east-1:" + ACCOUNT + ":ses-events";
    private static final String CONFIGURATION_SET_ARN =
            "arn:aws:ses:us-east-1:" + ACCOUNT + ":configuration-set/cs-test";
    private static final String DOMAIN_ARN = "arn:aws:ses:us-east-1:" + ACCOUNT + ":identity/example.com";
    private static final String KEY_ARN =
            "arn:aws:kms:us-east-1:" + ACCOUNT + ":key/1234abcd-12ab-34cd-56ef-1234567890ab";
    private static final String STREAM_ARN = "arn:aws:firehose:us-east-1:" + ACCOUNT + ":deliverystream/ses-events";
    private static final String ROLE_ARN = "arn:aws:iam::" + ACCOUNT + ":role/ses-firehose";

    @Mock private SnsService snsService;
    @Mock private FirehoseService firehoseService;
    @Mock private EventBridgeService eventBridgeService;
    @Mock private CloudWatchMetricsService cloudWatchMetricsService;
    @Mock private ServiceCallAuthorizer serviceCallAuthorizer;
    @Mock private KmsService kmsService;
    @Mock private ServiceRoleAuthorizer serviceRoleAuthorizer;
    @Mock private EmulatorConfig config;
    @Mock private S3Service s3Service;
    @Mock private IamConditionContextResolver conditionContext;

    private SesEventPublisher publisher;

    @BeforeEach
    void setUp() {
        publisher = new SesEventPublisher(snsService, firehoseService, eventBridgeService,
                cloudWatchMetricsService,
                new SesServiceAccess(config, snsService, kmsService, s3Service, serviceCallAuthorizer,
                        serviceRoleAuthorizer, conditionContext), MAPPER);
    }

    @Test
    void anSnsEventDestinationPublishesAsSesForItsConfigurationSet() {
        when(serviceCallAuthorizer.authorize("ses", "sns:Publish", TOPIC_ARN, CONFIGURATION_SET_ARN, ACCOUNT))
                .thenReturn(Decision.ALLOW);

        publishSendEvent(configurationSetWithSnsDestination(TOPIC_ARN));

        verify(snsService).publish(eq(TOPIC_ARN), isNull(), anyString(), isNull(), eq("us-east-1"));
    }

    @Test
    void anSnsEventDestinationWhoseTopicRefusesSesGetsNothing() {
        when(serviceCallAuthorizer.authorize("ses", "sns:Publish", TOPIC_ARN, CONFIGURATION_SET_ARN, ACCOUNT))
                .thenReturn(Decision.DENY);

        publishSendEvent(configurationSetWithSnsDestination(TOPIC_ARN));

        verify(snsService, never()).publish(any(), any(), any(), any(), any());
    }

    @Test
    void anSnsEventDestinationWhoseTopicKeyRefusesSesGetsNothing() {
        when(serviceCallAuthorizer.authorize("ses", "sns:Publish", TOPIC_ARN, CONFIGURATION_SET_ARN, ACCOUNT))
                .thenReturn(Decision.ALLOW);
        when(snsService.findTopicKey(TOPIC_ARN)).thenReturn(Optional.of("alias/ses-events"));
        when(kmsService.findKeyArnOfAccount("alias/ses-events", ACCOUNT, "us-east-1")).thenReturn(Optional.of(KEY_ARN));
        when(serviceCallAuthorizer.authorize("ses", "kms:GenerateDataKey", KEY_ARN, CONFIGURATION_SET_ARN, ACCOUNT))
                .thenReturn(Decision.DENY);

        publishSendEvent(configurationSetWithSnsDestination(TOPIC_ARN));

        verify(snsService, never()).publish(any(), any(), any(), any(), any());
    }

    @Test
    void aFirehoseEventDestinationWhoseRoleSesCannotAssumeGetsNothing() {
        when(serviceRoleAuthorizer.refusal(ROLE_ARN, ACCOUNT, "ses.amazonaws.com", CONFIGURATION_SET_ARN, List.of()))
                .thenReturn(Optional.of("The role does not trust ses.amazonaws.com."));

        publishSendEvent(configurationSetWithFirehoseDestination());

        verify(firehoseService, never()).putRecord(any(), any(), any(), any());
    }

    @Test
    void aFirehoseEventDestinationWhoseRoleMayNotPutRecordsGetsNothing() {
        when(serviceRoleAuthorizer.refusal(ROLE_ARN, ACCOUNT, "ses.amazonaws.com", CONFIGURATION_SET_ARN, List.of()))
                .thenReturn(Optional.empty());
        when(serviceRoleAuthorizer.refusal(ROLE_ARN, ACCOUNT, "ses.amazonaws.com", CONFIGURATION_SET_ARN,
                List.of(new ServiceRoleAuthorizer.Permission("firehose:PutRecordBatch", STREAM_ARN))))
                .thenReturn(Optional.of("The role is not authorized."));

        publishSendEvent(configurationSetWithFirehoseDestination());

        verify(firehoseService, never()).putRecord(any(), any(), any(), any());
    }

    @Test
    void aFirehoseEventDestinationWhoseRoleSesMayUseGetsTheEvent() {
        when(serviceRoleAuthorizer.refusal(any(), any(), any(), any(), any())).thenReturn(Optional.empty());

        publishSendEvent(configurationSetWithFirehoseDestination());

        verify(firehoseService).putRecord(eq(ACCOUNT), eq("us-east-1"), eq("ses-events"), any());
    }

    @Test
    void anIdentityNotificationPublishesAsSesForTheIdentityThatNamesTheTopic() {
        when(serviceCallAuthorizer.authorize("ses", "sns:Publish", TOPIC_ARN, DOMAIN_ARN, ACCOUNT))
                .thenReturn(Decision.ALLOW);
        when(snsService.topicExists(TOPIC_ARN, "us-east-1")).thenReturn(true);

        assertTrue(publishBounceNotification());

        verify(snsService).publish(eq(TOPIC_ARN), isNull(), anyString(), isNull(), eq("us-east-1"));
    }

    @Test
    void anIdentityNotificationToATopicThatIsGoneIsNotSentAndSaysSo() {
        when(serviceCallAuthorizer.authorize("ses", "sns:Publish", TOPIC_ARN, DOMAIN_ARN, ACCOUNT))
                .thenReturn(Decision.ALLOW);
        when(snsService.topicExists(TOPIC_ARN, "us-east-1")).thenReturn(false);

        assertFalse(publishBounceNotification());

        verify(snsService, never()).publish(any(), any(), any(), any(), any());
    }

    @Test
    void anIdentityNotificationWhoseTopicRefusesSesIsNotSentAndSaysSo() {
        when(serviceCallAuthorizer.authorize("ses", "sns:Publish", TOPIC_ARN, DOMAIN_ARN, ACCOUNT))
                .thenReturn(Decision.DENY);

        assertFalse(publishBounceNotification());

        verify(snsService, never()).publish(any(), any(), any(), any(), any());
    }

    @Test
    void publishEventBridge_withNullSourceArn_emitsEmptyResourcesArrayNotAbsent() {
        // Regression pin: SesEventPublisher.publishEventBridge must always set the
        // "Resources" key on the PutEvents entry, even when sourceArn is null. Omitting
        // the key causes EventBridgeService.matchesPattern to NPE on
        // `((ArrayNode) entry.get("Resources")).elements()` for any rule with a
        // "resources" pattern filter — the exception is caught and the rule silently
        // turns into a no-match plus log noise. An empty ArrayNode matches AWS's
        // behavior (the resources field is always present, sometimes empty).
        when(eventBridgeService.putEvents(any(), anyString()))
                .thenReturn(new EventBridgeService.PutEventsResult(0, List.of()));

        publisher.publish(configurationSetWithEventBridgeDestination(DEFAULT_BUS_ARN), SesRecipientEvent.of("SEND", Cause.SIMULATOR, List.of()), "msg-1", null, null, "000000000000", "subj", List.of("to@example.com"), null, null, List.of("to@example.com"), null, null, Instant.now(), "us-east-1");

        Map<String, Object> entry = captureSingleEntry();
        assertTrue(entry.containsKey("Resources"),
                "Resources key must be present on the entry even when sourceArn is null");
        Object resources = entry.get("Resources");
        assertInstanceOf(ArrayNode.class, resources,
                "Resources must be an ArrayNode (EventBridgeService.matchesPattern "
                + "casts entry.get(\"Resources\") unconditionally)");
        assertEquals(0, ((ArrayNode) resources).size(),
                "Resources must be an empty array when sourceArn is null, not absent");
    }

    @Test
    void publishEventBridge_withSourceArn_emitsResourcesContainingArn() {
        String arn = "arn:aws:ses:us-east-1:000000000000:identity/sender@example.com";
        when(eventBridgeService.putEvents(any(), anyString()))
                .thenReturn(new EventBridgeService.PutEventsResult(0, List.of()));

        publisher.publish(configurationSetWithEventBridgeDestination(DEFAULT_BUS_ARN), SesRecipientEvent.of("SEND", Cause.SIMULATOR, List.of()), "msg-1", "sender@example.com", arn, "000000000000", "subj", List.of("to@example.com"), null, null, List.of("to@example.com"), null, null, Instant.now(), "us-east-1");

        Map<String, Object> entry = captureSingleEntry();
        Object resources = entry.get("Resources");
        assertNotNull(resources);
        assertInstanceOf(ArrayNode.class, resources);
        ArrayNode arr = (ArrayNode) resources;
        assertEquals(1, arr.size());
        assertEquals(arn, arr.get(0).asString());
    }

    @Test
    void publishEventBridge_failedEntries_doesNotThrow() {
        when(eventBridgeService.putEvents(any(), anyString()))
                .thenReturn(new EventBridgeService.PutEventsResult(1, List.of(Map.of("ErrorCode", "InternalFailure"))));

        // A failed PutEvents entry is logged by the publisher but must not propagate
        // back into the SES send path.
        assertDoesNotThrow(() -> publisher.publish(
                configurationSetWithEventBridgeDestination(DEFAULT_BUS_ARN),
                SesRecipientEvent.of("SEND", Cause.SIMULATOR, List.of()), "msg-2", null, null,
                "000000000000", "subj", List.of("to@example.com"), null, null,
                List.of("to@example.com"), null, null, Instant.now(), "us-east-1"));
        verify(eventBridgeService).putEvents(any(), anyString());
    }

    @Test
    void publishEventBridge_putEventsThrows_doesNotThrow() {
        when(eventBridgeService.putEvents(any(), anyString()))
                .thenThrow(new RuntimeException("event bridge unavailable"));

        // Downstream delivery failures must never fail the email send.
        assertDoesNotThrow(() -> publisher.publish(
                configurationSetWithEventBridgeDestination(DEFAULT_BUS_ARN),
                SesRecipientEvent.of("SEND", Cause.SIMULATOR, List.of()), "msg-3", null, null,
                "000000000000", "subj", List.of("to@example.com"), null, null,
                List.of("to@example.com"), null, null, Instant.now(), "us-east-1"));
        verify(eventBridgeService).putEvents(any(), anyString());
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> captureSingleEntry() {
        ArgumentCaptor<List<Map<String, Object>>> captor =
                ArgumentCaptor.forClass(List.class);
        verify(eventBridgeService).putEvents(captor.capture(), anyString());
        List<Map<String, Object>> entries = captor.getValue();
        assertEquals(1, entries.size(), "publisher must emit exactly one entry per send");
        return entries.get(0);
    }

    private void publishSendEvent(ConfigurationSet configurationSet) {
        publisher.publish(configurationSet, SesRecipientEvent.of("SEND", Cause.SIMULATOR, List.of()), "msg-sns",
                "sender@example.com", "arn:aws:ses:us-east-1:" + ACCOUNT + ":identity/sender@example.com",
                ACCOUNT, "subj", List.of("to@example.com"), null, null, List.of("to@example.com"), null, null,
                Instant.parse("2026-01-01T00:00:00Z"), "us-east-1");
    }

    /** A bounce from {@code sender@example.com}, whose domain names the topic. */
    private boolean publishBounceNotification() {
        return publisher.publishIdentityNotification(TOPIC_ARN, DOMAIN_ARN, false,
                SesRecipientEvent.of("BOUNCE", Cause.SIMULATOR, List.of("bounce@simulator.amazonses.com")),
                "msg-bounce", "sender@example.com", "arn:aws:ses:us-east-1:" + ACCOUNT + ":identity/sender@example.com",
                ACCOUNT, "subj", List.of("bounce@simulator.amazonses.com"), null, null,
                List.of("bounce@simulator.amazonses.com"), null, Instant.parse("2026-01-01T00:00:00Z"), "us-east-1");
    }

    private ConfigurationSet configurationSetWithSnsDestination(String topicArn) {
        SnsDestination snsDestination = new SnsDestination();
        snsDestination.setTopicArn(topicArn);
        EventDestination ed = new EventDestination();
        ed.setName("ed-sns");
        ed.setEnabled(true);
        ed.setMatchingEventTypes(List.of("SEND"));
        ed.setSnsDestination(snsDestination);
        ConfigurationSet cs = new ConfigurationSet("cs-test");
        cs.setEventDestinations(List.of(ed));
        return cs;
    }

    private ConfigurationSet configurationSetWithFirehoseDestination() {
        KinesisFirehoseDestination firehose = new KinesisFirehoseDestination();
        firehose.setIamRoleArn(ROLE_ARN);
        firehose.setDeliveryStreamArn(STREAM_ARN);
        EventDestination ed = new EventDestination();
        ed.setName("ed-firehose");
        ed.setEnabled(true);
        ed.setMatchingEventTypes(List.of("SEND"));
        ed.setKinesisFirehoseDestination(firehose);
        ConfigurationSet cs = new ConfigurationSet("cs-test");
        cs.setEventDestinations(List.of(ed));
        return cs;
    }

    private ConfigurationSet configurationSetWithEventBridgeDestination(String busArn) {
        EventBridgeDestination ebd = new EventBridgeDestination();
        ebd.setEventBusArn(busArn);
        EventDestination ed = new EventDestination();
        ed.setName("ed-eb");
        ed.setEnabled(true);
        ed.setMatchingEventTypes(List.of("SEND"));
        ed.setEventBridgeDestination(ebd);
        ConfigurationSet cs = new ConfigurationSet("cs-test");
        cs.setEventDestinations(List.of(ed));
        return cs;
    }
}
