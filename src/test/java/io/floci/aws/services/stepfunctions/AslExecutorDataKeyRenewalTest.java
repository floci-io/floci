package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.stepfunctions.model.Execution;
import io.floci.aws.services.stepfunctions.model.HistoryEvent;
import io.floci.aws.services.stepfunctions.model.StateMachine;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An execution under a customer managed key asks KMS for a data key again once the one it has has been used for the
 * key's reuse period, before its next state, and fails with {@code States.Runtime}, which no Catch takes, when the
 * request is refused. Wait states move a test clock, so no case takes real time. Each runs as a Standard execution,
 * which has no deadline to measure against that clock.
 */
class AslExecutorDataKeyRenewalTest {

    private static final Duration REUSE_PERIOD = Duration.ofSeconds(60);
    private static final String REFUSED = "arn:aws:kms:us-east-1:000000000000:key/data-key is disabled.";
    private static final Set<String> TERMINAL_EVENTS = Set.of("ExecutionSucceeded", "ExecutionFailed",
            "ExecutionTimedOut", "ExecutionAborted");

    private final AtomicLong testNanos = new AtomicLong();
    private final AslExecutor executor = executorOn(testNanos::get);
    private final List<HistoryEvent> history = new CopyOnWriteArrayList<>();
    private final AtomicInteger requests = new AtomicInteger();

    @Test
    void aDataKeyStillInItsPeriodIsNotAskedForAgain() {
        Execution execution = run(waits(59), refusedFrom(1));

        assertEquals("SUCCEEDED", execution.getStatus());
        assertEquals(0, requests.get());
    }

    @Test
    void aRefusedDataKeyFailsTheExecutionBeforeItsNextState() {
        Execution execution = run(waits(60), refusedFrom(1));

        assertFailedWith(REFUSED, execution);
        assertEquals(1, requests.get());
        assertFalse(entered("Last"), "the state after the refusal ran");
    }

    @Test
    void aGrantedDataKeyLastsAPeriodFromItsRequest() {
        Execution execution = run(waits(60, 59), refusedFrom(2));

        assertEquals("SUCCEEDED", execution.getStatus());
        assertEquals(1, requests.get());
    }

    @Test
    void aRefusalInABranchFailsTheExecutionThroughACatch() {
        String definition = """
                {"StartAt":"Fan","States":{
                  "Fan":{"Type":"Parallel","End":true,
                    "Catch":[{"ErrorEquals":["States.ALL"],"Next":"Caught"}],
                    "Branches":[{"StartAt":"Pause","States":{
                      "Pause":{"Type":"Wait","Seconds":60,"Next":"InBranch"},
                      "InBranch":{"Type":"Pass","End":true}}}]},
                  "Caught":{"Type":"Pass","End":true}}}
                """;

        Execution execution = run(definition, refusedFrom(1));

        // A branch's failure is attributed to the Parallel state that ran it, as any other is.
        assertFailedWith("An error occurred while executing the state 'Fan' (entered at the event id #1). " + REFUSED,
                execution);
        assertFalse(entered("InBranch"), "the branch's state after the refusal ran");
        assertFalse(entered("Caught"), "a Catch took States.Runtime");
    }

    @Test
    void aLastStateOutlastingThePeriodStillNeedsTheKeyToSucceed() {
        Execution execution = run("""
                {"StartAt":"Hold","States":{"Hold":{"Type":"Wait","Seconds":60,"End":true}}}""", refusedFrom(1));

        assertFailedWith(REFUSED, execution);
    }

    /** A refused key is the execution's, not an item's, so no failure tolerance of a Map takes it. */
    @Test
    void aRefusalInAMapIterationFailsTheExecutionWhateverItsTolerance() {
        String definition = """
                {"StartAt":"Each","States":{"Each":{"Type":"Map","End":true,"ItemsPath":"$.items",
                  "ToleratedFailurePercentage":100,
                  "ItemProcessor":{"ProcessorConfig":{"Mode":"INLINE"},"StartAt":"Pause","States":{
                    "Pause":{"Type":"Wait","Seconds":60,"Next":"Item"},
                    "Item":{"Type":"Pass","End":true}}}}}}
                """;

        Execution execution = run(executor, definition, "{\"items\":[1]}", refusedFrom(1));

        assertFailedWith("An error occurred while executing the state 'Each' (entered at the event id #1). " + REFUSED,
                execution);
        assertFalse(entered("Item"), "the iteration's state after the refusal ran");
        assertTrue(history.stream().noneMatch(event -> "MapStateExited".equals(event.getType())),
                "the Map tolerated the refusal");
    }

    /** A refusal stays one through every state it fails, so a Map anywhere above it does not tolerate it. */
    @Test
    void aKeyRefusalStaysOneWhenItsCauseIsAttributedOrMadeFinal() {
        AslExecutor.FailStateException refused = AslExecutor.FailStateException.keyRefused(
                new AwsException("KmsInvalidStateException", REFUSED, 400));

        assertTrue(refused.attributedTo("Fan", 1).isKeyRefusal());
        assertTrue(refused.withFinalCause().isKeyRefusal());
        assertFalse(new AslExecutor.FailStateException("States.Runtime", REFUSED).isKeyRefusal());
    }

    /** The period runs from the start's request, so a worker that starts a period late asks before its first state. */
    @Test
    void aWorkerStartingAPeriodAfterTheStartAsksBeforeItsFirstState() {
        Thread caller = Thread.currentThread();
        AslExecutor lateWorker = executorOn(() -> Thread.currentThread() == caller ? 0L : REUSE_PERIOD.toNanos());

        Execution execution = run(lateWorker, """
                {"StartAt":"Only","States":{"Only":{"Type":"Pass","End":true}}}""", "{}", refusedFrom(1));

        assertFailedWith(REFUSED, execution);
        assertFalse(entered("Only"), "the first state ran");
    }

    private AslExecutor executorOn(LongSupplier nanoTime) {
        return AslExecutorFixture.builder()
                .maxWaitSeconds(900)
                .nanoTime(nanoTime)
                .sleeper(testNanos::addAndGet)
                .build();
    }

    /** Wait states of {@code seconds} one after the other, then a Pass state named Last. */
    private static String waits(int... seconds) {
        StringBuilder states = new StringBuilder();
        for (int i = 0; i < seconds.length; i++) {
            String next = i + 1 < seconds.length ? "Wait" + (i + 1) : "Last";
            states.append("\"Wait").append(i).append("\":{\"Type\":\"Wait\",\"Seconds\":").append(seconds[i])
                    .append(",\"Next\":\"").append(next).append("\"},");
        }
        return "{\"StartAt\":\"Wait0\",\"States\":{" + states + "\"Last\":{\"Type\":\"Pass\",\"End\":true}}}";
    }

    /** A renewal every {@link #REUSE_PERIOD} that KMS grants until its {@code refusedRequest}th request. */
    private DataKeyRenewal refusedFrom(int refusedRequest) {
        return new DataKeyRenewal(REUSE_PERIOD, () -> {
            if (requests.incrementAndGet() >= refusedRequest) {
                throw new AwsException("KmsInvalidStateException", REFUSED, 400);
            }
        });
    }

    private Execution run(String definition, DataKeyRenewal dataKey) {
        return run(executor, definition, "{}", dataKey);
    }

    private Execution run(AslExecutor runner, String definition, String input, DataKeyRenewal dataKey) {
        StateMachine stateMachine = new StateMachine();
        stateMachine.setName("data-key");
        stateMachine.setStateMachineArn("arn:aws:states:us-east-1:000000000000:stateMachine:data-key");
        stateMachine.setDefinition(definition);
        Execution execution = new Execution();
        execution.setName("data-key-exec");
        execution.setExecutionArn("arn:aws:states:us-east-1:000000000000:execution:data-key:data-key-exec");
        execution.setStateMachineArn(stateMachine.getStateMachineArn());
        execution.setInput(input);
        execution.setStatus("RUNNING");
        runner.executeAsync(stateMachine, execution, history, null, dataKey, (updated, events) -> { });
        await().atMost(Duration.ofSeconds(10))
                .until(() -> history.stream().anyMatch(event -> TERMINAL_EVENTS.contains(event.getType())));
        return execution;
    }

    private boolean entered(String state) {
        return history.stream().anyMatch(event -> event.getType().endsWith("StateEntered")
                && state.equals(event.getDetails().get("name")));
    }

    private void assertFailedWith(String cause, Execution execution) {
        assertEquals("FAILED", execution.getStatus());
        assertEquals("States.Runtime", execution.getError());
        assertEquals(cause, execution.getCause());
        assertEquals("ExecutionFailed", history.getLast().getType());
    }
}
