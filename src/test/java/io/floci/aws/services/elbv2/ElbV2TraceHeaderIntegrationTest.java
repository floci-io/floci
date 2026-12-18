package io.floci.aws.services.elbv2;

import io.floci.aws.testing.RdsMockProfile;
import io.floci.aws.testutil.FreePorts;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.WebSocket;
import io.vertx.core.http.WebSocketClient;
import io.vertx.core.http.WebSocketConnectOptions;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static io.floci.aws.testing.AlbFixtures.createListener;
import static io.floci.aws.testing.AlbFixtures.createLoadBalancer;
import static io.floci.aws.testing.AlbFixtures.createTargetGroup;
import static io.floci.aws.testing.AlbFixtures.deleteListener;
import static io.floci.aws.testing.AlbFixtures.deleteLoadBalancer;
import static io.floci.aws.testing.AlbFixtures.deleteTargetGroup;
import static io.floci.aws.testing.AlbFixtures.registerTarget;
import static io.floci.aws.testing.AlbFixtures.withHealthCheck;
import static io.floci.aws.testing.TestPatterns.XRAY_TRACE_ID_PATTERN;
import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.matchesPattern;

/** What a target receives through a real listener socket, against the ALB request tracing guide. */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class ElbV2TraceHeaderIntegrationTest {

    private static final String ROOT = "Root=1-67891233-abcdef012345678912345678";

    @Inject
    Vertx vertx;

    private final CompletableFuture<String> handshake = new CompletableFuture<>();
    private HttpServer backend;
    private int listenerPort;
    private String loadBalancerArn;
    private String targetGroupArn;
    private String listenerArn;

    @BeforeEach
    void startBackend() throws Exception {
        backend = vertx.createHttpServer()
                .requestHandler(withHealthCheck(request -> {
                    String trace = String.valueOf(request.getHeader(ElbV2TraceHeader.NAME));
                    if ("websocket".equalsIgnoreCase(request.getHeader("Upgrade"))) {
                        handshake.complete(trace);
                        request.toWebSocket();
                        return;
                    }
                    request.response().end(trace);
                }))
                .listen(0, "127.0.0.1")
                .toCompletionStage()
                .toCompletableFuture()
                .get(2, TimeUnit.SECONDS);
        listenerPort = FreePorts.anyInterfacePort();
        loadBalancerArn = createLoadBalancer("trace-header-lb");
        targetGroupArn = createTargetGroup("trace-header-tg", "ip", backend.actualPort());
        registerTarget(targetGroupArn, "127.0.0.1", backend.actualPort());
        listenerArn = createListener(loadBalancerArn, targetGroupArn, listenerPort);
        await().atMost(Duration.ofSeconds(3)).untilAsserted(() -> given()
                .baseUri("http://127.0.0.1").port(listenerPort)
                .get("/").then().statusCode(200));
    }

    @AfterEach
    void stopBackend() throws Exception {
        deleteListener(listenerArn);
        deleteTargetGroup(targetGroupArn);
        deleteLoadBalancer(loadBalancerArn);
        backend.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
    }

    @Test
    void targetReceivesAGeneratedRootField() {
        String seen = given().baseUri("http://127.0.0.1").port(listenerPort).get("/").asString();

        assertThat(seen, matchesPattern("Root=" + XRAY_TRACE_ID_PATTERN));
    }

    @Test
    void targetReceivesASelfFieldForACallersRoot() {
        String seen = given().baseUri("http://127.0.0.1").port(listenerPort)
                .header(ElbV2TraceHeader.NAME, ROOT + ";CalledFrom=app")
                .get("/").asString();

        assertThat(seen, matchesPattern("Self=" + XRAY_TRACE_ID_PATTERN + ";" + ROOT + ";CalledFrom=app"));
    }

    @Test
    void webSocketHandshakeCarriesTheHeader() throws Exception {
        WebSocketClient client = vertx.createWebSocketClient();
        try {
            WebSocket socket = client.connect(new WebSocketConnectOptions()
                            .setHost("127.0.0.1")
                            .setPort(listenerPort)
                            .setURI("/socket"))
                    .toCompletionStage()
                    .toCompletableFuture()
                    .get(5, TimeUnit.SECONDS);
            String seen = handshake.get(5, TimeUnit.SECONDS);
            socket.close();

            assertThat(seen, matchesPattern("Root=" + XRAY_TRACE_ID_PATTERN));
        } finally {
            client.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        }
    }
}
