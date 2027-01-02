package io.floci.aws.services.lambda.model;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public class PendingInvocation {

    private final String requestId;
    private final byte[] payload;
    private final long timeoutMs;
    private volatile long deadlineMs;
    private final String functionArn;
    private final CompletableFuture<InvokeResult> resultFuture;
    private final CompletableFuture<Void> dispatchedFuture = new CompletableFuture<>();
    private volatile CompletableFuture<Void> environmentFree = CompletableFuture.completedFuture(null);
    private volatile String clientContext;
    private volatile String traceId;
    private volatile ResponseStreamListener responseStreamListener;

    public PendingInvocation(String requestId, byte[] payload, long deadlineMs,
                              String functionArn, CompletableFuture<InvokeResult> resultFuture) {
        this.requestId = requestId;
        this.payload = payload;
        this.deadlineMs = deadlineMs;
        this.timeoutMs = Math.max(0, deadlineMs - System.currentTimeMillis());
        this.functionArn = functionArn;
        this.resultFuture = resultFuture;
    }

    public void prepareForDispatch() {
        deadlineMs = System.currentTimeMillis() + timeoutMs;
    }

    public void markDispatched() {
        resultFuture.orTimeout(Math.max(0, deadlineMs - System.currentTimeMillis()), TimeUnit.MILLISECONDS);
        dispatchedFuture.complete(null);
    }

    /**
     * Keeps the execution environment busy after the result is out, until {@link #releaseEnvironment()}.
     * Called before the runtime gets the invocation, so whoever reads the result also sees the hold.
     */
    public void holdEnvironment() {
        environmentFree = new CompletableFuture<>();
    }

    /**
     * Ends the hold, as timed out when the deadline has passed, even if nobody awaited it until now.
     * Dependents must be asynchronous: this runs under the runtime API server's lock.
     */
    public void releaseEnvironment() {
        if (System.currentTimeMillis() < deadlineMs) {
            environmentFree.complete(null);
        } else {
            environmentFree.completeExceptionally(new TimeoutException("The deadline passed before the extensions "
                    + "were done"));
        }
    }

    /**
     * Completes when the environment can take another invocation: already done unless extensions hold it, and
     * exceptionally at the invocation's deadline, since the function timeout covers their work too.
     * Meaningful once the result is out.
     */
    public CompletableFuture<Void> awaitEnvironmentFree() {
        CompletableFuture<Void> free = environmentFree;
        return free.isDone() ? free
                : free.orTimeout(Math.max(0, deadlineMs - System.currentTimeMillis()), TimeUnit.MILLISECONDS);
    }

    /** Whether the deadline passed before the runtime answered or before the extensions were done. */
    public boolean isTimedOut() {
        return resultFuture.isCompletedExceptionally() || environmentFree.isCompletedExceptionally();
    }

    public String getRequestId() { return requestId; }
    public byte[] getPayload() { return payload; }
    public long getDeadlineMs() { return deadlineMs; }
    public String getFunctionArn() { return functionArn; }
    public String getClientContext() { return clientContext; }
    public void setClientContext(String clientContext) { this.clientContext = clientContext; }
    public String getTraceId() { return traceId; }
    public void setTraceId(String traceId) { this.traceId = traceId; }
    public ResponseStreamListener getResponseStreamListener() { return responseStreamListener; }
    public void setResponseStreamListener(ResponseStreamListener listener) { this.responseStreamListener = listener; }
    public CompletableFuture<InvokeResult> getResultFuture() { return resultFuture; }
    public CompletableFuture<Void> getDispatchedFuture() { return dispatchedFuture; }
}
