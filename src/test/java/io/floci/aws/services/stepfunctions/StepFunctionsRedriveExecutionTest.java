package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.stepfunctions.model.ActivityTask;
import io.floci.aws.services.stepfunctions.model.Execution;
import io.floci.aws.services.stepfunctions.model.HistoryEvent;
import io.floci.aws.services.stepfunctions.model.MapRun;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * RedriveExecution over the real service and executor. Every task is an activity's, so a test decides what each one
 * does and sees which ones run again.
 */
@Timeout(60)
class StepFunctionsRedriveExecutionTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String ACTIVITY = "arn:aws:states:us-east-1:000000000000:activity:work";
    private static final String TASK = "{\"Type\":\"Task\",\"Resource\":\"" + ACTIVITY + "\",%s}";
    private static final String END = "\"End\":true";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final Stores stores = new Stores();
    private StepFunctionsService service;

    @BeforeEach
    void setUp() {
        service = serviceOver(stores);
        service.createActivity("work", REGION, null);
    }

    @Test
    void goesOnFromTheFailedStateWithItsInputAndVariables() {
        String execution = start("""
                {"StartAt":"First","States":{
                  "First":{"Type":"Pass","Result":{"made":"once"},"ResultPath":"$.first",
                    "Assign":{"kept.$":"$.made"},"Next":"Work"},
                  "Work":%s,
                  "Last":{"Type":"Pass","Parameters":{"kept.$":"$kept","redrives.$":"$$.Execution.RedriveCount",
                    "work.$":"$"},"End":true}}}""".formatted(TASK.formatted("\"Next\":\"Last\"")));
        ActivityTask first = nextTask();
        assertEquals("{\"a\":1,\"first\":{\"made\":\"once\"}}", first.getInput());
        fail(first, "Boom");
        Execution failed = ended(execution, "FAILED");
        int before = failed.getHistory().size();

        double redriveDate = service.redriveExecution(execution, null);

        Execution running = service.describeExecution(execution);
        assertEquals(1, running.getRedriveCount());
        assertEquals(redriveDate, running.getRedriveDate());
        assertEquals(failed.getStartDate(), running.getStartDate());
        assertNull(running.getStopDate());
        assertNull(running.getError());
        ActivityTask again = nextTask();
        assertEquals(first.getInput(), again.getInput());
        assertNotEquals(first.getTaskToken(), again.getTaskToken());
        succeed(again, "{\"done\":true}");

        Execution done = ended(execution, "SUCCEEDED");
        assertEquals(mapper.readTree("{\"kept\":\"once\",\"redrives\":1,\"work\":{\"done\":true}}"),
                mapper.readTree(done.getOutput()));
        assertNull(done.getCheckpoint());
        List<HistoryEvent> history = done.getHistory();
        assertEquals(List.of("ExecutionRedriven", "ActivityScheduled", "ActivityStarted", "ActivitySucceeded",
                "TaskStateExited", "PassStateEntered", "PassStateExited", "ExecutionSucceeded"),
                types(history.subList(before, history.size())));
        HistoryEvent redriven = history.get(before);
        assertEquals(before + 1L, redriven.getId());
        assertEquals(Long.valueOf(before), redriven.getPreviousEventId());
        assertEquals(redriveDate, redriven.getTimestamp());
        assertEquals(Map.of("redriveCount", 1), redriven.getDetails());
        assertEquals(Long.valueOf(before + 1L), history.get(before + 1).getPreviousEventId());
    }

    @Test
    void aFailStateFailsAgainWithoutBeingEnteredAgain() {
        String execution = start("""
                {"StartAt":"No","States":{"No":{"Type":"Fail","Error":"E","Cause":"C"}}}""");
        ended(execution, "FAILED");

        service.redriveExecution(execution, null);

        Execution again = ended(execution, "FAILED");
        assertEquals("E", again.getError());
        assertEquals(List.of("ExecutionStarted", "FailStateEntered", "ExecutionFailed", "ExecutionRedriven",
                "ExecutionFailed"), types(again.getHistory()));
        assertEquals(Long.valueOf(4L), again.getHistory().getLast().getPreviousEventId());
        service.redriveExecution(execution, null);
        assertEquals(2, ended(execution, "FAILED").getRedriveCount());
    }

    @Test
    void theRetriesOfTheStateStartOver() {
        String execution = start("""
                {"StartAt":"Work","States":{"Work":%s}}""".formatted(TASK.formatted(
                "\"Retry\":[{\"ErrorEquals\":[\"Boom\"],\"IntervalSeconds\":0,\"MaxAttempts\":1}]," + END)));
        fail(nextTask(), "Boom");
        fail(nextTask(), "Boom");
        ended(execution, "FAILED");

        service.redriveExecution(execution, null);

        fail(nextTask(), "Boom");
        succeed(nextTask(), "{}");
        ended(execution, "SUCCEEDED");
    }

    @Test
    void anAbortedExecutionGoesOnAndItsOldTokenAnswersNothing() {
        String execution = start("{\"StartAt\":\"Work\",\"States\":{\"Work\":" + TASK.formatted(END) + "}}");
        ActivityTask old = nextTask();
        service.stopExecution(execution, null, null);
        ended(execution, "ABORTED");

        service.redriveExecution(execution, null);

        ActivityTask current = nextTask();
        assertThrows(AwsException.class, () -> service.sendTaskSuccess(old.getTaskToken(), "{\"old\":1}"));
        succeed(current, "{\"new\":1}");
        assertEquals("{\"new\":1}", ended(execution, "SUCCEEDED").getOutput());
    }

    @Test
    void aTimedOutExecutionHasItsWholeTimeAgain() {
        String execution = start("{\"TimeoutSeconds\":1,\"StartAt\":\"Work\",\"States\":{\"Work\":"
                + TASK.formatted(END) + "}}");
        nextTask();
        ended(execution, "TIMED_OUT");

        service.redriveExecution(execution, null);

        succeed(nextTask(), "{}");
        ended(execution, "SUCCEEDED");
    }

    @Test
    void onlyTheBranchesThatDidNotSucceedRunAgain() {
        String branch = "{\"StartAt\":\"In%1$s\",\"States\":{\"In%1$s\":{\"Type\":\"Pass\",\"Result\":\"%1$s\","
                + "\"Next\":\"Work%1$s\"},\"Work%1$s\":" + TASK.formatted(END) + "}}";
        String execution = start("{\"StartAt\":\"Both\",\"States\":{\"Both\":{\"Type\":\"Parallel\",\"Branches\":["
                + branch.formatted("A") + "," + branch.formatted("B") + "],\"End\":true}}}");
        Map<String, ActivityTask> tasks = nextTasks(2);
        succeed(tasks.get("\"A\""), "\"a\"");
        awaitEvent(execution, "TaskStateExited", 1);
        fail(tasks.get("\"B\""), "Boom");
        int before = ended(execution, "FAILED").getHistory().size();

        service.redriveExecution(execution, null);

        ActivityTask again = nextTask();
        assertEquals("\"B\"", again.getInput());
        succeed(again, "\"b\"");
        Execution done = ended(execution, "SUCCEEDED");
        assertEquals("[\"a\",\"b\"]", done.getOutput());
        assertEquals(List.of("ExecutionRedriven", "ActivityScheduled", "ActivityStarted", "ActivitySucceeded",
                "TaskStateExited", "ParallelStateSucceeded", "ParallelStateExited", "ExecutionSucceeded"),
                types(done.getHistory().subList(before, done.getHistory().size())));
    }

    @Test
    void aParallelWhoseArgumentsFailRunsNoBranchOnEitherAttempt() {
        String execution = start("""
                {"QueryLanguage":"JSONata","StartAt":"Both","States":{"Both":{"Type":"Parallel",
                  "Arguments":{"n":"{% $number('x') %}"},"End":true,
                  "Branches":[{"StartAt":"B","States":{"B":{"Type":"Pass","End":true}}}]}}}""");
        String cause = ended(execution, "FAILED").getCause();

        service.redriveExecution(execution, null);

        Execution again = ended(execution, "FAILED");
        assertEquals(cause, again.getCause());
        assertEquals(List.of("ExecutionStarted", "ParallelStateEntered", "EvaluationFailed", "ParallelStateFailed",
                "ExecutionFailed", "ExecutionRedriven", "EvaluationFailed", "ParallelStateFailed", "ExecutionFailed"),
                types(again.getHistory()));
    }

    @Test
    void aParallelThatFailedAfterItsBranchesRunsNoneOfThemAgain() {
        String execution = start("""
                {"QueryLanguage":"JSONata","StartAt":"Both","States":{"Both":{"Type":"Parallel",
                  "Output":{"n":"{%% $number('x') %%}"},"End":true,
                  "Branches":[{"StartAt":"B","States":{"B":%s}}]}}}""".formatted(TASK.formatted(END)));
        succeed(nextTask(), "{}");
        int before = ended(execution, "FAILED").getHistory().size();

        service.redriveExecution(execution, null);

        Execution again = ended(execution, "FAILED");
        assertEquals(List.of("ExecutionRedriven", "EvaluationFailed", "ParallelStateFailed", "ExecutionFailed"),
                types(again.getHistory().subList(before, again.getHistory().size())));
    }

    @Test
    void onlyTheIterationsThatDidNotSucceedRunAgain() {
        String execution = start("{\"StartAt\":\"Each\",\"States\":{\"Each\":{\"Type\":\"Map\","
                + "\"ItemsPath\":\"$.items\","
                + "\"ItemProcessor\":{\"StartAt\":\"Work\",\"States\":{\"Work\":" + TASK.formatted(END) + "}},"
                + "\"End\":true}}}");
        Map<String, ActivityTask> tasks = nextTasks(3);
        succeed(tasks.get("1"), "10");
        awaitEvent(execution, "MapIterationSucceeded", 1);
        fail(tasks.get("2"), "Boom");
        ended(execution, "FAILED");

        service.redriveExecution(execution, null);

        Map<String, ActivityTask> again = nextTasks(2);
        assertEquals(Set.of("2", "3"), again.keySet());
        succeed(again.get("3"), "30");
        succeed(again.get("2"), "20");
        Execution done = ended(execution, "SUCCEEDED");
        assertEquals("[10,20,30]", done.getOutput());
        assertEquals(1, types(done.getHistory()).stream().filter("MapStateStarted"::equals).count());
        assertEquals(3, types(done.getHistory()).stream().filter("MapIterationStarted"::equals).count());
    }

    @Test
    void theSameMapRunIsRedrivenOverItsUnsuccessfulChildren() {
        String execution = start(distributedMap("STANDARD", ""));
        Map<String, ActivityTask> tasks = nextTasks(3);
        succeed(tasks.get("1"), "10");
        MapRun first = awaitSucceeded(execution, 1);
        fail(tasks.get("2"), "Boom");
        ended(execution, "FAILED");
        assertEquals("FAILED", onlyMapRun(execution).getStatus());

        service.redriveExecution(execution, null);

        Map<String, ActivityTask> again = nextTasks(2);
        assertEquals(Set.of("2", "3"), again.keySet());
        MapRun running = onlyMapRun(execution);
        assertEquals(first.getMapRunArn(), running.getMapRunArn());
        assertEquals(first.getStartDate(), running.getStartDate());
        assertEquals("RUNNING", running.getStatus());
        assertEquals(1, running.getRedriveCount());
        assertEquals(1, running.getSucceededCount());
        assertEquals(2, running.getRunningCount());
        assertEquals(0, running.getFailedCount());
        succeed(again.get("2"), "20");
        succeed(again.get("3"), "30");
        Execution done = ended(execution, "SUCCEEDED");
        assertEquals("[10,20,30]", done.getOutput());
        assertEquals(3, onlyMapRun(execution).getSucceededCount());
        HistoryEvent redriven = done.getHistory().stream()
                .filter(event -> "MapRunRedriven".equals(event.getType())).findFirst().orElseThrow();
        assertEquals(Map.of("mapRunArn", first.getMapRunArn(), "redriveCount", 1), redriven.getDetails());
        assertEquals(1, types(done.getHistory()).stream().filter("MapRunStarted"::equals).count());
    }

    @Test
    void aStandardChildGoesOnAndAnExpressOneStartsOver() {
        String before = "\"StartAt\":\"Before\",\"States\":{\"Before\":" + TASK.formatted("\"Next\":\"Work\"") + ",";
        for (String type : List.of("STANDARD", "EXPRESS")) {
            String execution = start(distributedMap(type, before), "{\"items\":[1]}");
            succeed(nextTask(), "2");
            fail(nextTask(), "Boom");
            ended(execution, "FAILED");

            service.redriveExecution(execution, null);

            ActivityTask again = nextTask();
            assertEquals("STANDARD".equals(type) ? "2" : "1", again.getInput());
            succeed(again, "3");
            if ("EXPRESS".equals(type)) {
                succeed(nextTask(), "4");
            }
            assertEquals("STANDARD".equals(type) ? "[3]" : "[4]", ended(execution, "SUCCEEDED").getOutput());
        }
    }

    @Test
    void aMapRunThatFailedWithARuntimeErrorStartsAnew() {
        String execution = start("""
                {"StartAt":"Each","States":{"Each":{"Type":"Map","ItemsPath":"$.items",
                  "ItemProcessor":{"ProcessorConfig":{"Mode":"DISTRIBUTED","ExecutionType":"STANDARD"},
                    "StartAt":"C","States":{"C":{"Type":"Choice","Choices":[
                      {"Variable":"$","NumericEquals":0,"Next":"P"}]},
                      "P":{"Type":"Pass","End":true}}},"End":true}}}""");
        ended(execution, "FAILED");

        service.redriveExecution(execution, null);

        Execution again = ended(execution, "FAILED");
        assertEquals("States.Runtime", again.getError());
        assertEquals(2, types(again.getHistory()).stream().filter("MapRunStarted"::equals).count());
        assertFalse(types(again.getHistory()).contains("MapRunRedriven"));
    }

    @Test
    void goesOnAfterARestart() {
        String execution = start(distributedMap("STANDARD", ""));
        Map<String, ActivityTask> tasks = nextTasks(3);
        succeed(tasks.get("1"), "10");
        awaitSucceeded(execution, 1);
        fail(tasks.get("2"), "Boom");
        ended(execution, "FAILED");

        service = serviceOver(stores.reloaded(mapper));
        service.redriveExecution(execution, null);

        Map<String, ActivityTask> again = nextTasks(2);
        assertEquals(Set.of("2", "3"), again.keySet());
        succeed(again.get("2"), "20");
        succeed(again.get("3"), "30");
        assertEquals("[10,20,30]", ended(execution, "SUCCEEDED").getOutput());
    }

    @Test
    void aRepeatedTokenRedrivesNothing() {
        String execution = start("{\"StartAt\":\"No\",\"States\":{\"No\":{\"Type\":\"Fail\"}}}");
        ended(execution, "FAILED");
        double first = service.redriveExecution(execution, "one");
        ended(execution, "FAILED");

        assertEquals(first, service.redriveExecution(execution, "one"));
        assertEquals(1, service.describeExecution(execution).getRedriveCount());

        service.redriveExecution(execution, "two");
        ended(execution, "FAILED");
        assertEquals(2, service.describeExecution(execution).getRedriveCount());
        assertEquals(first, service.redriveExecution(execution, "one"));

        service.describeExecution(execution).getRedriveTokens().put("one", first - 16 * 60);
        assertNotEquals(first, service.redriveExecution(execution, "one"));
        assertEquals(3, service.describeExecution(execution).getRedriveCount());
    }

    @Test
    void refusesAnExecutionThatCannotBeRedriven() {
        String execution = start("{\"StartAt\":\"Work\",\"States\":{\"Work\":" + TASK.formatted(END) + "}}");
        ActivityTask task = nextTask();
        assertRefused(execution, "Execution is RUNNING and cannot be redriven");
        succeed(task, "{}");
        ended(execution, "SUCCEEDED");
        assertRefused(execution, "Execution is SUCCEEDED and cannot be redriven");

        String failed = start("{\"StartAt\":\"No\",\"States\":{\"No\":{\"Type\":\"Fail\"}}}");
        Execution ended = ended(failed, "FAILED");
        ended.setStopDate(ended.getStopDate() - Duration.ofDays(15).toSeconds());
        assertRefused(failed, "Execution redrivable period exceeded");
        ended.setStopDate(ended.getStopDate() + Duration.ofDays(15).toSeconds());
        service.deleteStateMachine(ended.getStateMachineArn());
        assertRefused(failed, "State machine is DELETING");
    }

    @Test
    void refusesAnExecutionWhoseHistoryIsFull() {
        String execution = start("{\"StartAt\":\"No\",\"States\":{\"No\":{\"Type\":\"Fail\"}}}");
        Execution ended = ended(execution, "FAILED");
        List<HistoryEvent> full = new ArrayList<>(ended.getHistory());
        while (full.size() < 24_999) {
            full.add(full.getLast());
        }
        ended.setHistory(full);

        assertRefused(execution, "Execution has exceeded the maximum history event limit");
    }

    private void assertRefused(String execution, String reason) {
        AwsException refused = assertThrows(AwsException.class, () -> service.redriveExecution(execution, null));
        assertEquals("ExecutionNotRedrivable", refused.getErrorCode());
        assertEquals("Execution " + execution + " invalid for redrive as: " + reason, refused.getMessage());
    }

    /** @param before the processor's StartAt and first states, or empty for the one task alone */
    private static String distributedMap(String executionType, String before) {
        return "{\"StartAt\":\"Each\",\"States\":{\"Each\":{\"Type\":\"Map\",\"ItemsPath\":\"$.items\","
                + "\"ItemProcessor\":{\"ProcessorConfig\":{\"Mode\":\"DISTRIBUTED\",\"ExecutionType\":\""
                + executionType + "\"}," + (before.isEmpty() ? "\"StartAt\":\"Work\",\"States\":{" : before)
                + "\"Work\":" + TASK.formatted(END) + "}},\"End\":true}}}";
    }

    private String start(String definition) {
        return start(definition, "{\"a\":1,\"items\":[1,2,3]}".replace(
                definition.contains("$.items") ? "\"a\":1," : ",\"items\":[1,2,3]", ""));
    }

    private String start(String definition, String input) {
        String name = "m" + System.nanoTime();
        String machine = service.createStateMachine(name, definition, "arn:aws:iam::000000000000:role/r", "STANDARD",
                REGION, null).getStateMachineArn();
        return service.startExecution(machine, "run", input, REGION).getExecutionArn();
    }

    private ActivityTask nextTask() {
        return await().atMost(Duration.ofSeconds(10)).until(() -> service.getActivityTask(ACTIVITY, "worker"),
                task -> task != null && task.getTaskToken() != null);
    }

    /** The next {@code count} tasks, by input. */
    private Map<String, ActivityTask> nextTasks(int count) {
        Map<String, ActivityTask> tasks = new HashMap<>();
        for (int i = 0; i < count; i++) {
            ActivityTask task = nextTask();
            tasks.put(task.getInput(), task);
        }
        assertEquals(count, tasks.size(), () -> "tasks for " + new TreeSet<>(tasks.keySet()));
        return tasks;
    }

    private void succeed(ActivityTask task, String output) {
        assertTrue(service.sendTaskSuccess(task.getTaskToken(), output));
    }

    private void fail(ActivityTask task, String error) {
        assertTrue(service.sendTaskFailure(task.getTaskToken(), "", error));
    }

    private Execution ended(String execution, String status) {
        await().atMost(Duration.ofSeconds(10)).until(
                () -> !"RUNNING".equals(service.describeExecution(execution).getStatus()));
        Execution ended = service.describeExecution(execution);
        assertEquals(status, ended.getStatus(), () -> ended.getError() + ": " + ended.getCause());
        return ended;
    }

    private void awaitEvent(String execution, String type, int count) {
        await().atMost(Duration.ofSeconds(10)).until(() -> {
            List<HistoryEvent> history = service.getExecutionHistory(execution);
            synchronized (history) {
                return types(history).stream().filter(type::equals).count() == count;
            }
        });
    }

    private MapRun awaitSucceeded(String execution, int count) {
        return await().atMost(Duration.ofSeconds(10)).until(() -> onlyMapRun(execution),
                run -> run.getSucceededCount() == count);
    }

    private MapRun onlyMapRun(String execution) {
        List<MapRun> runs = service.listMapRuns(execution, null, null).items();
        assertEquals(1, runs.size());
        return service.describeMapRun(runs.getFirst().getMapRunArn());
    }

    private static List<String> types(List<HistoryEvent> events) {
        return events.stream().map(HistoryEvent::getType).toList();
    }

    @SuppressWarnings("unchecked")
    private StepFunctionsService serviceOver(StorageFactory storage) {
        Instance<StepFunctionsService> instance = mock(Instance.class);
        AslExecutor executor = AslExecutorFixture.builder().sfnService(instance)
                .sleeper(TimeUnit.NANOSECONDS::sleep).maxWaitSeconds(30).build();
        StepFunctionsService built = new StepFunctionsService(storage, new RegionResolver(REGION, ACCOUNT), executor,
                mapper, mock(SfnMockLoader.class), mock(StepFunctionsEventPublisher.class), mock(KmsService.class),
                mock(StepFunctionsKeyAuthorizer.class));
        when(instance.get()).thenReturn(built);
        return built;
    }

    private static final class Stores extends StorageFactory {

        private final Map<String, AccountAwareStorageBackend<?>> stores = new HashMap<>();
        private final Map<String, TypeReference<?>> types = new HashMap<>();

        private Stores() {
            super(null, null);
        }

        @Override
        @SuppressWarnings("unchecked")
        public <V> AccountAwareStorageBackend<V> create(String serviceName, String fileName,
                                                        TypeReference<Map<String, V>> type) {
            types.put(fileName, type);
            return (AccountAwareStorageBackend<V>) stores.computeIfAbsent(fileName,
                    ignored -> AccountAwareStorageBackend.inMemory(ACCOUNT));
        }

        /** The same stores as a restart reads them back: every value written to JSON and read again. */
        @SuppressWarnings("unchecked")
        private Stores reloaded(ObjectMapper mapper) {
            Stores reloaded = new Stores();
            stores.forEach((fileName, store) -> {
                Map<String, Object> values = new HashMap<>();
                store.scanAllAccountEntries(key -> true).forEach(entry -> values.put(entry.key(), entry.value()));
                TypeReference<Map<String, Object>> type = (TypeReference<Map<String, Object>>) types.get(fileName);
                AccountAwareStorageBackend<Object> copy = reloaded.create("stepfunctions", fileName, type);
                mapper.readValue(mapper.writeValueAsString(values), type).forEach(copy::put);
            });
            return reloaded;
        }
    }
}
