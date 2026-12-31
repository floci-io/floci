package io.floci.aws.services.lambda.runtime;

import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.lambda.model.PendingInvocation;
import io.floci.aws.services.lambda.model.ResponseStreamListener;
import io.floci.aws.testing.ParallelLocks;
import io.vertx.core.Context;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@ResourceLock(ParallelLocks.PORTS)
class RuntimeApiServerTest {

    private Vertx vertx;
    private RuntimeApiServer server;
    private int port;
    private HttpClient httpClient;

    @BeforeEach
    void setUp() throws Exception {
        vertx = Vertx.vertx();
        port = findFreePort();
        server = new RuntimeApiServer(vertx, port);
        server.start().get(5, TimeUnit.SECONDS);
        httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    @AfterEach
    void tearDown() throws Exception {
        server.stop().get(5, TimeUnit.SECONDS);
        httpClient.close();
        // Await the close rather than firing it and moving on: Vertx.close() is asynchronous, so
        // an unawaited call lets the next test's setUp() create a new Vertx and bind a port while
        // this one's event loops and server sockets are still tearing down. Across a class with
        // stress tests that stand up hundreds of servers, that backlog surfaces as BindException
        // or a start() timeout in an unrelated test's setUp().
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    /**
     * Polls until at least {@code count} runtime pollers have parked in the server's
     * {@code waitingContexts}. Replaces Thread.sleep-based waits so tests don't guess
     * how long the client-side TCP connect + server-side park sequence takes.
     */
    private void awaitWaitingContexts(int count) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            if (server.waitingContextsSize() >= count) return;
            Thread.sleep(10);
        }
        throw new AssertionError(
                "expected at least " + count + " parked /next poller(s); got "
                        + server.waitingContextsSize());
    }

    @Test
    @Timeout(10)
    void nextEndpoint_firstPollEndsTheInitPhase() throws Exception {
        assertFalse(server.hasRuntimePolled());

        httpClient.sendAsync(HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/2018-06-01/runtime/invocation/next"))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        awaitWaitingContexts(1);

        assertTrue(server.hasRuntimePolled());
    }

    @Test
    @Timeout(15)
    void nextEndpoint_blocksUntilInvocationArrives() throws Exception {
        PendingInvocation invocation = new PendingInvocation(
                "req-1", "{\"key\":\"value\"}".getBytes(), System.currentTimeMillis() + 60_000,
                "arn:aws:lambda:us-east-1:000000000000:function:test",
                new CompletableFuture<>());

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/2018-06-01/runtime/invocation/next"))
                .GET()
                .build();

        CompletableFuture<HttpResponse<String>> asyncResponse =
                httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofString());
        awaitWaitingContexts(1);
        assertFalse(asyncResponse.isDone(), "GET /next must wait for an invocation");

        server.enqueue(invocation);
        HttpResponse<String> response = asyncResponse.get(5, TimeUnit.SECONDS);

        assertEquals(200, response.statusCode());
        assertEquals("req-1", response.headers().firstValue("Lambda-Runtime-Aws-Request-Id").orElse(""));
        assertTrue(response.body().contains("key"));
    }

    @Test
    @Timeout(10)
    void nextEndpoint_emitsClientContextHeaderOnlyWhenPresent() throws Exception {
        String clientContext = "{\"custom\":{\"traceparent\":\"00-abc-def-01\"}}";
        PendingInvocation withContext = new PendingInvocation(
                "req-ctx", "{}".getBytes(), System.currentTimeMillis() + 60_000,
                "arn:aws:lambda:us-east-1:000000000000:function:test",
                new CompletableFuture<>());
        withContext.setClientContext(clientContext);
        server.enqueue(withContext);

        HttpRequest next = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/2018-06-01/runtime/invocation/next"))
                .GET().build();
        HttpResponse<String> first = httpClient.send(next, HttpResponse.BodyHandlers.ofString());
        assertEquals(clientContext, first.headers().firstValue("Lambda-Runtime-Client-Context").orElse(null));

        server.enqueue(new PendingInvocation(
                "req-noctx", "{}".getBytes(), System.currentTimeMillis() + 60_000,
                "arn:aws:lambda:us-east-1:000000000000:function:test",
                new CompletableFuture<>()));
        HttpResponse<String> second = httpClient.send(next, HttpResponse.BodyHandlers.ofString());
        assertTrue(second.headers().firstValue("Lambda-Runtime-Client-Context").isEmpty());
    }

    @Test
    @Timeout(10)
    void nextEndpoint_emitsTraceIdHeaderOnlyWhenPresent() throws Exception {
        String traceId = "Root=1-6af70000-0000000000000000000000aa;Parent=00000000000000a1;Sampled=1";
        PendingInvocation withTrace = new PendingInvocation(
                "req-trace", "{}".getBytes(), System.currentTimeMillis() + 60_000,
                "arn:aws:lambda:us-east-1:000000000000:function:test",
                new CompletableFuture<>());
        withTrace.setTraceId(traceId);
        server.enqueue(withTrace);

        HttpRequest next = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/2018-06-01/runtime/invocation/next"))
                .GET().build();
        HttpResponse<String> first = httpClient.send(next, HttpResponse.BodyHandlers.ofString());
        assertEquals(traceId, first.headers().firstValue("Lambda-Runtime-Trace-Id").orElse(null));

        server.enqueue(new PendingInvocation(
                "req-notrace", "{}".getBytes(), System.currentTimeMillis() + 60_000,
                "arn:aws:lambda:us-east-1:000000000000:function:test",
                new CompletableFuture<>()));
        HttpResponse<String> second = httpClient.send(next, HttpResponse.BodyHandlers.ofString());
        assertTrue(second.headers().firstValue("Lambda-Runtime-Trace-Id").isEmpty());
    }

    @Test
    @Timeout(10)
    void nextEndpoint_startsDeadlineWhenInvocationIsDispatched() throws Exception {
        long queuedDeadline = System.currentTimeMillis() + 1_000;
        PendingInvocation invocation = new PendingInvocation(
                "req-deadline", "{}".getBytes(), queuedDeadline,
                "arn:aws:lambda:us-east-1:000000000000:function:test",
                new CompletableFuture<>());
        server.enqueue(invocation);

        Thread.sleep(300);
        HttpResponse<String> response = httpClient.send(HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port
                                + "/2018-06-01/runtime/invocation/next"))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());

        long advertisedDeadline = Long.parseLong(response.headers()
                .firstValue("Lambda-Runtime-Deadline-Ms").orElseThrow());
        assertTrue(advertisedDeadline >= queuedDeadline + 200,
                "queueing and cold-start time must not consume the handler timeout");
    }

    /**
     * Regression: an Invoke with no body (e.g. {@code aws lambda invoke} without
     * {@code --payload}) reaches the /next handler as a {@code byte[0]}, not
     * {@code null}. The server must still write a valid JSON body ({@code {}})
     * so the managed Node.js runtime's {@code JSON.parse(event)} doesn't throw
     * "Unexpected end of JSON input" before the handler runs.
     */
    @Test
    @Timeout(15)
    void nextEndpoint_emptyPayload_isDeliveredAsEmptyJsonObject() throws Exception {
        PendingInvocation invocation = new PendingInvocation(
                "req-empty", new byte[0], System.currentTimeMillis() + 60_000,
                "arn:aws:lambda:us-east-1:000000000000:function:test",
                new CompletableFuture<>());
        server.enqueue(invocation);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/2018-06-01/runtime/invocation/next"))
                .GET()
                .build();
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        assertEquals(200, response.statusCode());
        assertEquals("req-empty",
                response.headers().firstValue("Lambda-Runtime-Aws-Request-Id").orElse(""));
        assertEquals("{}", response.body(),
                "empty Invoke payload must be normalised to '{}' so JSON.parse() in the runtime succeeds");
    }

    @Test
    @Timeout(10)
    void nextEndpoint_parksWithNoResponse_thenReturns200WhenInvocationEnqueued() throws Exception {
        // AWS Runtime API spec: GET /next must park (no response) until an invocation
        // arrives — it must never return 204 during normal operation.
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/2018-06-01/runtime/invocation/next"))
                .GET()
                .build();
        CompletableFuture<HttpResponse<String>> asyncResponse =
                httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofString());

        awaitWaitingContexts(1);
        assertFalse(asyncResponse.isDone(), "GET /next should be parked, not returned");

        PendingInvocation invocation = new PendingInvocation(
                "req-parked", "{\"reactive\":true}".getBytes(),
                System.currentTimeMillis() + 60_000,
                "arn:aws:lambda:us-east-1:000000000000:function:test",
                new CompletableFuture<>());
        server.enqueue(invocation);

        HttpResponse<String> response = asyncResponse.get(2, TimeUnit.SECONDS);
        assertEquals(200, response.statusCode(), "GET /next must return 200 when invocation arrives");
        assertEquals("req-parked", response.headers().firstValue("Lambda-Runtime-Aws-Request-Id").orElse(""));
    }

    /**
     * The /error endpoint must return HTTP 202 with a {@code {"status":"OK"}} body, not
     * an empty body. The AWS .NET runtime client (Amazon.Lambda.RuntimeSupport)
     * deserializes the acknowledgement and crashes the runtime process with "Could not
     * deserialize the response body" when it is empty.
     */
    @Test
    @Timeout(15)
    void errorEndpoint_returns202WithStatusOkBody() throws Exception {
        PendingInvocation invocation = new PendingInvocation(
                "req-error", "{}".getBytes(), System.currentTimeMillis() + 60_000,
                "arn:aws:lambda:us-east-1:000000000000:function:test",
                new CompletableFuture<>());
        server.enqueue(invocation);

        // Deliver the invocation to a /next poller so it moves to inFlight.
        httpClient.send(HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/2018-06-01/runtime/invocation/next"))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());

        HttpResponse<String> response = httpClient.send(HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port
                                + "/2018-06-01/runtime/invocation/req-error/error"))
                        .header("Lambda-Runtime-Function-Error-Type", "Function.Handled")
                        .POST(HttpRequest.BodyPublishers.ofString(
                                "{\"errorMessage\":\"intentional failure\"}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(202, response.statusCode());
        assertEquals("application/json",
                response.headers().firstValue("Content-Type").orElse(""));
        assertEquals("OK", new JsonObject(response.body()).getString("status"),
                "/error must return a JSON ack body so the .NET runtime client can deserialize it");
    }

    /**
     * The /response acknowledgement carries the same {@code {"status":"OK"}} body as
     * /error so runtime clients that deserialize it succeed.
     */
    @Test
    @Timeout(15)
    void responseEndpoint_returns202WithStatusOkBody() throws Exception {
        PendingInvocation invocation = new PendingInvocation(
                "req-response", "{}".getBytes(), System.currentTimeMillis() + 60_000,
                "arn:aws:lambda:us-east-1:000000000000:function:test",
                new CompletableFuture<>());
        server.enqueue(invocation);

        httpClient.send(HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/2018-06-01/runtime/invocation/next"))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());

        HttpResponse<String> response = httpClient.send(HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port
                                + "/2018-06-01/runtime/invocation/req-response/response"))
                        .POST(HttpRequest.BodyPublishers.ofString("\"result\""))
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(202, response.statusCode());
        assertEquals("application/json",
                response.headers().firstValue("Content-Type").orElse(""));
        assertEquals("OK", new JsonObject(response.body()).getString("status"));
    }

    @Test
    @Timeout(10)
    void streamedResponseReachesTheListenerChunkByChunkAndCompletesAtTheEnd() throws Exception {
        List<String> chunks = new CopyOnWriteArrayList<>();
        AtomicReference<String> contentType = new AtomicReference<>();
        PendingInvocation invocation = streamingInvocation("req-stream", contentType, chunks);
        server.enqueue(invocation);
        pollNext();

        try (Socket socket = new Socket("localhost", port)) {
            OutputStream out = socket.getOutputStream();
            out.write(("POST /2018-06-01/runtime/invocation/req-stream/response HTTP/1.1\r\n"
                    + "Host: localhost\r\n"
                    + "Lambda-Runtime-Function-Response-Mode: streaming\r\n"
                    + "Content-Type: text/event-stream\r\n"
                    + "Transfer-Encoding: chunked\r\n\r\n"
                    + chunk("data: 1\n\n")).getBytes(StandardCharsets.UTF_8));
            out.flush();

            await().atMost(Duration.ofSeconds(5)).until(() -> chunks.size() == 1);
            assertEquals("text/event-stream", contentType.get());
            assertEquals("data: 1\n\n", chunks.get(0));
            assertFalse(invocation.getResultFuture().isDone());

            out.write((chunk("data: 2\n\n") + "0\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            out.flush();

            InvokeResult result = invocation.getResultFuture().get(5, TimeUnit.SECONDS);
            assertNull(result.getFunctionError());
            assertEquals("data: 1\n\ndata: 2\n\n", String.join("", chunks));
        }
    }

    @Test
    @Timeout(10)
    void bufferedResponseOfAnInvocationWithAListenerStaysInTheResult() throws Exception {
        List<String> chunks = new CopyOnWriteArrayList<>();
        PendingInvocation invocation = streamingInvocation("req-buffered", new AtomicReference<>(), chunks);
        server.enqueue(invocation);
        pollNext();

        httpClient.send(HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port
                                + "/2018-06-01/runtime/invocation/req-buffered/response"))
                        .POST(HttpRequest.BodyPublishers.ofString("\"result\""))
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        InvokeResult result = invocation.getResultFuture().get(5, TimeUnit.SECONDS);
        assertEquals("\"result\"", new String(result.getPayload(), StandardCharsets.UTF_8));
        assertTrue(chunks.isEmpty());
    }

    @Test
    @Timeout(10)
    void errorTrailersOfAStreamedResponseReachTheListener() throws Exception {
        List<String> failures = new CopyOnWriteArrayList<>();
        PendingInvocation invocation = failureRecordingInvocation("req-trailers", failures);
        server.enqueue(invocation);
        pollNext();

        try (Socket socket = new Socket("localhost", port)) {
            sendStreamedResponse(socket, "req-trailers", chunk("partial")
                    + "0\r\nLambda-Runtime-Function-Error-Type: RangeError\r\n"
                    + "Lambda-Runtime-Function-Error-Body: " + base64("{\"errorType\":\"RangeError\"}")
                    + "\r\n\r\n");

            InvokeResult result = invocation.getResultFuture().get(5, TimeUnit.SECONDS);
            assertNull(result.getFunctionError());
            assertEquals(List.of("RangeError|{\"errorType\":\"RangeError\"}"), failures);
        }
    }

    @Test
    @Timeout(10)
    void streamedResponseWithoutTrailersIsNotAFailure() throws Exception {
        List<String> failures = new CopyOnWriteArrayList<>();
        PendingInvocation invocation = failureRecordingInvocation("req-no-trailers", failures);
        server.enqueue(invocation);
        pollNext();

        try (Socket socket = new Socket("localhost", port)) {
            sendStreamedResponse(socket, "req-no-trailers", chunk("data") + "0\r\n\r\n");

            invocation.getResultFuture().get(5, TimeUnit.SECONDS);
            assertTrue(failures.isEmpty());
        }
    }

    @Test
    @Timeout(10)
    void trailersOfOneRequestAreNotSeenByTheNextOnTheSameConnection() throws Exception {
        List<String> firstFailures = new CopyOnWriteArrayList<>();
        List<String> secondFailures = new CopyOnWriteArrayList<>();
        PendingInvocation first = failureRecordingInvocation("req-first", firstFailures);
        server.enqueue(first);
        pollNext();

        try (Socket socket = new Socket("localhost", port)) {
            BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            sendStreamedResponse(socket, "req-first", chunk("a")
                    + "0\r\nLambda-Runtime-Function-Error-Type: Error\r\n\r\n");
            first.getResultFuture().get(5, TimeUnit.SECONDS);
            readResponse(in);

            PendingInvocation second = failureRecordingInvocation("req-second", secondFailures);
            server.enqueue(second);
            pollNext();
            sendStreamedResponse(socket, "req-second", chunk("b") + "0\r\n\r\n");
            second.getResultFuture().get(5, TimeUnit.SECONDS);
            readResponse(in);
        }
        assertEquals(List.of("Error|null"), firstFailures);
        assertTrue(secondFailures.isEmpty());
    }

    @Test
    @Timeout(10)
    void connectionClosedInTheMiddleOfAStreamedResponseIsATruncatedResponse() throws Exception {
        List<String> failures = new CopyOnWriteArrayList<>();
        PendingInvocation invocation = failureRecordingInvocation("req-cut", failures);
        server.enqueue(invocation);
        pollNext();

        try (Socket socket = new Socket("localhost", port)) {
            sendStreamedResponse(socket, "req-cut", chunk("partial"));
        }

        invocation.getResultFuture().get(5, TimeUnit.SECONDS);
        assertEquals(List.of("Runtime.TruncatedResponse|null"), failures);
    }

    private void sendStreamedResponse(Socket socket, String requestId, String body) throws IOException {
        OutputStream out = socket.getOutputStream();
        out.write(("POST /2018-06-01/runtime/invocation/" + requestId + "/response HTTP/1.1\r\n"
                + "Host: localhost\r\n"
                + "Lambda-Runtime-Function-Response-Mode: streaming\r\n"
                + "Trailer: Lambda-Runtime-Function-Error-Type, Lambda-Runtime-Function-Error-Body\r\n"
                + "Transfer-Encoding: chunked\r\n\r\n"
                + body).getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private static void readResponse(BufferedReader in) throws IOException {
        int length = 0;
        for (String line = in.readLine(); line != null && !line.isEmpty(); line = in.readLine()) {
            if (line.toLowerCase().startsWith("content-length:")) {
                length = Integer.parseInt(line.substring("content-length:".length()).trim());
            }
        }
        in.skip(length);
    }

    private static String base64(String text) {
        return Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }

    private PendingInvocation failureRecordingInvocation(String requestId, List<String> failures) {
        PendingInvocation invocation = streamingInvocation(requestId, new AtomicReference<>(), new ArrayList<>());
        ResponseStreamListener delegate = invocation.getResponseStreamListener();
        invocation.setResponseStreamListener(new ResponseStreamListener() {
            @Override
            public void onStart(String type) {
                delegate.onStart(type);
            }

            @Override
            public void onChunk(byte[] chunk) {
                delegate.onChunk(chunk);
            }

            @Override
            public void onFailure(String errorType, String errorBody) {
                failures.add(errorType + "|" + errorBody);
            }
        });
        return invocation;
    }

    private PendingInvocation streamingInvocation(String requestId, AtomicReference<String> contentType,
                                                  List<String> chunks) {
        PendingInvocation invocation = new PendingInvocation(
                requestId, "{}".getBytes(), System.currentTimeMillis() + 60_000,
                "arn:aws:lambda:us-east-1:000000000000:function:test",
                new CompletableFuture<>());
        invocation.setResponseStreamListener(new ResponseStreamListener() {
            @Override
            public void onStart(String type) {
                contentType.set(type);
            }

            @Override
            public void onChunk(byte[] chunk) {
                chunks.add(new String(chunk, StandardCharsets.UTF_8));
            }
        });
        return invocation;
    }

    private void pollNext() throws Exception {
        httpClient.send(HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/2018-06-01/runtime/invocation/next"))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static String chunk(String data) {
        return Integer.toHexString(data.getBytes(StandardCharsets.UTF_8).length) + "\r\n" + data + "\r\n";
    }

    /**
     * Regression for #3314: the Python and Node.js runtime interface clients never send
     * {@code Lambda-Runtime-Function-Error-Type} on {@code /invocation/{id}/error} at all, so
     * FunctionError must not depend on that header being present or on its value - it is
     * always {@code Unhandled}, matching AWS for every runtime.
     */
    @Test
    @Timeout(15)
    void errorEndpoint_reportsUnhandledEvenWithoutTheErrorTypeHeader() throws Exception {
        assertErrorEndpointReportsUnhandled("req-no-header", null);
    }

    /**
     * The Java RIC does send the header, with its own vocabulary ({@code
     * Runtime.UserException}); an earlier, narrower {@code contains("Runtime")} heuristic
     * happened to key on exactly that value. Must still be {@code Unhandled}.
     */
    @Test
    @Timeout(15)
    void errorEndpoint_reportsUnhandledWithARuntimeVocabularyHeader() throws Exception {
        assertErrorEndpointReportsUnhandled("req-runtime-header", "Runtime.UserException");
    }

    /**
     * A plain error type with no "Runtime" substring (e.g. a Python {@code ValueError}) used to
     * fall through the old heuristic to the legacy {@code Handled} value. AWS reports
     * {@code Unhandled} regardless.
     */
    @Test
    @Timeout(15)
    void errorEndpoint_reportsUnhandledWithAPlainErrorTypeHeader() throws Exception {
        assertErrorEndpointReportsUnhandled("req-plain-header", "ValueError");
    }

    @ParameterizedTest
    @ValueSource(ints = {8192, 1024 * 1024 - 1})
    @Timeout(15)
    void errorEndpoint_acceptsGoRuntimeXrayCauseHeaders(int headerBytes) throws Exception {
        String cause = "{\"message\":\"" + "x".repeat(headerBytes - 14) + "\"}";
        assertEquals(headerBytes, cause.length());
        assertErrorEndpointReportsUnhandled("req-xray-header", "Runtime.UserException", cause);
    }

    @Test
    @Timeout(15)
    void errorEndpoint_rejectsHeadersBeyondItsBudgetWithoutConsumingInvocation() throws Exception {
        String requestId = "req-oversized-header";
        String payload = "{\"errorMessage\":\"original failure\",\"errorType\":\"X\"}";
        CompletableFuture<InvokeResult> resultFuture = new CompletableFuture<>();
        server.enqueue(new PendingInvocation(requestId, "{}".getBytes(), System.currentTimeMillis() + 60_000,
                "arn:aws:lambda:us-east-1:000000000000:function:test", resultFuture));
        HttpResponse<String> next = httpClient.send(HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/2018-06-01/runtime/invocation/next"))
                .GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, next.statusCode());
        URI error = URI.create("http://localhost:" + port + "/2018-06-01/runtime/invocation/" + requestId + "/error");

        HttpResponse<String> rejected = httpClient.send(HttpRequest.newBuilder(error)
                .header("Lambda-Runtime-Function-Xray-Error-Cause", "x".repeat(1024 * 1024 + 16 * 1024 + 1))
                .POST(HttpRequest.BodyPublishers.ofString(payload)).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(431, rejected.statusCode());
        assertFalse(resultFuture.isDone());

        // The decoder closes the rejected connection; retry independently of when its EOF arrives.
        try (HttpClient retryClient = HttpClient.newHttpClient()) {
            HttpResponse<String> retry = retryClient.send(HttpRequest.newBuilder(error)
                    .POST(HttpRequest.BodyPublishers.ofString(payload)).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(202, retry.statusCode());
        }
        InvokeResult result = resultFuture.get(2, TimeUnit.SECONDS);
        assertEquals("Unhandled", result.getFunctionError());
        assertEquals(payload, new String(result.getPayload()));
    }

    private void assertErrorEndpointReportsUnhandled(String requestId, String errorTypeHeader) throws Exception {
        assertErrorEndpointReportsUnhandled(requestId, errorTypeHeader, null);
    }

    private void assertErrorEndpointReportsUnhandled(String requestId, String errorTypeHeader,
                                                     String xrayCause) throws Exception {
        CompletableFuture<InvokeResult> resultFuture = new CompletableFuture<>();
        PendingInvocation invocation = new PendingInvocation(
                requestId, "{}".getBytes(), System.currentTimeMillis() + 60_000,
                "arn:aws:lambda:us-east-1:000000000000:function:test", resultFuture);
        server.enqueue(invocation);
        httpClient.send(HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/2018-06-01/runtime/invocation/next"))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());

        HttpRequest.Builder errorRequest = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port
                        + "/2018-06-01/runtime/invocation/" + requestId + "/error"))
                .POST(HttpRequest.BodyPublishers.ofString("{\"errorMessage\":\"boom\",\"errorType\":\"X\"}"));
        if (errorTypeHeader != null) {
            errorRequest.header("Lambda-Runtime-Function-Error-Type", errorTypeHeader);
        }
        if (xrayCause != null) {
            errorRequest.header("Lambda-Runtime-Function-Xray-Error-Cause", xrayCause);
        }
        HttpResponse<String> ack = httpClient.send(errorRequest.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(202, ack.statusCode());
        assertEquals("OK", new JsonObject(ack.body()).getString("status"));

        InvokeResult result = resultFuture.get(2, TimeUnit.SECONDS);
        assertEquals("Unhandled", result.getFunctionError());
        assertEquals("{\"errorMessage\":\"boom\",\"errorType\":\"X\"}", new String(result.getPayload()));
    }

    /**
     * Regression for #3314: a runtime that reports a failed initialization (module not
     * importable, handler missing, a syntax error, ...) via {@code /runtime/init/error} never
     * calls {@code /next} - it exits immediately. The invocation that triggered this cold
     * start must fail with the runtime's own reported payload and {@code Unhandled}, not sit
     * until the function timeout to be told {@code Function.TimedOut}.
     */
    @Test
    @Timeout(15)
    void initErrorEndpoint_failsThePendingInvocationAndCondemnsTheEnvironment() throws Exception {
        CompletableFuture<InvokeResult> resultFuture = new CompletableFuture<>();
        PendingInvocation invocation = new PendingInvocation(
                "req-init-error", "{}".getBytes(), System.currentTimeMillis() + 60_000,
                "arn:aws:lambda:us-east-1:000000000000:function:test", resultFuture);
        server.enqueue(invocation);

        assertFalse(resultFuture.isDone(), "invocation must still be queued, waiting for a /next poller");

        HttpResponse<String> initErrorResponse = httpClient.send(HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/2018-06-01/runtime/init/error"))
                        .header("Lambda-Runtime-Function-Error-Type", "Runtime.ImportModuleError")
                        .POST(HttpRequest.BodyPublishers.ofString(
                                "{\"errorMessage\":\"Unable to import module\","
                                        + "\"errorType\":\"Runtime.ImportModuleError\"}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(202, initErrorResponse.statusCode());

        InvokeResult result = resultFuture.get(2, TimeUnit.SECONDS);
        assertEquals("Unhandled", result.getFunctionError());
        assertTrue(new String(result.getPayload()).contains("Unable to import module"));
        assertTrue(server.isFaulted(), "a condemned environment must never be pooled or reused");

        CompletableFuture<InvokeResult> secondFuture = new CompletableFuture<>();
        server.enqueue(new PendingInvocation(
                "req-after-init-error", "{}".getBytes(), System.currentTimeMillis() + 60_000,
                "arn:aws:lambda:us-east-1:000000000000:function:test", secondFuture));
        assertEquals("Unhandled", secondFuture.get(2, TimeUnit.SECONDS).getFunctionError(),
                "a condemned environment must fail new work immediately, not queue it to a dead runtime");
    }

    /**
     * Regression: production enqueues in the opposite order used above. {@code
     * LambdaExecutorService.executeSync()} calls {@code warmPool.acquire(fn)} first, which
     * launches the container, and only creates/enqueues the {@code PendingInvocation} once
     * that returns - so a cold-start init error can fault this server before any invocation
     * exists for {@code handleInitError} to strand. A later {@code enqueue()} on the now-faulted
     * server must still return the runtime's own reported error, not the generic
     * {@code ContainerStopped} fallback.
     */
    @Test
    @Timeout(15)
    void initErrorBeforeEnqueue_completesTheLaterInvocationWithTheOriginalInitError() throws Exception {
        HttpResponse<String> initErrorResponse = httpClient.send(HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/2018-06-01/runtime/init/error"))
                        .header("Lambda-Runtime-Function-Error-Type", "Runtime.ImportModuleError")
                        .POST(HttpRequest.BodyPublishers.ofString(
                                "{\"errorMessage\":\"Unable to import module\","
                                        + "\"errorType\":\"Runtime.ImportModuleError\"}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(202, initErrorResponse.statusCode());
        assertTrue(server.isFaulted(), "a condemned environment must never be pooled or reused");

        CompletableFuture<InvokeResult> resultFuture = new CompletableFuture<>();
        server.enqueue(new PendingInvocation(
                "req-init-error-cold-start", "{}".getBytes(), System.currentTimeMillis() + 60_000,
                "arn:aws:lambda:us-east-1:000000000000:function:test", resultFuture));

        InvokeResult result = resultFuture.get(2, TimeUnit.SECONDS);
        assertEquals("Unhandled", result.getFunctionError());
        String payload = new String(result.getPayload());
        assertTrue(payload.contains("Runtime.ImportModuleError"), payload);
        assertTrue(payload.contains("Unable to import module"), payload);
        assertFalse(payload.contains("ContainerStopped"), payload);
    }

    /**
     * Regression for #3314: nothing inside the runtime can report its own process dying (a
     * stray {@code sys.exit}/{@code process.exit}/{@code System.exit} in the handler, or any
     * other crash), so {@code ContainerLauncher}'s Docker exit watcher calls this directly.
     * The in-flight invocation must fail immediately with {@code Runtime.ExitError}, not wait
     * out the full function timeout for {@code Function.TimedOut}.
     */
    @Test
    @Timeout(15)
    void handleRuntimeProcessExited_failsInFlightInvocationWithRuntimeExitError() throws Exception {
        CompletableFuture<InvokeResult> resultFuture = new CompletableFuture<>();
        PendingInvocation invocation = new PendingInvocation(
                "req-exit", "{}".getBytes(), System.currentTimeMillis() + 60_000,
                "arn:aws:lambda:us-east-1:000000000000:function:test", resultFuture);
        server.enqueue(invocation);
        httpClient.send(HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/2018-06-01/runtime/invocation/next"))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(1, server.inFlightSize(), "invocation must be in flight before the process exits");

        server.handleRuntimeProcessExited(1);

        InvokeResult result = resultFuture.get(2, TimeUnit.SECONDS);
        assertEquals("Unhandled", result.getFunctionError());
        String payload = new String(result.getPayload());
        assertTrue(payload.contains("Runtime.ExitError"), payload);
        assertTrue(payload.contains("req-exit"), payload);
        assertTrue(payload.contains("exit status 1"), payload);
        assertTrue(server.isFaulted());
    }

    /**
     * Regression: mirrors {@code initErrorBeforeEnqueue_completesTheLaterInvocationWithTheOriginal
     * InitError} for the process-exit path. {@code warmPool.acquire(fn)} arms {@code
     * ContainerLauncher}'s Docker exit watcher while it launches the container, before {@code
     * LambdaExecutorService.executeSync()} creates and enqueues the {@code PendingInvocation} -
     * so an immediate crash can fault this server with nothing yet in {@code pendingQueue}/{@code
     * inFlight} for {@code handleRuntimeProcessExited} to strand. The invocation enqueued
     * afterward must still surface {@code Runtime.ExitError}, not {@code ContainerStopped}.
     */
    @Test
    @Timeout(15)
    void processExitBeforeEnqueue_completesTheLaterInvocationWithRuntimeExitError() throws Exception {
        server.handleRuntimeProcessExited(1);
        assertTrue(server.isFaulted(), "a condemned environment must never be pooled or reused");

        CompletableFuture<InvokeResult> resultFuture = new CompletableFuture<>();
        server.enqueue(new PendingInvocation(
                "req-exit-cold-start", "{}".getBytes(), System.currentTimeMillis() + 60_000,
                "arn:aws:lambda:us-east-1:000000000000:function:test", resultFuture));

        InvokeResult result = resultFuture.get(2, TimeUnit.SECONDS);
        assertEquals("Unhandled", result.getFunctionError());
        String payload = new String(result.getPayload());
        assertTrue(payload.contains("Runtime.ExitError"), payload);
        assertTrue(payload.contains("exit status 1"), payload);
        assertFalse(payload.contains("ContainerStopped"), payload);
    }

    /**
     * An intentional teardown ({@code quiesce()}, which sets {@code stopped}) always runs
     * before {@code ContainerLauncher} actually stops the container - so the exit event that
     * same teardown causes must not be reinterpreted as a crash and re-fail an invocation
     * {@code quiesce()} already completed with {@code ContainerStopped}.
     */
    @Test
    @Timeout(15)
    void handleRuntimeProcessExited_isANoOpAfterIntentionalTeardown() throws Exception {
        CompletableFuture<InvokeResult> resultFuture = new CompletableFuture<>();
        PendingInvocation invocation = new PendingInvocation(
                "req-teardown", "{}".getBytes(), System.currentTimeMillis() + 60_000,
                "arn:aws:lambda:us-east-1:000000000000:function:test", resultFuture);
        server.enqueue(invocation);

        server.quiesce();
        InvokeResult quiesceResult = resultFuture.get(2, TimeUnit.SECONDS);

        server.handleRuntimeProcessExited(0);

        assertEquals(quiesceResult.getFunctionError(), resultFuture.get().getFunctionError());
        assertTrue(new String(resultFuture.get().getPayload()).contains("ContainerStopped"),
                "must keep quiesce()'s ContainerStopped result, not overwrite it with Runtime.ExitError");
    }

    @Test
    @Timeout(15)
    void stopCompletesInFlightWithContainerStopped() throws Exception {
        PendingInvocation invocation = new PendingInvocation(
                "req-stop", "{}".getBytes(), System.currentTimeMillis() + 60_000,
                "arn:aws:lambda:us-east-1:000000000000:function:test",
                new CompletableFuture<>());

        // Enqueue and have a GET request pick it up (moving it to inFlight)
        server.enqueue(invocation);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/2018-06-01/runtime/invocation/next"))
                .GET()
                .build();
        HttpResponse<String> getResponse = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, getResponse.statusCode());

        // Invocation is now in-flight (RIC got it but hasn't POSTed /response yet).
        // Stopping the server should complete the future with ContainerStopped.
        server.stop();

        InvokeResult result = invocation.getResultFuture().get(5, TimeUnit.SECONDS);
        assertNotNull(result);
        assertEquals("Unhandled", result.getFunctionError());
        String payload = new String(result.getPayload());
        assertTrue(payload.contains("ContainerStopped"));
    }

    /**
     * Replaces the default {@code server} with a subclass whose test-only overrides
     * gate and observe race points through the caller-supplied Runnables. Used only by the
     * race tests below; other tests keep the plain server. Rebinds the port because
     * start() binds on construction.
     */
    private void installGatedServer(Runnable beforeEnqueueDispatch,
                                    Runnable beforeNextPathGuard,
                                    Runnable afterQuiesceStoppedFlag,
                                    Runnable onStoppedDispatchSkipped) throws Exception {
        server.stop().get(5, TimeUnit.SECONDS);
        port = findFreePort();
        server = new RuntimeApiServer(vertx, port) {
            @Override protected void beforeEnqueueDeferredDispatch() { beforeEnqueueDispatch.run(); }
            @Override protected void beforeNextPathDispatchGuard() { beforeNextPathGuard.run(); }
            @Override protected void afterQuiesceStoppedFlagSet() { afterQuiesceStoppedFlag.run(); }
            @Override protected void onStoppedDispatchSkipped() { onStoppedDispatchSkipped.run(); }
        };
        server.start().get(5, TimeUnit.SECONDS);
    }

    /**
     * Variant of {@link #installGatedServer} for the ctx-ends-during-dispatch race:
     * inject state after enqueue()'s dispatch lock is released, observe whether
     * sendInvocation subsequently ran.
     */
    private void installGatedServerWithDispatchObservation(
            Consumer<RoutingContext> afterEnqueueLockReleased,
            Consumer<String> onSendInvocation) throws Exception {
        server.stop().get(5, TimeUnit.SECONDS);
        port = findFreePort();
        server = new RuntimeApiServer(vertx, port) {
            @Override protected void afterEnqueueDispatchLockReleased(RoutingContext waitingCtx) {
                afterEnqueueLockReleased.accept(waitingCtx);
            }
            @Override protected void beforeSendInvocationWrite(String requestId) {
                onSendInvocation.accept(requestId);
            }
        };
        server.start().get(5, TimeUnit.SECONDS);
    }

    @Test
    @Timeout(15)
    void enqueueDeferredDispatch_racedByQuiesce_doesNotDeliverAfterSweep() throws Exception {
        // The dispatch guard is only sound if quiesce()'s inFlight sweep is atomic
        // with stopped=true under the lock. Prove that by driving the exact
        // interleaving the pre-hampsterx-fix code exposed. Sequence:
        //
        //   1. Park a /next poller server-side; enqueue an invocation → puts inv into
        //      inFlight under the lock, schedules a deferred sendInvocation on the
        //      event loop.
        //   2. The deferred dispatch fires but blocks on `holdDispatch` before it
        //      can reach the guard's stopped-recheck.
        //   3. Run quiesce() on a background thread. Sets stopped=true, sweeps
        //      inFlight (atomically, under fix) or defers it (pre-fix), releases
        //      lock. Blocks at afterQuiesceStoppedFlagSet.
        //   4. Release `holdDispatch`. Guard reads `stopped`: under the fix, sees
        //      atomically-cleared state and skips. Under the pre-fix code, sweep
        //      hasn't run outside the lock yet — old guard `stopped && inFlight
        //      .get(id)==null` would be false and dispatch would deliver.
        //   5. Release quiesce.
        //
        // Assertion: parked client MUST NOT have received a 200 with our request-id.
        CountDownLatch dispatchEntered = new CountDownLatch(1);
        CountDownLatch holdDispatch = new CountDownLatch(1);
        CountDownLatch quiesceReachedHook = new CountDownLatch(1);
        CountDownLatch releaseQuiesce = new CountDownLatch(1);
        CountDownLatch dispatchSkipped = new CountDownLatch(1);
        installGatedServer(
                () -> {
                    dispatchEntered.countDown();
                    try { holdDispatch.await(5, TimeUnit.SECONDS); } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                },
                () -> { /* NEXT_PATH not exercised here */ },
                () -> {
                    quiesceReachedHook.countDown();
                    try {
                        assertTrue(releaseQuiesce.await(10, TimeUnit.SECONDS),
                                "the test must explicitly release quiesce after observing the stopped guard");
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError("Interrupted while holding quiesce", e);
                    }
                },
                dispatchSkipped::countDown);

        HttpRequest parkedRequest = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/2018-06-01/runtime/invocation/next"))
                .GET().build();
        CompletableFuture<HttpResponse<String>> parkedResponse =
                httpClient.sendAsync(parkedRequest, HttpResponse.BodyHandlers.ofString());
        awaitWaitingContexts(1);

        PendingInvocation invocation = new PendingInvocation(
                "req-latch-enqueue", "{}".getBytes(), System.currentTimeMillis() + 60_000,
                "arn:aws:lambda:us-east-1:000000000000:function:test",
                new CompletableFuture<>());
        server.enqueue(invocation);
        assertTrue(dispatchEntered.await(5, TimeUnit.SECONDS),
                "deferred dispatch should have entered the pre-guard hook");

        // Kick off quiesce on a background thread; it will freeze at the post-lock hook.
        CompletableFuture<Void> quiesceDone = CompletableFuture.runAsync(() -> server.quiesce());
        assertTrue(quiesceReachedHook.await(5, TimeUnit.SECONDS),
                "quiesce should have released its lock and reached the post-lock hook");

        // NOW release the dispatch while quiesce is frozen post-lock — the exact window
        // the pre-fix code was vulnerable in. Guard's `stopped=true` under fix must
        // atomically imply inFlight empty.
        try {
            holdDispatch.countDown();
            assertTrue(dispatchSkipped.await(5, TimeUnit.SECONDS),
                    "deferred dispatch must observe stopped while quiesce is held");
            assertFalse(quiesceDone.isDone(), "quiesce must still be held when the guard runs");
        } finally {
            releaseQuiesce.countDown();
        }
        quiesceDone.get(5, TimeUnit.SECONDS);

        try {
            HttpResponse<String> response = parkedResponse.get(2, TimeUnit.SECONDS);
            assertFalse(response.statusCode() == 200
                    && "req-latch-enqueue".equals(response.headers()
                            .firstValue("Lambda-Runtime-Aws-Request-Id").orElse("")),
                    "guard failed: parked poller received the invocation after quiesce; "
                            + "would cause silent discard of /response. Got "
                            + response.statusCode());
        } catch (Exception expected) {
            // socket close from tearDown — expected shape.
        }
        InvokeResult result = invocation.getResultFuture().get(2, TimeUnit.SECONDS);
        assertEquals("Unhandled", result.getFunctionError());
        assertTrue(new String(result.getPayload()).contains("ContainerStopped"));
    }

    @Test
    @Timeout(15)
    void nextPathDispatch_racedByQuiesce_doesNotDeliverAfterSweep() throws Exception {
        // Symmetric to the enqueue race but on NEXT_PATH: an invocation sits in
        // pendingQueue. The handler polls it out under the lock, moves to inFlight,
        // releases lock, then reaches the guard. We hold the guard, run quiesce on
        // a background thread to freeze it post-lock, release the guard.
        CountDownLatch dispatchEntered = new CountDownLatch(1);
        CountDownLatch holdDispatch = new CountDownLatch(1);
        CountDownLatch quiesceReachedHook = new CountDownLatch(1);
        CountDownLatch releaseQuiesce = new CountDownLatch(1);
        CountDownLatch dispatchSkipped = new CountDownLatch(1);
        installGatedServer(
                () -> { /* enqueue path not exercised here */ },
                () -> {
                    dispatchEntered.countDown();
                    try { holdDispatch.await(5, TimeUnit.SECONDS); } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                },
                () -> {
                    quiesceReachedHook.countDown();
                    try {
                        assertTrue(releaseQuiesce.await(10, TimeUnit.SECONDS),
                                "the test must explicitly release quiesce after observing the stopped guard");
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError("Interrupted while holding quiesce", e);
                    }
                },
                dispatchSkipped::countDown);

        PendingInvocation invocation = new PendingInvocation(
                "req-latch-nextpath", "{}".getBytes(), System.currentTimeMillis() + 60_000,
                "arn:aws:lambda:us-east-1:000000000000:function:test",
                new CompletableFuture<>());
        server.enqueue(invocation);

        HttpRequest nextRequest = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/2018-06-01/runtime/invocation/next"))
                .GET().build();
        CompletableFuture<HttpResponse<String>> nextResponse =
                httpClient.sendAsync(nextRequest, HttpResponse.BodyHandlers.ofString());
        assertTrue(dispatchEntered.await(5, TimeUnit.SECONDS),
                "NEXT_PATH handler should have entered the pre-guard hook");

        CompletableFuture<Void> quiesceDone = CompletableFuture.runAsync(() -> server.quiesce());
        assertTrue(quiesceReachedHook.await(5, TimeUnit.SECONDS),
                "quiesce should have released its lock and reached the post-lock hook");

        try {
            holdDispatch.countDown();
            assertTrue(dispatchSkipped.await(5, TimeUnit.SECONDS),
                    "NEXT_PATH dispatch must observe stopped while quiesce is held");
            assertFalse(quiesceDone.isDone(), "quiesce must still be held when the guard runs");
        } finally {
            releaseQuiesce.countDown();
        }
        quiesceDone.get(5, TimeUnit.SECONDS);

        try {
            HttpResponse<String> response = nextResponse.get(2, TimeUnit.SECONDS);
            assertFalse(response.statusCode() == 200
                    && "req-latch-nextpath".equals(response.headers()
                            .firstValue("Lambda-Runtime-Aws-Request-Id").orElse("")),
                    "guard failed: /next received the invocation after quiesce; "
                            + "would cause silent discard of /response. Got "
                            + response.statusCode());
        } catch (Exception expected) {
            // socket close from tearDown — expected shape.
        }
        InvokeResult result = invocation.getResultFuture().get(2, TimeUnit.SECONDS);
        assertEquals("Unhandled", result.getFunctionError());
        assertTrue(new String(result.getPayload()).contains("ContainerStopped"));
    }

    @Test
    @Timeout(15)
    void enqueueDeferredDispatch_ctxEndsAfterLockRelease_dispatchesOrRequeuesAtomically() throws Exception {
        // Pre-fix, enqueue()'s deferred callback read waitingCtx.response().ended()
        // twice — once inside the lock deciding requeue, once outside deciding send.
        // A disconnect between the two reads made neither branch fire and stranded
        // the invocation in inFlight until the function deadline. Force that
        // interleaving by ending the ctx from afterEnqueueDispatchLockReleased.
        AtomicInteger sendInvocationCalls =
                new AtomicInteger();
        CompletableFuture<Context> dispatchObserved = new CompletableFuture<>();
        installGatedServerWithDispatchObservation(
                waitingCtx -> {
                    if (!waitingCtx.response().ended()) {
                        waitingCtx.response().setStatusCode(500).end();
                    }
                },
                requestId -> {
                    sendInvocationCalls.incrementAndGet();
                    dispatchObserved.complete(Vertx.currentContext());
                });

        HttpRequest parkedRequest = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/2018-06-01/runtime/invocation/next"))
                .GET().build();
        httpClient.sendAsync(parkedRequest, HttpResponse.BodyHandlers.ofString());
        awaitWaitingContexts(1);

        PendingInvocation invocation = new PendingInvocation(
                "req-ctx-ends", "{}".getBytes(), System.currentTimeMillis() + 60_000,
                "arn:aws:lambda:us-east-1:000000000000:function:test",
                new CompletableFuture<>());
        server.enqueue(invocation);

        Context dispatchContext = dispatchObserved.get(5, TimeUnit.SECONDS);
        await().atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(10))
                .until(() -> server.pendingQueueSize() == 1 && server.inFlightSize() == 0);
        CompletableFuture<Void> dispatchReturned = new CompletableFuture<>();
        dispatchContext.runOnContext(ignored -> dispatchReturned.complete(null));
        dispatchReturned.get(5, TimeUnit.SECONDS);

        assertEquals(1, sendInvocationCalls.get(),
                "sendInvocation must run exactly once — a zero count means the "
                        + "invocation was stranded (the pre-fix stranded-inFlight bug).");
    }

    @Test
    @Timeout(15)
    void sendInvocation_writeFails_requeuesAndClearsInFlight() throws Exception {
        // Post-atomic-decision race: disconnect between dispatch commitment and
        // .end() flush strands the invocation in inFlight. Force it by ending the
        // parked ctx from beforeSendInvocationWrite; assert onFailure requeues +
        // clears inFlight.
        AtomicReference<RoutingContext> parkedCtx =
                new AtomicReference<>();
        server.stop().get(5, TimeUnit.SECONDS);
        port = findFreePort();
        server = new RuntimeApiServer(vertx, port) {
            @Override protected void afterEnqueueDispatchLockReleased(RoutingContext waitingCtx) {
                parkedCtx.set(waitingCtx);
            }
            @Override protected void beforeSendInvocationWrite(String requestId) {
                RoutingContext ctx = parkedCtx.get();
                if (ctx != null && !ctx.response().ended()) {
                    ctx.response().setStatusCode(500).end();
                }
            }
        };
        server.start().get(5, TimeUnit.SECONDS);

        HttpRequest parkedRequest = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/2018-06-01/runtime/invocation/next"))
                .GET().build();
        httpClient.sendAsync(parkedRequest, HttpResponse.BodyHandlers.ofString());
        awaitWaitingContexts(1);

        PendingInvocation invocation = new PendingInvocation(
                "req-write-fails", "{}".getBytes(), System.currentTimeMillis() + 60_000,
                "arn:aws:lambda:us-east-1:000000000000:function:test",
                new CompletableFuture<>());
        server.enqueue(invocation);

        await().atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(10))
                .until(() -> server.pendingQueueSize() == 1 && server.inFlightSize() == 0);

        assertEquals(1, server.pendingQueueSize(),
                "invocation must be requeued after write failure — zero means stranded.");
        assertEquals(0, server.inFlightSize(),
                "inFlight must be cleared alongside the requeue.");
    }

    @Test
    @Timeout(15)
    void quiesceAtomicallyClearsInFlightWithStopped() throws Exception {
        // The dispatch guards in enqueue()'s deferred callback and NEXT_PATH read
        // `stopped` under the server lock and act on it. Their correctness depends on
        // an invariant: once quiesce() releases its lock, `stopped=true` implies
        // inFlight is empty. If quiesce() cleared inFlight *outside* the lock, a
        // dispatch could observe stopped=true while an inFlight entry it's about to
        // deliver was still present — the guard would let the delivery through,
        // quiesce would then complete the future with ContainerStopped, and the
        // runtime's /response would be silently discarded.
        //
        // Put entries in inFlight via full enqueue → /next round trips (matches the
        // real code path), then call quiesce and assert all their futures completed.
        List<PendingInvocation> invocations = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            PendingInvocation inv = new PendingInvocation(
                    "req-atomic-" + i, "{}".getBytes(), System.currentTimeMillis() + 60_000,
                    "arn:aws:lambda:us-east-1:000000000000:function:test",
                    new CompletableFuture<>());
            server.enqueue(inv);
            invocations.add(inv);
            HttpResponse<String> resp = httpClient.send(HttpRequest.newBuilder()
                            .uri(URI.create("http://localhost:" + port
                                    + "/2018-06-01/runtime/invocation/next"))
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, resp.statusCode());
        }

        server.quiesce();

        // quiesce() sets stopped=true AND clears inFlight in the same synchronized
        // block, so both observations are atomic. Every invocation must be completed.
        for (PendingInvocation inv : invocations) {
            InvokeResult result = inv.getResultFuture().get(2, TimeUnit.SECONDS);
            assertEquals("Unhandled", result.getFunctionError(),
                    "invocation " + inv.getRequestId() + " must be completed by quiesce");
            assertTrue(new String(result.getPayload()).contains("ContainerStopped"));
        }
    }

    @Test
    @Timeout(15)
    void closeTerminatesParkedPollerWithoutResponse() throws Exception {
        // GET /next on a background thread — parks in waitingContexts (no thread held).
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/2018-06-01/runtime/invocation/next"))
                .GET()
                .build();
        CompletableFuture<HttpResponse<String>> asyncResponse =
                httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofString());

        awaitWaitingContexts(1);
        assertFalse(asyncResponse.isDone(), "handler should be parked");

        // Quiesce leaves the parked poller alone — real Lambda relies on the container
        // process exiting on SIGTERM to terminate the poll, and the server can't send a
        // response that AWS doesn't document. close() then drops the underlying HTTP
        // server, terminating the parked poller's TCP connection from the server side
        // (the container-exit path in real usage).
        long start = System.currentTimeMillis();
        server.quiesce();
        server.close().get(2, TimeUnit.SECONDS);
        long elapsed = System.currentTimeMillis() - start;

        // The client sees the socket close, surfacing as a completion exception on the
        // async future rather than a normal response. If quiesce() had (wrongly) responded
        // with a documented status code, the future would complete successfully instead.
        assertThrows(Exception.class, () -> asyncResponse.get(2, TimeUnit.SECONDS));
        assertTrue(elapsed < 3000, "close() should terminate parked poller in <3s, took " + elapsed + "ms");
    }

    @Test
    @Timeout(15)
    void quiesceLeavesSocketOpenForOrderlyShutdown() throws Exception {
        // Real teardown is quiesce() → SIGTERM container → close(). The middle step
        // relies on the runtime API socket still being bound so the runtime process
        // (mid-poll on /invocation/next) can receive SIGTERM without seeing a
        // network error first. Verify that the port is still bound after quiesce().
        server.quiesce();

        // A fresh connection can still reach the server. Handler will park it (server is
        // stopped, no work available) — we only care that the TCP handshake and HTTP
        // request-line get through, proving the listener is up.
        HttpRequest probe = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/2018-06-01/runtime/invocation/next"))
                .timeout(Duration.ofMillis(500))
                .GET()
                .build();
        CompletableFuture<HttpResponse<String>> probeFuture =
                httpClient.sendAsync(probe, HttpResponse.BodyHandlers.ofString());

        // The request should reach the server (parking there) rather than fail on connect.
        // Timing out on the client side proves the connection was accepted.
        assertThrows(Exception.class, () -> probeFuture.get(1, TimeUnit.SECONDS));

        // Now close() should complete cleanly, releasing the port.
        server.close().get(2, TimeUnit.SECONDS);
    }

    @Test
    @Timeout(15)
    void stopCompletesQueuedInvocationsWithContainerStopped() throws Exception {
        // Enqueue an invocation, but never call /next — it sits in pendingQueue.
        PendingInvocation invocation = new PendingInvocation(
                "req-queued", "{}".getBytes(), System.currentTimeMillis() + 60_000,
                "arn:aws:lambda:us-east-1:000000000000:function:test",
                new CompletableFuture<>());
        server.enqueue(invocation);

        // stop() must drain the queue and complete the future — not discard it silently.
        server.stop();

        InvokeResult result = invocation.getResultFuture().get(2, TimeUnit.SECONDS);
        assertNotNull(result);
        assertEquals("Unhandled", result.getFunctionError());
        assertTrue(new String(result.getPayload()).contains("ContainerStopped"));
    }

    @Test
    @Timeout(15)
    void enqueueAfterStopCompletesImmediately() throws Exception {
        server.stop();

        PendingInvocation invocation = new PendingInvocation(
                "req-late", "{}".getBytes(), System.currentTimeMillis() + 60_000,
                "arn:aws:lambda:us-east-1:000000000000:function:test",
                new CompletableFuture<>());
        server.enqueue(invocation);

        // Future is completed synchronously by enqueue() when stopped, so no /next is needed.
        assertTrue(invocation.getResultFuture().isDone(), "future should be already done");
        InvokeResult result = invocation.getResultFuture().get(0, TimeUnit.SECONDS);
        assertEquals("Unhandled", result.getFunctionError());
        assertTrue(new String(result.getPayload()).contains("ContainerStopped"));
    }

    @Test
    @Timeout(10)
    void stopReleasesPortSynchronously() throws Exception {
        server.stop().get(5, TimeUnit.SECONDS);
        boolean bound = false;
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            try (ServerSocket s = new ServerSocket()) {
                s.setReuseAddress(true);
                s.bind(new InetSocketAddress(port));
                bound = true;
                break;
            } catch (IOException e) {
                Thread.sleep(100);
            }
        }
        assertTrue(bound, "Should be able to bind to the port after stop()");
    }

    @Test
    @Timeout(10)
    void newServerOnSamePortAcceptsTrafficAfterStop() throws Exception {
        server.stop().get(5, TimeUnit.SECONDS);

        // Try to start a new server, retrying if it fails to bind due to temporary port conflicts
        boolean started = false;
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            try {
                server = new RuntimeApiServer(vertx, port);
                server.start().get(5, TimeUnit.SECONDS);
                started = true;
                break;
            } catch (Exception e) {
                Thread.sleep(100);
            }
        }
        assertTrue(started, "New server should start successfully on the same port");

        HttpResponse<String> resp = httpClient.send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/x")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(404, resp.statusCode());
    }

    @Test
    @Timeout(10)
    void extensionRegister_returnsIdentifierHeaderAndFunctionBody() throws Exception {
        HttpResponse<String> response = httpClient.send(HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/2020-01-01/extension/register"))
                        .header("Lambda-Extension-Name", "lambda-adapter")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"events\":[\"INVOKE\",\"SHUTDOWN\"]}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(200, response.statusCode());
        assertTrue(response.headers().firstValue("Lambda-Extension-Identifier").isPresent(),
                "register must return a Lambda-Extension-Identifier header");
        JsonObject body = new JsonObject(response.body());
        assertNotNull(body.getString("functionName"));
        assertNotNull(body.getString("functionVersion"));
    }

    /**
     * Regression: the register response previously hardcoded functionName/functionVersion/handler
     * to placeholder values regardless of which function the server was actually serving — extensions
     * that key telemetry off this response (e.g. per-function metrics tagging) would mislabel every
     * function identically. ContainerLauncher calls setFunctionMetadata once it knows which
     * LambdaFunction a given RuntimeApiServer instance belongs to.
     */
    @Test
    @Timeout(10)
    void extensionRegister_returnsRealFunctionMetadataOnceSet() throws Exception {
        server.setFunctionMetadata("my-real-function", "3", "index.handler", "123456789012");

        HttpResponse<String> response = httpClient.send(HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/2020-01-01/extension/register"))
                        .header("Lambda-Extension-Name", "lambda-adapter")
                        .POST(HttpRequest.BodyPublishers.ofString("{}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(200, response.statusCode());
        JsonObject body = new JsonObject(response.body());
        assertEquals("my-real-function", body.getString("functionName"));
        assertEquals("3", body.getString("functionVersion"));
        assertEquals("index.handler", body.getString("handler"));
    }

    /**
     * AWS includes {@code accountId} in the register response when the extension opts in via
     * {@code Lambda-Extension-Accept-Feature: accountId}. Without it a telemetry extension
     * registers successfully but silently loses account attribution.
     */
    @Test
    @Timeout(10)
    void extensionRegister_withAccountIdFeature_includesAccountId() throws Exception {
        server.setFunctionMetadata("my-fn", "$LATEST", "index.handler", "210987654321");

        HttpResponse<String> response = httpClient.send(HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/2020-01-01/extension/register"))
                        .header("Lambda-Extension-Name", "telemetry-extension")
                        .header("Lambda-Extension-Accept-Feature", "accountId")
                        .POST(HttpRequest.BodyPublishers.ofString("{}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(200, response.statusCode());
        assertEquals("210987654321", new JsonObject(response.body()).getString("accountId"));
    }

    /**
     * The feature is opt-in: an extension that does not request it must get the unchanged response
     * shape, since real AWS omits the field entirely rather than always sending it.
     */
    @Test
    @Timeout(10)
    void extensionRegister_withoutAccountIdFeature_omitsAccountId() throws Exception {
        server.setFunctionMetadata("my-fn", "$LATEST", "index.handler", "210987654321");

        HttpResponse<String> response = httpClient.send(HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/2020-01-01/extension/register"))
                        .header("Lambda-Extension-Name", "plain-extension")
                        .POST(HttpRequest.BodyPublishers.ofString("{}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(200, response.statusCode());
        assertNull(new JsonObject(response.body()).getString("accountId"),
                "accountId must only appear when the extension opts in");
    }

    /**
     * The header carries a comma-separated feature list, so accountId must still be honoured
     * alongside other requested features and regardless of casing/spacing.
     */
    @Test
    @Timeout(10)
    void extensionRegister_accountIdFeatureAmongOthers_isHonoured() throws Exception {
        server.setFunctionMetadata("my-fn", "$LATEST", "index.handler", "210987654321");

        HttpResponse<String> response = httpClient.send(HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/2020-01-01/extension/register"))
                        .header("Lambda-Extension-Name", "telemetry-extension")
                        .header("Lambda-Extension-Accept-Feature", "someOtherFeature, AccountID")
                        .POST(HttpRequest.BodyPublishers.ofString("{}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(200, response.statusCode());
        assertEquals("210987654321", new JsonObject(response.body()).getString("accountId"));
    }

    /** A function with no account falls back to the same placeholder used elsewhere in Floci. */
    @Test
    @Timeout(10)
    void extensionRegister_withNoFunctionAccountId_fallsBackToPlaceholder() throws Exception {
        server.setFunctionMetadata("my-fn", "$LATEST", "index.handler", null);

        HttpResponse<String> response = httpClient.send(HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/2020-01-01/extension/register"))
                        .header("Lambda-Extension-Name", "telemetry-extension")
                        .header("Lambda-Extension-Accept-Feature", "accountId")
                        .POST(HttpRequest.BodyPublishers.ofString("{}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(200, response.statusCode());
        assertEquals("000000000000", new JsonObject(response.body()).getString("accountId"));
    }

    @Test
    @Timeout(10)
    void extensionRegister_missingNameHeader_returns400() throws Exception {
        HttpResponse<String> response = httpClient.send(HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/2020-01-01/extension/register"))
                        .POST(HttpRequest.BodyPublishers.ofString("{}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(400, response.statusCode());
    }

    @Test
    @Timeout(10)
    void extensionEventNext_unknownIdentifier_returns403() throws Exception {
        HttpResponse<String> response = httpClient.send(HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/2020-01-01/extension/event/next"))
                        .header("Lambda-Extension-Identifier", "not-a-real-id")
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(403, response.statusCode());
    }

    /**
     * Regression pin for #2573: the extension INVOKE fan-out fires when the runtime actually
     * receives the invocation via /next, not at enqueue() time. Before the fix, enqueue() built
     * and dispatched the event synchronously to whatever was in {@code extensions} at that exact
     * moment, regardless of whether the runtime had polled yet; an internal extension (no
     * {@code /opt/extensions} footprint, so nothing ever waits for its registration) commonly
     * registers concurrently with or after that call and misses the event entirely, with nothing
     * later reconsidering it. The distinguishing assertion is the one right after enqueue():
     * on unfixed code the event is already delivered by that point (enqueue() dispatched it
     * inline), so the test fails there; on fixed code nothing is delivered until /next is
     * actually polled below.
     */
    @Test
    @Timeout(15)
    void extensionEventNext_receivesInvokeEventWhenRuntimeInvocationEnqueued() throws Exception {
        String extensionId = registerExtension("lambda-adapter", "INVOKE", "SHUTDOWN");

        CompletableFuture<HttpResponse<String>> asyncNext = httpClient.sendAsync(HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/2020-01-01/extension/event/next"))
                        .header("Lambda-Extension-Identifier", extensionId)
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());

        assertTrue(awaitExtensionParked(server, extensionId, 5000),
                "extension /event/next must reach the server before enqueue");
        assertFalse(asyncNext.isDone(), "extension /event/next should be parked with no pending event");

        PendingInvocation invocation = new PendingInvocation(
                "req-ext-invoke", "{}".getBytes(), System.currentTimeMillis() + 60_000,
                "arn:aws:lambda:us-east-1:000000000000:function:test",
                new CompletableFuture<>());
        server.enqueue(invocation);

        // The #2573 regression check: enqueue() alone must not deliver the INVOKE. Pre-fix,
        // this is exactly where the event arrived (dispatched inline inside enqueue()).
        assertTrue(server.isExtensionParked(extensionId),
                "enqueue() alone must leave the extension parked until the runtime polls /next");
        assertFalse(asyncNext.isDone(),
                "enqueue() alone must not deliver INVOKE; delivery must wait for the runtime's own /next poll");

        // The INVOKE fan-out now happens at sendInvocation() time, so nothing is delivered until
        // the runtime itself polls for the next invocation.
        HttpResponse<String> nextResponse = httpClient.send(HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/2018-06-01/runtime/invocation/next"))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, nextResponse.statusCode());

        HttpResponse<String> response = asyncNext.get(2, TimeUnit.SECONDS);
        assertEquals(200, response.statusCode());
        assertTrue(response.headers().firstValue("Lambda-Extension-Event-Identifier").isPresent());
        JsonObject body = new JsonObject(response.body());
        assertEquals("INVOKE", body.getString("eventType"));
        assertEquals("req-ext-invoke", body.getString("requestId"));
    }

    @Test
    @Timeout(15)
    void extensionEventNext_notSubscribedToInvoke_isNotNotified() throws Exception {
        // Registers for SHUTDOWN only — real AWS never delivers INVOKE to an extension that
        // didn't ask for it.
        String extensionId = registerExtension("shutdown-only-extension", "SHUTDOWN");

        CompletableFuture<HttpResponse<String>> asyncNext = httpClient.sendAsync(HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/2020-01-01/extension/event/next"))
                        .header("Lambda-Extension-Identifier", extensionId)
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());

        server.enqueue(new PendingInvocation(
                "req-not-subscribed", "{}".getBytes(), System.currentTimeMillis() + 60_000,
                "arn:aws:lambda:us-east-1:000000000000:function:test",
                new CompletableFuture<>()));

        // Drive the invocation through to the runtime, same as a real dispatch would, so this
        // exercises the actual fan-out point rather than a poller that never arrives.
        httpClient.send(HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/2018-06-01/runtime/invocation/next"))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());

        Thread.sleep(500);
        assertFalse(asyncNext.isDone(),
                "extension not subscribed to INVOKE must not be woken by an invocation");
    }

    /**
     * Case 3 of the #2573 fix: an extension that has registered but not yet issued its first
     * /event/next when the invocation dispatches must still receive it. notifyExtensionsOfInvoke()
     * offers the event into the extension's pendingEvents queue rather than dropping it when
     * there is no parked context to write to directly.
     */
    @Test
    @Timeout(15)
    void notifyExtensionsOfInvoke_extensionRegisteredButNotYetPolling_queuesEventForLaterPoll()
            throws Exception {
        String extensionId = registerExtension("lambda-adapter", "INVOKE");

        PendingInvocation invocation = new PendingInvocation(
                "req-not-yet-polling", "{}".getBytes(), System.currentTimeMillis() + 60_000,
                "arn:aws:lambda:us-east-1:000000000000:function:test",
                new CompletableFuture<>());
        server.enqueue(invocation);

        HttpResponse<String> next = httpClient.send(HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/2018-06-01/runtime/invocation/next"))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, next.statusCode());

        // The extension's first poll arrives after the dispatch already happened, so it must find
        // the event waiting rather than parking forever.
        HttpResponse<String> eventResponse = pollExtensionEventNext(extensionId).get(5, TimeUnit.SECONDS);
        assertEquals(200, eventResponse.statusCode());
        JsonObject body = new JsonObject(eventResponse.body());
        assertEquals("INVOKE", body.getString("eventType"));
        assertEquals("req-not-yet-polling", body.getString("requestId"));
    }

    /**
     * Case 4 of the #2573 fix: the common warm-container path, where the runtime is already
     * parked on /next and the extension already parked on /event/next when enqueue() runs.
     * Exercises the deferred-dispatch branch (enqueue()'s vertx.runOnContext callback) rather
     * than the synchronous NEXT_PATH handler, and confirms relocating the fan-out to
     * sendInvocation() did not regress this case.
     */
    @Test
    @Timeout(15)
    void notifyExtensionsOfInvoke_warmPath_runtimeAndExtensionBothParked_deliversBoth()
            throws Exception {
        CompletableFuture<HttpResponse<String>> asyncNext = httpClient.sendAsync(HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/2018-06-01/runtime/invocation/next"))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());
        awaitWaitingContexts(1);

        String extensionId = registerExtension("lambda-adapter", "INVOKE");
        CompletableFuture<HttpResponse<String>> asyncExtensionNext = pollExtensionEventNext(extensionId);

        PendingInvocation invocation = new PendingInvocation(
                "req-warm-path", "{\"warm\":true}".getBytes(), System.currentTimeMillis() + 60_000,
                "arn:aws:lambda:us-east-1:000000000000:function:test",
                new CompletableFuture<>());
        server.enqueue(invocation);

        HttpResponse<String> runtimeResponse = asyncNext.get(2, TimeUnit.SECONDS);
        assertEquals(200, runtimeResponse.statusCode());
        assertEquals("req-warm-path",
                runtimeResponse.headers().firstValue("Lambda-Runtime-Aws-Request-Id").orElse(""));

        HttpResponse<String> extensionResponse = asyncExtensionNext.get(2, TimeUnit.SECONDS);
        assertEquals(200, extensionResponse.statusCode());
        JsonObject body = new JsonObject(extensionResponse.body());
        assertEquals("INVOKE", body.getString("eventType"));
        assertEquals("req-warm-path", body.getString("requestId"));
    }

    /**
     * Case 2 of the #2573 fix, and the maintainer's stated requirement: sendInvocation()'s
     * onFailure requeues the invocation for redelivery to a second /next poller. Since
     * notifyExtensionsOfInvoke() is gated on the write's onSuccess, the failed first attempt must
     * not have fired it. Only the second, successful write should, so the extension sees exactly
     * one INVOKE for the requestId, never two. Forces the first write to fail the same way
     * {@link #sendInvocation_writeFails_requeuesAndClearsInFlight} does, then counts
     * beforeSendInvocationWrite calls to prove the redelivery actually happened rather than the
     * assertions passing by coincidence.
     */
    @Test
    @Timeout(15)
    void notifyExtensionsOfInvoke_requeuedOnWriteFailure_deliversInvokeExactlyOnce() throws Exception {
        AtomicInteger sendInvocationCalls =
                new AtomicInteger();
        AtomicReference<RoutingContext> parkedCtx =
                new AtomicReference<>();
        server.stop().get(5, TimeUnit.SECONDS);
        port = findFreePort();
        server = new RuntimeApiServer(vertx, port) {
            @Override protected void afterEnqueueDispatchLockReleased(RoutingContext waitingCtx) {
                parkedCtx.set(waitingCtx);
            }
            @Override protected void beforeSendInvocationWrite(String requestId) {
                if (sendInvocationCalls.incrementAndGet() == 1) {
                    // Simulate the client disconnecting between dispatch commitment and the
                    // write landing, forcing sendInvocation()'s write to fail.
                    RoutingContext ctx = parkedCtx.get();
                    if (ctx != null && !ctx.response().ended()) {
                        ctx.response().setStatusCode(500).end();
                    }
                }
            }
        };
        server.start().get(5, TimeUnit.SECONDS);

        String extensionId = registerExtension("lambda-adapter", "INVOKE");
        CompletableFuture<HttpResponse<String>> asyncExtensionNext = pollExtensionEventNext(extensionId);

        httpClient.sendAsync(HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/2018-06-01/runtime/invocation/next"))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());
        awaitWaitingContexts(1);

        PendingInvocation invocation = new PendingInvocation(
                "req-no-duplicate", "{}".getBytes(), System.currentTimeMillis() + 60_000,
                "arn:aws:lambda:us-east-1:000000000000:function:test",
                new CompletableFuture<>());
        server.enqueue(invocation);

        // Wait for the forced-failed dispatch to requeue.
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline && server.pendingQueueSize() == 0) {
            Thread.sleep(10);
        }
        assertEquals(1, server.pendingQueueSize(),
                "invocation must be requeued after the forced write failure");

        // A second poller picks up the requeued invocation; this write succeeds.
        HttpResponse<String> secondNext = httpClient.send(HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/2018-06-01/runtime/invocation/next"))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, secondNext.statusCode());

        assertEquals(2, sendInvocationCalls.get(),
                "sendInvocation must have been attempted twice: the failed original, and the redelivery");

        HttpResponse<String> extensionResponse = asyncExtensionNext.get(2, TimeUnit.SECONDS);
        assertEquals(200, extensionResponse.statusCode());
        assertEquals("req-no-duplicate", new JsonObject(extensionResponse.body()).getString("requestId"));

        // No second INVOKE should be waiting behind the one just delivered.
        CompletableFuture<HttpResponse<String>> secondExtensionPoll = httpClient.sendAsync(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/2020-01-01/extension/event/next"))
                        .header("Lambda-Extension-Identifier", extensionId)
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());
        Thread.sleep(300);
        assertFalse(secondExtensionPoll.isDone(),
                "no duplicate INVOKE should be queued for the same requestId after redelivery");
    }

    /**
     * Case 5 of the #2573 fix: notifyExtensionsOfInvoke()'s own {@code stopped} check, read under
     * the same lock as quiesce()'s sweep. sendInvocation()'s write is asynchronous, so quiesce()
     * can run to completion (setting stopped=true and, since this extension is never parked,
     * queuing its SHUTDOWN straight into pendingEvents) while the runtime write is still in
     * flight. When that write's onSuccess finally fires, notifyExtensionsOfInvoke() must see
     * stopped=true and skip, or the extension would receive an INVOKE queued behind the SHUTDOWN
     * for a container that has already been told to stop. Freezes both sides on the seams the
     * other quiesce-race tests in this class use, so the write completes only after quiesce's
     * lock section has already committed stopped=true and the SHUTDOWN offer.
     */
    @Test
    @Timeout(15)
    void notifyExtensionsOfInvoke_racedByQuiesce_doesNotQueueInvokeBehindShutdown() throws Exception {
        CountDownLatch writeEntered = new CountDownLatch(1);
        CountDownLatch releaseWrite = new CountDownLatch(1);
        CountDownLatch quiesceReachedHook = new CountDownLatch(1);
        CountDownLatch releaseQuiesce = new CountDownLatch(1);
        CountDownLatch invokeNotificationSkipped = new CountDownLatch(1);

        server.stop().get(5, TimeUnit.SECONDS);
        port = findFreePort();
        server = new RuntimeApiServer(vertx, port) {
            @Override protected void beforeSendInvocationWrite(String requestId) {
                writeEntered.countDown();
                try { releaseWrite.await(5, TimeUnit.SECONDS); } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            @Override protected void afterQuiesceStoppedFlagSet() {
                quiesceReachedHook.countDown();
                try {
                    assertTrue(releaseQuiesce.await(10, TimeUnit.SECONDS),
                            "the test must explicitly release quiesce after observing the stopped guard");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError("Interrupted while holding quiesce", e);
                }
            }
            @Override protected void onStoppedDispatchSkipped() {
                invokeNotificationSkipped.countDown();
            }
        };
        server.start().get(5, TimeUnit.SECONDS);

        // Registered but never polls /event/next, so quiesce() offers SHUTDOWN straight into
        // pendingEvents (inside its own lock) rather than dispatching to a parked context.
        String extensionId = registerExtension("adapter", "INVOKE", "SHUTDOWN");

        httpClient.sendAsync(HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/2018-06-01/runtime/invocation/next"))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());
        awaitWaitingContexts(1);

        PendingInvocation invocation = new PendingInvocation(
                "req-race-shutdown", "{}".getBytes(), System.currentTimeMillis() + 60_000,
                "arn:aws:lambda:us-east-1:000000000000:function:test",
                new CompletableFuture<>());
        server.enqueue(invocation);
        assertTrue(writeEntered.await(5, TimeUnit.SECONDS),
                "sendInvocation should have reached the write hook");

        CompletableFuture<Void> quiesceDone = CompletableFuture.runAsync(server::quiesce);
        assertTrue(quiesceReachedHook.await(5, TimeUnit.SECONDS),
                "quiesce should have set stopped=true and queued SHUTDOWN before releasing its lock");

        // Let the runtime write finish now: its onSuccess fires notifyExtensionsOfInvoke() while
        // quiesce is still frozen just past committing stopped=true.
        try {
            releaseWrite.countDown();
            assertTrue(invokeNotificationSkipped.await(5, TimeUnit.SECONDS),
                    "INVOKE fan-out must observe stopped while quiesce is held");
            assertFalse(quiesceDone.isDone(), "quiesce must still be held when the guard runs");
        } finally {
            releaseQuiesce.countDown();
        }
        quiesceDone.get(5, TimeUnit.SECONDS);

        // Only the SHUTDOWN quiesce queued should be there, no INVOKE snuck in behind it.
        HttpResponse<String> first = httpClient.send(HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/2020-01-01/extension/event/next"))
                        .header("Lambda-Extension-Identifier", extensionId)
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, first.statusCode());
        assertEquals("SHUTDOWN", new JsonObject(first.body()).getString("eventType"));

        HttpResponse<String> second = httpClient.send(HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/2020-01-01/extension/event/next"))
                        .header("Lambda-Extension-Identifier", extensionId)
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(204, second.statusCode(),
                "no INVOKE should have been queued behind the SHUTDOWN once the environment stopped");
    }

    /**
     * Case 6 of the #2573 fix: pins the one intentional behavior change as deliberate. If the
     * runtime never polls /next, the extension must never see an INVOKE, matching real AWS, where
     * delivery is tied to the runtime signaling readiness for the next invocation.
     */
    @Test
    @Timeout(15)
    void notifyExtensionsOfInvoke_neverFiresIfRuntimeNeverPolls() throws Exception {
        String extensionId = registerExtension("lambda-adapter", "INVOKE");

        CompletableFuture<HttpResponse<String>> asyncNext = pollExtensionEventNext(extensionId);

        server.enqueue(new PendingInvocation(
                "req-runtime-never-polls", "{}".getBytes(), System.currentTimeMillis() + 60_000,
                "arn:aws:lambda:us-east-1:000000000000:function:test",
                new CompletableFuture<>()));

        assertTrue(server.isExtensionParked(extensionId),
                "enqueue without a runtime poller must leave the extension parked");
        assertFalse(asyncNext.isDone(),
                "extension must not receive INVOKE until the runtime actually polls /next");
    }

    @Test
    @Timeout(15)
    void extensionEventNext_receivesShutdownEventWhenServerStops() throws Exception {
        String extensionId = registerExtension("lambda-adapter", "INVOKE", "SHUTDOWN");

        CompletableFuture<HttpResponse<String>> asyncNext = httpClient.sendAsync(HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/2020-01-01/extension/event/next"))
                        .header("Lambda-Extension-Identifier", extensionId)
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());

        assertTrue(awaitExtensionParked(server, extensionId, 5000),
                "extension /event/next must be parked before stop");
        assertFalse(asyncNext.isDone());

        server.stop();

        HttpResponse<String> response = asyncNext.get(2, TimeUnit.SECONDS);
        assertEquals(200, response.statusCode());
        JsonObject body = new JsonObject(response.body());
        assertEquals("SHUTDOWN", body.getString("eventType"));
    }

    @Test
    @Timeout(10)
    void extensionInitError_returns202AndUnregistersExtension() throws Exception {
        String extensionId = registerExtension("failing-extension", "INVOKE");

        HttpResponse<String> response = httpClient.send(HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/2020-01-01/extension/init/error"))
                        .header("Lambda-Extension-Identifier", extensionId)
                        .header("Lambda-Extension-Function-Error-Type", "Extension.ConfigInvalid")
                        .POST(HttpRequest.BodyPublishers.ofString(
                                "{\"errorMessage\":\"bad config\",\"errorType\":\"Extension.ConfigInvalid\"}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(202, response.statusCode());
        assertEquals("OK", new JsonObject(response.body()).getString("status"));

        // The unregistered extension is no longer a valid target for /event/next.
        HttpResponse<String> nextResponse = httpClient.send(HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/2020-01-01/extension/event/next"))
                        .header("Lambda-Extension-Identifier", extensionId)
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(403, nextResponse.statusCode());

        // Both init/error and exit/error are fatal to the execution environment in real AWS, so
        // the server is marked faulted for WarmPool to retire the container rather than reuse it.
        assertTrue(server.isFaulted(), "init/error must condemn the execution environment");
    }

    @Test
    @Timeout(30)
    void extensionExitError_condemnsExecutionEnvironment() throws Exception {
        String extensionId = registerExtension("failing-extension", "INVOKE");
        assertFalse(server.isFaulted(), "environment must not be faulted before any error is reported");

        HttpResponse<String> response = httpClient.send(HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/2020-01-01/extension/exit/error"))
                        .header("Lambda-Extension-Identifier", extensionId)
                        .header("Lambda-Extension-Function-Error-Type", "Extension.TestError")
                        .POST(HttpRequest.BodyPublishers.ofString(
                                "{\"errorMessage\":\"crashed\",\"errorType\":\"Extension.Crash\"}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(202, response.statusCode());
        assertTrue(server.isFaulted(), "exit/error must condemn the execution environment");
    }

    /**
     * The init-readiness barrier: awaitExtensionsReady() must block until every expected extension
     * is init-ready, which AWS defines as its first /extension/event/next.
     */
    @Test
    @Timeout(30)
    void awaitExtensionsReady_blocksUntilAllExpectedExtensionsPollForEvents() throws Exception {
        server.expectExtensions(2);

        CompletableFuture<Boolean> awaited = CompletableFuture.supplyAsync(() -> {
            try {
                return server.awaitExtensionsReady(10_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        });

        String first = registerExtension("first-extension", "INVOKE");
        String second = registerExtension("second-extension", "INVOKE");
        Thread.sleep(200);
        assertFalse(awaited.isDone(), "registering alone must not open the barrier");

        pollExtensionEventNext(first);
        Thread.sleep(200);
        assertFalse(awaited.isDone(), "must still be waiting while one extension has not polled");

        pollExtensionEventNext(second);
        assertTrue(awaited.get(5, TimeUnit.SECONDS), "must unblock once all extensions are ready");
    }

    /**
     * The distinction abanna raised on PR #1773: an extension that registers immediately but then
     * spends time initialising before its first Next is *not* ready, and the barrier must hold the
     * container out of service for that whole gap. Gating on register would release it early and
     * let the first invoke race the extension's own startup — the bug the barrier exists to stop.
     */
    @Test
    @Timeout(30)
    void awaitExtensionsReady_waitsForDelayedFirstNextAfterFastRegistration() throws Exception {
        server.expectExtensions(1);
        String extensionId = registerExtension("slow-starting-extension", "INVOKE");

        CompletableFuture<Boolean> awaited = CompletableFuture.supplyAsync(() -> {
            try {
                return server.awaitExtensionsReady(10_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        });

        Thread.sleep(700);
        assertFalse(awaited.isDone(),
                "a registered-but-not-yet-polling extension must keep the barrier closed");

        pollExtensionEventNext(extensionId);
        assertTrue(awaited.get(5, TimeUnit.SECONDS),
                "the delayed first /event/next must open the barrier");
    }

    /**
     * The missed-signal case: readiness completing *before* anyone waits must not strand the
     * launch. A CountDownLatch is level-triggered, so a late await returns immediately — this
     * pins that behaviour, since an edge-triggered signal here would hang the cold start.
     */
    @Test
    @Timeout(30)
    void awaitExtensionsReady_returnsImmediatelyWhenExtensionAlreadyReady() throws Exception {
        server.expectExtensions(1);
        pollExtensionEventNext(registerExtension("fast-extension", "INVOKE"));

        long start = System.currentTimeMillis();
        assertTrue(server.awaitExtensionsReady(10_000));
        assertTrue(System.currentTimeMillis() - start < 1000,
                "an await arriving after readiness must not wait");
    }

    /**
     * Repeated polling must not count the barrier down more than once per extension, which would
     * let one chatty extension open a barrier that others have not reached yet.
     */
    @Test
    @Timeout(30)
    void awaitExtensionsReady_countsEachExtensionOnceAcrossRepeatedPolls() throws Exception {
        server.expectExtensions(2);
        String chatty = registerExtension("chatty-extension", "INVOKE");
        registerExtension("quiet-extension", "INVOKE");

        for (int i = 0; i < 3; i++) {
            CompletableFuture<HttpResponse<String>> extensionResponse = pollExtensionEventNext(chatty);
            String requestId = "req-repeated-poll-" + i;
            server.enqueue(new PendingInvocation(
                    requestId, "{}".getBytes(), System.currentTimeMillis() + 60_000,
                    "arn:aws:lambda:us-east-1:000000000000:function:test",
                    new CompletableFuture<>()));
            HttpResponse<String> runtimeResponse = httpClient.send(HttpRequest.newBuilder()
                            .uri(URI.create("http://localhost:" + port + "/2018-06-01/runtime/invocation/next"))
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, runtimeResponse.statusCode());
            HttpResponse<String> event = extensionResponse.get(5, TimeUnit.SECONDS);
            assertEquals(200, event.statusCode());
            assertEquals(requestId, new JsonObject(event.body()).getString("requestId"));
        }

        assertFalse(server.awaitExtensionsReady(300),
                "one extension polling repeatedly must not satisfy the other's slot");
    }

    /** A function with no extensions must not wait at all. */
    @Test
    @Timeout(30)
    void awaitExtensionsReady_withNoExpectedExtensions_doesNotBlock() throws Exception {
        server.expectExtensions(0);

        long start = System.currentTimeMillis();
        assertTrue(server.awaitExtensionsReady(10_000));
        assertTrue(System.currentTimeMillis() - start < 1000, "zero extensions must not wait");
    }

    /** A never-ready extension must time out rather than block forever. */
    @Test
    @Timeout(30)
    void awaitExtensionsReady_timesOutWhenExtensionNeverPolls() throws Exception {
        server.expectExtensions(1);

        assertFalse(server.awaitExtensionsReady(300),
                "a missing first /event/next must report timeout, not hang");
    }

    /**
     * The behaviour abanna reported on PR #1773: "a later invoke can still be served after
     * init/error". A *new* invocation enqueued after the environment was condemned must not be
     * dispatched to the runtime — serving it would hide a failed adapter or security extension.
     * This is distinct from the in-flight invocation covered below, which must still complete.
     */
    @Test
    @Timeout(30)
    void invokeEnqueuedAfterExtensionFatalError_isNotServed() throws Exception {
        String extensionId = registerExtension("failing-extension", "INVOKE");

        httpClient.send(HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/2020-01-01/extension/init/error"))
                        .header("Lambda-Extension-Identifier", extensionId)
                        .header("Lambda-Extension-Function-Error-Type", "Extension.TestError")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"errorMessage\":\"bad config\"}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertTrue(server.isFaulted());

        // A brand-new invocation arrives at the condemned environment.
        PendingInvocation later = new PendingInvocation(
                "req-after-fault", "{}".getBytes(), System.currentTimeMillis() + 60_000,
                "arn:aws:lambda:us-east-1:000000000000:function:test",
                new CompletableFuture<>());
        CompletableFuture<InvokeResult> laterFuture = server.enqueue(later);

        // It must be rejected outright rather than handed to the runtime's /next poller.
        InvokeResult result = laterFuture.get(5, TimeUnit.SECONDS);
        assertEquals("Unhandled", result.getFunctionError(),
                "an invoke enqueued after a fatal extension error must not be served");

        HttpResponse<String> next = httpClient.send(HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/2018-06-01/runtime/invocation/next"))
                        .timeout(Duration.ofSeconds(5))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(204, next.statusCode(),
                "the runtime must not receive work from a condemned environment");
    }

    /**
     * A sibling extension already parked on /event/next when another reports a fatal error must be
     * released, not left hanging. The faulted guard in that handler means nothing will ever wake
     * it, so without an explicit drain the long-poll stays open until stop() eventually runs — up
     * to a full function timeout later. Harmless with one extension (the aws-lambda-web-adapter
     * case), but a second one hangs.
     *
     * <p>The response is the same 500 that a *new* poll receives after a fault; AWS specifies the
     * terminal state but not what an already-open long-poll gets, so this matches shipped
     * behaviour rather than inventing a second convention.
     */
    @Test
    @Timeout(30)
    void extensionFatalError_releasesSiblingExtensionParkedOnEventNext() throws Exception {
        String survivorId = registerExtension("surviving-extension", "INVOKE", "SHUTDOWN");
        String failingId = registerExtension("failing-extension", "INVOKE");

        // The survivor is parked on /event/next before the fault fires.
        CompletableFuture<HttpResponse<String>> parked = pollExtensionEventNext(survivorId);
        assertFalse(parked.isDone(), "sibling extension should be parked with no pending event");

        reportExtensionInitError(failingId);

        HttpResponse<String> response = parked.get(5, TimeUnit.SECONDS);
        assertEquals(500, response.statusCode(),
                "a parked sibling must be released when the environment is condemned");
        assertTrue(response.body().contains("Extension.SandboxFaulted"));
    }

    /**
     * AWS requires {@code Lambda-Extension-Function-Error-Type} on both error endpoints. Retiring
     * the environment is destructive and unrecoverable, so a report missing the required header
     * must be rejected *before* anything is condemned — otherwise a caller that got the contract
     * wrong silently kills a healthy container and the 202 tells them it worked.
     */
    @Test
    @Timeout(30)
    void extensionInitError_withoutErrorTypeHeader_isRejectedAndDoesNotFault() throws Exception {
        String extensionId = registerExtension("failing-extension", "INVOKE");

        HttpResponse<String> response = httpClient.send(HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/2020-01-01/extension/init/error"))
                        .header("Lambda-Extension-Identifier", extensionId)
                        .POST(HttpRequest.BodyPublishers.ofString("{\"errorMessage\":\"bad\"}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(400, response.statusCode(),
                "a report missing the required error-type header must be rejected");
        assertFalse(server.isFaulted(),
                "a malformed report must not condemn the execution environment");
    }

    /** The same requirement on exit/error — both endpoints carry it in AWS. */
    @Test
    @Timeout(30)
    void extensionExitError_withoutErrorTypeHeader_isRejectedAndDoesNotFault() throws Exception {
        String extensionId = registerExtension("failing-extension", "INVOKE");

        HttpResponse<String> response = httpClient.send(HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/2020-01-01/extension/exit/error"))
                        .header("Lambda-Extension-Identifier", extensionId)
                        .POST(HttpRequest.BodyPublishers.ofString("{\"errorMessage\":\"bad\"}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(400, response.statusCode());
        assertFalse(server.isFaulted(),
                "a malformed report must not condemn the execution environment");
    }

    /**
     * An unknown identifier must be rejected rather than treated as a fatal report. This reverses
     * an earlier deliberate choice here (condemn regardless, on the theory that *some* extension
     * had failed): AWS validates the identifier first, and honouring an unrecognised one lets any
     * unauthenticated caller retire a healthy container.
     */
    @Test
    @Timeout(30)
    void extensionInitError_withUnknownIdentifier_isRejectedAndDoesNotFault() throws Exception {
        registerExtension("healthy-extension", "INVOKE");

        HttpResponse<String> response = httpClient.send(HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/2020-01-01/extension/init/error"))
                        .header("Lambda-Extension-Identifier", "not-a-real-id")
                        .header("Lambda-Extension-Function-Error-Type", "Extension.TestError")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"errorMessage\":\"bad\"}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(403, response.statusCode(),
                "an unknown identifier must be rejected, not honoured as a fatal report");
        assertFalse(server.isFaulted(),
                "an unknown extension must not condemn the execution environment");
    }

    /** A missing identifier is rejected the same way, and likewise must not condemn. */
    @Test
    @Timeout(30)
    void extensionInitError_withMissingIdentifier_isRejectedAndDoesNotFault() throws Exception {
        HttpResponse<String> response = httpClient.send(HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/2020-01-01/extension/init/error"))
                        .header("Lambda-Extension-Function-Error-Type", "Extension.TestError")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"errorMessage\":\"bad\"}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(403, response.statusCode());
        assertFalse(server.isFaulted());
    }

    /**
     * The positive path still works with both required headers present: the environment is
     * condemned exactly as before. Guards against the validation above over-rejecting.
     */
    @Test
    @Timeout(30)
    void extensionInitError_withRequiredHeaders_faultsAsBefore() throws Exception {
        String extensionId = registerExtension("failing-extension", "INVOKE");

        HttpResponse<String> response = httpClient.send(HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/2020-01-01/extension/init/error"))
                        .header("Lambda-Extension-Identifier", extensionId)
                        .header("Lambda-Extension-Function-Error-Type", "Extension.BadConfig")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"errorMessage\":\"bad\"}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(202, response.statusCode());
        assertTrue(server.isFaulted(),
                "a well-formed report must still condemn the execution environment");
    }

    /**
     * AWS makes an init/exit error terminal for the Extensions API too, not only for runtime work:
     * once the environment is condemned no further extension call succeeds. A registration that
     * still returned 200 would hand a second extension an identifier that can never receive an
     * event, leaving it polling a container that is on its way to being retired.
     */
    @Test
    @Timeout(30)
    void extensionRegisterAfterFatalError_isRejected() throws Exception {
        String extensionId = registerExtension("failing-extension", "INVOKE");
        reportExtensionInitError(extensionId);

        HttpResponse<String> response = httpClient.send(HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/2020-01-01/extension/register"))
                        .header("Lambda-Extension-Name", "late-extension")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"events\":[\"INVOKE\"]}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(500, response.statusCode(),
                "registration into a condemned environment must fail, not hand back an identifier");
        assertTrue(response.body().contains("Extension.SandboxFaulted"));
    }

    /**
     * The same rule for /event/next, and the reason it is a 500 rather than the 204 used for an
     * orderly shutdown: an extension reads 204 as "nothing right now" and polls again, so a 204
     * here would spin it against a dead environment instead of telling it to stop.
     */
    @Test
    @Timeout(30)
    void extensionEventNextAfterFatalError_isRejected() throws Exception {
        String survivorId = registerExtension("surviving-extension", "INVOKE");
        String failingId = registerExtension("failing-extension", "INVOKE");
        reportExtensionInitError(failingId);

        // The still-registered extension polls after a *different* extension condemned the
        // environment — the fault is environment-wide, not scoped to the reporter.
        HttpResponse<String> response = httpClient.send(HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/2020-01-01/extension/event/next"))
                        .header("Lambda-Extension-Identifier", survivorId)
                        .timeout(Duration.ofSeconds(5))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(500, response.statusCode(),
                "a condemned environment must not park or serve further extension polls");
        assertTrue(response.body().contains("Extension.SandboxFaulted"));
    }

    /**
     * The in-flight invocation must still complete normally: real AWS condemns the environment for
     * *future* work, and tearing the runtime down mid-invoke would lose a result that did compute.
     */
    @Test
    @Timeout(30)
    void extensionFatalError_doesNotBreakInFlightInvocation() throws Exception {
        String extensionId = registerExtension("failing-extension", "INVOKE");

        PendingInvocation invocation = new PendingInvocation(
                "req-fatal", "{\"hello\":\"world\"}".getBytes(), System.currentTimeMillis() + 60_000,
                "arn:aws:lambda:us-east-1:000000000000:function:test",
                new CompletableFuture<>());
        CompletableFuture<InvokeResult> resultFuture = server.enqueue(invocation);

        // Runtime picks the invocation up, then the extension dies mid-invoke.
        HttpResponse<String> next = httpClient.send(HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/2018-06-01/runtime/invocation/next"))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, next.statusCode());

        httpClient.send(HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/2020-01-01/extension/exit/error"))
                        .header("Lambda-Extension-Identifier", extensionId)
                        .header("Lambda-Extension-Function-Error-Type", "Extension.TestError")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"errorMessage\":\"crashed\"}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertTrue(server.isFaulted());

        // The runtime's own response still lands and completes the invocation successfully.
        httpClient.send(HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port
                                + "/2018-06-01/runtime/invocation/req-fatal/response"))
                        .POST(HttpRequest.BodyPublishers.ofString("{\"ok\":true}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        InvokeResult result = resultFuture.get(10, TimeUnit.SECONDS);
        assertEquals(200, result.getStatusCode());
        assertNull(result.getFunctionError(), "in-flight invocation must not be failed by the extension fault");
        assertEquals("{\"ok\":true}", new String(result.getPayload()));
    }

    /**
     * Regression for the historical orphaned-SHUTDOWN race (floci-io/floci#1882): stop()
     * could flip stopped=true and offer a SHUTDOWN event in the exact window a concurrent
     * /event/next request had already polled-empty and was about to check stopped, so the
     * request got a bare 204 with the SHUTDOWN never delivered. Stress it with many
     * iterations of a jittered race between stop() and /event/next, asserting SHUTDOWN is
     * always delivered exactly once — never orphaned (zero deliveries) and never duplicated.
     */
    @Test
    @Timeout(60)
    void extensionShutdown_racedAgainstStop_isNeverOrphaned() throws Exception {
        int iterations = 500;
        AtomicInteger totalDelivered = new AtomicInteger();

        for (int i = 0; i < iterations; i++) {
            // A fresh client per iteration — the port may be reused from an earlier iteration, and
            // a shared client's connection pool could otherwise hand back a stale pooled
            // connection to that iteration's now-closed server.
            HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
            try (AutoCloseable clientCleanup = () -> {
                client.shutdownNow();
                assertTrue(client.awaitTermination(Duration.ofSeconds(5)), "HTTP client did not terminate");
            }) {
                int freshPort = findFreePort();
                RuntimeApiServer freshServer = new RuntimeApiServer(vertx, freshPort);
                try (AutoCloseable serverCleanup = () -> freshServer.stop().get(5, TimeUnit.SECONDS)) {
                    freshServer.start().get(5, TimeUnit.SECONDS);
                    String extensionId = registerExtensionOn(client, freshPort, "lambda-adapter", "SHUTDOWN");

                    CompletableFuture<HttpResponse<String>> asyncNext = client.sendAsync(
                            HttpRequest.newBuilder()
                                    .uri(URI.create("http://localhost:" + freshPort + "/2020-01-01/extension/event/next"))
                                    .header("Lambda-Extension-Identifier", extensionId)
                                    .GET().build(),
                            HttpResponse.BodyHandlers.ofString());

                    // Wait for the poll to actually park before racing stop() against it. A fixed
                    // sleep only *assumes* it parked: on a loaded machine the sleep expires first,
                    // stop() closes the listening socket while the request is still in flight, and
                    // the client sees the connection die (EOFException) rather than the SHUTDOWN
                    // this test is about. Same reasoning as
                    // extensionRegister_racedAgainstStop_eventuallyDeliversShutdown.
                    assertTrue(awaitExtensionParked(freshServer, extensionId, 5000),
                            "extension never parked on /event/next; the stop() race was never set up");
                    freshServer.stop();

                    HttpResponse<String> response = asyncNext.get(5, TimeUnit.SECONDS);
                    boolean deliveredHere = response.statusCode() == 200
                            && "SHUTDOWN".equals(new JsonObject(response.body()).getString("eventType"));
                    if (deliveredHere) {
                        totalDelivered.incrementAndGet();
                    } else {
                        // Didn't land in this specific request — a subsequent poll with the same
                        // identifier must still find the SHUTDOWN queued (never orphaned).
                        HttpResponse<String> retry = client.send(HttpRequest.newBuilder()
                                        .uri(URI.create(
                                                "http://localhost:" + freshPort + "/2020-01-01/extension/event/next"))
                                        .header("Lambda-Extension-Identifier", extensionId)
                                        .GET().build(),
                                HttpResponse.BodyHandlers.ofString());
                        if (retry.statusCode() == 200
                                && "SHUTDOWN".equals(new JsonObject(retry.body()).getString("eventType"))) {
                            totalDelivered.incrementAndGet();
                        }
                    }
                }
            }
        }

        assertEquals(iterations, totalDelivered.get(),
                "every iteration's SHUTDOWN must be delivered exactly once (never orphaned)");
    }

    /**
     * Equivalent race for the runtime invocation queue: races enqueue() against stop() with
     * jitter across many iterations, asserting the invocation's resultFuture always completes
     * (real dispatch or ContainerStopped) — a hang here trips the test timeout, an unambiguous
     * regression signal for an orphaned invocation.
     */
    @Test
    @Timeout(60)
    void enqueueRacedAgainstStop_alwaysCompletesResultFuture() throws Exception {
        int iterations = 500;
        ThreadLocalRandom random = ThreadLocalRandom.current();

        for (int i = 0; i < iterations; i++) {
            int freshPort = findFreePort();
            RuntimeApiServer freshServer = new RuntimeApiServer(vertx, freshPort);
            freshServer.start().get(5, TimeUnit.SECONDS);
            try {
                PendingInvocation invocation = new PendingInvocation(
                        "req-race-" + i, "{}".getBytes(), System.currentTimeMillis() + 60_000,
                        "arn:aws:lambda:us-east-1:000000000000:function:test",
                        new CompletableFuture<>());

                Thread stopper = new Thread(() -> {
                    try {
                        Thread.sleep(random.nextInt(0, 5));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    freshServer.stop();
                });
                stopper.start();
                freshServer.enqueue(invocation);
                stopper.join(5000);

                InvokeResult result = invocation.getResultFuture().get(5, TimeUnit.SECONDS);
                assertNotNull(result, "resultFuture must always complete, never hang");
            } finally {
                freshServer.stop().get(5, TimeUnit.SECONDS);
            }
        }
    }

    /**
     * /extension/register racing stop() (floci-io/floci#1882: register previously didn't
     * check stopped at all). Registration itself always completes before stop() can begin
     * (the race is purely over which one observes the other's effect first — stop() draining
     * an empty extensions map vs. register() finding stopped already true), and whatever
     * identifier comes back, a subsequent /event/next with it must eventually return SHUTDOWN
     * rather than hanging or 403ing inconsistently.
     */
    @Test
    @Timeout(60)
    void extensionRegister_racedAgainstStop_eventuallyDeliversShutdown() throws Exception {
        int iterations = 300;

        for (int i = 0; i < iterations; i++) {
            HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
            int freshPort = findFreePort();
            RuntimeApiServer freshServer = new RuntimeApiServer(vertx, freshPort);
            freshServer.start().get(5, TimeUnit.SECONDS);
            try {
                String extensionId = registerExtensionOn(client, freshPort, "lambda-adapter", "SHUTDOWN");
                // Race stop() against the extension's very first /event/next poll, which may
                // land before or after stop() — either way SHUTDOWN must still be delivered.
                CompletableFuture<HttpResponse<String>> asyncNext = client.sendAsync(
                        HttpRequest.newBuilder()
                                .uri(URI.create("http://localhost:" + freshPort + "/2020-01-01/extension/event/next"))
                                .header("Lambda-Extension-Identifier", extensionId)
                                .GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                // Wait for the poll to actually park before racing stop() against it. A sleep here
                // is not enough: it asserts the request has parked without checking, and on a
                // loaded machine it expires first, so stop() closes the socket while the request
                // is still in flight. The poll then never reaches the handler, stop()'s fan-out
                // finds no waiting context to hand SHUTDOWN to, and the client sees the connection
                // die (EOFException, or ConnectException if it lost the race even earlier) rather
                // than the SHUTDOWN this test is about.
                assertTrue(awaitExtensionParked(freshServer, extensionId, 5000),
                        "extension never parked on /event/next; the stop() race was never set up");
                freshServer.stop();

                HttpResponse<String> response = asyncNext.get(5, TimeUnit.SECONDS);
                assertEquals(200, response.statusCode(),
                        "a registered extension must eventually see SHUTDOWN, never hang/403");
                assertEquals("SHUTDOWN", new JsonObject(response.body()).getString("eventType"));
            } finally {
                freshServer.stop().get(5, TimeUnit.SECONDS);
                client.close();
            }
        }
    }

    /**
     * handleExtensionFatalError racing stop()'s SHUTDOWN fan-out: no exception, no
     * double-processing. The fatal-error POST completes before stop() begins tearing down
     * the connection (dispatched synchronously, unlike the long-polling /event/next above),
     * so the only race is stop()'s SHUTDOWN fan-out landing concurrently with the extension
     * having just been removed from the map.
     */
    @Test
    @Timeout(30)
    void extensionFatalError_racedAgainstStop_noExceptionNoDoubleProcessing() throws Exception {
        int iterations = 300;

        for (int i = 0; i < iterations; i++) {
            HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
            int freshPort = findFreePort();
            RuntimeApiServer freshServer = new RuntimeApiServer(vertx, freshPort);
            freshServer.start().get(5, TimeUnit.SECONDS);
            try {
                String extensionId = registerExtensionOn(client, freshPort, "failing-extension", "INVOKE", "SHUTDOWN");

                HttpResponse<String> response = client.send(HttpRequest.newBuilder()
                                .uri(URI.create(
                                        "http://localhost:" + freshPort + "/2020-01-01/extension/init/error"))
                                .header("Lambda-Extension-Identifier", extensionId)
                                .header("Lambda-Extension-Function-Error-Type", "Extension.TestError")
                        .POST(HttpRequest.BodyPublishers.ofString("{}"))
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(202, response.statusCode(), "fatal-error endpoint must not throw under the race");

                // stop() runs immediately after — races its SHUTDOWN fan-out against the
                // extension having just been removed by the fatal-error handler above.
                freshServer.stop().get(5, TimeUnit.SECONDS);
            } finally {
                freshServer.stop().get(5, TimeUnit.SECONDS);
                client.close();
            }
        }
    }

    /**
     * Regression guard against reintroducing worker-thread pinning: NEXT_PATH must stay
     * non-blocking/event-loop-based, since the container's language-runtime bootstrap holds
     * this long-poll open for its entire idle lifetime. Parking more concurrent /next polls
     * than the default Quarkus worker pool (20 threads) must still succeed — this would fail
     * or hang if a future change moved NEXT_PATH to a blockingHandler/wait() design.
     */
    @Test
    @Timeout(30)
    void manyConcurrentNextPollers_exceedingWorkerPoolSize_allParkAndComplete() throws Exception {
        int serverCount = 30;
        List<RuntimeApiServer> servers = new ArrayList<>();
        List<Integer> ports = new ArrayList<>();
        try {
            for (int i = 0; i < serverCount; i++) {
                int freshPort = findFreePort();
                RuntimeApiServer freshServer = new RuntimeApiServer(vertx, freshPort);
                freshServer.start().get(5, TimeUnit.SECONDS);
                servers.add(freshServer);
                ports.add(freshPort);
            }

            List<CompletableFuture<HttpResponse<String>>> pending = new ArrayList<>();
            for (int freshPort : ports) {
                pending.add(httpClient.sendAsync(HttpRequest.newBuilder()
                                .uri(URI.create("http://localhost:" + freshPort + "/2018-06-01/runtime/invocation/next"))
                                .GET().build(),
                        HttpResponse.BodyHandlers.ofString()));
            }

            await().alias("all concurrent runtime pollers parked").atMost(Duration.ofSeconds(5))
                    .until(() -> servers.stream().allMatch(s -> s.waitingContextsSize() == 1));
            for (CompletableFuture<HttpResponse<String>> f : pending) {
                assertFalse(f.isDone(), "all pollers should be parked, none held on a blocking thread");
            }

            for (int i = 0; i < serverCount; i++) {
                servers.get(i).enqueue(new PendingInvocation(
                        "req-many-" + i, "{}".getBytes(), System.currentTimeMillis() + 60_000,
                        "arn:aws:lambda:us-east-1:000000000000:function:test",
                        new CompletableFuture<>()));
            }

            for (CompletableFuture<HttpResponse<String>> f : pending) {
                assertEquals(200, f.get(5, TimeUnit.SECONDS).statusCode());
            }
        } finally {
            for (RuntimeApiServer s : servers) {
                s.stop().get(5, TimeUnit.SECONDS);
            }
        }
    }

    private String registerExtensionOn(HttpClient client, int targetPort, String name, String... events)
            throws Exception {
        String eventsJson = String.join(",", Arrays.stream(events).map(e -> "\"" + e + "\"").toList());
        HttpResponse<String> response = client.send(HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + targetPort + "/2020-01-01/extension/register"))
                        .header("Lambda-Extension-Name", name)
                        .POST(HttpRequest.BodyPublishers.ofString("{\"events\":[" + eventsJson + "]}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        return response.headers().firstValue("Lambda-Extension-Identifier").orElseThrow();
    }

    /** Has the given extension report an init error, condemning the execution environment. */
    private void reportExtensionInitError(String extensionId) throws Exception {
        HttpResponse<String> response = httpClient.send(HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/2020-01-01/extension/init/error"))
                        .header("Lambda-Extension-Identifier", extensionId)
                        .header("Lambda-Extension-Function-Error-Type", "Extension.TestError")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"errorMessage\":\"bad config\"}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(202, response.statusCode());
        assertTrue(server.isFaulted());
    }

    /**
     * Issues one /extension/event/next for the given extension, which is what marks it init-ready.
     *
     * <p>Waits until this poll has parked or returned an already-queued event, rather than awaiting
     * a response that might require a later INVOKE or SHUTDOWN. The previous poll must have
     * completed so its parked context cannot satisfy this poll's readiness check.
     */
    private CompletableFuture<HttpResponse<String>> pollExtensionEventNext(String extensionId)
            throws Exception {
        assertFalse(server.isExtensionParked(extensionId),
                "the previous extension poll must complete before polling again");
        CompletableFuture<HttpResponse<String>> pending = httpClient.sendAsync(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/2020-01-01/extension/event/next"))
                        .header("Lambda-Extension-Identifier", extensionId)
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());
        await().alias("extension poll reached the server").atMost(Duration.ofSeconds(5))
                .until(() -> server.isExtensionParked(extensionId) || pending.isDone());
        return pending;
    }

    private String registerExtension(String name, String... events) throws Exception {
        String eventsJson = String.join(",", Arrays.stream(events).map(e -> "\"" + e + "\"").toList());
        HttpResponse<String> response = httpClient.send(HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/2020-01-01/extension/register"))
                        .header("Lambda-Extension-Name", name)
                        .POST(HttpRequest.BodyPublishers.ofString("{\"events\":[" + eventsJson + "]}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        return response.headers().firstValue("Lambda-Extension-Identifier").orElseThrow();
    }

    @Test
    void findFreePort_staysOutsideAutomaticAllocationRanges() throws IOException {
        NEXT_PORT_OFFSET.set(32768 - TEST_PORT_BASE);

        int selectedPort = findFreePort();

        assertTrue(selectedPort >= 1024 && selectedPort < 32768,
                "The listener must stay outside default automatic allocation ranges: " + selectedPort);
    }

    @Test
    void findFreePort_skipsOccupiedLoopbackPort() throws IOException {
        int occupiedPort = findFreePort();
        try (ServerSocket listener = new ServerSocket()) {
            listener.setReuseAddress(true);
            listener.bind(new InetSocketAddress("127.0.0.1", occupiedPort));
            NEXT_PORT_OFFSET.set(occupiedPort - TEST_PORT_BASE);

            assertNotEquals(occupiedPort, findFreePort());
        }
    }

    private static final int TEST_PORT_BASE = 20000;
    private static final int TEST_PORT_RANGE = 10000;

    // Rotate below default automatic allocation ranges without immediately reusing stress-test connections.
    private static final AtomicInteger NEXT_PORT_OFFSET =
            new AtomicInteger(ThreadLocalRandom.current().nextInt(TEST_PORT_RANGE));

    private static int findFreePort() throws IOException {
        for (int attempt = 0; attempt < TEST_PORT_RANGE; attempt++) {
            int candidate = TEST_PORT_BASE
                    + Math.floorMod(NEXT_PORT_OFFSET.getAndIncrement(), TEST_PORT_RANGE);
            try (ServerSocket socket = new ServerSocket()) {
                socket.setReuseAddress(false);
                socket.bind(new InetSocketAddress("0.0.0.0", candidate));
                return candidate;
            } catch (IOException expected) {
                // An occupied port is skipped.
            }
        }
        throw new IOException("no free port in " + TEST_PORT_BASE + "-" + (TEST_PORT_BASE + TEST_PORT_RANGE));
    }

    /**
     * Polls until the extension is parked on {@code /extension/event/next}, so a test can race
     * {@code stop()} against a poll that has provably landed rather than one assumed to have
     * landed after a fixed sleep.
     *
     * @return true if it parked within the timeout; false if it never did.
     */
    private static boolean awaitExtensionParked(RuntimeApiServer server, String extensionId, long timeoutMs)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            if (server.isExtensionParked(extensionId)) {
                return true;
            }
            Thread.sleep(1);
        }
        return server.isExtensionParked(extensionId);
    }
}
