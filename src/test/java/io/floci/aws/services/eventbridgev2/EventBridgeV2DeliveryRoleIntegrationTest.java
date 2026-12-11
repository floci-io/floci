package io.floci.aws.services.eventbridgev2;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.eventbridgev2.EventBridgeV2Client;
import software.amazon.awssdk.services.eventbridgev2.model.TransformerType;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class EventBridgeV2DeliveryRoleIntegrationTest {

    private static final String ACCOUNT = "000000000000";

    private static IamClient iam;
    private static SqsClient sqs;
    private static EventBridgeV2Client events;
    private static SqsClient remoteSqs;
    private static EventBridgeV2Client remoteEvents;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeEach
    void openClients() {
        if (iam != null) {
            return;
        }
        iam = AwsTestClients.create(IamClient.builder(), ACCOUNT, Region.AWS_GLOBAL);
        sqs = AwsTestClients.create(SqsClient.builder(), ACCOUNT, Region.US_EAST_1);
        events = AwsTestClients.create(EventBridgeV2Client.builder(), ACCOUNT, Region.US_EAST_1);
        remoteSqs = AwsTestClients.create(SqsClient.builder(), ACCOUNT, Region.AP_NORTHEAST_1);
        remoteEvents = AwsTestClients.create(EventBridgeV2Client.builder(), ACCOUNT, Region.AP_NORTHEAST_1);
    }

    @AfterAll
    static void closeClients() {
        iam.close();
        sqs.close();
        events.close();
        remoteSqs.close();
        remoteEvents.close();
    }

    private record Scenario(String targetUrl, String targetArn, String deadUrl, String roleName, String roleArn,
                            String bus) {
    }

    @Test
    void roleThatTrustsEventBridgeAndMayWriteToTheQueue_deliversTheEvent() {
        Scenario scenario = start(true);

        put(scenario);

        List<Message> messages = receive(scenario.targetUrl());
        assertEquals("o-1", body(messages.getFirst()).at("/detail/id").asString());
    }

    @Test
    void roleThatMayOnlyWriteToTheDeadLetterQueue_leavesAnAccessDeniedRecord() {
        Scenario scenario = start(false);

        put(scenario);

        JsonNode record = body(receive(scenario.deadUrl()).getFirst());
        assertEquals("ACCESS_DENIED", record.path("errorCode").asString());
        assertEquals(EventBridgeV2DeliveryFixture.accessDeniedMessage(scenario.targetArn()),
                record.path("errorMessage").asString());
        assertEquals(List.of(), sqs.receiveMessage(r -> r.queueUrl(scenario.targetUrl())).messages());
    }

    @Test
    void queuePolicyThatAllowsTheRole_deliversWithoutAnIdentityPolicy() {
        Scenario scenario = start(false);
        setQueuePolicy(scenario, "{\"AWS\":\"" + scenario.roleArn() + "\"}");

        put(scenario);

        assertEquals("o-1", body(receive(scenario.targetUrl()).getFirst()).at("/detail/id").asString());
    }

    @Test
    void queuePolicyThatAllowsOnlyTheServicePrincipal_leavesAnAccessDeniedRecord() {
        Scenario scenario = start(false);
        setQueuePolicy(scenario, "{\"Service\":\"events.amazonaws.com\"}");

        put(scenario);

        JsonNode record = body(receive(scenario.deadUrl()).getFirst());
        assertEquals("ACCESS_DENIED", record.path("errorCode").asString());
        assertEquals(List.of(), sqs.receiveMessage(r -> r.queueUrl(scenario.targetUrl())).messages());
    }

    @Test
    void roleDeniedOnATagTheQueueHolds_leavesAnAccessDeniedRecord() {
        Scenario scenario = start(true);
        tagTarget(scenario);
        putTagPolicy(scenario, "Deny");

        put(scenario);

        JsonNode record = body(receive(scenario.deadUrl()).getFirst());
        assertEquals("ACCESS_DENIED", record.path("errorCode").asString());
        assertEquals(List.of(), sqs.receiveMessage(r -> r.queueUrl(scenario.targetUrl())).messages());
    }

    @Test
    void roleAllowedOnlyOnATagTheQueueHolds_deliversTheEvent() {
        Scenario scenario = start(false);
        tagTarget(scenario);
        putTagPolicy(scenario, "Allow");

        put(scenario);

        assertEquals("o-1", body(receive(scenario.targetUrl()).getFirst()).at("/detail/id").asString());
    }

    @Test
    void roleThatMayOnlyPutEventsOnTheTargetBus_leavesAnAccessDeniedRecord() {
        Scenario scenario = startBusForward("events:PutEvents");

        put(scenario);

        JsonNode record = body(receive(scenario.deadUrl()).getFirst());
        assertEquals("ACCESS_DENIED", record.path("errorCode").asString());
        assertEquals(EventBridgeV2DeliveryFixture.accessDeniedMessage(scenario.targetArn()),
                record.path("errorMessage").asString());
        assertEquals(List.of(), sqs.receiveMessage(r -> r.queueUrl(scenario.targetUrl())).messages());
    }

    @Test
    void roleThatMayPutRawEventsOnTheTargetBus_deliversTheEvent() {
        Scenario scenario = startBusForward("events:PutRawEvents");

        put(scenario);

        assertEquals("o-1", body(receive(scenario.targetUrl()).getFirst()).at("/Data/detail/id").asString());
    }

    @Test
    void roleAllowedInTheRegionOfABusInAnotherRegion_deliversTheEvent() {
        Scenario scenario = startBusForward("events:PutRawEvents", remoteSqs, remoteEvents,
                requestedRegion("ap-northeast-1"));

        put(scenario);

        assertEquals("o-1", body(receive(remoteSqs, scenario.targetUrl()).getFirst()).at("/Data/detail/id")
                .asString());
    }

    @Test
    void roleAllowedOnlyInTheSubscriberRegion_leavesAnAccessDeniedRecordForABusInAnotherRegion() {
        Scenario scenario = startBusForward("events:PutRawEvents", remoteSqs, remoteEvents,
                requestedRegion("us-east-1"));

        put(scenario);

        JsonNode record = body(receive(scenario.deadUrl()).getFirst());
        assertEquals("ACCESS_DENIED", record.path("errorCode").asString());
        assertEquals(EventBridgeV2DeliveryFixture.accessDeniedMessage(scenario.targetArn()),
                record.path("errorMessage").asString());
    }

    private Scenario startBusForward(String action) {
        return startBusForward(action, sqs, events, "");
    }

    /** {@code condition} goes in the statement that allows {@code action} on the target bus. */
    private Scenario startBusForward(String action, SqsClient targetSqs, EventBridgeV2Client targetEvents,
                                     String condition) {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String targetUrl = targetSqs.createQueue(r -> r.queueName("v2-role-target-" + suffix)).queueUrl();
        String deadUrl = sqs.createQueue(r -> r.queueName("v2-role-dead-" + suffix)).queueUrl();
        cleanup.register(() -> targetSqs.deleteQueue(r -> r.queueUrl(targetUrl)));
        cleanup.register(() -> sqs.deleteQueue(r -> r.queueUrl(deadUrl)));
        String queueArn = queueArn(targetSqs, targetUrl);
        String deadArn = queueArn(deadUrl);
        String sourceBus = events.createEventBus(r -> r.name("v2-role-from-" + suffix)).eventBusArn();
        cleanup.register(() -> events.deleteEventBus(r -> r.eventBusArn(sourceBus)));
        String targetBus = targetEvents.createEventBus(r -> r.name("v2-role-to-" + suffix)).eventBusArn();
        cleanup.register(() -> targetEvents.deleteEventBus(r -> r.eventBusArn(targetBus)));
        String roleName = "v2-role-" + suffix;
        String roleArn = iam.createRole(r -> r.roleName(roleName).assumeRolePolicyDocument(trust(null))).role().arn();
        cleanup.register(() -> iam.deleteRole(r -> r.roleName(roleName)));
        iam.putRolePolicy(r -> r.roleName(roleName).policyName("forward").policyDocument("{\"Version\":"
                + "\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"" + action
                + "\",\"Resource\":\"" + targetBus + "\"" + condition + "},{\"Effect\":\"Allow\","
                + "\"Action\":\"sqs:SendMessage\",\"Resource\":[\"" + queueArn + "\",\"" + deadArn + "\"]}]}"));
        cleanup.register(() -> iam.deleteRolePolicy(r -> r.roleName(roleName).policyName("forward")));
        String forwarder = events.createSubscriber(r -> r.name("forward-" + suffix).eventBusArn(sourceBus)
                .invokeConfiguration(invoke -> invoke.targetArn(targetBus).roleArn(roleArn))
                .retryPolicy(policy -> policy.maxRetryAttempts(0))
                .onFailureConfiguration(failure -> failure.arn(deadArn))).subscriberArn();
        cleanup.register(() -> events.deleteSubscriber(r -> r.subscriberArn(forwarder)));
        String writer = targetEvents.createSubscriber(r -> r.name("write-" + suffix).eventBusArn(targetBus)
                .invokeConfiguration(invoke -> invoke.targetArn(queueArn).roleArn(roleArn))
                .transformer(transformer -> transformer.type(TransformerType.WITH_METADATA))).subscriberArn();
        cleanup.register(() -> targetEvents.deleteSubscriber(r -> r.subscriberArn(writer)));
        return new Scenario(targetUrl, targetBus, deadUrl, roleName, roleArn, sourceBus);
    }

    private Scenario start(boolean allowTarget) {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String targetUrl = sqs.createQueue(r -> r.queueName("v2-role-target-" + suffix)).queueUrl();
        String deadUrl = sqs.createQueue(r -> r.queueName("v2-role-dead-" + suffix)).queueUrl();
        cleanup.register(() -> sqs.deleteQueue(r -> r.queueUrl(targetUrl)));
        cleanup.register(() -> sqs.deleteQueue(r -> r.queueUrl(deadUrl)));
        String targetArn = queueArn(targetUrl);
        String deadArn = queueArn(deadUrl);
        String roleName = "v2-role-" + suffix;
        String roleArn = iam.createRole(r -> r.roleName(roleName).assumeRolePolicyDocument(trust(null))).role().arn();
        cleanup.register(() -> iam.deleteRole(r -> r.roleName(roleName)));
        String resources = allowTarget ? "\"" + targetArn + "\",\"" + deadArn + "\"" : "\"" + deadArn + "\"";
        iam.putRolePolicy(r -> r.roleName(roleName).policyName("send").policyDocument("{\"Version\":\"2012-10-17\","
                + "\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"sqs:SendMessage\",\"Resource\":["
                + resources + "]}]}"));
        cleanup.register(() -> iam.deleteRolePolicy(r -> r.roleName(roleName).policyName("send")));
        String bus = events.createEventBus(r -> r.name("v2-role-" + suffix)).eventBusArn();
        cleanup.register(() -> events.deleteEventBus(r -> r.eventBusArn(bus)));
        String subscriberArn = events.createSubscriber(r -> r.name("role-" + suffix).eventBusArn(bus)
                .invokeConfiguration(invoke -> invoke.targetArn(targetArn).roleArn(roleArn))
                .retryPolicy(policy -> policy.maxRetryAttempts(0))
                .onFailureConfiguration(failure -> failure.arn(deadArn))).subscriberArn();
        cleanup.register(() -> events.deleteSubscriber(r -> r.subscriberArn(subscriberArn)));
        iam.updateAssumeRolePolicy(r -> r.roleName(roleName).policyDocument(trust(subscriberArn)));
        return new Scenario(targetUrl, targetArn, deadUrl, roleName, roleArn, bus);
    }

    private static void tagTarget(Scenario scenario) {
        sqs.tagQueue(r -> r.queueUrl(scenario.targetUrl()).tags(Map.of("Environment", "prod")));
    }

    /** Gives the role a statement with {@code effect} on sending to any queue tagged {@code Environment=prod}. */
    private void putTagPolicy(Scenario scenario, String effect) {
        String policyName = "tag-" + effect;
        iam.putRolePolicy(r -> r.roleName(scenario.roleName()).policyName(policyName).policyDocument(
                "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"" + effect + "\","
                        + "\"Action\":\"sqs:SendMessage\",\"Resource\":\"*\",\"Condition\":{\"StringEquals\":"
                        + "{\"aws:ResourceTag/Environment\":\"prod\"}}}]}"));
        cleanup.register(() -> iam.deleteRolePolicy(r -> r.roleName(scenario.roleName()).policyName(policyName)));
    }

    private static String trust(String sourceArn) {
        String condition = sourceArn == null ? ""
                : ",\"Condition\":{\"StringEquals\":{\"aws:SourceArn\":\"" + sourceArn + "\"}}";
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"Service\":"
                + "\"events.amazonaws.com\"},\"Action\":\"sts:AssumeRole\"" + condition + "}]}";
    }

    private static void setQueuePolicy(Scenario scenario, String principal) {
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":" + principal
                + ",\"Action\":\"sqs:SendMessage\",\"Resource\":\"" + scenario.targetArn() + "\"}]}";
        sqs.setQueueAttributes(r -> r.queueUrl(scenario.targetUrl())
                .attributes(Map.of(QueueAttributeName.POLICY, policy)));
    }

    private static void put(Scenario scenario) {
        events.putEvents(r -> r.eventBusArn(scenario.bus()).entries(entry -> entry.source("com.shop")
                .detailType("Order Placed").detail("{\"id\":\"o-1\"}")));
    }

    private static List<Message> receive(String queueUrl) {
        return receive(sqs, queueUrl);
    }

    private static List<Message> receive(SqsClient client, String queueUrl) {
        return await().atMost(Duration.ofSeconds(10)).until(
                () -> client.receiveMessage(r -> r.queueUrl(queueUrl).waitTimeSeconds(0)).messages(),
                found -> !found.isEmpty());
    }

    private static String requestedRegion(String region) {
        return ",\"Condition\":{\"StringEquals\":{\"aws:RequestedRegion\":\"" + region + "\"}}";
    }

    private static JsonNode body(Message message) {
        return JacksonConfig.jsonMapper().readTree(message.body());
    }

    private static String queueArn(String queueUrl) {
        return queueArn(sqs, queueUrl);
    }

    private static String queueArn(SqsClient client, String queueUrl) {
        return client.getQueueAttributes(r -> r.queueUrl(queueUrl).attributeNames(QueueAttributeName.QUEUE_ARN))
                .attributes().get(QueueAttributeName.QUEUE_ARN);
    }
}
