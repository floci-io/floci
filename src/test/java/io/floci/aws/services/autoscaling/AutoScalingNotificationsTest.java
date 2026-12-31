package io.floci.aws.services.autoscaling;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.autoscaling.AutoScalingNotifications.Type;
import io.floci.aws.services.autoscaling.model.AutoScalingGroup;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.elb.ElbClassicService;
import io.floci.aws.services.elbv2.ElbV2Service;
import io.floci.aws.services.sns.SnsService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static io.floci.aws.services.autoscaling.AutoScalingGroupFixtures.GROUP;
import static io.floci.aws.services.autoscaling.AutoScalingGroupFixtures.IN_SERVICE;
import static io.floci.aws.services.autoscaling.AutoScalingGroupFixtures.REGION;
import static io.floci.aws.services.autoscaling.AutoScalingGroupFixtures.ordinaryGroup;
import static io.floci.aws.services.autoscaling.AutoScalingGroupFixtures.reportRunningExcept;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Which topics a group tells of its launches and terminations, and what it tells them. */
class AutoScalingNotificationsTest {

    private static final int WAIT_MILLIS = 10_000;
    private static final String TOPIC = "arn:aws:sns:us-east-1:000000000000:scaling";
    private static final String OTHER_TOPIC = "arn:aws:sns:us-east-1:000000000000:other";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final ElbV2Service targets = mock(ElbV2Service.class);
    private final AutoScalingService service =
            AutoScalingGroupFixtures.service(targets, mock(ElbClassicService.class));
    private final Ec2Service ec2 = service.ec2Service;
    private final SnsService sns = mock(SnsService.class);
    private final AutoScalingTopicAccess access = mock(AutoScalingTopicAccess.class);
    private final AutoScalingNotifications notifications =
            new AutoScalingNotifications(service, ec2, sns, access, mapper);
    private final AutoScalingReconciler reconciler =
            new AutoScalingReconciler(service, ec2, targets, null, null, notifications);
    private final AutoScalingGroup group = ordinaryGroup(service);

    @BeforeEach
    void runTheGroup() {
        group.setAutoScalingGroupArn("arn:aws:autoscaling:us-east-1:000000000000:autoScalingGroup:"
                + "11111111-2222-3333-4444-555555555555:autoScalingGroupName/" + GROUP);
        group.setDesiredCapacity(1);
        reportRunningExcept(ec2, Set.of());
        when(sns.topicExists(anyString(), eq(REGION))).thenReturn(true);
        when(access.mayPublish(any(), anyString())).thenReturn(true);
    }

    @AfterEach
    void stopSending() {
        notifications.stop();
    }

    @Test
    void aPutReplacesTheTypesOfItsOwnTopicOnly() {
        notifications.put(REGION, GROUP, TOPIC, List.of(Type.LAUNCH.event(), Type.TERMINATE.event()));
        notifications.put(REGION, GROUP, OTHER_TOPIC, List.of(Type.LAUNCH.event()));

        notifications.put(REGION, GROUP, TOPIC, List.of(Type.LAUNCH_ERROR.event(), Type.LAUNCH_ERROR.event()));

        assertEquals(Map.of(TOPIC, List.of(Type.LAUNCH_ERROR.event()), OTHER_TOPIC, List.of(Type.LAUNCH.event())),
                group.getNotificationTypesByTopic());
    }

    @Test
    void aRefusedPutChangesNothing() {
        String missing = "arn:aws:sns:us-east-1:000000000000:missing";
        // Stubbed before the first put, whose test message goes to the same mock on a thread of its own.
        when(sns.topicExists(missing, REGION)).thenReturn(false);
        notifications.put(REGION, GROUP, TOPIC, List.of(Type.LAUNCH.event()));

        assertEquals("\"autoscaling:NOPE\" is not a valid Notification Type.",
                refusal(() -> notifications.put(REGION, GROUP, TOPIC, List.of("autoscaling:NOPE"))));
        assertEquals("Invalid TopicARN: " + missing,
                refusal(() -> notifications.put(REGION, GROUP, missing, List.of(Type.LAUNCH.event()))));
        assertEquals("Invalid TopicARN: scaling",
                refusal(() -> notifications.put(REGION, GROUP, "scaling", List.of(Type.LAUNCH.event()))));
        assertEquals("AutoScalingGroup name not found - absent",
                refusal(() -> notifications.put(REGION, "absent", missing, List.of(Type.LAUNCH.event()))));
        assertEquals(Map.of(TOPIC, List.of(Type.LAUNCH.event())), group.getNotificationTypesByTopic());
    }

    @Test
    void aGroupHasTenTopicsAtMost() {
        Map<String, List<String>> topics = IntStream.range(0, 10).boxed()
                .collect(Collectors.toMap(index -> TOPIC + index, index -> List.of(Type.LAUNCH.event())));
        notifications.replace(REGION, GROUP, topics);

        AwsException refused = assertThrows(AwsException.class,
                () -> notifications.put(REGION, GROUP, TOPIC, List.of(Type.LAUNCH.event())));

        assertEquals("LimitExceeded", refused.getErrorCode());
        assertEquals(topics, group.getNotificationTypesByTopic());
    }

    @Test
    void aPutSendsATestMessage() {
        notifications.put(REGION, GROUP, TOPIC, List.of(Type.LAUNCH.event()));

        JsonNode message = sent("Auto Scaling: test notification for group \"web\"");

        assertEquals("autoscaling:TEST_NOTIFICATION", message.path("Event").asString());
        assertEquals("000000000000", message.path("AccountId").asString());
        assertEquals(group.getAutoScalingGroupArn(), message.path("AutoScalingGroupARN").asString());
        assertFalse(message.has("ActivityId"));
    }

    @Test
    void aScaleInTellsTheTopicsThatAskedForTerminations() {
        group.setDesiredCapacity(0);
        group.setNotificationTypesByTopic(Map.of(TOPIC, List.of(Type.TERMINATE.event()),
                OTHER_TOPIC, List.of(Type.LAUNCH.event())));

        reconciler.reconcile(group);

        JsonNode message = sent("Auto Scaling: termination for group \"web\"");
        assertEquals("autoscaling:EC2_INSTANCE_TERMINATE", message.path("Event").asString());
        assertEquals(IN_SERVICE, message.path("EC2InstanceId").asString());
        assertEquals("InProgress", message.path("StatusCode").asString());
        assertEquals("AutoScalingGroup", message.path("Origin").asString());
        assertEquals(service.describeScalingActivities(REGION, GROUP).getFirst().getActivityId(),
                message.path("ActivityId").asString());
        sendAnotherMessage();
        verify(sns, never()).publish(eq(OTHER_TOPIC), any(), anyString(), anyString(), anyString());
    }

    @Test
    void aRefusedTerminationIsToldOnceHoweverOftenItRepeats() {
        group.setDesiredCapacity(0);
        group.setNotificationTypesByTopic(Map.of(TOPIC, List.of(Type.TERMINATE_ERROR.event())));
        doThrow(new AwsException("OperationNotPermitted", "no", 400)).when(ec2)
                .terminateInstances(eq(REGION), anyList());

        reconciler.reconcile(group);
        reconciler.reconcile(group);

        JsonNode message = sent("Auto Scaling: termination error for group \"web\"");
        assertEquals("Failed", message.path("StatusCode").asString());
        assertEquals("no", message.path("StatusMessage").asString());
        assertEquals(IN_SERVICE, message.path("EC2InstanceId").asString());
    }

    @Test
    void aTopicThatRefusesTheMessageDoesNotHoldBackTheOthers() {
        when(sns.publish(eq(TOPIC), any(), anyString(), anyString(), anyString()))
                .thenThrow(new AwsException("NotFound", "Topic does not exist", 404));

        notifications.put(REGION, GROUP, TOPIC, List.of(Type.LAUNCH.event()));
        notifications.put(REGION, GROUP, OTHER_TOPIC, List.of(Type.LAUNCH.event()));

        verify(sns, timeout(WAIT_MILLIS)).publish(eq(OTHER_TOPIC), any(), anyString(), anyString(), eq(REGION));
    }

    @Test
    void aTopicThatNoLongerLetsAutoScalingInGetsNothing() {
        group.setDesiredCapacity(0);
        group.setNotificationTypesByTopic(Map.of(OTHER_TOPIC, List.of(Type.TERMINATE.event())));
        when(access.mayPublish(null, OTHER_TOPIC)).thenReturn(false);

        reconciler.reconcile(group);

        sendAnotherMessage();
        verify(sns, never()).publish(eq(OTHER_TOPIC), any(), anyString(), anyString(), anyString());
        assertEquals("Invalid TopicARN: " + OTHER_TOPIC,
                refusal(() -> notifications.put(REGION, GROUP, OTHER_TOPIC, List.of(Type.LAUNCH.event()))));
    }

    /** Messages leave in order, so once this one is sent, all those before it were. */
    private void sendAnotherMessage() {
        notifications.put(REGION, GROUP, TOPIC, List.of(Type.LAUNCH.event()));
        sent("Auto Scaling: test notification for group \"web\"");
    }

    private JsonNode sent(String subject) {
        ArgumentCaptor<String> message = ArgumentCaptor.forClass(String.class);
        verify(sns, timeout(WAIT_MILLIS)).publish(eq(TOPIC), any(), message.capture(), eq(subject), eq(REGION));
        return mapper.readTree(message.getValue());
    }

    private static String refusal(Runnable call) {
        AwsException refused = assertThrows(AwsException.class, call::run);
        assertEquals("ValidationError", refused.getErrorCode());
        return refused.getMessage();
    }
}
