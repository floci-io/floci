package io.floci.aws.services.stepfunctions;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.IntConsumer;
import java.util.function.IntFunction;

/** Runs Map iterations with a bounded in-flight window while preserving input order. */
final class MapIterationScheduler {

    private MapIterationScheduler() {
    }

    /** How many iterations may run at once, which can change while they do. */
    interface Concurrency {

        /** Asked before the first iteration, after each one and after each change; may end the run by throwing. */
        int limit();

        /** Sets what to run after a change of the limit, so a higher one takes effect before an iteration ends. */
        default void onChange(Runnable action) {
        }
    }

    /**
     * @param deadlineNanos a {@link System#nanoTime()} reading the iterations must all finish
     *                      before, or {@link Long#MAX_VALUE} for no deadline. Reaching it throws
     *                      {@link TimeoutException}, leaving the caller to say what the expiry
     *                      means for the state it belongs to.
     */
    static <T> List<T> execute(int itemCount, int maxConcurrency,
                               IntFunction<Callable<T>> taskFactory, long deadlineNanos)
            throws Exception {
        if (maxConcurrency < 1) {
            throw new IllegalArgumentException("maxConcurrency must be at least 1");
        }
        return execute(itemCount, () -> maxConcurrency, taskFactory, deadlineNanos, index -> { });
    }

    /**
     * @param cutting called with the index of every iteration still in flight when another one
     *                fails, in start order and before any of them is cancelled, so the caller can
     *                read the state each is in while it is still running. Not called when the
     *                deadline or {@code concurrency} ends the run.
     */
    static <T> List<T> execute(int itemCount, Concurrency concurrency,
                               IntFunction<Callable<T>> taskFactory, long deadlineNanos,
                               IntConsumer cutting)
            throws Exception {
        if (itemCount < 0) {
            throw new IllegalArgumentException("itemCount must not be negative");
        }
        if (itemCount == 0) {
            return List.of();
        }
        if (System.nanoTime() >= deadlineNanos) {
            throw new TimeoutException();
        }

        List<T> results = new ArrayList<>(Collections.nCopies(itemCount, null));
        ExecutorService executor = Executors.newThreadPerTaskExecutor(
                Thread.ofVirtual().name("sfn-map-", 0).factory());
        BlockingQueue<Future<IndexedResult<T>>> completed = new LinkedBlockingQueue<>();
        CompletionService<IndexedResult<T>> completions = new ExecutorCompletionService<>(executor, completed);
        // Queued as a completion that carries no result, which ends the wait below.
        concurrency.onChange(() -> completed.add(CompletableFuture.completedFuture(null)));
        Map<Future<IndexedResult<T>>, Integer> inFlight = new LinkedHashMap<>();
        int nextIndex = 0;
        int completedCount = 0;

        try {
            while (completedCount < itemCount) {
                int limit = concurrency.limit();
                while (nextIndex < itemCount && inFlight.size() < limit) {
                    inFlight.put(submit(completions, taskFactory, nextIndex), nextIndex);
                    nextIndex++;
                }
                Future<IndexedResult<T>> future =
                        completions.poll(deadlineNanos - System.nanoTime(), TimeUnit.NANOSECONDS);
                if (future == null) {
                    cancel(inFlight.keySet());
                    throw new TimeoutException();
                }
                inFlight.remove(future);
                IndexedResult<T> result = future.get();
                if (result != null) {
                    results.set(result.index(), result.value());
                    completedCount++;
                }
            }
            return results;
        } catch (ExecutionException e) {
            inFlight.values().forEach(cutting::accept);
            cancel(inFlight.keySet());
            Throwable cause = e.getCause();
            if (cause instanceof Exception exception) {
                throw exception;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new RuntimeException(cause);
        } catch (InterruptedException e) {
            cancel(inFlight.keySet());
            Thread.currentThread().interrupt();
            throw e;
        } finally {
            cancel(inFlight.keySet());
            executor.shutdownNow();
        }
    }

    private static <T> Future<IndexedResult<T>> submit(
            CompletionService<IndexedResult<T>> completions,
            IntFunction<Callable<T>> taskFactory, int index) {
        return completions.submit(() -> new IndexedResult<>(index, taskFactory.apply(index).call()));
    }

    private static void cancel(Collection<? extends Future<?>> futures) {
        futures.forEach(future -> future.cancel(true));
    }

    private record IndexedResult<T>(int index, T value) {
    }
}
