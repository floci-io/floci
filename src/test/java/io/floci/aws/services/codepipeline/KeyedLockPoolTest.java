package io.floci.aws.services.codepipeline;

import io.floci.aws.testing.ThreadStates;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class KeyedLockPoolTest {

    @Test
    void serializesSameKeyAndReleasesTheEntry() throws Exception {
        KeyedLockPool locks = new KeyedLockPool();
        int waitingCallers = 19;
        AtomicInteger active = new AtomicInteger();
        AtomicInteger maxActive = new AtomicInteger();
        Runnable countActive = () -> {
            int current = active.incrementAndGet();
            maxActive.accumulateAndGet(current, Math::max);
            active.decrementAndGet();
        };
        List<Caller> callers = new ArrayList<>();
        ExecutorService executor = Executors.newFixedThreadPool(waitingCallers);
        try {
            locks.withLock("pipeline", () -> {
                Thread owner = Thread.currentThread();
                for (int i = 0; i < waitingCallers; i++) {
                    callers.add(startCaller(executor, locks, countActive));
                }
                for (Caller caller : callers) {
                    ThreadStates.awaitBlockedBehind(caller.thread()::get, owner, caller.task(), Duration.ofSeconds(5));
                }
            });

            for (Caller caller : callers) {
                caller.task().get(5, TimeUnit.SECONDS);
            }
            assertEquals(1, maxActive.get());
            assertEquals(0, locks.size());
        } finally {
            executor.shutdownNow();
        }
    }

    private static Caller startCaller(ExecutorService executor, KeyedLockPool locks, Runnable action) {
        AtomicReference<Thread> thread = new AtomicReference<>();
        Future<?> task = executor.submit(() -> {
            thread.set(Thread.currentThread());
            locks.withLock("pipeline", action);
        });
        return new Caller(thread, task);
    }

    private record Caller(AtomicReference<Thread> thread, Future<?> task) {}

    @Test
    void releasesEntriesWhenActionsFail() {
        KeyedLockPool locks = new KeyedLockPool();

        assertThrows(IllegalStateException.class, () -> locks.withLock("pipeline", () -> {
            throw new IllegalStateException("boom");
        }));

        assertEquals(0, locks.size());
    }

    @Test
    void releasesEntriesForDistinctKeys() {
        KeyedLockPool locks = new KeyedLockPool();

        for (int i = 0; i < 1_000; i++) {
            locks.withLock("pipeline-" + i, () -> {});
        }

        assertEquals(0, locks.size());
    }
}
