package io.floci.aws.services.scheduler;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PassedRoleLookups;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestChecks;
import io.floci.aws.core.common.SdkActionCaller;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.core.common.ServiceRegistry;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.services.batch.BatchTagHandler;
import io.floci.aws.services.cloudfront.CloudFrontService;
import io.floci.aws.services.cloudfront.model.Invalidation;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsJsonHandler;
import io.floci.aws.services.ecs.EcsJsonHandler;
import io.floci.aws.services.ecs.EcsService;
import io.floci.aws.services.ecs.container.HostVolumePolicy;
import io.floci.aws.services.ecs.model.CapacityProviderStrategyItem;
import io.floci.aws.services.ecs.model.ContainerOverride;
import io.floci.aws.services.ecs.model.KeyValuePair;
import io.floci.aws.services.ecs.model.LaunchType;
import io.floci.aws.services.ecs.model.RunTaskRequest;
import io.floci.aws.services.eventbridge.EventBridgeService;
import io.floci.aws.services.eventbridgev2.EventBridgeV2Service;
import io.floci.aws.services.eventbridgev2.EventBridgeV2Service.PutEventsResult;
import io.floci.aws.services.firehose.FirehoseService;
import io.floci.aws.services.firehose.model.Record;
import io.floci.aws.services.fis.FisService;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.kinesis.KinesisService;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.redshiftdata.RedshiftDataService;
import io.floci.aws.services.scheduler.model.AwsVpcConfiguration;
import io.floci.aws.services.scheduler.model.EcsParameters;
import io.floci.aws.services.scheduler.model.EventBridgeParameters;
import io.floci.aws.services.scheduler.model.EventBridgePutEventsV2Parameters;
import io.floci.aws.services.scheduler.model.EventBridgePutRawEventsParameters;
import io.floci.aws.services.scheduler.model.KinesisParameters;
import io.floci.aws.services.scheduler.model.NetworkConfiguration;
import io.floci.aws.services.scheduler.model.Schedule;
import io.floci.aws.services.scheduler.model.SqsParameters;
import io.floci.aws.services.scheduler.model.Target;
import io.floci.aws.services.sns.SnsJsonHandler;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.services.sqs.SqsJsonHandler;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.sqs.model.MessageAttributeValue;
import io.floci.aws.services.stepfunctions.StepFunctionsService;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.RoleAccessMocks;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static io.floci.aws.testing.TestPatterns.UUID_PATTERN;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalMatchers.aryEq;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class ScheduleInvokerTest {

    private static final String TOPIC_ARN = "arn:aws:sns:us-east-1:000000000000:repro-topic";
    private static final String STREAM_ARN = "arn:aws:kinesis:us-east-1:000000000000:stream/orders";
    private static final String DELIVERY_STREAM_ARN =
            "arn:aws:firehose:us-east-1:000000000000:deliverystream/orders";
    private static final Instant SCHEDULED_AT = Instant.parse("2026-04-21T09:17:54Z");
    private static final String EXECUTION_ID = "0b6b2092-d7c9-4f14-84d1-d57ac8fab3ce";

    private SqsService sqsService;
    private SqsJsonHandler sqsJson;
    private LambdaService lambdaService;
    private SnsService snsService;
    private EventBridgeService eventBridgeService;
    private EventBridgeV2Service eventBridgeV2Service;
    private EcsService ecsService;
    private StepFunctionsService stepFunctionsService;
    private KinesisService kinesisService;
    private FirehoseService firehoseService;
    private RedshiftDataService redshiftDataService;
    private CloudWatchMetricsJsonHandler cloudWatchJson;
    private SnsJsonHandler snsJson;
    private BatchTagHandler batchTags;
    private FisService fisService;
    private CloudFrontService cloudFrontService;
    private SchedulerExecutionRole executionRole;
    private ScheduleInvoker invoker;

    @BeforeEach
    void setUp() {
        sqsService = mock(SqsService.class);
        sqsJson = mock(SqsJsonHandler.class);
        lambdaService = mock(LambdaService.class);
        snsService = mock(SnsService.class);
        eventBridgeService = mock(EventBridgeService.class);
        eventBridgeV2Service = mock(EventBridgeV2Service.class);
        ecsService = mock(EcsService.class);
        stepFunctionsService = mock(StepFunctionsService.class);
        kinesisService = mock(KinesisService.class);
        firehoseService = mock(FirehoseService.class);
        redshiftDataService = mock(RedshiftDataService.class);
        cloudWatchJson = mock(CloudWatchMetricsJsonHandler.class);
        snsJson = mock(SnsJsonHandler.class);
        batchTags = mock(BatchTagHandler.class);
        fisService = mock(FisService.class);
        cloudFrontService = mock(CloudFrontService.class);
        executionRole = mock(SchedulerExecutionRole.class);
        when(executionRole.assumeRefusal(any())).thenReturn(Optional.empty());
        when(executionRole.refusal(any(), anyString(), any(), anyString())).thenReturn(Optional.empty());
        invoker = invokerWithRedshiftEnabled(true, true);
    }

    private ScheduleInvoker invokerWithRedshiftEnabled(boolean redshiftEnabled, boolean redshiftDataEnabled) {
        return invoker(redshiftEnabled, redshiftDataEnabled, new RegionResolver("us-east-1", "000000000000"));
    }

    private ScheduleInvoker invoker(boolean redshiftEnabled, boolean redshiftDataEnabled,
                                    RegionResolver regionResolver) {
        return invoker(regionResolver, redshiftEnabled && redshiftDataEnabled ? Set.of() : Set.of("redshift-data"));
    }

    private ScheduleInvoker invoker(RegionResolver regionResolver, Set<String> disabledServices) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.baseUrl()).thenReturn("http://localhost:4566");
        ServiceRegistry serviceRegistry = mock(ServiceRegistry.class);
        when(serviceRegistry.isServiceEnabled(anyString()))
                .thenAnswer(call -> !disabledServices.contains(call.<String>getArgument(0)));
        return new ScheduleInvoker(sqsService, sqsJson, lambdaService, snsService,
                eventBridgeService, eventBridgeV2Service, ecsService,
                new EcsJsonHandler(ecsService, JacksonConfig.jsonMapper(), new HostVolumePolicy(config)),
                stepFunctionsService, kinesisService, firehoseService, redshiftDataService, cloudWatchJson,
                snsJson, batchTags, fisService, cloudFrontService,
                JacksonConfig.jsonMapper(), config, regionResolver, serviceRegistry, executionRole,
                mock(SdkActionCaller.class));
    }

    /** Delivers one occurrence of a schedule in {@code region} whose target is {@code target}. */
    private String invoke(Target target, String region) {
        return invoker.invoke(scheduleIn(region, target), SCHEDULED_AT);
    }

    private String materializeRequest(Target target, String region) {
        return invoker.materializeRequest(scheduleIn(region, target), SCHEDULED_AT);
    }

    private static Schedule scheduleIn(String region, Target target) {
        Schedule schedule = new Schedule();
        schedule.setName("test-schedule");
        schedule.setGroupName("default");
        schedule.setArn("arn:aws:scheduler:" + region + ":000000000000:schedule/default/test-schedule");
        schedule.setTarget(target);
        return schedule;
    }

    @Test
    void aScheduleWithoutAnArnLivesInTheDeploymentDefaultRegion() throws Exception {
        ScheduleInvoker chinaInvoker = invoker(true, true, new RegionResolver("cn-north-1", "000000000000"));
        Target target = new Target();
        target.setArn("arn:aws:scheduler:::aws-sdk:sqs:sendMessage");
        target.setRoleArn("arn:aws:iam::000000000000:role/x");
        target.setInput("{\"QueueUrl\":\"http://localhost:4566/000000000000/q\",\"MessageBody\":\"hi\"}");
        Schedule schedule = new Schedule();
        schedule.setTarget(target);

        chinaInvoker.invoke(schedule, SCHEDULED_AT);
        verify(sqsJson).handle(eq("SendMessage"), any(), eq("cn-north-1"));

        schedule.setArn("arn:aws:scheduler:eu-west-1:000000000000:schedule/default/nightly");
        chinaInvoker.invoke(schedule, SCHEDULED_AT);
        verify(sqsJson).handle(eq("SendMessage"), any(), eq("eu-west-1"));
    }

    @Test
    void universalSnsPublishForwardsMessageAttributes() {
        Target target = new Target();
        target.setArn("arn:aws:scheduler:::aws-sdk:sns:publish");
        target.setRoleArn("arn:aws:iam::000000000000:role/x");
        target.setInput("{\"TopicArn\":\"" + TOPIC_ARN + "\","
                + "\"Message\":\"{}\","
                + "\"Subject\":\"my-subject\","
                + "\"MessageAttributes\":{"
                + "\"EventName\":{\"DataType\":\"String\",\"StringValue\":\"my-subject\"}"
                + "}}");

        invoke(target, "us-east-1");

        verify(snsService).publish(
                eq(TOPIC_ARN), isNull(), isNull(),
                eq("{}"), eq("my-subject"),
                argThat((Map<String, MessageAttributeValue> attrs) ->
                        attrs != null
                        && attrs.containsKey("EventName")
                        && "my-subject".equals(attrs.get("EventName").getStringValue())
                        && "String".equals(attrs.get("EventName").getDataType())),
                isNull(), isNull(), eq("us-east-1"));
    }

    @Test
    void templatedTargetWithoutInputDeliversTheDefaultScheduledEvent() {
        // Repro from floci-io/floci#3951: a templated target created without Input must receive
        // Scheduler's default notification, not "{}".
        Target target = new Target();
        target.setArn("arn:aws:sqs:eu-central-1:000000000000:no-input");
        target.setRoleArn("arn:aws:iam::000000000000:role/scheduler-role");

        invoker.invoke(scheduleIn("eu-central-1", target), Instant.parse("2024-11-07T22:05:00Z"), EXECUTION_ID, 1);

        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(sqsService).sendMessage(eq("http://localhost:4566/000000000000/no-input"), body.capture(),
                isNull(), isNull(), isNull(), eq("eu-central-1"));
        assertDefaultScheduledEvent(body.getValue(), "eu-central-1", "2024-11-07T22:05:00Z");
    }

    /**
     * Asserts that {@code delivered} is the default notification Scheduler sends when a templated
     * target has no Input. The expected shape is the event captured from a real invocation in
     * aws/aws-lambda-dotnet#1864 (note {@code detail} is the string "{}"), under the execution id.
     */
    private static void assertDefaultScheduledEvent(String delivered, String region, String time) {
        assertEquals("{\"version\":\"0\",\"id\":\"" + EXECUTION_ID + "\","
                + "\"detail-type\":\"Scheduled Event\",\"source\":\"aws.scheduler\","
                + "\"account\":\"000000000000\",\"time\":\"" + time + "\",\"region\":\"" + region + "\","
                + "\"resources\":[\"arn:aws:scheduler:" + region + ":000000000000:schedule/default/test-schedule\"],"
                + "\"detail\":\"{}\"}", delivered);
    }

    @Test
    void materializesSqsRequestForDeadLetterBody() {
        Target target = new Target();
        target.setArn("arn:aws:sqs:us-east-1:000000000000:queue");
        target.setInput("payload");

        assertEquals("{\"MessageBody\":\"payload\",\"QueueUrl\":\"http://localhost:4566/000000000000/queue\"}",
                materializeRequest(target, "us-east-1"));
    }

    // AWS writes each target's SDK request with its members in alphabetical order.

    @Test
    void materializesFifoSqsRequestWithTheGroupIdBeforeTheQueueUrl() {
        Target target = new Target();
        target.setArn("arn:aws:sqs:us-east-1:000000000000:queue.fifo");
        target.setInput("payload");
        target.setSqsParameters(new SqsParameters("g1"));

        assertEquals("{\"MessageBody\":\"payload\",\"MessageGroupId\":\"g1\","
                + "\"QueueUrl\":\"http://localhost:4566/000000000000/queue.fifo\"}",
                materializeRequest(target, "us-east-1"));
    }

    @Test
    void materializesEcsRunTaskRequestWithoutUnsetSecurityGroups() {
        Target target = new Target();
        target.setArn("arn:aws:ecs:us-east-1:000000000000:cluster/proof");
        EcsParameters ecsParameters = new EcsParameters();
        ecsParameters.setTaskDefinitionArn("arn:aws:ecs:us-east-1:000000000000:task-definition/proof:1");
        AwsVpcConfiguration vpc = new AwsVpcConfiguration();
        vpc.setSubnets(List.of("subnet-a"));
        NetworkConfiguration network = new NetworkConfiguration();
        network.setAwsvpcConfiguration(vpc);
        ecsParameters.setNetworkConfiguration(network);
        target.setEcsParameters(ecsParameters);

        assertEquals("{\"Cluster\":\"arn:aws:ecs:us-east-1:000000000000:cluster/proof\",\"Count\":1,"
                + "\"NetworkConfiguration\":{\"AwsvpcConfiguration\":{\"Subnets\":[\"subnet-a\"]}},"
                + "\"StartedBy\":\"chronos-schedule/test-schedule\","
                + "\"TaskDefinition\":\"arn:aws:ecs:us-east-1:000000000000:task-definition/proof:1\"}",
                materializeRequest(target, "us-east-1"));
    }

    @Test
    void materializesLambdaInvokeRequestForDeadLetterBody() {
        Target target = new Target();
        target.setArn("arn:aws:lambda:us-east-1:000000000000:function:my-func");
        target.setInput("{\"hello\":\"world\"}");

        assertEquals("{\"FunctionName\":\"arn:aws:lambda:us-east-1:000000000000:function:my-func\","
                + "\"InvocationType\":\"Event\",\"Payload\":\"{\\\"hello\\\":\\\"world\\\"}\"}",
                materializeRequest(target, "us-east-1"));
    }

    @Test
    void materializesSnsPublishRequestForDeadLetterBody() {
        Target target = new Target();
        target.setArn(TOPIC_ARN);
        target.setInput("plain text");

        assertEquals("{\"Message\":\"plain text\",\"TopicArn\":\"" + TOPIC_ARN + "\"}",
                materializeRequest(target, "us-east-1"));
    }

    @Test
    void materializesStepFunctionsStartExecutionRequestForDeadLetterBody() {
        Target target = new Target();
        target.setArn("arn:aws:states:eu-west-1:000000000000:stateMachine:scheduled-workflow");
        target.setInput("{\"order\":{\"id\":42}}");

        assertEquals("{\"Input\":\"{\\\"order\\\":{\\\"id\\\":42}}\","
                + "\"Name\":\"" + EXECUTION_ID + "\","
                + "\"StateMachineArn\":\"arn:aws:states:eu-west-1:000000000000:stateMachine:scheduled-workflow\"}",
                invoker.materializeRequest(scheduleIn("us-east-1", target), SCHEDULED_AT, EXECUTION_ID, 1));
    }

    @Test
    void materializesEventBridgePutEventsRequestForDeadLetterBody() {
        Target target = new Target();
        target.setArn("arn:aws:events:us-east-1:000000000000:event-bus/my-bus");
        target.setInput("{\"hello\":\"world\"}");
        target.setEventBridgeParameters(new EventBridgeParameters("Order Placed", "my.app"));

        assertEquals("{\"Entries\":[{\"Detail\":\"{\\\"hello\\\":\\\"world\\\"}\",\"DetailType\":\"Order Placed\","
                + "\"EventBusName\":\"arn:aws:events:us-east-1:000000000000:event-bus/my-bus\",\"Source\":\"my.app\"}]}",
                materializeRequest(target, "us-east-1"));
    }

    private static final String V2_BUS_ARN =
            "arn:aws:events:us-east-1:000000000000:event-busv2/orders/a1b2c3d4e5f6g7h8i9j0k1l2m";

    private static Target v2BusTarget(String input) {
        Target target = new Target();
        target.setArn(V2_BUS_ARN);
        target.setInput(input);
        return target;
    }

    private static PutEventsResult published() {
        return new PutEventsResult("e", "1", "PUBLISHED", null, null);
    }

    @Test
    void anEventBridgeV2BusTargetPutsAnEvent() {
        when(eventBridgeV2Service.putEvents(any(), anyString())).thenReturn(List.of(published()));
        Target target = v2BusTarget(null);
        target.setEventBridgePutEventsV2Parameters(new EventBridgePutEventsV2Parameters(
                "d <aws.scheduler.scheduled-time>", "s.<aws.scheduler.attempt-number>"));

        String sent = invoker.invoke(scheduleIn("us-east-1", target), SCHEDULED_AT, EXECUTION_ID, 1);

        ArgumentCaptor<JsonNode> request = ArgumentCaptor.forClass(JsonNode.class);
        verify(eventBridgeV2Service).putEvents(request.capture(), eq("us-east-1"));
        String groupId = request.getValue().path("Entries").path(0).path("SystemMetadata").path("EventGroupId").asString();
        assertTrue(groupId.matches("[a-z2-7]{26}"), groupId);
        assertEquals("{\"Entries\":[{\"Detail\":\"{}\",\"DetailType\":\"d 2026-04-21T09:17:54Z\",\"Source\":\"s.1\","
                + "\"SystemMetadata\":{\"DeduplicationId\":\"" + EXECUTION_ID + "\",\"EventGroupId\":\"" + groupId
                + "\"}}],\"EventBusArn\":\"" + V2_BUS_ARN + "\"}", sent);
        assertEquals(sent, request.getValue().toString());
    }

    @Test
    void anEventBridgeV2BusTargetPutsARawEvent() throws Exception {
        when(eventBridgeV2Service.putRawEvents(any(), anyString())).thenReturn(List.of(published()));
        Target target = v2BusTarget("{\"a\": 1}");
        target.setEventBridgePutRawEventsParameters(new EventBridgePutRawEventsParameters(
                Map.of("run", "<aws.scheduler.execution-id>", "app", "shop")));

        String sent = invoker.invoke(scheduleIn("us-east-1", target), SCHEDULED_AT, EXECUTION_ID, 1);

        ArgumentCaptor<JsonNode> request = ArgumentCaptor.forClass(JsonNode.class);
        verify(eventBridgeV2Service).putRawEvents(request.capture(), eq("us-east-1"));
        JsonNode entry = request.getValue().path("Entries").path(0);
        assertEquals("{\"a\": 1}", new String(entry.path("Data").binaryValue(), StandardCharsets.UTF_8));
        assertEquals("{\"Entries\":[{\"Data\":\"{\\\"a\\\": 1}\",\"Metadata\":{\"app\":\"shop\",\"run\":\"" + EXECUTION_ID
                + "\"},\"SystemMetadata\":{\"ContentType\":\"application/json\",\"DeduplicationId\":\"" + EXECUTION_ID
                + "\",\"EventGroupId\":\"" + entry.path("SystemMetadata").path("EventGroupId").asString()
                + "\"}}],\"EventBusArn\":\"" + V2_BUS_ARN + "\"}", sent);
    }

    @Test
    void aNullMetadataValueIsLeftOutOfTheRawEvent() {
        Target target = v2BusTarget("{}");
        Map<String, String> metadata = new HashMap<>();
        metadata.put("app", "shop");
        metadata.put("none", null);
        target.setEventBridgePutRawEventsParameters(new EventBridgePutRawEventsParameters(metadata));

        assertTrue(materializeRequest(target, "us-east-1").contains("\"Metadata\":{\"app\":\"shop\"}"));
    }

    @Test
    void anEntryTheEventBridgeV2BusRefusesFailsTheDelivery() {
        when(eventBridgeV2Service.putEvents(any(), anyString())).thenReturn(List.of(
                new PutEventsResult(null, null, null, "MalformedDetail", "Detail is malformed.")));
        Target target = v2BusTarget("[1]");
        target.setEventBridgePutEventsV2Parameters(new EventBridgePutEventsV2Parameters("d", "s"));

        AwsException error = assertThrows(AwsException.class, () -> invoke(target, "us-east-1"));

        assertEquals("MalformedDetail", error.getErrorCode());
        assertEquals("Detail is malformed.", error.getMessage());
    }

    @Test
    void materializesEcsRunTaskRequestForDeadLetterBody() {
        Target target = new Target();
        target.setArn("arn:aws:ecs:us-east-1:000000000000:cluster/proof");
        EcsParameters ecsParameters = new EcsParameters();
        ecsParameters.setTaskDefinitionArn("arn:aws:ecs:us-east-1:000000000000:task-definition/proof:1");
        ecsParameters.setLaunchType("FARGATE");
        ecsParameters.setGroup("batch-group");
        ecsParameters.setTaskCount(2);
        AwsVpcConfiguration vpc = new AwsVpcConfiguration();
        vpc.setSubnets(List.of("subnet-a", "subnet-b"));
        vpc.setSecurityGroups(List.of("sg-a"));
        vpc.setAssignPublicIp("DISABLED");
        NetworkConfiguration network = new NetworkConfiguration();
        network.setAwsvpcConfiguration(vpc);
        ecsParameters.setNetworkConfiguration(network);
        target.setEcsParameters(ecsParameters);

        assertEquals("{\"Cluster\":\"arn:aws:ecs:us-east-1:000000000000:cluster/proof\",\"Count\":2,"
                + "\"Group\":\"batch-group\",\"LaunchType\":\"FARGATE\","
                + "\"NetworkConfiguration\":{\"AwsvpcConfiguration\":{\"AssignPublicIp\":\"DISABLED\","
                + "\"SecurityGroups\":[\"sg-a\"],\"Subnets\":[\"subnet-a\",\"subnet-b\"]}},"
                + "\"StartedBy\":\"chronos-schedule/test-schedule\","
                + "\"TaskDefinition\":\"arn:aws:ecs:us-east-1:000000000000:task-definition/proof:1\"}",
                materializeRequest(target, "us-east-1"));
    }

    @Test
    void materializesEcsOverridesWithSdkMemberNamesInAlphabeticalOrder() {
        Target target = ecsTarget();
        target.setInput("{\"memory\":\"512\",\"ephemeralStorage\":{\"sizeInGiB\":30},\"cpu\":\"256\","
                + "\"containerOverrides\":[{\"name\":\"app\",\"command\":[\"echo\",\"hi\"],"
                + "\"environment\":[{\"name\":\"RUN\",\"value\":\"<aws.scheduler.execution-id>\"},"
                + "{\"name\":\"A\",\"value\":\"1\"}]}]}");

        assertEquals("{\"Cluster\":\"arn:aws:ecs:us-east-1:000000000000:cluster/proof\",\"Count\":1,"
                + "\"Overrides\":{\"ContainerOverrides\":[{\"Command\":[\"echo\",\"hi\"],"
                + "\"Environment\":[{\"Name\":\"RUN\",\"Value\":\"" + EXECUTION_ID + "\"},"
                + "{\"Name\":\"A\",\"Value\":\"1\"}],\"Name\":\"app\"}],\"Cpu\":\"256\","
                + "\"EphemeralStorage\":{\"SizeInGiB\":30},\"Memory\":\"512\"},"
                + "\"StartedBy\":\"chronos-schedule/test-schedule\","
                + "\"TaskDefinition\":\"arn:aws:ecs:us-east-1:000000000000:task-definition/proof:1\"}",
                invoker.materializeRequest(scheduleIn("us-east-1", target), SCHEDULED_AT, EXECUTION_ID, 1));
    }

    @Test
    void materializesAnEmptyEcsInputAsEmptyOverrides() {
        Target target = ecsTarget();
        target.setInput("{}");

        assertEquals("{\"Cluster\":\"arn:aws:ecs:us-east-1:000000000000:cluster/proof\",\"Count\":1,"
                + "\"Overrides\":{},\"StartedBy\":\"chronos-schedule/test-schedule\","
                + "\"TaskDefinition\":\"arn:aws:ecs:us-east-1:000000000000:task-definition/proof:1\"}",
                materializeRequest(target, "us-east-1"));
    }

    @Test
    void materializesAnEventBusTargetWithoutInputWithAnEmptyDetail() {
        Target target = new Target();
        target.setArn("arn:aws:events:us-east-1:000000000000:event-bus/my-bus");

        assertEquals("{\"Entries\":[{\"Detail\":\"{}\",\"DetailType\":\"Scheduled Event\","
                + "\"EventBusName\":\"arn:aws:events:us-east-1:000000000000:event-bus/my-bus\","
                + "\"Source\":\"aws.scheduler\"}]}",
                materializeRequest(target, "us-east-1"));
    }

    @Test
    void sendsANullSubnetToEcsAsStored() {
        Target target = ecsTarget();
        AwsVpcConfiguration vpc = new AwsVpcConfiguration();
        vpc.setSubnets(Arrays.asList(null, "subnet-0a"));
        NetworkConfiguration network = new NetworkConfiguration();
        network.setAwsvpcConfiguration(vpc);
        target.getEcsParameters().setNetworkConfiguration(network);

        assertTrue(materializeRequest(target, "us-east-1").contains("\"Subnets\":[null,\"subnet-0a\"]"));
        invoke(target, "us-east-1");
        assertEquals(Arrays.asList(null, "subnet-0a"),
                deliveredRunTask("us-east-1").getNetworkConfiguration().getAwsvpcConfiguration().getSubnets());
    }

    @Test
    void cutsAnEcsStartedByToThirtySixCharacters() {
        Schedule schedule = scheduleIn("us-east-1", ecsTarget());
        schedule.setName("a-schedule-name-longer-than-ecs-takes");

        assertTrue(invoker.materializeRequest(schedule, SCHEDULED_AT)
                .contains("\"StartedBy\":\"chronos-schedule/a-schedule-name-lon\""));
        invoker.invoke(schedule, SCHEDULED_AT);
        assertEquals("chronos-schedule/a-schedule-name-lon", deliveredRunTask("us-east-1").getStartedBy());
    }

    private static Target ecsTarget() {
        Target target = new Target();
        target.setArn("arn:aws:ecs:us-east-1:000000000000:cluster/proof");
        EcsParameters ecsParameters = new EcsParameters();
        ecsParameters.setTaskDefinitionArn("arn:aws:ecs:us-east-1:000000000000:task-definition/proof:1");
        target.setEcsParameters(ecsParameters);
        return target;
    }

    @Test
    void universalSnsPublishForwardsBinaryMessageAttributes() {
        Target target = new Target();
        target.setArn("arn:aws:scheduler:::aws-sdk:sns:publish");
        target.setRoleArn("arn:aws:iam::000000000000:role/x");
        // "aGVsbG8=" is base64 for "hello"
        target.setInput("{\"TopicArn\":\"" + TOPIC_ARN + "\","
                + "\"Message\":\"payload\","
                + "\"MessageAttributes\":{"
                + "\"BinAttr\":{\"DataType\":\"Binary\",\"BinaryValue\":\"aGVsbG8=\"}"
                + "}}");

        invoke(target, "us-east-1");

        verify(snsService).publish(
                eq(TOPIC_ARN), isNull(), isNull(),
                eq("payload"), isNull(),
                argThat((Map<String, MessageAttributeValue> attrs) ->
                        attrs != null
                        && attrs.containsKey("BinAttr")
                        && "Binary".equals(attrs.get("BinAttr").getDataType())
                        && Arrays.equals("hello".getBytes(), attrs.get("BinAttr").getBinaryValue())),
                isNull(), isNull(), eq("us-east-1"));
    }

    @Test
    void universalSnsPublishWithNoMessageAttributesPassesNullOrEmpty() {
        Target target = new Target();
        target.setArn("arn:aws:scheduler:::aws-sdk:sns:publish");
        target.setRoleArn("arn:aws:iam::000000000000:role/x");
        target.setInput("{\"TopicArn\":\"" + TOPIC_ARN + "\",\"Message\":\"hello\"}");

        invoke(target, "us-east-1");

        verify(snsService).publish(eq(TOPIC_ARN), isNull(), isNull(),
                eq("hello"), isNull(),
                argThat(attrs -> attrs == null || attrs.isEmpty()),
                isNull(), isNull(), eq("us-east-1"));
    }

    @Test
    void universalSnsPublishReadsTopicArnAndMessageFromInput() {
        Target target = new Target();
        target.setArn("arn:aws:scheduler:::aws-sdk:sns:publish");
        target.setRoleArn("arn:aws:iam::000000000000:role/x");
        target.setInput("{\"TopicArn\":\"" + TOPIC_ARN + "\",\"Message\":\"scheduled-universal-target\"}");

        invoke(target, "us-east-1");

        // The real TopicArn from Input must be used, NOT the universal-target ARN.
        verify(snsService).publish(eq(TOPIC_ARN), isNull(), isNull(),
                eq("scheduled-universal-target"), isNull(),
                argThat(attrs -> attrs == null || attrs.isEmpty()),
                isNull(), isNull(), eq("us-east-1"));
        verify(snsService, never()).publish(eq("arn:aws:scheduler:::aws-sdk:sns:publish"),
                any(), any(), any(), any());
    }

    private JsonNode sentRequest() throws Exception {
        ArgumentCaptor<JsonNode> request = ArgumentCaptor.forClass(JsonNode.class);
        verify(sqsJson).handle(eq("SendMessage"), request.capture(), eq("us-east-1"));
        return request.getValue();
    }

    @Test
    void universalSqsSendMessagePassesTheInputToTheSqsJsonHandler() throws Exception {
        String input = "{\"QueueUrl\":\"http://localhost:4566/000000000000/q.fifo\","
                + "\"MessageBody\":\"hi\",\"MessageGroupId\":\"g1\","
                + "\"MessageDeduplicationId\":\"dedup-1\",\"DelaySeconds\":5,"
                + "\"MessageSystemAttributes\":{\"AWSTraceHeader\":{\"DataType\":\"String\","
                + "\"StringValue\":\"Root=1-5759e988-bd862e3fe1be46a994272793\"}}}";
        Target target = new Target();
        target.setArn("arn:aws:scheduler:::aws-sdk:sqs:sendMessage");
        target.setRoleArn("arn:aws:iam::000000000000:role/x");
        target.setInput(input);

        invoke(target, "us-east-1");

        assertEquals(JacksonConfig.jsonMapper().readTree(input), sentRequest());
        verify(sqsService, never()).sendMessage(anyString(), anyString(), any(), any(), any(), any(), anyString());
    }

    @Test
    void universalSqsSendMessageEncodesBinaryValuesSoTheHandlerDecodesToTheirText() throws Exception {
        String input = "{\"QueueUrl\":\"http://localhost:4566/000000000000/q\","
                + "\"MessageBody\":\"hi\","
                + "\"MessageAttributes\":{"
                + "\"StringAttr\":{\"DataType\":\"String.Custom\",\"StringValue\":\"value\"},"
                + "\"BinaryAttr\":{\"DataType\":\"Binary.Custom\",\"BinaryValue\":\"aGVsbG8=\"}},"
                + "\"MessageSystemAttributes\":{"
                + "\"AWSTraceHeader\":{\"DataType\":\"Binary\",\"BinaryValue\":\"aGVsbG8=\"}}}";
        Target target = new Target();
        target.setArn("arn:aws:scheduler:::aws-sdk:sqs:sendMessage");
        target.setRoleArn("arn:aws:iam::000000000000:role/x");
        target.setInput(input);
        String encoded = Base64.getEncoder().encodeToString("aGVsbG8=".getBytes(StandardCharsets.UTF_8));

        invoke(target, "us-east-1");

        JsonNode request = sentRequest();
        assertEquals("value", request.path("MessageAttributes").path("StringAttr").path("StringValue").asString());
        assertEquals("String.Custom", request.path("MessageAttributes").path("StringAttr").path("DataType").asString());
        assertEquals(encoded, request.path("MessageAttributes").path("BinaryAttr").path("BinaryValue").asString());
        assertEquals(encoded,
                request.path("MessageSystemAttributes").path("AWSTraceHeader").path("BinaryValue").asString());
        assertEquals(input, target.getInput());
    }

    @Test
    void universalSqsSendMessageFailureReachesTheCallerUnchanged() throws Exception {
        AwsException refused = new AwsException("AWS.SimpleQueueService.UnsupportedOperation",
                "Message attribute list values in SendMessage operation are not supported.", 400);
        when(sqsJson.handle(eq("SendMessage"), any(), eq("us-east-1"))).thenThrow(refused);
        Target target = new Target();
        target.setArn("arn:aws:scheduler:::aws-sdk:sqs:sendMessage");
        target.setRoleArn("arn:aws:iam::000000000000:role/x");
        target.setInput("{\"QueueUrl\":\"http://localhost:4566/000000000000/q\",\"MessageBody\":\"hi\"}");

        AwsException thrown = assertThrows(AwsException.class, () -> invoke(target, "us-east-1"));

        assertSame(refused, thrown);
    }

    @ParameterizedTest
    @CsvSource({
            "sns:publish,sns:Publish,AuthorizationError,403,SNS:Publish",
            "sqs:sendMessage,sqs:SendMessage,AccessDenied,403,sqs:sendmessage",
            "lambda:invoke,lambda:Invoke,AccessDeniedException,400,lambda:Invoke",
            "sfn:startExecution,states:StartExecution,AccessDeniedException,400,states:StartExecution",
            "cloudwatch:putMetricData,cloudwatch:PutMetricData,AccessDenied,400,cloudwatch:PutMetricData",
            "sns:tagResource,sns:TagResource,AuthorizationError,403,SNS:TagResource",
            "batch:tagResource,batch:TagResource,AccessDeniedException,400,batch:TagResource",
            "fis:tagResource,fis:TagResource,AccessDeniedException,400,fis:TagResource",
            "fis:startExperiment,fis:StartExperiment,AccessDeniedException,400,fis:StartExperiment",
            "cloudfront:createInvalidation,cloudfront:CreateInvalidation,AccessDenied,403,"
                    + "cloudfront:CreateInvalidation",
            "redshiftdata:executeStatement,redshift-data:ExecuteStatement,AccessDeniedException,400,"
                    + "redshift-data:ExecuteStatement",
            "redshiftdata:batchExecuteStatement,redshift-data:BatchExecuteStatement,AccessDeniedException,400,"
                    + "redshift-data:BatchExecuteStatement"})
    void universalTargetRefusedByTheExecutionRoleFailsWithTheServicesErrorAndCallsNothing(
            String action, String operation, String code, int status, String spelled) {
        when(executionRole.refusal(any(), eq(operation), any(), eq("us-east-1")))
                .thenReturn(Optional.of("User: r is not authorized to perform: " + operation + " on resource: x "
                        + "because no identity-based policy allows the " + operation + " action"));

        AwsException failure = assertThrows(AwsException.class,
                () -> invoke(universalTarget(action, "{}"), "us-east-1"));

        assertEquals(code, failure.getErrorCode());
        assertEquals(status, failure.getHttpStatus());
        assertEquals("User: r is not authorized to perform: " + spelled + " on resource: x "
                + "because no identity-based policy allows the " + spelled + " action", failure.getMessage());
        verifyNoInteractions(sqsService, sqsJson, lambdaService, snsService, stepFunctionsService,
                redshiftDataService, cloudWatchJson, snsJson, batchTags, fisService, cloudFrontService);
    }

    @Test
    void universalStepFunctionsCheckReadsTheLowerCamelStateMachineArn() {
        String arn = "arn:aws:states:us-east-1:000000000000:stateMachine:m";

        invoke(universalTarget("sfn:startExecution", "{\"StateMachineArn\":\"" + arn + "\"}"), "us-east-1");

        ArgumentCaptor<SentRequest> request = ArgumentCaptor.forClass(SentRequest.class);
        verify(executionRole).refusal(any(), eq("states:StartExecution"), request.capture(), eq("us-east-1"));
        assertEquals(arn, request.getValue().body().path("stateMachineArn").asString());
    }

    @Test
    void universalBatchTagCheckReadsTheLowerCamelResourceArnAndTags() {
        String arn = "arn:aws:batch:us-east-1:000000000000:job-queue/q";
        when(batchTags.tagsBodyKey()).thenReturn("tags");

        invoke(universalTarget("batch:tagResource", "{\"ResourceArn\":\"" + arn + "\",\"Tags\":{\"k\":\"v\"}}"),
                "us-east-1");

        ArgumentCaptor<SentRequest> request = ArgumentCaptor.forClass(SentRequest.class);
        verify(executionRole).refusal(any(), eq("batch:TagResource"), request.capture(), eq("us-east-1"));
        assertEquals(arn, request.getValue().body().path("resourceArn").asString());
        assertEquals("v", request.getValue().body().path("tags").path("k").asString());
    }

    @Test
    void universalFisStartExperimentCheckReadsTheLowerCamelTemplateId() {
        invoke(universalTarget("fis:startExperiment", "{\"ExperimentTemplateId\":\"EXT1\"}"), "us-east-1");

        ArgumentCaptor<SentRequest> request = ArgumentCaptor.forClass(SentRequest.class);
        verify(executionRole).refusal(any(), eq("fis:StartExperiment"), request.capture(), eq("us-east-1"));
        assertEquals("EXT1", request.getValue().body().path("experimentTemplateId").asString());
    }

    @Test
    void universalSnsPublishChecksTheRoleInTheTopicsRegion() {
        String topicArn = "arn:aws:sns:us-west-2:000000000000:t";

        invoke(universalTarget("sns:publish", "{\"TopicArn\":\"" + topicArn + "\",\"Message\":\"m\"}"),
                "us-east-1");

        verify(executionRole).refusal(any(), eq("sns:Publish"), any(), eq("us-west-2"));
    }

    @Test
    void universalTargetWhoseRoleSchedulerMayNotAssumeCallsNothingAndAsksNoRefusal() {
        when(executionRole.assumeRefusal(any())).thenReturn(Optional.of("The role does not trust Scheduler."));

        invoke(universalTarget("lambda:invoke", "{\"FunctionName\":\"fn\"}"), "us-east-1");

        verify(executionRole, never()).refusal(any(), anyString(), any(), anyString());
        verifyNoInteractions(lambdaService);
    }

    private Target universalTarget(String action, String input) {
        Target target = new Target();
        target.setArn("arn:aws:scheduler:::aws-sdk:" + action);
        target.setRoleArn("arn:aws:iam::000000000000:role/x");
        target.setInput(input);
        return target;
    }

    @Test
    void universalLambdaInvokeSendsThePayloadBytesAsAnEvent() {
        invoke(universalTarget("lambda:invoke",
                "{\"FunctionName\":\"fn\",\"Qualifier\":\"$LATEST\",\"Payload\":\"{\\\"m\\\":\\\"L1\\\"}\"}"),
                "us-west-2");

        verify(lambdaService).invoke(eq("us-west-2"), eq("fn"), eq("$LATEST"),
                aryEq("{\"m\":\"L1\"}".getBytes(StandardCharsets.UTF_8)), eq(InvocationType.Event));
    }

    @Test
    void universalLambdaInvokeWithoutPayloadSendsEmptyBytes() {
        invoke(universalTarget("lambda:invoke", "{\"FunctionName\":\"fn\"}"), "us-east-1");

        verify(lambdaService).invoke(eq("us-east-1"), eq("fn"), isNull(), aryEq(new byte[0]),
                eq(InvocationType.Event));
    }

    @Test
    void universalLambdaInvokeFailureReachesTheCallerUnchanged() {
        AwsException refused = new AwsException("ResourceNotFoundException", "Function not found: x", 404);
        when(lambdaService.invoke(anyString(), anyString(), any(), any(), any())).thenThrow(refused);

        AwsException thrown = assertThrows(AwsException.class,
                () -> invoke(universalTarget("lambda:invoke", "{\"FunctionName\":\"fn\"}"), "us-east-1"));

        assertSame(refused, thrown);
    }

    @Test
    void universalLambdaInvokeRefusesAPayloadThatIsNotJsonBeforeCallingLambda() {
        AwsException thrown = assertThrows(AwsException.class,
                () -> invoke(universalTarget("lambda:invoke", "{\"FunctionName\":\"fn\",\"Payload\":\"x\"}"),
                        "us-east-1"));

        assertEquals("InvalidRequestContentException", thrown.getErrorCode());
        assertEquals(400, thrown.getHttpStatus());
        verifyNoInteractions(lambdaService);
    }

    @Test
    void universalSfnStartExecutionPassesArnNameAndInput() {
        String arn = "arn:aws:states:us-east-1:000000000000:stateMachine:m";
        invoke(universalTarget("sfn:startExecution",
                "{\"StateMachineArn\":\"" + arn + "\",\"Name\":\"run-1\",\"Input\":\"{\\\"a\\\":1}\"}"),
                "us-east-1");

        verify(stepFunctionsService).startExecution(arn, "run-1", "{\"a\":1}", "us-east-1");
    }

    @Test
    void universalSfnStartExecutionWithoutNameAndInputPassesNulls() {
        String arn = "arn:aws:states:us-east-1:000000000000:stateMachine:m";
        invoke(universalTarget("sfn:startExecution", "{\"StateMachineArn\":\"" + arn + "\"}"), "us-east-1");

        verify(stepFunctionsService).startExecution(arn, null, null, "us-east-1");
    }

    @Test
    void universalCloudWatchPutMetricDataPassesTheInputToTheJsonHandler() throws Exception {
        String input = "{\"Namespace\":\"n\",\"MetricData\":[{\"MetricName\":\"m\",\"Value\":1.0}]}";
        invoke(universalTarget("cloudwatch:putMetricData", input), "us-west-2");

        ArgumentCaptor<JsonNode> request = ArgumentCaptor.forClass(JsonNode.class);
        verify(cloudWatchJson).handle(eq("PutMetricData"), request.capture(), eq("us-west-2"));
        assertEquals(JacksonConfig.jsonMapper().readTree(input), request.getValue());
    }

    @Test
    void universalCloudWatchPutMetricDataFailureReachesTheCallerUnchanged() {
        AwsException refused = new AwsException("MissingParameter", "At least one MetricDatum object must be present in the request.", 400);
        when(cloudWatchJson.handle(eq("PutMetricData"), any(), anyString())).thenThrow(refused);

        AwsException thrown = assertThrows(AwsException.class, () -> invoke(universalTarget(
                "cloudwatch:putMetricData", "{\"Namespace\":\"n\",\"MetricData\":[]}"), "us-east-1"));

        assertSame(refused, thrown);
    }

    @ParameterizedTest
    @CsvSource({"lambda:invoke,lambda", "sfn:startExecution,states", "cloudwatch:putMetricData,monitoring",
            "sns:tagResource,sns", "batch:tagResource,batch", "fis:tagResource,fis", "fis:startExperiment,fis",
            "cloudfront:createInvalidation,cloudfront"})
    void universalTargetFailsWithoutCallingTheServiceWhenItIsDisabled(String action, String service) {
        ScheduleInvoker disabledInvoker = invoker(new RegionResolver("us-east-1", "000000000000"), Set.of(service));

        AwsException failure = assertThrows(AwsException.class, () -> disabledInvoker.invoke(
                scheduleIn("us-east-1", universalTarget(action, "{}")), SCHEDULED_AT));

        assertEquals("ServiceNotAvailableException", failure.getErrorCode());
        assertEquals("Service " + service + " is not enabled.", failure.getMessage());
        verifyNoInteractions(lambdaService, stepFunctionsService, cloudWatchJson, snsJson, batchTags, fisService,
                cloudFrontService);
    }

    @Test
    void universalSnsTagResourcePassesTheInputToTheJsonHandler() throws Exception {
        String input = "{\"ResourceArn\":\"" + TOPIC_ARN + "\",\"Tags\":[{\"Key\":\"k\",\"Value\":\"v\"}]}";

        invoke(universalTarget("sns:tagResource", input), "us-east-1");

        ArgumentCaptor<JsonNode> request = ArgumentCaptor.forClass(JsonNode.class);
        verify(snsJson).handle(eq("TagResource"), request.capture(), eq("us-east-1"));
        assertEquals(JacksonConfig.jsonMapper().readTree(input), request.getValue());
    }

    @Test
    void universalBatchTagResourceTagsThroughTheBatchHandler() {
        String arn = "arn:aws:batch:us-east-1:000000000000:job-queue/q";
        when(batchTags.tagsBodyKey()).thenReturn("tags");

        invoke(universalTarget("batch:tagResource", "{\"ResourceArn\":\"" + arn + "\",\"Tags\":{\"k\":\"v\"}}"),
                "us-east-1");

        verify(batchTags).tagResource("us-east-1", arn, Map.of("k", "v"));
    }

    @Test
    void universalFisTagResourceTagsThroughTheFisService() {
        String arn = "arn:aws:fis:us-east-1:000000000000:experiment-template/EXT1";
        when(fisService.tagsBodyKey()).thenReturn("tags");

        invoke(universalTarget("fis:tagResource", "{\"ResourceArn\":\"" + arn + "\",\"Tags\":{\"k\":\"v\"}}"),
                "us-east-1");

        verify(fisService).tagResource("us-east-1", arn, Map.of("k", "v"));
    }

    @Test
    void universalFisStartExperimentSendsTheRequestInFisMemberNames() throws Exception {
        invoke(universalTarget("fis:startExperiment", "{\"ClientToken\":\"t\",\"ExperimentTemplateId\":\"EXT1\","
                + "\"ExperimentOptions\":{\"ActionsMode\":\"skip-all\"},\"Tags\":{\"Owner\":\"x\"}}"), "us-east-1");

        ArgumentCaptor<JsonNode> request = ArgumentCaptor.forClass(JsonNode.class);
        verify(fisService).startExperiment(eq("us-east-1"), request.capture());
        assertEquals(JacksonConfig.jsonMapper().readTree("{\"clientToken\":\"t\",\"experimentTemplateId\":\"EXT1\","
                + "\"experimentOptions\":{\"actionsMode\":\"skip-all\"},\"tags\":{\"Owner\":\"x\"}}"),
                request.getValue());
    }

    @Test
    void universalFisStartExperimentWithoutAClientTokenSendsAFreshOne() {
        invoke(universalTarget("fis:startExperiment", "{\"ExperimentTemplateId\":\"EXT1\"}"), "us-east-1");

        ArgumentCaptor<JsonNode> request = ArgumentCaptor.forClass(JsonNode.class);
        verify(fisService).startExperiment(eq("us-east-1"), request.capture());
        assertEquals("EXT1", request.getValue().path("experimentTemplateId").asString());
        String token = request.getValue().path("clientToken").asString();
        assertTrue(token.matches(UUID_PATTERN), token);
    }

    @Test
    void universalCloudFrontCreateInvalidationPassesTheCallerReferenceAndPaths() {
        invoke(universalTarget("cloudfront:createInvalidation", "{\"DistributionId\":\"E1\",\"InvalidationBatch\":"
                + "{\"CallerReference\":\"r\",\"Paths\":{\"Quantity\":2,\"Items\":[\"/a\",\"/b\"]}}}"), "us-east-1");

        verify(cloudFrontService).createInvalidation(eq("E1"), argThat(batch ->
                "r".equals(batch.get().getCallerReference())
                        && List.of("/a", "/b").equals(batch.get().getPaths())));
    }

    @Test
    void universalCloudFrontCreateInvalidationLeavesAWrongQuantityToTheService() {
        when(cloudFrontService.createInvalidation(anyString(), any())).thenAnswer(
                call -> call.<Supplier<Invalidation>>getArgument(1).get());

        AwsException thrown = assertThrows(AwsException.class, () -> invoke(universalTarget(
                "cloudfront:createInvalidation", "{\"DistributionId\":\"E1\",\"InvalidationBatch\":"
                        + "{\"CallerReference\":\"r\",\"Paths\":{\"Quantity\":2,\"Items\":[\"/a\"]}}}"), "us-east-1"));

        assertEquals("InconsistentQuantities", thrown.getErrorCode());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"DistributionId\":\"E1\"}", "{\"DistributionId\":\"E1\",\"InvalidationBatch\":null}"})
    void universalCloudFrontCreateInvalidationWithoutABatchNamesTheBatch(String input) {
        AwsException thrown = assertThrows(AwsException.class, () -> invoke(universalTarget(
                "cloudfront:createInvalidation", input), "us-east-1"));

        assertEquals("MalformedXML", thrown.getErrorCode());
        assertEquals("1 validation error detected: Value null at 'invalidationBatch' failed to satisfy constraint: "
                + "Member must not be null", thrown.getMessage());
        verifyNoInteractions(cloudFrontService);
    }

    @Test
    void universalCloudFrontCreateInvalidationFailureReachesTheCallerUnchanged() {
        AwsException missing = new AwsException("NoSuchDistribution", "The specified distribution does not exist.", 404);
        when(cloudFrontService.createInvalidation(anyString(), any())).thenThrow(missing);

        AwsException thrown = assertThrows(AwsException.class, () -> invoke(universalTarget(
                "cloudfront:createInvalidation", "{\"DistributionId\":\"E1\",\"InvalidationBatch\":"
                        + "{\"CallerReference\":\"r\",\"Paths\":{\"Quantity\":1,\"Items\":[\"/a\"]}}}"), "us-east-1"));

        assertSame(missing, thrown);
    }

    @Test
    void universalRedshiftDataExecuteStatementForwardsClusterRequestAndRegion() {
        Target target = new Target();
        target.setArn("arn:aws:scheduler:::aws-sdk:redshiftdata:executeStatement");
        target.setRoleArn("arn:aws:iam::000000000000:role/x");
        target.setInput("{\"ClusterIdentifier\":\"analytics\",\"Database\":\"dev\","
                + "\"DbUser\":\"admin\",\"Sql\":\"select 1\"}");

        invoke(target, "eu-west-1");

        ArgumentCaptor<JsonNode> request = ArgumentCaptor.forClass(JsonNode.class);
        verify(redshiftDataService).executeStatement(request.capture(), eq("eu-west-1"), eq("arn:aws:iam::000000000000:role/x"));
        assertEquals("select 1", request.getValue().path("Sql").asString());
        assertEquals("analytics", request.getValue().path("ClusterIdentifier").asString());
    }

    @Test
    void universalRedshiftDataExecuteStatementForwardsWorkgroupName() {
        Target target = new Target();
        target.setArn("arn:aws:scheduler:::aws-sdk:redshiftdata:executeStatement");
        target.setRoleArn("arn:aws:iam::000000000000:role/x");
        target.setInput("{\"WorkgroupName\":\"wg-1\",\"Database\":\"dev\",\"Sql\":\"select 1\"}");

        invoke(target, "us-east-1");

        ArgumentCaptor<JsonNode> request = ArgumentCaptor.forClass(JsonNode.class);
        verify(redshiftDataService).executeStatement(request.capture(), eq("us-east-1"), eq("arn:aws:iam::000000000000:role/x"));
        assertEquals("wg-1", request.getValue().path("WorkgroupName").asString());
        assertTrue(request.getValue().path("ClusterIdentifier").isMissingNode());
    }

    @Test
    void universalRedshiftDataBatchExecuteStatementForwardsSqls() {
        Target target = new Target();
        target.setArn("arn:aws:scheduler:::aws-sdk:redshiftdata:batchExecuteStatement");
        target.setRoleArn("arn:aws:iam::000000000000:role/x");
        target.setInput("{\"ClusterIdentifier\":\"analytics\",\"Database\":\"dev\","
                + "\"DbUser\":\"admin\",\"Sqls\":[\"select 1\",\"select 2\"]}");

        invoke(target, "us-east-1");

        ArgumentCaptor<JsonNode> request = ArgumentCaptor.forClass(JsonNode.class);
        verify(redshiftDataService).batchExecuteStatement(request.capture(), eq("us-east-1"), eq("arn:aws:iam::000000000000:role/x"));
        assertEquals(2, request.getValue().path("Sqls").size());
    }

    @Test
    void universalRedshiftDataRejectionPropagatesForRetryAndDeadLetterHandling() {
        Target target = new Target();
        target.setArn("arn:aws:scheduler:::aws-sdk:redshiftdata:executeStatement");
        target.setRoleArn("arn:aws:iam::000000000000:role/x");
        target.setInput("{\"Sql\":\"select 1\"}");
        when(redshiftDataService.executeStatement(any(JsonNode.class), anyString(), anyString()))
                .thenThrow(new AwsException("ValidationException", "no cluster", 400));

        assertThrows(AwsException.class, () -> invoke(target, "us-east-1"));
    }

    @Test
    void universalRedshiftDataDelegatesToSharedAdmission() {
        Target target = new Target();
        target.setArn("arn:aws:scheduler:::aws-sdk:redshiftdata:executeStatement");
        target.setRoleArn("arn:aws:iam::000000000000:role/x");
        target.setInput("{\"ClusterIdentifier\":\"analytics\",\"Database\":\"dev\",\"Sql\":\"select 1\"}");
        invoke(target, "us-east-1");
        verify(redshiftDataService).executeStatement(any(JsonNode.class), eq("us-east-1"),
                eq("arn:aws:iam::000000000000:role/x"));
    }

    @ParameterizedTest
    @CsvSource({"false,true", "true,false"})
    void universalRedshiftDataFailsWithoutCallingTheServiceWhenItIsDisabled(
            boolean redshiftEnabled, boolean redshiftDataEnabled) {
        Target target = new Target();
        target.setArn("arn:aws:scheduler:::aws-sdk:redshiftdata:executeStatement");
        target.setRoleArn("arn:aws:iam::000000000000:role/x");
        target.setInput("{\"ClusterIdentifier\":\"analytics\",\"Sql\":\"select 1\"}");
        ScheduleInvoker disabledInvoker = invokerWithRedshiftEnabled(redshiftEnabled, redshiftDataEnabled);

        AwsException failure = assertThrows(AwsException.class,
                () -> disabledInvoker.invoke(scheduleIn("us-east-1", target), SCHEDULED_AT));

        assertEquals("ServiceNotAvailableException", failure.getErrorCode());
        verifyNoInteractions(redshiftDataService);
    }

    @Test
    void universalRedshiftDataNonJsonInputFailsWithInvalidParameterValue() {
        Target target = new Target();
        target.setArn("arn:aws:scheduler:::aws-sdk:redshiftdata:executeStatement");
        target.setRoleArn("arn:aws:iam::000000000000:role/x");
        target.setInput("not json");

        AwsException failure = assertThrows(AwsException.class, () -> invoke(target, "us-east-1"));

        assertEquals("InvalidParameterValue", failure.getErrorCode());
        verifyNoInteractions(redshiftDataService);
    }

    @Test
    void universalRedshiftDataOtherActionsStayUnsupported() {
        Target target = new Target();
        target.setArn("arn:aws:scheduler:::aws-sdk:redshiftdata:describeStatement");
        target.setRoleArn("arn:aws:iam::000000000000:role/x");
        target.setInput("{\"Id\":\"stmt-1\"}");

        assertThrows(UnsupportedOperationException.class, () -> invoke(target, "us-east-1"));
        verifyNoInteractions(redshiftDataService);
    }

    @Test
    void universalSqsSendMessageUsesUtf8BytesOfRawBinaryValue() throws Exception {
        Target target = new Target();
        target.setArn("arn:aws:scheduler:::aws-sdk:sqs:sendMessage");
        target.setRoleArn("arn:aws:iam::000000000000:role/x");
        // Protobuf-like payload with control characters plus U+0080 and U+00FF, as JSON escapes
        target.setInput("{\"QueueUrl\":\"http://localhost:4566/000000000000/q\","
                + "\"MessageBody\":\"hi\","
                + "\"MessageAttributes\":{"
                + "\"BinaryAttr\":{\"DataType\":\"Binary\",\"BinaryValue\":\"\\nA\\u0080\\u0001\\u00ff\\u0000B\"}}}");

        invoke(target, "us-east-1");

        // Same bytes real AWS delivers for this Input: the UTF-8 encoding of the decoded JSON string
        byte[] expected = {0x0a, 0x41, (byte) 0xc2, (byte) 0x80, 0x01, (byte) 0xc3, (byte) 0xbf, 0x00, 0x42};
        String encoded = sentRequest().path("MessageAttributes").path("BinaryAttr").path("BinaryValue").asString();
        assertArrayEquals(expected, Base64.getDecoder().decode(encoded));
    }

    @Test
    void templatedFifoSqsHonorsSqsParametersMessageGroupId() {
        Target target = new Target();
        target.setArn("arn:aws:sqs:us-east-1:000000000000:test.fifo");
        target.setInput("{\"hello\":\"world\"}");
        target.setSqsParameters(new SqsParameters("group-7"));

        invoke(target, "us-east-1");

        verify(sqsService).sendMessage(anyString(), eq("{\"hello\":\"world\"}"), isNull(),
                eq("group-7"), isNull(), eq("us-east-1"));
    }

    @Test
    void lambdaTargetPreservesArnAccount() {
        String arn = "arn:aws:lambda:ap-south-1:100000000012:function:cross-account-function";
        Target target = new Target();
        target.setArn(arn);
        target.setInput("{\"detail\":{\"job\":\"workflow-recovery\"}}");

        invoke(target, "ap-south-1");

        verify(lambdaService).invokeArn(
                eq(arn),
                aryEq(
                        "{\"detail\":{\"job\":\"workflow-recovery\"}}".getBytes()),
                eq(InvocationType.Event));
    }

    @Test
    void directSnsTopicArnStillDelivers() {
        Target target = new Target();
        target.setArn(TOPIC_ARN);
        target.setInput("{\"hello\":\"world\"}");

        invoke(target, "us-east-1");

        verify(snsService).publish(eq(TOPIC_ARN), isNull(), eq("{\"hello\":\"world\"}"),
                eq("Scheduler"), eq("us-east-1"));
    }

    @Test
    void stateMachineTargetStartsExecutionWithInputAndArnRegion() {
        String stateMachineArn = "arn:aws:states:eu-west-1:000000000000:stateMachine:scheduled-workflow";
        String input = "{\"order\":{\"id\":42}}";
        Target target = new Target();
        target.setArn(stateMachineArn);
        target.setRoleArn("arn:aws:iam::000000000000:role/scheduler-role");
        target.setInput(input);

        invoker.invoke(scheduleIn("us-east-1", target), SCHEDULED_AT, EXECUTION_ID, 1);

        verify(stepFunctionsService).startExecution(stateMachineArn, EXECUTION_ID, input, "eu-west-1");
    }

    @Test
    void stateMachineTargetWithoutInputStartsExecutionWithTheDefaultScheduledEvent() {
        String stateMachineArn = "arn:aws:states:us-east-1:000000000000:stateMachine:scheduled-workflow";
        Target target = new Target();
        target.setArn(stateMachineArn);

        invoker.invoke(scheduleIn("us-east-1", target), SCHEDULED_AT, EXECUTION_ID, 1);

        ArgumentCaptor<String> input = ArgumentCaptor.forClass(String.class);
        verify(stepFunctionsService).startExecution(eq(stateMachineArn), eq(EXECUTION_ID), input.capture(),
                eq("us-east-1"));
        assertDefaultScheduledEvent(input.getValue(), "us-east-1", "2026-04-21T09:17:54Z");
    }

    @Test
    void stateMachineStartFailurePropagatesToSchedulerDeliveryHandling() {
        String stateMachineArn = "arn:aws:states:us-east-1:000000000000:stateMachine:missing";
        Target target = new Target();
        target.setArn(stateMachineArn);
        target.setInput("{}");
        when(stepFunctionsService.startExecution(eq(stateMachineArn), anyString(), eq("{}"), eq("us-east-1")))
                .thenThrow(new AwsException("StateMachineDoesNotExist", "State machine does not exist", 400));

        AwsException error = assertThrows(AwsException.class,
                () -> invoke(target, "us-east-1"));

        assertEquals("StateMachineDoesNotExist", error.getErrorCode());
    }

    @Test
    void qualifiedStateMachineTargetRemainsUnsupported() {
        Target target = new Target();
        target.setArn("arn:aws:states:us-east-1:000000000000:stateMachine:scheduled-workflow:PROD");

        assertThrows(UnsupportedOperationException.class,
                () -> invoke(target, "us-east-1"));
        verifyNoInteractions(stepFunctionsService);
    }

    @Test
    @SuppressWarnings("unchecked")
    void eventBusTargetUsesDeclaredDetailTypeAndSource() {
        Target target = new Target();
        target.setArn("arn:aws:events:us-east-1:000000000000:event-bus/my-bus");
        target.setInput("{\"hello\":\"world\"}");
        target.setEventBridgeParameters(new EventBridgeParameters("Order Placed", "my.app"));

        invoke(target, "us-east-1");

        ArgumentCaptor<List<Map<String, Object>>> captor = ArgumentCaptor.forClass(List.class);
        verify(eventBridgeService).putEvents(captor.capture(), eq("us-east-1"));
        Map<String, Object> entry = captor.getValue().get(0);
        assertEquals("arn:aws:events:us-east-1:000000000000:event-bus/my-bus", entry.get("EventBusName"));
        assertEquals("my.app", entry.get("Source"));
        assertEquals("Order Placed", entry.get("DetailType"));
        assertEquals("{\"hello\":\"world\"}", entry.get("Detail"));
    }

    @ParameterizedTest
    @ValueSource(strings = {" ", "{} {}", "[1]"})
    @SuppressWarnings("unchecked")
    void eventBusTargetSendsAnyJsonInputAsItsDetail(String input) {
        Target target = new Target();
        target.setArn("arn:aws:events:us-east-1:000000000000:event-bus/my-bus");
        target.setInput(input);

        invoke(target, "us-east-1");

        ArgumentCaptor<List<Map<String, Object>>> captor = ArgumentCaptor.forClass(List.class);
        verify(eventBridgeService).putEvents(captor.capture(), eq("us-east-1"));
        assertEquals(input, captor.getValue().get(0).get("Detail"));
    }

    @Test
    void aBlankDetailTypeIsSentAsStored() {
        Target target = new Target();
        target.setArn("arn:aws:events:us-east-1:000000000000:event-bus/my-bus");
        target.setEventBridgeParameters(new EventBridgeParameters(" ", "my.app"));

        assertTrue(materializeRequest(target, "us-east-1").contains("\"DetailType\":\" \""));
    }

    @Test
    @SuppressWarnings("unchecked")
    void eventBusTargetWithoutParametersFallsBackToDefaults() {
        Target target = new Target();
        target.setArn("arn:aws:events:us-east-1:000000000000:event-bus/my-bus");
        target.setInput("{\"hello\":\"world\"}");

        invoke(target, "us-east-1");

        ArgumentCaptor<List<Map<String, Object>>> captor = ArgumentCaptor.forClass(List.class);
        verify(eventBridgeService).putEvents(captor.capture(), eq("us-east-1"));
        Map<String, Object> entry = captor.getValue().get(0);
        assertEquals("aws.scheduler", entry.get("Source"));
        assertEquals("Scheduled Event", entry.get("DetailType"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void eventBusTargetWithoutInputGetsAnEmptyDetail() {
        Target target = new Target();
        target.setArn("arn:aws:events:us-east-1:000000000000:event-bus/my-bus");

        invoke(target, "us-east-1");

        ArgumentCaptor<List<Map<String, Object>>> captor = ArgumentCaptor.forClass(List.class);
        verify(eventBridgeService).putEvents(captor.capture(), eq("us-east-1"));
        assertEquals("{}", captor.getValue().get(0).get("Detail"));
    }

    @Test
    void ecsSchedulerTargetRunsTaskWithNetworkConfiguration() {
        Target target = new Target();
        target.setArn("arn:aws:ecs:us-east-1:000000000000:cluster/proof");
        EcsParameters ecsParameters = new EcsParameters();
        ecsParameters.setTaskDefinitionArn("arn:aws:ecs:us-east-1:000000000000:task-definition/proof:1");
        ecsParameters.setLaunchType("FARGATE");
        ecsParameters.setGroup("batch-group");
        ecsParameters.setTaskCount(2);
        AwsVpcConfiguration vpc = new AwsVpcConfiguration();
        vpc.setSubnets(List.of("subnet-a", "subnet-b"));
        vpc.setSecurityGroups(List.of("sg-a"));
        vpc.setAssignPublicIp("DISABLED");
        NetworkConfiguration network = new NetworkConfiguration();
        network.setAwsvpcConfiguration(vpc);
        ecsParameters.setNetworkConfiguration(network);
        target.setEcsParameters(ecsParameters);

        invoke(target, "us-west-2");

        RunTaskRequest request = deliveredRunTask("us-east-1");
        assertEquals("arn:aws:ecs:us-east-1:000000000000:cluster/proof", request.getCluster());
        assertEquals("arn:aws:ecs:us-east-1:000000000000:task-definition/proof:1", request.getTaskDefinition());
        assertEquals(2, request.getCount());
        assertEquals(LaunchType.FARGATE, request.getLaunchType());
        assertEquals("batch-group", request.getGroup());
        assertEquals("chronos-schedule/test-schedule", request.getStartedBy());
        assertNull(request.getOverrides());
        // two AwsVpcConfiguration types: the scheduler model's is imported.
        io.floci.aws.services.ecs.model.AwsVpcConfiguration awsvpc =
                request.getNetworkConfiguration().getAwsvpcConfiguration();
        assertEquals(List.of("subnet-a", "subnet-b"), awsvpc.getSubnets());
        assertEquals(List.of("sg-a"), awsvpc.getSecurityGroups());
        assertEquals("DISABLED", awsvpc.getAssignPublicIp());
    }

    @Test
    void ecsSchedulerTargetRunsTaskWithItsTagsAndTaskSettings() {
        invoke(ecsTargetWithTaskSettings(), "us-east-1");

        RunTaskRequest request = deliveredRunTask("us-east-1");
        assertEquals(Map.of("team", "core"), request.getTags());
        assertEquals("TASK_DEFINITION", request.getPropagateTags());
        assertTrue(request.isEnableECSManagedTags());
        assertTrue(request.isEnableExecuteCommand());
        assertEquals("1.4.0", request.getPlatformVersion());
        assertEquals("ref", request.getReferenceId());
        assertEquals(List.of(new CapacityProviderStrategyItem("FARGATE_SPOT", 1, 0)),
                request.getCapacityProviderStrategy());
    }

    @Test
    void ecsSchedulerTargetRunsTaskWithAStrategyAnEarlierVersionStored() {
        Target target = ecsTarget();
        target.getEcsParameters().setCapacityProviderStrategy(
                List.of(Map.of("CapacityProvider", "FARGATE_SPOT", "Weight", "1", "Base", 2)));

        invoke(target, "us-east-1");

        assertEquals(List.of(new CapacityProviderStrategyItem("FARGATE_SPOT", 1, 2)),
                deliveredRunTask("us-east-1").getCapacityProviderStrategy());
    }

    @Test
    void materializesEcsTagsAndTaskSettingsForDeadLetterBody() {
        assertEquals("{\"CapacityProviderStrategy\":[{\"CapacityProvider\":\"FARGATE_SPOT\",\"Weight\":1}],"
                + "\"Cluster\":\"arn:aws:ecs:us-east-1:000000000000:cluster/proof\",\"Count\":1,"
                + "\"EnableECSManagedTags\":true,\"EnableExecuteCommand\":true,\"PlatformVersion\":\"1.4.0\","
                + "\"PropagateTags\":\"TASK_DEFINITION\",\"ReferenceId\":\"ref\","
                + "\"StartedBy\":\"chronos-schedule/test-schedule\","
                + "\"Tags\":[{\"Key\":\"team\",\"Value\":\"core\"}],"
                + "\"TaskDefinition\":\"arn:aws:ecs:us-east-1:000000000000:task-definition/proof:1\"}",
                materializeRequest(ecsTargetWithTaskSettings(), "us-east-1"));
    }

    private static Target ecsTargetWithTaskSettings() {
        Target target = ecsTarget();
        EcsParameters ecsParameters = target.getEcsParameters();
        ecsParameters.setTags(List.of(Map.of("key", "team", "value", "core")));
        ecsParameters.setPropagateTags("TASK_DEFINITION");
        ecsParameters.setEnableECSManagedTags(true);
        ecsParameters.setEnableExecuteCommand(true);
        ecsParameters.setPlatformVersion("1.4.0");
        ecsParameters.setReferenceId("ref");
        ecsParameters.setCapacityProviderStrategy(List.of(Map.of("capacityProvider", "FARGATE_SPOT", "weight", 1)));
        return target;
    }

    @Test
    void ecsSchedulerTargetIgnoresUnsupportedLaunchType() {
        Target target = new Target();
        target.setArn("arn:aws:ecs:us-east-1:000000000000:cluster/proof");
        EcsParameters ecsParameters = new EcsParameters();
        ecsParameters.setTaskDefinitionArn("arn:aws:ecs:us-east-1:000000000000:task-definition/proof:1");
        ecsParameters.setLaunchType("UNKNOWN");
        target.setEcsParameters(ecsParameters);

        invoke(target, "us-east-1");

        RunTaskRequest request = deliveredRunTask("us-east-1");
        assertEquals(1, request.getCount());
        assertNull(request.getLaunchType());
        assertNull(request.getGroup());
        assertEquals("chronos-schedule/test-schedule", request.getStartedBy());
        assertNull(request.getNetworkConfiguration());
    }

    @Test
    void ecsSchedulerTargetRunsTaskWithTheInputAsOverrides() {
        Target target = ecsTarget();
        target.setInput("{\"cpu\":\"256\",\"containerOverrides\":[{\"name\":\"app\",\"command\":[\"echo\"],"
                + "\"environment\":[{\"name\":\"ARN\",\"value\":\"<aws.scheduler.schedule-arn>\"}]}]}");

        invoke(target, "us-east-1");

        RunTaskRequest request = deliveredRunTask("us-east-1");
        assertEquals("256", request.getOverrides().getCpu());
        ContainerOverride container = request.getOverrides().getContainerOverrides().get(0);
        assertEquals("app", container.getName());
        assertEquals(List.of("echo"), container.getCommand());
        assertEquals(List.of(new KeyValuePair("ARN",
                "arn:aws:scheduler:us-east-1:000000000000:schedule/default/test-schedule")), container.getEnvironment());
    }

    @Test
    void ecsSchedulerTargetIsRefusedWhenTheExecutionRoleMayNotRunTheTask() {
        Target target = ecsTarget();
        when(executionRole.refusal(any(), eq("ecs:RunTask"), any(), eq("us-east-1")))
                .thenReturn(Optional.of("User: x is not authorized to perform: ecs:RunTask"));

        AwsException e = assertThrows(AwsException.class, () -> invoke(target, "us-east-1"));

        assertEquals("AccessDeniedException", e.getErrorCode());
        assertEquals("User: x is not authorized to perform: ecs:RunTask", e.getMessage());
        verify(ecsService, never()).runTask(any(), anyString());
    }

    @Test
    void ecsSchedulerTargetRunsNothingWhenSchedulerMayNotAssumeTheRole() {
        Target target = ecsTarget();
        when(executionRole.assumeRefusal(any())).thenReturn(Optional.of("The role does not trust Scheduler."));

        invoke(target, "us-east-1");

        verify(executionRole, never()).refusal(any(), anyString(), any(), anyString());
        verify(ecsService, never()).runTask(any(), anyString());
    }

    @Test
    void ecsSchedulerTargetChecksTheRoleWithTheRunTaskApiRequest() {
        Target target = ecsTarget();
        target.setInput("{\"taskRoleArn\":\"arn:aws:iam::000000000000:role/task\"}");

        invoke(target, "us-east-1");

        ArgumentCaptor<SentRequest> captor = ArgumentCaptor.forClass(SentRequest.class);
        verify(executionRole).refusal(any(), eq("ecs:RunTask"), captor.capture(), eq("us-east-1"));
        JsonNode request = captor.getValue().body();
        assertEquals("arn:aws:ecs:us-east-1:000000000000:cluster/proof", request.path("cluster").asString());
        assertEquals("arn:aws:ecs:us-east-1:000000000000:task-definition/proof:1",
                request.path("taskDefinition").asString());
        assertEquals("chronos-schedule/test-schedule", request.path("startedBy").asString());
        assertEquals("arn:aws:iam::000000000000:role/task",
                request.path("overrides").path("taskRoleArn").asString());
    }

    private static final String ROLE = "arn:aws:iam::000000000000:role/scheduler";

    /**
     * One target of each family Scheduler delivers to, with the call it makes as the execution role and the action and
     * resource that call is authorized as: the templated SQS, Lambda, SNS, Step Functions, EventBridge, Kinesis and
     * Firehose targets, and
     * the universal SNS, SQS, Lambda, Step Functions, CloudWatch, tagging, FIS, CloudFront and Redshift Data ones. A
     * resource of null is not asserted.
     */
    static Stream<Arguments> targetFamilies() {
        return Stream.of(
                Arguments.of("arn:aws:sqs:us-east-1:000000000000:orders", null, "sqs:SendMessage",
                        "sqs:SendMessage", "arn:aws:sqs:us-east-1:000000000000:orders"),
                Arguments.of("arn:aws:lambda:us-east-1:000000000000:function:worker", null, "lambda:Invoke",
                        "lambda:InvokeFunction", "arn:aws:lambda:us-east-1:000000000000:function:worker"),
                Arguments.of(TOPIC_ARN, null, "sns:Publish", "sns:Publish", TOPIC_ARN),
                Arguments.of("arn:aws:states:us-east-1:000000000000:stateMachine:flow", null,
                        "states:StartExecution", "states:StartExecution",
                        "arn:aws:states:us-east-1:000000000000:stateMachine:flow"),
                Arguments.of("arn:aws:events:us-east-1:000000000000:event-bus/default", null, "events:PutEvents",
                        "events:PutEvents", "arn:aws:events:us-east-1:000000000000:event-bus/default"),
                Arguments.of(STREAM_ARN, null, "kinesis:PutRecord", "kinesis:PutRecord", STREAM_ARN),
                Arguments.of(DELIVERY_STREAM_ARN, null, "firehose:PutRecord", "firehose:PutRecord",
                        DELIVERY_STREAM_ARN),
                Arguments.of("arn:aws:scheduler:::aws-sdk:sns:publish",
                        "{\"TopicArn\":\"" + TOPIC_ARN + "\",\"Message\":\"m\"}", "sns:Publish", "sns:Publish",
                        TOPIC_ARN),
                Arguments.of("arn:aws:scheduler:::aws-sdk:sqs:sendMessage",
                        "{\"QueueUrl\":\"http://localhost:4566/000000000000/orders\",\"MessageBody\":\"m\"}",
                        "sqs:SendMessage", "sqs:SendMessage", "arn:aws:sqs:us-east-1:000000000000:orders"),
                Arguments.of("arn:aws:scheduler:::aws-sdk:lambda:invoke",
                        "{\"FunctionName\":\"arn:aws:lambda:us-east-1:000000000000:function:worker\",\"Payload\":\"{}\"}",
                        "lambda:Invoke", "lambda:InvokeFunction", "arn:aws:lambda:us-east-1:000000000000:function:worker"),
                Arguments.of("arn:aws:scheduler:::aws-sdk:sfn:startExecution",
                        "{\"StateMachineArn\":\"arn:aws:states:us-east-1:000000000000:stateMachine:flow\",\"Input\":\"{}\"}",
                        "states:StartExecution", "states:StartExecution",
                        "arn:aws:states:us-east-1:000000000000:stateMachine:flow"),
                Arguments.of("arn:aws:scheduler:::aws-sdk:cloudwatch:putMetricData",
                        "{\"Namespace\":\"App\",\"MetricData\":[{\"MetricName\":\"m\",\"Value\":1}]}",
                        "cloudwatch:PutMetricData", "cloudwatch:PutMetricData", "*"),
                Arguments.of("arn:aws:scheduler:::aws-sdk:sns:tagResource",
                        "{\"ResourceArn\":\"" + TOPIC_ARN + "\",\"Tags\":[{\"Key\":\"team\",\"Value\":\"a\"}]}",
                        "sns:TagResource", "sns:TagResource", TOPIC_ARN),
                Arguments.of("arn:aws:scheduler:::aws-sdk:batch:tagResource",
                        "{\"ResourceArn\":\"arn:aws:batch:us-east-1:000000000000:job-queue/q\",\"Tags\":{\"team\":\"a\"}}",
                        "batch:TagResource", "batch:TagResource", "arn:aws:batch:us-east-1:000000000000:job-queue/q"),
                Arguments.of("arn:aws:scheduler:::aws-sdk:fis:tagResource",
                        "{\"ResourceArn\":\"arn:aws:fis:us-east-1:000000000000:experiment-template/EXT1\","
                                + "\"Tags\":{\"team\":\"a\"}}",
                        "fis:TagResource", "fis:TagResource",
                        "arn:aws:fis:us-east-1:000000000000:experiment-template/EXT1"),
                Arguments.of("arn:aws:scheduler:::aws-sdk:fis:startExperiment", "{\"ExperimentTemplateId\":\"EXT1\"}",
                        "fis:StartExperiment", "fis:StartExperiment",
                        "arn:aws:fis:us-east-1:000000000000:experiment-template/EXT1"),
                Arguments.of("arn:aws:scheduler:::aws-sdk:cloudfront:createInvalidation",
                        "{\"DistributionId\":\"E123\",\"InvalidationBatch\":{\"Paths\":{\"Quantity\":1,"
                                + "\"Items\":[\"/a\"]},\"CallerReference\":\"r\"}}",
                        "cloudfront:CreateInvalidation", "cloudfront:CreateInvalidation",
                        "arn:aws:cloudfront::000000000000:distribution/E123"),
                Arguments.of("arn:aws:scheduler:::aws-sdk:redshiftdata:executeStatement",
                        "{\"ClusterIdentifier\":\"analytics\",\"Database\":\"dev\",\"Sql\":\"select 1\"}",
                        "redshift-data:ExecuteStatement", "redshift-data:ExecuteStatement", null),
                Arguments.of("arn:aws:scheduler:::aws-sdk:redshiftdata:batchExecuteStatement",
                        "{\"ClusterIdentifier\":\"analytics\",\"Database\":\"dev\",\"Sqls\":[\"select 1\"]}",
                        "redshift-data:BatchExecuteStatement", "redshift-data:BatchExecuteStatement", null));
    }

    private static Target roleTarget(String arn, String input) {
        Target target = new Target();
        target.setArn(arn);
        target.setRoleArn(ROLE);
        target.setInput(input);
        return target;
    }

    private void verifyNoTargetCalled() {
        verifyNoInteractions(sqsService, sqsJson, lambdaService, snsService, stepFunctionsService, eventBridgeService,
                eventBridgeV2Service, kinesisService, firehoseService,
                redshiftDataService, cloudWatchJson, snsJson, batchTags, fisService, cloudFrontService);
    }

    /** Scheduler calls every target as the execution role, so a role not allowed the call delivers nothing. */
    @ParameterizedTest
    @MethodSource("targetFamilies")
    void everyTargetIsRefusedWhenTheExecutionRoleMayNotMakeItsCall(String arn, String input, String operation,
                                                                   String action, String resource) {
        when(executionRole.refusal(any(), eq(operation), any(), eq("us-east-1")))
                .thenReturn(Optional.of("User: x is not authorized to perform: " + action));

        AwsException refused = assertThrows(AwsException.class, () -> invoke(roleTarget(arn, input), "us-east-1"));

        // Each service refuses with its own error, as a universal target's does (UniversalTargetServices).
        AwsException expected = UniversalTargetServices.accessDenied(targetService(arn),
                "User: x is not authorized to perform: " + action);
        assertEquals(expected.getErrorCode(), refused.getErrorCode());
        assertEquals(expected.getHttpStatus(), refused.getHttpStatus());
        assertEquals(expected.getMessage(), refused.getMessage());
        verifyNoTargetCalled();
    }

    /** The universal target name of the service a target calls: the ARN's own for a universal target. */
    private static String targetService(String arn) {
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        if (parsed.service().equals("scheduler")) {
            return parsed.resourceAfterType().split(":", 2)[0];
        }
        return switch (parsed.service()) {
            case "states" -> "sfn";
            case "events" -> "eventbridge";
            default -> parsed.service();
        };
    }

    @ParameterizedTest
    @MethodSource("targetFamilies")
    void everyTargetDeliversNothingWhenSchedulerMayNotAssumeTheRole(String arn, String input, String operation,
                                                                    String action, String resource) {
        when(executionRole.assumeRefusal(any())).thenReturn(Optional.of("The role does not trust Scheduler."));

        invoke(roleTarget(arn, input), "us-east-1");

        verify(executionRole, never()).refusal(any(), anyString(), any(), anyString());
        verifyNoTargetCalled();
    }

    /** The request the role is checked with is the target's own call, authorized on the target it names. */
    @ParameterizedTest
    @MethodSource("targetFamilies")
    void everyTargetIsCheckedAsItsOwnCallOnItsOwnResource(String arn, String input, String operation,
                                                          String action, String resource) {
        when(batchTags.tagsBodyKey()).thenReturn("tags");
        when(fisService.tagsBodyKey()).thenReturn("tags");
        invoke(roleTarget(arn, input), "us-east-1");

        ArgumentCaptor<SentRequest> request = ArgumentCaptor.forClass(SentRequest.class);
        verify(executionRole).refusal(any(), eq(operation), request.capture(), eq("us-east-1"));
        // SQS finds a queue by its URL as SqsStoredResourceArns does; nothing else needs a lookup here.
        StoredResourceArns queues = new StoredResourceArns() {
            @Override
            public String namespace() {
                return "sqs";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return Optional.of("arn:aws:sqs:" + region + ":000000000000:"
                        + names.getFirst().substring(names.getFirst().lastIndexOf('/') + 1));
            }
        };
        List<RequestChecks.Check> checks = RequestChecks.of(operation, request.getValue().body(), "aws", "us-east-1",
                "000000000000", operation.startsWith("sqs:") ? queues : null);
        assertTrue(checks.stream().anyMatch(check -> check.action().equals(action)
                && (resource == null || check.resource().equals(resource))), checks.toString());
    }

    /**
     * A real execution role whose authorizer checks each call as the generated tables read it, every check allowed on
     * the resources in {@code allowed} only, the role's grants, and refused on any other.
     */
    private SchedulerExecutionRole roleAllowedOnly(Set<String> allowed) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        ServiceRoleAuthorizer serviceRoles = mock(ServiceRoleAuthorizer.class);
        when(serviceRoles.refusal(anyString(), anyString(), anyString(), anyString(), anyList()))
                .thenReturn(Optional.empty());
        RoleResourceAccessAuthorizer roleAccess = mock(RoleResourceAccessAuthorizer.class);
        when(roleAccess.refusal(anyString(), anyString(), anyString(), anyString(), any(), any()))
                .thenAnswer(call -> allowed.contains(call.<String>getArgument(2)) ? Optional.empty()
                        : Optional.of("not allowed on " + call.getArgument(2)));
        when(roleAccess.requestRefusal(anyString(), anyString(), any(SentRequest.class), anyString(), anyString(),
                anyString(), any())).thenAnswer(call -> RequestChecks.of(call.<String>getArgument(1),
                        call.<SentRequest>getArgument(2), call.getArgument(3), call.getArgument(4),
                        call.getArgument(5), null, null).stream()
                .map(check -> roleAccess.refusal(call.getArgument(0), check.action(), check.resource(),
                        call.getArgument(4), check.context(), call.<SentRequest>getArgument(2).body()))
                .flatMap(Optional::stream).findFirst());
        RoleAccessMocks.decideRequestChecks(roleAccess, Map::of);
        return new SchedulerExecutionRole(config, roleAccess, serviceRoles, mock(PassedRoleLookups.class));
    }

    private static final String WORKER = "arn:aws:lambda:us-east-1:000000000000:function:worker";

    private static Target workerAlias() {
        return roleTarget("arn:aws:scheduler:::aws-sdk:lambda:invoke",
                "{\"FunctionName\":\"worker\",\"Qualifier\":\"PROD\",\"Payload\":\"{}\"}");
    }

    /** Lambda authorizes an Invoke on the function and qualifier it names together: a grant on the alias runs it. */
    @Test
    void aLambdaTargetWithAQualifierRunsOnAGrantOnThatAlias() {
        executionRole = roleAllowedOnly(Set.of(WORKER + ":PROD"));
        invoker = invokerWithRedshiftEnabled(true, true);

        invoke(workerAlias(), "us-east-1");

        verify(lambdaService).invoke(eq("us-east-1"), eq("worker"), eq("PROD"), any(), eq(InvocationType.Event));
    }

    /** A grant on the function alone does not reach its alias, as on AWS. */
    @Test
    void aLambdaTargetWithAQualifierIsRefusedOnAGrantOnTheFunctionAlone() {
        executionRole = roleAllowedOnly(Set.of(WORKER));
        invoker = invokerWithRedshiftEnabled(true, true);

        AwsException refused = assertThrows(AwsException.class, () -> invoke(workerAlias(), "us-east-1"));

        assertEquals("AccessDeniedException", refused.getErrorCode());
        verifyNoInteractions(lambdaService);
    }

    /** The dead-letter message is sent as the execution role too, with SendMessage on the queue it names. */
    @Test
    void aDeadLetterIsCheckedAsTheExecutionRolesSendMessageOnItsQueue() {
        Schedule schedule = scheduleIn("us-east-1", roleTarget(TOPIC_ARN, null));
        String queueUrl = "http://localhost:4566/111122223333/dead-letter";

        assertEquals(Optional.empty(), invoker.deadLetterRefusal(schedule, queueUrl, "{}", "eu-west-1"));

        ArgumentCaptor<SentRequest> request = ArgumentCaptor.forClass(SentRequest.class);
        verify(executionRole).refusal(eq(schedule), eq("sqs:SendMessage"), request.capture(), eq("eu-west-1"));
        assertEquals(queueUrl, request.getValue().body().path("QueueUrl").asString());
        assertEquals("{}", request.getValue().body().path("MessageBody").asString());
        when(executionRole.refusal(any(), eq("sqs:SendMessage"), any(), anyString()))
                .thenReturn(Optional.of("User: x is not authorized to perform: sqs:SendMessage"));
        assertEquals(Optional.of("User: x is not authorized to perform: sqs:SendMessage"),
                invoker.deadLetterRefusal(schedule, queueUrl, "{}", "eu-west-1"));
    }

    @Test
    void aDeadLetterOfARoleSchedulerMayNotAssumeIsRefusedWithoutAskingTheRole() {
        when(executionRole.assumeRefusal(any())).thenReturn(Optional.of("The role does not trust Scheduler."));

        assertEquals(Optional.of("The role does not trust Scheduler."), invoker.deadLetterRefusal(
                scheduleIn("us-east-1", roleTarget(TOPIC_ARN, null)), "http://localhost:4566/000000000000/dlq", "{}",
                "us-east-1"));
        verify(executionRole, never()).refusal(any(), anyString(), any(), anyString());
    }

    private RunTaskRequest deliveredRunTask(String region) {
        ArgumentCaptor<RunTaskRequest> captor = ArgumentCaptor.forClass(RunTaskRequest.class);
        verify(ecsService).runTask(captor.capture(), eq(region));
        return captor.getValue();
    }

    @Test
    void unsupportedUniversalActionFailsWithoutDispatch() {
        Target target = new Target();
        target.setArn("arn:aws:scheduler:::aws-sdk:dynamodb:putItem");
        target.setInput("{}");

        assertThrows(UnsupportedOperationException.class, () -> invoke(target, "us-east-1"));

        verifyNoInteractions(sqsService, lambdaService, snsService, eventBridgeService, ecsService);
    }

    @Test
    void malformedUniversalInputFailsWithoutDispatch() {
        Target target = new Target();
        target.setArn("arn:aws:scheduler:::aws-sdk:sqs:sendMessage");
        target.setInput("{not-json");

        assertThrows(AwsException.class, () -> invoke(target, "us-east-1"));

        verifyNoInteractions(sqsService, lambdaService, snsService, eventBridgeService, ecsService);
    }

    @Test
    void unsupportedTargetArnFailsWithoutDispatch() {
        Target target = new Target();
        target.setArn("arn:aws:dynamodb:us-east-1:000000000000:table/orders");
        target.setInput("{}");

        assertThrows(UnsupportedOperationException.class, () -> invoke(target, "us-east-1"));

        verifyNoInteractions(sqsService, lambdaService, snsService, eventBridgeService, ecsService);
    }

    private static final String CONTEXT_INPUT = "{\"arn\":\"<aws.scheduler.schedule-arn>\","
            + "\"time\":\"<aws.scheduler.scheduled-time>\",\"id\":\"<aws.scheduler.execution-id>\","
            + "\"attempt\":<aws.scheduler.attempt-number>}";
    private static final String SCHEDULE_ARN =
            "arn:aws:scheduler:us-east-1:000000000000:schedule/default/test-schedule";

    @Test
    void templatedTargetInputHasContextAttributesReplaced() {
        Target target = new Target();
        target.setArn("arn:aws:sqs:us-east-1:000000000000:test-queue");
        target.setInput(CONTEXT_INPUT);

        String request = invoker.invoke(scheduleIn("us-east-1", target),
                Instant.parse("2026-04-21T09:17:54.678Z"), "d32c5kddcf5bb8c3", 3);

        String expected = "{\"arn\":\"" + SCHEDULE_ARN + "\",\"time\":\"2026-04-21T09:17:54Z\","
                + "\"id\":\"d32c5kddcf5bb8c3\",\"attempt\":3}";
        verify(sqsService).sendMessage(anyString(), eq(expected), isNull(), isNull(), isNull(), eq("us-east-1"));
        assertTrue(request.contains("2026-04-21T09:17:54Z"), request);
    }

    @Test
    void kinesisTargetPutsTheInputUnderItsPartitionKeyWithContextAttributesReplaced() {
        Target target = new Target();
        target.setArn("arn:aws:kinesis:eu-west-1:100000000012:stream/orders");
        target.setInput("caf\u00e9");
        target.setKinesisParameters(new KinesisParameters(
                "<aws.scheduler.execution-id>|<aws.scheduler.attempt-number>|<aws.scheduler.scheduled-time>"));

        String request = invoker.invoke(scheduleIn("us-east-1", target), SCHEDULED_AT, EXECUTION_ID, 2);

        String partitionKey = EXECUTION_ID + "|2|2026-04-21T09:17:54Z";
        verify(kinesisService).putRecordForAccount(eq("100000000012"), eq("orders"),
                aryEq("caf\u00e9".getBytes(StandardCharsets.UTF_8)), eq(partitionKey), eq("eu-west-1"));
        assertEquals("{\"Data\":\"caf\u00e9\",\"PartitionKey\":\"" + partitionKey + "\",\"StreamARN\":\""
                + target.getArn() + "\"}", request);
        assertEquals(request, invoker.materializeRequest(scheduleIn("us-east-1", target), SCHEDULED_AT,
                EXECUTION_ID, 2));
    }

    @Test
    void kinesisTargetWithoutParametersUsesTheExecutionIdAsItsPartitionKey() {
        Target target = new Target();
        target.setArn(STREAM_ARN);
        target.setInput("{}");

        invoker.invoke(scheduleIn("us-east-1", target), SCHEDULED_AT, EXECUTION_ID, 1);

        verify(kinesisService).putRecordForAccount(eq("000000000000"), eq("orders"), aryEq("{}".getBytes()),
                eq(EXECUTION_ID), eq("us-east-1"));
    }

    @Test
    void kinesisTargetRefusesAPartitionKeyItsContextAttributesMakeTooLong() {
        Target target = new Target();
        target.setArn(STREAM_ARN);
        target.setInput("{}");
        target.setKinesisParameters(new KinesisParameters("<aws.scheduler.schedule-arn>".repeat(9)));

        AwsException refused = assertThrows(AwsException.class, () -> invoke(target, "us-east-1"));

        assertEquals("ValidationException", refused.getErrorCode());
        assertEquals("1 validation error detected: Value '" + SCHEDULE_ARN.repeat(9)
                + "' at 'partitionKey' failed to satisfy constraint: Member must have length less than or equal to 256",
                refused.getMessage());
        verifyNoInteractions(kinesisService);
    }

    @ParameterizedTest
    @CsvSource({"kinesis," + STREAM_ARN, "firehose," + DELIVERY_STREAM_ARN})
    void streamTargetOfADisabledServiceIsNotCalled(String service, String arn) {
        invoker = invoker(new RegionResolver("us-east-1", "000000000000"), Set.of(service));

        AwsException refused = assertThrows(AwsException.class, () -> invoke(roleTarget(arn, "{}"), "us-east-1"));

        assertEquals("ServiceNotAvailableException", refused.getErrorCode());
        verifyNoInteractions(kinesisService, firehoseService);
    }

    @Test
    void firehoseTargetPutsTheInputInTheSchedulesAccount() {
        Target target = new Target();
        target.setArn("arn:aws:firehose:eu-west-1:100000000012:deliverystream/orders");
        target.setInput("plain text");
        Schedule schedule = scheduleIn("us-east-1", target);
        schedule.setAccountId("000000000000");

        String request = invoker.invoke(schedule, SCHEDULED_AT);

        ArgumentCaptor<Record> record = ArgumentCaptor.forClass(Record.class);
        verify(firehoseService).putRecord(eq("000000000000"), eq("eu-west-1"), eq("orders"), record.capture());
        assertEquals("plain text", new String(record.getValue().getData(), StandardCharsets.UTF_8));
        assertEquals("{\"DeliveryStreamName\":\"orders\",\"Record\":{\"Data\":\"plain text\"}}", request);
        assertEquals(request, invoker.materializeRequest(schedule, SCHEDULED_AT));
    }

    @Test
    void sqsMessageGroupIdHasContextAttributesReplaced() {
        Target target = new Target();
        target.setArn("arn:aws:sqs:us-east-1:000000000000:orders.fifo");
        target.setInput("{}");
        target.setSqsParameters(new SqsParameters("<aws.scheduler.execution-id>.<aws.scheduler.attempt-number>"));

        String request = invoker.invoke(scheduleIn("us-east-1", target), SCHEDULED_AT, EXECUTION_ID, 2);

        verify(sqsService).sendMessage(anyString(), eq("{}"), isNull(), eq(EXECUTION_ID + ".2"), isNull(),
                eq("us-east-1"));
        assertTrue(request.contains("\"MessageGroupId\":\"" + EXECUTION_ID + ".2\""), request);
        assertEquals("<aws.scheduler.execution-id>.<aws.scheduler.attempt-number>",
                target.getSqsParameters().getMessageGroupId());
    }

    @Test
    @SuppressWarnings("unchecked")
    void eventBridgeDetailTypeAndSourceHaveContextAttributesReplaced() {
        Target target = new Target();
        target.setArn("arn:aws:events:us-east-1:000000000000:event-bus/default");
        target.setInput("{}");
        target.setEventBridgeParameters(new EventBridgeParameters("d <aws.scheduler.scheduled-time>",
                "s.<aws.scheduler.attempt-number>"));

        invoker.invoke(scheduleIn("us-east-1", target), SCHEDULED_AT, EXECUTION_ID, 1);

        ArgumentCaptor<List<Map<String, Object>>> entries = ArgumentCaptor.forClass(List.class);
        verify(eventBridgeService).putEvents(entries.capture(), eq("us-east-1"));
        assertEquals("d 2026-04-21T09:17:54Z", entries.getValue().getFirst().get("DetailType"));
        assertEquals("s.1", entries.getValue().getFirst().get("Source"));
    }

    @Test
    void targetArnIsNotSearchedForContextAttributes() {
        Target target = new Target();
        target.setArn("arn:aws:sqs:us-east-1:000000000000:orders-<aws.scheduler.attempt-number>");
        target.setInput("<aws.scheduler.attempt-number>");

        invoker.invoke(scheduleIn("us-east-1", target), SCHEDULED_AT, EXECUTION_ID, 1);

        verify(sqsService).sendMessage(
                eq("http://localhost:4566/000000000000/orders-<aws.scheduler.attempt-number>"), eq("1"), isNull(),
                isNull(), isNull(), eq("us-east-1"));
    }

    @Test
    void ecsGroupHasContextAttributesReplaced() {
        Target target = ecsTarget();
        target.getEcsParameters().setGroup("g:<aws.scheduler.execution-id>");

        invoker.invoke(scheduleIn("us-east-1", target), SCHEDULED_AT, EXECUTION_ID, 1);

        assertEquals("g:" + EXECUTION_ID, deliveredRunTask("us-east-1").getGroup());
    }

    @Test
    void materializedRequestUsesTheSameContextAttributes() {
        Target target = new Target();
        target.setArn("arn:aws:lambda:us-east-1:000000000000:function:fn");
        target.setInput(CONTEXT_INPUT);

        String request = invoker.materializeRequest(scheduleIn("us-east-1", target), SCHEDULED_AT,
                "abcdef0123456789", 1);

        assertTrue(request.contains("abcdef0123456789"), request);
        assertTrue(request.contains("2026-04-21T09:17:54Z"), request);
        assertTrue(request.contains("\\\"attempt\\\":1"), request);
        assertFalse(request.contains("<aws.scheduler."), request);
    }

    @Test
    void universalTargetInputHasContextAttributesReplacedBeforeTheCall() throws Exception {
        Target target = new Target();
        target.setArn("arn:aws:scheduler:::aws-sdk:sqs:sendMessage");
        target.setRoleArn("arn:aws:iam::000000000000:role/x");
        target.setInput("{\"QueueUrl\":\"http://localhost:4566/000000000000/q\","
                + "\"MessageBody\":\"<aws.scheduler.schedule-arn>|<aws.scheduler.scheduled-time>|"
                + "<aws.scheduler.execution-id>|<aws.scheduler.attempt-number>\"}");

        invoker.invoke(scheduleIn("us-east-1", target), SCHEDULED_AT, "0123456789abcdef", 2);

        assertEquals(SCHEDULE_ARN + "|2026-04-21T09:17:54Z|0123456789abcdef|2",
                sentRequest().path("MessageBody").asString());
    }

    @Test
    void inputWithoutContextAttributesIsDeliveredUnchanged() {
        Target target = new Target();
        target.setArn("arn:aws:sqs:us-east-1:000000000000:test-queue");
        target.setInput("{\"plain\":\"<b>not a keyword</b>\"}");

        invoker.invoke(scheduleIn("us-east-1", target), SCHEDULED_AT, "0123456789abcdef", 4);

        verify(sqsService).sendMessage(anyString(), eq("{\"plain\":\"<b>not a keyword</b>\"}"), isNull(),
                isNull(), isNull(), eq("us-east-1"));
    }

    @Test
    void twoArgumentInvokeIsTheFirstAttemptUnderAFreshExecutionId() {
        Target target = new Target();
        target.setArn("arn:aws:sqs:us-east-1:000000000000:test-queue");
        target.setInput("<aws.scheduler.execution-id>/<aws.scheduler.attempt-number>");

        invoke(target, "us-east-1");

        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(sqsService).sendMessage(anyString(), body.capture(), isNull(), isNull(), isNull(), eq("us-east-1"));
        assertTrue(body.getValue().matches(UUID_PATTERN + "/1"), body.getValue());
    }

    @Test
    void universalRedshiftDataDoesNotWaitOnTheSharedDispatcherThread() {
        Target target = new Target();
        target.setArn("arn:aws:scheduler:::aws-sdk:redshiftdata:executeStatement");
        target.setRoleArn("arn:aws:iam::000000000000:role/x");
        target.setInput("{\"ClusterIdentifier\":\"analytics\",\"Database\":\"dev\",\"Sql\":\"select 1\","
                + "\"WaitTimeSeconds\":30}");

        invoke(target, "us-east-1");

        ArgumentCaptor<JsonNode> request = ArgumentCaptor.forClass(JsonNode.class);
        verify(redshiftDataService).executeStatement(request.capture(), eq("us-east-1"),
                eq("arn:aws:iam::000000000000:role/x"));
        assertTrue(request.getValue().path("WaitTimeSeconds").isMissingNode());
        assertEquals("select 1", request.getValue().path("Sql").asString());
    }
}
