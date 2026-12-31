package io.floci.aws.services.lambda.runtime;

import io.floci.aws.services.lambda.model.PendingInvocation;
import io.floci.aws.services.lambda.model.RegisteredExtension;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.HashSet;
import java.util.Set;

/**
 * The Invoke phase of one invocation in an environment that has extensions.
 *
 * <p>It passes three moments, which AWS keeps apart. The caller has its response once the runtime sends it. The
 * runtime is done when it then asks for its next invocation, which {@code platform.runtimeDone} reports. The phase
 * is over when every extension subscribed to INVOKE has asked for its next event too, which
 * {@code platform.report} reports. Extensions wait for {@code platform.runtimeDone} before they finish, so it never
 * waits for them.
 *
 * <p>Not thread-safe: guarded by the runtime API server's lock.
 *
 * @see <a href="https://docs.aws.amazon.com/lambda/latest/dg/runtimes-extensions-api.html#runtimes-extensions-api-lifecycle">
 *      Lambda execution environment lifecycle</a>
 */
final class InvokePhase {

    static final String SUCCESS = "success";
    static final String ERROR = "error";
    static final String FAILURE = "failure";
    static final String TIMEOUT = "timeout";

    private static final double NANOS_PER_MILLI = 1_000_000.0;

    private final PendingInvocation invocation;
    private final int memorySizeMb;
    private final Double initDurationMs;
    private final Instant startedAt = Instant.now();
    private final Set<RegisteredExtension> workingExtensions = new HashSet<>();
    private boolean extensionsNotified;
    private Instant responseStartedAt;
    private Instant respondedAt;
    private long producedBytes;
    private boolean handlerFailed;
    private Instant runtimeDoneAt;

    InvokePhase(PendingInvocation invocation, int memorySizeMb, Double initDurationMs) {
        this.invocation = invocation;
        this.memorySizeMb = memorySizeMb;
        this.initDurationMs = initDurationMs;
    }

    static double millisBetween(Instant from, Instant to) {
        return Math.max(0, Duration.between(from, to).toNanos() / NANOS_PER_MILLI);
    }

    PendingInvocation invocation() {
        return invocation;
    }

    boolean isFor(String requestId) {
        return invocation.getRequestId().equals(requestId);
    }

    /** Records which extensions got the INVOKE event, and so have to be done with it before the phase is over. */
    void extensionsNotified(Collection<RegisteredExtension> notified) {
        extensionsNotified = true;
        workingExtensions.addAll(notified);
    }

    /** The extension asked for its next event, or will never ask again. */
    void extensionDone(RegisteredExtension extension) {
        if (extensionsNotified) {
            workingExtensions.remove(extension);
        }
    }

    /** The environment is condemned, so no extension will get another event to ask for. */
    void abandonExtensions() {
        extensionsNotified = true;
        workingExtensions.clear();
    }

    void responseStarted() {
        if (responseStartedAt == null) {
            responseStartedAt = Instant.now();
        }
    }

    void responded(long bytes) {
        responseStarted();
        respondedAt = Instant.now();
        producedBytes = bytes;
    }

    /** The handler failed and the runtime reported it, which AWS does not count as a response. */
    void handlerFailed() {
        respondedAt = Instant.now();
        handlerFailed = true;
    }

    boolean hasResponse() {
        return respondedAt != null;
    }

    boolean isRuntimeDone() {
        return runtimeDoneAt != null;
    }

    /** Whether the environment can take another invocation. */
    boolean isEnvironmentFree() {
        return hasResponse() && extensionsNotified && workingExtensions.isEmpty();
    }

    boolean isOver() {
        return isRuntimeDone() && isEnvironmentFree();
    }

    TelemetryEvent start(String functionVersion) {
        JsonObject record = invocationRecord();
        if (functionVersion != null) {
            record.put("version", functionVersion);
        }
        return TelemetryEvent.platform("start", record);
    }

    /**
     * Ends the runtime's part. A handler error is a {@code success} here, as in the open source part of Lambda: the
     * runtime survived it and carried on.
     */
    TelemetryEvent runtimeDone(String status, String errorType) {
        runtimeDoneAt = Instant.now();
        JsonArray spans = new JsonArray();
        if (hasResponse() && !handlerFailed) {
            spans.add(span("responseLatency", startedAt, responseStartedAt));
            spans.add(span("responseDuration", responseStartedAt, respondedAt));
            spans.add(span("runtimeOverhead", respondedAt, runtimeDoneAt));
        }
        return TelemetryEvent.platform("runtimeDone", outcome(status, errorType)
                .put("metrics", new JsonObject()
                        .put("durationMs", millisBetween(startedAt, runtimeDoneAt))
                        .put("producedBytes", producedBytes))
                .put("spans", spans));
    }

    /** Ends the phase. Floci does not measure the function's memory, so it reports all of it as used. */
    TelemetryEvent report(String status, String errorType) {
        Instant endedAt = Instant.now();
        double durationMs = millisBetween(startedAt, endedAt);
        JsonObject metrics = new JsonObject()
                .put("durationMs", durationMs)
                .put("billedDurationMs", (long) Math.ceil(durationMs))
                .put("memorySizeMB", memorySizeMb)
                .put("maxMemoryUsedMB", memorySizeMb);
        if (initDurationMs != null) {
            metrics.put("initDurationMs", initDurationMs);
        }
        return TelemetryEvent.platform("report", outcome(status, errorType)
                .put("metrics", metrics)
                .put("spans", new JsonArray().add(span("extensionOverhead", runtimeDoneAt, endedAt))));
    }

    private JsonObject outcome(String status, String errorType) {
        JsonObject record = invocationRecord().put("status", status);
        if (errorType != null) {
            record.put("errorType", errorType);
        }
        return record;
    }

    private JsonObject invocationRecord() {
        JsonObject record = new JsonObject().put("requestId", invocation.getRequestId());
        if (invocation.getTraceId() != null) {
            record.put("tracing", new JsonObject()
                    .put("type", "X-Amzn-Trace-Id")
                    .put("value", invocation.getTraceId()));
        }
        return record;
    }

    private static JsonObject span(String name, Instant from, Instant to) {
        return new JsonObject()
                .put("name", name)
                .put("start", TelemetryEvent.format(from))
                .put("durationMs", millisBetween(from, to));
    }
}
