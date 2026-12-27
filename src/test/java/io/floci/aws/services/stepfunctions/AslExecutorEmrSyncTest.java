package io.floci.aws.services.stepfunctions;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.emr.EmrAppUiService;
import io.floci.aws.services.emr.EmrHandler;
import io.floci.aws.services.emr.EmrNotebookExecutionService;
import io.floci.aws.services.emr.EmrService;
import io.floci.aws.services.emr.EmrStudioService;
import io.floci.aws.services.emr.model.EmrCluster;
import io.floci.aws.services.emr.model.EmrStep;
import io.floci.aws.services.stepfunctions.model.Execution;
import io.floci.aws.services.stepfunctions.model.HistoryEvent;
import io.floci.aws.services.stepfunctions.model.StateMachine;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The {@code .sync} waits of the {@code elasticmapreduce:} integrations, on a cluster or step held in
 * a state Floci's instant lifecycle never shows. Time is a test clock the waits move forward.
 */
class AslExecutorEmrSyncTest {

    private static final String REGION = "eu-west-3";
    private static final String CLUSTER_ID = "j-SYNCTEST00001";
    private static final String TASK_ACCOUNT = "111111111111";
    private static final String TASK_ROLE = "arn:aws:iam::" + TASK_ACCOUNT + ":role/emr-sync-task";
    private static final String STEP_ID = "s-SYNCTEST00001";
    private static final String ADD_STEP = """
            {"ClusterId": "j-SYNCTEST00001",
             "Step": {"Name": "job", "HadoopJarStep": {"Jar": "command-runner.jar", "Args": ["true"]}}}
            """;
    private static final String CREATE_CLUSTER = """
            {"Name": "sync", "Instances": {"KeepJobFlowAliveWhenNoSteps": true}}
            """;

    private final ObjectMapper objectMapper = JacksonConfig.jsonMapper();
    private final AtomicLong testNanos = new AtomicLong();
    private EmrService emrService;
    private StepFunctionsService sfnService;
    private AslExecutor executor;
    private List<HistoryEvent> history;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        emrService = mock(EmrService.class);
        when(emrService.addJobFlowSteps(eq(CLUSTER_ID), any())).thenReturn(List.of(STEP_ID));
        when(emrService.runJobFlow(any(), anyString())).thenAnswer(invocation -> {
            EmrCluster cluster = invocation.getArgument(0);
            cluster.setId(CLUSTER_ID);
            return cluster;
        });
        sfnService = mock(StepFunctionsService.class);
        when(sfnService.describeExecution(any())).thenAnswer(invocation ->
                AslExecutorFixture.execution(invocation.getArgument(0), "RUNNING"));
        executor = builder().build();
    }

    @SuppressWarnings("unchecked")
    private AslExecutorFixture.Builder builder() {
        Instance<StepFunctionsService> instance = mock(Instance.class);
        when(instance.get()).thenReturn(sfnService);
        return AslExecutorFixture.builder()
                .objectMapper(objectMapper)
                .sfnService(instance)
                .customResourceLiveness(null)
                .emrTaskInvoker(new EmrTaskInvoker(
                        new EmrHandler(emrService, mock(EmrStudioService.class),
                                mock(EmrNotebookExecutionService.class), mock(EmrAppUiService.class), objectMapper),
                        objectMapper))
                .nanoTime(testNanos::get)
                .sleeper(testNanos::addAndGet);
    }

    @Test
    void addStepSyncCancelsItsStepWhenTheTaskTimesOut() {
        when(emrService.describeStep(CLUSTER_ID, STEP_ID)).thenReturn(step("RUNNING"));

        Execution execution = run("""
                {"StartAt": "Add", "States": {"Add": {"Type": "Task",
                  "Resource": "arn:aws:states:::elasticmapreduce:addStep.sync", "TimeoutSeconds": 1, "End": true}}}
                """, ADD_STEP);

        assertEquals("FAILED", execution.getStatus());
        assertEquals("States.Timeout", execution.getError());
        verify(emrService).cancelSteps(CLUSTER_ID, List.of(STEP_ID), null);
    }

    /**
     * Under enforcement the call cancelling the step is checked as the task's role, as a CancelSteps made directly is;
     * refused, it is not made and the step runs on, as the guide says of a role lacking "permission to make the
     * corresponding API call".
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void underEnforcementTheStepIsCancelledOnlyWhenTheRoleMayCancelIt(boolean allowed) {
        when(emrService.describeStep(CLUSTER_ID, STEP_ID)).thenReturn(step("RUNNING"));
        LambdaTaskAuthorizer authorizer = authorizer(allowed);
        executor = builder().config(enforcing()).lambdaTaskAuthorizer(authorizer).build();

        Execution execution = run("""
                {"StartAt": "Add", "States": {"Add": {"Type": "Task",
                  "Resource": "arn:aws:states:::elasticmapreduce:addStep.sync", "TimeoutSeconds": 1, "End": true}}}
                """, ADD_STEP);

        assertEquals("States.Timeout", execution.getError());
        assertEquals(List.of(new LambdaTaskAuthorizer.Permission("elasticmapreduce:CancelSteps",
                "arn:aws:elasticmapreduce:" + REGION + ":000000000000:cluster/" + CLUSTER_ID)), cancelChecked(authorizer));
        verify(emrService, times(allowed ? 1 : 0)).cancelSteps(CLUSTER_ID, List.of(STEP_ID), null);
    }

    /**
     * A task whose Credentials role is of another account starts its step on that account's cluster, so the call
     * cancelling it is checked on that cluster too, as the role the task runs as, its assumption decided by the
     * state machine.
     */
    @Test
    void underEnforcementACrossAccountTaskIsCancelledOnItsOwnAccountsCluster() {
        when(emrService.describeStep(CLUSTER_ID, STEP_ID)).thenReturn(step("RUNNING"));
        LambdaTaskAuthorizer authorizer = authorizer(true);
        NestedTaskCredentials credentials = mock(NestedTaskCredentials.class);
        when(credentials.account(any(), any(), any(), any())).thenReturn(TASK_ACCOUNT);
        executor = builder().config(enforcing()).lambdaTaskAuthorizer(authorizer).nestedTaskCredentials(credentials)
                .build();

        Execution execution = run("""
                {"StartAt": "Add", "States": {"Add": {"Type": "Task",
                  "Resource": "arn:aws:states:::elasticmapreduce:addStep.sync", "TimeoutSeconds": 1,
                  "Credentials": {"RoleArn": "%s"}, "End": true}}}
                """.formatted(TASK_ROLE), ADD_STEP);

        assertEquals("States.Timeout", execution.getError());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<LambdaTaskAuthorizer.Permission>> checked = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<StateMachine> machine = ArgumentCaptor.forClass(StateMachine.class);
        verify(authorizer).cancelRefusal(machine.capture(), eq(TASK_ROLE), checked.capture());
        assertEquals(List.of(new LambdaTaskAuthorizer.Permission("elasticmapreduce:CancelSteps",
                "arn:aws:elasticmapreduce:" + REGION + ":" + TASK_ACCOUNT + ":cluster/" + CLUSTER_ID)),
                checked.getValue());
        assertEquals("000000000000", AwsArnUtils.parse(machine.getValue().getStateMachineArn()).accountId());
        verify(emrService).cancelSteps(CLUSTER_ID, List.of(STEP_ID), null);
    }

    @Test
    void addStepSyncStillTimesOutWhenEmrNoLongerHasTheCluster() {
        when(emrService.describeStep(CLUSTER_ID, STEP_ID)).thenReturn(step("RUNNING"));
        when(emrService.cancelSteps(CLUSTER_ID, List.of(STEP_ID), null)).thenThrow(new AwsException(
                "InvalidRequestException", "Cluster id 'j-SYNCTEST00001' is not valid.", 400));

        Execution execution = run("""
                {"StartAt": "Add", "States": {"Add": {"Type": "Task",
                  "Resource": "arn:aws:states:::elasticmapreduce:addStep.sync", "TimeoutSeconds": 1, "End": true}}}
                """, ADD_STEP);

        // Best effort: nothing left to cancel leaves the Task ending as it was.
        assertEquals("States.Timeout", execution.getError());
        verify(emrService).cancelSteps(CLUSTER_ID, List.of(STEP_ID), null);
    }

    @Test
    void addStepSyncStillTimesOutWhenEmrWillNotCancelTheStep() {
        when(emrService.describeStep(CLUSTER_ID, STEP_ID)).thenReturn(step("RUNNING"));
        when(emrService.cancelSteps(CLUSTER_ID, List.of(STEP_ID), null)).thenReturn(List.of(
                new EmrService.CancelStepInfo(STEP_ID, "FAILED", "Step is not in a cancellable state: RUNNING")));

        Execution execution = run("""
                {"StartAt": "Add", "States": {"Add": {"Type": "Task",
                  "Resource": "arn:aws:states:::elasticmapreduce:addStep.sync", "TimeoutSeconds": 1, "End": true}}}
                """, ADD_STEP);

        // A step EMR will not cancel comes back FAILED in an answer that succeeds, which the cleanup passes over.
        assertEquals("States.Timeout", execution.getError());
        verify(emrService).cancelSteps(CLUSTER_ID, List.of(STEP_ID), null);
    }

    @Test
    void anInternalErrorCancellingTheStepFailsTheTaskWithIt() {
        when(emrService.describeStep(CLUSTER_ID, STEP_ID)).thenReturn(step("RUNNING"));
        when(emrService.cancelSteps(CLUSTER_ID, List.of(STEP_ID), null))
                .thenThrow(new AwsException("InternalServerException", "Request processing failed", 500));

        Execution execution = run("""
                {"StartAt": "Add", "States": {"Add": {"Type": "Task",
                  "Resource": "arn:aws:states:::elasticmapreduce:addStep.sync", "TimeoutSeconds": 1, "End": true}}}
                """, ADD_STEP);

        assertEquals("EMR.InternalServerException", execution.getError());
        assertEquals("Request processing failed", execution.getCause());
    }

    @Test
    void addStepSyncFailsWithTheStepWhenTheStepFails() throws Exception {
        EmrStep failed = step("FAILED");
        failed.setStateChangeReason("Step failed");
        when(emrService.describeStep(CLUSTER_ID, STEP_ID)).thenReturn(failed);

        Execution execution = run(task("addStep.sync"), ADD_STEP);

        assertEquals("FAILED", execution.getStatus());
        assertEquals("States.TaskFailed", execution.getError());
        JsonNode cause = objectMapper.readTree(execution.getCause());
        assertEquals(STEP_ID, cause.path("Step").path("Id").asString());
        assertEquals("FAILED", cause.path("Step").path("Status").path("State").asString());
        verify(emrService, never()).cancelSteps(any(), any(), any());
    }

    @Test
    void addStepSyncWaitsUntilTheStepCompletes() throws Exception {
        AtomicInteger polls = new AtomicInteger();
        when(emrService.describeStep(CLUSTER_ID, STEP_ID))
                .thenAnswer(invocation -> step(polls.incrementAndGet() < 3 ? "RUNNING" : "COMPLETED"));

        Execution execution = run(task("addStep.sync"), ADD_STEP);

        assertEquals("SUCCEEDED", execution.getStatus(), execution.getCause());
        assertEquals(3, polls.get());
        JsonNode output = objectMapper.readTree(execution.getOutput());
        assertEquals(List.of("Step", "StepId"), fieldNames(output));
        assertEquals("COMPLETED", output.path("Step").path("Status").path("State").asString());
        assertEquals(STEP_ID, output.path("StepId").asString());
    }

    @Test
    void createClusterSyncFailsWhenTheClusterTerminatesInsteadOfWaiting() throws Exception {
        when(emrService.describeCluster(CLUSTER_ID)).thenReturn(cluster("TERMINATED_WITH_ERRORS"));

        Execution execution = run(task("createCluster.sync"), CREATE_CLUSTER);

        assertEquals("FAILED", execution.getStatus());
        assertEquals("States.TaskFailed", execution.getError());
        JsonNode cause = objectMapper.readTree(execution.getCause());
        assertEquals("TERMINATED_WITH_ERRORS", cause.path("Cluster").path("Status").path("State").asString());
    }

    @Test
    void stopExecutionLeavesTheClusterOfACreateClusterSyncRunning() {
        when(emrService.describeCluster(CLUSTER_ID)).thenReturn(cluster("STARTING"));
        AtomicInteger parentReads = new AtomicInteger();
        when(sfnService.describeExecution(any())).thenAnswer(invocation ->
                AslExecutorFixture.execution(invocation.getArgument(0),
                        parentReads.incrementAndGet() < 3 ? "RUNNING" : "ABORTED"));

        Execution execution = run(task("createCluster.sync"), CREATE_CLUSTER);

        assertNull(execution.getError());
        verify(emrService, never()).terminateJobFlows(any());
        assertEquals(List.of(), history.stream().map(HistoryEvent::getType)
                .filter(type -> type.equals("TaskFailed") || type.equals("TaskSucceeded")).toList());
    }

    private static String task(String api) {
        return """
                {"StartAt": "Emr", "States": {"Emr": {"Type": "Task",
                  "Resource": "arn:aws:states:::elasticmapreduce:%s", "End": true}}}
                """.formatted(api);
    }

    private static EmrStep step(String state) {
        EmrStep step = new EmrStep();
        step.setId(STEP_ID);
        step.setName("job");
        step.setActionOnFailure("CONTINUE");
        step.setState(state);
        return step;
    }

    private static EmrCluster cluster(String state) {
        EmrCluster cluster = new EmrCluster();
        cluster.setId(CLUSTER_ID);
        cluster.setName("sync");
        cluster.setState(state);
        return cluster;
    }

    private static List<String> fieldNames(JsonNode node) {
        List<String> names = new ArrayList<>();
        node.propertyNames().iterator().forEachRemaining(names::add);
        return names;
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
        // As the real one, at least one set of condition keys: the check's own where the request carries none.
        when(authorizer.checkContexts(any(), any(), any(), any(), any())).thenReturn(List.of(Map.of()));
        return authorizer;
    }

    @SuppressWarnings("unchecked")
    private static List<LambdaTaskAuthorizer.Permission> cancelChecked(LambdaTaskAuthorizer authorizer) {
        ArgumentCaptor<List<LambdaTaskAuthorizer.Permission>> checked = ArgumentCaptor.forClass(List.class);
        verify(authorizer).cancelRefusal(any(), isNull(), checked.capture());
        return checked.getValue();
    }

    private Execution run(String definition, String input) {
        history = new ArrayList<>();
        return AslExecutorFixture.runSync(executor, REGION, "emr-sync-test", definition, input, history);
    }
}
