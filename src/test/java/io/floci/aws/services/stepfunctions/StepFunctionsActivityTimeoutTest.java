package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.stepfunctions.model.Activity;
import io.floci.aws.services.stepfunctions.model.ActivityTask;
import io.floci.aws.services.stepfunctions.model.Execution;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Field;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

class StepFunctionsActivityTimeoutTest {
    private static final String OWNER = "111111111111";
    private static final String ACTIVITY = "arn:aws:states:us-east-1:" + OWNER + ":activity:timeout";
    private static final String EXECUTION = "arn:aws:states:us-east-1:" + OWNER + ":execution:clock:stopped";

    private final RegionResolver resolver = mock(RegionResolver.class);
    private final StepFunctionsService service = spy(new StepFunctionsService(mock(StorageFactory.class),
            resolver, mock(AslExecutor.class), JacksonConfig.jsonMapper(), mock(SfnMockLoader.class),
            mock(StepFunctionsEventPublisher.class)));

    @BeforeEach
    void setUp() {
        when(resolver.getRegion()).thenReturn("us-east-1");
        when(resolver.getAccountId()).thenReturn(OWNER);
        doReturn(mock(Activity.class)).when(service).describeActivity(ACTIVITY);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void retiredActivityAttemptIsNotGivenToTheNextWorker(boolean queuedBeforeRetirement) {
        service.registerPendingToken("retired", OWNER, ACTIVITY);
        if (queuedBeforeRetirement) {
            service.enqueueActivityTask(ACTIVITY, "retired", "{}");
        }
        service.discardPendingToken("retired");
        if (!queuedBeforeRetirement) {
            service.enqueueActivityTask(ACTIVITY, "retired", "{}");
        }
        assertEquals("TaskTimedOut", assertThrows(AwsException.class,
                () -> service.sendTaskSuccess("retired", "{}")).getErrorCode());

        service.registerPendingToken("live", OWNER, ACTIVITY);
        service.enqueueActivityTask(ACTIVITY, "live", "{\"live\":true}");
        assertEquals("live", service.getActivityTask(ACTIVITY, "worker").getTaskToken());
    }

    @Test
    void executionTimeoutDoesNotLeaveAnUnpolledAttemptForTheNextWorker() {
        service.registerPendingToken("timed-out", OWNER, ACTIVITY);
        service.enqueueActivityTask(ACTIVITY, "timed-out", "{}");
        long now = service.lastTaskHeartbeatNanos("timed-out") + TimeUnit.SECONDS.toNanos(1);
        assertEquals(StepFunctionsService.TokenTimeout.EXECUTION,
                service.expirePendingToken("timed-out", now, now, Long.MAX_VALUE, 0).timeout());

        service.registerPendingToken("live", OWNER, ACTIVITY);
        service.enqueueActivityTask(ACTIVITY, "live", "{\"live\":true}");
        assertEquals("live", service.getActivityTask(ACTIVITY, "worker").getTaskToken());
    }

    @Test
    void pollSkipsAnExecutionStoppedBeforeItsTokensAreRetired() throws ReflectiveOperationException {
        Field field = StepFunctionsService.class.getDeclaredField("executionStore");
        field.setAccessible(true);
        AccountAwareStorageBackend<Execution> executions = AccountAwareStorageBackend.inMemory(OWNER);
        field.set(service, executions);
        Execution stopped = new Execution();
        stopped.setStatus("RUNNING");
        executions.putForAccount(OWNER, EXECUTION, stopped);
        service.registerPendingToken("stopped", OWNER, ACTIVITY, EXECUTION);
        service.enqueueActivityTask(ACTIVITY, "stopped", "{}");

        // This is the interval after StopExecution marks ABORTED but before its token scan.
        synchronized (stopped) {
            stopped.setStatus("ABORTED");
        }
        service.registerPendingToken("live", OWNER, ACTIVITY);
        service.enqueueActivityTask(ACTIVITY, "live", "{\"live\":true}");

        assertEquals("live", service.getActivityTask(ACTIVITY, "worker").getTaskToken());
    }

    @Test
    void claimedAttemptStillInQueueIsSkippedForTheNextWorker() {
        service.registerPendingToken("claimed", OWNER, ACTIVITY);
        service.enqueueActivityTask(ACTIVITY, "claimed", "{}");
        service.claimPendingTask("claimed", new StepFunctionsService.TaskResult(
                JacksonConfig.jsonMapper().createObjectNode(), null));

        service.registerPendingToken("live", OWNER, ACTIVITY);
        service.enqueueActivityTask(ACTIVITY, "live", "{\"live\":true}");
        assertEquals("live", service.getActivityTask(ACTIVITY, "worker").getTaskToken());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void retiringOneActivityDoesNotBlockOtherTokenHeartbeatsDuringQueueRemoval(boolean expired) throws Exception {
        BlockingQueue<ActivityTask> queue = observedQueue();
        CountDownLatch removing = new CountDownLatch(1);
        CountDownLatch finishRemoving = new CountDownLatch(1);
        doAnswer(invocation -> {
            removing.countDown();
            assertTrue(finishRemoving.await(5, TimeUnit.SECONDS));
            return invocation.callRealMethod();
        }).when(queue).removeIf(any());
        doAnswer(invocation -> {
            removing.countDown();
            assertTrue(finishRemoving.await(5, TimeUnit.SECONDS));
            return invocation.callRealMethod();
        }).when(queue).remove(any());

        service.registerPendingToken("retired", OWNER, ACTIVITY);
        service.enqueueActivityTask(ACTIVITY, "retired", "{}");
        service.registerPendingToken("other", OWNER, ACTIVITY);
        try (ExecutorService workers = Executors.newFixedThreadPool(2)) {
            Future<?> retirement = workers.submit(() -> {
                if (expired) {
                    long now = service.lastTaskHeartbeatNanos("retired") + TimeUnit.SECONDS.toNanos(1);
                    service.expirePendingToken("retired", now, now, Long.MAX_VALUE, 0);
                } else {
                    service.discardPendingToken("retired");
                }
            });
            try {
                assertTrue(removing.await(2, TimeUnit.SECONDS));
                workers.submit(() -> service.sendTaskHeartbeat("other")).get(2, TimeUnit.SECONDS);
            } finally {
                finishRemoving.countDown();
            }
            retirement.get(2, TimeUnit.SECONDS);
        }
    }

    @Test
    void delayedCleanupCannotRemoveNewTaskWithReusedToken() throws Exception {
        BlockingQueue<ActivityTask> queue = observedQueue();
        CountDownLatch removing = new CountDownLatch(1);
        CountDownLatch finishRemoving = new CountDownLatch(1);
        doAnswer(invocation -> {
            removing.countDown();
            assertTrue(finishRemoving.await(5, TimeUnit.SECONDS));
            return invocation.callRealMethod();
        }).when(queue).remove(any());

        service.registerPendingToken("reused", OWNER, ACTIVITY);
        service.enqueueActivityTask(ACTIVITY, "reused", "{\"generation\":1}");
        try (ExecutorService workers = Executors.newSingleThreadExecutor()) {
            Future<?> retirement = workers.submit(() -> service.discardPendingToken("reused"));
            try {
                assertTrue(removing.await(2, TimeUnit.SECONDS));
                service.registerPendingToken("reused", OWNER, ACTIVITY);
                service.enqueueActivityTask(ACTIVITY, "reused", "{\"generation\":2}");
            } finally {
                finishRemoving.countDown();
            }
            retirement.get(2, TimeUnit.SECONDS);
        }
        assertEquals("{\"generation\":2}", service.getActivityTask(ACTIVITY, "worker").getInput());
    }

    @SuppressWarnings("unchecked")
    private BlockingQueue<ActivityTask> observedQueue() throws ReflectiveOperationException {
        Field field = StepFunctionsService.class.getDeclaredField("activityQueues");
        field.setAccessible(true);
        BlockingQueue<ActivityTask> queue = spy(new LinkedBlockingQueue<ActivityTask>());
        ((Map<String, BlockingQueue<ActivityTask>>) field.get(service)).put(ACTIVITY, queue);
        return queue;
    }
}
