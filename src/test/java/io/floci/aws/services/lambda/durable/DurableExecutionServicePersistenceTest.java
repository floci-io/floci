package io.floci.aws.services.lambda.durable;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JacksonExceptions;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.PersistentStorage;
import io.floci.aws.core.storage.StorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.core.storage.WriteProfile;
import io.floci.aws.services.lambda.durable.DurableExecutionService.StartRequest;
import io.floci.aws.services.lambda.durable.model.DurableExecution;
import io.floci.aws.services.lambda.durable.model.DurableExecutionStatus;
import io.floci.aws.services.lambda.durable.model.DurableHistoryEvent;
import io.floci.aws.services.lambda.durable.model.DurableOperationAction;
import io.floci.aws.services.lambda.durable.model.DurableOperationType;
import io.floci.aws.services.lambda.durable.model.DurableOperationUpdate;
import io.floci.aws.testing.MutableClock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A restart reloads executions from the JSON file, not from shared objects, so this proves that
 * operations, history, deadlines and the invocation lane survive serialization.
 */
class DurableExecutionServicePersistenceTest {

    private static final String ACCOUNT = "000000000000";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    @TempDir
    Path directory;

    private final MutableClock clock = new MutableClock();

    @Test
    void aRunningExecutionResumesFromDiskAfterARestart() {
        ScriptedInvoker before = new ScriptedInvoker();
        PersistentStorageFactory firstStorage = new PersistentStorageFactory(directory);
        DurableExecutionService first = newService(firstStorage, before);
        before.script((service, event) -> {
            service.checkpoint(arn(event), token(event), null, List.of(
                    update("s1", DurableOperationType.STEP, DurableOperationAction.START, null, null),
                    update("s1", DurableOperationType.STEP, DurableOperationAction.SUCCEED, "\"saved\"", null),
                    update("w1", DurableOperationType.WAIT, DurableOperationAction.START, null, 5)));
            return "{\"Status\":\"PENDING\"}";
        });
        String executionArn = first.start(new StartRequest(ACCOUNT, "us-east-1", "durable-fn", "1", "exec-1", "{\"a\":1}",
                false, null)).getExecutionArn();
        String oldToken = token(before.events.get(0));
        firstStorage.flushAll();

        ScriptedInvoker after = new ScriptedInvoker();
        DurableExecutionService restarted = newService(new PersistentStorageFactory(directory), after);
        after.script((service, event) -> {
            assertEquals("SUCCEEDED", operation(event, "s1").get("Status").asString());
            assertEquals("\"saved\"", operation(event, "s1").at("/StepDetails/Result").asString());
            assertEquals("STARTED", operation(event, "w1").get("Status").asString());
            return "{\"Status\":\"PENDING\"}";
        });
        after.script((service, event) -> {
            assertEquals("SUCCEEDED", operation(event, "w1").get("Status").asString());
            return "{\"Status\":\"SUCCEEDED\",\"Result\":\"\\\"done\\\"\"}";
        });
        restarted.recoverAfterRestart();

        assertThrows(AwsException.class, () -> restarted.checkpoint(executionArn, oldToken, null, List.of()));
        clock.advance(Duration.ofSeconds(5));
        restarted.sweep();

        DurableExecution execution = restarted.get(executionArn);
        assertEquals(DurableExecutionStatus.SUCCEEDED, execution.getStatus());
        assertEquals("\"done\"", execution.getResult());
        assertEquals("{\"a\":1}", execution.getInputPayload());
        assertEquals(List.of("ExecutionStarted", "StepStarted", "StepSucceeded", "WaitStarted", "InvocationCompleted",
                        "InvocationCompleted", "WaitSucceeded", "InvocationCompleted", "ExecutionSucceeded"),
                execution.getHistory().stream().map(DurableHistoryEvent::getEventType).toList());
    }

    @Test
    void aPendingCallbackKeepsItsIdAndDeadlineAcrossARestart() {
        ScriptedInvoker before = new ScriptedInvoker();
        PersistentStorageFactory firstStorage = new PersistentStorageFactory(directory);
        DurableExecutionService first = newService(firstStorage, before);
        before.script((service, event) -> {
            service.checkpoint(arn(event), token(event), null, List.of(callbackStart("approve", 0),
                    callbackStart("expire", 5)));
            return "{\"Status\":\"PENDING\"}";
        });
        String executionArn = first.start(new StartRequest(ACCOUNT, "us-east-1", "durable-fn", "1", "exec-1", "{}",
                false, null)).getExecutionArn();
        String callbackId = first.get(executionArn).getOperations().get("approve").getCallbackId();
        firstStorage.flushAll();

        ScriptedInvoker after = new ScriptedInvoker();
        DurableExecutionService restarted = newService(new PersistentStorageFactory(directory), after);
        after.script((service, event) -> "{\"Status\":\"PENDING\"}");
        after.script((service, event) -> {
            assertEquals("SUCCEEDED", operation(event, "approve").get("Status").asString());
            assertEquals("STARTED", operation(event, "expire").get("Status").asString());
            return "{\"Status\":\"PENDING\"}";
        });
        after.script((service, event) -> {
            assertEquals("Callback.Timeout", operation(event, "expire").at("/CallbackDetails/Error/ErrorType").asString());
            return "{\"Status\":\"SUCCEEDED\",\"Result\":\"\\\"done\\\"\"}";
        });
        restarted.recoverAfterRestart();

        restarted.completeCallback(callbackId, ACCOUNT, "us-east-1", true, "\"yes\"", null);
        clock.advance(Duration.ofSeconds(5));
        restarted.sweep();

        assertEquals(DurableExecutionStatus.SUCCEEDED, restarted.get(executionArn).getStatus());
        assertEquals(3, after.events.size());
    }

    @Test
    void aPlainChainedInvokeLostWithTheProcessRunsAgainAfterARestart() {
        ScriptedInvoker before = new ScriptedInvoker();
        PersistentStorageFactory firstStorage = new PersistentStorageFactory(directory);
        // Runs the parent's invocation and drops the chained invoke it starts, as a crash would.
        int[] launched = {0};
        DurableExecutionService first = newService(firstStorage, before, task -> {
            if (launched[0]++ == 0) {
                task.run();
            }
        });
        before.script((service, event) -> {
            service.checkpoint(arn(event), token(event), null, List.of(new DurableOperationUpdate("i1", null, null,
                    DurableOperationType.CHAINED_INVOKE, "ChainedInvoke", DurableOperationAction.START, "{\"n\":1}",
                    null, null, null, null, null, null, "plain-fn", null, null)));
            return "{\"Status\":\"PENDING\"}";
        });
        String executionArn = first.start(new StartRequest(ACCOUNT, "us-east-1", "durable-fn", "1", "exec-1", "{}",
                false, null)).getExecutionArn();
        assertEquals("STARTED", first.get(executionArn).getOperations().get("i1").getStatus().name());
        firstStorage.flushAll();

        ScriptedInvoker after = new ScriptedInvoker();
        after.plainOutput = "{\"ran\":true}";
        DurableExecutionService restarted = newService(new PersistentStorageFactory(directory), after);
        after.script((service, event) -> {
            assertEquals("{\"ran\":true}", operation(event, "i1").at("/ChainedInvokeDetails/Result").asString());
            return "{\"Status\":\"SUCCEEDED\",\"Result\":\"\\\"done\\\"\"}";
        });
        restarted.recoverAfterRestart();

        assertEquals(DurableExecutionStatus.SUCCEEDED, restarted.get(executionArn).getStatus());
        assertEquals(List.of("{\"n\":1}"), after.plainPayloads);
    }

    @Test
    void aDurableChildThatClosedBeforeItsReportCompletesTheParentAfterARestart() {
        ScriptedInvoker before = new ScriptedInvoker();
        PersistentStorageFactory firstStorage = new PersistentStorageFactory(directory);
        // Runs the parent's invocation and drops the child's, so the child stays RUNNING on disk.
        int[] launched = {0};
        DurableExecutionService first = newService(firstStorage, before, task -> {
            if (launched[0]++ == 0) {
                task.run();
            }
        });
        before.script((service, event) -> {
            service.checkpoint(arn(event), token(event), null, List.of(new DurableOperationUpdate("i1", null, null,
                    DurableOperationType.CHAINED_INVOKE, "ChainedInvoke", DurableOperationAction.START, null,
                    null, null, null, null, null, null, "child-fn:1", null, null)));
            return "{\"Status\":\"PENDING\"}";
        });
        String executionArn = first.start(new StartRequest(ACCOUNT, "us-east-1", "durable-fn", "1", "exec-1", "{}",
                false, null)).getExecutionArn();
        String childArn = first.get(executionArn).getOperations().get("i1").getChildExecutionArn();
        firstStorage.flushAll();

        // The child closed, and the process stopped before its parent heard of it.
        PersistentStorageFactory crashedStorage = new PersistentStorageFactory(directory);
        AccountAwareStorageBackend<DurableExecution> store = crashedStorage.create("lambda",
                "lambda-durable-executions.json", new TypeReference<Map<String, DurableExecution>>() {});
        String childKey = DurableExecutionService.parseArn(childArn).storeKey();
        DurableExecution child = store.getForAccount(ACCOUNT, childKey).orElseThrow();
        child.setStatus(DurableExecutionStatus.SUCCEEDED);
        child.setResult("\"child done\"");
        store.putForAccount(ACCOUNT, childKey, child);
        crashedStorage.flushAll();

        ScriptedInvoker after = new ScriptedInvoker();
        DurableExecutionService restarted = newService(new PersistentStorageFactory(directory), after);
        Script parent = (service, event) -> {
            JsonNode invoke = operation(event, "i1");
            if ("STARTED".equals(invoke.get("Status").asString())) {
                return "{\"Status\":\"PENDING\"}";
            }
            assertEquals("\"child done\"", invoke.at("/ChainedInvokeDetails/Result").asString());
            return "{\"Status\":\"SUCCEEDED\",\"Result\":\"\\\"done\\\"\"}";
        };
        after.script(parent);
        after.script(parent);
        restarted.recoverAfterRestart();

        assertEquals(DurableExecutionStatus.SUCCEEDED, restarted.get(executionArn).getStatus());
    }

    @Test
    void aDurableChildTheStoreLostIsStartedAgainUnderItsArnEvenIfItsAliasMoved() {
        ScriptedInvoker before = new ScriptedInvoker();
        PersistentStorageFactory firstStorage = new PersistentStorageFactory(directory);
        DurableExecutionService first = newService(firstStorage, before, firstTaskOnly());
        before.script((service, event) -> {
            service.checkpoint(arn(event), token(event), null, List.of(chainedStart("i1", "child-fn:live", "{\"n\":1}")));
            return "{\"Status\":\"PENDING\"}";
        });
        String parentArn = first.start(new StartRequest(ACCOUNT, "us-east-1", "durable-fn", "1", "exec-1", "{}",
                false, null)).getExecutionArn();
        String childArn = first.get(parentArn).getOperations().get("i1").getChildExecutionArn();
        executions(firstStorage).deleteForAccount(ACCOUNT,
                "us-east-1/" + DurableExecutionService.parseArn(childArn).executionId());
        firstStorage.flushAll();

        ScriptedInvoker after = new ScriptedInvoker();
        after.liveVersion = "2";
        DurableExecutionService restarted = newService(new PersistentStorageFactory(directory), after);
        Script dispatch = (service, event) -> {
            if (arn(event).equals(childArn)) {
                assertEquals("{\"n\":1}", event.at("/InitialExecutionState/Operations/0/ExecutionDetails/InputPayload")
                        .asString());
                return "{\"Status\":\"SUCCEEDED\",\"Result\":\"\\\"child\\\"\"}";
            }
            if ("SUCCEEDED".equals(operation(event, "i1").get("Status").asString())) {
                return "{\"Status\":\"SUCCEEDED\",\"Result\":\"\\\"parent\\\"\"}";
            }
            return "{\"Status\":\"PENDING\"}";
        };
        after.script(dispatch);
        after.script(dispatch);
        restarted.recoverAfterRestart();

        assertEquals(DurableExecutionStatus.SUCCEEDED, restarted.get(childArn).getStatus());
        assertEquals(DurableExecutionStatus.SUCCEEDED, restarted.get(parentArn).getStatus());
        assertEquals("\"child\"", restarted.get(parentArn).getOperations().get("i1").getResult());
    }

    @Test
    void aTargetStartedByTheClosingCheckpointRunsOnceAfterARestart() {
        ScriptedInvoker before = new ScriptedInvoker();
        PersistentStorageFactory firstStorage = new PersistentStorageFactory(directory);
        DurableExecutionService first = newService(firstStorage, before, firstTaskOnly());
        before.script((service, event) -> {
            service.checkpoint(arn(event), token(event), null, List.of(chainedStart("i1", "plain-fn", "{\"n\":1}"),
                    new DurableOperationUpdate("result", null, null, DurableOperationType.EXECUTION, null,
                            DurableOperationAction.SUCCEED, "\"closed\"", null, null, null, null, null, null, null,
                            null, null)));
            return "{\"Status\":\"SUCCEEDED\",\"Result\":\"\"}";
        });
        first.start(new StartRequest(ACCOUNT, "us-east-1", "durable-fn", "1", "exec-1", "{}", false, null));
        firstStorage.flushAll();

        ScriptedInvoker second = new ScriptedInvoker();
        PersistentStorageFactory secondStorage = new PersistentStorageFactory(directory);
        newService(secondStorage, second).recoverAfterRestart();
        secondStorage.flushAll();
        ScriptedInvoker third = new ScriptedInvoker();
        newService(new PersistentStorageFactory(directory), third).recoverAfterRestart();

        assertEquals(List.of("{\"n\":1}"), second.plainPayloads);
        assertEquals(List.of(), third.plainPayloads, "a completed target does not run again");
    }

    /** Runs the first launch, the parent's invocation, and drops what it starts, as a crash would. */
    private static Executor firstTaskOnly() {
        int[] launched = {0};
        return task -> {
            if (launched[0]++ == 0) {
                task.run();
            }
        };
    }

    private static AccountAwareStorageBackend<DurableExecution> executions(StorageFactory storage) {
        return storage.create("lambda", "lambda-durable-executions.json",
                new TypeReference<Map<String, DurableExecution>>() {});
    }

    private static DurableOperationUpdate chainedStart(String id, String functionName, String payload) {
        return new DurableOperationUpdate(id, null, null, DurableOperationType.CHAINED_INVOKE, "ChainedInvoke",
                DurableOperationAction.START, payload, null, null, null, null, null, null, functionName, null, null);
    }

    private DurableExecutionService newService(StorageFactory storage, ScriptedInvoker invoker) {
        return newService(storage, invoker, Runnable::run);
    }

    private DurableExecutionService newService(StorageFactory storage, ScriptedInvoker invoker, Executor executor) {
        DurableExecutionService service = new DurableExecutionService(storage, MAPPER, clock, invoker, executor,
                Duration.ZERO);
        invoker.service = service;
        return service;
    }

    private static DurableOperationUpdate update(String id, DurableOperationType type, DurableOperationAction action,
                                                 String payload, Integer waitSeconds) {
        return new DurableOperationUpdate(id, null, null, type, null, action, payload, null, null, waitSeconds, null, null, null, null, null, null);
    }

    private static DurableOperationUpdate callbackStart(String id, int timeoutSeconds) {
        return new DurableOperationUpdate(id, null, null, DurableOperationType.CALLBACK, "Callback",
                DurableOperationAction.START, null, null, null, null, null, timeoutSeconds, null, null, null, null);
    }

    private static String arn(JsonNode event) {
        return event.get("DurableExecutionArn").asString();
    }

    private static String token(JsonNode event) {
        return event.get("CheckpointToken").asString();
    }

    private static JsonNode operation(JsonNode event, String id) {
        for (JsonNode operation : event.at("/InitialExecutionState/Operations")) {
            if (id.equals(operation.get("Id").asString())) {
                return operation;
            }
        }
        throw new AssertionError("no operation " + id);
    }

    private interface Script {
        String run(DurableExecutionService service, JsonNode event);
    }

    private static final class ScriptedInvoker implements DurableFunctionInvoker {

        final Deque<Script> scripts = new ArrayDeque<>();
        final List<JsonNode> events = new ArrayList<>();
        final List<String> plainPayloads = new ArrayList<>();
        String plainOutput = "null";
        /** The version the alias {@code live} points to. */
        String liveVersion = "1";
        DurableExecutionService service;

        void script(Script script) {
            scripts.add(script);
        }

        @Override
        public ResolvedDurableTarget resolve(String accountId, String region, String functionName, String qualifier) {
            if ("plain-fn".equals(functionName)) {
                return new ResolvedDurableTarget(accountId, region, functionName,
                        "arn:aws:lambda:us-east-1:000000000000:function:plain-fn", "$LATEST", false, 0, 0, false);
            }
            String version = "live".equals(qualifier) ? liveVersion : "1";
            if (qualifier != null && !"live".equals(qualifier)) {
                version = qualifier;
            }
            return new ResolvedDurableTarget(accountId, region, functionName,
                    "arn:aws:lambda:us-east-1:000000000000:function:" + functionName + ":" + version, version, true,
                    3600, 7, false);
        }

        @Override
        public DurableInvocationResult invoke(ResolvedDurableTarget target, byte[] payload, String requestId,
                                             String traceId) {
            if (!target.durable()) {
                plainPayloads.add(new String(payload, StandardCharsets.UTF_8));
                return new DurableInvocationResult("req", plainOutput.getBytes(StandardCharsets.UTF_8), null);
            }
            JsonNode event;
            try {
                event = MAPPER.readTree(payload);
            } catch (JacksonException e) {
                throw new UncheckedIOException(JacksonExceptions.asIOException(e));
            }
            events.add(event);
            Script script = scripts.poll();
            String body = script == null ? "{\"Status\":\"FAILED\",\"Error\":{\"ErrorMessage\":\"no script\"}}"
                    : script.run(service, event);
            return new DurableInvocationResult("req", body.getBytes(StandardCharsets.UTF_8), null);
        }
    }

    /** Each instance reads the JSON file from disk, as a restarted Floci does. */
    private static final class PersistentStorageFactory extends StorageFactory {

        private final Path directory;
        private final Map<String, StorageBackend<String, ?>> stores = new HashMap<>();

        PersistentStorageFactory(Path directory) {
            super(null, null);
            this.directory = directory;
        }

        @Override
        public <V> AccountAwareStorageBackend<V> create(String serviceName, String fileName,
                                                        TypeReference<Map<String, V>> typeReference) {
            return create(serviceName, fileName, typeReference, WriteProfile.DEFAULT);
        }

        @Override
        @SuppressWarnings("unchecked")
        public <V> AccountAwareStorageBackend<V> create(String serviceName, String fileName,
                                                        TypeReference<Map<String, V>> typeReference,
                                                        WriteProfile profile) {
            return (AccountAwareStorageBackend<V>) stores.computeIfAbsent(fileName, ignored -> {
                PersistentStorage<String, V> storage = new PersistentStorage<>(directory.resolve(fileName),
                        typeReference);
                storage.load();
                return new AccountAwareStorageBackend<>(storage, null, ACCOUNT);
            });
        }

        @Override
        public void flushAll() {
            stores.values().forEach(StorageBackend::flush);
        }
    }
}
