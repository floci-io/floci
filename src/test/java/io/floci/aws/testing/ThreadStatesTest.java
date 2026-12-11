package io.floci.aws.testing;

import org.awaitility.core.TerminalFailureException;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.EnumSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ThreadStatesTest {

    @Test
    void awaitBlockedBehindRequiresTheExpectedMonitorOwner() throws Exception {
        Object monitor = new Object();
        FutureTask<Boolean> task = new FutureTask<>(() -> {
            synchronized (monitor) {
                return true;
            }
        });
        Thread worker = Thread.ofPlatform().name("monitor-waiter").unstarted(task);
        synchronized (monitor) {
            worker.start();
            ThreadStates.awaitBlockedBehind(() -> worker, Thread.currentThread(), task, Duration.ofSeconds(5));
            assertFalse(ThreadStates.isBlockedBehind(worker, worker));
        }
        assertTrue(task.get(5, TimeUnit.SECONDS));
    }

    @Test
    void awaitBlockedBehindReportsTheWorkerFailure() {
        IllegalStateException cause = new IllegalStateException("worker failed");
        CompletableFuture<Void> task = CompletableFuture.failedFuture(cause);

        TerminalFailureException failure = assertThrows(TerminalFailureException.class,
                () -> ThreadStates.awaitBlockedBehind(() -> null, Thread.currentThread(), task,
                        Duration.ofSeconds(5)));
        assertSame(cause, failure.getCause());
    }

    @Test
    void awaitBlockedBehindReportsEarlyCompletion() {
        assertEarlyExitWithoutWorkerFailure(CompletableFuture.completedFuture(null));
    }

    @Test
    void awaitBlockedBehindReportsEarlyCancellation() {
        CompletableFuture<Void> task = new CompletableFuture<>();
        assertTrue(task.cancel(false));
        assertEarlyExitWithoutWorkerFailure(task);
    }

    private static void assertEarlyExitWithoutWorkerFailure(CompletableFuture<Void> task) {
        Thread owner = Thread.currentThread();
        TerminalFailureException failure = assertThrows(TerminalFailureException.class,
                () -> ThreadStates.awaitBlockedBehind(() -> null, owner, task, Duration.ofSeconds(5)));
        assertEquals("worker finished before blocking behind " + owner.getName(), failure.getMessage());
        assertNull(failure.getCause());
    }

    @Test
    void awaitBlockedOrDoneGivesUpAfterFiveSecondsWhenFutureWorkerNeverStarts() throws Exception {
        TestTime time = TestTime.create();
        FutureTask<Void> task = new FutureTask<>(() -> null);
        try {
            ThreadStates.awaitBlockedOrDone(new AtomicReference<>(), task, time::nanoTime,
                    millis -> time.sleepAdvancing(Duration.ofMillis(millis)));

            assertFalse(task.isDone());
            assertEquals(TestTime.DEFAULT_START.plusSeconds(5), time.now(),
                    "the wait gives up exactly when its five seconds are over");
        } finally {
            task.cancel(false);
        }
    }

    @Test
    void awaitStateReturnsTheStateTheThreadReached() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        Thread waiter = Thread.ofPlatform().start(() -> {
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        try {
            assertEquals(Thread.State.WAITING, ThreadStates.awaitParkedOrDone(waiter));
        } finally {
            release.countDown();
            waiter.join(TimeUnit.SECONDS.toMillis(10));
        }
        assertEquals(Thread.State.TERMINATED, ThreadStates.awaitParkedOrDone(waiter));
    }

    @Test
    void awaitStateFailsNamingTheThreadWhenItNeverGetsThere() {
        Thread unstarted = new Thread(() -> { });

        AssertionError failure = assertThrows(AssertionError.class, () -> ThreadStates.awaitState(
                unstarted, EnumSet.of(Thread.State.WAITING), Duration.ofMillis(20), "the worker"));

        assertTrue(failure.getMessage().startsWith("the worker never reached [WAITING], it was NEW"),
                failure.getMessage());
    }

    @Test
    void monitorTimeoutReportsTheOperationWorkerAndLastState() {
        Thread worker = Thread.ofPlatform().name("replica-writer").unstarted(() -> {});

        AssertionError failure = assertThrows(AssertionError.class, () ->
                ThreadStates.assertMonitorBlocked(worker, Duration.ZERO, "DeleteSecret must wait"));

        assertTrue(failure.getMessage().contains("DeleteSecret must wait (replica-writer)"), failure.getMessage());
        assertTrue(failure.getMessage().contains("it was NEW"), failure.getMessage());
    }

    @Test
    void aWorkerThatFinishedDidNotBlockOnTheMonitor() throws InterruptedException {
        Thread worker = Thread.ofPlatform().name("replica-writer").start(() -> {});
        worker.join();

        AssertionError failure = assertThrows(AssertionError.class, () ->
                ThreadStates.assertMonitorBlocked(worker, Duration.ZERO, "DeleteSecret must wait"));

        assertTrue(failure.getMessage().contains("DeleteSecret must wait (replica-writer)"), failure.getMessage());
        assertTrue(failure.getMessage().contains("TERMINATED"), failure.getMessage());
    }

    @Test
    void monitorWaitPropagatesInterruption() {
        Thread worker = Thread.ofPlatform().unstarted(() -> {});
        try {
            Thread.currentThread().interrupt();
            assertThrows(InterruptedException.class, () ->
                    ThreadStates.assertMonitorBlocked(worker, Duration.ofSeconds(1), "DeleteSecret must wait"));
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void awaitStatePreservesInterruptionAndReportsTheCause() {
        Thread worker = Thread.ofPlatform().unstarted(() -> {});
        try {
            Thread.currentThread().interrupt();
            AssertionError failure = assertThrows(AssertionError.class, () -> ThreadStates.awaitState(
                    worker, EnumSet.of(Thread.State.BLOCKED), Duration.ofSeconds(1), "the writer"));
            assertTrue(failure.getCause() instanceof InterruptedException);
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }
}
