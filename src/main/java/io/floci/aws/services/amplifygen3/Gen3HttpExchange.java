package io.floci.aws.services.amplifygen3;

import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Limits the time of a whole exchange. The client has a limit for each wait only, and none for looking up the host. */
final class Gen3HttpExchange {

    private Gen3HttpExchange() {
    }

    /**
     * @param exchange sends {@code request} and reads its answer
     * @throws SocketTimeoutException when that takes longer than {@code timeout}
     * @throws InterruptedIOException when the calling thread is interrupted, which it stays
     */
    static <T> T within(Duration timeout, HttpUriRequestBase request, Callable<T> exchange) throws IOException {
        FutureTask<T> task = new FutureTask<>(exchange);
        Thread.ofVirtual().start(task);
        try {
            return task.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            request.cancel();
            throw new SocketTimeoutException("no answer within " + timeout.toMillis() + " ms");
        } catch (InterruptedException e) {
            request.cancel();
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("interrupted");
        } catch (ExecutionException e) {
            if (e.getCause() instanceof IOException failure) {
                throw failure;
            }
            if (e.getCause() instanceof RuntimeException failure) {
                throw failure;
            }
            throw new IllegalStateException(e.getCause());
        }
    }
}
