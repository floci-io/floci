package io.floci.aws.core.common.docker;

import java.time.Duration;

/** Runs a task once after a delay; the {@link Runnable} it returns cancels the task if it has not run. */
@FunctionalInterface
public interface RetryTimer {
    Runnable schedule(Duration delay, Runnable task);
}
