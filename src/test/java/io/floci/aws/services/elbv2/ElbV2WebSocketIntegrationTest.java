package io.floci.aws.services.elbv2;

import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.testing.RdsMockProfile;
import io.floci.aws.testutil.LogCapture;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.junit.mockito.InjectSpy;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.UpgradeRejectedException;
import io.vertx.core.http.WebSocket;
import io.vertx.core.http.WebSocketClient;
import io.vertx.core.http.WebSocketConnectOptions;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;

import static io.floci.aws.testing.AlbFixtures.createListener;
import static io.floci.aws.testing.AlbFixtures.createLoadBalancer;
import static io.floci.aws.testing.AlbFixtures.createTargetGroup;
import static io.floci.aws.testing.AlbFixtures.deleteListener;
import static io.floci.aws.testing.AlbFixtures.deleteLoadBalancer;
import static io.floci.aws.testing.AlbFixtures.deleteTargetGroup;
import static io.floci.aws.testing.AlbFixtures.exchange;
import static io.floci.aws.testing.AlbFixtures.forwardDefaultActionTo;
import static io.floci.aws.testing.AlbFixtures.registerTarget;
import static io.floci.aws.testing.AlbFixtures.withHealthCheck;
import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.anyOf;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;

@QuarkusTest
@TestProfile(RdsMockProfile.class)
class ElbV2WebSocketIntegrationTest {

    private static final String AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260927/us-east-1/elasticloadbalancing/aws4_request";
    private static final int LISTENER_PORT = 7795;
    private static final String INSTANCE_ID = "i-0websocket0000001";

    @Inject
    Vertx vertx;

    @InjectSpy
    Ec2Service ec2Service;

    private HttpServer backend;
    private WebSocketClient client;
    private String loadBalancerArn;
    private String targetGroupArn;
    private String listenerArn;

    @BeforeEach
    void startBackend() throws Exception {
        backend = vertx.createHttpServer()
                .requestHandler(withHealthCheck(request -> {
                    if (!"websocket".equalsIgnoreCase(request.getHeader("Upgrade"))) {
                        request.response().setStatusCode(400).end("not an upgrade");
                    } else if (request.path().startsWith("/broken/")) {
                        request.response().setChunked(true).setStatusCode(503).write("partial")
                                .onSuccess(ignored -> request.connection().close());
                    } else if (!request.path().startsWith("/socket.io/")) {
                        request.response().headers()
                                .add("Set-Cookie", "a=1; Path=/")
                                .add("Set-Cookie", "b=2; Path=/")
                                .add("Set-Cookie", "c=3; Path=/")
                                .add("X-Multi", "one")
                                .add("X-Multi", "two")
                                .add("Keep-Alive", "timeout=5");
                        request.response().setStatusCode(404).end("upgrade refused");
                    } else {
                        String query = request.query();
                        request.toWebSocket().onSuccess(socket -> socket.textMessageHandler(
                                text -> socket.writeTextMessage(query + ":" + text)));
                    }
                }))
                .listen(0, "127.0.0.1")
                .toCompletionStage()
                .toCompletableFuture()
                .get(2, TimeUnit.SECONDS);
        client = vertx.createWebSocketClient();
        loadBalancerArn = createLoadBalancer("websocket-lb");
        targetGroupArn = createTargetGroup("websocket-tg", "ip", backend.actualPort());
        registerTarget(targetGroupArn, "127.0.0.1", backend.actualPort());
        listenerArn = createListener(loadBalancerArn, targetGroupArn, LISTENER_PORT);
        await().atMost(Duration.ofSeconds(3)).untilAsserted(() -> given()
                .baseUri("http://127.0.0.1")
                .port(LISTENER_PORT)
            .when()
                .get("/")
            .then()
                .statusCode(400));
    }

    @AfterEach
    void stopBackend() throws Exception {
        deleteListener(listenerArn);
        deleteTargetGroup(targetGroupArn);
        deleteLoadBalancer(loadBalancerArn);
        client.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        backend.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
    }

    @Test
    void tunnelsWebSocketUpgradeToIpTarget() throws Exception {
        WebSocket socket = connect("/socket.io/?EIO=4&transport=websocket");
        try {
            assertEquals("EIO=4&transport=websocket:hello", exchange(socket, "hello"));
            assertEquals("EIO=4&transport=websocket:again", exchange(socket, "again"));
        } finally {
            socket.close();
        }
    }

    @Test
    void tunnelsWebSocketUpgradeToInstanceTarget() throws Exception {
        Instance instance = new Instance();
        instance.setInstanceId(INSTANCE_ID);
        instance.setContainerBridgeIp("127.0.0.1");
        doReturn(instance).when(ec2Service).findInstanceById(anyString(), eq(INSTANCE_ID));
        String instanceTargetGroupArn = createTargetGroup("websocket-instance-tg", "instance", backend.actualPort());
        try {
            registerTarget(instanceTargetGroupArn, INSTANCE_ID, backend.actualPort());
            forwardDefaultActionTo(listenerArn, instanceTargetGroupArn);

            WebSocket socket = connect("/socket.io/?transport=websocket");
            try {
                assertEquals("transport=websocket:hello", exchange(socket, "hello"));
            } finally {
                socket.close();
            }
        } finally {
            deleteListener(listenerArn);
            listenerArn = null;
            deleteTargetGroup(instanceTargetGroupArn);
        }
    }

    @Test
    void relaysTargetRejectionOfUpgrade() {
        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> connect("/elsewhere/?transport=websocket"));

        UpgradeRejectedException rejected = assertInstanceOf(UpgradeRejectedException.class, failure.getCause());
        assertEquals(404, rejected.getStatus());
        assertEquals(List.of("a=1; Path=/", "b=2; Path=/", "c=3; Path=/"),
                rejected.getHeaders().getAll("Set-Cookie"));
        assertEquals(List.of("one", "two"), rejected.getHeaders().getAll("X-Multi"));
        assertEquals(List.of(), rejected.getHeaders().getAll("Keep-Alive"));
        assertEquals("upgrade refused", rejected.getBody().toString());
    }

    @Test
    void repeatedRefusalsDoNotExhaustTargetConnections() throws Exception {
        // Exceed the data plane's 100-connection pool before opening a working tunnel.
        for (int attempt = 0; attempt < 110; attempt++) {
            ExecutionException failure = assertThrows(ExecutionException.class,
                    () -> connect("/elsewhere/?transport=websocket"),
                    "Refusal " + attempt + " must complete without waiting for a pool connection");
            UpgradeRejectedException rejected = assertInstanceOf(UpgradeRejectedException.class, failure.getCause());
            assertEquals(404, rejected.getStatus());
            assertEquals("upgrade refused", rejected.getBody().toString());
        }

        WebSocket socket = connect("/socket.io/?transport=websocket");
        try {
            assertEquals("transport=websocket:hello", exchange(socket, "hello"));
        } finally {
            socket.close();
        }
    }

    @Test
    void failedRefusalRelayLogsItsCauseAndAllowsAnotherUpgrade() throws Exception {
        LogCapture.awaitRecord(ElbV2DataPlane.class, Duration.ofSeconds(3),
                record -> record.getLevel().intValue() >= Level.WARNING.intValue()
                        && record.getThrown() != null
                        && record.getMessage().contains("Failed relaying refused WebSocket upgrade"),
                () -> assertThrows(ExecutionException.class, () -> connect("/broken/?transport=websocket")));

        WebSocket socket = connect("/socket.io/?transport=websocket");
        try {
            assertEquals("transport=websocket:hello", exchange(socket, "hello"));
        } finally {
            socket.close();
        }
    }

    @Test
    void plainRequestStillReachesTargetWithoutUpgrade() {
        given()
                .baseUri("http://127.0.0.1")
                .port(LISTENER_PORT)
            .when()
                .get("/socket.io/?transport=polling")
            .then()
                .statusCode(400)
                .body(equalTo("not an upgrade"));
    }

    @Test
    void closesTunnelAfterLoadBalancerIdleTimeout() throws Exception {
        setIdleTimeout(loadBalancerArn, 1);
        WebSocket socket = connect("/socket.io/?transport=websocket");
        CompletableFuture<Void> closed = new CompletableFuture<>();
        socket.closeHandler(ignored -> closed.complete(null));

        assertEquals("transport=websocket:ping", exchange(socket, "ping"));

        closed.get(5, TimeUnit.SECONDS);
    }

    @Test
    void rejectsUpgradeToLambdaTargetWith400() throws Exception {
        String functionArn = createFunction("alb-websocket-fn");
        String lambdaTargetGroupArn = null;
        try {
            lambdaTargetGroupArn = createLambdaTargetGroup(functionArn);
            forwardDefaultActionTo(listenerArn, lambdaTargetGroupArn);

            ExecutionException failure = assertThrows(ExecutionException.class,
                    () -> connect("/socket.io/?transport=websocket"));

            UpgradeRejectedException rejected = assertInstanceOf(UpgradeRejectedException.class, failure.getCause());
            assertEquals(400, rejected.getStatus());
        } finally {
            deleteListener(listenerArn);
            listenerArn = null;
            deleteTargetGroup(lambdaTargetGroupArn);
            given().when().delete("/2015-03-31/functions/alb-websocket-fn").then()
                    .statusCode(anyOf(equalTo(200), equalTo(204)));
        }
    }

    private static String createFunction(String name) {
        return given()
                .contentType("application/json")
                .body("""
                        {
                            "FunctionName": "%s",
                            "Runtime": "nodejs20.x",
                            "Role": "arn:aws:iam::000000000000:role/lambda-role",
                            "Handler": "index.handler"
                        }
                        """.formatted(name))
            .when()
                .post("/2015-03-31/functions")
            .then()
                .statusCode(201)
                .extract()
                .path("FunctionArn");
    }

    private static String createLambdaTargetGroup(String functionArn) {
        String targetGroupArn = given()
                .formParam("Action", "CreateTargetGroup")
                .formParam("Name", "websocket-lambda-tg")
                .formParam("TargetType", "lambda")
                .header("Authorization", AUTH)
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .extract()
                .path("CreateTargetGroupResponse.CreateTargetGroupResult.TargetGroups.member.TargetGroupArn");
        given()
                .formParam("Action", "RegisterTargets")
                .formParam("TargetGroupArn", targetGroupArn)
                .formParam("Targets.member.1.Id", functionArn)
                .header("Authorization", AUTH)
            .when()
                .post("/")
            .then()
                .statusCode(200);
        return targetGroupArn;
    }

    private WebSocket connect(String uri) throws Exception {
        return client.connect(new WebSocketConnectOptions()
                        .setHost("127.0.0.1")
                        .setPort(LISTENER_PORT)
                        .setURI(uri))
                .toCompletionStage()
                .toCompletableFuture()
                .get(5, TimeUnit.SECONDS);
    }

    private static void setIdleTimeout(String loadBalancerArn, int seconds) {
        given()
                .formParam("Action", "ModifyLoadBalancerAttributes")
                .formParam("LoadBalancerArn", loadBalancerArn)
                .formParam("Attributes.member.1.Key", "idle_timeout.timeout_seconds")
                .formParam("Attributes.member.1.Value", String.valueOf(seconds))
                .header("Authorization", AUTH)
            .when()
                .post("/")
            .then()
                .statusCode(200);
    }

}
