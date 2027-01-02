package io.floci.aws.core.common.concurrent;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** A bounded wait on a condition guarded by a monitor. */
public final class MonitorWait {
    private MonitorWait() {
    }

    /**
     * Waits for the condition to become true and returns false on timeout. Callers hold the monitor and
     * notify it when they change the condition. Interruption belongs to the caller.
     */
    public static boolean until(Object monitor, BooleanSupplier condition, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!condition.getAsBoolean()) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                return false;
            }
            TimeUnit.NANOSECONDS.timedWait(monitor, remaining);
        }
        return true;
    }
}
