package io.floci.aws.services.pipes;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.ServiceRegistry;
import io.floci.aws.services.eventbridge.EventBridgeService;
import io.floci.aws.services.kinesis.KinesisService;
import io.floci.aws.services.lambda.LambdaArnUtils;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.pipes.model.DesiredState;
import io.floci.aws.services.pipes.model.Pipe;
import io.floci.aws.services.redshiftdata.RedshiftDataTargetSubmitter;
import io.floci.aws.services.redshiftdata.RedshiftTargetAuthorizer;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.stepfunctions.StepFunctionsService;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@ResourceLock(ParallelLocks.PORTS)
class PipesTargetInvokerTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String FIFO_ARN = "arn:aws:sqs:us-east-1:000000000000:target.fifo";
    private static final String STREAM_ARN = "arn:aws:kinesis:eu-west-1:111111111111:stream/target-stream";
    private static final String BUS_ARN = "arn:aws:events:us-east-1:000000000000:event-bus/orders-bus";

    @Mock private LambdaService lambdaService;
    @Mock private SqsService sqsService;
    @Mock private SnsService snsService;
    @Mock private KinesisService kinesisService;
    @Mock private EventBridgeService eventBridgeService;
    @Mock private StepFunctionsService stepFunctionsService;
    @Mock private RedshiftDataTargetSubmitter redshiftSubmitter;
    @Mock private RedshiftTargetAuthorizer redshiftAuthorizer;
    @Mock private ServiceRegistry serviceRegistry;
    @Mock private EmulatorConfig config;

    private PipesTargetInvoker invoker;

    @BeforeEach
    void setUp() {
        when(config.effectiveBaseUrl()).thenReturn("http://localhost:4566");
        invoker = new PipesTargetInvoker(lambdaService, sqsService, snsService, kinesisService,
                eventBridgeService, stepFunctionsService, redshiftSubmitter, redshiftAuthorizer, serviceRegistry,
                MAPPER, config);
    }

    private static final String CLUSTER = "arn:aws:redshift:us-east-1:000000000000:cluster:analytics";
    private static final String PIPE_ROLE = "arn:aws:iam::000000000000:role/PipeRole";

    private Pipe redshiftPipe(String targetParametersJson) throws Exception {
        Pipe pipe = createPipe(CLUSTER, (ObjectNode) MAPPER.readTree(targetParametersJson));
        pipe.setRoleArn(PIPE_ROLE);
        pipe.setAccountId("000000000000");
        return pipe;
    }

    @Test
    void redshiftTarget_submitsTheSqlsUnderThePipeRoleAndReadsPathsFromTheSourceEvent() throws Exception {
        when(serviceRegistry.isServiceEnabled("redshift-data")).thenReturn(true);
        Pipe pipe = redshiftPipe("""
                {"InputTemplate":"{\\"ignored\\": <$.messageId>}",
                 "RedshiftDataParameters":{"Database":"dev","DbUser":"admin","StatementName":"load",
                   "Sqls":["$.body.first","INSERT INTO t VALUES (2)"],"WithEvent":true}}""");
        String event = "{\"messageId\":\"m1\",\"body\":\"{\\\"first\\\":\\\"INSERT INTO t VALUES (1)\\\"}\"}";

        invoker.invoke(pipe, event, "us-east-1");

        ArgumentCaptor<RedshiftDataTargetSubmitter.Statement> statement = ArgumentCaptor.captor();
        ArgumentCaptor<UnaryOperator<String>> resolver = ArgumentCaptor.captor();
        ArgumentCaptor<RedshiftDataTargetSubmitter.RoleCheck> roleCheck = ArgumentCaptor.captor();
        verify(redshiftSubmitter).submit(eq(CLUSTER), statement.capture(), eq(PIPE_ROLE), eq("000000000000"),
                eq("us-east-1"), resolver.capture(), roleCheck.capture());
        assertEquals("dev", statement.getValue().database());
        assertEquals("admin", statement.getValue().dbUser());
        assertEquals("load", statement.getValue().statementName());
        assertEquals(List.of("$.body.first", "INSERT INTO t VALUES (2)"), statement.getValue().sqls());
        assertNull(statement.getValue().sql());
        assertEquals(Boolean.TRUE, statement.getValue().withEvent());
        // The path reads the event as it arrived, not what InputTemplate made of it.
        assertEquals("INSERT INTO t VALUES (1)", resolver.getValue().apply("$.body.first"));
        assertEquals("INSERT INTO t VALUES (2)", resolver.getValue().apply("INSERT INTO t VALUES (2)"));
        roleCheck.getValue().refusal(List.of());
        verify(redshiftAuthorizer).refusal("pipes.amazonaws.com", PIPE_ROLE, "000000000000", pipe.getArn(), List.of());
        verifyNoInteractions(lambdaService, sqsService, snsService, eventBridgeService, stepFunctionsService);
    }

    @Test
    void redshiftTarget_readsPathsFromAnArrayEnrichmentResponse() throws Exception {
        when(serviceRegistry.isServiceEnabled("redshift-data")).thenReturn(true);
        Pipe pipe = redshiftPipe("{\"RedshiftDataParameters\":{\"Database\":\"dev\",\"Sqls\":[\"$[0].statement\"]}}");

        invoker.invoke(pipe, "[{\"statement\":\"INSERT INTO t VALUES (1)\"}]", "us-east-1");

        ArgumentCaptor<UnaryOperator<String>> resolver = ArgumentCaptor.captor();
        verify(redshiftSubmitter).submit(any(), any(), any(), any(), any(), resolver.capture(), any());
        assertEquals("INSERT INTO t VALUES (1)", resolver.getValue().apply("$[0].statement"));
    }

    @Test
    void redshiftTarget_readsPathsFromAKafkaValueDeliveredAsBase64() throws Exception {
        when(serviceRegistry.isServiceEnabled("redshift-data")).thenReturn(true);
        Pipe pipe = redshiftPipe("{\"RedshiftDataParameters\":{\"Database\":\"dev\","
                + "\"Sqls\":[\"$.value.statement\",\"$.key\"]}}");
        String value = Base64.getEncoder().encodeToString(
                "{\"statement\":\"INSERT INTO t VALUES (1)\"}".getBytes(StandardCharsets.UTF_8));
        String key = Base64.getEncoder().encodeToString(
                "order-1".getBytes(StandardCharsets.UTF_8));
        String event = "{\"eventSource\":\"SelfManagedKafka\",\"topic\":\"orders\",\"key\":\"" + key
                + "\",\"value\":\"" + value + "\"}";

        invoker.invoke(pipe, event, "us-east-1");

        ArgumentCaptor<UnaryOperator<String>> resolver = ArgumentCaptor.captor();
        verify(redshiftSubmitter).submit(any(), any(), any(), any(), any(), resolver.capture(), any());
        assertEquals("INSERT INTO t VALUES (1)", resolver.getValue().apply("$.value.statement"));
        assertEquals("order-1", resolver.getValue().apply("$.key"));
    }

    @Test
    void redshiftTarget_readsPathsFromAKinesisDataDeliveredAsBase64() throws Exception {
        when(serviceRegistry.isServiceEnabled("redshift-data")).thenReturn(true);
        Pipe pipe = redshiftPipe("{\"RedshiftDataParameters\":{\"Database\":\"dev\","
                + "\"Sqls\":[\"$[0].data.statement\",\"$[0].data\"]}}");
        String data = Base64.getEncoder().encodeToString(
                "{\"statement\":\"INSERT INTO t VALUES (1)\"}".getBytes(StandardCharsets.UTF_8));
        String event = "[{\"eventSource\":\"aws:kinesis\",\"partitionKey\":\"p\",\"data\":\""
                + data + "\"}]";

        invoker.invoke(pipe, event, "us-east-1");

        ArgumentCaptor<UnaryOperator<String>> resolver = ArgumentCaptor.captor();
        verify(redshiftSubmitter).submit(any(), any(), any(), any(), any(), resolver.capture(), any());
        assertEquals("INSERT INTO t VALUES (1)", resolver.getValue().apply("$[0].data.statement"));
        assertEquals("{\"statement\":\"INSERT INTO t VALUES (1)\"}", resolver.getValue().apply("$[0].data"));
    }

    @Test
    void extractJsonPath_decodesBase64OnlyInKafkaAndKinesisSourceRecords() {
        String encoded = Base64.getEncoder().encodeToString("hello".getBytes(StandardCharsets.UTF_8));
        String kafka = "{\"eventSource\":\"aws:kafka\",\"key\":\"" + encoded + "\",\"value\":\"" + encoded + "\"}";
        String kinesis = "{\"eventSource\":\"aws:kinesis\",\"data\":\"" + encoded + "\"}";

        assertEquals("\"hello\"", invoker.extractJsonPath("$.key", kafka));
        assertEquals("\"hello\"", invoker.extractJsonPath("$.value", kafka));
        assertEquals("\"hello\"", invoker.extractJsonPath("$.data", kinesis));
    }

    @Test
    void extractJsonPath_leavesFieldsOfAnEnrichmentResponseOrAnSqsBodyUnchanged() {
        String encoded = Base64.getEncoder().encodeToString("hello".getBytes(StandardCharsets.UTF_8));
        String enriched = "{\"data\":\"" + encoded + "\",\"key\":\"" + encoded + "\",\"value\":\"" + encoded
                + "\",\"body\":\"" + encoded + "\"}";

        for (String path : List.of("$.data", "$.key", "$.value", "$.body")) {
            assertEquals("\"" + encoded + "\"", invoker.extractJsonPath(path, enriched), path);
        }
        assertEquals("\"" + encoded + "\"", invoker.extractJsonPath("$.key", "{\"key\":\"" + encoded + "\"}"));
    }

    @Test
    void inputTemplate_readsAFieldOfBase64KinesisData() {
        String data = Base64.getEncoder().encodeToString("{\"id\":7}".getBytes(StandardCharsets.UTF_8));
        String event = "{\"eventSource\":\"aws:kinesis\",\"data\":\"" + data + "\"}";

        assertEquals("{\"id\": 7}", invoker.applyInputTemplate("{\"id\": <$.data.id>}", event));
    }

    @Test
    void redshiftTarget_aPathThatResolvesToNothingIsAValidationError() throws Exception {
        when(serviceRegistry.isServiceEnabled("redshift-data")).thenReturn(true);
        Pipe pipe = redshiftPipe("{\"RedshiftDataParameters\":{\"Database\":\"dev\",\"Sqls\":[\"$.body.missing\"]}}");

        invoker.invoke(pipe, "{\"messageId\":\"m1\",\"body\":\"{}\"}", "us-east-1");

        ArgumentCaptor<UnaryOperator<String>> resolver = ArgumentCaptor.captor();
        verify(redshiftSubmitter).submit(any(), any(), any(), any(), any(), resolver.capture(), any());
        AwsException error = assertThrows(AwsException.class, () -> resolver.getValue().apply("$.body.missing"));
        assertEquals("ValidationException", error.getErrorCode());
    }

    @Test
    void redshiftTarget_withoutSqlsIsRejectedBeforeSubmitting() throws Exception {
        when(serviceRegistry.isServiceEnabled("redshift-data")).thenReturn(true);
        Pipe pipe = redshiftPipe("{\"RedshiftDataParameters\":{\"Database\":\"dev\"}}");

        AwsException error = assertThrows(AwsException.class, () -> invoker.invoke(pipe, "{}", "us-east-1"));

        assertEquals("ValidationException", error.getErrorCode());
        verifyNoInteractions(redshiftSubmitter);
    }

    @Test
    void redshiftTarget_isNotDeliveredWhenTheDataApiIsDisabled() throws Exception {
        when(serviceRegistry.isServiceEnabled("redshift-data")).thenReturn(false);
        Pipe pipe = redshiftPipe("{\"RedshiftDataParameters\":{\"Sqls\":[\"SELECT 1\"]}}");

        AwsException error = assertThrows(AwsException.class, () -> invoker.invoke(pipe, "{}", "us-east-1"));

        assertEquals("ServiceNotAvailableException", error.getErrorCode());
        verifyNoInteractions(redshiftSubmitter);
    }

    private ObjectNode eventBusParameters(String source, String detailType) {
        ObjectNode tp = MAPPER.createObjectNode();
        ObjectNode ebParams = tp.putObject("EventBridgeEventBusParameters");
        ebParams.put("Source", source);
        ebParams.put("DetailType", detailType);
        return tp;
    }

    private Pipe createPipe(String targetArn, ObjectNode targetParameters) {
        Pipe pipe = new Pipe();
        pipe.setName("test-pipe");
        pipe.setArn("arn:aws:pipes:us-east-1:000000000000:pipe/test-pipe");
        pipe.setSource("arn:aws:sqs:us-east-1:000000000000:source");
        pipe.setTarget(targetArn);
        pipe.setDesiredState(DesiredState.RUNNING);
        pipe.setTargetParameters(targetParameters);
        return pipe;
    }

    @Test
    void inputTemplate_replacesPlaceholders() {
        String region = "us-east-1";
        ObjectNode tp = MAPPER.createObjectNode();
        tp.put("InputTemplate", "{\"id\": <$.messageId>, \"content\": <$.body>}");

        Pipe pipe = createPipe("arn:aws:sqs:" + region + ":000000000000:target", tp);
        String payload = "{\"messageId\": \"msg-123\", \"body\": \"hello world\"}";

        invoker.invoke(pipe, payload, region);

        ArgumentCaptor<String> captor = ArgumentCaptor.forClass(String.class);
        verify(sqsService).sendMessage(anyString(), captor.capture(), isNull(), isNull(), isNull(), eq(region));
        String sent = captor.getValue();
        assertEquals("{\"id\": \"msg-123\", \"content\": \"hello world\"}", sent);
    }

    private ObjectNode sqsParameters(String groupId, String dedupId) {
        ObjectNode tp = MAPPER.createObjectNode();
        ObjectNode sqs = tp.putObject("SqsQueueParameters");
        if (groupId != null) {
            sqs.put("MessageGroupId", groupId);
        }
        if (dedupId != null) {
            sqs.put("MessageDeduplicationId", dedupId);
        }
        return tp;
    }

    @Test
    void sqs_literalGroupAndDeduplicationIdsReachTheQueue() {
        Pipe pipe = createPipe(FIFO_ARN, sqsParameters("grp", "dup"));

        invoker.invoke(pipe, "{\"g\":\"other\"}", "us-east-1");

        verify(sqsService).sendMessage(anyString(), eq("{\"g\":\"other\"}"), isNull(), eq("grp"), eq("dup"),
                eq("us-east-1"));
    }

    @Test
    void sqs_pathsReadTheEventBeforeTheTemplateRenders() {
        ObjectNode tp = sqsParameters("$.body.g", "$.body.d");
        tp.put("InputTemplate", "{\"t\": <$.body.g>}");
        Pipe pipe = createPipe(FIFO_ARN, tp);

        invoker.invoke(pipe, "{\"body\":{\"g\":\"grp\",\"d\":7}}", "us-east-1");

        verify(sqsService).sendMessage(anyString(), eq("{\"t\": \"grp\"}"), isNull(), eq("grp"), eq("7"),
                eq("us-east-1"));
    }

    @Test
    void sqs_anObjectPathBecomesItsCompactJson() {
        Pipe pipe = createPipe(FIFO_ARN, sqsParameters("$.body.o", null));

        invoker.invoke(pipe, "{\"body\":{\"o\":{\"a\":1,\"b\":\"c\"}}}", "us-east-1");

        verify(sqsService).sendMessage(anyString(), anyString(), isNull(), eq("{\"a\":1,\"b\":\"c\"}"), isNull(),
                eq("us-east-1"));
    }

    @Test
    void sqs_aPathNamingNothingThrowsAndSendsNothing() {
        Pipe pipe = createPipe(FIFO_ARN, sqsParameters("$.body.missing", null));

        RuntimeException ex = assertThrows(RuntimeException.class,
                () -> invoker.invoke(pipe, "{\"body\":{\"g\":\"grp\"}}", "us-east-1"));

        assertTrue(ex.getMessage().contains("$.body.missing"), ex.getMessage());
        verifyNoInteractions(sqsService);
    }

    @Test
    void sqs_aDeduplicationPathNamingNothingThrowsAndSendsNothing() {
        Pipe pipe = createPipe(FIFO_ARN, sqsParameters("grp", "$.body.missing"));

        assertThrows(RuntimeException.class,
                () -> invoker.invoke(pipe, "{\"body\":{\"g\":\"grp\"}}", "us-east-1"));

        verifyNoInteractions(sqsService);
    }

    private Pipe kinesisPipe(String partitionKey, String inputTemplate) {
        ObjectNode tp = MAPPER.createObjectNode();
        if (partitionKey != null) {
            tp.putObject("KinesisStreamParameters").put("PartitionKey", partitionKey);
        }
        if (inputTemplate != null) {
            tp.put("InputTemplate", inputTemplate);
        }
        return createPipe(STREAM_ARN, tp);
    }

    private void verifyKinesisPut(String data, String partitionKey) {
        verify(kinesisService).putRecordForAccount(eq("111111111111"), eq("target-stream"),
                eq(data.getBytes(StandardCharsets.UTF_8)), eq(partitionKey), eq("eu-west-1"));
    }

    @Test
    void kinesis_literalPartitionKeyAndEventDataReachTheStreamTheArnNames() {
        invoker.invoke(kinesisPipe("pk", null), "{\"a\":1}", "us-east-1");

        verifyKinesisPut("{\"a\":1}", "pk");
    }

    @Test
    void kinesis_pathPartitionKeyReadsTheEventBeforeTheTemplateRenders() {
        invoker.invoke(kinesisPipe("$.body.k", "{\"t\": <$.body.k>}"), "{\"body\":{\"k\":\"key1\"}}",
                "us-east-1");

        verifyKinesisPut("{\"t\": \"key1\"}", "key1");
    }

    @Test
    void kinesis_aNumberAtThePathBecomesItsText() {
        invoker.invoke(kinesisPipe("$.body.k", null), "{\"body\":{\"k\":42}}", "us-east-1");

        verifyKinesisPut("{\"body\":{\"k\":42}}", "42");
    }

    @Test
    void kinesis_aPathNamingNothingThrowsAndPutsNothing() {
        Pipe pipe = kinesisPipe("$.body.missing", null);

        RuntimeException ex = assertThrows(RuntimeException.class,
                () -> invoker.invoke(pipe, "{\"body\":{\"k\":1}}", "us-east-1"));

        assertTrue(ex.getMessage().contains("$.body.missing"), ex.getMessage());
        verifyNoInteractions(kinesisService);
    }

    @Test
    void kinesis_anEmptyPartitionKeyThrowsAndPutsNothing() {
        Pipe pipe = kinesisPipe("", null);

        AwsException ex = assertThrows(AwsException.class, () -> invoker.invoke(pipe, "{\"a\":1}", "us-east-1"));

        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals("1 validation error detected: Value '' at 'records.1.member.partitionKey' failed to satisfy"
                + " constraint: Member must have length greater than or equal to 1", ex.getMessage());
        verifyNoInteractions(kinesisService);
    }

    @Test
    void kinesis_aPathResolvingToMoreThan256CharactersThrowsAndPutsNothing() {
        String key = "a".repeat(257);
        Pipe pipe = kinesisPipe("$.body.k", null);

        AwsException ex = assertThrows(AwsException.class,
                () -> invoker.invoke(pipe, "{\"body\":{\"k\":\"" + key + "\"}}", "us-east-1"));

        assertEquals("1 validation error detected: Value '" + key + "' at 'records.1.member.partitionKey'"
                + " failed to satisfy constraint: Member must have length less than or equal to 256",
                ex.getMessage());
        verifyNoInteractions(kinesisService);
    }

    @Test
    void kinesis_a256CharacterPartitionKeyIsWritten() {
        String key = "a".repeat(256);

        invoker.invoke(kinesisPipe(key, null), "{\"a\":1}", "us-east-1");

        verifyKinesisPut("{\"a\":1}", key);
    }

    @Test
    void inputTemplate_missingFieldReplacesWithEmpty() {
        String region = "us-east-1";
        ObjectNode tp = MAPPER.createObjectNode();
        tp.put("InputTemplate", "{\"id\": \"<$.nonexistent>\"}");

        Pipe pipe = createPipe("arn:aws:sqs:" + region + ":000000000000:target", tp);
        String payload = "{\"messageId\": \"msg-123\"}";

        invoker.invoke(pipe, payload, region);

        ArgumentCaptor<String> captor = ArgumentCaptor.forClass(String.class);
        verify(sqsService).sendMessage(anyString(), captor.capture(), isNull(), isNull(), isNull(), eq(region));
        assertEquals("{\"id\": \"\"}", captor.getValue());
    }

    @Test
    void noInputTemplate_passesPayloadUnchanged() {
        String region = "us-east-1";

        Pipe pipe = createPipe("arn:aws:sqs:" + region + ":000000000000:target", null);
        String payload = "{\"Records\": []}";

        invoker.invoke(pipe, payload, region);

        verify(sqsService).sendMessage(anyString(), eq(payload), isNull(), isNull(), isNull(), eq(region));
    }

    @Test
    void targetAndEnrichmentKeepTheAliasOfAFunctionNamedFunction() {
        String region = "us-east-1";
        String arn = "arn:aws:lambda:us-east-1:000000000000:function:function:live";
        Pipe pipe = createPipe(arn, null);
        pipe.setEnrichment(arn);
        when(lambdaService.invoke(eq(region), anyString(), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(new InvokeResult(200, null, "[{}]".getBytes(StandardCharsets.UTF_8), null, "req"));

        invoker.invoke(pipe, invoker.applyEnrichment(pipe, "[]", region), region);

        ArgumentCaptor<String> references = ArgumentCaptor.forClass(String.class);
        verify(lambdaService, times(2)).invoke(eq(region), references.capture(), any(byte[].class),
                eq(InvocationType.RequestResponse));
        for (String reference : references.getAllValues()) {
            assertEquals(new LambdaArnUtils.ResolvedFunctionRef("function", "live", null, null),
                    LambdaArnUtils.resolve(reference));
        }
    }

    @Test
    void invoke_keepsTheQualifierOfTheTargetFunctionArn() {
        Pipe pipe = createPipe("arn:aws:lambda:us-east-1:000000000000:function:my-fn:PROD", null);
        when(lambdaService.invoke(anyString(), anyString(), any(byte[].class), any(InvocationType.class)))
                .thenReturn(new InvokeResult(200, null, "{}".getBytes(), null, "req"));

        invoker.invoke(pipe, "{}", "us-east-1");

        verify(lambdaService).invoke(eq("us-east-1"), eq("function:my-fn:PROD"), any(byte[].class), eq(InvocationType.RequestResponse));
    }

    @Test
    void invoke_throwsOnDeliveryFailure() {
        Pipe pipe = createPipe("arn:aws:lambda:us-east-1:000000000000:function:my-fn", null);
        doThrow(new RuntimeException("boom")).when(lambdaService)
                .invoke(anyString(), anyString(), any(byte[].class), any(InvocationType.class));

        assertThrows(RuntimeException.class, () ->
                invoker.invoke(pipe, "{}", "us-east-1"));
    }

    @Test
    void invoke_surfacesAThrottledTargetFunctionAsAFailure() {
        Pipe pipe = createPipe("arn:aws:lambda:us-east-1:000000000000:function:my-fn", null);
        doThrow(new AwsException("TooManyRequestsException", "Rate Exceeded.", 429)).when(lambdaService)
                .invoke(anyString(), anyString(), any(byte[].class), any(InvocationType.class));

        AwsException thrown = assertThrows(AwsException.class, () -> invoker.invoke(pipe, "{}", "us-east-1"));
        assertEquals("TooManyRequestsException", thrown.getErrorCode());
    }

    @Test
    void publishDeadLetter_publishesTheMessageWithoutASubjectOrAttributes() {
        String topic = "arn:aws:sns:eu-west-1:000000000000:pipe-dlq-topic";

        invoker.publishDeadLetter(topic, "{\"version\":\"1.0\"}", "us-east-1");

        verify(snsService).publish(topic, null, "{\"version\":\"1.0\"}", null, "eu-west-1");
    }

    @Test
    void inputTemplate_objectValuePreservedAsJson() {
        String region = "us-east-1";
        ObjectNode tp = MAPPER.createObjectNode();
        tp.put("InputTemplate", "{\"data\": <$.nested>}");

        Pipe pipe = createPipe("arn:aws:sqs:" + region + ":000000000000:target", tp);
        String payload = "{\"nested\": {\"key\": \"value\"}}";

        invoker.invoke(pipe, payload, region);

        ArgumentCaptor<String> captor = ArgumentCaptor.forClass(String.class);
        verify(sqsService).sendMessage(anyString(), captor.capture(), isNull(), isNull(), isNull(), eq(region));
        assertEquals("{\"data\": {\"key\":\"value\"}}", captor.getValue());
    }

    // ──────────────────────────── applyInputTemplate unit ────────────────────────────

    @Test
    void applyInputTemplate_noPlaceholders_returnsTemplate() {
        String result = invoker.applyInputTemplate("static text", "{}");
        assertEquals("static text", result);
    }

    @Test
    void extractJsonPath_returnsTextValue() {
        assertEquals("\"hello\"", invoker.extractJsonPath("$.body", "{\"body\": \"hello\"}"));
    }

    @Test
    void extractJsonPath_returnsNullForMissing() {
        assertNull(invoker.extractJsonPath("$.missing", "{\"body\": \"hello\"}"));
    }

    @Test
    void extractJsonPath_arrayIndex() {
        String json = "{\"Records\": [{\"body\": \"first\"}, {\"body\": \"second\"}]}";
        assertEquals("\"first\"", invoker.extractJsonPath("$.Records[0].body", json));
        assertEquals("\"second\"", invoker.extractJsonPath("$.Records[1].body", json));
    }

    @Test
    void extractJsonPath_numericValue() {
        assertEquals("42", invoker.extractJsonPath("$.count", "{\"count\": 42}"));
    }

    @Test
    void extractJsonPath_booleanValue() {
        assertEquals("true", invoker.extractJsonPath("$.active", "{\"active\": true}"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void eventBridge_usesEventBridgeEventBusParameters() {
        ObjectNode tp = MAPPER.createObjectNode();
        ObjectNode ebParams = tp.putObject("EventBridgeEventBusParameters");
        ebParams.put("Source", "registration-service");
        ebParams.put("DetailType", "USER_REGISTRATION_COMPLETED");

        Pipe pipe = createPipe("arn:aws:events:us-east-1:000000000000:event-bus/my-bus", tp);
        invoker.invoke(pipe, "{\"user\": \"123\"}", "us-east-1");

        ArgumentCaptor<List<Map<String, Object>>> captor = ArgumentCaptor.forClass(List.class);
        verify(eventBridgeService).putEvents(captor.capture(), eq("us-east-1"));
        Map<String, Object> entry = captor.getValue().get(0);
        assertEquals("my-bus", entry.get("EventBusName"));
        assertEquals("registration-service", entry.get("Source"));
        assertEquals("USER_REGISTRATION_COMPLETED", entry.get("DetailType"));
        assertEquals("{\"user\": \"123\"}", entry.get("Detail"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void eventBridge_fallsBackToDefaults() {
        Pipe pipe = createPipe("arn:aws:events:us-east-1:000000000000:event-bus/default", null);
        invoker.invoke(pipe, "{}", "us-east-1");

        ArgumentCaptor<List<Map<String, Object>>> captor = ArgumentCaptor.forClass(List.class);
        verify(eventBridgeService).putEvents(captor.capture(), eq("us-east-1"));
        Map<String, Object> entry = captor.getValue().get(0);
        assertEquals("default", entry.get("EventBusName"));
        assertEquals("aws.pipes", entry.get("Source"));
        assertEquals("PipeForwarded", entry.get("DetailType"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void eventBridge_readsSourceAndDetailTypeOffThePayload() {
        Pipe pipe = createPipe(BUS_ARN, eventBusParameters("$.Source", "$.DetailType"));

        invoker.invoke(pipe, "{\"Source\":\"orders\",\"DetailType\":\"Order Placed\",\"id\":1}", "us-east-1");

        ArgumentCaptor<List<Map<String, Object>>> captor = ArgumentCaptor.forClass(List.class);
        verify(eventBridgeService).putEvents(captor.capture(), eq("us-east-1"));
        Map<String, Object> entry = captor.getValue().get(0);
        assertEquals("orders", entry.get("Source"));
        assertEquals("Order Placed", entry.get("DetailType"));
        assertEquals("{\"Source\":\"orders\",\"DetailType\":\"Order Placed\",\"id\":1}", entry.get("Detail"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void eventBridge_readsTheParametersOffThePayloadBeforeTheTemplateRenders() {
        ObjectNode tp = eventBusParameters("$.Source", "$.DetailType");
        tp.put("InputTemplate", "<$.Detail>");
        Pipe pipe = createPipe(BUS_ARN, tp);

        invoker.invoke(pipe, """
                {"Source":"orders","DetailType":"Order Placed","Detail":"{\\"id\\":\\"k1\\"}"}""", "us-east-1");

        ArgumentCaptor<List<Map<String, Object>>> captor = ArgumentCaptor.forClass(List.class);
        verify(eventBridgeService).putEvents(captor.capture(), eq("us-east-1"));
        Map<String, Object> entry = captor.getValue().get(0);
        assertEquals("orders", entry.get("Source"));
        assertEquals("Order Placed", entry.get("DetailType"));
        assertEquals("{\"id\":\"k1\"}", entry.get("Detail"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void eventBridge_aStaticValueStaysAsWritten() {
        Pipe pipe = createPipe(BUS_ARN, eventBusParameters("orders", "$.DetailType"));

        invoker.invoke(pipe, "{\"Source\":\"ignored\",\"DetailType\":\"Order Placed\"}", "us-east-1");

        ArgumentCaptor<List<Map<String, Object>>> captor = ArgumentCaptor.forClass(List.class);
        verify(eventBridgeService).putEvents(captor.capture(), eq("us-east-1"));
        assertEquals("orders", captor.getValue().get(0).get("Source"));
        assertEquals("Order Placed", captor.getValue().get(0).get("DetailType"));
    }

    @Test
    void eventBridge_aPathNamingNothingThrowsAndPutsNoEvent() {
        Pipe pipe = createPipe(BUS_ARN, eventBusParameters("$.Source", "$.DetailType"));

        RuntimeException ex = assertThrows(RuntimeException.class,
                () -> invoker.invoke(pipe, "{\"Source\":\"orders\"}", "us-east-1"));

        assertTrue(ex.getMessage().contains("$.DetailType"), ex.getMessage());
        verifyNoInteractions(eventBridgeService);
    }

    @Test
    void inputTemplate_ofOnePlaceholderNamingAStringRendersItVerbatim() {
        assertEquals("{\"id\":\"k1\"}", invoker.applyInputTemplate("<$.Detail>",
                "{\"Detail\":\"{\\\"id\\\":\\\"k1\\\"}\"}"));
        assertEquals("plain text", invoker.applyInputTemplate("<$.Detail>", "{\"Detail\":\"plain text\"}"));
    }

    @Test
    void inputTemplate_ofOnePlaceholderNamingANonStringStaysAsItIs() {
        assertEquals("42", invoker.applyInputTemplate("<$.count>", "{\"count\":42}"));
        assertEquals("{\"id\":1}", invoker.applyInputTemplate("<$.nested>", "{\"nested\":{\"id\":1}}"));
    }

    @Test
    void inputTemplate_aPlaceholderAsAValueStillTakesQuotes() {
        assertEquals("{\"id\": \"m1\"}", invoker.applyInputTemplate("{\"id\": <$.messageId>}", "{\"messageId\":\"m1\"}"));
    }

    @Test
    void inputTemplate_numericNotQuoted() {
        String result = invoker.applyInputTemplate("{\"count\": <$.count>}", "{\"count\": 42}");
        assertEquals("{\"count\": 42}", result);
    }

    @Test
    void inputTemplate_quotedStringPlaceholderIsNotQuotedTwice() throws Exception {
        String result = invoker.applyInputTemplate("{\"messageId\": \"<$.messageId>\"}",
                "{\"messageId\": \"abc-123\"}");

        assertEquals("abc-123", MAPPER.readTree(result).path("messageId").asString());
    }

    @Test
    void inputTemplate_missingPathBecomesEmptyJsonString() throws Exception {
        String result = invoker.applyInputTemplate("{\"taskType\": <$.body.missing>}",
                "{\"body\": \"{\\\"taskType\\\":\\\"x\\\"}\"}");

        assertEquals("", MAPPER.readTree(result).path("taskType").asString());
    }

    @Test
    void inputTemplate_decodesJsonSqsBodyAtItsRoot() throws Exception {
        String result = invoker.applyInputTemplate("{\"body\": <$.body>}",
                "{\"body\": \"{\\\"taskType\\\":\\\"x\\\"}\"}");

        JsonNode body = MAPPER.readTree(result).path("body");
        assertTrue(body.isObject());
        assertEquals("x", body.path("taskType").asString());
    }

    @Test
    void inputTemplate_ingestionTimeIsAnIsoInstant() throws Exception {
        Instant before = Instant.now().minusSeconds(1);
        String result = invoker.applyInputTemplate("{\"t\": <aws.pipes.event.ingestion-time>}", "{}");
        Instant after = Instant.now().plusSeconds(1);

        Instant ingestionTime = Instant.parse(MAPPER.readTree(result).path("t").asString());
        assertFalse(ingestionTime.isBefore(before));
        assertFalse(ingestionTime.isAfter(after));
    }

    @Test
    void extractJsonPath_messageAttributeJsonLookingStringRemainsString() throws Exception {
        String result = invoker.extractJsonPath("$.messageAttributes.traceId.stringValue",
                "{\"messageAttributes\":{\"traceId\":{\"stringValue\":\"{\\\"nested\\\":true}\"}}}");

        JsonNode value = MAPPER.readTree(result);
        assertTrue(value.isString());
        assertEquals("{\"nested\":true}", value.asString());
    }

    @Test
    void extractJsonPath_nestedBodyValueRemainsString() throws Exception {
        ObjectNode body = MAPPER.createObjectNode();
        body.put("Message", "{\"role\":\"admin\"}");
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("body", body.toString());
        String result = invoker.extractJsonPath("$.body.Message",
                payload.toString());

        JsonNode value = MAPPER.readTree(result);
        assertTrue(value.isString());
        assertEquals("{\"role\":\"admin\"}", value.asString());
    }

    @Test
    void extractJsonPath_doesNotDecodeNestedBodyValueTwice() throws Exception {
        ObjectNode body = MAPPER.createObjectNode();
        body.put("key", "{\"id\":1}");
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("body", body.toString());
        String result = invoker.extractJsonPath("$.body.key", payload.toString());

        JsonNode value = MAPPER.readTree(result);
        assertTrue(value.isString());
        assertEquals("{\"id\":1}", value.asString());
    }

    @Test
    void inputTemplate_reusesIngestionTimeForRepeatedPlaceholders() throws Exception {
        String result = invoker.applyInputTemplate(
                "{\"first\": <aws.pipes.event.ingestion-time>, "
                        + "\"second\": <aws.pipes.event.ingestion-time>}", "{}");

        JsonNode document = MAPPER.readTree(result);
        assertEquals(document.path("first").asString(), document.path("second").asString());
    }

    // ──────────────────────────── nested JSON string resolution ────────────────────────────

    @Test
    void extractJsonPath_nestedJsonString_resolvesField() {
        String json = "{\"body\": \"{\\\"message\\\": \\\"hello\\\", \\\"type\\\": \\\"greeting\\\"}\"}";
        assertEquals("\"hello\"", invoker.extractJsonPath("$.body.message", json));
        assertEquals("\"greeting\"", invoker.extractJsonPath("$.body.type", json));
    }

    @Test
    void extractJsonPath_nestedJsonString_missingNestedField() {
        String json = "{\"body\": \"{\\\"message\\\": \\\"hello\\\"}\"}";
        assertNull(invoker.extractJsonPath("$.body.nonexistent", json));
    }

    @Test
    void extractJsonPath_nestedJsonString_nonJsonStringReturnsNull() {
        String json = "{\"body\": \"plain text\"}";
        assertNull(invoker.extractJsonPath("$.body.message", json));
    }

    @Test
    void extractJsonPath_nestedJsonString_objectValue() {
        String json = "{\"body\": \"{\\\"data\\\": {\\\"id\\\": 1}}\"}";
        assertEquals("{\"id\":1}", invoker.extractJsonPath("$.body.data", json));
    }

    @Test
    void inputTemplate_nestedJsonString_endToEnd() {
        String region = "us-east-1";
        ObjectNode tp = MAPPER.createObjectNode();
        tp.put("InputTemplate",
                "{\"message\": <$.body.message>, \"messageType\": <$.body.messageType>}");

        Pipe pipe = createPipe("arn:aws:sqs:us-east-1:000000000000:target", tp);
        String payload = "{\"body\": \"{\\\"message\\\": \\\"user registered\\\", \\\"messageType\\\": \\\"REGISTRATION\\\"}\"}";

        invoker.invoke(pipe, payload, region);

        ArgumentCaptor<String> captor = ArgumentCaptor.forClass(String.class);
        verify(sqsService).sendMessage(anyString(), captor.capture(), isNull(), isNull(), isNull(), eq(region));
        assertEquals(
                "{\"message\": \"user registered\", \"messageType\": \"REGISTRATION\"}",
                captor.getValue());
    }

    // --- Enrichment: AWS Pipes invokes the enrichment Lambda with the events and forwards its response ---

    private Pipe enrichmentPipe(String region, String enrichmentArn) {
        Pipe pipe = createPipe("arn:aws:states:" + region + ":000000000000:stateMachine:target", null);
        pipe.setEnrichment(enrichmentArn);
        return pipe;
    }

    @Test
    void applyEnrichment_invokesLambdaAndReturnsResponse() {
        String region = "us-east-1";
        Pipe pipe = enrichmentPipe(region, "arn:aws:lambda:" + region + ":000000000000:function:enrich-fn");
        byte[] resp = "{\"systemId\":\"S1\"}".getBytes(StandardCharsets.UTF_8);
        when(lambdaService.invoke(eq(region), eq("function:enrich-fn"), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(new InvokeResult(200, null, resp, null, "req"));

        String out = invoker.applyEnrichment(pipe, "[{\"body\":\"{}\"}]", region);

        assertEquals("{\"systemId\":\"S1\"}", out);
        ArgumentCaptor<byte[]> payloadCaptor = ArgumentCaptor.forClass(byte[].class);
        verify(lambdaService).invoke(eq(region), eq("function:enrich-fn"), payloadCaptor.capture(), eq(InvocationType.RequestResponse));
        assertEquals("[{\"body\":\"{}\"}]",
                new String(payloadCaptor.getValue(), StandardCharsets.UTF_8));
    }

    @Test
    void applyEnrichment_keepsTheQualifierOfTheFunctionArn() {
        String region = "us-east-1";
        Pipe pipe = enrichmentPipe(region, "arn:aws:lambda:" + region + ":000000000000:function:enrich-fn:PROD");
        when(lambdaService.invoke(eq(region), eq("function:enrich-fn:PROD"), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(new InvokeResult(200, null, "{}".getBytes(), null, "req"));

        invoker.applyEnrichment(pipe, "[]", region);

        verify(lambdaService).invoke(eq(region), eq("function:enrich-fn:PROD"), any(byte[].class), eq(InvocationType.RequestResponse));
    }

    @Test
    void applyEnrichment_noEnrichmentReturnsPayloadUnchanged() {
        Pipe pipe = createPipe("arn:aws:states:us-east-1:000000000000:stateMachine:target", null);
        String out = invoker.applyEnrichment(pipe, "[{\"x\":1}]", "us-east-1");
        assertEquals("[{\"x\":1}]", out);
        verifyNoInteractions(lambdaService);
    }

    @Test
    void applyEnrichment_emptyResponseReturnsNull() {
        String region = "us-east-1";
        Pipe pipe = enrichmentPipe(region, "arn:aws:lambda:" + region + ":000000000000:function:enrich-fn");
        when(lambdaService.invoke(eq(region), eq("function:enrich-fn"), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(new InvokeResult(200, null, new byte[0], null, "req"));
        assertNull(invoker.applyEnrichment(pipe, "[]", region));
    }

    @Test
    void applyEnrichment_emptyObjectOrArrayResponseSkipsTarget() {
        // AWS skips the target when the enrichment returns "", {} or [] (whitespace variants included).
        String region = "us-east-1";
        Pipe pipe = enrichmentPipe(region, "arn:aws:lambda:" + region + ":000000000000:function:enrich-fn");
        for (String body : new String[]{"{}", "[]", "  { }  ", "[ ]", "\"\""}) {
            when(lambdaService.invoke(eq(region), eq("function:enrich-fn"), any(byte[].class), eq(InvocationType.RequestResponse)))
                    .thenReturn(new InvokeResult(
                            200, null, body.getBytes(StandardCharsets.UTF_8), null, "req"));
            assertNull(invoker.applyEnrichment(pipe, "[]", region),
                    "enrichment response " + body + " should skip the target");
        }
    }

    @Test
    void applyEnrichment_singleElementArrayResponseInvokesTarget() {
        // [{}] is the explicit "invoke the target with an empty-payload element" form — not skipped.
        String region = "us-east-1";
        Pipe pipe = enrichmentPipe(region, "arn:aws:lambda:" + region + ":000000000000:function:enrich-fn");
        when(lambdaService.invoke(eq(region), eq("function:enrich-fn"), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(new InvokeResult(
                        200, null, "[{}]".getBytes(StandardCharsets.UTF_8), null, "req"));
        assertEquals("[{}]", invoker.applyEnrichment(pipe, "[]", region));
    }

    @Test
    void applyEnrichment_unsupportedTypeThrows() {
        // Non-Lambda enrichment (e.g. an API destination) is not emulated — applyEnrichment must
        // fail so the batch is routed to the DLQ rather than delivered unenriched.
        String region = "us-east-1";
        Pipe pipe = enrichmentPipe(region, "arn:aws:events:" + region + ":000000000000:api-destination/foo");
        assertThrows(RuntimeException.class, () -> invoker.applyEnrichment(pipe, "[{\"x\":1}]", region));
        verifyNoInteractions(lambdaService);
    }

    @Test
    void applyEnrichment_lambdaFunctionErrorThrows() {
        String region = "us-east-1";
        Pipe pipe = enrichmentPipe(region, "arn:aws:lambda:" + region + ":000000000000:function:enrich-fn");
        when(lambdaService.invoke(eq(region), eq("function:enrich-fn"), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(new InvokeResult(200, "Unhandled", "boom".getBytes(), null, "req"));
        assertThrows(RuntimeException.class, () -> invoker.applyEnrichment(pipe, "[]", region));
    }

    @Test
    void invoke_lambdaTargetFunctionErrorThrows() {
        // A target Lambda that returns a FunctionError is a failed delivery — invoke must throw so the
        // poller routes the source record to the DLQ instead of silently deleting it.
        String region = "us-east-1";
        Pipe pipe = createPipe("arn:aws:lambda:" + region + ":000000000000:function:my-fn", null);
        when(lambdaService.invoke(eq(region), eq("function:my-fn"), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(new InvokeResult(200, "Unhandled", "boom".getBytes(), null, "req"));
        assertThrows(RuntimeException.class, () -> invoker.invoke(pipe, "{}", region));
    }

    @Test
    void eventBridgeTarget_succeedsWhenPutEventsReportsNoFailures() {
        String region = "us-east-1";
        String busArn = "arn:aws:events:" + region + ":000000000000:event-bus/test-bus";

        Pipe pipe = createPipe(busArn, null);
        String payload = "{\"key\":\"value\"}";

        EventBridgeService.PutEventsResult success = new EventBridgeService.PutEventsResult(
                0,
                List.of(Map.of("EventId", "evt-123")));

        when(eventBridgeService.putEvents(anyList(), eq(region))).thenReturn(success);

        assertDoesNotThrow(() -> invoker.invoke(pipe, payload, region));

        verify(eventBridgeService).putEvents(anyList(), eq(region));
    }

    @Test
    void eventBridgeTarget_throwsWhenPutEventsReportsFailure() {
        String region = "us-east-1";
        String busArn = "arn:aws:events:" + region + ":000000000000:event-bus/test-bus";

        Pipe pipe = createPipe(busArn, null);
        String payload = "not json at all";

        Map<String, String> failedEntry = new HashMap<>();
        failedEntry.put("ErrorCode", "MalformedDetail");
        failedEntry.put("ErrorMessage", "The JSON provided is not valid.");
        EventBridgeService.PutEventsResult failure = new EventBridgeService.PutEventsResult(1, List.of(failedEntry));

        when(eventBridgeService.putEvents(anyList(), eq(region))).thenReturn(failure);

        RuntimeException ex = assertThrows(RuntimeException.class,
                () -> invoker.invoke(pipe, payload, region));

        assertTrue(ex.getMessage().contains("MalformedDetail"),
                "error message should surface the EventBridge failure code; was: " + ex.getMessage());
    }
}
