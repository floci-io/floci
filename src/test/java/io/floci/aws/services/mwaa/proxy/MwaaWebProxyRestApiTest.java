package io.floci.aws.services.mwaa.proxy;

import io.floci.aws.core.common.AuthorizedValues;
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
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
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
                (environmentName, webToken) -> Optional.empty(),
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

        AirflowRestResponse response = proxy.callRestApi(request("GET", "/dags", "{\"paused\": false}", null),
                AirflowUser.ADMIN);

        assertEquals(new AirflowRestResponse(200, json("{\"dags\":[],\"total_entries\":0}")), response);
        assertEquals(List.of(new ApiCall("GET /api/v2/dags?paused=false", "Bearer a.jwt.token", null, null, "")),
                apiCalls);
    }

    @Test
    void airflow2IsCalledUnderApiV1WithTheAdminsSession() throws Exception {
        startProxy("2.11.2", LONG);

        proxy.callRestApi(request("POST", "/variables", null, "{\"key\":\"k\",\"value\":\"v\"}"), AirflowUser.ADMIN);

        assertEquals(List.of(new ApiCall("POST /api/v1/variables", null, "session=signed-in", "application/json",
                "{\"key\":\"k\",\"value\":\"v\"}")), apiCalls);
    }

    /** Airflow's users API: a GET of a user has {@code userStatus} and {@code roles}, a POST {@code createStatus}. */
    private Consumer<HttpServerRequest> usersApi(int userStatus, String roles, int createStatus) {
        return req -> {
            if (!req.path().contains("/users")) {
                req.response().end("{}");
            } else if ("GET".equals(req.method().name())) {
                req.response().setStatusCode(userStatus).end("{\"roles\":" + roles + "}");
            } else {
                req.response().setStatusCode("POST".equals(req.method().name()) ? createStatus : 200).end("{}");
            }
        };
    }

    private static final AirflowUser ANA = new AirflowUser("assumed-role/Dev/ana@example.com", List.of("Op", "Viewer"),
            List.of("Admin", "Op", "User", "Viewer", "Public"));
    private static final String ANAS_PATH = "/auth/fab/v1/users/assumed-role%3ADev%3Aana%40example.com";

    private static List<String> rolesOf(ApiCall call) {
        return json(call.body()).path("roles").valueStream().map(role -> role.path("name").stringValue()).toList();
    }

    @Test
    void aCallersFirstCallMakesTheirAirflowUserWithTheRolesTheyAreAllowed() throws Exception {
        List<JsonNode> signIns = new CopyOnWriteArrayList<>();
        signIn = req -> req.body().onSuccess(body -> {
            signIns.add(json(body.toString()));
            req.response().setStatusCode(201).end("{\"access_token\":\"token-" + signIns.size() + "\"}");
        });
        api = usersApi(404, "[]", 200);
        startProxy("3.3.1", LONG);

        proxy.callRestApi(request("GET", "/dags", null, null), ANA);

        assertEquals(List.of("GET " + ANAS_PATH, "POST /auth/fab/v1/users", "GET /api/v2/dags"),
                apiCalls.stream().map(ApiCall::request).toList());
        assertEquals(List.of("Bearer token-1", "Bearer token-1", "Bearer token-2"),
                apiCalls.stream().map(ApiCall::authorization).toList());
        JsonNode made = json(apiCalls.get(1).body());
        assertEquals("assumed-role:Dev:ana@example.com", made.path("username").stringValue());
        assertEquals("ana@example.com", made.path("first_name").stringValue());
        assertEquals(List.of("Op", "Viewer"), rolesOf(apiCalls.get(1)));
        assertEquals("admin", signIns.get(0).path("username").stringValue());
        assertEquals(made.path("username"), signIns.get(1).path("username"));
        assertEquals(made.path("password"), signIns.get(1).path("password"));
        assertNotEquals("s3cret", made.path("password").stringValue());
    }

    @Test
    void aLaterCallTakesTheDefaultRolesTheyAreNoLongerAllowedAndKeepsTheirCustomOnes() throws Exception {
        api = usersApi(200, "[{\"name\":\"Admin\"},{\"name\":\"Viewer\"},{\"name\":\"sales\"}]", 200);
        startProxy("3.3.1", LONG);

        proxy.callRestApi(request("GET", "/dags", null, null), ANA);

        assertEquals("PATCH " + ANAS_PATH + "?update_mask=roles,password", apiCalls.get(1).request());
        assertEquals(List.of("Op", "Viewer", "sales"), rolesOf(apiCalls.get(1)));
    }

    @Test
    void firstCallsAtOnceMakeOneAirflowUser() throws Exception {
        AtomicBoolean made = new AtomicBoolean();
        api = req -> {
            if (!req.path().contains("/users")) {
                req.response().end("{}");
            } else if ("GET".equals(req.method().name())) {
                int status = made.get() ? 200 : 404;
                // Late enough for a call that does not wait its turn to look before the user is there.
                vertx.setTimer(50, ignored -> req.response().setStatusCode(status).end("{\"roles\":[]}"));
            } else {
                made.set(true);
                req.response().end("{}");
            }
        };
        startProxy("3.3.1", LONG);

        List<CompletableFuture<Integer>> calls = IntStream.range(0, 4).mapToObj(i ->
                CompletableFuture.supplyAsync(() -> {
                    try {
                        return proxy.callRestApi(request("GET", "/dags", null, null), ANA).statusCode();
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                }, Thread::startVirtualThread)).toList();

        for (CompletableFuture<Integer> call : calls) {
            assertEquals(200, call.get(30, TimeUnit.SECONDS));
        }
        assertEquals(1, apiCalls.stream().filter(call -> call.request().startsWith("POST ")).count());
        assertEquals(3, apiCalls.stream().filter(call -> call.request().startsWith("PATCH ")).count());
    }

    /** One user's sign-in that Airflow is slow to answer keeps no other user waiting. */
    @Test
    void anotherUsersCallDoesNotWaitForTheirs() throws Exception {
        CompletableFuture<HttpServerRequest> held = new CompletableFuture<>();
        Consumer<HttpServerRequest> users = usersApi(200, "[]", 200);
        api = req -> {
            if (req.path().contains("ana") && "GET".equals(req.method().name())) {
                held.complete(req);
            } else {
                users.accept(req);
            }
        };
        startProxy("3.3.1", LONG);
        CompletableFuture<Integer> anas = new CompletableFuture<>();
        Thread.startVirtualThread(() -> {
            try {
                anas.complete(proxy.callRestApi(request("GET", "/dags", null, null), ANA).statusCode());
            } catch (IOException e) {
                anas.completeExceptionally(e);
            }
        });
        HttpServerRequest anasLookup = held.get(30, TimeUnit.SECONDS);

        AirflowUser bob = new AirflowUser("user/bob", ANA.roles(), ANA.defaultRoles());
        assertEquals(200, proxy.callRestApi(request("GET", "/dags", null, null), bob).statusCode());
        assertFalse(anas.isDone());

        users.accept(anasLookup);
        assertEquals(200, anas.get(30, TimeUnit.SECONDS));
    }

    @Test
    void anIdentityTooLongForAirflowHasAShorterUsernameOfItsOwn() {
        List<String> all = ANA.defaultRoles();
        String path = "user/" + "p".repeat(511) + "/";

        String ana = new AirflowUser(path + "ana", all, all).username();

        assertTrue(ana.endsWith(":ana") && ana.length() < 100, ana);
        assertEquals(ana, new AirflowUser(path + "ana", all, all).username());
        assertNotEquals(ana, new AirflowUser(path.replace("pp/", "pq/") + "ana", all, all).username());
    }

    /** Root is the admin once IAM lets them have every role, and has the roles left when an SCP takes one. */
    @Test
    void rootIsTheAdminUnlessARoleIsKeptFromThem() {
        List<String> all = ANA.defaultRoles();

        assertTrue(AirflowUser.of("root", new AuthorizedValues(all, all)).isAdmin());
        assertEquals("root", AirflowUser.of("root", new AuthorizedValues(List.of("Viewer"), all)).username());
        assertEquals("user:ana", AirflowUser.of("user/ana", new AuthorizedValues(all, all)).username());
    }

    @Test
    void airflow2KeepsItsUsersUnderItsRestApi() throws Exception {
        api = usersApi(404, "[]", 201);
        startProxy("2.11.2", LONG);

        proxy.callRestApi(request("GET", "/dags", null, null), ANA);

        assertEquals(List.of("GET /api/v1/users/assumed-role%3ADev%3Aana%40example.com", "POST /api/v1/users",
                "GET /api/v1/dags"), apiCalls.stream().map(ApiCall::request).toList());
        assertEquals("session=signed-in", apiCalls.get(1).cookie());
    }

    @Test
    void airflow30sUsersApiTakesTheAdminsPasswordInsteadOfAToken() throws Exception {
        Consumer<HttpServerRequest> users = usersApi(404, "[]", 200);
        api = req -> {
            if (req.path().contains("/users") && !req.getHeader("Authorization").startsWith("Basic ")) {
                req.response().setStatusCode(401).end("{}");
            } else {
                users.accept(req);
            }
        };
        startProxy("3.0.6", LONG);

        proxy.callRestApi(request("GET", "/dags", null, null), ANA);

        assertEquals(List.of("Bearer a.jwt.token", "Basic YWRtaW46czNjcmV0", "Basic YWRtaW46czNjcmV0",
                "Bearer a.jwt.token"), apiCalls.stream().map(ApiCall::authorization).toList());
    }

    /** A user whose roles could not be read is left as it is: writing them would drop the custom ones. */
    @Test
    void aCallFailsWhenAirflowDoesNotAnswerWhichRolesTheUserHas() throws Exception {
        api = usersApi(500, "[]", 200);
        startProxy("3.3.1", LONG);

        assertThrows(IOException.class, () -> proxy.callRestApi(request("GET", "/dags", null, null), ANA));
        assertEquals(List.of("GET " + ANAS_PATH), apiCalls.stream().map(ApiCall::request).toList());
    }

    @Test
    void anAirflowErrorIsReturnedWithItsStatusAndBody() throws Exception {
        startProxy("3.3.1", LONG);
        api = req -> req.response().setStatusCode(404).end("{\"detail\":\"no such DAG\"}");

        assertEquals(new AirflowRestResponse(404, json("{\"detail\":\"no such DAG\"}")),
                proxy.callRestApi(request("GET", "/dags/x", null, null), AirflowUser.ADMIN));
    }

    @Test
    void anEmptyAnswerHasNoBodyAndATextOneIsAString() throws Exception {
        startProxy("3.3.1", LONG);
        api = req -> req.response().setStatusCode(204).end();
        AirflowRestResponse empty = proxy.callRestApi(request("DELETE", "/variables/k", null, null), AirflowUser.ADMIN);
        api = req -> req.response().end("plain text");
        AirflowRestResponse text = proxy.callRestApi(request("GET", "/dagSources/x", null, null), AirflowUser.ADMIN);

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
                () -> proxy.callRestApi(request("GET", "/dags", null, null), AirflowUser.ADMIN));

        assertTrue(error.getMessage().contains("did not answer within"), error.getMessage());
        closed.get(10, TimeUnit.SECONDS);
    }

    @ParameterizedTest
    @ValueSource(strings = {"3.3.1", "2.11.2"})
    void aCallThatRunsOutOfTimeSigningInEndsTheSignInAndNeverReachesTheApi(String airflowVersion) throws Exception {
        startProxy(airflowVersion, SHORT);
        CompletableFuture<Void> closed = new CompletableFuture<>();
        signIn = req -> req.connection().closeHandler(closed::complete);

        assertThrows(IOException.class,
                () -> proxy.callRestApi(request("POST", "/dags/late/dagRuns", null, "{}"), AirflowUser.ADMIN));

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
                proxy.callRestApi(request("POST", "/dags/late/dagRuns", null, "{}"), AirflowUser.ADMIN);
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
                () -> proxy.callRestApi(request("GET", "/dags", null, null), AirflowUser.ADMIN));

        assertTrue(error.getMessage().contains("exceeds 6 MB"), error.getMessage());
    }

    @Test
    void aRefusedSignInFails() throws Exception {
        startProxy("3.3.1", LONG);
        signIn = req -> req.response().setStatusCode(401).end("{}");

        IOException error = assertThrows(IOException.class,
                () -> proxy.callRestApi(request("GET", "/dags", null, null), AirflowUser.ADMIN));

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
