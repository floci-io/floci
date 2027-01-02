package io.floci.aws.services.eventbridgev2;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.IamAuthorizedActions;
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
import software.amazon.awssdk.services.eventbridgev2.EventBridgeV2Client;
import software.amazon.awssdk.services.eventbridgev2.model.EventSourceConfiguration;
import software.amazon.awssdk.services.eventbridgev2.model.Transformer;
import software.amazon.awssdk.services.eventbridgev2.model.TransformerType;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.ParameterType;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

import static io.floci.aws.services.eventbridgev2.EventBridgeV2SdkFixture.receive;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class EventBridgeV2DeliveryRoleIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String SESSION = Pattern.quote(IamAuthorizedActions.deliveryRoleSession().prefix());
    private static final String UNIVERSAL_TARGET = "arn:aws:events:::aws-sdk:sqs:sendMessage";

    private static IamClient iam;
    private static SqsClient sqs;
    private static EventBridgeV2Client events;
    private static SqsClient remoteSqs;
    private static EventBridgeV2Client remoteEvents;
    private static SsmClient ssm;
    private static EventBridgeClient classic;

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
        ssm = AwsTestClients.create(SsmClient.builder(), ACCOUNT, Region.US_EAST_1);
        classic = AwsTestClients.create(EventBridgeClient.builder(), ACCOUNT, Region.US_EAST_1);
    }

    @AfterAll
    static void closeClients() {
        iam.close();
        sqs.close();
        events.close();
        remoteSqs.close();
        remoteEvents.close();
        ssm.close();
        classic.close();
    }

    private record Scenario(String targetUrl, String targetArn, String deadUrl, String roleName, String roleArn,
                            String bus) {
    }

    @Test
    void roleThatTrustsEventBridgeAndMayWriteToTheQueue_deliversTheEvent() {
        Scenario scenario = start(true);

        put(scenario);

        List<Message> messages = receive(sqs, scenario.targetUrl());
        assertEquals("o-1", body(messages.getFirst()).at("/detail/id").asString());
    }

    @Test
    void roleThatMayOnlyWriteToTheDeadLetterQueue_leavesAnAccessDeniedRecord() {
        Scenario scenario = start(false);

        put(scenario);

        JsonNode record = body(receive(sqs, scenario.deadUrl()).getFirst());
        assertEquals("ACCESS_DENIED", record.path("errorCode").asString());
        assertEquals(EventBridgeV2DeliveryFixture.accessDeniedMessage(scenario.targetArn()),
                record.path("errorMessage").asString());
        assertEquals(List.of(), sqs.receiveMessage(r -> r.queueUrl(scenario.targetUrl())).messages());
    }

    @Test
    void universalTarget_roleThatMayWriteToTheQueue_deliversTheMessage() {
        Scenario scenario = start(true, true);

        put(scenario);

        assertEquals("sent", receive(sqs, scenario.targetUrl()).getFirst().body());
    }

    @Test
    void universalTarget_roleThatMayOnlyWriteToTheDeadLetterQueue_leavesACustomerValidationRecord() {
        Scenario scenario = start(false, true);

        put(scenario);

        JsonNode record = body(receive(sqs, scenario.deadUrl()).getFirst());
        String requestId = record.at("/failedMessages/0/targetRequestId").asString();
        assertEquals("CUSTOMER_VALIDATION", record.path("errorCode").asString());
        assertEquals(UNIVERSAL_TARGET, record.path("targetArn").asString());
        assertTrue(record.path("errorMessage").asString().matches("User: arn:aws:sts::" + ACCOUNT
                + ":assumed-role/" + scenario.roleName() + "/" + SESSION + "[0-9a-f]{32} is not "
                + "authorized to perform: sqs:sendmessage on resource: " + scenario.targetArn() + " because no "
                + "identity-based policy allows the sqs:sendmessage action \\(Service: Sqs, Status Code: 403, "
                + "Request ID: " + requestId + "\\) \\(SDK Attempt Count: 1\\)"), record.toString());
        assertEquals(List.of(), sqs.receiveMessage(r -> r.queueUrl(scenario.targetUrl())).messages());
    }

    @Test
    void universalTarget_queuePolicyThatDeniesTheRole_namesTheResourceBasedPolicy() {
        Scenario scenario = start(true, true);
        setQueuePolicy(scenario, "Deny", "{\"AWS\":\"" + scenario.roleArn() + "\"}");

        put(scenario);

        JsonNode record = body(receive(sqs, scenario.deadUrl()).getFirst());
        assertEquals("CUSTOMER_VALIDATION", record.path("errorCode").asString());
        assertTrue(record.path("errorMessage").asString().matches("User: arn:aws:sts::" + ACCOUNT
                + ":assumed-role/" + scenario.roleName() + "/" + SESSION + "[0-9a-f]{32} is not "
                + "authorized to perform: sqs:sendmessage on resource: " + scenario.targetArn() + " with an "
                + "explicit deny in a resource-based policy \\(Service: Sqs, Status Code: 403, Request ID: "
                + "[0-9a-f-]{36}\\) \\(SDK Attempt Count: 1\\)"), record.toString());
        assertEquals(List.of(), sqs.receiveMessage(r -> r.queueUrl(scenario.targetUrl())).messages());
    }

    @Test
    void queuePolicyThatAllowsTheRole_deliversWithoutAnIdentityPolicy() {
        Scenario scenario = start(false);
        setQueuePolicy(scenario, "{\"AWS\":\"" + scenario.roleArn() + "\"}");

        put(scenario);

        assertEquals("o-1", body(receive(sqs, scenario.targetUrl()).getFirst()).at("/detail/id").asString());
    }

    @Test
    void queuePolicyThatAllowsOnlyTheServicePrincipal_leavesAnAccessDeniedRecord() {
        Scenario scenario = start(false);
        setQueuePolicy(scenario, "{\"Service\":\"events.amazonaws.com\"}");

        put(scenario);

        JsonNode record = body(receive(sqs, scenario.deadUrl()).getFirst());
        assertEquals("ACCESS_DENIED", record.path("errorCode").asString());
        assertEquals(List.of(), sqs.receiveMessage(r -> r.queueUrl(scenario.targetUrl())).messages());
    }

    @Test
    void roleDeniedOnATagTheQueueHolds_leavesAnAccessDeniedRecord() {
        Scenario scenario = start(true);
        tagTarget(scenario);
        putTagPolicy(scenario, "Deny");

        put(scenario);

        JsonNode record = body(receive(sqs, scenario.deadUrl()).getFirst());
        assertEquals("ACCESS_DENIED", record.path("errorCode").asString());
        assertEquals(List.of(), sqs.receiveMessage(r -> r.queueUrl(scenario.targetUrl())).messages());
    }

    @Test
    void roleAllowedOnlyOnATagTheQueueHolds_deliversTheEvent() {
        Scenario scenario = start(false);
        tagTarget(scenario);
        putTagPolicy(scenario, "Allow");

        put(scenario);

        assertEquals("o-1", body(receive(sqs, scenario.targetUrl()).getFirst()).at("/detail/id").asString());
    }

    @Test
    void roleThatMayOnlyPutEventsOnTheTargetBus_leavesAnAccessDeniedRecord() {
        Scenario scenario = startBusForward("events:PutEvents");

        put(scenario);

        JsonNode record = body(receive(sqs, scenario.deadUrl()).getFirst());
        assertEquals("ACCESS_DENIED", record.path("errorCode").asString());
        assertEquals(EventBridgeV2DeliveryFixture.accessDeniedMessage(scenario.targetArn()),
                record.path("errorMessage").asString());
        assertEquals(List.of(), sqs.receiveMessage(r -> r.queueUrl(scenario.targetUrl())).messages());
    }

    @Test
    void roleThatMayPutRawEventsOnTheTargetBus_deliversTheEvent() {
        Scenario scenario = startBusForward("events:PutRawEvents");

        put(scenario);

        assertEquals("o-1", body(receive(sqs, scenario.targetUrl()).getFirst()).at("/Data/detail/id").asString());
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

        JsonNode record = body(receive(sqs, scenario.deadUrl()).getFirst());
        assertEquals("ACCESS_DENIED", record.path("errorCode").asString());
        assertEquals(EventBridgeV2DeliveryFixture.accessDeniedMessage(scenario.targetArn()),
                record.path("errorMessage").asString());
    }

    @Test
    void serviceEventForwardedRaw_roleThatMayOnlyPutEvents_deliversTheEvent() {
        Scenario scenario = startBusForward("events:PutEvents");

        String parameter = putServiceEvent(scenario);

        assertEquals(parameter, body(receive(sqs, scenario.targetUrl()).getFirst()).at("/Data/detail/name").asString());
    }

    @Test
    void serviceEventForwardedWithJsonata_roleThatMayOnlyPutEvents_leavesAnAccessDeniedRecord() {
        Scenario scenario = startBusForward("events:PutEvents", sqs, events, "", Transformer.builder()
                .type(TransformerType.JSONATA).jsonataConfiguration(c -> c.expression("{% $events.Data %}")).build());

        putServiceEvent(scenario);

        JsonNode record = body(receive(sqs, scenario.deadUrl()).getFirst());
        assertEquals("ACCESS_DENIED", record.path("errorCode").asString());
        assertEquals(List.of(), sqs.receiveMessage(r -> r.queueUrl(scenario.targetUrl())).messages());
    }

    @Test
    void roleAllowedForOneSource_deliversItToAClassicBusAndRefusesABatchWithAnother() {
        Scenario scenario = startClassicForward(",\"Condition\":{\"StringEquals\":{\"events:source\":\"com.shop\"}}");

        put(scenario);

        assertEquals("o-1", body(receive(sqs, scenario.targetUrl()).getFirst()).at("/detail/id").asString());

        events.putEvents(r -> r.eventBusArn(scenario.bus()).entries(
                entry -> entry.source("com.shop").detailType("Order Placed").detail("{\"id\":\"o-2\"}"),
                entry -> entry.source("com.other").detailType("Order Placed").detail("{\"id\":\"o-3\"}")));

        JsonNode record = body(receive(sqs, scenario.deadUrl()).getFirst());
        assertEquals("ACCESS_DENIED", record.path("errorCode").asString());
        assertEquals(2, record.path("failedMessages").size());
        assertEquals(List.of(), sqs.receiveMessage(r -> r.queueUrl(scenario.targetUrl())).messages());
    }

    @Test
    void roleAllowedOnlyForAForwardedEventOfOneSource_deliversItAndRefusesAnother() {
        Scenario scenario = startBusForward("events:PutRawEvents", sqs, events, ",\"Condition\":{\"Bool\":"
                + "{\"events:eventBusInvocation\":\"true\"},\"StringEquals\":{\"events:SystemMetadata/AwsSource\":"
                + "\"com.shop\",\"events:SystemMetadata/AwsDetailType\":\"Order Placed\"}}");

        put(scenario);

        assertEquals("o-1", body(receive(sqs, scenario.targetUrl()).getFirst()).at("/Data/detail/id").asString());

        events.putEvents(r -> r.eventBusArn(scenario.bus()).entries(entry -> entry.source("com.other")
                .detailType("Order Placed").detail("{\"id\":\"o-2\"}")));

        JsonNode record = body(receive(sqs, scenario.deadUrl()).getFirst());
        assertEquals("ACCESS_DENIED", record.path("errorCode").asString());
    }

    @Test
    void eventForwardedWithJsonata_isForwardedWithNoSource() {
        Scenario scenario = startBusForward("events:PutRawEvents", sqs, events, ",\"Condition\":{\"Null\":"
                + "{\"events:SystemMetadata/AwsSource\":\"true\"}}", Transformer.builder()
                .type(TransformerType.JSONATA).jsonataConfiguration(c -> c.expression("{% $events.Data %}")).build());

        put(scenario);

        receive(sqs, scenario.targetUrl());
        assertEquals(List.of(), sqs.receiveMessage(r -> r.queueUrl(scenario.deadUrl())).messages());
    }

    @Test
    void serviceEventForwardedRaw_roleAllowedOnlyForItsSourceAsAForwardedEvent_deliversTheEvent() {
        Scenario scenario = startBusForward("events:PutEvents", sqs, events, ",\"Condition\":{\"Bool\":"
                + "{\"events:eventBusInvocation\":\"true\"},\"StringEquals\":{\"events:source\":\"aws.ssm\","
                + "\"events:SystemMetadata/AwsSource\":\"aws.ssm\",\"events:SystemMetadata/ContentType\":"
                + "\"application/eventbridge+json\"}}");

        String parameter = putServiceEvent(scenario);

        assertEquals(parameter, body(receive(sqs, scenario.targetUrl()).getFirst()).at("/Data/detail/name").asString());
    }

    @Test
    void roleAllowedOnlyForAForwardedEvent_deliversItToAClassicBus() {
        Scenario scenario = startClassicForward(",\"Condition\":{\"Bool\":{\"events:eventBusInvocation\":\"true\"},"
                + "\"StringEquals\":{\"events:SystemMetadata/AwsSource\":\"com.shop\"}}");

        put(scenario);

        assertEquals("o-1", body(receive(sqs, scenario.targetUrl()).getFirst()).at("/detail/id").asString());
    }

    /** {@code condition} goes in the statement that allows {@code events:PutEvents} on the classic bus. */
    private Scenario startClassicForward(String condition) {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String targetUrl = queue(sqs, "v2-role-classic-target-" + suffix);
        String deadUrl = queue(sqs, "v2-role-dead-" + suffix);
        String queueArn = queueArn(targetUrl);
        String deadArn = queueArn(deadUrl);
        String classicName = "v2-role-classic-" + suffix;
        String classicBus = classic.createEventBus(r -> r.name(classicName)).eventBusArn();
        cleanup.register(() -> classic.deleteEventBus(r -> r.name(classicName)));
        String rule = "v2-role-classic-rule-" + suffix;
        String ruleArn = classic.putRule(r -> r.name(rule).eventBusName(classicName)
                .eventPattern("{\"account\":[\"" + ACCOUNT + "\"]}")).ruleArn();
        cleanup.register(() -> classic.deleteRule(r -> r.name(rule).eventBusName(classicName)));
        sqs.setQueueAttributes(r -> r.queueUrl(targetUrl).attributes(Map.of(QueueAttributeName.POLICY,
                "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"Service\":"
                        + "\"events.amazonaws.com\"},\"Action\":\"sqs:SendMessage\",\"Resource\":\"" + queueArn
                        + "\",\"Condition\":{\"ArnEquals\":{\"aws:SourceArn\":\"" + ruleArn + "\"}}}]}")));
        classic.putTargets(r -> r.rule(rule).eventBusName(classicName).targets(t -> t.id("1").arn(queueArn)));
        cleanup.register(() -> classic.removeTargets(r -> r.rule(rule).eventBusName(classicName).ids("1")));
        String sourceBus = bus(events, "v2-role-from-" + suffix);
        String roleName = "v2-role-" + suffix;
        String roleArn = role(roleName);
        iam.putRolePolicy(r -> r.roleName(roleName).policyName("forward").policyDocument("{\"Version\":"
                + "\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"events:PutEvents\","
                + "\"Resource\":\"" + classicBus + "\"" + condition + "},{\"Effect\":\"Allow\","
                + "\"Action\":\"sqs:SendMessage\",\"Resource\":\"" + deadArn + "\"}]}"));
        cleanup.register(() -> iam.deleteRolePolicy(r -> r.roleName(roleName).policyName("forward")));
        String forwarder = events.createSubscriber(r -> r.name("classic-" + suffix).eventBusArn(sourceBus)
                .invokeConfiguration(invoke -> invoke.targetArn(classicBus).roleArn(roleArn))
                .retryPolicy(policy -> policy.maxRetryAttempts(0))
                .onFailureConfiguration(failure -> failure.arn(deadArn))).subscriberArn();
        cleanup.register(() -> events.deleteSubscriber(r -> r.subscriberArn(forwarder)));
        return new Scenario(targetUrl, classicBus, deadUrl, roleName, roleArn, sourceBus);
    }

    private Scenario startBusForward(String action) {
        return startBusForward(action, sqs, events, "");
    }

    private Scenario startBusForward(String action, SqsClient targetSqs, EventBridgeV2Client targetEvents,
                                     String condition) {
        return startBusForward(action, targetSqs, targetEvents, condition, null);
    }

    /** {@code condition} goes in the statement that allows {@code action} on the target bus. */
    private Scenario startBusForward(String action, SqsClient targetSqs, EventBridgeV2Client targetEvents,
                                     String condition, Transformer forwardTransformer) {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String targetUrl = queue(targetSqs, "v2-role-target-" + suffix);
        String deadUrl = queue(sqs, "v2-role-dead-" + suffix);
        String queueArn = queueArn(targetSqs, targetUrl);
        String deadArn = queueArn(deadUrl);
        String sourceBus = bus(events, "v2-role-from-" + suffix);
        String targetBus = bus(targetEvents, "v2-role-to-" + suffix);
        String roleName = "v2-role-" + suffix;
        String roleArn = role(roleName);
        iam.putRolePolicy(r -> r.roleName(roleName).policyName("forward").policyDocument("{\"Version\":"
                + "\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"" + action
                + "\",\"Resource\":\"" + targetBus + "\"" + condition + "},{\"Effect\":\"Allow\","
                + "\"Action\":\"sqs:SendMessage\",\"Resource\":[\"" + queueArn + "\",\"" + deadArn + "\"]}]}"));
        cleanup.register(() -> iam.deleteRolePolicy(r -> r.roleName(roleName).policyName("forward")));
        String forwarder = events.createSubscriber(r -> r.name("forward-" + suffix).eventBusArn(sourceBus)
                .invokeConfiguration(invoke -> invoke.targetArn(targetBus).roleArn(roleArn))
                .transformer(forwardTransformer)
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
        return start(allowTarget, false);
    }

    private Scenario start(boolean allowTarget, boolean universal) {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String targetUrl = queue(sqs, "v2-role-target-" + suffix);
        String deadUrl = queue(sqs, "v2-role-dead-" + suffix);
        String targetArn = queueArn(targetUrl);
        String deadArn = queueArn(deadUrl);
        String roleName = "v2-role-" + suffix;
        String roleArn = role(roleName);
        String resources = allowTarget ? "\"" + targetArn + "\",\"" + deadArn + "\"" : "\"" + deadArn + "\"";
        iam.putRolePolicy(r -> r.roleName(roleName).policyName("send").policyDocument("{\"Version\":\"2012-10-17\","
                + "\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"sqs:SendMessage\",\"Resource\":["
                + resources + "]}]}"));
        cleanup.register(() -> iam.deleteRolePolicy(r -> r.roleName(roleName).policyName("send")));
        String bus = bus(events, "v2-role-" + suffix);
        String subscriberArn = events.createSubscriber(r -> {
            r.name("role-" + suffix).eventBusArn(bus)
                    .retryPolicy(policy -> policy.maxRetryAttempts(0))
                    .onFailureConfiguration(failure -> failure.arn(deadArn));
            if (universal) {
                r.invokeConfiguration(invoke -> invoke.targetArn(UNIVERSAL_TARGET).roleArn(roleArn)
                                .universalTargetParameters(parameters -> parameters.input("{\"QueueUrl\":\""
                                        + targetUrl + "\",\"MessageBody\":\"sent\"}")))
                        .batchConfiguration(batch -> batch.maxBatchSize(1).maxBatchWindowInSeconds(0));
            } else {
                r.invokeConfiguration(invoke -> invoke.targetArn(targetArn).roleArn(roleArn));
            }
        }).subscriberArn();
        cleanup.register(() -> events.deleteSubscriber(r -> r.subscriberArn(subscriberArn)));
        iam.updateAssumeRolePolicy(r -> r.roleName(roleName).policyDocument(trust(subscriberArn)));
        return new Scenario(targetUrl, targetArn, deadUrl, roleName, roleArn, bus);
    }

    private String queue(SqsClient client, String name) {
        String url = client.createQueue(r -> r.queueName(name)).queueUrl();
        cleanup.register(() -> client.deleteQueue(r -> r.queueUrl(url)));
        return url;
    }

    private String bus(EventBridgeV2Client client, String name) {
        String arn = client.createEventBus(r -> r.name(name)).eventBusArn();
        cleanup.register(() -> client.deleteEventBus(r -> r.eventBusArn(arn)));
        return arn;
    }

    private String role(String roleName) {
        String arn = iam.createRole(r -> r.roleName(roleName).assumeRolePolicyDocument(trust(null))).role().arn();
        cleanup.register(() -> iam.deleteRole(r -> r.roleName(roleName)));
        return arn;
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
        setQueuePolicy(scenario, "Allow", principal);
    }

    private static void setQueuePolicy(Scenario scenario, String effect, String principal) {
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"" + effect
                + "\",\"Principal\":" + principal + ",\"Action\":\"sqs:SendMessage\",\"Resource\":\""
                + scenario.targetArn() + "\"}]}";
        sqs.setQueueAttributes(r -> r.queueUrl(scenario.targetUrl())
                .attributes(Map.of(QueueAttributeName.POLICY, policy)));
    }

    private static void put(Scenario scenario) {
        events.putEvents(r -> r.eventBusArn(scenario.bus()).entries(entry -> entry.source("com.shop")
                .detailType("Order Placed").detail("{\"id\":\"o-1\"}")));
    }

    /** Has SSM send the source bus of the scenario a Parameter Store Change event, and returns the parameter name. */
    private String putServiceEvent(Scenario scenario) {
        String name = scenario.roleName();
        String sourceArn = events.createEventSource(r -> r.name(name).eventBusArn(scenario.bus())
                .configuration(EventSourceConfiguration.fromAwsServiceEventsConfiguration(
                        service -> service.awsService("aws.ssm").pattern("{\"detail\":{\"name\":[\"/" + name
                                + "\"]}}")))).eventSourceArn();
        cleanup.register(() -> events.deleteEventSource(r -> r.eventSourceArn(sourceArn)));
        ssm.putParameter(r -> r.name("/" + name).value("v").type(ParameterType.STRING));
        cleanup.register(() -> ssm.deleteParameter(r -> r.name("/" + name)));
        return "/" + name;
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
