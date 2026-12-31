package io.floci.aws.services.elbv2;

import io.floci.aws.services.acm.AcmService;
import io.floci.aws.services.acm.CertificateGenerator;
import io.floci.aws.services.acm.model.KeyAlgorithm;
import io.floci.aws.services.elbv2.model.TargetGroup;
import io.floci.aws.testing.AlbFixtures;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RdsMockProfile;
import io.floci.aws.testutil.FreePorts;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.MultiMap;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.http.HttpVersion;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.http.StreamResetException;
import io.vertx.core.net.HostAndPort;
import io.vertx.core.net.NetServer;
import io.vertx.core.net.PemKeyCertOptions;
import io.vertx.core.net.SocketAddress;
import jakarta.inject.Inject;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.Action;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.ElasticLoadBalancingV2Exception;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** HTTP/2 and gRPC through an Application Load Balancer, from the client's handshake to the target. */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class ElbV2Http2DataPlaneIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String HOST = "api.example.test";
    private static final String CALL = "/greeter.Greeter/SayHello";
    private static final long CANCEL = 0x8;
    private static final long INTERNAL_ERROR = 0x2;

    private final String name = "h2-" + UUID.randomUUID().toString().substring(0, 8);
    private final List<Executable> cleanup = new ArrayList<>();
    private ElasticLoadBalancingV2Client elb;
    private CertificateGenerator.GeneratedCertificate pair;
    private String loadBalancer;
    private String certificateArn;
    private HttpClient client;
    private int port;

    @Inject
    Vertx vertx;

    @Inject
    AcmService acmService;

    @Inject
    ElbV2TargetDrains drains;

    @BeforeEach
    void createLoadBalancer() throws Exception {
        elb = AwsTestClients.create(ElasticLoadBalancingV2Client.builder(), ACCOUNT, Region.US_EAST_1);
        cleanup.add(elb::close);
        pair = new CertificateGenerator().generateSelfSignedCertificate(HOST, List.of(), KeyAlgorithm.RSA_2048);
        certificateArn = acmService.importCertificate(pair.certificatePem(), pair.privateKeyPem(), null, null,
                Map.of(), "us-east-1").getArn();
        cleanup.add(() -> acmService.deleteCertificate(certificateArn, "us-east-1"));
        loadBalancer = AlbFixtures.createLoadBalancer(name);
        cleanup.add(() -> AlbFixtures.deleteLoadBalancer(loadBalancer));
        client = client(HttpVersion.HTTP_2);
        port = FreePorts.anyInterfacePort();
    }

    @AfterEach
    void removeOnlyThisTestsResources() {
        assertAll(cleanup.reversed());
    }

    @ParameterizedTest
    @ValueSource(strings = {"HTTP", "HTTPS"})
    void aUnaryGrpcCallReachesTheTargetAndBringsItsTrailersBack(String targetProtocol) throws Exception {
        BlockingQueue<String> seen = new LinkedBlockingQueue<>();
        forwardTo(targetGroup("GRPC", targetProtocol, target("HTTPS".equals(targetProtocol), request ->
                request.body().onSuccess(body -> {
                    seen.add(String.join(" ", request.version().name(), request.method().name(),
                            request.authority().toString(), request.getHeader("TE"),
                            request.getHeader("Content-Type"), request.getHeader("X-Forwarded-Proto"),
                            request.getHeader("X-Custom")));
                    HttpServerResponse response = request.response().putHeader("Content-Type", "application/grpc");
                    response.write(body);
                    response.putTrailer("grpc-status", "0").putTrailer("grpc-message", "fine").end();
                }))));

        Reply reply = exchange(client, grpc(CALL).putHeader("X-Custom", "kept"), message("hello"));

        assertEquals(200, reply.status());
        assertEquals(HttpVersion.HTTP_2, reply.version());
        assertEquals("application/grpc", reply.headers().get("Content-Type"));
        assertEquals(message("hello"), reply.body());
        assertEquals("0", reply.trailers().get("grpc-status"));
        assertEquals("fine", reply.trailers().get("grpc-message"));
        assertEquals("HTTP_2 POST " + HOST + ":" + port + " trailers application/grpc https kept",
                seen.poll(5, TimeUnit.SECONDS));
    }

    @Test
    void aCallThatFailsAtOnceKeepsItsStatusInTheHeaders() throws Exception {
        forwardTo(targetGroup("GRPC", "HTTP", target(false, request -> request.response()
                .putHeader("Content-Type", "application/grpc").putHeader("grpc-status", "12").end())));

        Reply reply = exchange(client, grpc(CALL), message("hello"));

        assertEquals("12", reply.headers().get("grpc-status"));
        assertTrue(reply.trailers().isEmpty());
        assertEquals(0, reply.body().length());
    }

    @Test
    void bidirectionalStreamingDeliversEachMessageAsItIsSent() throws Exception {
        forwardTo(targetGroup("GRPC", "HTTP", target(false, request -> {
            HttpServerResponse response = request.response().putHeader("Content-Type", "application/grpc");
            response.writeHead();
            request.handler(response::write);
            request.endHandler(ignored -> response.putTrailer("grpc-status", "0").end());
        })));

        HttpClientRequest call = await(client.request(grpc(CALL)));
        await(call.writeHead());
        HttpClientResponse response = await(call.response());
        BlockingQueue<Buffer> received = new LinkedBlockingQueue<>();
        CompletableFuture<Void> ended = new CompletableFuture<>();
        response.handler(received::add);
        response.endHandler(ended::complete);

        call.write(message("one"));
        assertEquals(message("one"), received.poll(5, TimeUnit.SECONDS));
        call.write(message("two"));
        assertEquals(message("two"), received.poll(5, TimeUnit.SECONDS));
        assertFalse(ended.isDone());
        call.end();
        ended.get(5, TimeUnit.SECONDS);
        assertEquals("0", response.getTrailer("grpc-status"));
    }

    @Test
    void aCancelledCallIsCancelledAtTheTarget() throws Exception {
        CompletableFuture<Long> cancelled = new CompletableFuture<>();
        forwardTo(targetGroup("GRPC", "HTTP", target(false, request -> {
            request.response().exceptionHandler(error -> {
                if (error instanceof StreamResetException reset) {
                    cancelled.complete(reset.getCode());
                }
            });
            request.response().putHeader("Content-Type", "application/grpc").writeHead();
        })));

        HttpClientRequest call = await(client.request(grpc(CALL)));
        await(call.writeHead());
        await(call.response());
        call.reset(CANCEL);

        assertEquals(CANCEL, cancelled.get(5, TimeUnit.SECONDS));
    }

    @Test
    void aStreamTheTargetResetsIsA502OrTheEndOfThatStreamAlone() throws Exception {
        forwardTo(targetGroup("HTTP2", "HTTP", target(false, request -> {
            switch (request.path()) {
                case "/early" -> request.response().reset(CANCEL);
                case "/late" -> request.response().write("part")
                        .onComplete(ignored -> request.response().reset(CANCEL));
                default -> request.response().end("ok");
            }
        })));

        assertEquals(502, exchange(client, get("/early"), Buffer.buffer()).status());
        ExecutionException late = assertThrows(ExecutionException.class,
                () -> exchange(client, get("/late"), Buffer.buffer()));
        assertEquals(INTERNAL_ERROR, assertInstanceOf(StreamResetException.class, late.getCause()).getCode());
        assertEquals("ok", exchange(client, get("/fine"), Buffer.buffer()).body().toString());
    }

    @Test
    void aStreamingGetGetsItsHeadersBeforeTheFirstOfItsBody() throws Exception {
        CompletableFuture<HttpServerResponse> streaming = new CompletableFuture<>();
        forwardTo(targetGroup("HTTP2", "HTTP", target(false, request -> {
            if ("/events".equals(request.path())) {
                request.response().putHeader("Content-Type", "text/event-stream").writeHead();
                streaming.complete(request.response());
            } else {
                request.response().end();
            }
        })));

        HttpClientRequest request = await(client.request(get("/events")));
        HttpClientResponse response = await(request.send());
        assertEquals("text/event-stream", response.getHeader("Content-Type"));
        Future<Buffer> body = response.body();
        assertFalse(body.isComplete());

        streaming.get(5, TimeUnit.SECONDS).end("data: one");
        assertEquals("data: one", await(body).toString());
    }

    @Test
    void anOpenHttp2CallIsCutWhenTheTargetsDeregistrationDelayEnds() throws Exception {
        int targetPort = target(false, request -> {
            if ("/open".equals(request.path())) {
                request.response().putHeader("Content-Type", "application/grpc").writeHead();
            } else {
                request.response().end();
            }
        });
        String group = targetGroup("GRPC", "HTTP", targetPort);
        AlbFixtures.setDeregistrationDelay(group, 2);
        forwardTo(group);

        HttpClientRequest call = await(client.request(grpc("/open")));
        HttpClientResponse response = await(call.send(message("hello")));
        assertEquals(200, response.statusCode());
        Future<Buffer> body = response.body();
        assertFalse(body.isComplete());

        AlbFixtures.deregisterTarget(group, "127.0.0.1", targetPort);

        ExecutionException failure = assertThrows(ExecutionException.class, () -> await(body));
        assertEquals(INTERNAL_ERROR, assertInstanceOf(StreamResetException.class, failure.getCause()).getCode());
        Awaitility.await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertTrue(drains.openTo(group, ElbV2ServiceTest.target("127.0.0.1", targetPort),
                        new TargetGroup()).isEmpty()));
    }

    @Test
    void anHttp2RequestForALoadBalancerWithHttp2OffIsMisdirected() throws Exception {
        String otherHost = "other.example.test";
        CertificateGenerator.GeneratedCertificate otherPair = new CertificateGenerator()
                .generateSelfSignedCertificate(otherHost, List.of(), KeyAlgorithm.RSA_2048);
        String otherCertificate = acmService.importCertificate(otherPair.certificatePem(), otherPair.privateKeyPem(),
                null, null, Map.of(), "us-east-1").getArn();
        cleanup.add(() -> acmService.deleteCertificate(otherCertificate, "us-east-1"));
        String other = AlbFixtures.createLoadBalancer(name + "-off");
        cleanup.add(() -> AlbFixtures.deleteLoadBalancer(other));
        elb.modifyLoadBalancerAttributes(r -> r.loadBalancerArn(other)
                .attributes(a -> a.key("routing.http2.enabled").value("false")));
        forwardTo(targetGroup("HTTP1", "HTTP", target(false, request -> request.response().end("on"))));
        String otherListener = elb.createListener(r -> r.loadBalancerArn(other).protocol("HTTPS").port(port)
                .certificates(c -> c.certificateArn(otherCertificate)).defaultActions(fixedResponse("off")))
                .listeners().getFirst().listenerArn();
        cleanup.add(() -> AlbFixtures.deleteListener(otherListener));

        assertEquals(421, statusFor(client, otherHost));
        assertEquals(200, statusFor(client, HOST));
        assertEquals(200, statusFor(client(HttpVersion.HTTP_1_1), otherHost));
    }

    /** The status of a request for {@code authority} on a connection whose handshake named this test's host. */
    private int statusFor(HttpClient client, String authority) throws Exception {
        return await(client.request(get("/"))
                .compose(request -> request.authority(HostAndPort.create(authority, port)).send())
                .compose(response -> response.end().map(ignored -> response.statusCode())));
    }

    @ParameterizedTest
    @CsvSource({
            "HTTP1,HTTP_2,GET,text/plain,200",
            "HTTP1,HTTP_2,POST,application/grpc,464",
            "HTTP2,HTTP_1_1,GET,text/plain,464",
            "HTTP2,HTTP_2,GET,text/plain,200",
            "HTTP2,HTTP_2,POST,application/grpc,200",
            "GRPC,HTTP_1_1,POST,application/grpc,464",
            "GRPC,HTTP_2,GET,text/plain,464",
            "GRPC,HTTP_2,POST,text/plain,200"})
    void aRequestTheTargetGroupCannotTakeIsA464(String protocolVersion, HttpVersion version, String method,
                                                String contentType, int status) throws Exception {
        forwardTo(targetGroup(protocolVersion, "HTTP", target(false, request -> request.response().end())));

        RequestOptions request = request(HttpMethod.valueOf(method), "/").putHeader("Content-Type", contentType);
        assertEquals(status, exchange(client(version), request, Buffer.buffer()).status());
    }

    @Test
    void rulesAndFixedResponsesWorkOverHttp2() throws Exception {
        String listener = forwardTo(targetGroup("GRPC", "HTTP",
                target(false, request -> request.response().end("target"))));
        elb.createRule(r -> r.listenerArn(listener).priority(1)
                .conditions(c -> c.field("path-pattern").values("/fixed.Service/*"))
                .actions(fixedResponse("path")));
        elb.createRule(r -> r.listenerArn(listener).priority(2)
                .conditions(c -> c.field("host-header").values("other.example.test"))
                .actions(fixedResponse("host")));

        assertEquals("path", exchange(client, grpc("/fixed.Service/Call"), message("x")).body().toString());
        assertEquals("host", exchange(client, grpc(CALL)
                .setHost("other.example.test"), message("x")).body().toString());
        assertEquals("target", exchange(client, grpc(CALL), message("x")).body().toString());
    }

    @Test
    void anHttp1TargetGetsAnHttp2RequestAsHttp1() throws Exception {
        BlockingQueue<String> heads = new LinkedBlockingQueue<>();
        NetServer target = await(vertx.createNetServer().connectHandler(socket -> socket.handler(data -> {
            if (data.toString().startsWith("GET /convert")) {
                heads.add(data.toString());
            }
            socket.handler(ignored -> { });
            socket.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nKeep-Alive: timeout=5\r\n"
                    + "Connection: close\r\n\r\nok");
        })).listen(0, "127.0.0.1"));
        cleanup.add(() -> await(target.close()));
        forwardTo(targetGroup("HTTP1", "HTTP", target.actualPort()));

        RequestOptions request = get("/convert?a=1").setHeaders(MultiMap.caseInsensitiveMultiMap()
                .add("cookie", "a=1").add("cookie", "b=2").add("expect", "100-continue"));
        Reply reply = exchange(client, request, Buffer.buffer());

        assertEquals("ok", reply.body().toString());
        assertNull(reply.headers().get("Keep-Alive"));
        String head = heads.poll(5, TimeUnit.SECONDS);
        assertTrue(head.startsWith("GET /convert?a=1 HTTP/1.1\r\n"), head);
        assertTrue(head.contains("\r\ncookie: a=1; b=2\r\n"), head);
        assertTrue(head.contains("\r\nHost: " + HOST + ":" + port + "\r\n"), head);
        assertTrue(head.contains("\r\nX-Forwarded-Proto: https\r\n"), head);
        assertTrue(head.contains("\r\nX-Amzn-Trace-Id: Root="), head);
        assertFalse(head.toLowerCase().contains("expect:"), head);
    }

    @Test
    void anUploadAnHttp2ClientCancelsIsNotCompletedAtAnHttp1Target() throws Exception {
        CompletableFuture<Void> started = new CompletableFuture<>();
        CompletableFuture<String> received = new CompletableFuture<>();
        NetServer target = await(vertx.createNetServer().connectHandler(socket -> {
            Buffer request = Buffer.buffer();
            socket.handler(data -> {
                request.appendBuffer(data);
                if (request.toString().startsWith("POST /upload") && request.toString().contains("part")) {
                    started.complete(null);
                }
            });
            socket.closeHandler(ignored -> {
                if (request.toString().startsWith("POST /upload")) {
                    received.complete(request.toString());
                }
            });
        }).listen(0, "127.0.0.1"));
        cleanup.add(() -> await(target.close()));
        forwardTo(targetGroup("HTTP1", "HTTP", target.actualPort()));

        HttpClientRequest upload = await(client.request(request(HttpMethod.POST, "/upload")));
        upload.write("part");
        started.get(5, TimeUnit.SECONDS);
        upload.reset(CANCEL);

        String request = received.get(5, TimeUnit.SECONDS);
        assertFalse(request.endsWith("0\r\n\r\n"), request);
    }

    @Test
    void turningHttp2OffLeavesNewConnectionsHttp1() throws Exception {
        forwardTo(targetGroup("HTTP1", "HTTP", target(false, request -> request.response().end())));
        assertEquals(HttpVersion.HTTP_2, negotiated());

        elb.modifyLoadBalancerAttributes(r -> r.loadBalancerArn(loadBalancer)
                .attributes(a -> a.key("routing.http2.enabled").value("false")));
        assertEquals(HttpVersion.HTTP_1_1, negotiated());

        elb.modifyLoadBalancerAttributes(r -> r.loadBalancerArn(loadBalancer)
                .attributes(a -> a.key("routing.http2.enabled").value("true")));
        assertEquals(HttpVersion.HTTP_2, negotiated());
    }

    @Test
    void anHttpListenerSpeaksOnlyHttp1() throws Exception {
        String group = targetGroup("HTTP1", "HTTP", target(false, request -> request.response().end()));
        String listener = AlbFixtures.createListener(loadBalancer, group, port);
        cleanup.add(() -> AlbFixtures.deleteListener(listener));
        AlbFixtures.awaitListenerSocket(port);

        String refusal = statusLine("PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n");
        assertTrue(refusal.endsWith(" 505 HTTP Version Not Supported"), refusal);
        assertEquals("HTTP/1.1 200 OK", statusLine("GET / HTTP/1.1\r\nHost: " + HOST
                + "\r\nConnection: Upgrade, HTTP2-Settings\r\nUpgrade: h2c\r\nHTTP2-Settings: AAMAAABk\r\n\r\n"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"GRPC", "HTTP2"})
    void anHttpListenerCannotForwardToAnHttp2Group(String protocolVersion) throws Exception {
        String http1 = targetGroup("HTTP1", "HTTP", port);
        String http2 = targetGroup(protocolVersion, "HTTP", port);
        Action forward = Action.builder().type("forward").targetGroupArn(http2).build();
        String listener = AlbFixtures.createListener(loadBalancer, http1, port);
        cleanup.add(() -> AlbFixtures.deleteListener(listener));

        List<Executable> refused = List.of(
                () -> elb.createListener(r -> r.loadBalancerArn(loadBalancer).protocol("HTTP").port(port + 1)
                        .defaultActions(forward)),
                () -> elb.modifyListener(r -> r.listenerArn(listener).defaultActions(forward)),
                () -> elb.createRule(r -> r.listenerArn(listener).priority(1)
                        .conditions(c -> c.field("path-pattern").values("/*")).actions(forward)));
        for (Executable call : refused) {
            ElasticLoadBalancingV2Exception error = assertThrows(ElasticLoadBalancingV2Exception.class, call);
            assertEquals("InvalidLoadBalancerAction", error.awsErrorDetails().errorCode());
            assertEquals("Listener protocol 'HTTP' is not supported with a target group with the protocol-version '"
                    + protocolVersion + "'", error.awsErrorDetails().errorMessage());
        }
    }

    private HttpVersion negotiated() throws Exception {
        HttpClient fresh = vertx.createHttpClient(new HttpClientOptions().setSsl(true).setTrustAll(true)
                .setVerifyHost(false).setUseAlpn(true).setProtocolVersion(HttpVersion.HTTP_2));
        try {
            return exchange(fresh, get("/"), Buffer.buffer()).version();
        } finally {
            await(fresh.close());
        }
    }

    private String statusLine(String request) throws IOException {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(5000);
            socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
            return new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII))
                    .readLine();
        }
    }

    /** An HTTPS listener on this test's port that forwards to {@code targetGroup}. */
    private String forwardTo(String targetGroup) {
        String listener = elb.createListener(r -> r.loadBalancerArn(loadBalancer).protocol("HTTPS").port(port)
                .certificates(c -> c.certificateArn(certificateArn))
                .defaultActions(a -> a.type("forward").targetGroupArn(targetGroup)))
                .listeners().getFirst().listenerArn();
        cleanup.add(() -> AlbFixtures.deleteListener(listener));
        AlbFixtures.awaitListenerSocket(port);
        return listener;
    }

    private String targetGroup(String protocolVersion, String protocol, int targetPort) {
        String group = elb.createTargetGroup(r -> r.name(name + "-" + cleanup.size()).protocol(protocol)
                .protocolVersion(protocolVersion).port(targetPort).targetType("ip").vpcId("vpc-local"))
                .targetGroups().getFirst().targetGroupArn();
        cleanup.add(() -> AlbFixtures.deleteTargetGroup(group));
        AlbFixtures.registerTarget(group, "127.0.0.1", targetPort);
        return group;
    }

    /** A target that answers {@code application} over HTTP/1.1 and HTTP/2, encrypted when {@code tls}. */
    private int target(boolean tls, Handler<HttpServerRequest> application) throws Exception {
        HttpServerOptions options = new HttpServerOptions();
        if (tls) {
            options.setSsl(true).setUseAlpn(true).setKeyCertOptions(new PemKeyCertOptions()
                    .addCertValue(Buffer.buffer(pair.certificatePem()))
                    .addKeyValue(Buffer.buffer(pair.privateKeyPem())));
        }
        HttpServer server = await(vertx.createHttpServer(options).requestHandler(request -> {
            if ("/AWS.ALB/healthcheck".equals(request.path())) {
                request.response().putHeader("grpc-status", "12").end();
            } else {
                application.handle(request);
            }
        }).listen(0, "127.0.0.1"));
        cleanup.add(() -> await(server.close()));
        return server.actualPort();
    }

    private HttpClient client(HttpVersion version) {
        HttpClient created = vertx.createHttpClient(new HttpClientOptions().setSsl(true).setTrustAll(true)
                .setVerifyHost(false).setUseAlpn(true).setProtocolVersion(version)
                .setAlpnVersions(List.of(version)));
        cleanup.add(() -> await(created.close()));
        return created;
    }

    private RequestOptions grpc(String path) {
        return request(HttpMethod.POST, path).putHeader("Content-Type", "application/grpc").putHeader("TE", "trailers");
    }

    private RequestOptions get(String path) {
        return request(HttpMethod.GET, path);
    }

    private RequestOptions request(HttpMethod method, String uri) {
        return new RequestOptions().setMethod(method).setURI(uri).setHost(HOST).setPort(port)
                .setServer(SocketAddress.inetSocketAddress(port, "127.0.0.1"));
    }

    private static Action fixedResponse(String body) {
        return Action.builder().type("fixed-response").fixedResponseConfig(f -> f.statusCode("200")
                .contentType("text/plain").messageBody(body)).build();
    }

    private static Reply exchange(HttpClient client, RequestOptions options, Buffer body) throws Exception {
        return await(client.request(options)
                .compose(request -> request.send(body))
                .compose(response -> response.body().map(received -> new Reply(response.statusCode(),
                        response.version(), response.headers(), response.trailers(), received))));
    }

    /** {@code text} as a gRPC message: not compressed, its length, and its bytes. */
    private static Buffer message(String text) {
        return Buffer.buffer().appendByte((byte) 0).appendInt(text.length()).appendString(text);
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    private record Reply(int status, HttpVersion version, MultiMap headers, MultiMap trailers, Buffer body) {
    }
}
