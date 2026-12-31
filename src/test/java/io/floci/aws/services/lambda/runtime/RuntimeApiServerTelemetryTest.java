package io.floci.aws.services.lambda.runtime;

import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.lambda.model.PendingInvocation;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testutil.FreePorts;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The Telemetry API, and the Invoke phase that lasts until the extensions are done. */
@Timeout(30)
@ResourceLock(ParallelLocks.PORTS)
class RuntimeApiServerTelemetryTest {

    private static final String LOOPBACK = "127.0.0.1";
    private static final String FUNCTION_ARN = "arn:aws:lambda:us-east-1:000000000000:function:probe-fn";
    private static final int NEVER_MS = 30_000;

    private Vertx vertx;
    private RuntimeApiServer server;
    private HttpClient client;
    private ExtensionApiClient extensions;
    private FakeTelemetryListener listener;
    private String base;
    private volatile Runnable onceStopped = () -> { };

    @BeforeEach
    void setUp() throws Exception {
        vertx = Vertx.vertx();
        int port = FreePorts.applicationPort();
        base = "http://" + LOOPBACK + ":" + port;
        server = new RuntimeApiServer(vertx, port) {
            @Override
            protected void afterQuiesceStoppedFlagSet() {
                onceStopped.run();
            }
        };
        server.start().get(5, TimeUnit.SECONDS);
        client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(2)).build();
        extensions = new ExtensionApiClient(client, server);
        listener = new FakeTelemetryListener();
    }

    @AfterEach
    void tearDown() throws Exception {
        server.stop().get(5, TimeUnit.SECONDS);
        client.shutdownNow();
        listener.close();
        vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    @Test
    void aSubscriberGetsTheInitEventsFromBeforeAndAfterItSubscribed() throws Exception {
        enableTelemetry(false, LOOPBACK);
        server.markContainerStarted();
        server.expectExtensions(1);
        String extension = extensions.register("probe", "INVOKE", "SHUTDOWN");

        HttpResponse<String> subscribed = subscribe(extension, 25, "platform");
        assertEquals(200, subscribed.statusCode());
        assertEquals("\"OK\"", subscribed.body());
        runtimeNext();
        await().until(() -> server.hasRuntimePolled());
        extensions.next(extension);

        JsonObject report = listener.awaitRecord("platform.initReport");
        assertEquals(List.of("platform.initStart", "platform.telemetrySubscription", "platform.initRuntimeDone",
                "platform.extension", "platform.initReport"), listener.types());
        assertEquals("success", report.getString("status"));
        assertTrue(report.getJsonObject("metrics").getDouble("durationMs") >= 0);
        JsonObject start = listener.awaitRecord("platform.initStart");
        assertEquals("on-demand", start.getString("initializationType"));
        assertEquals("init", start.getString("phase"));
        assertEquals("probe-fn", start.getString("functionName"));
        assertEquals("$LATEST", start.getString("functionVersion"));
        JsonObject subscription = listener.awaitRecord("platform.telemetrySubscription");
        assertEquals("probe", subscription.getString("name"));
        assertEquals("Subscribed", subscription.getString("state"));
        assertEquals(new JsonArray().add("platform"), subscription.getJsonArray("types"));
        JsonObject ready = listener.awaitRecord("platform.extension");
        assertEquals("Ready", ready.getString("state"));
        assertEquals(new JsonArray().add("INVOKE").add("SHUTDOWN"), ready.getJsonArray("events"));
    }

    @Test
    void theCallerAnswersFirstAndTheEnvironmentIsFreeOnceTheExtensionIsDone() throws Exception {
        String extension = initialize("INVOKE");
        CompletableFuture<HttpResponse<String>> event = extensions.pollNext(extension);
        PendingInvocation invocation = invoke("req-1", 10_000);
        assertEquals("req-1", json(event).getString("requestId"));

        respond("req-1", "{\"ok\":true}");

        InvokeResult result = invocation.getResultFuture().get(5, TimeUnit.SECONDS);
        assertEquals("{\"ok\":true}", new String(result.getPayload(), StandardCharsets.UTF_8));
        CompletableFuture<Void> environmentFree = invocation.awaitEnvironmentFree();
        assertFalse(environmentFree.isDone(), "the extension is still working");

        runtimeNext();
        JsonObject runtimeDone = listener.awaitRecord("platform.runtimeDone");
        assertEquals("req-1", runtimeDone.getString("requestId"));
        assertEquals("success", runtimeDone.getString("status"));
        assertEquals(11, runtimeDone.getJsonObject("metrics").getInteger("producedBytes"));
        assertEquals(List.of("responseLatency", "responseDuration", "runtimeOverhead"), spanNames(runtimeDone));
        assertFalse(environmentFree.isDone(), "runtimeDone must not wait for, nor stand for, the extension");
        assertFalse(listener.types().contains("platform.report"));

        extensions.next(extension);

        environmentFree.get(5, TimeUnit.SECONDS);
        JsonObject report = listener.awaitRecord("platform.report");
        assertEquals("req-1", report.getString("requestId"));
        assertEquals("success", report.getString("status"));
        JsonObject metrics = report.getJsonObject("metrics");
        assertEquals(256, metrics.getInteger("memorySizeMB"));
        assertEquals(256, metrics.getInteger("maxMemoryUsedMB"));
        assertEquals((long) Math.ceil(metrics.getDouble("durationMs")), metrics.getLong("billedDurationMs"));
        assertTrue(metrics.containsKey("initDurationMs"), "the first invocation reports the init");
        assertEquals(List.of("extensionOverhead"), spanNames(report));
        JsonObject start = listener.awaitRecord("platform.start");
        assertEquals("$LATEST", start.getString("version"));
        assertEquals("Root=1-2-3", start.getJsonObject("tracing").getString("value"));
    }

    @Test
    void aWarmInvocationReportsNoInitDuration() throws Exception {
        String extension = initialize("INVOKE");
        extensions.next(extension);
        completeInvocation("req-1", extension);

        completeInvocation("req-2", extension);

        await().until(() -> records("platform.report").size() == 2);
        assertTrue(records("platform.report").getFirst().getJsonObject("metrics").containsKey("initDurationMs"));
        assertFalse(records("platform.report").getLast().getJsonObject("metrics").containsKey("initDurationMs"));
        assertEquals(List.of("req-1", "req-2"),
                records("platform.start").stream().map(start -> start.getString("requestId")).toList());
    }

    @Test
    void withoutExtensionsTheEnvironmentIsFreeWithTheResponse() throws Exception {
        enableTelemetry(false, LOOPBACK);
        server.expectExtensions(0);
        PendingInvocation invocation = invoke("req-1", 10_000);

        respond("req-1", "{}");

        invocation.getResultFuture().get(5, TimeUnit.SECONDS);
        assertTrue(invocation.awaitEnvironmentFree().isDone());
    }

    @Test
    void anExtensionThatDoesNotTakeInvokeEventsHoldsNothing() throws Exception {
        String extension = initialize("SHUTDOWN");
        extensions.pollNext(extension);
        PendingInvocation invocation = invoke("req-1", 10_000);

        respond("req-1", "{}");

        invocation.getResultFuture().get(5, TimeUnit.SECONDS);
        assertTrue(invocation.awaitEnvironmentFree().isDone());
        runtimeNext();
        listener.awaitRecord("platform.report");
    }

    @Test
    void anExtensionThatNeverAsksAgainHoldsTheEnvironmentUntilTheDeadline() throws Exception {
        String extension = initialize("INVOKE", "SHUTDOWN");
        CompletableFuture<HttpResponse<String>> event = extensions.pollNext(extension);
        PendingInvocation invocation = invoke("req-1", 700);
        json(event);
        respond("req-1", "{}");
        assertNull(invocation.getResultFuture().get(5, TimeUnit.SECONDS).getFunctionError());

        CompletableFuture<Void> environmentFree = invocation.awaitEnvironmentFree();
        ExecutionException deadline = assertThrows(ExecutionException.class,
                () -> environmentFree.get(5, TimeUnit.SECONDS));
        assertInstanceOf(TimeoutException.class, deadline.getCause());
        runtimeNext();
        listener.awaitRecord("platform.runtimeDone");
        server.quiesce();

        assertEquals("timeout", listener.awaitRecord("platform.report").getString("status"));
        assertEquals("success", listener.awaitRecord("platform.runtimeDone").getString("status"));
        JsonObject shutdown = json(extensions.next(extension));
        assertEquals("SHUTDOWN", shutdown.getString("eventType"));
    }

    @Test
    void extensionsDoneAfterTheDeadlineDoNotFreeTheEnvironment() throws Exception {
        String extension = initialize("INVOKE", "SHUTDOWN");
        CompletableFuture<HttpResponse<String>> event = extensions.pollNext(extension);
        PendingInvocation invocation = invoke("req-1", 700);
        json(event);
        respond("req-1", "{}");
        assertNull(invocation.getResultFuture().get(5, TimeUnit.SECONDS).getFunctionError());
        runtimeNext();
        listener.awaitRecord("platform.runtimeDone");
        await().until(() -> System.currentTimeMillis() > invocation.getDeadlineMs());

        CompletableFuture<HttpResponse<String>> shutdown = extensions.pollNext(extension);

        assertTrue(invocation.awaitEnvironmentFree().isCompletedExceptionally());
        assertTrue(invocation.isTimedOut());
        server.quiesce();
        assertEquals("timeout", json(shutdown).getString("shutdownReason"));
        assertEquals("timeout", listener.awaitRecord("platform.report").getString("status"));
    }

    @Test
    void aRuntimeThatNeverAnswersIsReportedAsTimedOut() throws Exception {
        String extension = initialize("INVOKE", "SHUTDOWN");
        CompletableFuture<HttpResponse<String>> event = extensions.pollNext(extension);
        PendingInvocation invocation = invoke("req-1", 300);
        json(event);
        CompletableFuture<HttpResponse<String>> shutdown = extensions.pollNext(extension);
        assertThrows(ExecutionException.class, () -> invocation.getResultFuture().get(5, TimeUnit.SECONDS));

        server.quiesce();

        assertEquals("timeout", json(shutdown).getString("shutdownReason"));
        assertEquals("timeout", listener.awaitRecord("platform.runtimeDone").getString("status"));
        assertEquals("timeout", listener.awaitRecord("platform.report").getString("status"));
    }

    @Test
    void anExtensionWhoseProcessEndedIsNotWaitedFor() throws Exception {
        String extension = initialize("INVOKE");
        CompletableFuture<HttpResponse<String>> event = extensions.pollNext(extension);
        PendingInvocation invocation = invoke("req-1", 10_000);
        json(event);
        respond("req-1", "{}");
        CompletableFuture<Void> environmentFree = invocation.awaitEnvironmentFree();
        assertFalse(environmentFree.isDone());

        server.extensionExited("probe");

        environmentFree.get(5, TimeUnit.SECONDS);
        PendingInvocation next = invoke("req-2", 10_000);
        respond("req-2", "{}");
        next.getResultFuture().get(5, TimeUnit.SECONDS);
        assertTrue(next.awaitEnvironmentFree().isDone());
    }

    @Test
    void anExtensionThatReportsAnExitErrorIsNotWaitedFor() throws Exception {
        String extension = initialize("INVOKE");
        CompletableFuture<HttpResponse<String>> event = extensions.pollNext(extension);
        PendingInvocation invocation = invoke("req-1", 10_000);
        json(event);
        respond("req-1", "{}");
        CompletableFuture<Void> environmentFree = invocation.awaitEnvironmentFree();
        assertFalse(environmentFree.isDone());

        send(request("/2020-01-01/extension/exit/error").header("Lambda-Extension-Identifier", extension)
                .header("Lambda-Extension-Function-Error-Type", "Extension.Broken")
                .POST(HttpRequest.BodyPublishers.ofString("{}")));

        environmentFree.get(5, TimeUnit.SECONDS);
        server.quiesce();
        JsonObject report = listener.awaitRecord("platform.report");
        assertEquals("error", report.getString("status"));
        assertEquals("Extension.Broken", report.getString("errorType"));
    }

    @Test
    void anExtensionThatFailsAfterTheRuntimeIsDoneFailsTheReport() throws Exception {
        String extension = initialize("INVOKE");
        CompletableFuture<HttpResponse<String>> event = extensions.pollNext(extension);
        PendingInvocation invocation = invoke("req-1", 10_000);
        json(event);
        respond("req-1", "{}");
        runtimeNext();
        assertEquals("success", listener.awaitRecord("platform.runtimeDone").getString("status"));

        send(request("/2020-01-01/extension/exit/error").header("Lambda-Extension-Identifier", extension)
                .header("Lambda-Extension-Function-Error-Type", "Extension.Broken")
                .POST(HttpRequest.BodyPublishers.ofString("{}")));

        JsonObject report = listener.awaitRecord("platform.report");
        assertEquals("error", report.getString("status"));
        assertEquals("Extension.Broken", report.getString("errorType"));
        assertNull(invocation.getResultFuture().get(5, TimeUnit.SECONDS).getFunctionError());
    }

    @Test
    void aRuntimeThatCrashesAfterItsResponseIsReportedAsAnError() throws Exception {
        String extension = initialize("INVOKE");
        CompletableFuture<HttpResponse<String>> event = extensions.pollNext(extension);
        PendingInvocation invocation = invoke("req-1", 10_000);
        json(event);
        respond("req-1", "{}");

        server.handleRuntimeProcessExited(1);

        for (String type : List.of("platform.runtimeDone", "platform.report")) {
            JsonObject record = listener.awaitRecord(type);
            assertEquals("error", record.getString("status"));
            assertEquals("Runtime.ExitError", record.getString("errorType"));
        }
        assertNull(invocation.getResultFuture().get(5, TimeUnit.SECONDS).getFunctionError());
    }

    @Test
    void anAnswerThatArrivesWhileTheEnvironmentStopsHasOneOutcome() throws Exception {
        String extension = initialize("INVOKE");
        CompletableFuture<HttpResponse<String>> event = extensions.pollNext(extension);
        PendingInvocation invocation = new PendingInvocation("req-1", "{}".getBytes(StandardCharsets.UTF_8),
                System.currentTimeMillis() + 10_000, FUNCTION_ARN, new CompletableFuture<>()) {
            private boolean answered;

            /** The server asks for this while it stops, with its lock held, so the answer arrives in between. */
            @Override
            public boolean isTimedOut() {
                if (!answered) {
                    answered = true;
                    client.sendAsync(request("/2018-06-01/runtime/invocation/req-1/error")
                                    .POST(HttpRequest.BodyPublishers.ofString("{\"errorType\":\"Late\"}")).build(),
                            HttpResponse.BodyHandlers.ofString());
                    await().until(RuntimeApiServerTelemetryTest::anAnswerWaitsForTheLock);
                }
                return super.isTimedOut();
            }
        };
        server.enqueue(invocation);
        json(event);

        server.quiesce();

        InvokeResult result = invocation.getResultFuture().get(5, TimeUnit.SECONDS);
        assertEquals("ContainerStopped", new JsonObject(new String(result.getPayload(), StandardCharsets.UTF_8))
                .getString("errorType"));
        assertEquals("failure", listener.awaitRecord("platform.runtimeDone").getString("status"));
    }

    @Test
    void aRuntimeThatCrashesIsReportedAtOnce() throws Exception {
        String extension = initialize(NEVER_MS, "INVOKE");
        CompletableFuture<HttpResponse<String>> event = extensions.pollNext(extension);
        PendingInvocation invocation = invoke("req-1", 10_000);
        json(event);

        server.handleRuntimeProcessExited(1);

        assertEquals("Unhandled", invocation.getResultFuture().get(5, TimeUnit.SECONDS).getFunctionError());
        assertTrue(invocation.awaitEnvironmentFree().isDone());
        for (String type : List.of("platform.runtimeDone", "platform.report")) {
            JsonObject record = listener.awaitRecord(type);
            assertEquals("error", record.getString("status"));
            assertEquals("Runtime.ExitError", record.getString("errorType"));
        }
    }

    @Test
    void aHandlerErrorEndsTheRuntimesPartNormally() throws Exception {
        String extension = initialize("INVOKE");
        extensions.pollNext(extension);
        PendingInvocation invocation = invoke("req-1", 10_000);

        send(request("/2018-06-01/runtime/invocation/req-1/error")
                .POST(HttpRequest.BodyPublishers.ofString("{\"errorMessage\":\"boom\"}")));
        runtimeNext();

        assertEquals("Unhandled", invocation.getResultFuture().get(5, TimeUnit.SECONDS).getFunctionError());
        JsonObject runtimeDone = listener.awaitRecord("platform.runtimeDone");
        assertEquals("success", runtimeDone.getString("status"));
        assertEquals(0, runtimeDone.getJsonObject("metrics").getInteger("producedBytes"));
        assertTrue(runtimeDone.getJsonArray("spans").isEmpty());
    }

    @Test
    void anInitErrorIsReportedAtOnce() throws Exception {
        enableTelemetry(false, LOOPBACK);
        server.expectExtensions(1);
        String extension = extensions.register("probe", "INVOKE");
        assertEquals(200, subscribe(extension, NEVER_MS, "platform").statusCode());

        send(request("/2018-06-01/runtime/init/error")
                .header("Lambda-Runtime-Function-Error-Type", "Runtime.ImportModuleError")
                .POST(HttpRequest.BodyPublishers.ofString("{}")));

        for (String type : List.of("platform.initRuntimeDone", "platform.initReport")) {
            JsonObject record = listener.awaitRecord(type);
            assertEquals("error", record.getString("status"));
            assertEquals("Runtime.ImportModuleError", record.getString("errorType"));
        }
    }

    @Test
    void aListenerThatRefusesEverythingDoesNotSlowAnInvocation() throws Exception {
        listener.refuseNext(Integer.MAX_VALUE);
        String extension = initialize("INVOKE");
        await().until(() -> !listener.batches().isEmpty());
        extensions.next(extension);

        PendingInvocation invocation = completeInvocation("req-1", extension);

        assertNull(invocation.getResultFuture().get(5, TimeUnit.SECONDS).getFunctionError());
        invocation.awaitEnvironmentFree().get(5, TimeUnit.SECONDS);
    }

    @Test
    void theLastEventsArriveBeforeTheShutdownEvent() throws Exception {
        String extension = initialize(NEVER_MS, "SHUTDOWN");
        CompletableFuture<HttpResponse<String>> shutdown = extensions.pollNext(extension);
        server.recordFunctionLog("last words");
        CompletableFuture<Boolean> deliveredBefore = shutdown.thenApply(ignored ->
                listener.types().contains("function"));

        server.quiesce();

        assertTrue(server.awaitShutdownNotified(5_000));
        assertTrue(deliveredBefore.get(5, TimeUnit.SECONDS));
        assertEquals("spindown", json(shutdown).getString("shutdownReason"));
    }

    @Test
    void anExtensionThatAsksWhileTheLastEventsGoOutWaitsForTheShutdownEvent() throws Exception {
        String extension = initialize(NEVER_MS, "SHUTDOWN");
        server.recordFunctionLog("last words");
        AtomicReference<CompletableFuture<Boolean>> deliveredBefore = new AtomicReference<>();
        AtomicReference<CompletableFuture<HttpResponse<String>>> shutdown = new AtomicReference<>();
        onceStopped = () -> {
            shutdown.set(extensions.pollNext(extension));
            deliveredBefore.set(shutdown.get().thenApply(ignored -> listener.types().contains("function")));
        };

        server.quiesce();

        JsonObject event = json(shutdown.get());
        assertEquals("SHUTDOWN", event.getString("eventType"));
        assertEquals("spindown", event.getString("shutdownReason"));
        assertTrue(deliveredBefore.get().get(5, TimeUnit.SECONDS));
    }

    @Test
    void awaitStopped_endsOnceTheServerStops() throws Exception {
        assertFalse(server.awaitStopped(1));

        server.quiesce();

        assertTrue(server.awaitStopped(1));
    }

    @Test
    void initLogsThatNoLongerFitAreReportedToALaterSubscriber() throws Exception {
        enableTelemetry(false, LOOPBACK);
        server.markContainerStarted();
        server.expectExtensions(1);
        for (String line : List.of("a", "b", "c")) {
            server.recordFunctionLog(line.repeat(100_000));
        }
        server.recordFunctionLog("d".repeat(300_000));
        String extension = extensions.register("probe", "INVOKE");

        assertEquals(200, subscribe(extension, 25, "platform", "function").statusCode());

        JsonObject dropped = listener.awaitRecord("platform.logsDropped");
        assertEquals(2, dropped.getInteger("droppedRecords"));
        assertTrue(dropped.getInteger("droppedBytes") > 400_000);
        listener.awaitRecord("platform.initStart");
        assertEquals(List.of("b", "c"), listener.events().stream()
                .filter(event -> "function".equals(event.getString("type")))
                .map(event -> event.getString("record").substring(0, 1)).toList());
    }

    @Test
    void logLinesOfAJsonFunctionAreObjects() throws Exception {
        enableTelemetry(true, LOOPBACK);
        server.expectExtensions(1);
        String extension = extensions.register("probe", "INVOKE");
        assertEquals(200, subscribe(extension, 25, "function", "extension").statusCode());

        server.recordFunctionLog("{\"level\":\"INFO\",\"message\":\"hello\"}");
        server.recordFunctionLog("{not json");
        server.recordExtensionLog("plain");

        await().until(() -> listener.events().size() == 3);
        assertEquals("INFO", listener.events().get(0).getJsonObject("record").getString("level"));
        assertEquals("{not json", listener.events().get(1).getString("record"));
        assertEquals("extension", listener.events().get(2).getString("type"));
        assertEquals("plain", listener.events().get(2).getString("record"));
    }

    @Test
    void theOldestSchemaKeepsJsonLogLinesAsStrings() throws Exception {
        enableTelemetry(true, LOOPBACK);
        server.expectExtensions(1);
        String extension = extensions.register("probe", "INVOKE");
        assertEquals(200, telemetry(extension, subscription("2022-07-01", listenerUri(), 25, "function"))
                .statusCode());

        server.recordFunctionLog("{\"level\":\"INFO\"}");

        await().until(() -> listener.events().size() == 1);
        assertEquals("{\"level\":\"INFO\"}", listener.events().getFirst().getString("record"));
    }

    @Test
    void subscribingTwiceToTheSameListenerDeliversEveryEventOnce() throws Exception {
        enableTelemetry(false, LOOPBACK);
        server.expectExtensions(1);
        String extension = extensions.register("probe", "INVOKE");
        assertEquals(200, subscribe(extension, 25, "function").statusCode());
        assertEquals(200, subscribe(extension, 25, "function").statusCode());

        server.recordFunctionLog("once");

        await().during(Duration.ofMillis(300)).until(() -> listener.events().size() == 1);
    }

    @Test
    void anEnvironmentTakesALimitedNumberOfSubscriptions() throws Exception {
        enableTelemetry(false, LOOPBACK);
        String extension = extensions.register("probe", "INVOKE");
        for (int i = 0; i < ExtensionTelemetry.MAX_SUBSCRIPTIONS; i++) {
            assertEquals(200, subscribeTo(extension, "/" + i).statusCode());
        }

        HttpResponse<String> refused = subscribeTo(extension, "/one-more");

        assertEquals(403, refused.statusCode());
        assertEquals(new JsonObject().put("errorType", "Telemetry.TooManySubscriptions")
                        .put("errorMessage", "Telemetry API subscription limit (10) reached"),
                new JsonObject(refused.body()));
        assertEquals(200, subscribeTo(extension, "/3").statusCode(), "replacing one stays possible");
    }

    @Test
    void aSubscriptionAfterInitIsRefused() throws Exception {
        String extension = initialize("INVOKE");
        extensions.next(extension);
        listener.awaitRecord("platform.initReport");

        HttpResponse<String> late = subscribe(extension, 25, "function");

        assertEquals(403, late.statusCode());
        assertEquals("Telemetry.SubscriptionClosed", new JsonObject(late.body()).getString("errorType"));
    }

    @Test
    void aMalformedSubscriptionIsAValidationError() throws Exception {
        enableTelemetry(false, LOOPBACK);
        String extension = extensions.register("probe", "INVOKE");

        HttpResponse<String> refused = telemetry(extension,
                subscription("2022-07-01", "http://sandbox.localdomain", 1000));

        assertEquals(400, refused.statusCode());
        assertEquals(new JsonObject().put("errorType", "ValidationError")
                        .put("errorMessage", "URI port is not provided; types should not be empty"),
                new JsonObject(refused.body()));
    }

    @Test
    void aSubscriptionNeedsARegisteredExtension() throws Exception {
        enableTelemetry(false, LOOPBACK);

        HttpResponse<String> unknown = subscribe("no-such-id", 25, "function");
        HttpResponse<String> missing = send(request("/2022-07-01/telemetry")
                .PUT(HttpRequest.BodyPublishers.ofString("{}")));

        assertEquals(403, unknown.statusCode());
        assertEquals("Extension.UnknownExtensionIdentifier", new JsonObject(unknown.body()).getString("errorType"));
        assertEquals(403, missing.statusCode());
        assertEquals("Extension.MissingExtensionIdentifier", new JsonObject(missing.body()).getString("errorType"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"another address", "tcp", "no container"})
    void whatFlociCannotDeliverToIsAcceptedWithoutTelemetry(String reason) throws Exception {
        if (!"no container".equals(reason)) {
            enableTelemetry(false, "another address".equals(reason) ? "172.17.0.2" : LOOPBACK);
        }
        String extension = extensions.register("probe", "INVOKE");

        HttpResponse<String> response = "tcp".equals(reason)
                ? telemetry(extension, "{\"schemaVersion\":\"2022-07-01\",\"types\":[\"function\"],"
                        + "\"destination\":{\"protocol\":\"TCP\",\"port\":" + listener.port() + "}}")
                : subscribe(extension, 25, "function");
        server.recordFunctionLog("unseen");

        assertEquals(202, response.statusCode());
        assertEquals("Telemetry.NotSupported", new JsonObject(response.body()).getString("errorType"));
        await().during(Duration.ofMillis(300)).until(() -> listener.batches().isEmpty());
    }

    private void enableTelemetry(boolean jsonLogs, String containerAddress) {
        server.enableTelemetry(new TelemetrySource("probe-fn", "$LATEST", 256, false, jsonLogs,
                () -> Set.of(containerAddress)));
    }

    private String initialize(String... events) throws Exception {
        return initialize(25, events);
    }

    /** Registers and subscribes an extension. Its first {@code /event/next} is left to the test. */
    private String initialize(int timeoutMs, String... events) throws Exception {
        enableTelemetry(false, LOOPBACK);
        server.markContainerStarted();
        server.expectExtensions(1);
        String extension = extensions.register("probe", events);
        assertEquals(200, subscribe(extension, timeoutMs, "platform", "function").statusCode());
        runtimeNext();
        await().until(() -> server.waitingContextsSize() == 1);
        return extension;
    }

    /** Hands the parked runtime an invocation, or starts a poll for it when none is parked. */
    private PendingInvocation invoke(String requestId, long timeoutMs) throws Exception {
        if (server.waitingContextsSize() == 0) {
            runtimeNext();
            await().until(() -> server.waitingContextsSize() > 0);
        }
        PendingInvocation invocation = new PendingInvocation(requestId, "{}".getBytes(StandardCharsets.UTF_8),
                System.currentTimeMillis() + timeoutMs, FUNCTION_ARN, new CompletableFuture<>());
        invocation.setTraceId("Root=1-2-3");
        server.enqueue(invocation);
        invocation.getDispatchedFuture().get(5, TimeUnit.SECONDS);
        return invocation;
    }

    /** Runs a whole invocation with an extension that is parked before it and after it. */
    private PendingInvocation completeInvocation(String requestId, String extension) throws Exception {
        await().until(() -> server.isExtensionParked(extension));
        PendingInvocation invocation = invoke(requestId, 10_000);
        await().until(() -> !server.isExtensionParked(extension));
        respond(requestId, "{}");
        runtimeNext();
        extensions.next(extension);
        invocation.awaitEnvironmentFree().get(5, TimeUnit.SECONDS);
        await().until(() -> server.waitingContextsSize() == 1);
        return invocation;
    }

    /** Whether the server has read an answer of the runtime and is blocked on taking its invocation. */
    private static boolean anAnswerWaitsForTheLock() {
        return Thread.getAllStackTraces().entrySet().stream()
                .filter(thread -> thread.getKey().getState() == Thread.State.BLOCKED)
                .flatMap(thread -> Arrays.stream(thread.getValue()))
                .anyMatch(frame -> frame.getClassName().equals(RuntimeApiServer.class.getName())
                        && frame.getMethodName().equals("takeInFlight"));
    }

    private HttpResponse<String> subscribe(String extension, int timeoutMs, String... types) throws Exception {
        return telemetry(extension, subscription("2022-12-13", listenerUri(), timeoutMs, types));
    }

    private HttpResponse<String> subscribeTo(String extension, String path) throws Exception {
        return telemetry(extension, subscription("2022-12-13", listenerUri() + path, 25, "function"));
    }

    private HttpResponse<String> telemetry(String extension, String body) throws Exception {
        return send(request("/2022-07-01/telemetry").header("Lambda-Extension-Identifier", extension)
                .PUT(HttpRequest.BodyPublishers.ofString(body)));
    }

    private String listenerUri() {
        return "http://sandbox.localdomain:" + listener.port();
    }

    private static String subscription(String schemaVersion, String uri, int timeoutMs, String... types) {
        return new JsonObject()
                .put("schemaVersion", schemaVersion)
                .put("types", new JsonArray(List.of(types)))
                .put("buffering", new JsonObject().put("timeoutMs", timeoutMs))
                .put("destination", new JsonObject().put("protocol", "HTTP").put("URI", uri))
                .encode();
    }

    private CompletableFuture<HttpResponse<String>> runtimeNext() {
        return client.sendAsync(request("/2018-06-01/runtime/invocation/next").GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private void respond(String requestId, String payload) throws Exception {
        assertEquals(202, send(request("/2018-06-01/runtime/invocation/" + requestId + "/response")
                .POST(HttpRequest.BodyPublishers.ofString(payload))).statusCode());
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create(base + path));
    }

    private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static JsonObject json(CompletableFuture<HttpResponse<String>> response) throws Exception {
        return new JsonObject(response.get(5, TimeUnit.SECONDS).body());
    }

    private List<JsonObject> records(String type) {
        return listener.events().stream().filter(event -> type.equals(event.getString("type")))
                .map(event -> event.getJsonObject("record")).toList();
    }

    private static List<String> spanNames(JsonObject record) {
        return record.getJsonArray("spans").stream().map(span -> ((JsonObject) span).getString("name")).toList();
    }
}
