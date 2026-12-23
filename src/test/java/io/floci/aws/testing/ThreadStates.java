package io.floci.aws.testing;

import org.awaitility.core.TerminalFailureException;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/** Waiting for a thread to reach a lock, for tests that force two requests to overlap. */
public final class ThreadStates {

    /** Every state a thread is in once it has stopped running: parked in any way, or ended. */
    public static final Set<Thread.State> PARKED_OR_DONE = Collections.unmodifiableSet(EnumSet.of(
            Thread.State.BLOCKED, Thread.State.WAITING, Thread.State.TIMED_WAITING, Thread.State.TERMINATED));

    private static final Set<Thread.State> BLOCKED_OR_TERMINATED = Set.of(Thread.State.BLOCKED, Thread.State.TERMINATED);

    private ThreadStates() {}

    /**
     * Returns once {@code thread} is blocked entering a monitor or parked on a lock, or {@code task} has
     * finished, whichever comes first. Code that serializes correctly leaves the second request blocked
     * behind the first; code that does not lets it run to the end, which the caller's assertions
     * then catch. Polls every 5 ms and gives up after five seconds rather than hang a broken test.
     */
    public static void awaitBlockedOrDone(AtomicReference<Thread> thread, Future<?> task)
            throws InterruptedException {
        awaitBlockedOrDone(thread, task, System::nanoTime, Thread::sleep);
    }

    /** The {@link Future} overload with its timeout and poll pause read from the caller's time source. */
    static void awaitBlockedOrDone(AtomicReference<Thread> thread, Future<?> task, LongSupplier nanoTime,
                                   Pause pause) throws InterruptedException {
        awaitBlockedOrDone(thread::get, task::isDone, 5, nanoTime, pause);
    }

    /** The pause between two looks at the thread: {@link Thread#sleep(long)} outside this helper's own test. */
    @FunctionalInterface
    interface Pause {
        void millis(long millis) throws InterruptedException;
    }

    /**
     * Returns once {@code thread} is blocked entering a monitor, parked on a lock, or is no longer alive.
     * Same wait as the {@link Future} overload, for a test that owns the {@link Thread} directly; gives up
     * after ten seconds and fails, since a thread still running unblocked by then is not overlapping the
     * way the test needs.
     */
    public static void awaitBlockedOrDone(Thread thread) throws InterruptedException {
        assertTrue(awaitBlockedOrDone(() -> thread, () -> !thread.isAlive(), 10, System::nanoTime, Thread::sleep),
                "worker blocked or finished before timeout");
    }

    private static boolean awaitBlockedOrDone(Supplier<Thread> thread, BooleanSupplier done, long timeoutSeconds,
                                              LongSupplier nanoTime, Pause pause) throws InterruptedException {
        long deadline = nanoTime.getAsLong() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        while (nanoTime.getAsLong() < deadline && !done.getAsBoolean()) {
            if (isBlocked(thread.get())) {
                return true;
            }
            pause.millis(5);
        }
        return done.getAsBoolean() || isBlocked(thread.get());
    }

    private static boolean isBlocked(Thread thread) {
        if (thread == null) {
            return false;
        }
        Thread.State state = thread.getState();
        return state == Thread.State.BLOCKED || state == Thread.State.WAITING;
    }

    /**
     * Waits until {@code thread} is parked in any way (blocked on a monitor, waiting or timed
     * waiting) or has ended, and returns the state it reached. Fails after ten seconds.
     */
    public static Thread.State awaitParkedOrDone(Thread thread) {
        return awaitState(thread, PARKED_OR_DONE, Duration.ofSeconds(10), "the thread");
    }

    /** Returns the observed state so a caller can distinguish monitor contention from a worker that exited. */
    public static Thread.State awaitBlockedOrTerminated(Thread thread, Duration timeout, String what) {
        return awaitState(thread, BLOCKED_OR_TERMINATED, timeout, what);
    }

    /** Fails if the worker exits or times out before blocking. An interrupted wait propagates to the caller. */
    public static void assertMonitorBlocked(Thread worker, Duration timeout, String reason) throws InterruptedException {
        String context = reason + " (" + worker.getName() + ")";
        Thread.State observed = awaitStateInterruptibly(worker, BLOCKED_OR_TERMINATED, timeout, context);
        assertEquals(Thread.State.BLOCKED, observed, context);
    }

    /** Waits for a worker to block entering a monitor in the given method. Keep the monitor held until this returns. */
    public static void awaitBlockedIn(Thread worker, Class<?> declaringClass, String method, Duration timeout) {
        String location = declaringClass.getName() + "." + method;
        await(worker.getName() + " blocked in " + location)
                .pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10)).atMost(timeout)
                .failFast("worker finished before blocking in " + location, () -> !worker.isAlive())
                .until(() -> {
                    if (worker.getState() != Thread.State.BLOCKED) {
                        return false;
                    }
                    StackTraceElement[] stack = worker.getStackTrace();
                    return stack.length > 0 && stack[0].getClassName().equals(declaringClass.getName())
                            && stack[0].getMethodName().equals(method);
                });
    }

    /**
     * Waits for a worker to wait (parked, as on a future) with {@code declaringClass.method} on its stack. Keep what it
     * waits on held until this returns.
     */
    public static void awaitWaitingIn(Thread worker, Class<?> declaringClass, String method, Duration timeout) {
        String location = declaringClass.getName() + "." + method;
        await(worker.getName() + " waiting in " + location)
                .pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10)).atMost(timeout)
                .failFast("worker finished before waiting in " + location, () -> !worker.isAlive())
                .until(() -> EnumSet.of(Thread.State.WAITING, Thread.State.TIMED_WAITING).contains(worker.getState())
                        && Arrays.stream(worker.getStackTrace()).anyMatch(frame -> frame.getClassName()
                        .equals(declaringClass.getName()) && frame.getMethodName().equals(method)));
    }

    /** Waits for a worker to block on a monitor held by the owner. The owner must keep the monitor held. */
    public static void awaitBlockedBehind(Supplier<Thread> waiter, Thread owner, Future<?> task, Duration timeout) {
        String ownerName = owner.getName();
        String earlyExit = "worker finished before blocking behind " + ownerName;
        await("worker blocked behind " + ownerName)
                .pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10)).atMost(timeout)
                .failFast(earlyExit, () -> switch (task.state()) {
                    case RUNNING -> false;
                    case SUCCESS, CANCELLED -> true;
                    case FAILED -> throw new TerminalFailureException(earlyExit, task.exceptionNow());
                })
                .until(() -> isBlockedBehind(waiter.get(), owner));
    }

    static boolean isBlockedBehind(Thread worker, Thread owner) {
        if (worker == null) {
            return false;
        }
        ThreadInfo info = ManagementFactory.getThreadMXBean().getThreadInfo(worker.threadId());
        return info != null && info.getThreadState() == Thread.State.BLOCKED
                && info.getLockOwnerId() == owner.threadId();
    }

    /**
     * Waits until {@code thread} is in one of {@code states} and returns the one it reached, checking
     * every millisecond. Fails naming {@code what} and the state it was left in once {@code timeout}
     * passes, so a thread that never gets there fails the test instead of hanging it.
     */
    public static Thread.State awaitState(Thread thread, Set<Thread.State> states, Duration timeout, String what) {
        try {
            return awaitStateInterruptibly(thread, states, timeout, what);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return fail("Interrupted while waiting for " + what, interrupted);
        }
    }

    private static Thread.State awaitStateInterruptibly(Thread thread, Set<Thread.State> states, Duration timeout,
                                                       String what) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        Thread.State state = thread.getState();
        while (!states.contains(state)) {
            if (System.nanoTime() - deadline > 0) {
                fail(what + " never reached " + states + ", it was " + state);
            }
            Thread.sleep(1);
            state = thread.getState();
        }
        return state;
    }
}
