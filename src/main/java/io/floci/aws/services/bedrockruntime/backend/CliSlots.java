package io.floci.aws.services.bedrockruntime.backend;

import io.floci.aws.core.common.AwsException;

import java.util.ArrayDeque;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/**
 * Limits how many cli commands run at once. Requests wait in arrival order; a waiting request
 * leaves the queue when its deadline passes or its caller disconnects, without starting a command.
 * A slot is released only once the command it was given to has exited.
 */
final class CliSlots {

    private static final long POLL_MILLIS = 100;

    private final int max;
    private final LongSupplier nanoTime;
    private final ArrayDeque<Object> waiting = new ArrayDeque<>();
    private int running;

    /** {@code nanoTime} is the clock request deadlines are read against. */
    CliSlots(int max, LongSupplier nanoTime) {
        if (max <= 0) {
            throw new IllegalArgumentException("max must be positive");
        }
        this.max = max;
        this.nanoTime = nanoTime;
    }

    /**
     * Waits for a free slot, first come first served.
     *
     * @throws AwsException ModelTimeoutException when the deadline passes first
     * @throws CliProcess.CallerGoneException when {@code cancelled} turns true first
     */
    synchronized void acquire(long deadlineNanos, BooleanSupplier cancelled) {
        Object ticket = new Object();
        waiting.addLast(ticket);
        try {
            // Checked on every pass, including the first: a request whose caller left or whose
            // deadline passed must not take a slot, even one that is free right now.
            while (true) {
                if (cancelled.getAsBoolean()) {
                    throw new CliProcess.CallerGoneException();
                }
                long remaining = deadlineNanos - nanoTime.getAsLong();
                if (remaining <= 0) {
                    throw new AwsException("ModelTimeoutException",
                            "The cli command timed out waiting for one of the " + max + " running commands to finish.",
                            408);
                }
                if (waiting.peekFirst() == ticket && running < max) {
                    break;
                }
                wait(Math.max(1, Math.min(TimeUnit.NANOSECONDS.toMillis(remaining) + 1, POLL_MILLIS)));
            }
            waiting.removeFirst();
            running++;
            // The next request is now at the head and may fit in a slot that is still free.
            notifyAll();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CliProcess.CallerGoneException();
        } finally {
            // A ticket that leaves the queue early may have been the head another request waits behind.
            if (waiting.remove(ticket)) {
                notifyAll();
            }
        }
    }

    synchronized void release() {
        running--;
        notifyAll();
    }

    synchronized int running() {
        return running;
    }

    synchronized int waiting() {
        return waiting.size();
    }
}
