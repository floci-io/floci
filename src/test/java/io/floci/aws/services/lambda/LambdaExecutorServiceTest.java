package io.floci.aws.services.lambda;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.DelayedTaskScheduler;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.docker.DockerCapacityExceededException;
import io.floci.aws.services.lambda.launcher.ContainerHandle;
import io.floci.aws.services.lambda.model.ContainerState;
import io.floci.aws.services.lambda.model.FunctionEventInvokeConfig;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.lambda.model.PendingInvocation;
import io.floci.aws.services.lambda.runtime.RuntimeApiServer;
import io.floci.aws.testing.ManualClock;
import io.floci.aws.testing.MutableClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class LambdaExecutorServiceTest {

    private static final AwsException THROTTLED = new AwsException("TooManyRequestsException", "Rate Exceeded.", 429);

    @Mock WarmPool warmPool;
    @Mock LambdaConcurrencyLimiter concurrencyLimiter;

    private final List<LambdaExecutorService> executors = new ArrayList<>();
    private LambdaExecutorService executor;
    private LambdaFunction fn;

    @BeforeEach
    void setUp() {
        executor = registerExecutor(new LambdaExecutorService(warmPool, JacksonConfig.jsonMapper(), concurrencyLimiter));

        fn = new LambdaFunction();
        fn.setFunctionName("test-fn");
        fn.setFunctionArn("arn:aws:lambda:us-east-1:000000000000:function:test-fn");
        fn.setTimeout(1);

        when(concurrencyLimiter.acquire(any())).thenReturn(() -> {});
    }

    @AfterEach
    void shutDownExecutors() {
        for (LambdaExecutorService owned : executors) {
            owned.shutdown();
        }
    }

    private LambdaExecutorService registerExecutor(LambdaExecutorService owned) {
        executors.add(owned);
        return owned;
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = "Terminate")
    void asyncInvocationPastTheChainBound_isDroppedWithoutRunningTheFunction(String recursiveLoop) {
        // AWS stops the next invocation in a chain of requests once the same originating event has
        // caused about this many, which is what keeps a destination cycle from running forever.
        // An unset RecursiveLoop is Terminate.
        fn.setRecursiveLoop(recursiveLoop);

        InvokeResult result = executor.invoke(fn, "{}".getBytes(), InvocationType.Event,
                LambdaInvocationChain.MAX_DEPTH);

        assertEquals(202, result.getStatusCode());
        assertNotNull(result.getRequestId());
        verify(concurrencyLimiter, never()).acquire(any());
        verify(warmPool, never()).acquire(any());
    }

    @Test
    void aVersionTakesItsPermitAgainstTheFunctionsReservation() {
        // A version's snapshot carries no reservation; reserved concurrency is function-wide.
        fn.setReservedConcurrentExecutions(0);
        LambdaFunction version = new LambdaFunction();
        version.setFunctionName("test-fn");
        version.setVersion("1");
        version.setFunctionArn(fn.getFunctionArn() + ":1");
        LambdaService lambdaService = mock(LambdaService.class);
        when(lambdaService.findLatest(version)).thenReturn(Optional.of(fn));
        LambdaExecutorService versionExecutor = registerExecutor(new LambdaExecutorService(warmPool, JacksonConfig.jsonMapper(),
                new LambdaConcurrencyLimiter(), null, lambdaService));

        AwsException ex = assertThrows(AwsException.class,
                () -> versionExecutor.invoke(version, "{}".getBytes(), InvocationType.RequestResponse));

        assertEquals("TooManyRequestsException", ex.getErrorCode());
        verify(warmPool, never()).acquire(any());
    }

    @Test
    void asyncInvocationPastTheChainBound_stillRunsWhenRecursiveLoopIsAllow() {
        fn.setRecursiveLoop("Allow");

        executor.invoke(fn, "{}".getBytes(), InvocationType.Event, LambdaInvocationChain.MAX_DEPTH);

        verify(warmPool, timeout(5000).atLeastOnce()).acquire(fn);
    }

    @Test
    void asyncInvocationPastTheChainBound_startsOffThePoolWhenRecursiveLoopIsAllow() {
        // The pool's caller-runs fallback would nest an unbounded loop on one stack.
        ManualRetries retries = new ManualRetries();
        LambdaExecutorService scheduled = registerExecutor(new LambdaExecutorService(warmPool, JacksonConfig.jsonMapper(),
                concurrencyLimiter, null, null, retries.clock, Duration.ZERO, Duration.ofSeconds(30), retries));
        fn.setRecursiveLoop("Allow");
        when(warmPool.acquire(fn)).thenThrow(new IllegalStateException("no container in this test"));

        scheduled.invoke(fn, "{}".getBytes(), InvocationType.Event, LambdaInvocationChain.MAX_DEPTH);

        assertEquals(List.of(0L), retries.delays);
        verify(warmPool, never()).acquire(any());
        retries.due.remove().run();
        verify(warmPool).acquire(fn);
    }

    @Test
    void aVersionPastTheChainBound_readsRecursiveLoopFromTheFunction() {
        // A version's snapshot does not carry the setting; RecursiveLoop is function-wide.
        fn.setRecursiveLoop("Allow");
        LambdaFunction version = new LambdaFunction();
        version.setFunctionName("test-fn");
        version.setVersion("1");
        version.setFunctionArn(fn.getFunctionArn() + ":1");
        version.setTimeout(1);
        LambdaService lambdaService = mock(LambdaService.class);
        when(lambdaService.findLatest(version)).thenReturn(Optional.of(fn));
        when(lambdaService.isLive(version)).thenReturn(true);
        when(lambdaService.findEventInvokeConfig(version, null)).thenReturn(Optional.empty());
        LambdaExecutorService versionExecutor = registerExecutor(new LambdaExecutorService(warmPool, JacksonConfig.jsonMapper(),
                concurrencyLimiter, null, lambdaService));

        versionExecutor.invoke(version, "{}".getBytes(), InvocationType.Event, LambdaInvocationChain.MAX_DEPTH);

        verify(warmPool, timeout(5000).atLeastOnce()).acquire(version);
    }

    @Test
    void asyncInvocationShortOfTheChainBound_stillRuns() {
        executor.invoke(fn, "{}".getBytes(), InvocationType.Event, LambdaInvocationChain.MAX_DEPTH - 1);

        verify(warmPool, timeout(5000).atLeastOnce()).acquire(fn);
    }

    @Test
    void asyncInvocationPassesInvokedAliasToDestinationRouter() {
        AsyncInvokeDestinationRouter router = mock(AsyncInvokeDestinationRouter.class);
        executor.shutdown();
        executor = registerExecutor(new LambdaExecutorService(warmPool, JacksonConfig.jsonMapper(), concurrencyLimiter, router));
        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        ContainerHandle handle = new ContainerHandle("cid-alias", "test-fn", rtas, ContainerState.WARM);
        when(warmPool.acquire(fn)).thenReturn(handle);
        doAnswer(inv -> {
            PendingInvocation invocation = inv.getArgument(0);
            invocation.getResultFuture().complete(
                    new InvokeResult(200, null, "{}".getBytes(), null, invocation.getRequestId()));
            return invocation.getResultFuture();
        }).when(rtas).enqueue(any(PendingInvocation.class));

        byte[] payload = "{}".getBytes();
        executor.invoke(fn, payload, InvocationType.Event, 0, "prod");

        verify(router, timeout(5000)).route(eq(fn), eq(payload), any(InvokeResult.class), eq(1), eq(0), eq("prod"));
    }

    @Test
    void syncInvocationPastTheChainBound_isNotAffected() {
        // Only the asynchronous path can be re-entered by a destination chain, and refusing a
        // RequestResponse invoke would need an error shape AWS does not define here.
        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        ContainerHandle handle = new ContainerHandle("cid-bound", "test-fn", rtas, ContainerState.WARM);
        when(warmPool.acquire(any())).thenReturn(handle);
        doAnswer(inv -> {
            PendingInvocation invocation = inv.getArgument(0);
            invocation.getResultFuture().complete(
                    new InvokeResult(200, null, "{}".getBytes(), null, invocation.getRequestId()));
            return invocation.getResultFuture();
        }).when(rtas).enqueue(any(PendingInvocation.class));

        InvokeResult result = executor.invoke(fn, "{}".getBytes(), InvocationType.RequestResponse,
                LambdaInvocationChain.MAX_DEPTH);

        verify(warmPool).acquire(fn);
        assertNull(result.getFunctionError());
    }

    @Test
    void invocationWithBusyExtensions_answersFirstAndKeepsTheEnvironmentUntilTheyAreDone() {
        LambdaConcurrencyLimiter.Permit permit = mock(LambdaConcurrencyLimiter.Permit.class);
        when(concurrencyLimiter.acquire(any())).thenReturn(permit);
        AtomicReference<PendingInvocation> held = new AtomicReference<>();
        ContainerHandle handle = respondHoldingTheEnvironment(held);

        InvokeResult result = executor.invoke(fn, "{}".getBytes(), InvocationType.RequestResponse);

        assertNull(result.getFunctionError());
        verify(warmPool, never()).release(any());
        verify(permit, never()).close();

        held.get().releaseEnvironment();

        verify(permit, timeout(5000)).close();
        verify(warmPool).release(handle);
        verify(warmPool, never()).destroyHandle(any());
    }

    @Test
    void invocationWithExtensionsBusyPastTheTimeout_losesTheEnvironmentButNotTheResponse() {
        LambdaConcurrencyLimiter.Permit permit = mock(LambdaConcurrencyLimiter.Permit.class);
        when(concurrencyLimiter.acquire(any())).thenReturn(permit);
        AtomicReference<PendingInvocation> held = new AtomicReference<>();
        ContainerHandle handle = respondHoldingTheEnvironment(held);

        InvokeResult result = executor.invoke(fn, "{}".getBytes(), InvocationType.RequestResponse);

        assertNull(result.getFunctionError());
        verify(permit, timeout(5000)).close();
        assertTrue(held.get().isTimedOut());
        verify(warmPool).destroyHandle(handle);
        verify(warmPool, never()).release(any());
    }

    private ContainerHandle respondHoldingTheEnvironment(AtomicReference<PendingInvocation> held) {
        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        ContainerHandle handle = new ContainerHandle("cid-held", "test-fn", rtas, ContainerState.WARM);
        when(warmPool.acquire(any())).thenReturn(handle);
        doAnswer(inv -> {
            PendingInvocation invocation = inv.getArgument(0);
            invocation.holdEnvironment();
            held.set(invocation);
            invocation.getResultFuture().complete(
                    new InvokeResult(200, null, "{}".getBytes(), null, invocation.getRequestId()));
            return invocation.getResultFuture();
        }).when(rtas).enqueue(any(PendingInvocation.class));
        return handle;
    }

    @Test
    void timeoutInvocation_destroysHandle_doesNotRelease() {
        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        ContainerHandle handle = new ContainerHandle("cid-1", "test-fn", rtas, ContainerState.WARM);

        when(warmPool.acquire(any())).thenReturn(handle);
        when(rtas.enqueue(any())).thenReturn(new CompletableFuture<>());

        InvokeResult result = executor.invoke(fn, "{}".getBytes(), InvocationType.RequestResponse);

        verify(warmPool).destroyHandle(handle);
        verify(warmPool, never()).release(handle);
        assertEquals(200, result.getStatusCode());
        assertEquals("Unhandled", result.getFunctionError());
        String payload = new String(result.getPayload());
        assertTrue(payload.contains("\"errorType\":\"Function.TimedOut\""), payload);
        assertTrue(payload.contains("Task timed out after 1 seconds"), payload);
        assertNotNull(result.getRequestId());
    }

    @Test
    void syncInvoke_clientContext_isPlacedOnTheEnqueuedInvocation() {
        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        ContainerHandle handle = new ContainerHandle("cid-ctx", "test-fn", rtas, ContainerState.WARM);
        when(warmPool.acquire(any())).thenReturn(handle);
        AtomicReference<String> seen = new AtomicReference<>();
        doAnswer(inv -> {
            PendingInvocation pi = inv.getArgument(0);
            seen.set(pi.getClientContext());
            pi.getResultFuture().complete(new InvokeResult(200, null, "{}".getBytes(), null, "req-ctx"));
            return pi.getResultFuture();
        }).when(rtas).enqueue(any(PendingInvocation.class));

        String clientContext = "{\"custom\":{\"traceparent\":\"00-abc-def-01\"}}";
        executor.invoke(fn, "{}".getBytes(), InvocationType.RequestResponse, 0, null, clientContext);

        assertEquals(clientContext, seen.get());
    }

    @Test
    void successfulInvocation_releasesHandle_doesNotDestroy() {
        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        ContainerHandle handle = new ContainerHandle("cid-2", "test-fn", rtas, ContainerState.WARM);

        when(warmPool.acquire(any())).thenReturn(handle);
        InvokeResult expected = new InvokeResult(200, null, "{\"ok\":true}".getBytes(), null, "req-1");
        doAnswer(inv -> {
            PendingInvocation pi = inv.getArgument(0);
            pi.getResultFuture().complete(expected);
            return pi.getResultFuture();
        }).when(rtas).enqueue(any(PendingInvocation.class));

        InvokeResult result = executor.invoke(fn, "{}".getBytes(), InvocationType.RequestResponse);

        verify(warmPool).release(handle);
        verify(warmPool, never()).destroyHandle(handle);
        assertEquals(200, result.getStatusCode());
        assertNull(result.getFunctionError());
    }

    @Test
    void requestedLogTailIsReadBeforeTheEnvironmentIsReleased() {
        RuntimeApiServer runtime = mock(RuntimeApiServer.class);
        ContainerHandle handle = new ContainerHandle("logs", "test-fn", runtime, ContainerState.WARM);
        handle.setLogTailReader(initialization -> () -> {
            verify(warmPool, never()).release(handle);
            return "aGVsbG8K";
        });
        stubInvocationResult(handle, new InvokeResult(200, "Unhandled", "{}".getBytes(), null, "logs"));

        InvokeResult result = executor.invoke(fn, "{}".getBytes(), InvocationType.RequestResponse, 0, null, null, true);

        assertEquals("aGVsbG8K", result.getLogResult());
        assertEquals("Unhandled", result.getFunctionError());
        verify(warmPool).release(handle);
    }

    @Test
    void anInvocationWithoutTailDoesNotReadTheEnvironmentLogs() {
        RuntimeApiServer runtime = mock(RuntimeApiServer.class);
        ContainerHandle handle = new ContainerHandle("no-logs", "test-fn", runtime, ContainerState.WARM);
        handle.setLogTailReader(initialization -> () -> {
            throw new AssertionError("Logs were not requested");
        });
        stubInvocationResult(handle, new InvokeResult(200, null, "{}".getBytes(), null, "no-logs"));

        InvokeResult result = executor.invoke(fn, "{}".getBytes(), InvocationType.RequestResponse);

        assertNull(result.getLogResult());
        verify(warmPool).release(handle);
    }

    @Test
    void aLogReadFailurePreservesTheFunctionResultAndReleasesItsEnvironment() {
        RuntimeApiServer runtime = mock(RuntimeApiServer.class);
        ContainerHandle handle = new ContainerHandle("bad-logs", "test-fn", runtime, ContainerState.WARM);
        handle.setLogTailReader(initialization -> () -> {
            throw new IllegalStateException("log driver unavailable");
        });
        stubInvocationResult(handle, new InvokeResult(200, null, "{}".getBytes(), null, "bad-logs"));

        InvokeResult result = executor.invoke(fn, "{}".getBytes(), InvocationType.RequestResponse, 0, null, null, true);

        assertEquals(200, result.getStatusCode());
        assertNull(result.getFunctionError());
        verify(warmPool).release(handle);
        verify(warmPool, never()).destroyHandle(handle);
    }

    private void stubInvocationResult(ContainerHandle handle, InvokeResult result) {
        when(warmPool.acquire(fn)).thenReturn(handle);
        doAnswer(call -> {
            PendingInvocation invocation = call.getArgument(0);
            invocation.getResultFuture().complete(result);
            return invocation.getResultFuture();
        }).when(handle.getRuntimeApiServer()).enqueue(any());
    }

    @Test
    void dispatchWait_coldRuntimeGetsTheInitBudget() {
        LambdaExecutorService withBudget =
                registerExecutor(new LambdaExecutorService(warmPool, JacksonConfig.jsonMapper(), concurrencyLimiter, 10));
        try {
            assertEquals(10_000, withBudget.dispatchWaitMs(1, true, 50_000, 50_000));
        } finally {
            withBudget.shutdown();
        }
    }

    @Test
    void dispatchWait_warmRuntimeGetsTheTimeoutPlusGraceNotTheInitBudget() {
        LambdaExecutorService withBudget =
                registerExecutor(new LambdaExecutorService(warmPool, JacksonConfig.jsonMapper(), concurrencyLimiter, 10));
        try {
            assertEquals(3_000, withBudget.dispatchWaitMs(1, false, 50_000, 50_000));
        } finally {
            withBudget.shutdown();
        }
    }

    @Test
    void dispatchWait_lateStartedRuntimeGetsWhatIsLeftOfTheInitBudget() {
        LambdaExecutorService withBudget =
                registerExecutor(new LambdaExecutorService(warmPool, JacksonConfig.jsonMapper(), concurrencyLimiter, 10));
        try {
            // The launcher spent 4 of the 10 seconds after the start (extensions, log attach).
            assertEquals(6_000, withBudget.dispatchWaitMs(1, true, 50_000, 54_000));
            // Once less is left than Timeout plus grace, that wait applies instead.
            assertEquals(3_000, withBudget.dispatchWaitMs(1, true, 50_000, 59_000));
        } finally {
            withBudget.shutdown();
        }
    }

    @Test
    void resultAfterConfiguredDeadline_timesOutAndDestroysHandle() {
        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        ContainerHandle handle = new ContainerHandle("cid-late", "test-fn", rtas, ContainerState.WARM);

        when(warmPool.acquire(any())).thenReturn(handle);
        doAnswer(inv -> {
            PendingInvocation pi = inv.getArgument(0);
            pi.prepareForDispatch();
            pi.markDispatched();
            CompletableFuture.delayedExecutor(1200, TimeUnit.MILLISECONDS)
                    .execute(() -> pi.getResultFuture().complete(
                            new InvokeResult(200, null, "{\"ok\":true}".getBytes(), null, "req-late")));
            return pi.getResultFuture();
        }).when(rtas).enqueue(any(PendingInvocation.class));

        InvokeResult result = executor.invoke(fn, "{}".getBytes(), InvocationType.RequestResponse);

        verify(warmPool).destroyHandle(handle);
        verify(warmPool, never()).release(handle);
        assertEquals("Unhandled", result.getFunctionError());
        assertTrue(new String(result.getPayload()).contains("Function.TimedOut"));
    }

    @Test
    void dryRunInvocation_doesNotAcquireContainer() {
        InvokeResult result = executor.invoke(fn, "{}".getBytes(), InvocationType.DryRun);

        verify(warmPool, never()).acquire(any());
        verify(warmPool, never()).release(any());
        verify(warmPool, never()).destroyHandle(any());
        assertEquals(204, result.getStatusCode());
    }

    @Test
    void interruptedInvocation_destroysHandle_doesNotRelease() throws Exception {
        fn.setTimeout(30);
        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        ContainerHandle handle = new ContainerHandle("cid-int", "test-fn", rtas, ContainerState.WARM);

        when(warmPool.acquire(any())).thenReturn(handle);
        CountDownLatch enqueued = new CountDownLatch(1);
        doAnswer(inv -> {
            PendingInvocation pi = inv.getArgument(0);
            enqueued.countDown();
            return pi.getResultFuture();
        }).when(rtas).enqueue(any(PendingInvocation.class));

        AtomicReference<InvokeResult> resultRef = new AtomicReference<>();
        Thread worker = new Thread(() -> resultRef.set(
                executor.invoke(fn, "{}".getBytes(), InvocationType.RequestResponse)));
        worker.start();

        assertTrue(enqueued.await(5, TimeUnit.SECONDS), "enqueue never called");
        worker.interrupt();
        worker.join(5_000);

        InvokeResult result = resultRef.get();
        assertNotNull(result, "invoke did not return");
        verify(warmPool).destroyHandle(handle);
        verify(warmPool, never()).release(handle);
        assertEquals(200, result.getStatusCode());
        assertEquals("Unhandled", result.getFunctionError());
        assertTrue(new String(result.getPayload()).contains("Interrupted"));
    }

    @Test
    void eventInvocation_answers202AndRoutesTheResultToDestinations() throws Exception {
        AsyncInvokeDestinationRouter router = mock(AsyncInvokeDestinationRouter.class);
        LambdaExecutorService routingExecutor =
                registerExecutor(new LambdaExecutorService(warmPool, JacksonConfig.jsonMapper(), concurrencyLimiter, router));

        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        ContainerHandle handle = new ContainerHandle("cid-async", "test-fn", rtas, ContainerState.WARM);
        when(warmPool.acquire(any())).thenReturn(handle);
        InvokeResult expected = new InvokeResult(200, null, "{\"ok\":true}".getBytes(), null, "req-async");
        doAnswer(inv -> {
            PendingInvocation pi = inv.getArgument(0);
            pi.getResultFuture().complete(expected);
            return pi.getResultFuture();
        }).when(rtas).enqueue(any(PendingInvocation.class));

        CountDownLatch routed = new CountDownLatch(1);
        doAnswer(inv -> {
            routed.countDown();
            return null;
        }).when(router).route(any(), any(), any(), anyInt(), anyInt(), isNull());

        byte[] payload = "{}".getBytes();
        InvokeResult result = routingExecutor.invoke(fn, payload, InvocationType.Event);

        assertEquals(202, result.getStatusCode());
        assertTrue(routed.await(5, TimeUnit.SECONDS), "destination routing never ran");
        verify(router).route(fn, payload, expected, 1, 0, null);
    }

    @Test
    void eventInvocation_retriesFailedInvocationUpToMaximumRetryAttempts() throws Exception {
        AsyncInvokeDestinationRouter router = mock(AsyncInvokeDestinationRouter.class);
        LambdaService lambdaService = mock(LambdaService.class);
        FunctionEventInvokeConfig config = new FunctionEventInvokeConfig();
        config.setMaximumRetryAttempts(2);
        config.setMaximumEventAgeInSeconds(21600);
        when(lambdaService.findEventInvokeConfig(fn, null)).thenReturn(Optional.of(config));
        when(lambdaService.isLive(fn)).thenReturn(true);

        LambdaExecutorService retryExecutor =
                registerExecutor(new LambdaExecutorService(warmPool, JacksonConfig.jsonMapper(),
                        concurrencyLimiter, router, lambdaService));
        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        ContainerHandle handle = new ContainerHandle("cid-retry", "test-fn", rtas, ContainerState.WARM);
        when(warmPool.acquire(any())).thenReturn(handle);
        InvokeResult failureResult = new InvokeResult(200, "Unhandled",
                "{\"errorMessage\":\"fails\"}".getBytes(), null, "req-retry");
        doAnswer(invocation -> {
            PendingInvocation pendingInvocation = invocation.getArgument(0);
            pendingInvocation.getResultFuture().complete(failureResult);
            return pendingInvocation.getResultFuture();
        }).when(rtas).enqueue(any(PendingInvocation.class));

        CountDownLatch routed = new CountDownLatch(1);
        doAnswer(invocation -> {
            routed.countDown();
            return null;
        }).when(router).route(any(), any(), any(), anyInt(), anyInt(), any());

        byte[] payload = "{}".getBytes();
        InvokeResult result = retryExecutor.invoke(fn, payload, InvocationType.Event);

        assertEquals(202, result.getStatusCode());
        assertTrue(routed.await(5, TimeUnit.SECONDS), "destination routing never ran");
        verify(rtas, times(3)).enqueue(any(PendingInvocation.class));
        verify(router).route(eq(fn), eq(payload), eq(failureResult), eq(3), eq(0), isNull());
    }

    @Test
    void eventInvocation_stopsRetryingWhenMaxEventAgeExceeded() throws Exception {
        AsyncInvokeDestinationRouter router = mock(AsyncInvokeDestinationRouter.class);
        LambdaService lambdaService = mock(LambdaService.class);
        FunctionEventInvokeConfig config = new FunctionEventInvokeConfig();
        config.setMaximumRetryAttempts(2);
        config.setMaximumEventAgeInSeconds(0);
        when(lambdaService.findEventInvokeConfig(fn, null)).thenReturn(Optional.of(config));
        when(lambdaService.isLive(fn)).thenReturn(true);
        LambdaExecutorService retryExecutor =
                registerExecutor(new LambdaExecutorService(warmPool, JacksonConfig.jsonMapper(),
                        concurrencyLimiter, router, lambdaService));

        CountDownLatch routed = new CountDownLatch(1);
        doAnswer(invocation -> {
            routed.countDown();
            return null;
        }).when(router).route(any(), any(), any(), anyInt(), anyInt(), any());

        byte[] payload = "{}".getBytes();
        InvokeResult result = retryExecutor.invoke(fn, payload, InvocationType.Event);

        assertEquals(202, result.getStatusCode());
        assertTrue(routed.await(5, TimeUnit.SECONDS), "destination routing never ran");
        verify(warmPool, never()).acquire(any());
        ArgumentCaptor<InvokeResult> resultCaptor = ArgumentCaptor.forClass(InvokeResult.class);
        verify(router).route(eq(fn), eq(payload), resultCaptor.capture(), eq(0), eq(0), isNull());
        assertTrue(new String(resultCaptor.getValue().getPayload()).contains("EventAgeExceeded"),
                "an event that expires before execution needs an expiration result");
    }

    @Test
    void eventInvocation_preservesLastAttemptWhenAgeExpiresBetweenAttempts() throws Exception {
        AsyncInvokeDestinationRouter router = mock(AsyncInvokeDestinationRouter.class);
        LambdaService lambdaService = mock(LambdaService.class);
        FunctionEventInvokeConfig config = new FunctionEventInvokeConfig();
        config.setMaximumRetryAttempts(2);
        config.setMaximumEventAgeInSeconds(1);
        when(lambdaService.findEventInvokeConfig(fn, null)).thenReturn(Optional.of(config));
        when(lambdaService.isLive(fn)).thenReturn(true);
        MutableClock clock = new MutableClock();
        LambdaExecutorService retryExecutor = registerExecutor(new LambdaExecutorService(warmPool, JacksonConfig.jsonMapper(),
                concurrencyLimiter, router, lambdaService, clock, Duration.ZERO));

        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        ContainerHandle handle = new ContainerHandle("cid-age-after-failure", "test-fn", rtas, ContainerState.WARM);
        when(warmPool.acquire(any())).thenReturn(handle);
        InvokeResult failedAttempt = new InvokeResult(200, "Unhandled",
                "{\"errorMessage\":\"fails\"}".getBytes(), null, "req-age");
        doAnswer(invocation -> {
            clock.advance(Duration.ofSeconds(1));
            PendingInvocation pendingInvocation = invocation.getArgument(0);
            pendingInvocation.getResultFuture().complete(failedAttempt);
            return pendingInvocation.getResultFuture();
        }).when(rtas).enqueue(any(PendingInvocation.class));

        CountDownLatch routed = new CountDownLatch(1);
        doAnswer(invocation -> {
            routed.countDown();
            return null;
        }).when(router).route(any(), any(), any(), anyInt(), anyInt(), any());

        byte[] payload = "{}".getBytes();
        InvokeResult result = retryExecutor.invoke(fn, payload, InvocationType.Event);

        assertEquals(202, result.getStatusCode());
        assertTrue(routed.await(5, TimeUnit.SECONDS), "destination routing never ran");
        ArgumentCaptor<InvokeResult> resultCaptor = ArgumentCaptor.forClass(InvokeResult.class);
        verify(router).route(eq(fn), eq(payload), resultCaptor.capture(), eq(1), eq(0), isNull());
        assertSame(failedAttempt, resultCaptor.getValue(),
                "age expiration should preserve the last invocation result");
    }

    @Test
    void eventInvocation_waitsLongerBeforeEachRetry() throws Exception {
        AsyncInvokeDestinationRouter router = mock(AsyncInvokeDestinationRouter.class);
        LambdaExecutorService retryExecutor =
                retryingExecutor(router, eventInvokeConfig(2, 21600), Duration.ofMillis(300));
        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        InvokeResult failure = failedAttempt("req-wait");
        List<Long> enqueuedAt = failEveryAttempt(rtas, failure);
        CountDownLatch routed = countRoutes(router);

        byte[] payload = "{}".getBytes();
        retryExecutor.invoke(fn, payload, InvocationType.Event);

        assertTrue(routed.await(10, TimeUnit.SECONDS), "destination routing never ran");
        assertEquals(3, enqueuedAt.size());
        long firstWaitMs = TimeUnit.NANOSECONDS.toMillis(enqueuedAt.get(1) - enqueuedAt.get(0));
        long secondWaitMs = TimeUnit.NANOSECONDS.toMillis(enqueuedAt.get(2) - enqueuedAt.get(1));
        assertTrue(firstWaitMs >= 300, "first retry came after " + firstWaitMs + " ms");
        assertTrue(secondWaitMs >= 600, "second retry came after " + secondWaitMs + " ms");
        verify(router).route(eq(fn), eq(payload), eq(failure), eq(3), eq(0), isNull());
    }

    @Test
    void eventInvocation_releasesTheConcurrencyPermitBetweenAttempts() throws Exception {
        AsyncInvokeDestinationRouter router = mock(AsyncInvokeDestinationRouter.class);
        LambdaExecutorService retryExecutor = retryingExecutor(router, eventInvokeConfig(2, 21600), Duration.ZERO);
        LambdaConcurrencyLimiter.Permit permit = mock(LambdaConcurrencyLimiter.Permit.class);
        when(concurrencyLimiter.acquire(fn)).thenReturn(permit);
        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        failEveryAttempt(rtas, failedAttempt("req-permit"));
        CountDownLatch routed = countRoutes(router);

        retryExecutor.invoke(fn, "{}".getBytes(), InvocationType.Event);

        assertTrue(routed.await(10, TimeUnit.SECONDS), "destination routing never ran");
        InOrder inOrder = inOrder(concurrencyLimiter, permit);
        for (int attempt = 1; attempt <= 3; attempt++) {
            inOrder.verify(concurrencyLimiter).acquire(fn);
            inOrder.verify(permit).close();
        }
        inOrder.verifyNoMoreInteractions();
    }

    @Test
    void eventInvocation_throttledRetryPollsAgainWithoutSpendingAnAttempt() throws Exception {
        AsyncInvokeDestinationRouter router = mock(AsyncInvokeDestinationRouter.class);
        ManualRetries retries = new ManualRetries();
        LambdaExecutorService retryExecutor = manualRetryExecutor(router, eventInvokeConfig(1, 21600), retries);
        LambdaConcurrencyLimiter.Permit permit = mock(LambdaConcurrencyLimiter.Permit.class);
        when(concurrencyLimiter.acquire(fn))
                .thenReturn(permit)
                .thenThrow(THROTTLED)
                .thenReturn(permit);
        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        List<Long> enqueuedAt = failEveryAttempt(rtas, failedAttempt("req-throttled"));
        CountDownLatch routed = countRoutes(router);

        byte[] payload = "{}".getBytes();
        retryExecutor.invoke(fn, payload, InvocationType.Event);
        retries.runUntil(routed);

        assertEquals(List.of(0L, 1000L), retries.delays);
        assertEquals(2, enqueuedAt.size());
        verify(concurrencyLimiter, times(3)).acquire(fn);
        verify(router).route(eq(fn), eq(payload), any(InvokeResult.class), eq(2), eq(0), isNull());
    }

    @Test
    void eventInvocation_throttledWhenInvoked_isAcceptedAndRunsOnceAPermitFrees() throws Exception {
        AsyncInvokeDestinationRouter router = mock(AsyncInvokeDestinationRouter.class);
        ManualRetries retries = new ManualRetries();
        LambdaExecutorService retryExecutor = manualRetryExecutor(router, eventInvokeConfig(0, 21600), retries);
        LambdaConcurrencyLimiter.Permit permit = mock(LambdaConcurrencyLimiter.Permit.class);
        when(concurrencyLimiter.acquire(fn))
                .thenThrow(THROTTLED)
                .thenReturn(permit);
        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        List<Long> enqueuedAt = failEveryAttempt(rtas, failedAttempt("req-throttled-invoke"));
        CountDownLatch routed = countRoutes(router);

        byte[] payload = "{}".getBytes();
        InvokeResult result = retryExecutor.invoke(fn, payload, InvocationType.Event);
        retries.runUntil(routed);

        assertEquals(202, result.getStatusCode());
        assertEquals(List.of(1000L), retries.delays);
        assertEquals(1, enqueuedAt.size());
        verify(concurrencyLimiter, times(2)).acquire(fn);
        verify(permit).close();
        verify(router).route(eq(fn), eq(payload), any(InvokeResult.class), eq(1), eq(0), isNull());
    }

    @Test
    void eventInvocation_throttledWaitsDoubleUpToTheCapAndNeverPassTheEventAge() throws Exception {
        AsyncInvokeDestinationRouter router = mock(AsyncInvokeDestinationRouter.class);
        ManualRetries retries = new ManualRetries();
        LambdaExecutorService retryExecutor = manualRetryExecutor(router, eventInvokeConfig(2, 100), retries);
        when(concurrencyLimiter.acquire(fn))
                .thenThrow(THROTTLED);
        CountDownLatch routed = countRoutes(router);

        byte[] payload = "{}".getBytes();
        retryExecutor.invoke(fn, payload, InvocationType.Event);
        retries.runUntil(routed);

        // 1 to 16 seconds, then the 30 second cap, bring the event to 91 s of its 100 s age; the last wait ends there.
        assertEquals(List.of(1000L, 2000L, 4000L, 8000L, 16000L, 30000L, 30000L, 9000L), retries.delays);
        verify(warmPool, never()).acquire(any());
        ArgumentCaptor<InvokeResult> outcome = ArgumentCaptor.forClass(InvokeResult.class);
        verify(router).route(eq(fn), eq(payload), outcome.capture(), eq(0), eq(0), isNull());
        assertTrue(new String(outcome.getValue().getPayload()).contains("EventAgeExceeded"));
    }

    @Test
    void eventInvocation_throttledWaitStartsOverAfterAnAttemptRuns() throws Exception {
        AsyncInvokeDestinationRouter router = mock(AsyncInvokeDestinationRouter.class);
        ManualRetries retries = new ManualRetries();
        LambdaExecutorService retryExecutor = manualRetryExecutor(router, eventInvokeConfig(1, 21600), retries);
        when(concurrencyLimiter.acquire(fn))
                .thenThrow(THROTTLED)
                .thenThrow(THROTTLED)
                .thenReturn(() -> { })
                .thenThrow(THROTTLED)
                .thenReturn(() -> { });
        failEveryAttempt(mock(RuntimeApiServer.class), failedAttempt("req-backoff-reset"));
        CountDownLatch routed = countRoutes(router);

        retryExecutor.invoke(fn, "{}".getBytes(), InvocationType.Event);
        retries.runUntil(routed);

        // Two throttled waits, the zero retry delay after the failed attempt, then a fresh one-second wait.
        assertEquals(List.of(1000L, 2000L, 0L, 1000L), retries.delays);
        verify(router).route(eq(fn), any(), any(InvokeResult.class), eq(2), eq(0), isNull());
    }

    @Test
    void eventInvocation_whoseFunctionLookupFails_isRoutedAsAFailedAttempt() throws Exception {
        AsyncInvokeDestinationRouter router = mock(AsyncInvokeDestinationRouter.class);
        LambdaService lambdaService = eventInvokeConfig(2, 21600);
        when(lambdaService.findLatest(fn)).thenThrow(new IllegalStateException("store unavailable"));
        ManualRetries retries = new ManualRetries();
        LambdaExecutorService retryExecutor = manualRetryExecutor(router, lambdaService, retries);
        CountDownLatch routed = countRoutes(router);

        assertInvokeRoutesUnknownError(retryExecutor, router, retries, routed);
        verify(warmPool, never()).acquire(any());
    }

    @Test
    void eventInvocation_whoseExecutionFails_isRoutedAsAFailedAttempt() throws Exception {
        AsyncInvokeDestinationRouter router = mock(AsyncInvokeDestinationRouter.class);
        ManualRetries retries = new ManualRetries();
        LambdaExecutorService retryExecutor = manualRetryExecutor(router, eventInvokeConfig(2, 21600), retries);
        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        when(rtas.hasRuntimePolled()).thenThrow(new IllegalStateException("runtime unavailable"));
        when(warmPool.acquire(fn)).thenReturn(new ContainerHandle("cid-broken", "test-fn", rtas, ContainerState.WARM));
        CountDownLatch routed = countRoutes(router);

        assertInvokeRoutesUnknownError(retryExecutor, router, retries, routed);
    }

    @Test
    void eventInvocation_throttledWaitStopsAtAnInjectedCap() throws Exception {
        AsyncInvokeDestinationRouter router = mock(AsyncInvokeDestinationRouter.class);
        ManualRetries retries = new ManualRetries();
        LambdaExecutorService retryExecutor = manualRetryExecutor(router, eventInvokeConfig(2, 30), retries,
                Duration.ofSeconds(8));
        when(concurrencyLimiter.acquire(fn))
                .thenThrow(THROTTLED);
        CountDownLatch routed = countRoutes(router);

        retryExecutor.invoke(fn, "{}".getBytes(), InvocationType.Event);
        retries.runUntil(routed);

        assertEquals(List.of(1000L, 2000L, 4000L, 8000L, 8000L, 7000L), retries.delays);
    }

    @Test
    void eventInvocation_withZeroReservedConcurrency_goesToTheFailureDestinationWithoutAnAttempt() throws Exception {
        fn.setReservedConcurrentExecutions(0);
        AsyncInvokeDestinationRouter router = mock(AsyncInvokeDestinationRouter.class);
        LambdaService lambdaService = eventInvokeConfig(2, 21600);
        when(lambdaService.findLatest(fn)).thenReturn(Optional.of(fn));
        ManualRetries retries = new ManualRetries();
        LambdaExecutorService zeroExecutor = registerExecutor(new LambdaExecutorService(warmPool, JacksonConfig.jsonMapper(),
                new LambdaConcurrencyLimiter(), router, lambdaService, retries.clock, Duration.ZERO,
                LambdaExecutorService.THROTTLED_RETRY_MAX_WAIT, retries));
        CountDownLatch routed = countRoutes(router);

        byte[] payload = "{}".getBytes();
        InvokeResult result = zeroExecutor.invoke(fn, payload, InvocationType.Event);

        assertEquals(202, result.getStatusCode());
        assertTrue(routed.await(5, TimeUnit.SECONDS), "the event never reached the failure destination");
        ArgumentCaptor<InvokeResult> outcome = ArgumentCaptor.forClass(InvokeResult.class);
        verify(router).route(eq(fn), eq(payload), outcome.capture(), eq(0), eq(0), isNull());
        assertEquals(429, outcome.getValue().getStatusCode());
        assertEquals("Unhandled", outcome.getValue().getFunctionError());
        assertTrue(new String(outcome.getValue().getPayload()).contains("TooManyRequestsException"));
        assertEquals(List.of(), retries.delays);
        verify(warmPool, never()).acquire(any());
    }

    // Catches: a launch refused by Lambda's Docker budget answered as an Unhandled function error
    // instead of the throttle an SDK backs off from, or the refusal lost when the launch wraps it.
    @Test
    void syncInvocation_overTheDockerBudget_answersTooManyRequests() {
        when(warmPool.acquire(fn)).thenThrow(
                new IllegalStateException("launch failed", new DockerCapacityExceededException("lambda", 2)));

        AwsException ex = assertThrows(AwsException.class,
                () -> executor.invoke(fn, "{}".getBytes(), InvocationType.RequestResponse));

        assertEquals("TooManyRequestsException", ex.getErrorCode());
        assertEquals(429, ex.getHttpStatus());
    }

    // Catches: an event refused by Lambda's Docker budget routed as a failure, or retried at once
    // instead of backed off like a throttled one without spending an attempt.
    @Test
    void eventInvocation_overTheDockerBudget_backsOffWithoutSpendingAnAttempt() throws Exception {
        AsyncInvokeDestinationRouter router = mock(AsyncInvokeDestinationRouter.class);
        ManualRetries retries = new ManualRetries();
        LambdaExecutorService retryExecutor = manualRetryExecutor(router, eventInvokeConfig(0, 21600), retries);
        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        List<Long> enqueuedAt = failEveryAttempt(rtas, failedAttempt("req-over-budget"));
        ContainerHandle handle = warmPool.acquire(fn);
        when(warmPool.acquire(any()))
                .thenThrow(new DockerCapacityExceededException("lambda", 2))
                .thenReturn(handle);
        CountDownLatch routed = countRoutes(router);

        byte[] payload = "{}".getBytes();
        retryExecutor.invoke(fn, payload, InvocationType.Event);
        retries.runUntil(routed);

        assertEquals(List.of(1000L), retries.delays);
        assertEquals(1, enqueuedAt.size());
        verify(router).route(eq(fn), eq(payload), any(InvokeResult.class), eq(1), eq(0), isNull());
    }

    @Test
    void syncInvocation_withZeroReservedConcurrency_isThrottled() {
        fn.setReservedConcurrentExecutions(0);
        LambdaExecutorService zeroExecutor = registerExecutor(new LambdaExecutorService(warmPool, JacksonConfig.jsonMapper(),
                new LambdaConcurrencyLimiter()));

        AwsException ex = assertThrows(AwsException.class,
                () -> zeroExecutor.invoke(fn, "{}".getBytes(), InvocationType.RequestResponse));

        assertEquals("TooManyRequestsException", ex.getErrorCode());
        assertEquals(429, ex.getHttpStatus());
        verify(warmPool, never()).acquire(any());
    }

    @Test
    void eventInvocation_expiryDuringTheRetryWaitRoutesTheLastAttempt() throws Exception {
        AsyncInvokeDestinationRouter router = mock(AsyncInvokeDestinationRouter.class);
        LambdaExecutorService retryExecutor =
                retryingExecutor(router, eventInvokeConfig(2, 1), Duration.ofSeconds(10));
        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        InvokeResult failure = failedAttempt("req-expiry");
        List<Long> enqueuedAt = failEveryAttempt(rtas, failure);
        CountDownLatch routed = countRoutes(router);

        byte[] payload = "{}".getBytes();
        retryExecutor.invoke(fn, payload, InvocationType.Event);

        assertTrue(routed.await(5, TimeUnit.SECONDS),
                "the retry wait should end when the event expires, not after the full delay");
        assertEquals(1, enqueuedAt.size());
        verify(router).route(eq(fn), eq(payload), eq(failure), eq(1), eq(0), isNull());
    }

    @Test
    void eventInvocation_resetDropsAPendingRetry() {
        AsyncInvokeDestinationRouter router = mock(AsyncInvokeDestinationRouter.class);
        LambdaExecutorService retryExecutor =
                retryingExecutor(router, eventInvokeConfig(2, 21600), Duration.ofMillis(500));
        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        ContainerHandle handle = new ContainerHandle("cid-reset", "test-fn", rtas, ContainerState.WARM);
        when(warmPool.acquire(any())).thenReturn(handle);
        InvokeResult failure = failedAttempt("req-reset");
        doAnswer(invocation -> {
            retryExecutor.clear();
            PendingInvocation pendingInvocation = invocation.getArgument(0);
            pendingInvocation.getResultFuture().complete(failure);
            return pendingInvocation.getResultFuture();
        }).when(rtas).enqueue(any(PendingInvocation.class));

        retryExecutor.invoke(fn, "{}".getBytes(), InvocationType.Event);

        verify(router, after(1500).never()).route(any(), any(), any(), anyInt(), anyInt(), any());
        verify(rtas, times(1)).enqueue(any(PendingInvocation.class));
    }

    @Test
    void eventInvocation_resetDropsAPendingRetryBeforeStorageIsWiped() {
        AsyncInvokeDestinationRouter router = mock(AsyncInvokeDestinationRouter.class);
        LambdaExecutorService retryExecutor =
                retryingExecutor(router, eventInvokeConfig(2, 21600), Duration.ofMillis(500));
        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        ContainerHandle handle = new ContainerHandle("cid-before-reset", "test-fn", rtas, ContainerState.WARM);
        when(warmPool.acquire(any())).thenReturn(handle);
        InvokeResult failure = failedAttempt("req-before-reset");
        doAnswer(invocation -> {
            retryExecutor.beforeReset();
            PendingInvocation pendingInvocation = invocation.getArgument(0);
            pendingInvocation.getResultFuture().complete(failure);
            return pendingInvocation.getResultFuture();
        }).when(rtas).enqueue(any(PendingInvocation.class));

        retryExecutor.invoke(fn, "{}".getBytes(), InvocationType.Event);

        verify(router, after(1500).never()).route(any(), any(), any(), anyInt(), anyInt(), any());
        verify(rtas, times(1)).enqueue(any(PendingInvocation.class));
    }

    @Test
    void eventInvocation_dropsThePendingRetryOfADeletedFunction() {
        AsyncInvokeDestinationRouter router = mock(AsyncInvokeDestinationRouter.class);
        LambdaExecutorService retryExecutor = retryingExecutor(router, eventInvokeConfig(2, 21600), Duration.ZERO);
        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        ContainerHandle handle = new ContainerHandle("cid-deleted", "test-fn", rtas, ContainerState.WARM);
        when(warmPool.acquire(any())).thenReturn(handle);
        InvokeResult failure = failedAttempt("req-deleted");
        doAnswer(invocation -> {
            retryExecutor.dropPending(fn);
            PendingInvocation pendingInvocation = invocation.getArgument(0);
            pendingInvocation.getResultFuture().complete(failure);
            return pendingInvocation.getResultFuture();
        }).when(rtas).enqueue(any(PendingInvocation.class));

        retryExecutor.invoke(fn, "{}".getBytes(), InvocationType.Event);

        verify(router, after(1000).never()).route(any(), any(), any(), anyInt(), anyInt(), any());
        verify(rtas, times(1)).enqueue(any(PendingInvocation.class));
    }

    @Test
    void eventInvocation_dropsTheExpiringEventOfADeletedFunction() {
        AsyncInvokeDestinationRouter router = mock(AsyncInvokeDestinationRouter.class);
        LambdaExecutorService retryExecutor =
                retryingExecutor(router, eventInvokeConfig(2, 1), Duration.ofSeconds(10));
        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        ContainerHandle handle = new ContainerHandle("cid-deleted-expiry", "test-fn", rtas, ContainerState.WARM);
        when(warmPool.acquire(any())).thenReturn(handle);
        InvokeResult failure = failedAttempt("req-deleted-expiry");
        doAnswer(invocation -> {
            retryExecutor.dropPending(fn);
            PendingInvocation pendingInvocation = invocation.getArgument(0);
            pendingInvocation.getResultFuture().complete(failure);
            return pendingInvocation.getResultFuture();
        }).when(rtas).enqueue(any(PendingInvocation.class));

        retryExecutor.invoke(fn, "{}".getBytes(), InvocationType.Event);

        verify(router, after(2000).never()).route(any(), any(), any(), anyInt(), anyInt(), any());
        verify(rtas, times(1)).enqueue(any(PendingInvocation.class));
    }

    @Test
    void eventInvocation_ofAFunctionDeletedAfterItWasResolved_isDroppedWithoutAnAttempt() {
        AsyncInvokeDestinationRouter router = mock(AsyncInvokeDestinationRouter.class);
        LambdaService lambdaService = eventInvokeConfig(2, 21600);
        LambdaExecutorService retryExecutor = retryingExecutor(router, lambdaService, Duration.ZERO);
        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        failEveryAttempt(rtas, failedAttempt("req-deleted-before-invoke"));
        // DeleteFunction ran between the caller resolving fn and this invoke: the function has left
        // the store and its deletion count has already moved.
        when(lambdaService.isLive(fn)).thenReturn(false);
        retryExecutor.dropPending(fn);

        InvokeResult result = retryExecutor.invoke(fn, "{}".getBytes(), InvocationType.Event);

        assertEquals(202, result.getStatusCode());
        verify(warmPool, never()).acquire(any());
        verify(router, never()).route(any(), any(), any(), anyInt(), anyInt(), any());
        verify(concurrencyLimiter, never()).acquire(any());
    }

    @Test
    void exceptionDuringInvocation_destroysHandle_doesNotRelease() {
        RuntimeApiServer rtas = mock(RuntimeApiServer.class);
        ContainerHandle handle = new ContainerHandle("cid-exc", "test-fn", rtas, ContainerState.WARM);

        when(warmPool.acquire(any())).thenReturn(handle);
        doAnswer(inv -> {
            PendingInvocation pi = inv.getArgument(0);
            pi.getResultFuture().completeExceptionally(new RuntimeException("runtime crash"));
            return pi.getResultFuture();
        }).when(rtas).enqueue(any(PendingInvocation.class));

        InvokeResult result = executor.invoke(fn, "{}".getBytes(), InvocationType.RequestResponse);

        verify(warmPool).destroyHandle(handle);
        verify(warmPool, never()).release(handle);
        assertEquals(200, result.getStatusCode());
        assertEquals("Unhandled", result.getFunctionError());
        assertTrue(new String(result.getPayload()).contains("InvocationError"));
    }

    private LambdaExecutorService retryingExecutor(AsyncInvokeDestinationRouter router, LambdaService lambdaService,
                                                   Duration asyncRetryDelay) {
        LambdaExecutorService retryExecutor = registerExecutor(new LambdaExecutorService(warmPool, JacksonConfig.jsonMapper(),
                concurrencyLimiter, router, lambdaService, Clock.systemUTC(), asyncRetryDelay));
        return retryExecutor;
    }

    private LambdaExecutorService manualRetryExecutor(AsyncInvokeDestinationRouter router, LambdaService lambdaService,
                                                      ManualRetries retries) {
        return manualRetryExecutor(router, lambdaService, retries, LambdaExecutorService.THROTTLED_RETRY_MAX_WAIT);
    }

    private LambdaExecutorService manualRetryExecutor(AsyncInvokeDestinationRouter router, LambdaService lambdaService,
                                                      ManualRetries retries, Duration throttledRetryMaxWait) {
        return registerExecutor(new LambdaExecutorService(warmPool, JacksonConfig.jsonMapper(), concurrencyLimiter, router,
                lambdaService, retries.clock, Duration.ZERO, throttledRetryMaxWait, retries));
    }

    private LambdaService eventInvokeConfig(int maximumRetryAttempts, int maximumEventAgeInSeconds) {
        FunctionEventInvokeConfig config = new FunctionEventInvokeConfig();
        config.setMaximumRetryAttempts(maximumRetryAttempts);
        config.setMaximumEventAgeInSeconds(maximumEventAgeInSeconds);
        LambdaService lambdaService = mock(LambdaService.class);
        when(lambdaService.findEventInvokeConfig(fn, null)).thenReturn(Optional.of(config));
        when(lambdaService.isLive(fn)).thenReturn(true);
        return lambdaService;
    }

    private static InvokeResult failedAttempt(String requestId) {
        return new InvokeResult(200, "Unhandled", "{\"errorMessage\":\"fails\"}".getBytes(), null, requestId);
    }

    /** Makes every attempt fail with {@code failure}; the list records when each one reached the runtime. */
    private List<Long> failEveryAttempt(RuntimeApiServer rtas, InvokeResult failure) {
        ContainerHandle handle = new ContainerHandle("cid-failing", "test-fn", rtas, ContainerState.WARM);
        when(warmPool.acquire(any())).thenReturn(handle);
        List<Long> enqueuedAt = new CopyOnWriteArrayList<>();
        doAnswer(invocation -> {
            enqueuedAt.add(System.nanoTime());
            PendingInvocation pendingInvocation = invocation.getArgument(0);
            pendingInvocation.getResultFuture().complete(failure);
            return pendingInvocation.getResultFuture();
        }).when(rtas).enqueue(any(PendingInvocation.class));
        return enqueuedAt;
    }

    /**
     * Queues each retry the executor schedules instead of starting a timer, recording its delay; running a
     * queued retry first moves the clock on by that delay, so a whole sequence of waits plays out at once.
     */
    private static final class ManualRetries implements DelayedTaskScheduler {
        private final ManualClock clock = new ManualClock(Instant.parse("2026-01-01T00:00:00Z"));
        private final List<Long> delays = new CopyOnWriteArrayList<>();
        private final BlockingQueue<Runnable> due = new LinkedBlockingQueue<>();

        @Override
        public void schedule(Runnable task, long delayMs) {
            delays.add(delayMs);
            due.add(() -> {
                clock.advance(Duration.ofMillis(delayMs));
                task.run();
            });
        }

        void runUntil(CountDownLatch routed) throws InterruptedException {
            while (routed.getCount() > 0) {
                Runnable next = due.poll(5, TimeUnit.SECONDS);
                assertNotNull(next, "the event was neither routed nor scheduled again");
                next.run();
            }
        }
    }

    private void assertInvokeRoutesUnknownError(LambdaExecutorService retryExecutor, AsyncInvokeDestinationRouter router,
                                                ManualRetries retries, CountDownLatch routed) throws InterruptedException {
        byte[] payload = "{}".getBytes();
        InvokeResult result = retryExecutor.invoke(fn, payload, InvocationType.Event);

        assertEquals(202, result.getStatusCode());
        assertTrue(routed.await(5, TimeUnit.SECONDS), "the event was lost");
        ArgumentCaptor<InvokeResult> outcome = ArgumentCaptor.forClass(InvokeResult.class);
        verify(router).route(eq(fn), eq(payload), outcome.capture(), eq(1), eq(0), isNull());
        assertEquals(500, outcome.getValue().getStatusCode());
        assertTrue(new String(outcome.getValue().getPayload()).contains("Lambda.UnknownError"));
        assertEquals(List.of(), retries.delays);
    }

    private static CountDownLatch countRoutes(AsyncInvokeDestinationRouter router) {
        CountDownLatch routed = new CountDownLatch(1);
        doAnswer(invocation -> {
            routed.countDown();
            return null;
        }).when(router).route(any(), any(), any(), anyInt(), anyInt(), any());
        return routed;
    }
}
