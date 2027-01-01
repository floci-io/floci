package io.floci.aws.services.eventbridge;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServiceRegistry;
import io.floci.aws.services.batch.BatchService;
import io.floci.aws.services.ecs.EcsJsonHandler;
import io.floci.aws.services.ecs.EcsService;
import io.floci.aws.services.ecs.container.HostVolumePolicy;
import io.floci.aws.services.ecs.model.CapacityProviderStrategyItem;
import io.floci.aws.services.ecs.model.ContainerOverride;
import io.floci.aws.services.ecs.model.LaunchType;
import io.floci.aws.services.ecs.model.RunTaskRequest;
import io.floci.aws.services.eventbridge.model.AwsVpcConfiguration;
import io.floci.aws.services.eventbridge.model.BatchParameters;
import io.floci.aws.services.eventbridge.model.EcsParameters;
import io.floci.aws.services.eventbridge.model.InputTransformer;
import io.floci.aws.services.eventbridge.model.NetworkConfiguration;
import io.floci.aws.services.eventbridge.model.Target;
import io.floci.aws.services.eventbridgev2.EventBridgeV2Service;
import io.floci.aws.services.firehose.FirehoseService;
import io.floci.aws.services.firehose.model.Record;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.redshiftdata.RedshiftDataService;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.stepfunctions.StepFunctionsService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.AdditionalMatchers.aryEq;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class EventBridgeInvokerTest {

    private EventBridgeInvoker invoker;
    private LambdaService lambdaService;
    private SqsService sqsService;
    private BatchService batchService;
    private FirehoseService firehoseService;
    private EventBridgeService eventBridgeService;
    private EcsService ecsService;
    private StepFunctionsService stepFunctionsService;
    private RegionResolver regionResolver;

    @BeforeEach
    void setUp() {
        lambdaService = mock(LambdaService.class);
        sqsService = mock(SqsService.class);
        SnsService snsService = mock(SnsService.class);
        batchService = mock(BatchService.class);
        firehoseService = mock(FirehoseService.class);
        eventBridgeService = mock(EventBridgeService.class);
        ecsService = mock(EcsService.class);
        stepFunctionsService = mock(StepFunctionsService.class);
        regionResolver = mock(RegionResolver.class);
        when(regionResolver.getAccountId()).thenReturn("000000000000");
        when(eventBridgeService.putEvents(anyList(), anyString(), any()))
                .thenReturn(new EventBridgeService.PutEventsResult(0, List.of()));
        EmulatorConfig emulatorConfig =
                mock(EmulatorConfig.class,
                        Mockito.RETURNS_DEEP_STUBS);
        RedshiftDataService redshiftDataService = mock(RedshiftDataService.class);
        ServiceRegistry serviceRegistry = mock(ServiceRegistry.class);
        invoker = new EventBridgeInvoker(
                lambdaService,
                sqsService,
                snsService,
                batchService,
                firehoseService,
                eventBridgeService,
                ecsService,
                new EcsJsonHandler(ecsService, JacksonConfig.jsonMapper(),
                        new HostVolumePolicy(emulatorConfig)),
                stepFunctionsService,
                redshiftDataService,
                null,
                serviceRegistry,
                regionResolver,
                JacksonConfig.jsonMapper(),
                emulatorConfig
        );
    }

    @Test
    void invokeTarget_stateMachineTargetStartsExecutionWithDefaultEvent() {
        String arn = "arn:aws:states:eu-west-1:111122223333:stateMachine:orders";
        String event = "{\"detail\":{\"orderId\":\"o-42\"}}";
        Target target = new Target("id1", arn, null, null);

        invoker.invokeTarget(target, event, "us-east-1");

        verify(stepFunctionsService).startExecution(arn, null, event, "eu-west-1");
    }

    @Test
    void invokeTarget_stateMachineTargetUsesExplicitInput() {
        String arn = "arn:aws:states:us-east-1:000000000000:stateMachine:orders";
        Target target = new Target("id1", arn, "{\"source\":\"override\"}", null);

        invoker.invokeTarget(target, "{\"ignored\":true}", "us-east-1");

        verify(stepFunctionsService).startExecution(
                arn, null, "{\"source\":\"override\"}", "us-east-1");
    }

    @ParameterizedTest
    @ValueSource(strings = {"1", "PROD"})
    void invokeTarget_qualifiedStateMachineTargetStartsThatVersionOrAlias(String qualifier) {
        String arn = "arn:aws:states:eu-west-1:111122223333:stateMachine:orders:" + qualifier;

        invoker.invokeTarget(new Target("id1", arn, "{}", null), "{\"ignored\":true}", "us-east-1");

        verify(stepFunctionsService).startExecution(arn, null, "{}", "eu-west-1");
    }

    @Test
    void invokeTarget_executionArnIsNoStateMachineTarget() {
        String arn = "arn:aws:states:us-east-1:000000000000:execution:orders:run";

        invoker.invokeTarget(new Target("id1", arn, "{}", null), "{}", "us-east-1");

        verifyNoInteractions(stepFunctionsService);
    }

    @Test
    void invokeTarget_stateMachineStartFailurePropagates() {
        String arn = "arn:aws:states:us-east-1:000000000000:stateMachine:missing";
        when(stepFunctionsService.startExecution(arn, null, "{}", "us-east-1"))
                .thenThrow(new IllegalStateException("missing state machine"));

        IllegalStateException error = assertThrows(IllegalStateException.class, () -> invoker.invokeTarget(
                new Target("id1", arn, "{}", null), "{\"ignored\":true}", "us-east-1"));

        assertEquals("missing state machine", error.getMessage());
        verify(stepFunctionsService).startExecution(arn, null, "{}", "us-east-1");
    }

    @Test
    void invokeTarget_lambdaTargetPreservesArnAccount() {
        String arn = "arn:aws:lambda:ap-south-1:100000000012:function:cross-account-function";
        Target target = new Target("id1", arn, "{\"detail\":{\"job\":\"workflow-recovery\"}}", null);

        invoker.invokeTarget(target, "{\"ignored\":true}", "ap-south-1");

        verify(lambdaService).invokeArn(
                eq(arn),
                aryEq("{\"detail\":{\"job\":\"workflow-recovery\"}}".getBytes()),
                eq(InvocationType.Event));
    }

    @Test
    void invokeTarget_sqsTarget_usesSuppliedRegion() {
        Target target = new Target("id1", "arn:aws:sqs:eu-west-1:000000000000:my-queue", null, null);
        String event = "{\"test\": \"data\"}";

        invoker.invokeTarget(target, event, "eu-west-1");

        verify(sqsService).sendMessage(anyString(), eq(event), isNull(), isNull(), isNull(), eq("eu-west-1"));
    }

    @Test
    void invokeTarget_batchTarget_submitsBatchJobWithParametersFromPayload() throws Exception {
        JsonNode retryStrategy = JacksonConfig.jsonMapper().readTree("{\"Attempts\":2}");
        Target target = new Target("id1",
                "arn:aws:batch:us-west-2:000000000000:job-queue/my-queue",
                "{\"Parameters\":{\"inputKey\":\"inputs/1.json\",\"count\":2}}",
                null);
        BatchParameters batchParameters = new BatchParameters();
        batchParameters.setJobDefinition("my-job:1");
        batchParameters.setJobName("scheduled-job");
        batchParameters.setRetryStrategy(retryStrategy);
        target.setBatchParameters(batchParameters);

        invoker.invokeTarget(target, "{\"ignored\":true}", "us-east-1");

        verify(batchService).submitFromEventBridge(
                eq("arn:aws:batch:us-west-2:000000000000:job-queue/my-queue"),
                eq("my-job:1"),
                eq("scheduled-job"),
                eq(Map.of("inputKey", "inputs/1.json", "count", "2")),
                eq(retryStrategy),
                eq("us-west-2")
        );
    }

    @Test
    void invokeTarget_batchTargetDoesNotMapFlatPayloadToParameters() {
        Target target = new Target("id1",
                "arn:aws:batch:us-west-2:000000000000:job-queue/my-queue",
                "{\"inputKey\":\"ignored\"}",
                null);
        BatchParameters batchParameters = new BatchParameters();
        batchParameters.setJobDefinition("my-job:1");
        batchParameters.setJobName("scheduled-job");
        target.setBatchParameters(batchParameters);

        invoker.invokeTarget(target, "{\"ignored\":true}", "us-east-1");

        verify(batchService).submitFromEventBridge(
                eq("arn:aws:batch:us-west-2:000000000000:job-queue/my-queue"),
                eq("my-job:1"),
                eq("scheduled-job"),
                eq(Map.of()),
                isNull(),
                eq("us-west-2")
        );
    }

    @Test
    void invokeTarget_batchTargetWithoutExplicitInputDoesNotMapEventEnvelopeToParameters() {
        Target target = new Target("id1",
                "arn:aws:batch:us-west-2:000000000000:job-queue/my-queue",
                null,
                null);
        BatchParameters batchParameters = new BatchParameters();
        batchParameters.setJobDefinition("my-job:1");
        batchParameters.setJobName("scheduled-job");
        target.setBatchParameters(batchParameters);

        invoker.invokeTarget(target, """
                {"source":"local.test","region":"us-east-1","detail":{"inputKey":"ignored"}}
                """, "us-east-1");

        verify(batchService).submitFromEventBridge(
                eq("arn:aws:batch:us-west-2:000000000000:job-queue/my-queue"),
                eq("my-job:1"),
                eq("scheduled-job"),
                eq(Map.of()),
                isNull(),
                eq("us-west-2")
        );
    }

    @Test
    void invokeTarget_ecsClusterTarget_runsTaskWithEcsParameters() {
        Target target = new Target("id1",
                "arn:aws:ecs:us-west-2:000000000000:cluster/my-cluster", null, null);
        EcsParameters ecsParameters = new EcsParameters();
        ecsParameters.setTaskDefinitionArn("arn:aws:ecs:us-west-2:000000000000:task-definition/my-task:3");
        ecsParameters.setTaskCount(2);
        ecsParameters.setLaunchType("FARGATE");
        ecsParameters.setGroup("my-group");
        AwsVpcConfiguration awsVpcConfiguration = new AwsVpcConfiguration();
        awsVpcConfiguration.setSubnets(List.of("subnet-1", "subnet-2"));
        awsVpcConfiguration.setSecurityGroups(List.of("sg-1"));
        awsVpcConfiguration.setAssignPublicIp("ENABLED");
        NetworkConfiguration networkConfiguration = new NetworkConfiguration();
        networkConfiguration.setAwsvpcConfiguration(awsVpcConfiguration);
        ecsParameters.setNetworkConfiguration(networkConfiguration);
        target.setEcsParameters(ecsParameters);

        invoker.invokeTarget(target, "{\"detail\":{}}", "us-east-1");

        RunTaskRequest request = runTaskRequest();
        assertEquals("arn:aws:ecs:us-west-2:000000000000:cluster/my-cluster", request.getCluster());
        assertEquals("arn:aws:ecs:us-west-2:000000000000:task-definition/my-task:3", request.getTaskDefinition());
        assertEquals(2, request.getCount());
        assertEquals(LaunchType.FARGATE, request.getLaunchType());
        assertEquals("my-group", request.getGroup());
        assertEquals("eventbridge", request.getStartedBy());
        assertNull(request.getOverrides());
        assertEquals(List.of("subnet-1", "subnet-2"),
                request.getNetworkConfiguration().getAwsvpcConfiguration().getSubnets());
        assertEquals(List.of("sg-1"), request.getNetworkConfiguration().getAwsvpcConfiguration().getSecurityGroups());
        assertEquals("ENABLED", request.getNetworkConfiguration().getAwsvpcConfiguration().getAssignPublicIp());
    }

    @Test
    void invokeTarget_ecsClusterTarget_passesTheTaskSettings() throws Exception {
        Target target = new Target("id1",
                "arn:aws:ecs:us-west-2:000000000000:cluster/my-cluster", null, null);
        target.setEcsParameters(JacksonConfig.jsonMapper().readValue("""
                {
                  "TaskDefinitionArn": "arn:aws:ecs:us-west-2:000000000000:task-definition/my-task:3",
                  "CapacityProviderStrategy": [{"capacityProvider": "FARGATE_SPOT", "weight": 2, "base": 1}],
                  "PlatformVersion": "1.4.0",
                  "ReferenceId": "ref-1",
                  "EnableExecuteCommand": true,
                  "EnableECSManagedTags": true,
                  "PropagateTags": "TASK_DEFINITION",
                  "Tags": [{"Key": "team", "Value": "core"}, {"Key": "empty"}]
                }
                """, EcsParameters.class));

        invoker.invokeTarget(target, "{\"detail\":{}}", "us-east-1");

        RunTaskRequest request = runTaskRequest();
        assertEquals(1, request.getCapacityProviderStrategy().size());
        CapacityProviderStrategyItem item = request.getCapacityProviderStrategy().getFirst();
        assertEquals("FARGATE_SPOT", item.capacityProvider());
        assertEquals(2, item.weight());
        assertEquals(1, item.base());
        assertEquals("1.4.0", request.getPlatformVersion());
        assertEquals("ref-1", request.getReferenceId());
        assertTrue(request.isEnableExecuteCommand());
        assertTrue(request.isEnableECSManagedTags());
        assertEquals("TASK_DEFINITION", request.getPropagateTags());
        assertEquals(Map.of("team", "core", "empty", ""), request.getTags());
    }

    /** The request the ECS target sent, in the Region of its cluster. */
    private RunTaskRequest runTaskRequest() {
        ArgumentCaptor<RunTaskRequest> request = ArgumentCaptor.forClass(RunTaskRequest.class);
        verify(ecsService).runTask(request.capture(), eq("us-west-2"));
        return request.getValue();
    }

    @Test
    void invokeTarget_ecsClusterTarget_defaultsTaskCountAndGroupWhenAbsent() {
        Target target = new Target("id1",
                "arn:aws:ecs:us-west-2:000000000000:cluster/my-cluster", null, null);
        EcsParameters ecsParameters = new EcsParameters();
        ecsParameters.setTaskDefinitionArn("arn:aws:ecs:us-west-2:000000000000:task-definition/my-task:1");
        target.setEcsParameters(ecsParameters);

        invoker.invokeTarget(target, "{\"detail\":{}}", "us-east-1");

        RunTaskRequest request = runTaskRequest();
        assertEquals("arn:aws:ecs:us-west-2:000000000000:cluster/my-cluster", request.getCluster());
        assertEquals("arn:aws:ecs:us-west-2:000000000000:task-definition/my-task:1", request.getTaskDefinition());
        assertEquals(1, request.getCount());
        assertNull(request.getLaunchType());
        assertNull(request.getGroup());
        assertEquals("eventbridge", request.getStartedBy());
        assertNull(request.getOverrides());
        assertNull(request.getNetworkConfiguration());
        assertNull(request.getCapacityProviderStrategy());
        assertEquals(Map.of(), request.getTags());
    }

    @Test
    void invokeTarget_ecsClusterTargetWithInputTransformer_passesThroughContainerOverrides() {
        Target target = new Target("id1",
                "arn:aws:ecs:us-west-2:000000000000:cluster/my-cluster", null, null);
        EcsParameters ecsParameters = new EcsParameters();
        ecsParameters.setTaskDefinitionArn("arn:aws:ecs:us-west-2:000000000000:task-definition/my-task:1");
        target.setEcsParameters(ecsParameters);
        target.setInputTransformer(new InputTransformer(
                Map.of("orderId", "$.detail.orderId"),
                "{\"containerOverrides\":[{\"name\":\"app\",\"command\":[\"process\",\"<orderId>\"],"
                        + "\"environment\":[{\"name\":\"ORDER_ID\",\"value\":\"<orderId>\"}]}]}"));

        invoker.invokeTarget(target, "{\"detail\":{\"orderId\":\"o-42\"}}", "us-east-1");

        ContainerOverride override = runTaskRequest().getContainerOverrides().getFirst();
        assertEquals("app", override.getName());
        assertEquals(List.of("process", "o-42"), override.getCommand());
        assertEquals("ORDER_ID", override.getEnvironment().get(0).name());
        assertEquals("o-42", override.getEnvironment().get(0).value());
    }

    @Test
    void invokeTarget_ecsClusterTargetWithMalformedTransformedOutput_launchesWithoutOverrides() {
        Target target = new Target("id1",
                "arn:aws:ecs:us-west-2:000000000000:cluster/my-cluster", null, null);
        EcsParameters ecsParameters = new EcsParameters();
        ecsParameters.setTaskDefinitionArn("arn:aws:ecs:us-west-2:000000000000:task-definition/my-task:1");
        target.setEcsParameters(ecsParameters);
        target.setInput("not-json");

        assertDoesNotThrow(() -> invoker.invokeTarget(target, "{\"detail\":{}}", "us-east-1"));

        assertNull(runTaskRequest().getOverrides());
    }

    @Test
    void invokeTarget_ecsClusterTargetWithoutEcsParameters_skipsWithoutThrowing() {
        Target target = new Target("id1",
                "arn:aws:ecs:us-west-2:000000000000:cluster/my-cluster", null, null);

        assertDoesNotThrow(() -> invoker.invokeTarget(target, "{\"detail\":{}}", "us-east-1"));

        verify(ecsService, never()).runTask(any(), any());
    }

    @Test
    void invokeTarget_firehoseTarget_putsEventJsonAsRecordData() {
        Target target = new Target("id1",
                "arn:aws:firehose:us-east-1:000000000000:deliverystream/my-stream", null, null);
        String event = "{\"source\":\"local.test\",\"detail\":{\"orderId\":\"o-1\"}}";

        invoker.invokeTarget(target, event, "us-east-1");

        ArgumentCaptor<Record> captor = ArgumentCaptor.forClass(Record.class);
        verify(firehoseService).putRecord(eq("my-stream"), captor.capture());
        // The event JSON is the record Data verbatim: no wrapping, no trailing newline.
        assertEquals(event, new String(captor.getValue().getData(), StandardCharsets.UTF_8));
    }

    @Test
    void invokeTarget_firehoseTarget_deliversInputOverrideNotEnvelope() {
        Target target = new Target("id1",
                "arn:aws:firehose:us-east-1:000000000000:deliverystream/my-stream",
                "{\"custom\":\"payload\"}", null);

        invoker.invokeTarget(target, "{\"ignored\":true}", "us-east-1");

        ArgumentCaptor<Record> captor = ArgumentCaptor.forClass(Record.class);
        verify(firehoseService).putRecord(eq("my-stream"), captor.capture());
        assertEquals("{\"custom\":\"payload\"}",
                new String(captor.getValue().getData(), StandardCharsets.UTF_8));
    }

    @Test
    void extractJsonPath_topLevelField() {
        String event = "{\"source\":\"aws.s3\",\"detail-type\":\"Object Created\"}";
        assertEquals("aws.s3", invoker.extractJsonPath("$.source", event));
    }

    @Test
    void extractJsonPath_nestedField() {
        String event = "{\"detail\":{\"bucket\":{\"name\":\"my-bucket\"},\"object\":{\"key\":\"file.txt\"}}}";
        assertEquals("my-bucket", invoker.extractJsonPath("$.detail.bucket.name", event));
        assertEquals("file.txt", invoker.extractJsonPath("$.detail.object.key", event));
    }

    @Test
    void extractJsonPath_missingField_returnsNull() {
        String event = "{\"source\":\"aws.s3\"}";
        assertNull(invoker.extractJsonPath("$.detail.bucket.name", event));
    }

    @Test
    void extractJsonPath_nonTextualValueReturnsRawJson() {
        String event = "{\"detail\":{\"size\":42}}";
        assertEquals("42", invoker.extractJsonPath("$.detail.size", event));
    }

    @Test
    void indexedPathsAreSharedByInputPathAndInputTransformer() {
        String event = "{\"detail\":{\"items\":[{\"name\":\"first\"},{\"name\":\"second\"}]}}";
        assertEquals("second", invoker.applyInputPath("$.detail.items[1].name", event));

        InputTransformer transformer = new InputTransformer();
        transformer.setInputPathsMap(Map.of("name", "$.detail.items[0].name"));
        transformer.setInputTemplate("{\"name\":<name>}");
        assertEquals("{\"name\":\"first\"}", invoker.applyInputTransformer(transformer, event));
        assertTrue(invoker.extractNode("$.detail.items[2]", event).isMissingNode());
        assertEquals("value", invoker.extractNode("$[0][0]", "[[\"value\"]]").asString());
    }

    @Test
    void escapedFieldNamesAreSharedByInputPathAndInputTransformer() {
        String event = """
                {"detail":{"sql/query":[{"name~1/query":"select 1"}],
                  "name~/query":"select 2","name/query":"wrong"}}
                """;
        String path = "$.detail.sql/query[0].name~1/query";
        assertEquals("select 1", invoker.applyInputPath(path, event));

        InputTransformer transformer = new InputTransformer(
                Map.of("sql", path), "{\"sql\":<sql>}");
        assertEquals("{\"sql\":\"select 1\"}", invoker.applyInputTransformer(transformer, event));
        assertEquals("select 2", invoker.extractJsonPath("$.detail.name~/query", event));
    }

    @Test
    void applyInputPath_extractsNestedField() {
        String event = "{\"source\":\"aws.s3\",\"detail\":{\"bucket\":\"my-bucket\",\"key\":\"file.txt\"}}";
        String result = invoker.applyInputPath("$.detail", event);
        assertEquals("{\"bucket\":\"my-bucket\",\"key\":\"file.txt\"}", result);
    }

    @Test
    void applyInputPath_dollarSignReturnsFullEvent() {
        String event = "{\"source\":\"aws.s3\"}";
        assertEquals(event, invoker.applyInputPath("$", event));
    }

    @Test
    void applyInputPath_missingField_returnsFullEvent() {
        String event = "{\"source\":\"aws.s3\"}";
        assertEquals(event, invoker.applyInputPath("$.detail", event));
    }

    @Test
    void applyInputPath_scalarField_returnsText() {
        String event = "{\"detail\":{\"name\":\"test\"}}";
        assertEquals("test", invoker.applyInputPath("$.detail.name", event));
    }

    @Test
    void applyInputTransformer_substitutesVariables() {
        String eventJson = "{\"source\":\"aws.s3\",\"detail\":{\"bucket\":{\"name\":\"my-bucket\"},\"object\":{\"key\":\"photos/cat.jpg\"}}}";
        InputTransformer transformer = new InputTransformer(
                Map.of("bucket", "$.detail.bucket.name", "key", "$.detail.object.key"),
                "{\"bucket\": \"<bucket>\", \"key\": \"<key>\"}"
        );
        String result = invoker.applyInputTransformer(transformer, eventJson);
        assertEquals("{\"bucket\": \"my-bucket\", \"key\": \"photos/cat.jpg\"}", result);
    }

    @Test
    void applyInputTransformer_missingPath_substituteEmpty() {
        String eventJson = "{\"source\":\"aws.s3\"}";
        InputTransformer transformer = new InputTransformer(
                Map.of("bucket", "$.detail.bucket.name"),
                "bucket=<bucket>"
        );
        assertEquals("bucket=", invoker.applyInputTransformer(transformer, eventJson));
    }

    @Test
    void applyInputTransformer_nullTemplate_returnsEventJson() {
        String eventJson = "{\"source\":\"aws.s3\"}";
        InputTransformer transformer = new InputTransformer(Map.of(), null);
        assertEquals(eventJson, invoker.applyInputTransformer(transformer, eventJson));
    }

    @Test
    void applyInputTransformer_valuePosition_stringIsQuoted() {
        String event = "{\"detail\":{\"eventName\":\"site.created\"}}";
        InputTransformer t = new InputTransformer(
                Map.of("e", "$.detail.eventName"), "{\"e\":<e>}");
        assertEquals("{\"e\":\"site.created\"}", invoker.applyInputTransformer(t, event));
    }

    @Test
    void applyInputTransformer_valuePosition_objectNumberBoolAsIs() {
        String event = "{\"detail\":{\"count\":42,\"ok\":true,\"payload\":{\"id\":\"abc\"}}}";
        InputTransformer t = new InputTransformer(
                Map.of("c", "$.detail.count", "o", "$.detail.ok", "p", "$.detail.payload"),
                "{\"c\":<c>,\"o\":<o>,\"p\":<p>}");
        assertEquals("{\"c\":42,\"o\":true,\"p\":{\"id\":\"abc\"}}", invoker.applyInputTransformer(t, event));
    }

    @Test
    void applyInputTransformer_valuePosition_missingIsEmpty() {
        String event = "{\"detail\":{}}";
        InputTransformer t = new InputTransformer(
                Map.of("e", "$.detail.nope"), "prefix:<e>:suffix");
        assertEquals("prefix::suffix", invoker.applyInputTransformer(t, event));
    }

    @Test
    void applyInputTransformer_insideString_interpolatesRaw() {
        String event = "{\"detail\":{\"user\":\"alice\",\"eventName\":\"site.created\"}}";
        InputTransformer t = new InputTransformer(
                Map.of("user", "$.detail.user", "e", "$.detail.eventName"),
                "\"<user> did <e>\"");
        assertEquals("\"alice did site.created\"", invoker.applyInputTransformer(t, event));
    }

    @Test
    void applyInputTransformer_quotedWholeToken_rawBetweenQuotes() {
        String event = "{\"detail\":{\"eventName\":\"site.created\"}}";
        InputTransformer t = new InputTransformer(
                Map.of("e", "$.detail.eventName"), "{\"e\":\"<e>\"}");
        assertEquals("{\"e\":\"site.created\"}", invoker.applyInputTransformer(t, event));
    }

    @Test
    void applyInputTransformer_unknownVarLeftLiteral() {
        String event = "{\"detail\":{}}";
        InputTransformer t = new InputTransformer(Map.of(), "{\"x\":<unknown>}");
        assertEquals("{\"x\":<unknown>}", invoker.applyInputTransformer(t, event));
    }

    @SuppressWarnings("unchecked")
    @Test
    void invokeTarget_eventBusTarget_republishesEventToTargetBus() {
        Target target = new Target("id1",
                "arn:aws:events:eu-west-1:000000000000:event-bus/my-target-bus",
                null, null);
        String event = "{\"source\":\"myapp.orders\",\"detail-type\":\"Order.Created\","
                + "\"resources\":[\"arn:aws:s3:::b\"],\"detail\":{\"orderId\":\"o-1\"}}";

        invoker.invokeTarget(target, event, "eu-west-1");

        ArgumentCaptor<List<Map<String, Object>>> captor = ArgumentCaptor.forClass(List.class);
        verify(eventBridgeService).putEvents(captor.capture(), eq("eu-west-1"), isNull());
        List<Map<String, Object>> entries = captor.getValue();
        assertEquals(1, entries.size());
        Map<String, Object> entry = entries.get(0);
        assertEquals("arn:aws:events:eu-west-1:000000000000:event-bus/my-target-bus",
                entry.get("EventBusName"));
        assertEquals("myapp.orders", entry.get("Source"));
        assertEquals("Order.Created", entry.get("DetailType"));
        assertEquals("{\"orderId\":\"o-1\"}", entry.get("Detail"));
        assertEquals("[\"arn:aws:s3:::b\"]", entry.get("Resources").toString());
    }

    @SuppressWarnings("unchecked")
    @Test
    void invokeTarget_eventBusTargetWithInputTransformer_usesOriginalSourceAndTransformedDetail() {
        InputTransformer transformer = new InputTransformer(
                Map.of("id", "$.detail.orderId"),
                "{\"remapped\":\"<id>\"}");
        Target target = new Target("id1",
                "arn:aws:events:eu-west-1:000000000000:event-bus/my-target-bus",
                null, null);
        target.setInputTransformer(transformer);
        String event = "{\"source\":\"myapp.orders\",\"detail-type\":\"Order.Created\","
                + "\"detail\":{\"orderId\":\"o-1\"}}";

        invoker.invokeTarget(target, event, "eu-west-1");

        ArgumentCaptor<List<Map<String, Object>>> captor = ArgumentCaptor.forClass(List.class);
        verify(eventBridgeService).putEvents(captor.capture(), eq("eu-west-1"), isNull());
        Map<String, Object> entry = captor.getValue().get(0);
        assertEquals("myapp.orders", entry.get("Source"));
        assertEquals("Order.Created", entry.get("DetailType"));
        assertEquals("{\"remapped\":\"o-1\"}", entry.get("Detail"));
    }

    @SuppressWarnings("unchecked")
    @Test
    void invokeTarget_eventBusTarget_preservesOriginAccountAndRegion() {
        Target target = new Target("id1",
                "arn:aws:events:eu-west-1:000000000000:event-bus/my-target-bus",
                null, null);
        String event = "{\"source\":\"myapp.orders\",\"detail-type\":\"Order.Created\","
                + "\"account\":\"111122223333\",\"region\":\"eu-central-1\","
                + "\"detail\":{\"orderId\":\"o-1\"}}";

        invoker.invokeTarget(target, event, "eu-west-1");

        ArgumentCaptor<List<Map<String, Object>>> captor = ArgumentCaptor.forClass(List.class);
        verify(eventBridgeService).putEvents(captor.capture(), eq("eu-west-1"), isNull());
        Map<String, Object> entry = captor.getValue().get(0);
        assertEquals("111122223333", entry.get("Account"));
        assertEquals("eu-central-1", entry.get("Region"));
    }

    @SuppressWarnings("unchecked")
    @Test
    void invokeTarget_eventBusTargetWithNullResources_omitsResourcesEntry() {
        Target target = new Target("id1",
                "arn:aws:events:eu-west-1:000000000000:event-bus/my-target-bus",
                null, null);
        String event = "{\"source\":\"myapp.orders\",\"detail-type\":\"Order.Created\","
                + "\"resources\":null,\"detail\":{\"orderId\":\"o-1\"}}";

        invoker.invokeTarget(target, event, "eu-west-1");

        ArgumentCaptor<List<Map<String, Object>>> captor = ArgumentCaptor.forClass(List.class);
        verify(eventBridgeService).putEvents(captor.capture(), eq("eu-west-1"), isNull());
        Map<String, Object> entry = captor.getValue().get(0);
        assertFalse(entry.containsKey("Resources"));
        assertEquals("{\"orderId\":\"o-1\"}", entry.get("Detail"));
    }

    @Test
    void invokeTarget_eventBusTargetWithNonJsonInput_dropsWithoutPublishing() {
        Target target = new Target("id1",
                "arn:aws:events:eu-west-1:000000000000:event-bus/my-target-bus",
                null, null);
        target.setInputTransformer(new InputTransformer(
                Map.of("bucket", "$.detail.bucket.name"),
                "bucket=<bucket>"));

        invoker.invokeTarget(target, "{\"source\":\"aws.s3\"}", "eu-west-1");

        verify(eventBridgeService, never()).putEvents(anyList(), anyString(), any());
    }

    @Test
    void invokeTarget_eventBusTargetRejectionThrows() {
        when(eventBridgeService.putEvents(anyList(), anyString(), any()))
                .thenReturn(new EventBridgeService.PutEventsResult(1, List.of(Map.of(
                        "ErrorCode", "InvalidArgument",
                        "ErrorMessage", "EventBus not found: my-target-bus"))));
        Target target = new Target("id1",
                "arn:aws:events:eu-west-1:000000000000:event-bus/my-target-bus",
                null, null);

        AwsException error = assertThrows(AwsException.class,
                () -> invoker.invokeTarget(target, "{\"source\":\"s\",\"detail\":{}}", "eu-west-1"));

        assertEquals("InvalidArgument", error.getErrorCode());
        assertEquals("EventBus not found: my-target-bus", error.getMessage());
        assertEquals(400, error.getHttpStatus());
    }

    @Test
    void invokeTarget_eventBusTargetWithoutEventBridgeService_skipsWithoutThrowing() {
        EventBridgeInvoker bare = new EventBridgeInvoker(
                mock(LambdaService.class),
                sqsService,
                mock(SnsService.class),
                JacksonConfig.jsonMapper(),
                mock(EmulatorConfig.class));
        Target target = new Target("id1",
                "arn:aws:events:eu-west-1:000000000000:event-bus/my-target-bus",
                null, null);

        assertDoesNotThrow(() -> bare.invokeTarget(target, "{\"detail\":{}}", "eu-west-1"));
    }

    @SuppressWarnings("unchecked")
    @Test
    void invokeTarget_eventBusTarget_keepsTheReplayName() {
        Target target = new Target("id1",
                "arn:aws:events:eu-west-1:000000000000:event-bus/my-target-bus",
                null, null);

        invoker.invokeTarget(target,
                "{\"source\":\"my.app\",\"detail-type\":\"T\",\"replay-name\":\"r1\",\"detail\":{}}", "eu-west-1");

        ArgumentCaptor<List<Map<String, Object>>> captor = ArgumentCaptor.forClass(List.class);
        verify(eventBridgeService).putEvents(captor.capture(), eq("eu-west-1"), isNull());
        assertEquals("{\"replay-name\":\"r1\"}",
                captor.getValue().get(0).get(EventBridgeService.OTHER_FIELDS).toString());
    }

    @SuppressWarnings("unchecked")
    @Test
    void invokeTarget_eventBusTargetInAnotherAccount_forwardsUnderArnAccount() {
        Target target = new Target("id1",
                "arn:aws:events:eu-west-1:000000000002:event-bus/other-account-bus",
                null, null);
        String event = "{\"source\":\"myapp.orders\",\"detail-type\":\"Order.Created\","
                + "\"detail\":{\"orderId\":\"o-1\"}}";

        invoker.invokeTarget(target, event, "eu-west-1");

        ArgumentCaptor<List<Map<String, Object>>> captor = ArgumentCaptor.forClass(List.class);
        verify(eventBridgeService).putEvents(captor.capture(), eq("eu-west-1"), eq("000000000002"));
        assertEquals("arn:aws:events:eu-west-1:000000000002:event-bus/other-account-bus",
                captor.getValue().get(0).get("EventBusName"));
    }

    @Test
    void invokeTarget_eventBusTargetInSameAccount_forwardsWithNullAccount() {
        Target target = new Target("id1",
                "arn:aws:events:eu-west-1:000000000000:event-bus/my-target-bus",
                null, null);

        invoker.invokeTarget(target, "{\"source\":\"s\",\"detail\":{}}", "eu-west-1");

        verify(eventBridgeService).putEvents(anyList(), eq("eu-west-1"), isNull());
    }

    @Test
    void invokeTarget_eventBusTargetWithAccountlessArn_forwardsWithNullAccount() {
        Target target = new Target("id1",
                "arn:aws:events:eu-west-1::event-bus/my-target-bus",
                null, null);

        // Distinct from the same-account case: accountId() is "" here, not null.
        invoker.invokeTarget(target, "{\"source\":\"s\",\"detail\":{}}", "eu-west-1");

        verify(eventBridgeService).putEvents(anyList(), eq("eu-west-1"), isNull());
    }

    @Test
    void invokeTarget_eventBusTargetWithScalarJsonInput_dropsWithoutPublishing() {
        Target target = new Target("id1",
                "arn:aws:events:eu-west-1:000000000000:event-bus/my-target-bus",
                "\"hello\"", null);

        invoker.invokeTarget(target, "{\"source\":\"myapp.orders\",\"detail\":{}}", "eu-west-1");

        verify(eventBridgeService, never()).putEvents(anyList(), anyString(), any());
    }

    @Test
    void invokeTarget_eventBusTargetWithArrayInput_dropsWithoutPublishing() {
        Target target = new Target("id1",
                "arn:aws:events:eu-west-1:000000000000:event-bus/my-target-bus",
                "[1,2]", null);

        invoker.invokeTarget(target, "{\"source\":\"myapp.orders\",\"detail\":{}}", "eu-west-1");

        verify(eventBridgeService, never()).putEvents(anyList(), anyString(), any());
    }

    @Test
    void invokeTarget_eventBusTargetWithNumericInput_dropsWithoutPublishing() {
        Target target = new Target("id1",
                "arn:aws:events:eu-west-1:000000000000:event-bus/my-target-bus",
                "123", null);

        invoker.invokeTarget(target, "{\"source\":\"myapp.orders\",\"detail\":{}}", "eu-west-1");

        verify(eventBridgeService, never()).putEvents(anyList(), anyString(), any());
    }

    @Test
    void invokeTarget_eventBusTargetWithScalarEnvelopeDetail_dropsWithoutPublishing() {
        Target target = new Target("id1",
                "arn:aws:events:eu-west-1:000000000000:event-bus/my-target-bus",
                null, null);
        // No input override: the scalar arrives on the envelope itself, which the
        // PutEvents handler permits today.
        String event = "{\"source\":\"myapp.orders\",\"detail-type\":\"Order.Created\","
                + "\"detail\":\"hello\"}";

        invoker.invokeTarget(target, event, "eu-west-1");

        verify(eventBridgeService, never()).putEvents(anyList(), anyString(), any());
    }

    @Test
    void invokeTarget_eventBusV2Target_forwardsTheEventNamedByTheRule() {
        EventBridgeV2Service eventBridgeV2Service = mock(EventBridgeV2Service.class);
        EventBridgeInvoker forwarding = invokerWith(eventBridgeV2Service);
        String busArn = "arn:aws:events:us-east-1:000000000000:event-busv2/orders/zzzzzzzzzzzzzzzzzzzzzzzzz";
        String event = "{\"id\":\"e1\",\"source\":\"aws.ssm\",\"detail-type\":\"x\",\"detail\":{}}";

        forwarding.invokeTarget(new Target("abcdefghijklmnopqrstuvwxy", busArn, null, null), event, "us-east-1",
                "arn:aws:events:us-east-1:000000000000:rule/abcdefghijklmnopqrstuvwxy");

        verify(eventBridgeV2Service).forwardServiceEvent(busArn,
                "arn:aws:events:us-east-1:000000000000:rule/abcdefghijklmnopqrstuvwxy", event);
        verify(eventBridgeService, never()).putEvents(anyList(), anyString(), any());
    }

    @Test
    void invokeTarget_eventBusV2TargetWithoutTheRuleDeliversNothing() {
        EventBridgeV2Service eventBridgeV2Service = mock(EventBridgeV2Service.class);

        invokerWith(eventBridgeV2Service).invokeTarget(new Target("id1",
                "arn:aws:events:us-east-1:000000000000:event-busv2/orders/zzzzzzzzzzzzzzzzzzzzzzzzz", null, null),
                "{}", "us-east-1");

        verifyNoInteractions(eventBridgeV2Service);
    }

    private EventBridgeInvoker invokerWith(EventBridgeV2Service eventBridgeV2Service) {
        EmulatorConfig config = mock(EmulatorConfig.class, Mockito.RETURNS_DEEP_STUBS);
        return new EventBridgeInvoker(lambdaService, sqsService, mock(SnsService.class), batchService,
                firehoseService, null, eventBridgeService, ecsService, null, stepFunctionsService,
                mock(RedshiftDataService.class), null, mock(ServiceRegistry.class), regionResolver,
                JacksonConfig.jsonMapper(), config, null, eventBridgeV2Service);
    }
}
