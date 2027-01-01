package io.floci.aws.services.lambda.runtime;

import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.json.JsonObject;
import io.vertx.core.net.SocketAddress;
import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Buffers the events of one Telemetry API subscription and posts them to the extension's listener.
 *
 * <p>At most two batches are held: one being sent, which is sent again with a growing delay while the listener
 * refuses it, and one filling up behind it. Events that fit in neither are dropped and counted, and the next batch
 * tells a {@code platform} subscriber so with {@code platform.logsDropped}. So is a log line too large for any
 * batch. A listener that is slow, absent or failing therefore costs a bounded amount of memory and never holds up
 * the function.
 *
 * <p>{@link #offer} only touches memory, so it may run under the runtime API server's lock. {@link #dispatch}
 * starts timers and requests, and must not.
 */
final class TelemetrySubscriber {

    private static final Logger LOG = Logger.getLogger(TelemetrySubscriber.class);

    static final String DROP_REASON =
            "Some logs were dropped because the downstream consumer is slower than the logs production rate";
    private static final long CONNECT_TIMEOUT_MS = 2_000;
    private static final long REQUEST_TIMEOUT_MS = 5_000;
    private static final long FIRST_RETRY_DELAY_MS = 100;
    private static final int MAX_RETRY_DOUBLINGS = 6;
    private static final long NO_TIMER = -1;

    /** Events that never reached the listener, and their encoded size. */
    record Dropped(long records, long bytes) {
        static final Dropped NONE = new Dropped(0, 0);

        Dropped plus(Dropped other) {
            return new Dropped(records + other.records, bytes + other.bytes);
        }
    }

    private final Vertx vertx;
    private final HttpClient client;
    private final String extensionName;
    private final TelemetrySubscription subscription;
    private final SocketAddress listener;

    private List<String> pending = new ArrayList<>();
    private long pendingBytes;
    private long pendingSinceNanos;
    private Dropped dropped = Dropped.NONE;
    private Buffer batch;
    private boolean sending;
    private int failures;
    private long timer = NO_TIMER;
    private CompletableFuture<Void> drained;
    private boolean closed;

    TelemetrySubscriber(Vertx vertx, HttpClient client, String extensionName, TelemetrySubscription subscription,
                        String address) {
        this.vertx = vertx;
        this.client = client;
        this.extensionName = extensionName;
        this.subscription = subscription;
        this.listener = SocketAddress.inetSocketAddress(subscription.port(), address);
    }

    /** Whether both subscriptions are the same one, so the later replaces the earlier. */
    boolean sameAs(String otherExtension, TelemetrySubscription other) {
        return extensionName.equals(otherExtension) && subscription.destination().equals(other.destination());
    }

    boolean belongsTo(String extension) {
        return extensionName.equals(extension);
    }

    synchronized void offer(TelemetryEvent event) {
        if (closed || !subscription.types().contains(event.category())) {
            return;
        }
        String encoded = event.encode(subscription.schemaVersion());
        int size = encoded.getBytes(StandardCharsets.UTF_8).length;
        if (size > subscription.maxBytes() && !TelemetryEvent.PLATFORM.equals(event.category())) {
            drop(new Dropped(1, size));
            return;
        }
        if (!pending.isEmpty() && overflows(event, size)) {
            if (batch != null) {
                drop(new Dropped(1, size));
                return;
            }
            seal();
        }
        startWaiting();
        pending.add(encoded);
        pendingBytes += size;
    }

    /** Counts events of the category that were gone before this subscription could get them. */
    synchronized void missed(String category, Dropped missed) {
        if (subscription.types().contains(category)) {
            drop(missed);
        }
    }

    private void drop(Dropped more) {
        startWaiting();
        dropped = dropped.plus(more);
    }

    private void startWaiting() {
        if (!hasPending()) {
            pendingSinceNanos = System.nanoTime();
        }
    }

    /** Whether there is something to tell the listener, if only that events were dropped. */
    private boolean hasPending() {
        return !pending.isEmpty() || (!Dropped.NONE.equals(dropped) && reportsDrops());
    }

    private boolean reportsDrops() {
        return subscription.types().contains(TelemetryEvent.PLATFORM);
    }

    /**
     * Platform events get twice the room: an extension may wait for {@code platform.runtimeDone} before it asks for
     * its next event, so a burst of log lines should not push that event out.
     */
    private boolean overflows(TelemetryEvent event, int size) {
        int room = TelemetryEvent.PLATFORM.equals(event.category()) ? 2 : 1;
        return pending.size() >= room * subscription.maxItems()
                || pendingBytes + size > (long) room * subscription.maxBytes();
    }

    /** Sends what is due and otherwise sets a timer for when it will be. */
    void dispatch() {
        Buffer body;
        synchronized (this) {
            if (closed || sending) {
                return;
            }
            if (batch == null && hasPending()) {
                long waitMs = remainingWaitMs();
                if (waitMs > 0) {
                    startTimer(waitMs);
                    return;
                }
                seal();
            }
            if (batch == null) {
                return;
            }
            cancelTimer();
            sending = true;
            body = batch;
        }
        post(body);
    }

    /**
     * Stops waiting for full batches and completes once everything held is delivered, or once the listener turns out
     * not to take it.
     */
    CompletableFuture<Void> drain() {
        CompletableFuture<Void> result;
        synchronized (this) {
            if (drained == null || drained.isDone()) {
                drained = new CompletableFuture<>();
            }
            if (closed || failures > 0 || (batch == null && !hasPending())) {
                drained.complete(null);
            }
            result = drained;
        }
        dispatch();
        return result;
    }

    synchronized void close() {
        closed = true;
        cancelTimer();
        pending = new ArrayList<>();
        batch = null;
        if (drained != null) {
            drained.complete(null);
        }
    }

    private void post(Buffer body) {
        RequestOptions request = new RequestOptions()
                .setMethod(HttpMethod.POST)
                .setServer(listener)
                .setHost(TelemetrySource.SANDBOX_DOMAIN)
                .setPort(subscription.port())
                .setURI(subscription.path())
                .setConnectTimeout(CONNECT_TIMEOUT_MS)
                .setIdleTimeout(REQUEST_TIMEOUT_MS)
                .putHeader("Content-Type", "application/json");
        client.request(request)
                .compose(opened -> opened.send(body))
                .map(HttpClientResponse::statusCode)
                .onComplete(sent -> {
                    if (sent.succeeded() && sent.result() >= 200 && sent.result() < 300) {
                        delivered();
                    } else {
                        refused(sent.succeeded() ? "status " + sent.result() : sent.cause().getMessage());
                    }
                });
    }

    private void delivered() {
        synchronized (this) {
            sending = false;
            batch = null;
            failures = 0;
            if (drained != null && !hasPending()) {
                drained.complete(null);
            }
        }
        dispatch();
    }

    /** Keeps the batch and sends it again after a delay; AWS documents the backoff but not its timings. */
    private synchronized void refused(String reason) {
        if (closed) {
            return;
        }
        if (failures == 0) {
            LOG.warnv("Telemetry listener of extension {0} on port {1} did not take a batch, retrying: {2}",
                    extensionName, String.valueOf(subscription.port()), reason);
        }
        long delayMs = FIRST_RETRY_DELAY_MS << Math.min(failures, MAX_RETRY_DOUBLINGS);
        failures++;
        if (drained != null) {
            drained.complete(null);
        }
        startTimer(delayMs, () -> {
            synchronized (this) {
                sending = false;
            }
            dispatch();
        });
    }

    private long remainingWaitMs() {
        if (drained != null || pending.size() >= subscription.maxItems()
                || pendingBytes >= subscription.maxBytes()) {
            return 0;
        }
        long waitedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - pendingSinceNanos);
        return Math.max(0, subscription.timeoutMs() - waitedMs);
    }

    private void seal() {
        if (!Dropped.NONE.equals(dropped) && reportsDrops()) {
            pending.add(TelemetryEvent.platform("logsDropped", new JsonObject()
                    .put("droppedBytes", dropped.bytes())
                    .put("droppedRecords", dropped.records())
                    .put("reason", DROP_REASON)).encode(subscription.schemaVersion()));
        }
        dropped = Dropped.NONE;
        batch = Buffer.buffer("[" + String.join(",", pending) + "]");
        pending = new ArrayList<>();
        pendingBytes = 0;
    }

    private void startTimer(long delayMs) {
        if (timer == NO_TIMER) {
            startTimer(delayMs, this::dispatch);
        }
    }

    private void startTimer(long delayMs, Runnable action) {
        timer = vertx.setTimer(delayMs, id -> {
            synchronized (this) {
                timer = NO_TIMER;
            }
            action.run();
        });
    }

    private void cancelTimer() {
        if (timer != NO_TIMER) {
            vertx.cancelTimer(timer);
            timer = NO_TIMER;
        }
    }
}
