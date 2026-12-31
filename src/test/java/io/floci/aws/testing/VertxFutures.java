package io.floci.aws.testing;

import io.vertx.core.Future;

import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Waits on the test's thread for a Vert.x {@link Future}. A future that failed throws an
 * {@link ExecutionException} with the failure as its cause, and one still pending when the wait ends a
 * {@link TimeoutException}.
 */
public final class VertxFutures {

    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(10);

    private VertxFutures() {
    }

    /** Waits ten seconds. */
    public static <T> T await(Future<T> future) throws InterruptedException, ExecutionException, TimeoutException {
        return await(future, DEFAULT_TIMEOUT);
    }

    public static <T> T await(Future<T> future, Duration timeout)
            throws InterruptedException, ExecutionException, TimeoutException {
        return future.toCompletionStage().toCompletableFuture().get(timeout.toNanos(), TimeUnit.NANOSECONDS);
    }
}
