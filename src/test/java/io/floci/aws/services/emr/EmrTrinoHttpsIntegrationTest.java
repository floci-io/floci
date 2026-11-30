package io.floci.aws.services.emr;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.floci.aws.config.SelfSignedTlsProfile;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

import static io.restassured.RestAssured.given;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A password sent to a cluster's Trino through Floci's own HTTPS listener, as a client with Floci's TLS on sends it to
 * the cluster's host: Floci takes the request over TLS, and its route to the cluster's Trino passes the password on
 * with {@code X-Forwarded-Proto: https}, the one scheme Trino takes a password over. Trino here is a stand-in that
 * answers as Trino 446 does with {@code PASSWORD} authentication (measured): {@code 403} to plain HTTP, {@code 401}
 * to a wrong password or none, a query's first page to the right one. {@link EmrTrinoNightlyIntegrationTest} shows
 * the real Trino of a cluster answering so to that header; here no Docker is needed, as the cluster is a mock.
 */
@QuarkusTest
@TestProfile(SelfSignedTlsProfile.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EmrTrinoHttpsIntegrationTest {

    private static final String CLUSTER = "j-2AXXXXXXGAPLF";
    private static final String RIGHT = "Basic " + Base64.getEncoder().encodeToString("alice:secret1".getBytes(UTF_8));
    private static final String WRONG = "Basic " + Base64.getEncoder().encodeToString("alice:secret2".getBytes(UTF_8));

    @ConfigProperty(name = "quarkus.http.test-ssl-port", defaultValue = "0")
    int sslPort;

    @ConfigProperty(name = "quarkus.http.test-port", defaultValue = "0")
    int httpPort;

    private HttpServer trino;
    // The scheme each request reached the stand-in with, as X-Forwarded-Proto named it.
    private final List<String> schemes = new CopyOnWriteArrayList<>();

    @BeforeAll
    void startTrino() throws IOException {
        trino = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        trino.createContext("/v1/statement", this::answer);
        trino.start();
    }

    @AfterAll
    void stopTrino() {
        if (trino != null) {
            trino.stop(0);
        }
    }

    // The cluster's Trino running, at the stand-in, as EmrService finds a cluster's once it answers.
    @BeforeEach
    void runningCluster() {
        EmrService clusters = mock(EmrService.class);
        when(clusters.queryEngineCluster(CLUSTER)).thenReturn(Optional.of(new EmrService.QueryEngineCluster(
                "000000000000", "us-east-1", CLUSTER, EmrClusterLifecycle.WAITING, EmrTrino.ENGINE, EmrTrino.PORT)));
        when(clusters.queryEngineInterface(CLUSTER, EmrTrino.PORT)).thenReturn(Optional.of(
                new ContainerLifecycleManager.EndpointInfo("127.0.0.1", trino.getAddress().getPort())));
        QuarkusMock.installMockForType(clusters, EmrService.class);
        schemes.clear();
    }

    @Test
    void overFlocisHttpsTrinoChecksThePasswordAndAnswersAsItDoes() {
        Response right = overHttps(RIGHT);
        Response wrong = overHttps(WRONG);

        assertEquals(200, right.statusCode(), right.asString());
        assertEquals("{\"id\":\"20261129_000000_00000_floci\"}", right.asString());
        assertEquals(401, wrong.statusCode(), wrong.asString());
        // Trino's challenge, back to the client as Trino sent it.
        assertEquals("Basic realm=\"Trino\"", wrong.header("WWW-Authenticate"));
        assertEquals(List.of("https", "https"), schemes);
    }

    @Test
    void overPlainHttpTrinoRefusesThePasswordWhateverSchemeTheClientClaims() {
        Response plain = given().baseUri("http://localhost:" + httpPort).header("Host", host(httpPort))
                .header("Authorization", RIGHT).header("X-Forwarded-Proto", "https").body("SELECT 1")
                .post("/v1/statement");

        // Floci names the scheme the client used, not the one it claims.
        assertEquals(403, plain.statusCode(), plain.asString());
        assertEquals(List.of("http"), schemes);
    }

    // A statement posted to the cluster's host over Floci's HTTPS, with authorization.
    private Response overHttps(String authorization) {
        return given().relaxedHTTPSValidation().baseUri("https://localhost:" + sslPort).header("Host", host(sslPort))
                .header("Authorization", authorization).body("SELECT 1").post("/v1/statement");
    }

    // The cluster's host under Floci's, on the port the request goes to.
    private static String host(int port) {
        return CLUSTER.toLowerCase(Locale.ROOT) + "." + EmrTrino.HOST_LABEL + ".localhost:" + port;
    }

    // Trino 446 with PASSWORD authentication, as measured: plain HTTP refused whatever the password, a wrong
    // password or none challenged, the right one given the query's first page.
    private void answer(HttpExchange exchange) throws IOException {
        String scheme = exchange.getRequestHeaders().getFirst("X-Forwarded-Proto");
        schemes.add(String.valueOf(scheme));
        exchange.getRequestBody().readAllBytes();
        if (!"https".equals(scheme)) {
            respond(exchange, 403, "Authentication over HTTP is not enabled");
        } else if (!RIGHT.equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
            exchange.getResponseHeaders().add("WWW-Authenticate", "Basic realm=\"Trino\"");
            respond(exchange, 401, "Access Denied: Invalid credentials");
        } else {
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            respond(exchange, 200, "{\"id\":\"20261129_000000_00000_floci\"}");
        }
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
