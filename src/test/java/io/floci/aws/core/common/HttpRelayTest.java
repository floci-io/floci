package io.floci.aws.core.common;

import io.floci.aws.testing.ClientAnswers;
import io.floci.aws.testing.ParallelLocks;
import io.vertx.core.MultiMap;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.RequestOptions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.net.ServerSocket;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

// Binds ephemeral ports for a backend and a front, and dials a port it has just released.
@ResourceLock(ParallelLocks.PORTS)
class HttpRelayTest {

    private final AtomicReference<String> backendSaw = new AtomicReference<>();
    private final AtomicReference<MultiMap> backendHeaders = new AtomicReference<>();
    private Vertx vertx;
    private HttpClient client;
    private int backendPort;

    private record Answered(HttpClientResponse response, String body) {
    }

    @BeforeEach
    void setUp() throws Exception {
        vertx = Vertx.vertx();
        HttpServer backend = vertx.createHttpServer().requestHandler(request -> request.body().onSuccess(body -> {
            backendSaw.set(request.method() + " " + request.uri() + " " + body);
            backendHeaders.set(MultiMap.caseInsensitiveMultiMap().addAll(request.headers()));
            request.response().headers().add("Set-Cookie", "a=1").add("Set-Cookie", "b=2")
                    .add("Proxy-Authenticate", "Basic");
            if (request.uri().startsWith("/connection")) {
                request.response().headers().add("Connection", "X-Secret").add("X-Secret", "s");
            }
            request.response().setStatusCode(201).end("answer");
        })).listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        backendPort = backend.actualPort();
        client = vertx.createHttpClient();
    }

    @AfterEach
    void tearDown() throws Exception {
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    @Test
    void aRequestGoesOnWithItsEndToEndHeadersAndTheBackendsAnswerComesBackWhole() throws Exception {
        int front = front(backendPort);

        Answered answer = send(front, HttpMethod.POST, "/a/b?c=d", "payload", Map.of("X-Kept", "yes",
                "Proxy-Authorization", "Basic eDp5", "Keep-Alive", "timeout=5"));

        assertEquals("POST /a/b?c=d payload", backendSaw.get());
        MultiMap seen = backendHeaders.get();
        assertEquals("127.0.0.1:" + backendPort, seen.get("Host"));
        assertEquals("yes", seen.get("X-Kept"));
        assertEquals("added", seen.get("X-Added"), "the caller changes the headers before they go on");
        assertNull(seen.get("Proxy-Authorization"));
        assertNull(seen.get("Keep-Alive"));

        assertEquals(201, answer.response().statusCode());
        assertEquals("answer", answer.body());
        assertEquals(List.of("a=1", "b=2"), answer.response().headers().getAll("Set-Cookie"));
        assertFalse(answer.response().headers().contains("Proxy-Authenticate"));
    }

    @Test
    void theHeadersAConnectionHeaderNamesStayOnTheirConnectionEachWay() throws Exception {
        int front = front(backendPort);

        Answered answer = send(front, HttpMethod.GET, "/connection", "", Map.of("Connection", "X-Internal, TE",
                "X-Internal", "v", "X-Kept", "yes"));

        MultiMap seen = backendHeaders.get();
        assertNull(seen.get("X-Internal"));
        assertEquals("yes", seen.get("X-Kept"));
        assertEquals(201, answer.response().statusCode());
        assertFalse(answer.response().headers().contains("X-Secret"));
        assertEquals(List.of("a=1", "b=2"), answer.response().headers().getAll("Set-Cookie"));
    }

    @Test
    void aBackendThatCantBeAskedIsAnsweredWithServiceUnavailable() throws Exception {
        int closed;
        try (ServerSocket socket = new ServerSocket(0)) {
            closed = socket.getLocalPort();
        }
        int front = front(closed);

        Answered answer = send(front, HttpMethod.GET, "/", "", Map.of());

        assertEquals(503, answer.response().statusCode());
        assertTrue(answer.body().contains("Service unavailable"));
    }

    private int front(int port) throws Exception {
        HttpClient relayClient = vertx.createHttpClient();
        return vertx.createHttpServer().requestHandler(request -> request.body().onSuccess(body -> {
            MultiMap headers = HttpRelay.endToEnd(request.headers());
            headers.set("X-Added", "added");
            HttpRelay.forward(relayClient, request, body, "127.0.0.1", port, headers);
        })).listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS).actualPort();
    }

    private Answered send(int port, HttpMethod method, String uri, String body, Map<String, String> headers)
            throws Exception {
        return client.request(new RequestOptions().setHost("127.0.0.1").setPort(port).setMethod(method).setURI(uri))
                .compose(request -> {
                    headers.forEach(request::putHeader);
                    return ClientAnswers.answer(request, body, response -> response.body()
                            .map(answer -> new Answered(response, answer.toString())));
                })
                .toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }
}
