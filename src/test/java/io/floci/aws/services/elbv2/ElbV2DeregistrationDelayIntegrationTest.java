package io.floci.aws.services.elbv2;

import io.floci.aws.services.elbv2.model.TargetGroup;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RdsMockProfile;
import io.floci.aws.testutil.FreePorts;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.WebSocket;
import io.vertx.core.http.WebSocketClient;
import io.vertx.core.http.WebSocketConnectOptions;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TargetHealthDescription;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TargetHealthReasonEnum;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TargetHealthStateEnum;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static io.floci.aws.services.elbv2.ElbV2ServiceTest.target;
import static io.floci.aws.testing.AlbFixtures.awaitListenerSocket;
import static io.floci.aws.testing.AlbFixtures.createListener;
import static io.floci.aws.testing.AlbFixtures.createLoadBalancer;
import static io.floci.aws.testing.AlbFixtures.createTargetGroup;
import static io.floci.aws.testing.AlbFixtures.deleteListener;
import static io.floci.aws.testing.AlbFixtures.deleteLoadBalancer;
import static io.floci.aws.testing.AlbFixtures.deleteTargetGroup;
import static io.floci.aws.testing.AlbFixtures.deregisterTarget;
import static io.floci.aws.testing.AlbFixtures.exchange;
import static io.floci.aws.testing.AlbFixtures.registerTarget;
import static io.floci.aws.testing.AlbFixtures.setDeregistrationDelay;
import static io.floci.aws.testing.AlbFixtures.withHealthCheck;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A target deregistered from an Application Load Balancer's target group drains for the group's
 * {@code deregistration_delay.timeout_seconds}: it gets no new requests while what is open to it runs on, and when
 * the delay runs out what is still open is cut and the target leaves the group.
 */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class ElbV2DeregistrationDelayIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final Duration DELAY = Duration.ofSeconds(3);

    @Inject
    Vertx vertx;

    @Inject
    ElbV2TargetDrains drains;

    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    private ElasticLoadBalancingV2Client elb;
    private WebSocketClient webSockets;
    private Backend first;
    private Backend second;
    private int listenerPort;
    private String loadBalancerArn;
    private String targetGroupArn;
    private String listenerArn;

    /** A target that records each request it gets and answers by its path, with its name in every answer. */
    private record Backend(String name, HttpServer server, List<String> paths) {

        int port() {
            return server.actualPort();
        }
    }

    @BeforeEach
    void startLoadBalancer() throws Exception {
        elb = AwsTestClients.create(ElasticLoadBalancingV2Client.builder(), ACCOUNT, Region.US_EAST_1);
        webSockets = vertx.createWebSocketClient();
        first = backend("first");
        second = backend("second");
        listenerPort = FreePorts.anyInterfacePort();
        loadBalancerArn = createLoadBalancer("drain-lb");
        targetGroupArn = createTargetGroup("drain-tg", "ip", first.port());
        registerTarget(targetGroupArn, "127.0.0.1", first.port());
        listenerArn = createListener(loadBalancerArn, targetGroupArn, listenerPort);
        awaitListenerSocket(listenerPort);
    }

    @AfterEach
    void stopLoadBalancer() throws Exception {
        try {
            deleteListener(listenerArn);
            deleteTargetGroup(targetGroupArn);
            deleteLoadBalancer(loadBalancerArn);
        } finally {
            elb.close();
            http.close();
            join(webSockets.close());
            for (Backend backend : List.of(first, second)) {
                join(backend.server().close());
            }
        }
    }

    @Test
    void aDeregisteredTargetDrainsWithoutNewRequestsThenLeaves() throws Exception {
        registerTarget(targetGroupArn, "127.0.0.1", second.port());
        setDeregistrationDelay(targetGroupArn, DELAY.toSeconds());
        assertEquals("first", get("/").body());

        deregisterFirst();

        assertEquals(Set.of(first.port(), second.port()), Set.copyOf(healthPorts()));
        TargetHealthDescription draining = health().stream()
                .filter(description -> description.target().port() == first.port()).findFirst().orElseThrow();
        assertEquals(TargetHealthStateEnum.DRAINING, draining.targetHealth().state());
        assertEquals(TargetHealthReasonEnum.TARGET_DEREGISTRATION_IN_PROGRESS, draining.targetHealth().reason());
        assertEquals("Target deregistration is in progress", draining.targetHealth().description());
        for (int i = 0; i < 4; i++) {
            assertEquals("second", get("/").body());
        }
        assertEquals(List.of("/"), first.paths());
        await().atMost(DELAY.multipliedBy(3)).untilAsserted(() -> assertEquals(List.of(second.port()), healthPorts()));
        TargetHealthDescription left = elb.describeTargetHealth(request -> request.targetGroupArn(targetGroupArn)
                .targets(target -> target.id("127.0.0.1").port(first.port()))).targetHealthDescriptions().getFirst();
        assertEquals(TargetHealthStateEnum.UNUSED, left.targetHealth().state());
        assertEquals(TargetHealthReasonEnum.TARGET_NOT_REGISTERED, left.targetHealth().reason());
    }

    @Test
    void whatIsOpenToADrainingTargetRunsOnUntilTheDelayEndsAndIsCutThen() throws Exception {
        setDeregistrationDelay(targetGroupArn, DELAY.toSeconds());
        CompletableFuture<HttpResponse<String>> slow = http.sendAsync(request("/slow"),
                HttpResponse.BodyHandlers.ofString());
        CompletableFuture<HttpResponse<String>> unanswered = http.sendAsync(request("/unanswered"),
                HttpResponse.BodyHandlers.ofString());
        InputStream stream = openStream();
        WebSocket socket = webSocket();
        CompletableFuture<Void> socketClosed = new CompletableFuture<>();
        socket.closeHandler(ignored -> socketClosed.complete(null));
        await().atMost(Duration.ofSeconds(3)).until(() -> first.paths().containsAll(List.of("/slow", "/unanswered")));
        List<String> requested = List.copyOf(first.paths());
        long deregisteredAt = System.nanoTime();

        deregisterFirst();

        assertEquals(503, get("/").statusCode());
        assertEquals("first", slow.get(5, TimeUnit.SECONDS).body());
        assertEquals("first:draining", exchange(socket, "draining"));
        assertFalse(unanswered.isDone());
        assertFalse(socketClosed.isDone());
        assertCut(stream);
        assertTrue(Duration.ofNanos(System.nanoTime() - deregisteredAt).compareTo(DELAY) >= 0);
        assertEquals(502, unanswered.get(5, TimeUnit.SECONDS).statusCode());
        socketClosed.get(5, TimeUnit.SECONDS);
        assertEquals(requested, first.paths());
        assertTrue(health().isEmpty());
        await().atMost(Duration.ofSeconds(3)).until(() -> drains.openTo(targetGroupArn,
                target("127.0.0.1", first.port()), new TargetGroup()).isEmpty());
    }

    @Test
    void withNoDelayATargetLeavesAtOnceAndWhatIsOpenToItIsCut() throws Exception {
        setDeregistrationDelay(targetGroupArn, 0);
        InputStream stream = openStream();

        deregisterFirst();

        assertTrue(health().isEmpty());
        assertCut(stream);
    }

    private Backend backend(String name) throws Exception {
        List<String> paths = new CopyOnWriteArrayList<>();
        HttpServer server = join(vertx.createHttpServer()
                .requestHandler(withHealthCheck(request -> {
                    paths.add(request.path());
                    switch (request.path()) {
                        case "/socket" -> request.toWebSocket().onSuccess(socket -> socket.textMessageHandler(
                                text -> socket.writeTextMessage(name + ":" + text)));
                        case "/stream" -> request.response().setChunked(true).write(name);
                        case "/slow" -> vertx.setTimer(500, ignored -> request.response().end(name));
                        // The target never answers, so the request is still waiting when the delay runs out.
                        case "/unanswered" -> request.pause();
                        default -> request.response().end(name);
                    }
                }))
                .listen(0, "127.0.0.1"));
        return new Backend(name, server, paths);
    }

    private void deregisterFirst() {
        deregisterTarget(targetGroupArn, "127.0.0.1", first.port());
    }

    private List<TargetHealthDescription> health() {
        return elb.describeTargetHealth(request -> request.targetGroupArn(targetGroupArn)).targetHealthDescriptions();
    }

    private List<Integer> healthPorts() {
        return health().stream().map(description -> description.target().port()).toList();
    }

    private HttpRequest request(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + listenerPort + path))
                .timeout(Duration.ofSeconds(10)).build();
    }

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(request(path), HttpResponse.BodyHandlers.ofString());
    }

    /** A response from the first target that has started and never ends by itself. */
    private InputStream openStream() throws Exception {
        InputStream stream = http.send(request("/stream"), HttpResponse.BodyHandlers.ofInputStream()).body();
        assertEquals("first", new String(stream.readNBytes(5), StandardCharsets.UTF_8));
        return stream;
    }

    private WebSocket webSocket() throws Exception {
        return join(webSockets.connect(new WebSocketConnectOptions().setHost("127.0.0.1").setPort(listenerPort)
                .setURI("/socket")));
    }

    private static <T> T join(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    /** The streamed response never ends by itself, so reading it to its end fails only once the stream is cut. */
    private static void assertCut(InputStream stream) {
        CompletableFuture<byte[]> rest = CompletableFuture.supplyAsync(() -> {
            try {
                return stream.readAllBytes();
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        });
        ExecutionException failure = assertThrows(ExecutionException.class, () -> rest.get(10, TimeUnit.SECONDS));
        assertInstanceOf(IllegalStateException.class, failure.getCause());
    }
}
