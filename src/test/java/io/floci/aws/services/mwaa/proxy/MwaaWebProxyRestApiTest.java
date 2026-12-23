package io.floci.aws.services.mwaa.proxy;

import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.services.mwaa.model.InvokeRestApiRequest;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testutil.FreePorts;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code InvokeRestApi}'s call to an environment's Airflow, against a fake one that signs in as each version does. */
@ResourceLock(ParallelLocks.PORTS)
class MwaaWebProxyRestApiTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration LONG = Duration.ofSeconds(30);
    private static final Duration SHORT = Duration.ofMillis(200);

    private Vertx vertx;
    private HttpServer backend;
    private MwaaWebProxy proxy;
    private final List<ApiCall> apiCalls = new CopyOnWriteArrayList<>();
    private volatile Consumer<HttpServerRequest> api = req -> req.response().end("{\"dags\":[],\"total_entries\":0}");
    private volatile Consumer<HttpServerRequest> signIn = MwaaWebProxyRestApiTest::acceptSignIn;

    private record ApiCall(String request, String authorization, String cookie, String contentType, String body) {
    }

    @BeforeEach
    void setUp() throws Exception {
        vertx = Vertx.vertx();
        backend = vertx.createHttpServer()
                .requestHandler(this::fakeAirflow)
                .listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (proxy != null) {
            proxy.stop();
        }
        vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private void fakeAirflow(HttpServerRequest req) {
        if ("/auth/token".equals(req.path()) || "/login/".equals(req.path())) {
            signIn.accept(req);
        } else {
            req.body().onSuccess(body -> {
                apiCalls.add(new ApiCall(req.method() + " " + req.uri(), req.getHeader("Authorization"),
                        req.getHeader("Cookie"), req.getHeader("Content-Type"), body.toString()));
                api.accept(req);
            });
        }
    }

    private static void acceptSignIn(HttpServerRequest req) {
        if ("/auth/token".equals(req.path())) {
            req.response().setStatusCode(201).end("{\"access_token\":\"a.jwt.token\"}");
        } else {
            boolean form = "GET".equals(req.method().name());
            req.response().setStatusCode(form ? 200 : 302)
                    .putHeader("Set-Cookie", (form ? "session=anonymous" : "session=signed-in") + "; HttpOnly; Path=/");
            if (!form) {
                req.response().putHeader("Location", "/home");
            }
            req.response().end();
        }
    }

    private void startProxy(String airflowVersion, Duration timeout) throws Exception {
        proxy = new MwaaWebProxy("env1", vertx, "127.0.0.1", backend.actualPort(),
                (environmentName, cliToken) -> false,
                command -> new ContainerExec.Result(0, "", "", false),
                (environmentName, webToken) -> false,
                new MwaaWebProxy.AirflowAccount("admin", "s3cret", airflowVersion), null, timeout);
        proxy.start(FreePorts.anyInterfacePort());
    }

    private static InvokeRestApiRequest request(String method, String path, String query, String body) {
        return new InvokeRestApiRequest(path, method, json(query), json(body));
    }

    private static JsonNode json(String text) {
        return text == null ? null : JSON.readTree(text);
    }

    @Test
    void airflow3IsCalledUnderApiV2WithTheAdminsToken() throws Exception {
        startProxy("3.3.1", LONG);

        AirflowRestResponse response = proxy.callRestApi(request("GET", "/dags", "{\"paused\": false}", null));

        assertEquals(new AirflowRestResponse(200, json("{\"dags\":[],\"total_entries\":0}")), response);
        assertEquals(List.of(new ApiCall("GET /api/v2/dags?paused=false", "Bearer a.jwt.token", null, null, "")),
                apiCalls);
    }

    @Test
    void airflow2IsCalledUnderApiV1WithTheAdminsSession() throws Exception {
        startProxy("2.11.2", LONG);

        proxy.callRestApi(request("POST", "/variables", null, "{\"key\":\"k\",\"value\":\"v\"}"));

        assertEquals(List.of(new ApiCall("POST /api/v1/variables", null, "session=signed-in", "application/json",
                "{\"key\":\"k\",\"value\":\"v\"}")), apiCalls);
    }

    @Test
    void anAirflowErrorIsReturnedWithItsStatusAndBody() throws Exception {
        startProxy("3.3.1", LONG);
        api = req -> req.response().setStatusCode(404).end("{\"detail\":\"no such DAG\"}");

        assertEquals(new AirflowRestResponse(404, json("{\"detail\":\"no such DAG\"}")),
                proxy.callRestApi(request("GET", "/dags/x", null, null)));
    }

    @Test
    void anEmptyAnswerHasNoBodyAndATextOneIsAString() throws Exception {
        startProxy("3.3.1", LONG);
        api = req -> req.response().setStatusCode(204).end();
        AirflowRestResponse empty = proxy.callRestApi(request("DELETE", "/variables/k", null, null));
        api = req -> req.response().end("plain text");
        AirflowRestResponse text = proxy.callRestApi(request("GET", "/dagSources/x", null, null));

        assertEquals(204, empty.statusCode());
        assertNull(empty.body());
        assertEquals("plain text", text.body().stringValue());
    }

    @Test
    void aCallPastTheTimeLimitFailsAndEndsTheRequest() throws Exception {
        startProxy("3.3.1", SHORT);
        CompletableFuture<Void> closed = new CompletableFuture<>();
        api = req -> req.connection().closeHandler(closed::complete);

        IOException error = assertThrows(IOException.class,
                () -> proxy.callRestApi(request("GET", "/dags", null, null)));

        assertTrue(error.getMessage().contains("did not answer within"), error.getMessage());
        closed.get(10, TimeUnit.SECONDS);
    }

    @ParameterizedTest
    @ValueSource(strings = {"3.3.1", "2.11.2"})
    void aCallThatRunsOutOfTimeSigningInEndsTheSignInAndNeverReachesTheApi(String airflowVersion) throws Exception {
        startProxy(airflowVersion, SHORT);
        CompletableFuture<Void> closed = new CompletableFuture<>();
        signIn = req -> req.connection().closeHandler(closed::complete);

        assertThrows(IOException.class, () -> proxy.callRestApi(request("POST", "/dags/late/dagRuns", null, "{}")));

        closed.get(10, TimeUnit.SECONDS);
        assertEquals(List.of(), apiCalls);
    }

    @Test
    void anInterruptedCallEndsTheSignInAndNeverReachesTheApi() throws Exception {
        startProxy("3.3.1", LONG);
        CompletableFuture<Void> signingIn = new CompletableFuture<>();
        CompletableFuture<Void> closed = new CompletableFuture<>();
        signIn = req -> {
            req.connection().closeHandler(closed::complete);
            signingIn.complete(null);
        };
        CompletableFuture<Exception> outcome = new CompletableFuture<>();
        Thread caller = new Thread(() -> {
            try {
                proxy.callRestApi(request("POST", "/dags/late/dagRuns", null, "{}"));
                outcome.complete(null);
            } catch (IOException e) {
                outcome.complete(e);
            }
        });
        caller.start();
        signingIn.get(10, TimeUnit.SECONDS);
        caller.interrupt();

        assertInstanceOf(IOException.class, outcome.get(10, TimeUnit.SECONDS));
        closed.get(10, TimeUnit.SECONDS);
        assertEquals(List.of(), apiCalls);
    }

    @Test
    void aResponseOverSixMegabytesFails() throws Exception {
        startProxy("3.3.1", LONG);
        api = req -> req.response().end(Buffer.buffer(new byte[6 * 1024 * 1024 + 1]));

        IOException error = assertThrows(IOException.class,
                () -> proxy.callRestApi(request("GET", "/dags", null, null)));

        assertTrue(error.getMessage().contains("exceeds 6 MB"), error.getMessage());
    }

    @Test
    void aRefusedSignInFails() throws Exception {
        startProxy("3.3.1", LONG);
        signIn = req -> req.response().setStatusCode(401).end("{}");

        IOException error = assertThrows(IOException.class,
                () -> proxy.callRestApi(request("GET", "/dags", null, null)));

        assertTrue(error.getMessage().contains("HTTP 401"), error.getMessage());
        assertEquals(List.of(), apiCalls);
    }

    @Test
    void theUriEscapesWhatARequestLineCannotHoldAndRepeatsListParameters() {
        assertEquals("/api/v1/dags/a%20b/dagRuns/manual__2025-01-01T00:00:00+00:00?limit=5&tags=x%26y&tags=z",
                MwaaWebProxy.restApiUri("/api/v1", request("GET", "/dags/a b/dagRuns/manual__2025-01-01T00:00:00+00:00",
                        "{\"limit\": 5, \"tags\": [\"x&y\", \"z\"], \"unset\": null}", null)));
        assertEquals("/api/v2/dags?limit=1&offset=2",
                MwaaWebProxy.restApiUri("/api/v2", request("GET", "/dags?limit=1", "{\"offset\": 2}", null)));
        assertEquals("/api/v2/dags/%22%5Bx%5D%7B%7C%7D%23%C3%A9/a%2Fb",
                MwaaWebProxy.restApiUri("/api/v2", request("GET", "/dags/\"[x]{|}#\u00e9/a%2Fb", null, null)));
        assertEquals("/api/v2/dags%0D%0AX:%201", MwaaWebProxy.restApiUri("/api/v2", request("GET", "/dags\r\nX: 1",
                "{}", null)));
    }
}
