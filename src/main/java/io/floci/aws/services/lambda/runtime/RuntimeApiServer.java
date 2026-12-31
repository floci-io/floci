package io.floci.aws.services.lambda.runtime;

import io.floci.aws.services.lambda.model.ExtensionEvent;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.lambda.model.PendingInvocation;
import io.floci.aws.services.lambda.model.RegisteredExtension;
import io.floci.aws.services.lambda.model.ResponseStreamListener;
import io.netty.handler.codec.http.HttpHeaders;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import io.vertx.ext.web.handler.BodyHandler;
import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Per-container HTTP server implementing the AWS Lambda Runtime API and, for
 * Lambda Extensions (e.g. aws-lambda-web-adapter), the Extensions API.
 * NOT a CDI bean — instances are created by RuntimeApiServerFactory.
 *
 * The container's language runtime connects to this server to:
 * - Poll for the next invocation (GET /runtime/invocation/next)
 * - Report success (POST /runtime/invocation/{requestId}/response)
 * - Report failure (POST /runtime/invocation/{requestId}/error)
 *
 * Extension processes (binaries under /opt/extensions/) connect to this server to:
 * - Register for lifecycle events (POST /extension/register)
 * - Poll for the next event (GET /extension/event/next)
 * - Report an init/exit error (POST /extension/init/error, /extension/exit/error)
 * - Subscribe to telemetry (PUT /telemetry), see {@link ExtensionTelemetry}
 *
 * The caller of an invocation and the execution environment are done at different moments, as on
 * AWS. Completing a PendingInvocation's resultFuture depends only on the runtime's own /response or
 * /error call, so extensions never delay the response. The Invoke phase goes on until every
 * extension subscribed to INVOKE has asked for its next event, and until then the invocation holds
 * the environment ({@link PendingInvocation#awaitEnvironmentFree()}), bounded by the function's
 * timeout. {@link InvokePhase} tracks this, and exists only when an extension is registered. An
 * extension that never asked for a first event, or whose process ended, is not waited for.
 *
 * Locking discipline: every read/write of {@code stopped}, {@code pendingQueue},
 * {@code waitingContexts}, {@code extensions}, {@code invokePhase}, and each {@code RegisteredExtension}'s
 * {@code pendingEvents}/waiting context happens inside a single {@code synchronized(lock)}
 * block per operation. That block only *decides* what to do (dispatch to a specific
 * RoutingContext, complete a future, or nothing) and returns/collects that decision — the
 * actual {@code ctx.response()...end()}/{@code vertx.runOnContext(...)} calls always happen
 * after releasing the lock, so the lock is never held across a call into Vert.x and hold
 * times stay to sub-microsecond in-memory queue operations. One lock per server instance
 * (up to ~100 instances live at once, one per container) means no cross-container contention.
 * This intentionally stays non-blocking/event-loop-based throughout — NEXT_PATH and
 * EXTENSION_NEXT_PATH never park a real thread in {@code wait()} — because the container's
 * language-runtime bootstrap process holds one of these long-polls open for its entire idle
 * lifetime; blocking a bounded worker-thread pool (Quarkus's default is 20 threads) for that
 * long would exhaust it with only a handful of warm containers.
 */
public class RuntimeApiServer {

    private static final Logger LOG = Logger.getLogger(RuntimeApiServer.class);

    // The Go runtime sends X-Ray error causes below 1 MiB, in addition to normal request headers.
    private static final int MAX_RUNTIME_API_HEADER_SIZE = 1024 * 1024 + 16 * 1024;

    private static final String RUNTIME_API_VERSION = "2018-06-01";
    private static final String NEXT_PATH = "/" + RUNTIME_API_VERSION + "/runtime/invocation/next";
    private static final String RESPONSE_PATH = "/" + RUNTIME_API_VERSION + "/runtime/invocation/:requestId/response";
    private static final String ERROR_PATH = "/" + RUNTIME_API_VERSION + "/runtime/invocation/:requestId/error";
    private static final String INIT_ERROR_PATH = "/" + RUNTIME_API_VERSION + "/runtime/init/error";

    private static final String RESPONSE_MODE_HEADER = "Lambda-Runtime-Function-Response-Mode";
    private static final String FUNCTION_ERROR_TYPE_TRAILER = "Lambda-Runtime-Function-Error-Type";
    private static final String FUNCTION_ERROR_BODY_TRAILER = "Lambda-Runtime-Function-Error-Body";

    private static final String EXTENSIONS_API_VERSION = "2020-01-01";
    private static final String EXTENSION_REGISTER_PATH = "/" + EXTENSIONS_API_VERSION + "/extension/register";
    private static final String EXTENSION_NEXT_PATH = "/" + EXTENSIONS_API_VERSION + "/extension/event/next";
    private static final String EXTENSION_INIT_ERROR_PATH = "/" + EXTENSIONS_API_VERSION + "/extension/init/error";
    private static final String EXTENSION_EXIT_ERROR_PATH = "/" + EXTENSIONS_API_VERSION + "/extension/exit/error";

    private static final String TELEMETRY_PATH = "/2022-07-01/telemetry";

    private static final String EXTENSION_NAME_HEADER = "Lambda-Extension-Name";
    private static final String EXTENSION_ID_HEADER = "Lambda-Extension-Identifier";
    private static final String EXTENSION_EVENT_ID_HEADER = "Lambda-Extension-Event-Identifier";
    private static final String EXTENSION_ACCEPT_FEATURE_HEADER = "Lambda-Extension-Accept-Feature";

    /** Required by AWS on both /extension/init/error and /extension/exit/error. */
    private static final String EXTENSION_ERROR_TYPE_HEADER = "Lambda-Extension-Function-Error-Type";

    /** Opt-in feature that adds {@code accountId} to the register response. */
    private static final String ACCOUNT_ID_FEATURE = "accountId";

    /** Matches the account used elsewhere when a function carries none (see LambdaService). */
    private static final String DEFAULT_ACCOUNT_ID = "000000000000";

    private static final byte[] CONTAINER_STOPPED_PAYLOAD =
            "{\"errorMessage\":\"Container stopped\",\"errorType\":\"ContainerStopped\"}".getBytes();

    // Acknowledgement body for the /response, /error and /init/error endpoints. Some
    // runtime clients (e.g. .NET's Amazon.Lambda.RuntimeSupport) deserialize it and
    // fail on an empty body.
    private static final String STATUS_OK_BODY = "{\"status\":\"OK\"}";

    private static final String RUNTIME_EXIT_ERROR = "Runtime.ExitError";
    private static final Pattern REPORTED_ERROR_TYPE = Pattern.compile("(Runtime|Function)\\.[A-Z][a-zA-Z]+");

    private final Vertx vertx;
    private final int port;
    private final ExtensionTelemetry telemetry;

    // Guards stopped, pendingQueue, waitingContexts, extensions, closeFuture, and every
    // RegisteredExtension's pendingEvents/waitingContext. See class doc for the discipline.
    private final Object lock = new Object();
    private final CompletableFuture<Void> initialization = new CompletableFuture<>();
    private boolean runtimeNextReceived;
    // When the launcher started this runtime's container, in epoch millis; 0 until then.
    private volatile long containerStartedAtMs;

    // Invocations queued before a /next poller arrived. Guarded by lock.
    private final ArrayDeque<PendingInvocation> pendingQueue = new ArrayDeque<>();

    // /next callers parked while the pending queue is empty. Guarded by lock.
    private final ArrayDeque<RoutingContext> waitingContexts = new ArrayDeque<>();

    private final ConcurrentHashMap<String, PendingInvocation> inFlight = new ConcurrentHashMap<>();

    // Extensions registered via /extension/register, keyed by their generated identifier.
    // Guarded by lock.
    private final Map<String, RegisteredExtension> extensions = new HashMap<>();

    /** The invocation the environment is busy with, when extensions are registered. Guarded by lock. */
    private InvokePhase invokePhase;

    /** What condemned the environment, once {@code faulted} is set. Guarded by lock. */
    private String faultErrorType;

    private volatile HttpServer httpServer;
    private boolean stopped;
    private CompletableFuture<Void> closeFuture;

    // Set by quiesce() (under lock); completes when every parked extension SHUTDOWN
    // has flushed. close() awaits this before dropping the httpServer (see #2142).
    // Null if quiesce() has not run.
    private CompletableFuture<Void> extensionWritesFlushed;

    private final CountDownLatch stopSignal = new CountDownLatch(1);

    /**
     * What a stopping environment tells its extensions, once its last telemetry is out: an extension that
     * shuts down no longer listens for it. Null until then, when the polls of extensions wait. Guarded by lock.
     */
    private ExtensionEvent shutdownEvent;

    /** Test-only: number of /next pollers parked in waitingContexts, for
     * tests that want to await the parked state deterministically without sleeping. */
    int waitingContextsSize() {
        synchronized (lock) {
            return waitingContexts.size();
        }
    }

    /** Test-only: number of invocations queued waiting for a /next poller. Used by
     * the requeue-on-write-failure test to verify the requeue actually happened. */
    int pendingQueueSize() {
        synchronized (lock) {
            return pendingQueue.size();
        }
    }

    /** Test-only: number of invocations currently in flight. Used alongside
     * {@link #pendingQueueSize()} to verify a requeue-on-failure both offered
     * to pendingQueue AND cleared the stale inFlight entry. */
    int inFlightSize() {
        return inFlight.size();
    }

    /**
     * Test-only: called at the start of enqueue()'s deferred sendInvocation,
     * before the guard's `stopped` re-check. A test subclass overrides this to
     * gate the dispatch on a CountDownLatch and drive a specific interleaving
     * with quiesce(). Empty no-op in production.
     */
    protected void beforeEnqueueDeferredDispatch() { }

    /**
     * Test-only: called at the start of NEXT_PATH's post-lock guard block, before
     * the guard's `stopped` re-check. Same shape as {@link #beforeEnqueueDeferredDispatch}
     * but for the synchronous handler-thread dispatch path.
     */
    protected void beforeNextPathDispatchGuard() { }

    /**
     * Test-only: signals that a stopped guard suppressed a runtime dispatch or INVOKE fan-out.
     * May run under the server lock, so overrides must not block.
     */
    protected void onStoppedDispatchSkipped() { }

    /**
     * Test-only: called inside quiesce() immediately after the lock has been
     * released, before any outside-lock work runs. Test subclasses override
     * to freeze quiesce at that point and drive a dispatch through the guard
     * against a supposedly-partially-swept state, proving atomicity holds.
     */
    protected void afterQuiesceStoppedFlagSet() { }

    /**
     * Test-only: called inside enqueue()'s deferred dispatch after lock release,
     * before the send/requeue decision is acted on. Test subclasses override to
     * mutate the parked ctx (e.g. end it) and prove the decision was committed
     * atomically inside the lock.
     */
    protected void afterEnqueueDispatchLockReleased(RoutingContext waitingCtx) { }

    /**
     * Test-only: called at the top of sendInvocation so tests can observe whether
     * a dispatch actually ran. Distinguishes "sent to a dead ctx" from "skipped,
     * stranded" — both leave the invocation in inFlight otherwise.
     */
    protected void beforeSendInvocationWrite(String requestId) { }

    // Set once an extension reports an init/exit error. Real AWS treats both as fatal to the
    // execution environment, so the container must neither accept new work nor be reused.
    //
    // Read under `lock` alongside `stopped` in enqueue()/NEXT_PATH — a condemned environment
    // refuses new invocations rather than queueing them to a runtime that will never receive
    // them — and read without the lock by WarmPool (hence `volatile`) to decide whether to
    // retire the container instead of pooling it.
    //
    // Distinct from `stopped`: this does *not* tear the server down. The invocation already
    // in flight when the extension failed still completes normally through the runtime's own
    // /response call, matching AWS's treatment of the environment as condemned for future work
    // rather than aborted mid-invoke. WarmPool performs the actual teardown afterwards.
    private volatile boolean faulted;

    /**
     * The runtime's own error payload when {@code faulted} was set by {@link #handleInitError}
     * or {@link #handleRuntimeProcessExited} - i.e. by a real runtime fault, as opposed to an
     * extension init/exit error or an intentional {@link #quiesce()}. Written under {@code lock}
     * in the same block that sets {@code faulted}, so the two are always consistent.
     *
     * <p>{@code warmPool.acquire(fn)} launches the container and only returns afterward does
     * {@code LambdaExecutorService.executeSync()} create the {@code PendingInvocation} and call
     * {@link #enqueue}, so a cold-start init error or an immediate crash can fault this server
     * before any invocation exists for {@code handleInitError}/{@code handleRuntimeProcessExited}
     * to strand. Retaining the payload here lets a later {@link #enqueue} rejection return the
     * runtime's actual reported error instead of the generic {@link #CONTAINER_STOPPED_PAYLOAD}.
     *
     * <p>Left {@code null} for a fault raised by {@link #handleExtensionFatalError} and for a
     * plain {@code quiesce()} with no fault, both of which should keep returning
     * {@code CONTAINER_STOPPED_PAYLOAD} on a later {@code enqueue} rejection.
     */
    private volatile byte[] fatalRuntimeErrorPayload;

    // Init-readiness barrier. ContainerLauncher launches extension binaries as detached `docker
    // exec`s and returns immediately, so without this the first invocation can reach the runtime
    // before an extension is ready — the adapter never sees that invoke and silently misses it.
    // ContainerLauncher declares how many binaries it launched via expectExtensions();
    // awaitExtensionsReady() blocks the launch until they are all ready (or the deadline passes).
    //
    // Readiness is the extension's *first /extension/event/next*, not its register call, matching
    // AWS's lifecycle: registering only obtains an identifier, whereas an extension that is
    // polling for events has finished its own initialisation and can actually receive an INVOKE.
    // An extension that registers and then spends time initialising is correctly still counted as
    // not-ready during that gap.
    //
    // A CountDownLatch is level-triggered, so an await() that arrives after the last extension
    // became ready returns immediately rather than missing the signal — the latch is created
    // before any extension can register, which is what makes that safe.
    private volatile CountDownLatch extensionsReady;

    // Set by ContainerLauncher once it knows which function this server instance is for (the
    // factory creates the server generically, before that's known) — used only to populate the
    // Extensions API register response.
    private volatile String functionName = "function";
    private volatile String functionVersion = "$LATEST";
    private volatile String handler = "";
    private volatile String accountId = DEFAULT_ACCOUNT_ID;

    RuntimeApiServer(Vertx vertx, int port) {
        this.vertx = vertx;
        this.port = port;
        this.telemetry = new ExtensionTelemetry(vertx);
    }

    /** Lets extensions subscribe to telemetry. Called before the container starts, by a launcher that can reach it. */
    public void enableTelemetry(TelemetrySource source) {
        telemetry.enable(source);
    }

    /** Passes one line the function printed to the telemetry subscribers. */
    public void recordFunctionLog(String line) {
        telemetry.recordLog(TelemetryEvent.FUNCTION, line);
    }

    /** Passes one line an extension printed to the telemetry subscribers. */
    public void recordExtensionLog(String line) {
        telemetry.recordLog(TelemetryEvent.EXTENSION, line);
    }

    /** Stops waiting for an extension whose process ended, and stops sending it telemetry. */
    public void extensionExited(String name) {
        synchronized (lock) {
            for (RegisteredExtension extension : extensions.values()) {
                if (extension.getName().equals(name)) {
                    extension.markExited();
                    if (invokePhase != null) {
                        invokePhase.extensionDone(extension);
                    }
                }
            }
            settleInvokePhase();
        }
        telemetry.unsubscribe(name);
        telemetry.dispatch();
    }

    /**
     * Waits until {@link #quiesce()} stops this server, for work that has to end with it.
     *
     * @return false when the time passed first
     */
    public boolean awaitStopped(long timeoutMs) throws InterruptedException {
        return stopSignal.await(timeoutMs, TimeUnit.MILLISECONDS);
    }

    /**
     * Waits until {@link #quiesce()} has delivered the last telemetry and told the parked extensions to shut down,
     * so that stopping the container does not cut either short.
     *
     * @return false when the time passed first
     */
    public boolean awaitShutdownNotified(long timeoutMs) throws InterruptedException {
        CompletableFuture<Void> notified;
        synchronized (lock) {
            notified = extensionWritesFlushed;
        }
        if (notified == null) {
            return true;
        }
        try {
            notified.get(timeoutMs, TimeUnit.MILLISECONDS);
            return true;
        } catch (ExecutionException | TimeoutException e) {
            LOG.debugv("Extensions on port {0} were not told to shut down in time: {1}", String.valueOf(port), e);
            return false;
        }
    }

    public void setFunctionMetadata(String functionName, String functionVersion, String handler,
                                    String accountId) {
        this.functionName = functionName != null ? functionName : "function";
        this.functionVersion = functionVersion != null ? functionVersion : "$LATEST";
        this.handler = handler != null ? handler : "";
        this.accountId = accountId != null && !accountId.isBlank() ? accountId : DEFAULT_ACCOUNT_ID;
    }

    public int getPort() {
        return port;
    }

    /**
     * True if at least one extension has completed registration via
     * {@code /extension/register}. Callers use this to pick the Shutdown-phase grace tier
     * (see AWS's documented 0/500/2000ms limits): a container with a registered extension
     * gets the 2s external-extensions budget, otherwise the runtime-only sub-budget.
     */
    public boolean hasRegisteredExtensions() {
        synchronized (lock) {
            return !extensions.isEmpty();
        }
    }

    /**
     * True once a registered extension reported an init or exit error. The execution environment
     * is condemned: {@code WarmPool} must not return this container to the pool or hand it out
     * again, matching real AWS's treatment of both errors as fatal to the environment.
     */
    public boolean isFaulted() {
        return faulted;
    }

    /** Waits for runtime and extension initialization, without enqueuing an invocation. */
    public void awaitInitialization(long timeoutMs) throws Exception {
        initialization.get(timeoutMs, TimeUnit.MILLISECONDS);
        synchronized (lock) {
            if (stopped || faulted) {
                throw new IllegalStateException("Lambda execution environment is no longer ready");
            }
        }
    }

    public boolean isInitialized() {
        synchronized (lock) {
            return initialization.isDone() && !initialization.isCompletedExceptionally() && !stopped && !faulted;
        }
    }

    /** Records that the container running this runtime has started, which opens its Init phase. */
    public void markContainerStarted() {
        containerStartedAtMs = System.currentTimeMillis();
        telemetry.recordInitStart();
    }

    /** Epoch millis at which the container started, or 0 when no launcher has recorded it. */
    public long getContainerStartedAtMs() {
        return containerStartedAtMs;
    }

    /**
     * Whether the runtime has polled {@code /next} at least once, which ends its Init phase.
     * Unlike {@link #isInitialized()} this does not wait for extensions.
     */
    public boolean hasRuntimePolled() {
        synchronized (lock) {
            return runtimeNextReceived;
        }
    }

    private void completeInitializationIfReady() {
        synchronized (lock) {
            CountDownLatch latch = extensionsReady;
            if (runtimeNextReceived && !stopped && !faulted && latch != null && latch.getCount() == 0
                    && extensions.values().stream().allMatch(RegisteredExtension::hasReceivedFirstNext)
                    && initialization.complete(null)) {
                telemetry.recordInitFinished();
            }
        }
    }

    /**
     * Declares how many extension binaries were launched for this container, arming the
     * init-readiness barrier that {@link #awaitExtensionsReady(long)} waits on.
     *
     * <p>Must be called <em>before</em> the extension processes are started, so the latch exists
     * before any of them can call {@code /extension/register}. A count of zero (the common case:
     * no {@code /opt/extensions} directory) leaves the barrier permanently open.
     */
    public void expectExtensions(int count) {
        synchronized (lock) {
            extensionsReady = new CountDownLatch(Math.max(0, count));
            completeInitializationIfReady();
        }
        telemetry.dispatch();
    }

    /**
     * Blocks until every extension declared via {@link #expectExtensions(int)} is init-ready —
     * that is, until each has issued its first {@code /extension/event/next} — or the timeout
     * elapses.
     *
     * @return true if all expected extensions became ready; false if the wait timed out with some
     *         still missing, in which case the container is still usable — it simply starts
     *         serving invocations without the extensions that never checked in.
     */
    public boolean awaitExtensionsReady(long timeoutMs) throws InterruptedException {
        CountDownLatch latch = extensionsReady;
        if (latch == null) {
            return true;
        }
        return latch.await(timeoutMs, TimeUnit.MILLISECONDS);
    }

    /**
     * True when this extension is currently parked on {@code /extension/event/next} — its request
     * reached the handler and was stored as the waiting context rather than answered immediately.
     *
     * <p>Package-private and used only by tests that race {@link #stop()} against a poll already in
     * flight. Such a test cannot use a sleep to decide the poll has landed: the request parking is
     * what makes {@code stop()}'s SHUTDOWN fan-out see a waiting context instead of queueing the
     * event for a connection that is about to be torn down, and on a loaded machine an arbitrary
     * sleep expires before that happens. Polling this instead makes the wait condition-based.
     *
     * <p>Read under {@code lock}, per the locking discipline in the class doc.
     */
    boolean isExtensionParked(String identifier) {
        synchronized (lock) {
            RegisteredExtension extension = extensions.get(identifier);
            return extension != null && extension.hasWaitingContext();
        }
    }

    public CompletableFuture<Void> start() {
        CompletableFuture<Void> started = new CompletableFuture<>();

        Router router = Router.router(vertx);
        // Registered ahead of the BodyHandler so that a streamed response is read as it arrives.
        router.post(RESPONSE_PATH).handler(this::handleStreamedResponse);
        router.route().handler(BodyHandler.create());

        // GET /runtime/invocation/next — AWS Runtime API contract: blocks until an invocation
        // arrives, then returns 200 with the invocation payload and required headers.
        // Uses a reactive pattern (no thread held while waiting) to avoid Vert.x worker pool
        // exhaustion when many warm containers poll concurrently.
        router.get(NEXT_PATH).handler(ctx -> {
            PendingInvocation toDispatch = null;
            boolean faultedNow = false;
            synchronized (lock) {
                if (faulted) {
                    // Faulted environment: signal the fault so the runtime exits cleanly rather
                    // than parking forever. Distinct from `stopped` — stopped is a normal
                    // teardown, faulted means something invariant-breaking happened upstream.
                    faultedNow = true;
                } else if (stopped) {
                    // Teardown in progress. Park the poll; the container process is being
                    // SIGTERMed and will exit before the socket closes, matching how real
                    // AWS Lambda tears an environment down.
                    waitingContexts.add(ctx);
                } else {
                    runtimeNextReceived = true;
                    telemetry.recordRuntimeInitialized();
                    recordRuntimeDone();
                    completeInitializationIfReady();
                    toDispatch = pendingQueue.poll();
                    if (toDispatch == null) {
                        waitingContexts.add(ctx);
                    } else {
                        // Move to inFlight under the same lock so a concurrent quiesce()
                        // sweep sees it — otherwise the invocation escapes both queues
                        // and its future is never completed.
                        inFlight.put(toDispatch.getRequestId(), toDispatch);
                    }
                }
            }
            telemetry.dispatch();
            if (faultedNow) {
                ctx.response().setStatusCode(204).end();
            } else if (toDispatch != null) {
                beforeNextPathDispatchGuard();
                // Re-check `stopped` under the lock: quiesce() may have run since our
                // poll above, in which case it completed toDispatch's future with
                // ContainerStopped and dispatching now would silently discard /response.
                boolean alreadyHandled;
                synchronized (lock) {
                    alreadyHandled = stopped;
                }
                if (!alreadyHandled) {
                    sendInvocation(ctx, toDispatch);
                } else {
                    onStoppedDispatchSkipped();
                }
            }
            // else: parked — enqueue() or the httpServer close will dispatch/end this ctx.
        });

        // POST /runtime/invocation/{requestId}/response — success
        router.post(RESPONSE_PATH).handler(ctx -> {
            String requestId = ctx.pathParam("requestId");
            byte[] payload = ctx.body().buffer() != null ? ctx.body().buffer().getBytes() : new byte[0];
            PendingInvocation invocation = takeInFlight(requestId, phase -> phase.responded(payload.length));
            if (invocation != null) {
                InvokeResult result = new InvokeResult(200, null, payload, null, requestId);
                invocation.getResultFuture().complete(result);
            }
            sendStatusOk(ctx);
        });

        router.post(ERROR_PATH).handler(this::handleInvocationError);

        router.post(INIT_ERROR_PATH).handler(this::handleInitError);

        // POST /extension/register — an extension process (e.g. aws-lambda-web-adapter)
        // registers to receive lifecycle events. Real AWS requires the Lambda-Extension-Name
        // header to equal the extension's own file name; floci does not validate that here
        // (the identifier it hands back is sufficient for the extension to poll /event/next).
        router.post(EXTENSION_REGISTER_PATH).handler(ctx -> {
            String name = ctx.request().getHeader(EXTENSION_NAME_HEADER);
            if (name == null || name.isBlank()) {
                ctx.response().setStatusCode(400)
                        .putHeader("Content-Type", "application/json")
                        .end("{\"errorMessage\":\"Missing Lambda-Extension-Name header\"}");
                return;
            }
            List<String> events = List.of("INVOKE", "SHUTDOWN");
            JsonObject body = ctx.body().asJsonObject();
            if (body != null && body.getJsonArray("events") != null) {
                events = body.getJsonArray("events").stream().map(String::valueOf).toList();
            }
            String identifier = UUID.randomUUID().toString();
            RegisteredExtension extension = new RegisteredExtension(identifier, name, events);
            boolean environmentFaulted;
            synchronized (lock) {
                // AWS makes an init/exit error terminal for the whole Extensions API, not just for
                // runtime work: once the environment is condemned no further extension call
                // succeeds. Registering into a container about to be retired would hand back an
                // identifier that can never receive an event.
                //
                // Checked *inside* the lock, like every other guard on this flag:
                // handleExtensionFatalError sets `faulted` under the lock, so a volatile read
                // before acquiring it can be overtaken between the check and the put() below,
                // registering into an environment condemned a moment later.
                environmentFaulted = faulted;
                if (!environmentFaulted) {
                    extensions.put(identifier, extension);
                    if (shutdownEvent != null && extension.isSubscribedTo(ExtensionEvent.Type.SHUTDOWN)) {
                        // The server is already stopping — this extension will never see stop()'s
                        // own SHUTDOWN fan-out (that already ran), so queue one now to preserve
                        // "every registered extension eventually sees SHUTDOWN."
                        extension.getPendingEvents().offer(shutdownEvent);
                    }
                }
            }
            if (environmentFaulted) {
                sendExtensionFaulted(ctx);
                return;
            }
            LOG.infov("Extension registered: {0} ({1}), events={2}", name, identifier, events);

            JsonObject responseBody = new JsonObject()
                    .put("functionName", functionName)
                    .put("functionVersion", functionVersion)
                    .put("handler", handler);
            // AWS only includes accountId when the extension opts in via Lambda-Extension-Accept-
            // Feature; adding it unconditionally would diverge from the real response shape for
            // extensions that never asked. The header is a comma-separated feature list.
            if (acceptsFeature(ctx.request().getHeader(EXTENSION_ACCEPT_FEATURE_HEADER), ACCOUNT_ID_FEATURE)) {
                responseBody.put("accountId", accountId);
            }
            ctx.response()
                    .setStatusCode(200)
                    .putHeader(EXTENSION_ID_HEADER, identifier)
                    .putHeader("Content-Type", "application/json")
                    .end(responseBody.encode());
        });

        // GET /extension/event/next — blocks until the next INVOKE or SHUTDOWN event for this
        // extension. Mirrors NEXT_PATH's park/dispatch pattern, scoped per-extension since each
        // extension has its own independent event queue.
        router.get(EXTENSION_NEXT_PATH).handler(ctx -> {
            String identifier = ctx.request().getHeader(EXTENSION_ID_HEADER);
            ExtensionEvent toDispatch = null;
            boolean send204 = false;
            boolean unknownExtension = false;
            boolean environmentFaulted = false;
            CountDownLatch readyLatch = null;
            synchronized (lock) {
                RegisteredExtension extension = identifier != null ? extensions.get(identifier) : null;
                if (extension == null) {
                    unknownExtension = true;
                } else if (faulted) {
                    // Read under the lock alongside `stopped`: handleExtensionFatalError() sets
                    // `faulted` and drains the parked pollers as one atomic change, so checking it
                    // here is what stops a poller parking again straight after that drain.
                    environmentFaulted = true;
                } else {
                    // AWS treats an extension as init-ready at its first /event/next, not at
                    // register: the extension has finished its own initialisation only once it
                    // starts polling. Count the readiness barrier down here, once per extension.
                    if (extension.markFirstNextReceived()) {
                        readyLatch = extensionsReady;
                        telemetry.recordExtensionReady(extension);
                    }
                    // Poll before checking `stopped`: stop() offers a SHUTDOWN to pendingEvents for
                    // any extension it doesn't find already parked, so a request arriving just
                    // after `stopped` was set — but after that offer landed — must still see it.
                    // Checking `stopped` first would answer 204 and orphan the queued SHUTDOWN.
                    toDispatch = extension.getPendingEvents().poll();
                    if (toDispatch == null) {
                        if (invokePhase != null) {
                            invokePhase.extensionDone(extension);
                            settleInvokePhase();
                        }
                        // Deliberate deviation: AWS documents only 200/403/500 here and never ends
                        // the long-poll with an empty response. Floci answers 204 once the server
                        // is stopping and there is genuinely nothing left to deliver, because the
                        // alternative is holding the connection open while the listener is torn
                        // down — the extension would see a dropped socket instead of a clean
                        // close. Only reachable for an extension not subscribed to SHUTDOWN (a
                        // subscribed one gets the real SHUTDOWN event from stop()'s fan-out, which
                        // the poll above returns), so no extension that asked to be told about
                        // shutdown learns about it this way.
                        if (stopped && (shutdownEvent != null
                                || !extension.isSubscribedTo(ExtensionEvent.Type.SHUTDOWN))) {
                            send204 = true;
                        } else {
                            extension.setWaitingContext(ctx);
                        }
                    }
                }
            }
            if (readyLatch != null) {
                readyLatch.countDown();
            }
            completeInitializationIfReady();
            telemetry.dispatch();
            if (unknownExtension) {
                ctx.response().setStatusCode(403)
                        .putHeader("Content-Type", "application/json")
                        .end("{\"errorMessage\":\"Unknown or missing Lambda-Extension-Identifier\"}");
            } else if (environmentFaulted) {
                sendExtensionFaulted(ctx);
            } else if (send204) {
                ctx.response().setStatusCode(204).end();
            } else if (toDispatch != null) {
                sendExtensionEvent(ctx, toDispatch);
            }
            // else: parked — notifyExtensionsOfInvoke()/stop() will dispatch this ctx later.
        });

        // POST /extension/init/error, /extension/exit/error — an extension reports it can't
        // continue. Floci doesn't restart the execution environment on this (unlike real AWS);
        // it's enough to unregister the extension so future event fan-out skips it.
        router.post(EXTENSION_INIT_ERROR_PATH).handler(ctx -> handleExtensionFatalError(ctx, "init"));
        router.post(EXTENSION_EXIT_ERROR_PATH).handler(ctx -> handleExtensionFatalError(ctx, "exit"));

        router.put(TELEMETRY_PATH).handler(this::handleTelemetrySubscription);

        long deadline = System.currentTimeMillis() + 5000;
        tryListen(started, router, deadline);

        return started;
    }

    private void tryListen(CompletableFuture<Void> started, Router router, long deadline) {
        if (started.isDone()) return;
        httpServer = vertx.createHttpServer(new HttpServerOptions()
                .setMaxFormAttributeSize(-1)
                .setMaxHeaderSize(MAX_RUNTIME_API_HEADER_SIZE)
                // Real AWS's Runtime/Extensions API is plain HTTP/1.1. Vert.x defaults to
                // accepting an h2c upgrade, which the JDK HttpClient used in tests and by some
                // language runtimes opts into unless told otherwise. That multiplexes every
                // request from one client (e.g. an extension's register + its own /event/next
                // long-poll) onto a single connection/stream-set, so stop()'s close of that
                // connection can race a just-flushed response's HTTP/2 stream-completion
                // bookkeeping instead of tearing down an already-idle connection — see #2180.
                // Disabling h2c makes the client fall back to a plain HTTP/1.1 request
                // automatically (no client-side change needed) and matches AWS's actual wire
                // protocol.
                .setHttp2ClearTextEnabled(false));
        httpServer.connectionHandler(RequestTrailers::install);
        httpServer.requestHandler(router).listen(port, "0.0.0.0").onComplete(result -> {
            if (result.succeeded()) {
                LOG.infov("RuntimeApiServer started on port {0}", String.valueOf(port));
                started.complete(null);
            } else {
                if (System.currentTimeMillis() < deadline) {
                    LOG.debugv("RuntimeApiServer failed to bind on port {0}, retrying in 100ms...", String.valueOf(port));
                    httpServer.close().onComplete(ar -> vertx.setTimer(100, id -> tryListen(started, router, deadline)));
                } else {
                    LOG.errorv(result.cause(), "RuntimeApiServer failed to bind on port {0}", String.valueOf(port));
                    started.completeExceptionally(result.cause());
                }
            }
        });
    }

    /**
     * Mark the server stopped and settle all bookkeeping, without closing the underlying HTTP
     * server. Idempotent — repeated calls are no-ops.
     *
     * Runtime pollers already parked on {@code /invocation/next} stay parked; the caller is
     * expected to shut the container process down (docker stop → SIGTERM) before invoking
     * {@link #close()}, so those pollers are terminated by the container exit rather than by
     * a server-side response. Extensions parked on {@code /event/next} get a {@code Shutdown}
     * event (this is documented AWS behavior for the Extensions API). Pending and in-flight
     * invocations are completed with {@code ContainerStopped}.
     *
     * Call {@link #close()} afterward to release the port.
     */
    public void quiesce() {
        List<PendingInvocation> invocationsToFailContainerStopped;
        List<PendingInvocation> inFlightToFail;
        CompletableFuture<Void> writesFuture = new CompletableFuture<>();
        ExtensionEvent shutdown;

        synchronized (lock) {
            if (stopped) {
                return;
            }
            stopped = true;
            stopSignal.countDown();
            initialization.completeExceptionally(new IllegalStateException("Lambda execution environment stopped"));
            extensionWritesFlushed = writesFuture;

            shutdown = ExtensionEvent.shutdown(System.currentTimeMillis() + 2000, shutdownReason());
            endInterruptedInvokePhase();

            invocationsToFailContainerStopped = new ArrayList<>(pendingQueue);
            pendingQueue.clear();
            // Snapshot and clear inFlight inside the lock, atomic with stopped=true.
            // The dispatch guards in NEXT_PATH and enqueue()'s deferred callback rely on
            // this: once quiesce releases the lock, stopped=true implies inFlight is
            // empty, so a guard reading `stopped` cannot deliver an invocation whose
            // future quiesce is about to complete with ContainerStopped.
            inFlightToFail = new ArrayList<>(inFlight.values());
            inFlight.clear();
        }
        afterQuiesceStoppedFlagSet();

        // Extension SHUTDOWN writes go through the event loop; chain on end() rather
        // than the scheduled handler's return, because response.end() is async and the
        // bytes are not on the wire until its future completes. close() awaits
        // extensionWritesFlushed before dropping the httpServer (see #2142).
        //
        // Runtime pollers stay parked — no 204. They are terminated either by the
        // container process exiting on SIGTERM (the ContainerLauncher path, which
        // interleaves docker stop between quiesce and close) or by the httpServer
        // close itself (the stop() wrapper path); either matches real AWS Lambda's
        // teardown better than an undocumented 204 on /invocation/next would.
        telemetry.drain().thenRun(() -> notifyExtensionsOfShutdown(shutdown, writesFuture));

        // Fail queued invocations that were never consumed by /next.
        for (PendingInvocation pending : invocationsToFailContainerStopped) {
            pending.getResultFuture().complete(
                    new InvokeResult(200, "Unhandled", CONTAINER_STOPPED_PAYLOAD, null, pending.getRequestId()));
        }

        // Complete any in-flight invocations with error.
        for (PendingInvocation inv : inFlightToFail) {
            inv.getResultFuture().complete(
                    new InvokeResult(200, "Unhandled", CONTAINER_STOPPED_PAYLOAD, null, inv.getRequestId()));
        }
    }

    /** Sends SHUTDOWN to the extensions that wait for an event, and leaves it for the next poll of the others. */
    private void notifyExtensionsOfShutdown(ExtensionEvent shutdown, CompletableFuture<Void> writesFuture) {
        List<Supplier<Future<Void>>> extensionDispatches = new ArrayList<>();
        synchronized (lock) {
            shutdownEvent = shutdown;
            for (RegisteredExtension ext : extensions.values()) {
                if (!ext.isSubscribedTo(ExtensionEvent.Type.SHUTDOWN)) {
                    continue;
                }
                RoutingContext waitingCtx = ext.takeWaitingContext();
                if (waitingCtx != null) {
                    extensionDispatches.add(() -> {
                        if (waitingCtx.response().ended()) {
                            return Future.succeededFuture();
                        }
                        return sendExtensionEvent(waitingCtx, shutdown);
                    });
                } else {
                    ext.getPendingEvents().offer(shutdown);
                }
            }
        }
        if (extensionDispatches.isEmpty()) {
            writesFuture.complete(null);
            return;
        }
        AtomicInteger remainingWrites = new AtomicInteger(extensionDispatches.size());
        for (Supplier<Future<Void>> dispatch : extensionDispatches) {
            vertx.runOnContext(v -> dispatch.get().onComplete(ar -> {
                if (remainingWrites.decrementAndGet() == 0) {
                    writesFuture.complete(null);
                }
            }));
        }
    }

    /**
     * Close the underlying HTTP server, releasing the bound port. Idempotent — the returned
     * future resolves once the server has actually closed (first call) or immediately with
     * the same future (subsequent calls). Any parked runtime pollers are terminated by the
     * underlying channel closing.
     *
     * {@link #quiesce()} should be called first so that any registered extensions have the
     * chance to receive a Shutdown event before their sockets die.
     */
    public CompletableFuture<Void> close() {
        CompletableFuture<Void> closed;
        CompletableFuture<Void> awaitWrites;
        synchronized (lock) {
            if (closeFuture != null) {
                return closeFuture;
            }
            closed = new CompletableFuture<>();
            closeFuture = closed;
            // Await any extension SHUTDOWN writes quiesce() scheduled before closing
            // the httpServer, so their responses don't race the socket teardown.
            awaitWrites = extensionWritesFlushed != null
                    ? extensionWritesFlushed
                    : CompletableFuture.completedFuture(null);
        }

        Runnable closeServer = () -> {
            telemetry.close();
            if (httpServer != null) {
                httpServer.close().onComplete(ar -> {
                    if (ar.succeeded()) {
                        LOG.debugv("RuntimeApiServer on port {0} closed", String.valueOf(port));
                        closed.complete(null);
                    } else {
                        LOG.warnv(ar.cause(), "RuntimeApiServer on port {0} failed to close cleanly", String.valueOf(port));
                        closed.completeExceptionally(ar.cause());
                    }
                });
            } else {
                closed.complete(null);
            }
        };
        awaitWrites.whenComplete((v, err) -> closeServer.run());
        return closed;
    }

    /**
     * Convenience wrapper: {@link #quiesce()} then {@link #close()} back-to-back, matching the
     * pre-split single-step teardown. Callers that need to SIGTERM the container between the
     * quiesce and close phases (which is the AWS-faithful teardown) should call the two
     * methods directly rather than this wrapper.
     */
    public CompletableFuture<Void> stop() {
        quiesce();
        return close();
    }

    /**
     * Fan the INVOKE event out to every subscribed extension. Called from
     * {@link #sendInvocation(RoutingContext, PendingInvocation)}, i.e. at the moment the runtime
     * actually receives the invocation, not at enqueue() time. Nothing in the launch path waits for
     * an internal extension to register, so an extension registering from inside the runtime process
     * may not be in {@code extensions} yet when enqueue() runs; dispatching there dropped the event
     * entirely (see #2573).
     *
     * <p>{@code stopped} is read under the lock for the same reason sendInvocation()'s failure path
     * reads it: quiesce() may already have swept the extensions and queued SHUTDOWN, and an INVOKE
     * offered afterwards would be drained ahead of that SHUTDOWN by /extension/event/next.
     */
    private void notifyExtensionsOfInvoke(PendingInvocation invocation) {
        List<Runnable> dispatches = new ArrayList<>();
        synchronized (lock) {
            if (stopped) {
                onStoppedDispatchSkipped();
                return;
            }
            if (extensions.isEmpty()) {
                return;
            }
            ExtensionEvent event = ExtensionEvent.invoke(
                    invocation.getRequestId(), invocation.getDeadlineMs(), invocation.getFunctionArn());
            List<RegisteredExtension> notified = new ArrayList<>();
            for (RegisteredExtension ext : extensions.values()) {
                if (!ext.isSubscribedTo(ExtensionEvent.Type.INVOKE)) {
                    continue;
                }
                if (!faulted && ext.holdsInvocations()) {
                    notified.add(ext);
                }
                RoutingContext waitingCtx = ext.takeWaitingContext();
                if (waitingCtx != null) {
                    dispatches.add(() -> {
                        if (!waitingCtx.response().ended()) {
                            sendExtensionEvent(waitingCtx, event);
                        } else {
                            synchronized (lock) {
                                ext.getPendingEvents().offer(event);
                            }
                        }
                    });
                } else {
                    ext.getPendingEvents().offer(event);
                }
            }
            if (invokePhase != null && invokePhase.invocation() == invocation) {
                invokePhase.extensionsNotified(notified);
                settleInvokePhase();
            }
        }
        telemetry.dispatch();
        for (Runnable dispatch : dispatches) {
            vertx.runOnContext(v -> dispatch.run());
        }
    }

    public CompletableFuture<InvokeResult> enqueue(PendingInvocation invocation) {
        boolean rejected;
        byte[] rejectionPayload = null;
        RoutingContext waitingCtxForInvocation = null;

        synchronized (lock) {
            // A condemned environment (an extension reported init/exit error) refuses new work the
            // same way a stopping one does. Without this the invocation is queued to a runtime that
            // will never be given it, and the caller hangs until the function timeout rather than
            // failing fast. Read inside the lock alongside `stopped` so the accept/reject decision
            // stays a single atomic step.
            rejected = stopped || faulted;
            if (rejected && faulted) {
                // A genuine runtime fault (init error or process exit) beats plain `stopped`: the
                // caller gets the runtime's actual reported error rather than the generic
                // CONTAINER_STOPPED_PAYLOAD used for an unfaulted, intentional quiesce().
                rejectionPayload = fatalRuntimeErrorPayload;
            }
            if (!rejected) {
                waitingCtxForInvocation = waitingContexts.poll();
                if (waitingCtxForInvocation == null) {
                    pendingQueue.offer(invocation);
                } else {
                    // Move to inFlight under the same lock so a concurrent quiesce()
                    // sweep sees it — otherwise the invocation escapes both queues and
                    // the caller hangs until the function deadline.
                    inFlight.put(invocation.getRequestId(), invocation);
                }
            }
        }

        if (rejected) {
            byte[] payload = rejectionPayload != null ? rejectionPayload : CONTAINER_STOPPED_PAYLOAD;
            invocation.getResultFuture().complete(
                    new InvokeResult(200, "Unhandled", payload, null, invocation.getRequestId()));
            return invocation.getResultFuture();
        }

        if (waitingCtxForInvocation != null) {
            final RoutingContext waitingCtx = waitingCtxForInvocation;
            vertx.runOnContext(v -> {
                beforeEnqueueDeferredDispatch();
                // Two things could have changed between enqueue()'s lock release and
                // this deferred dispatch reaching the event loop:
                //   1. quiesce() may have run — atomic with clearing inFlight and
                //      completing the caller's future with ContainerStopped. Skip.
                //   2. The parked client may have disconnected — the ctx is ended and
                //      writing to it would fail. Requeue for the next /next poller
                //      and drop this stale inFlight entry (the next poller will re-put
                //      the invocation into inFlight under its own lock).
                //
                // Read waitingCtx.response().ended() ONCE, under the lock, so the
                // dispatch/requeue decision is committed atomically. Reading it a
                // second time outside the lock (as the code did previously) let a
                // disconnect between the two reads produce a stranded inFlight entry:
                // the inside-lock read saw !ended → no requeue; the outside-lock read
                // saw ended → no send; neither branch fired.
                boolean shouldDispatch;
                synchronized (lock) {
                    if (stopped) {
                        onStoppedDispatchSkipped();
                        return;
                    }
                    if (waitingCtx.response().ended()) {
                        pendingQueue.offer(invocation);
                        inFlight.remove(invocation.getRequestId());
                        shouldDispatch = false;
                    } else {
                        shouldDispatch = true;
                    }
                }
                afterEnqueueDispatchLockReleased(waitingCtx);
                if (shouldDispatch) {
                    sendInvocation(waitingCtx, invocation);
                }
            });
        }
        return invocation.getResultFuture();
    }

    /**
     * True if {@code headerValue} — the comma-separated {@code Lambda-Extension-Accept-Feature}
     * list an extension sends at registration — opts into {@code feature}. Matching is
     * case-insensitive and tolerant of surrounding whitespace; a null/blank header opts into
     * nothing.
     */
    private static boolean acceptsFeature(String headerValue, String feature) {
        if (headerValue == null || headerValue.isBlank()) {
            return false;
        }
        for (String candidate : headerValue.split(",")) {
            if (candidate.trim().equalsIgnoreCase(feature)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Handles {@code POST /runtime/invocation/{requestId}/error}: the runtime reports that the
     * handler itself failed (an uncaught exception, {@code callback(err)}, a response Lambda
     * could not marshal, ...).
     *
     * <p>Always completes with {@code FunctionError: Unhandled} - real AWS reports that for
     * every one of these regardless of runtime or error shape. The {@code
     * Lambda-Runtime-Function-Error-Type} header this used to be keyed on does not decide it
     * (see #3314): the Python and Node.js RICs don't even send that header on this path, and
     * the Java RIC's own vocabulary ({@code Runtime.UserException}, {@code
     * Runtime.BadFunctionCode}) is coincidentally what an earlier, narrower
     * {@code contains("Runtime")} heuristic here keyed on. {@code Handled} is a legacy value
     * current runtimes never produce.
     */
    private void handleInvocationError(RoutingContext ctx) {
        String requestId = ctx.pathParam("requestId");
        PendingInvocation invocation = takeInFlight(requestId, InvokePhase::handlerFailed);
        if (invocation != null) {
            byte[] payload = ctx.body().buffer() != null ? ctx.body().buffer().getBytes() : new byte[0];
            invocation.getResultFuture().complete(new InvokeResult(200, "Unhandled", payload, null, requestId));
        }
        sendStatusOk(ctx);
    }

    /**
     * Handles {@code POST /runtime/init/error}: the runtime reports a failed initialization
     * (module not importable, handler missing, a syntax error, an exception raised at import
     * time) and exits without ever calling {@code NEXT_PATH}. There is therefore no in-flight
     * invocation to fail - the one that triggered this cold start is still sitting in {@code
     * pendingQueue} - and the environment is condemned the same way an extension init/exit
     * error condemns it (see {@link #faulted}'s doc): the runtime process is gone, so nothing
     * will ever answer a {@code /next} poll on this container again.
     */
    private void handleInitError(RoutingContext ctx) {
        byte[] payload = ctx.body().buffer() != null ? ctx.body().buffer().getBytes() : new byte[0];
        LOG.warnv("Lambda runtime reported init error on port {0}", String.valueOf(port));

        String reportedType = ctx.request().getHeader(FUNCTION_ERROR_TYPE_TRAILER);
        String errorType = reportedType != null && REPORTED_ERROR_TYPE.matcher(reportedType).matches()
                ? reportedType : "Runtime.Unknown";

        List<PendingInvocation> stranded;
        synchronized (lock) {
            faulted = true;
            faultErrorType = errorType;
            telemetry.recordInitFailed(errorType);
            endInvokePhase(InvokePhase.ERROR, errorType);
            initialization.completeExceptionally(new IllegalStateException("Lambda runtime initialization failed"));
            // Retained for a possible later enqueue(): the invocation that triggered this cold
            // start may not exist yet (see fatalRuntimeErrorPayload's doc), in which case
            // `stranded` below is empty and this is the only place the real error survives.
            fatalRuntimeErrorPayload = payload;
            stranded = new ArrayList<>(pendingQueue);
            pendingQueue.clear();
            stranded.addAll(inFlight.values());
            inFlight.clear();
        }
        telemetry.drain();
        for (PendingInvocation invocation : stranded) {
            invocation.getResultFuture().complete(
                    new InvokeResult(200, "Unhandled", payload, null, invocation.getRequestId()));
        }
        sendStatusOk(ctx);
    }

    /**
     * Hands a streamed response to the invocation's {@link ResponseStreamListener} chunk by chunk and
     * completes the invocation only when the stream ends, so the function's timeout and its
     * container stay held for the whole stream. A response that is not streamed, or one for an
     * invocation without a listener, goes on to the buffered handler.
     */
    private void handleStreamedResponse(RoutingContext ctx) {
        String requestId = ctx.pathParam("requestId");
        PendingInvocation invocation;
        synchronized (lock) {
            invocation = inFlight.get(requestId);
            if (invokePhase != null && invokePhase.isFor(requestId)) {
                invokePhase.responseStarted();
            }
        }
        ResponseStreamListener listener = invocation == null ? null : invocation.getResponseStreamListener();
        if (listener == null || !"streaming".equalsIgnoreCase(ctx.request().getHeader(RESPONSE_MODE_HEADER))) {
            ctx.next();
            return;
        }
        listener.onStart(ctx.request().getHeader("Content-Type"));
        AtomicLong producedBytes = new AtomicLong();
        ctx.request().handler(chunk -> {
            producedBytes.addAndGet(chunk.length());
            listener.onChunk(chunk.getBytes());
        });
        ctx.request().exceptionHandler(e -> {
            LOG.warnv("Streamed response of invocation {0} broke off: {1}", requestId, e.getMessage());
            listener.onFailure("Runtime.TruncatedResponse", null);
            completeStreamedResponse(requestId, producedBytes.get());
        });
        ctx.request().endHandler(v -> {
            HttpHeaders trailers = RequestTrailers.take(ctx.request().connection());
            if (trailers != null && trailers.contains(FUNCTION_ERROR_TYPE_TRAILER)) {
                listener.onFailure(trailers.get(FUNCTION_ERROR_TYPE_TRAILER),
                        decodeErrorBody(requestId, trailers.get(FUNCTION_ERROR_BODY_TRAILER)));
            }
            completeStreamedResponse(requestId, producedBytes.get());
            sendStatusOk(ctx);
        });
    }

    private String decodeErrorBody(String requestId, String encoded) {
        if (encoded == null) {
            return null;
        }
        try {
            return new String(Base64.getDecoder().decode(encoded), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            LOG.warnv("Error body trailer of invocation {0} is not base64: {1}", requestId, e.getMessage());
            return null;
        }
    }

    private void completeStreamedResponse(String requestId, long producedBytes) {
        PendingInvocation invocation = takeInFlight(requestId, phase -> phase.responded(producedBytes));
        if (invocation != null) {
            invocation.getResultFuture().complete(new InvokeResult(200, null, new byte[0], null, requestId));
        }
    }

    /**
     * Takes the invocation the runtime answered off the in-flight list, recording the answer in its Invoke phase
     * before the caller can see it. Both happen under the lock, so {@link #quiesce()} finds either the invocation or
     * its answer.
     */
    private PendingInvocation takeInFlight(String requestId, Consumer<InvokePhase> answer) {
        PendingInvocation invocation;
        synchronized (lock) {
            invocation = inFlight.remove(requestId);
            if (invocation != null && invokePhase != null && invokePhase.isFor(requestId)) {
                answer.accept(invokePhase);
                settleInvokePhase();
            }
        }
        return invocation;
    }

    /**
     * Opens the Invoke phase just before the runtime gets the invocation. One that is sent again, because the
     * runtime went away before the first write, keeps its phase.
     */
    private void beginInvokePhase(PendingInvocation invocation) {
        synchronized (lock) {
            telemetry.recordInitFinished();
            if (stopped || extensions.isEmpty()
                    || (invokePhase != null && invokePhase.invocation() == invocation)) {
                return;
            }
            endInvokePhase(InvokePhase.SUCCESS, null);
            if (extensions.values().stream().anyMatch(RegisteredExtension::holdsInvocations)) {
                invocation.holdEnvironment();
            }
            invokePhase = telemetry.recordInvokeStart(invocation);
        }
        telemetry.dispatch();
    }

    /** The runtime asked for its next invocation, which ends its part of the one it answered. Called under the lock. */
    private void recordRuntimeDone() {
        if (invokePhase != null && invokePhase.hasResponse() && !invokePhase.isRuntimeDone()) {
            telemetry.record(invokePhase.runtimeDone(InvokePhase.SUCCESS, null));
            settleInvokePhase();
        }
    }

    /**
     * Frees the environment, and ends the Invoke phase, as soon as each is due. A phase that ran past its deadline is
     * left for {@link #quiesce()} to end as timed out, which follows at once. Called under the lock.
     */
    private void settleInvokePhase() {
        if (invokePhase == null) {
            return;
        }
        if (invokePhase.isEnvironmentFree()) {
            invokePhase.invocation().releaseEnvironment();
        }
        if (invokePhase.isOver() && !invokePhase.invocation().isTimedOut()) {
            endInvokePhase(faulted ? InvokePhase.ERROR : InvokePhase.SUCCESS, faultErrorType);
        }
    }

    /**
     * Ends the Invoke phase whatever it still waits for. The outcome is also that of a runtime that has not asked
     * for its next invocation, even if it answered this one, as in {@code handleReset} of the
     * <a href="https://github.com/aws/aws-lambda-runtime-interface-emulator/blob/develop/internal/lambda/rapid/handlers.go">
     * Runtime Interface Emulator</a>. Called under the lock.
     */
    private void endInvokePhase(String status, String errorType) {
        if (invokePhase == null) {
            return;
        }
        if (!invokePhase.isRuntimeDone()) {
            telemetry.record(invokePhase.runtimeDone(status, errorType));
        }
        telemetry.record(invokePhase.report(status, errorType));
        invokePhase.invocation().releaseEnvironment();
        invokePhase = null;
    }

    /** Ends the Invoke phase of an environment that is being stopped. Called under the lock. */
    private void endInterruptedInvokePhase() {
        if (invokePhase == null) {
            return;
        }
        if (invokePhase.invocation().isTimedOut()) {
            endInvokePhase(InvokePhase.TIMEOUT, null);
        } else if (faulted) {
            endInvokePhase(InvokePhase.ERROR, faultErrorType);
        } else if (invokePhase.hasResponse()) {
            endInvokePhase(InvokePhase.SUCCESS, null);
        } else {
            endInvokePhase(InvokePhase.FAILURE, "Sandbox.Failure");
        }
    }

    /** One of the reasons the Extensions API documents for a SHUTDOWN event. Called under the lock. */
    private String shutdownReason() {
        if (invokePhase != null && invokePhase.invocation().isTimedOut()) {
            return "timeout";
        }
        return faulted ? "failure" : "spindown";
    }

    /**
     * Handles {@code PUT /telemetry}. AWS takes subscriptions only while the environment initializes. Floci
     * delivers over HTTP, to a container it reaches directly; for anything else it answers the 202 AWS documents
     * for local testing environments, which extensions take as "carry on without telemetry".
     */
    private void handleTelemetrySubscription(RoutingContext ctx) {
        String identifier = ctx.request().getHeader(EXTENSION_ID_HEADER);
        if (identifier == null || identifier.isBlank()) {
            sendError(ctx, 403, "Extension.MissingExtensionIdentifier", "Missing Lambda-Extension-Identifier header");
            return;
        }
        RegisteredExtension extension;
        synchronized (lock) {
            extension = extensions.get(identifier);
        }
        if (faulted) {
            sendExtensionFaulted(ctx);
            return;
        }
        if (extension == null) {
            sendError(ctx, 403, "Extension.UnknownExtensionIdentifier", "Unknown extension " + identifier);
            return;
        }
        if (!telemetry.acceptsSubscriptions()) {
            sendSubscriptionsClosed(ctx);
            return;
        }
        TelemetrySubscription subscription;
        try {
            subscription = TelemetrySubscription.parse(ctx.body().asString());
        } catch (TelemetrySubscription.InvalidSubscriptionException e) {
            sendError(ctx, 400, "ValidationError", e.getMessage());
            return;
        }
        if (!telemetry.isEnabled() || !subscription.overHttp()) {
            sendTelemetryNotSupported(ctx, extension);
            return;
        }
        String address = ctx.request().remoteAddress().hostAddress();
        telemetry.isOwnAddress(address).onSuccess(own -> {
            if (!own) {
                sendTelemetryNotSupported(ctx, extension);
                return;
            }
            switch (telemetry.subscribe(extension, subscription, address)) {
                case SUBSCRIBED -> {
                    telemetry.dispatch();
                    LOG.infov("Extension {0} subscribed to telemetry {1} on port {2}", extension.getName(),
                            subscription.types(), String.valueOf(subscription.port()));
                    ctx.response().setStatusCode(200).putHeader("Content-Type", "application/json").end("\"OK\"");
                }
                case CLOSED -> sendSubscriptionsClosed(ctx);
                case TOO_MANY -> sendError(ctx, 403, "Telemetry.TooManySubscriptions",
                        "Telemetry API subscription limit (" + ExtensionTelemetry.MAX_SUBSCRIPTIONS + ") reached");
            }
        });
    }

    private void sendTelemetryNotSupported(RoutingContext ctx, RegisteredExtension extension) {
        LOG.warnv("Extension {0} gets no telemetry: Floci delivers it over HTTP only, to Docker containers it "
                + "reaches by their own address", extension.getName());
        sendError(ctx, 202, "Telemetry.NotSupported", "Telemetry API is not supported");
    }

    private void sendSubscriptionsClosed(RoutingContext ctx) {
        sendError(ctx, 403, "Telemetry.SubscriptionClosed", "Telemetry API subscription is closed");
    }

    private static void sendError(RoutingContext ctx, int status, String errorType, String errorMessage) {
        ctx.response()
                .setStatusCode(status)
                .putHeader("Content-Type", "application/json")
                .end(new JsonObject().put("errorType", errorType).put("errorMessage", errorMessage).encode());
    }

    private void sendStatusOk(RoutingContext ctx) {
        ctx.response()
                .setStatusCode(202)
                .putHeader("Content-Type", "application/json")
                .end(STATUS_OK_BODY);
    }

    private void sendInvocation(RoutingContext ctx, PendingInvocation invocation) {
        beforeSendInvocationWrite(invocation.getRequestId());
        invocation.prepareForDispatch();
        beginInvokePhase(invocation);
        // Invariant: callers put the invocation in inFlight under the lock before
        // dispatching, so no inFlight.put here.
        byte[] payload = invocation.getPayload();
        String body = (payload != null && payload.length > 0)
              ? new String(payload)
              : "{}";
        // Vert.x reports a client-side disconnect two ways: setStatusCode/putHeader
        // throw synchronously if the response is already ended, .end() returns a
        // failed Future if the socket dies mid-flush. Funnel both into one handler.
        Future<Void> write;
        try {
            HttpServerResponse response = ctx.response()
                    .setStatusCode(200)
                    .putHeader("Content-Type", "application/json")
                    .putHeader("Lambda-Runtime-Aws-Request-Id", invocation.getRequestId())
                    .putHeader("Lambda-Runtime-Invoked-Function-Arn", invocation.getFunctionArn())
                    .putHeader("Lambda-Runtime-Deadline-Ms", String.valueOf(invocation.getDeadlineMs()));
            if (invocation.getClientContext() != null) {
                response.putHeader("Lambda-Runtime-Client-Context", invocation.getClientContext());
            }
            if (invocation.getTraceId() != null) {
                response.putHeader("Lambda-Runtime-Trace-Id", invocation.getTraceId());
            }
            write = response.end(body);
        } catch (IllegalStateException alreadyEnded) {
            write = Future.failedFuture(alreadyEnded);
        }
        // Gated on the successful write: onFailure below requeues the invocation, and a fan-out
        // before the write would emit a second INVOKE for the same requestId on redelivery.
        write.onSuccess(v -> {
            invocation.markDispatched();
            notifyExtensionsOfInvoke(invocation);
        });
        write.onFailure(err -> {
            // Requeue for the next /next poller; mirrors enqueue()'s ctx-ended branch.
            // Skip if quiesce() beat us — it already swept inFlight and settled the
            // future with ContainerStopped.
            synchronized (lock) {
                if (stopped) {
                    return;
                }
                pendingQueue.offer(invocation);
                inFlight.remove(invocation.getRequestId());
            }
        });
    }

    private Future<Void> sendExtensionEvent(RoutingContext ctx, ExtensionEvent event) {
        JsonObject body = new JsonObject().put("eventType", event.getType().name());
        if (event.getType() == ExtensionEvent.Type.INVOKE) {
            body.put("requestId", event.getRequestId())
                    .put("invokedFunctionArn", event.getFunctionArn())
                    .put("deadlineMs", event.getDeadlineMs());
        } else {
            body.put("shutdownReason", event.getShutdownReason())
                    .put("deadlineMs", event.getDeadlineMs());
        }
        return ctx.response()
                .setStatusCode(200)
                .putHeader("Content-Type", "application/json")
                .putHeader(EXTENSION_EVENT_ID_HEADER, UUID.randomUUID().toString())
                .end(body.encode());
    }

    /**
     * Response for any Extensions API call made after an extension reported an init/exit error.
     * AWS makes the fault terminal for the whole environment — no further extension call succeeds
     * — so this is a hard error rather than the 204 used for an orderly shutdown, which an
     * extension is entitled to read as "nothing right now, poll again".
     */
    private void sendExtensionFaulted(RoutingContext ctx) {
        ctx.response()
                .setStatusCode(500)
                .putHeader("Content-Type", "application/json")
                .end("{\"errorType\":\"Extension.SandboxFaulted\","
                        + "\"errorMessage\":\"Execution environment condemned by an extension "
                        + "init/exit error\"}");
    }

    /**
     * Called by {@code ContainerLauncher}'s Docker exit watcher when the container's main
     * process has died - a stray {@code sys.exit}/{@code process.exit}/{@code System.exit} in
     * the handler, or any other crash - detected from outside the runtime, since a dead
     * process obviously cannot report anything itself through {@code /runtime/invocation/
     * {id}/error}. Without this, a crash left every pending/in-flight invocation waiting out
     * the full function timeout to be told {@code Function.TimedOut}, instead of the real
     * {@code Runtime.ExitError} AWS reports immediately (see #3314).
     *
     * <p>Condemns the environment like an extension init/exit error or a runtime init error
     * does: this container must never be pooled or reused, its main process is gone.
     *
     * <p>A no-op when {@code stopped} or already {@code faulted}: an intentional teardown
     * calls {@code quiesce()} (which sets {@code stopped}) before the container is actually
     * stopped/removed, so the exit event this same teardown causes must not be reinterpreted
     * as a crash.
     */
    public void handleRuntimeProcessExited(int exitCode) {
        List<PendingInvocation> stranded;
        synchronized (lock) {
            if (stopped || faulted) {
                return;
            }
            faulted = true;
            faultErrorType = RUNTIME_EXIT_ERROR;
            telemetry.recordInitFailed(RUNTIME_EXIT_ERROR);
            endInvokePhase(InvokePhase.ERROR, RUNTIME_EXIT_ERROR);
            initialization.completeExceptionally(new IllegalStateException("Lambda runtime exited: " + exitCode));
            // Retained for a possible later enqueue(): the invocation that would have hit this
            // container may not exist yet (see fatalRuntimeErrorPayload's doc), so this generic,
            // requestId-free payload is built here rather than only per-stranded-invocation below.
            fatalRuntimeErrorPayload = buildRuntimeExitErrorPayload(
                    "Runtime exited with error: exit status " + exitCode);
            stranded = new ArrayList<>(pendingQueue);
            pendingQueue.clear();
            stranded.addAll(inFlight.values());
            inFlight.clear();
        }
        telemetry.drain();
        if (!stranded.isEmpty()) {
            LOG.warnv("Lambda runtime process on port {0} exited unexpectedly (status {1}) "
                            + "with {2} invocation(s) pending",
                    String.valueOf(port), String.valueOf(exitCode), String.valueOf(stranded.size()));
        }
        for (PendingInvocation invocation : stranded) {
            String message = "RequestId: " + invocation.getRequestId()
                    + " Error: Runtime exited with error: exit status " + exitCode;
            invocation.getResultFuture().complete(new InvokeResult(
                    200, "Unhandled", buildRuntimeExitErrorPayload(message), null, invocation.getRequestId()));
        }
    }

    private static byte[] buildRuntimeExitErrorPayload(String message) {
        return new JsonObject()
                .put("errorType", RUNTIME_EXIT_ERROR)
                .put("errorMessage", message)
                .encode()
                .getBytes(StandardCharsets.UTF_8);
    }

    private void handleExtensionFatalError(RoutingContext ctx, String phase) {
        String identifier = ctx.request().getHeader(EXTENSION_ID_HEADER);
        String errorType = ctx.request().getHeader(EXTENSION_ERROR_TYPE_HEADER);

        // Validate before mutating anything. Retiring the execution environment is destructive and
        // unrecoverable, so a malformed report must not trigger it — otherwise a caller that got
        // the contract wrong silently kills a healthy container and the 202 tells them it worked.
        // AWS requires Lambda-Extension-Function-Error-Type on both error endpoints, and rejects
        // an unknown identifier rather than treating it as a fatal report.
        if (identifier == null || identifier.isBlank()) {
            ctx.response().setStatusCode(403)
                    .putHeader("Content-Type", "application/json")
                    .end("{\"errorMessage\":\"Unknown or missing Lambda-Extension-Identifier\"}");
            return;
        }
        if (errorType == null || errorType.isBlank()) {
            ctx.response().setStatusCode(400)
                    .putHeader("Content-Type", "application/json")
                    .end("{\"errorMessage\":\"Missing Lambda-Extension-Function-Error-Type header\"}");
            return;
        }

        RegisteredExtension removed;
        List<PendingInvocation> strandedInvocations;
        List<RoutingContext> strandedPollers;
        List<RoutingContext> strandedExtensionPollers;
        synchronized (lock) {
            removed = extensions.remove(identifier);
            if (removed == null) {
                // Unknown identifier: reject without condemning. Answered outside the lock below.
                strandedInvocations = List.of();
                strandedPollers = List.of();
                strandedExtensionPollers = List.of();
            } else {
                // Set under the lock alongside the unregistration so both land as one atomic
                // change.
                faulted = true;
                faultErrorType = errorType;
                telemetry.recordInitFailed(errorType);
                if (invokePhase != null) {
                    invokePhase.abandonExtensions();
                    settleInvokePhase();
                }
                initialization.completeExceptionally(new IllegalStateException("Lambda extension initialization failed"));

                // Anything already queued or parked would otherwise wait forever, since the guards
                // in enqueue()/NEXT_PATH now refuse to move work through a condemned environment.
                // Drain both here so callers fail fast instead of hanging until the function
                // timeout.
                strandedInvocations = new ArrayList<>(pendingQueue);
                pendingQueue.clear();
                strandedPollers = new ArrayList<>(waitingContexts);
                waitingContexts.clear();

                // Sibling extensions parked on /event/next need the same treatment, and for the
                // same reason: the faulted guard in that handler means nothing will ever wake
                // them, so without this their long-poll stays open until stop() eventually runs
                // — up to a full function timeout away. Mirrors the extensions.values() sweep in
                // stop(); harmless with a single extension, but a second one hangs without it.
                strandedExtensionPollers = new ArrayList<>();
                for (RegisteredExtension ext : extensions.values()) {
                    RoutingContext waitingCtx = ext.takeWaitingContext();
                    if (waitingCtx != null) {
                        strandedExtensionPollers.add(waitingCtx);
                    }
                }
            }
        }

        if (removed == null) {
            LOG.warnv("Unknown extension identifier {0} reported {1} error on port {2}; ignoring",
                    identifier, phase, String.valueOf(port));
            ctx.response().setStatusCode(403)
                    .putHeader("Content-Type", "application/json")
                    .end("{\"errorMessage\":\"Unknown or missing Lambda-Extension-Identifier\"}");
            return;
        }

        telemetry.drain();
        LOG.warnv("Extension {0} ({1}) reported {2} error ({3}) on port {4}; "
                        + "retiring execution environment",
                removed.getName(), identifier, phase, errorType, String.valueOf(port));

        for (PendingInvocation stranded : strandedInvocations) {
            stranded.getResultFuture().complete(
                    new InvokeResult(200, "Unhandled", CONTAINER_STOPPED_PAYLOAD, null, stranded.getRequestId()));
        }
        for (RoutingContext poller : strandedPollers) {
            vertx.runOnContext(v -> {
                if (!poller.response().ended()) {
                    poller.response().setStatusCode(204).end();
                }
            });
        }
        // Reuses the same 500 that /event/next returns to any extension polling after a fault,
        // rather than inventing a separate response for the already-parked case: AWS specifies
        // that the environment is terminal but not what an open long-poll receives, so matching
        // the behaviour we already ship is the conservative choice.
        for (RoutingContext poller : strandedExtensionPollers) {
            vertx.runOnContext(v -> {
                if (!poller.response().ended()) {
                    sendExtensionFaulted(poller);
                }
            });
        }

        ctx.response()
                .setStatusCode(202)
                .putHeader("Content-Type", "application/json")
                .end(STATUS_OK_BODY);
    }
}
