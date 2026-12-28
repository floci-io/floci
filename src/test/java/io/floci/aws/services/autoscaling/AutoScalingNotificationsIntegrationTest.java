package io.floci.aws.services.autoscaling;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.autoscaling.AutoScalingClient;
import software.amazon.awssdk.services.autoscaling.model.AccountSetting;
import software.amazon.awssdk.services.autoscaling.model.AutoScalingException;
import software.amazon.awssdk.services.autoscaling.model.FailedScheduledUpdateGroupActionRequest;
import software.amazon.awssdk.services.autoscaling.model.NotificationConfiguration;
import software.amazon.awssdk.services.autoscaling.model.ProcessType;
import software.amazon.awssdk.services.autoscaling.model.ScheduledUpdateGroupAction;
import software.amazon.awssdk.services.autoscaling.model.ScheduledUpdateGroupActionRequest;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.InstanceType;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The notification, batch schedule, process type and account setting operations through the AWS SDK. */
@QuarkusTest
class AutoScalingNotificationsIntegrationTest {

    private static final String ACCOUNT = "434343434351";
    private static final String LAUNCH = "autoscaling:EC2_INSTANCE_LAUNCH";
    private static final String TERMINATE = "autoscaling:EC2_INSTANCE_TERMINATE";

    @Inject
    AutoScalingReconciler reconciler;
    @Inject
    ObjectMapper mapper;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String name = "notify-" + UUID.randomUUID();
    private AutoScalingClient scaling;
    private SnsClient sns;
    private SqsClient sqs;

    @BeforeEach
    void createTheGroup() {
        scaling = AwsTestClients.create(AutoScalingClient.builder(), ACCOUNT, Region.US_EAST_1);
        cleanup.register(scaling::close);
        sns = AwsTestClients.create(SnsClient.builder(), ACCOUNT, Region.US_EAST_1);
        cleanup.register(sns::close);
        sqs = AwsTestClients.create(SqsClient.builder(), ACCOUNT, Region.US_EAST_1);
        cleanup.register(sqs::close);
        Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1);
        cleanup.register(ec2::close);
        ec2.createLaunchTemplate(b -> b.launchTemplateName(name)
                .launchTemplateData(d -> d.imageId("ami-12345678").instanceType(InstanceType.T3_MICRO)));
        cleanup.register(() -> ec2.deleteLaunchTemplate(b -> b.launchTemplateName(name)));
        scaling.createAutoScalingGroup(b -> b.autoScalingGroupName(name).minSize(0).maxSize(2).desiredCapacity(0)
                .launchTemplate(t -> t.launchTemplateName(name).version("1")).availabilityZones("us-east-1a"));
        cleanup.register(() -> scaling.deleteAutoScalingGroup(b -> b.autoScalingGroupName(name).forceDelete(true)));
    }

    @Test
    void aGroupTellsItsTopicOfALaunchAndATermination() {
        String topicArn = createTopic();
        String queueUrl = sqs.createQueue(b -> b.queueName(name)).queueUrl();
        cleanup.register(() -> sqs.deleteQueue(b -> b.queueUrl(queueUrl)));
        String queueArn = sqs.getQueueAttributes(b -> b.queueUrl(queueUrl).attributeNames(QueueAttributeName.QUEUE_ARN))
                .attributes().get(QueueAttributeName.QUEUE_ARN);
        sqs.setQueueAttributes(b -> b.queueUrl(queueUrl).attributes(Map.of(QueueAttributeName.POLICY, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"sns.amazonaws.com"},
                "Action":"sqs:SendMessage","Resource":"%s"}]}""".formatted(queueArn))));
        sns.subscribe(b -> b.topicArn(topicArn).protocol("sqs").endpoint(queueArn));
        List<JsonNode> received = new ArrayList<>();

        scaling.putNotificationConfiguration(b -> b.autoScalingGroupName(name).topicARN(topicArn)
                .notificationTypes(LAUNCH, TERMINATE));
        assertEquals("autoscaling:TEST_NOTIFICATION", awaitMessage(queueUrl, received, 1).path("Event").asString());

        scaling.setDesiredCapacity(b -> b.autoScalingGroupName(name).desiredCapacity(1));
        reconciler.reconcileAll();
        reconciler.reconcileAll();
        JsonNode launch = awaitMessage(queueUrl, received, 2);
        assertEquals(LAUNCH, launch.path("Event").asString());
        String instanceId = scaling.describeAutoScalingGroups(b -> b.autoScalingGroupNames(name))
                .autoScalingGroups().getFirst().instances().getFirst().instanceId();
        assertEquals(instanceId, launch.path("EC2InstanceId").asString());
        assertEquals("us-east-1a", launch.path("Details").path("Availability Zone").asString());

        scaling.setDesiredCapacity(b -> b.autoScalingGroupName(name).desiredCapacity(0));
        reconciler.reconcileAll();
        JsonNode termination = awaitMessage(queueUrl, received, 3);
        assertEquals(TERMINATE, termination.path("Event").asString());
        assertEquals(instanceId, termination.path("EC2InstanceId").asString());
    }

    @Test
    void configurationsAreListedAPageAtATimeAndDeletedByTopic() {
        String topicArn = createTopic();
        scaling.putNotificationConfiguration(b -> b.autoScalingGroupName(name).topicARN(topicArn)
                .notificationTypes(LAUNCH, TERMINATE));

        List<NotificationConfiguration> listed = scaling.describeNotificationConfigurationsPaginator(
                b -> b.autoScalingGroupNames(name).maxRecords(1)).notificationConfigurations().stream().toList();
        assertEquals(List.of(LAUNCH, TERMINATE),
                listed.stream().map(NotificationConfiguration::notificationType).toList());
        assertEquals(topicArn, listed.getFirst().topicARN());
        assertEquals("InvalidNextToken", errorCode(() -> scaling.describeNotificationConfigurations(
                b -> b.nextToken("nope"))));

        scaling.deleteNotificationConfiguration(b -> b.autoScalingGroupName(name).topicARN(topicArn));

        assertTrue(scaling.describeNotificationConfigurations(b -> b.autoScalingGroupNames(name))
                .notificationConfigurations().isEmpty());
        AutoScalingException refused = assertThrows(AutoScalingException.class, () -> scaling
                .deleteNotificationConfiguration(b -> b.autoScalingGroupName(name).topicARN(topicArn)));
        assertEquals("Notification Topic '" + topicArn + "' doesn't exist for '" + ACCOUNT + "'",
                refused.awsErrorDetails().errorMessage());
        assertEquals("ValidationError", errorCode(() -> scaling.putNotificationConfiguration(
                b -> b.autoScalingGroupName("x".repeat(256)).topicARN(topicArn).notificationTypes(LAUNCH))));
    }

    @Test
    void scheduledActionsAreWrittenAndDeletedInBatches() {
        Instant start = Instant.parse("2035-01-01T00:00:00Z");
        List<FailedScheduledUpdateGroupActionRequest> failedPuts = scaling.batchPutScheduledUpdateGroupAction(b -> b.autoScalingGroupName(name)
                .scheduledUpdateGroupActions(
                        ScheduledUpdateGroupActionRequest.builder().scheduledActionName("morning").startTime(start)
                                .recurrence("0 7 * * 1-5").minSize(0).maxSize(2).desiredCapacity(1).build(),
                        ScheduledUpdateGroupActionRequest.builder().scheduledActionName("broken")
                                .recurrence("often").build())).failedScheduledUpdateGroupActions();
        assertEquals(1, failedPuts.size());
        assertEquals("broken", failedPuts.getFirst().scheduledActionName());
        assertEquals("Given recurrence string: often is invalid", failedPuts.getFirst().errorMessage());
        List<ScheduledUpdateGroupAction> stored = scaling.describeScheduledActions(b -> b.autoScalingGroupName(name))
                .scheduledUpdateGroupActions();
        assertEquals(1, stored.size());
        assertEquals(start, stored.getFirst().startTime());
        assertEquals(1, stored.getFirst().desiredCapacity());

        List<FailedScheduledUpdateGroupActionRequest> failedDeletes = scaling.batchDeleteScheduledAction(b -> b.autoScalingGroupName(name)
                .scheduledActionNames("morning", "ghost")).failedScheduledActions();

        assertEquals(List.of("ghost"), failedDeletes.stream().map(FailedScheduledUpdateGroupActionRequest::scheduledActionName).toList());
        assertTrue(scaling.describeScheduledActions(b -> b.autoScalingGroupName(name))
                .scheduledUpdateGroupActions().isEmpty());
    }

    @Test
    void processTypesAndAccountSettingsAreListed() {
        assertEquals(List.of("AZRebalance", "AddToLoadBalancer", "AlarmNotification", "HealthCheck",
                        "InstanceRefresh", "Launch", "ReplaceUnhealthy", "ScheduledActions", "Terminate"),
                scaling.describeScalingProcessTypes().processes().stream().map(ProcessType::processName).toList());
        List<AccountSetting> settings = scaling.describeAccountSettings(b -> b.name("launchBeforeTerminate")).settings();
        assertEquals(1, settings.size());
        assertEquals("disabled", settings.getFirst().value());
        assertTrue(scaling.describeAccountSettings(b -> b.name("other")).settings().isEmpty());
    }

    private String createTopic() {
        String topicArn = sns.createTopic(b -> b.name(name)).topicArn();
        cleanup.register(() -> sns.deleteTopic(b -> b.topicArn(topicArn)));
        return topicArn;
    }

    /** The {@code count}th message the queue got, as the group wrote it. */
    private JsonNode awaitMessage(String queueUrl, List<JsonNode> received, int count) {
        await().atMost(Duration.ofSeconds(30)).until(() -> {
            for (Message message : sqs.receiveMessage(b -> b.queueUrl(queueUrl).maxNumberOfMessages(10)).messages()) {
                received.add(mapper.readTree(mapper.readTree(message.body()).path("Message").asString()));
                sqs.deleteMessage(b -> b.queueUrl(queueUrl).receiptHandle(message.receiptHandle()));
            }
            return received.size() >= count;
        });
        return received.get(count - 1);
    }

    private static String errorCode(Runnable call) {
        return assertThrows(AutoScalingException.class, call::run).awsErrorDetails().errorCode();
    }
}
