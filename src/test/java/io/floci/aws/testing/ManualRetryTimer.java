package io.floci.aws.testing;

import io.floci.aws.core.common.docker.RetryTimer;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;

/** A {@link RetryTimer} whose tasks run only when the test says. */
public final class ManualRetryTimer implements RetryTimer {
    private final List<Duration> delays = new ArrayList<>();
    private final List<Runnable> tasks = new ArrayList<>();
    private final List<Boolean> cancelled = new ArrayList<>();

    @Override
    public synchronized Runnable schedule(Duration delay, Runnable task) {
        int index = tasks.size();
        delays.add(delay);
        tasks.add(task);
        cancelled.add(false);
        return () -> {
            synchronized (this) {
                cancelled.set(index, true);
            }
        };
    }

    /** Runs the latest task, as its timer firing would. */
    public void fire() {
        Runnable task;
        synchronized (this) {
            assertFalse(cancelled.get(tasks.size() - 1), "the retry was cancelled");
            task = tasks.get(tasks.size() - 1);
        }
        task.run();
    }

    public synchronized List<Duration> delays() {
        return List.copyOf(delays);
    }

    public synchronized boolean latestCancelled() {
        return cancelled.get(cancelled.size() - 1);
    }
}
