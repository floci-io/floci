package io.floci.aws.services.lambda.runtime;

import io.floci.aws.services.lambda.model.PendingInvocation;
import io.floci.aws.services.lambda.model.RegisteredExtension;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * The Telemetry API of one execution environment: its subscriptions, and the events they get.
 *
 * <p>Extensions subscribe while the environment initializes, after the Init phase has begun, so its events are kept
 * until it ends and handed to every subscriber that joins. An environment nobody subscribed to does no work after
 * that.
 *
 * <p>The {@code record} methods only touch memory and may run under the runtime API server's lock, which is what
 * keeps events in order. {@link #dispatch}, {@link #drain} and {@link #close} start timers and requests, and must
 * not.
 *
 * @see <a href="https://docs.aws.amazon.com/lambda/latest/dg/telemetry-api.html">Lambda Telemetry API</a>
 */
final class ExtensionTelemetry {

    private static final Logger LOG = Logger.getLogger(ExtensionTelemetry.class);

    /** Both are the smallest buffer a subscription can ask for, so the kept events always fit in it. */
    private static final int MAX_KEPT_EVENTS = 1_000;
    private static final int MAX_KEPT_BYTES = 262_144;
    /** Bounds the buffers of an environment. AWS documents no such limit, only as many extensions. */
    static final int MAX_SUBSCRIPTIONS = 10;
    private static final long DRAIN_TIMEOUT_MS = 500;

    enum SubscribeOutcome { SUBSCRIBED, CLOSED, TOO_MANY }

    private record KeptEvent(TelemetryEvent event, int size) {
        boolean isLog() {
            return !TelemetryEvent.PLATFORM.equals(event.category());
        }
    }

    private final Vertx vertx;
    private final List<TelemetrySubscriber> subscribers = new ArrayList<>();
    private final ArrayDeque<KeptEvent> initEvents = new ArrayDeque<>();
    /** What no longer fit in {@code initEvents}, by category, for the subscribers that join later. */
    private final Map<String, TelemetrySubscriber.Dropped> evictedInitEvents = new HashMap<>();
    private long initEventBytes;
    private volatile TelemetrySource source;
    /** Read without the lock by {@link #recordLog}, which runs for every line a function prints. */
    private volatile boolean recording;
    private boolean subscriptionsOpen = true;
    private boolean closed;
    private Instant initStart;
    private boolean runtimeInitialized;
    private Double unreportedInitMs;
    private Future<Set<String>> containerAddresses;
    private HttpClient client;

    ExtensionTelemetry(Vertx vertx) {
        this.vertx = vertx;
    }

    /** Turns the Telemetry API on; without a source, subscriptions are answered but get no events. */
    synchronized void enable(TelemetrySource environment) {
        source = environment;
        recording = true;
    }

    boolean isEnabled() {
        return source != null;
    }

    synchronized boolean acceptsSubscriptions() {
        return subscriptionsOpen && !closed;
    }

    /**
     * Whether {@code address} belongs to the function's own container. Anything else is refused: a request that
     * reached Floci through a proxy or NAT names a host Floci must not post to, and could not reach the listener by.
     */
    synchronized Future<Boolean> isOwnAddress(String address) {
        if (containerAddresses == null) {
            TelemetrySource environment = source;
            containerAddresses = vertx.executeBlocking(() -> environment.containerAddresses().get(), false);
        }
        return containerAddresses.map(addresses -> addresses.contains(address)).otherwise(e -> {
            LOG.warnv("Could not read the addresses of the container of function {0}: {1}",
                    source.functionName(), e.getMessage());
            return false;
        });
    }

    /** Adds the subscription, or replaces the extension's earlier one for the same destination. */
    synchronized SubscribeOutcome subscribe(RegisteredExtension extension, TelemetrySubscription subscription,
                                            String address) {
        if (!acceptsSubscriptions()) {
            return SubscribeOutcome.CLOSED;
        }
        subscribers.removeIf(existing -> {
            boolean replaced = existing.sameAs(extension.getName(), subscription);
            if (replaced) {
                existing.close();
            }
            return replaced;
        });
        if (subscribers.size() >= MAX_SUBSCRIPTIONS) {
            return SubscribeOutcome.TOO_MANY;
        }
        if (client == null) {
            client = vertx.createHttpClient();
        }
        TelemetrySubscriber subscriber =
                new TelemetrySubscriber(vertx, client, extension.getName(), subscription, address);
        evictedInitEvents.forEach(subscriber::missed);
        initEvents.forEach(kept -> subscriber.offer(kept.event()));
        subscribers.add(subscriber);
        record(TelemetryEvent.platform("telemetrySubscription", new JsonObject()
                .put("name", extension.getName())
                .put("state", "Subscribed")
                .put("types", new JsonArray(List.copyOf(subscription.types())))));
        return SubscribeOutcome.SUBSCRIBED;
    }

    /** Drops the subscriptions of an extension whose process ended. */
    synchronized void unsubscribe(String extensionName) {
        subscribers.removeIf(subscriber -> {
            boolean owned = subscriber.belongsTo(extensionName);
            if (owned) {
                subscriber.close();
            }
            return owned;
        });
        recording = source != null && (subscriptionsOpen || !subscribers.isEmpty());
    }

    /** Opens the Init phase. The runtime may ask for work before the launcher reports the start, so either opens it. */
    synchronized void recordInitStart() {
        if (source == null || initStart != null) {
            return;
        }
        initStart = Instant.now();
        record(TelemetryEvent.platform("initStart", initRecord()
                .put("functionName", source.functionName())
                .put("functionVersion", source.functionVersion())
                .put("instanceMaxMemory", source.memorySizeMb())));
    }

    synchronized void recordRuntimeInitialized() {
        recordInitStart();
        if (source == null || runtimeInitialized) {
            return;
        }
        runtimeInitialized = true;
        record(TelemetryEvent.platform("initRuntimeDone", initRecord().put("status", "success")));
    }

    synchronized void recordExtensionReady(RegisteredExtension extension) {
        record(TelemetryEvent.platform("extension", new JsonObject()
                .put("name", extension.getName())
                .put("state", "Ready")
                .put("events", new JsonArray(List.copyOf(extension.getSubscribedEvents())))));
    }

    /** Ends the Init phase, which closes the API for further subscriptions. */
    synchronized void recordInitFinished() {
        endInit(null);
    }

    synchronized void recordInitFailed(String errorType) {
        endInit(errorType);
    }

    private void endInit(String errorType) {
        if (!subscriptionsOpen) {
            return;
        }
        recordInitStart();
        if (source != null) {
            JsonObject outcome = new JsonObject().put("status", errorType == null ? "success" : "error");
            if (errorType != null) {
                outcome.put("errorType", errorType);
            }
            if (!runtimeInitialized) {
                runtimeInitialized = true;
                record(TelemetryEvent.platform("initRuntimeDone", initRecord().mergeIn(outcome)));
            }
            double durationMs = InvokePhase.millisBetween(initStart, Instant.now());
            unreportedInitMs = durationMs;
            record(TelemetryEvent.platform("initReport", initRecord().mergeIn(outcome)
                    .put("metrics", new JsonObject().put("durationMs", durationMs))));
        }
        subscriptionsOpen = false;
        forgetInitEvents();
        recording = !subscribers.isEmpty();
    }

    /** The phase of an invocation about to go to the runtime, which its {@code platform.start} opens. */
    synchronized InvokePhase recordInvokeStart(PendingInvocation invocation) {
        InvokePhase phase = new InvokePhase(invocation, source == null ? 0 : source.memorySizeMb(),
                takeInitDurationMs());
        record(phase.start(source == null ? null : source.functionVersion()));
        return phase;
    }

    /** How long the Init phase took, the first time it is asked for: only the first invocation reports it. */
    private Double takeInitDurationMs() {
        Double durationMs = unreportedInitMs;
        unreportedInitMs = null;
        return durationMs;
    }

    /** Records one line of the function or of an extension, and sends what it makes due. */
    void recordLog(String category, String line) {
        if (!recording) {
            return;
        }
        record(TelemetryEvent.log(category, line, source.jsonLogs()));
        dispatch();
    }

    synchronized void record(TelemetryEvent event) {
        if (!recording || closed) {
            return;
        }
        if (subscriptionsOpen) {
            keep(new KeptEvent(event, event.maxSize()));
        }
        subscribers.forEach(subscriber -> subscriber.offer(event));
    }

    /** Makes room by giving up the oldest log lines, and platform events only when there are none. */
    private void keep(KeptEvent added) {
        if (added.isLog() && added.size() > MAX_KEPT_BYTES) {
            countEvicted(added);
            return;
        }
        initEvents.addLast(added);
        initEventBytes += added.size();
        while (initEvents.size() > MAX_KEPT_EVENTS || initEventBytes > MAX_KEPT_BYTES) {
            KeptEvent evicted = initEvents.stream().filter(KeptEvent::isLog).findFirst()
                    .orElseGet(initEvents::getFirst);
            initEvents.remove(evicted);
            initEventBytes -= evicted.size();
            countEvicted(evicted);
        }
    }

    private void countEvicted(KeptEvent evicted) {
        evictedInitEvents.merge(evicted.event().category(), new TelemetrySubscriber.Dropped(1, evicted.size()),
                TelemetrySubscriber.Dropped::plus);
    }

    private void forgetInitEvents() {
        initEvents.clear();
        evictedInitEvents.clear();
        initEventBytes = 0;
    }

    void dispatch() {
        currentSubscribers().forEach(TelemetrySubscriber::dispatch);
    }

    /**
     * Sends everything now. Completes when it is delivered, and after {@value #DRAIN_TIMEOUT_MS} ms at the latest. A
     * subscriber reports its delivery while it holds its lock, so what follows runs on another thread: it may call
     * {@link #close}, which takes the locks in the opposite order.
     */
    CompletableFuture<Void> drain() {
        List<TelemetrySubscriber> current = currentSubscribers();
        if (current.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }
        return CompletableFuture.allOf(current.stream()
                        .map(TelemetrySubscriber::drain)
                        .toArray(CompletableFuture[]::new))
                .completeOnTimeout(null, DRAIN_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .thenRunAsync(() -> { });
    }

    void close() {
        HttpClient toClose;
        synchronized (this) {
            closed = true;
            recording = false;
            forgetInitEvents();
            subscribers.forEach(TelemetrySubscriber::close);
            subscribers.clear();
            toClose = client;
            client = null;
        }
        if (toClose != null) {
            toClose.close().onFailure(e -> LOG.debugv("Telemetry client did not close cleanly: {0}", e.getMessage()));
        }
    }

    private synchronized List<TelemetrySubscriber> currentSubscribers() {
        return subscribers.isEmpty() ? List.of() : List.copyOf(subscribers);
    }

    private JsonObject initRecord() {
        return new JsonObject()
                .put("initializationType", source.initializationType())
                .put("phase", "init");
    }
}
