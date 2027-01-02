package io.floci.aws.services.eventbridge;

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
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A rule's PutEvents onto a bus, made as the role in its target's RoleArn, is checked as a forwarded event: the custom
 * event bus guide says "A forwarded event is one that a rule or subscriber delivers to the bus, under a role that you
 * supplied", and gives {@code events:eventBusInvocation} as "true for a forwarded event, false for a direct publish".
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class EventBridgeRuleBusTargetRoleIntegrationTest {

    private static final String ACCOUNT = "000000000000";

    private static IamClient iam;
    private static SqsClient sqs;
    private static EventBridgeClient events;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeEach
    void openClients() {
        if (iam != null) {
            return;
        }
        iam = AwsTestClients.create(IamClient.builder(), ACCOUNT, Region.AWS_GLOBAL);
        sqs = AwsTestClients.create(SqsClient.builder(), ACCOUNT, Region.US_EAST_1);
        events = AwsTestClients.create(EventBridgeClient.builder(), ACCOUNT, Region.US_EAST_1);
    }

    @AfterAll
    static void closeClients() {
        iam.close();
        sqs.close();
        events.close();
    }

    // Catches: a rule's PutEvents onto a bus checked as a direct publish, whose events:eventBusInvocation is false, or
    // without the forwarded event's source.
    @Test
    void roleAllowedOnlyForAForwardedEventOfItsSource_deliversTheRulesEventToTheBus() {
        Scenario scenario = start("{\"Bool\":{\"events:eventBusInvocation\":\"true\"},"
                + "\"StringEquals\":{\"events:SystemMetadata/AwsSource\":\"com.shop\"}}");

        put(scenario);

        Message delivered = receive(scenario.targetUrl());
        assertEquals("o-1", JacksonConfig.jsonMapper().readTree(delivered.body()).at("/detail/id").asString());
    }

    @Test
    void roleAllowedOnlyForADirectPublish_deadLettersTheRulesEventWithNoPermissions() {
        Scenario scenario = start("{\"Bool\":{\"events:eventBusInvocation\":\"false\"}}");

        put(scenario);

        assertEquals("NO_PERMISSIONS", receive(scenario.deadUrl()).messageAttributes().get("ERROR_CODE")
                .stringValue());
    }

    /**
     * A source bus whose rule sends each {@code com.shop} event onto a target bus as a role allowed
     * {@code events:PutEvents} there under {@code condition}, dead-lettering what it cannot send, and a rule on the
     * target bus sending what arrives to a queue.
     */
    private Scenario start(String condition) {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String targetName = "rule-bus-target-" + suffix;
        String targetBus = bus(targetName);
        String targetUrl = queue("rule-bus-delivered-" + suffix);
        String arrived = rule("rule-bus-arrived-" + suffix, targetName);
        allowEvents(targetUrl, arrived);
        target(arrived, targetName, queueArn(targetUrl), null, null);

        String sourceName = "rule-bus-source-" + suffix;
        bus(sourceName);
        String deadUrl = queue("rule-bus-dead-" + suffix);
        String forwarding = rule("rule-bus-forward-" + suffix, sourceName);
        allowEvents(deadUrl, forwarding);
        String roleName = "rule-bus-role-" + suffix;
        String roleArn = iam.createRole(r -> r.roleName(roleName).assumeRolePolicyDocument("{\"Version\":"
                + "\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"Service\":"
                + "\"events.amazonaws.com\"},\"Action\":\"sts:AssumeRole\"}]}")).role().arn();
        cleanup.register(() -> iam.deleteRole(r -> r.roleName(roleName)));
        iam.putRolePolicy(r -> r.roleName(roleName).policyName("forward").policyDocument("{\"Version\":"
                + "\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"events:PutEvents\","
                + "\"Resource\":\"" + targetBus + "\",\"Condition\":" + condition + "}]}"));
        cleanup.register(() -> iam.deleteRolePolicy(r -> r.roleName(roleName).policyName("forward")));
        target(forwarding, sourceName, targetBus, roleArn, queueArn(deadUrl));
        return new Scenario(sourceName, targetUrl, deadUrl);
    }

    private String bus(String name) {
        String arn = events.createEventBus(r -> r.name(name)).eventBusArn();
        cleanup.register(() -> events.deleteEventBus(r -> r.name(name)));
        return arn;
    }

    private String queue(String name) {
        String url = sqs.createQueue(r -> r.queueName(name)).queueUrl();
        cleanup.register(() -> sqs.deleteQueue(r -> r.queueUrl(url)));
        return url;
    }

    /** A rule on {@code busName} matching each {@code com.shop} event; its ARN. */
    private String rule(String name, String busName) {
        String arn = events.putRule(r -> r.name(name).eventBusName(busName)
                .eventPattern("{\"source\":[\"com.shop\"]}")).ruleArn();
        cleanup.register(() -> events.deleteRule(r -> r.name(name).eventBusName(busName)));
        return arn;
    }

    /** Sends what the rule of {@code ruleArn} matches to {@code arn}, as {@code roleArn} where it is given. */
    private void target(String ruleArn, String busName, String arn, String roleArn, String deadArn) {
        String rule = ruleArn.substring(ruleArn.lastIndexOf('/') + 1);
        events.putTargets(r -> r.rule(rule).eventBusName(busName).targets(t -> {
            t.id("1").arn(arn).roleArn(roleArn);
            if (deadArn != null) {
                t.deadLetterConfig(dead -> dead.arn(deadArn));
            }
        }));
        cleanup.register(() -> events.removeTargets(r -> r.rule(rule).eventBusName(busName).ids("1")));
    }

    /** Lets EventBridge send the queue what {@code ruleArn} sends it. */
    private static void allowEvents(String queueUrl, String ruleArn) {
        sqs.setQueueAttributes(r -> r.queueUrl(queueUrl).attributes(Map.of(QueueAttributeName.POLICY,
                "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"Service\":"
                        + "\"events.amazonaws.com\"},\"Action\":\"sqs:SendMessage\",\"Resource\":\""
                        + queueArn(queueUrl) + "\",\"Condition\":{\"ArnEquals\":{\"aws:SourceArn\":\"" + ruleArn
                        + "\"}}}]}")));
    }

    private static void put(Scenario scenario) {
        events.putEvents(r -> r.entries(entry -> entry.eventBusName(scenario.sourceBus()).source("com.shop")
                .detailType("Order Placed").detail("{\"id\":\"o-1\"}")));
    }

    private static Message receive(String queueUrl) {
        List<Message> messages = await().atMost(Duration.ofSeconds(10)).until(
                () -> sqs.receiveMessage(r -> r.queueUrl(queueUrl).messageAttributeNames("All").waitTimeSeconds(0))
                        .messages(),
                found -> !found.isEmpty());
        return messages.getFirst();
    }

    private static String queueArn(String queueUrl) {
        return sqs.getQueueAttributes(r -> r.queueUrl(queueUrl).attributeNames(QueueAttributeName.QUEUE_ARN))
                .attributes().get(QueueAttributeName.QUEUE_ARN);
    }

    private record Scenario(String sourceBus, String targetUrl, String deadUrl) {
    }
}
