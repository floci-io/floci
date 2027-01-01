package io.floci.aws.services.stepfunctions;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServiceRegistry;
import io.floci.aws.services.sagemaker.SageMakerJsonHandler;
import io.floci.aws.services.sagemaker.SageMakerModelErrorException;
import io.floci.aws.services.sagemaker.SageMakerRuntimeInvoker;
import io.floci.aws.services.sagemaker.SageMakerRuntimeInvoker.Invocation;
import io.floci.aws.services.sagemaker.SageMakerRuntimeInvoker.Reply;
import io.floci.aws.services.stepfunctions.model.Execution;
import io.floci.aws.services.stepfunctions.model.HistoryEvent;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The {@code sagemaker:} integrations and {@code aws-sdk:sagemakerruntime:invokeEndpoint}. Time is a test clock the
 * waits move forward.
 */
class AslExecutorSageMakerTest {

    private static final String REGION = "eu-west-3";
    private static final String JOB_ARN = "arn:aws:sagemaker:eu-west-3:000000000000:training-job/churn";
    private static final String CREATE_JOB =
            "{\"TrainingJobName\": \"churn\", \"HyperParameters\": {\"eta\": \"0.1\"}}";
    private static final String NAMED = "{\"TrainingJobName\":\"churn\"}";
    private static final String INVOKE = "aws-sdk:sagemakerruntime:invokeEndpoint";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final AtomicLong testNanos = new AtomicLong();
    private final List<HistoryEvent> history = new ArrayList<>();
    private SageMakerJsonHandler sageMaker;
    private SageMakerRuntimeInvoker runtime;
    private ServiceRegistry registry;
    private StepFunctionsService sfnService;
    private AslExecutor executor;

    @BeforeEach
    void setUp() {
        sageMaker = mock(SageMakerJsonHandler.class);
        runtime = mock(SageMakerRuntimeInvoker.class);
        registry = mock(ServiceRegistry.class);
        when(registry.isServiceEnabled("sagemaker")).thenReturn(true);
        sfnService = mock(StepFunctionsService.class);
        when(sfnService.describeExecution(any())).thenAnswer(invocation ->
                AslExecutorFixture.execution(invocation.getArgument(0), "RUNNING"));
        answer("CreateTrainingJob", "{\"TrainingJobArn\":\"" + JOB_ARN + "\"}");
        executor = builder().build();
    }

    @SuppressWarnings("unchecked")
    private AslExecutorFixture.Builder builder() {
        Instance<StepFunctionsService> instance = mock(Instance.class);
        when(instance.get()).thenReturn(sfnService);
        return AslExecutorFixture.builder()
                .objectMapper(mapper)
                .sfnService(instance)
                .customResourceLiveness(null)
                .sageMakerTaskInvoker(new SageMakerTaskInvoker(sageMaker, runtime,
                        new RegionResolver("us-east-1", "000000000000"), registry, mapper))
                .nanoTime(testNanos::get)
                .sleeper(testNanos::addAndGet);
    }

    @Test
    void aTrainingJobIsWaitedOnAndItsDescriptionIsTheResult() {
        AtomicInteger polls = new AtomicInteger();
        when(sageMaker.handle(eq("DescribeTrainingJob"), any(), eq(REGION))).thenAnswer(invocation -> ok("""
                {"TrainingJobName": "churn", "TrainingJobStatus": "%s", "CreationTime": 1694208924.151,
                 "ModelArtifacts": {"S3ModelArtifacts": "s3://models/churn/output/model.tar.gz"},
                 "ResourceConfig": {"InstanceCount": 1},
                 "SecondaryStatusTransitions": [{"Status": "Starting", "StartTime": 1694208924.151,
                                                 "EndTime": 1694208993}]}
                """.formatted(polls.incrementAndGet() < 3 ? "InProgress" : "Completed")));

        Execution execution = run(task("sagemaker:createTrainingJob.sync"), CREATE_JOB);

        assertEquals("SUCCEEDED", execution.getStatus(), execution.getCause());
        assertEquals(3, polls.get());
        assertEquals(json("""
                {"TrainingJobName": "churn", "TrainingJobStatus": "Completed", "CreationTime": 1694208924151,
                 "ModelArtifacts": {"S3ModelArtifacts": "s3://models/churn/output/model.tar.gz"},
                 "ResourceConfig": {"InstanceCount": 1},
                 "SecondaryStatusTransitions": [{"Status": "Starting", "StartTime": 1694208924151,
                                                 "EndTime": 1694208993000}]}
                """), json(execution.getOutput()));
        verify(sageMaker).handle("CreateTrainingJob", json(CREATE_JOB), REGION);
        verify(sageMaker, times(3)).handle("DescribeTrainingJob", json(NAMED), REGION);
        verify(sageMaker, never()).handle(eq("StopTrainingJob"), any(), any());
        HistoryEvent submitted = history.stream().filter(event -> event.getType().equals("TaskSubmitted"))
                .findFirst().orElseThrow();
        assertEquals(json("{\"TrainingJobArn\":\"" + JOB_ARN + "\"}"),
                json(String.valueOf(submitted.getDetails().get("output"))));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Failed", "Stopped"})
    void aTrainingJobThatDoesNotCompleteFailsTheTaskWithItsDescription(String status) {
        String described = "{\"TrainingJobStatus\":\"" + status + "\",\"FailureReason\":\"AlgorithmError: exit 1\"}";
        answer("DescribeTrainingJob", described);

        Execution execution = run(task("sagemaker:createTrainingJob.sync"), CREATE_JOB);

        assertEquals("States.TaskFailed", execution.getError());
        assertEquals(json(described), json(execution.getCause()));
    }

    /** Refused under enforcement, the stop is not made and the job runs on. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aTimedOutTaskStopsItsTrainingJobWhenItsRoleMay(boolean allowed) {
        answer("DescribeTrainingJob", "{\"TrainingJobStatus\":\"InProgress\"}");
        answer("StopTrainingJob", "{}");
        LambdaTaskAuthorizer authorizer = authorizer(allowed);
        executor = builder().config(enforcing()).lambdaTaskAuthorizer(authorizer).build();

        Execution execution = run(timingOut(), CREATE_JOB);

        assertEquals("States.Timeout", execution.getError());
        assertEquals(List.of(new LambdaTaskAuthorizer.Permission("sagemaker:StopTrainingJob", JOB_ARN)),
                cancelChecked(authorizer));
        verify(sageMaker, times(allowed ? 1 : 0)).handle("StopTrainingJob", json(NAMED), REGION);
    }

    @ParameterizedTest
    @CsvSource({"ValidationException, States.Timeout", "InternalFailure, SageMaker.AmazonSageMakerException"})
    void onlyAJobThatIsGoneLeavesTheTaskEndingAsItWas(String code, String error) {
        answer("DescribeTrainingJob", "{\"TrainingJobStatus\":\"InProgress\"}");
        refuse("StopTrainingJob", code);

        assertEquals(error, run(timingOut(), CREATE_JOB).getError());
    }

    @ParameterizedTest
    @CsvSource({"createTrainingJob, CreateTrainingJob", "createModel, CreateModel",
            "createEndpointConfig, CreateEndpointConfig", "createEndpoint, CreateEndpoint",
            "updateEndpoint, UpdateEndpoint"})
    void aRequestResponseTaskAnswersWithTheCallsOwnResponse(String api, String action) {
        answer(action, "{\"Arn\":\"" + action + "\"}");

        Execution execution = run(task("sagemaker:" + api), "{\"Name\":\"n\"}");

        assertEquals(json("{\"Arn\":\"" + action + "\"}"), json(execution.getOutput()));
        verify(sageMaker).handle(action, json("{\"Name\":\"n\"}"), REGION);
        verify(sageMaker, never()).handle(eq("DescribeTrainingJob"), any(), any());
    }

    @ParameterizedTest
    @CsvSource({"ResourceInUse, ResourceInUseException", "ResourceNotFound, ResourceNotFoundException",
            "ResourceLimitExceeded, ResourceLimitExceededException", "ConflictException, ConflictException",
            "ValidationException, AmazonSageMakerException", "AccessDeniedException, AmazonSageMakerException"})
    void anErrorIsNamedAfterItsExceptionInTheSdk(String code, String error) {
        refuse("CreateTrainingJob", code);

        Execution execution = run(task("sagemaker:createTrainingJob.sync"), CREATE_JOB);

        assertEquals("SageMaker." + error, execution.getError());
        assertEquals("refused", execution.getCause());
    }

    @ParameterizedTest
    @ValueSource(strings = {"sagemaker:createModel.sync", "sagemaker:createTrainingJob.sync:2",
            "sagemaker:createTrainingJob.waitForTaskToken", "sagemaker:createTransformJob",
            "aws-sdk:sagemakerruntime:invokeEndpointAsync"})
    void aFormThatIsNotServedIsUnsupported(String resource) {
        Execution execution = run(task(resource), CREATE_JOB);

        assertEquals("States.TaskFailed", execution.getError());
        assertTrue(execution.getCause().startsWith("Unsupported resource"), execution.getCause());
        verifyNoInteractions(sageMaker, runtime);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {"\"5.1,3.5\"|5.1,3.5",
            "{\"inputs\":[1,2]}|{\"inputs\":[1,2]}"})
    void anEndpointGetsAStringBodyAsItIsAndAnyOtherAsJson(String body, String sent) {
        when(runtime.invoke(any(), any(), any(), any())).thenReturn(
                new Reply(200, "application/json", "{\"score\":0.9}".getBytes(StandardCharsets.UTF_8), "AllTraffic"));

        Execution execution = run(task(INVOKE), """
                {"EndpointName": "churn", "ContentType": "text/csv", "Accept": "application/json", "Body": %s}
                """.formatted(body));

        assertEquals(json("""
                {"Body": "{\\"score\\":0.9}", "ContentType": "application/json",
                 "InvokedProductionVariant": "AllTraffic"}"""), json(execution.getOutput()));
        ArgumentCaptor<Invocation> invocation = ArgumentCaptor.forClass(Invocation.class);
        verify(runtime).invoke(eq("000000000000"), eq(REGION), eq("churn"), invocation.capture());
        assertEquals(sent, new String(invocation.getValue().body(), StandardCharsets.UTF_8));
        assertEquals(Map.of("Content-Type", "text/csv", "Accept", "application/json"),
                invocation.getValue().headers());
    }

    @Test
    void anAnswerThatIsNotUtf8TextFailsTheTask() {
        byte[] png = {(byte) 0x89, 'P', 'N', 'G'};
        when(runtime.invoke(any(), any(), any(), any())).thenReturn(new Reply(200, "image/png", png, "AllTraffic"));

        Execution execution = run(task(INVOKE), "{\"EndpointName\": \"churn\", \"Body\": \"1\"}");

        assertEquals("FAILED", execution.getStatus());
        assertEquals("States.TaskFailed", execution.getError());
        assertEquals("The response Body of endpoint churn is not UTF-8 text.", execution.getCause());
    }

    @Test
    void anErrorOfTheModelOrTheEndpointIsNamedAfterItsExceptionInTheSdk() {
        String request = "{\"EndpointName\": \"churn\", \"Body\": \"1\"}";
        when(runtime.invoke(any(), any(), any(), any()))
                .thenReturn(new Reply(400, null, "bad row".getBytes(StandardCharsets.UTF_8), null))
                .thenThrow(assertThrows(SageMakerModelErrorException.class,
                        () -> new Reply(500, null, "boom".getBytes(StandardCharsets.UTF_8), null).orModelError()))
                .thenThrow(new AwsException("ValidationError", "Endpoint churn not found.", 400));

        Execution clientError = run(task(INVOKE), request);
        Execution serverError = run(task(INVOKE), request);
        Execution unknown = run(task(INVOKE), request);

        assertEquals("SageMakerRuntime.ModelErrorException", clientError.getError());
        assertEquals("Received client error (400) from primary with message \"bad row\"", clientError.getCause());
        assertEquals("SageMakerRuntime.ModelErrorException", serverError.getError());
        assertEquals("SageMakerRuntime.ValidationErrorException", unknown.getError());
        assertEquals("Endpoint churn not found.", unknown.getCause());
    }

    @ParameterizedTest
    @CsvSource({"sagemaker:createModel, SageMaker.AmazonSageMakerException",
            INVOKE + ", SageMakerRuntime.SageMakerRuntimeException"})
    void aDisabledServiceIsNotCalled(String resource, String error) {
        when(registry.isServiceEnabled("sagemaker")).thenReturn(false);

        Execution execution = run(task(resource), "{\"EndpointName\": \"churn\", \"Body\": \"1\"}");

        assertEquals(error, execution.getError());
        assertEquals("Service sagemaker is not enabled.", execution.getCause());
        verifyNoInteractions(sageMaker, runtime);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"{\"Body\":\"1\"}|EndpointName", "{\"EndpointName\":\"churn\"}|Body"})
    void anInvocationWithoutItsEndpointOrBodyIsRefused(String request, String missing) {
        Execution execution = run(task(INVOKE), request);

        assertEquals("The field " + missing + " is required.", execution.getCause());
        verifyNoInteractions(runtime);
    }

    private void answer(String action, String response) {
        when(sageMaker.handle(eq(action), any(), any())).thenAnswer(invocation -> ok(response));
    }

    private void refuse(String action, String code) {
        when(sageMaker.handle(eq(action), any(), any())).thenThrow(new AwsException(code, "refused", 400));
    }

    private Response ok(String json) {
        return Response.ok(json(json)).build();
    }

    private JsonNode json(String json) {
        return mapper.readTree(json);
    }

    private static String task(String resource) {
        return """
                {"StartAt": "Call", "States": {"Call": {"Type": "Task",
                  "Resource": "arn:aws:states:::%s", "End": true}}}
                """.formatted(resource);
    }

    private static String timingOut() {
        return task("sagemaker:createTrainingJob.sync").replace("\"End\"", "\"TimeoutSeconds\": 1, \"End\"");
    }

    private static EmulatorConfig enforcing() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        return config;
    }

    private static LambdaTaskAuthorizer authorizer(boolean allowed) {
        LambdaTaskAuthorizer authorizer = mock(LambdaTaskAuthorizer.class);
        when(authorizer.cancelRefusal(any(), any(), any()))
                .thenReturn(allowed ? Optional.empty() : Optional.of("not authorized"));
        when(authorizer.checkContexts(any(), any(), any(), any(), any())).thenReturn(List.of(Map.of()));
        return authorizer;
    }

    @SuppressWarnings("unchecked")
    private static List<LambdaTaskAuthorizer.Permission> cancelChecked(LambdaTaskAuthorizer authorizer) {
        ArgumentCaptor<List<LambdaTaskAuthorizer.Permission>> checked = ArgumentCaptor.forClass(List.class);
        verify(authorizer).cancelRefusal(any(), any(), checked.capture());
        return checked.getValue();
    }

    private Execution run(String definition, String input) {
        return AslExecutorFixture.runSync(executor, REGION, "sagemaker-test", definition, input, history);
    }
}
