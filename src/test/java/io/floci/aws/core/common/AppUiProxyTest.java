package io.floci.aws.core.common;

import io.floci.aws.testing.ClientAnswers;
import io.floci.aws.testing.ParallelLocks;
import io.vertx.core.Future;
import io.vertx.core.MultiMap;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.http.UpgradeRejectedException;
import io.vertx.core.http.WebSocket;
import io.vertx.core.http.WebSocketClient;
import io.vertx.core.http.WebSocketConnectOptions;
import io.vertx.core.net.NetClient;
import io.vertx.core.net.NetServer;
import io.vertx.core.net.NetSocket;
import io.vertx.core.net.SelfSignedCertificate;
import io.vertx.core.net.SocketAddress;
import io.vertx.ext.web.Router;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static io.floci.aws.testing.VertxFutures.await;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Requests to an application UI's own host through {@link AppUiProxy}: a server stands in for the interface, an EMR
 * cluster's primary node's here, and a service's routes for what the link's host resolves to.
 */
@ResourceLock(ParallelLocks.PORTS)
class AppUiProxyTest {

    private static final String HOST = "s".repeat(26) + "-8088.emrappui.localhost";
    private static final String NODE_ORIGIN = "http://ip-10-0-0-1.ec2.internal:19888";
    private static final String BROWSER_ORIGIN = "http://" + "s".repeat(26) + "-19888.emrappui.localhost:4566";
    private static final Map<String, String> REWRITES = Map.of(NODE_ORIGIN, BROWSER_ORIGIN);

    private static final String REFUSAL = "This link is not valid, or its hour has passed.";
    private static final Duration ANSWER_WAIT = Duration.ofSeconds(30);

    private final AppUiRoutes appUis = mock(AppUiRoutes.class);
    private final AppUiRoutes otherService = mock(AppUiRoutes.class);
    private final ServiceConfigAccess services = mock(ServiceConfigAccess.class);
    private final AtomicReference<MultiMap> interfaceSaw = new AtomicReference<>();
    private final AtomicReference<String> interfaceSawUri = new AtomicReference<>();
    private final AtomicReference<Buffer> interfaceSawBody = new AtomicReference<>();
    // A handshake under /silent the interface has had, which it never answers, and each of its connections that closed.
    private final CompletableFuture<Void> silentHandshake = new CompletableFuture<>();
    private final CompletableFuture<Void> interfaceConnectionClosed = new CompletableFuture<>();
    // What the interface answers each request with.
    private volatile Answer answer = (response, body) -> response.end();
    private Vertx vertx;
    private HttpServer floci;
    private HttpServer node;
    // The interface again, serving HTTPS with a certificate of its own making, as one in a container Floci starts does.
    private HttpServer tlsNode;
    private HttpClient client;
    // The browser's clients, held for the test's length: Vert.x closes a client, and its connections, once nothing
    // holds it.
    private WebSocketClient webSockets;
    private NetClient browsers;

    /** How the stand-in interface answers. */
    private interface Answer {
        void answer(HttpServerResponse response, Buffer body);
    }

    @BeforeEach
    void setUp() throws Exception {
        vertx = Vertx.vertx();
        node = await(interfaceServer(new HttpServerOptions()), ANSWER_WAIT);
        tlsNode = await(interfaceServer(new HttpServerOptions().setSsl(true)
                .setKeyCertOptions(SelfSignedCertificate.create().keyCertOptions())), ANSWER_WAIT);
        when(appUis.hostLabel()).thenReturn("emrappui");
        when(appUis.service()).thenReturn("emr");
        when(otherService.hostLabel()).thenReturn("other-ui");
        when(otherService.service()).thenReturn("other");
        when(services.isEnabled("emr")).thenReturn(true);
        when(services.isEnabled("other")).thenReturn(true);
        Router router = Router.router(vertx);
        // An interface that sends nothing for two seconds is given up.
        new AppUiProxy(List.of(appUis, otherService), services, vertx, Duration.ofSeconds(2)).register(router);
        router.route().handler(context -> context.response().setStatusCode(404).end("not a link"));
        floci = await(vertx.createHttpServer().requestHandler(router).listen(0, "127.0.0.1"), ANSWER_WAIT);
        client = vertx.createHttpClient();
        webSockets = vertx.createWebSocketClient();
        browsers = vertx.createNetClient();
    }

    @AfterEach
    void tearDown() throws Exception {
        await(vertx.close(), ANSWER_WAIT);
    }

    @Test
    void aPageComesBackWithItsLinksToTheNodesInterfacesMadeTheBrowsers() throws Exception {
        routeTo(node.actualPort());
        answer = (response, body) -> response.putHeader("content-type", "text/html; charset=utf-8")
                .end("<a href=\"" + NODE_ORIGIN + "/jobhistory/job/job_1_0001\">History</a> é");

        Answered response = send(HttpMethod.GET, "/cluster/app/application_1_0001?a=b", null);

        assertEquals(200, response.statusCode());
        assertEquals("<a href=\"" + BROWSER_ORIGIN + "/jobhistory/job/job_1_0001\">History</a> é",
                response.body().toString());
        assertEquals("/cluster/app/application_1_0001?a=b", interfaceSawUri.get());
        // The interface is asked under the browser's host, so the links it writes itself are the browser's.
        assertEquals(HOST + ":4566", interfaceSaw.get().get("host"));
        assertEquals("identity", interfaceSaw.get().get("accept-encoding"));
    }

    @Test
    void aRedirectToAnotherInterfaceGoesToItsOwnHost() throws Exception {
        routeTo(node.actualPort());
        answer = (response, body) -> response.setStatusCode(302)
                .putHeader("location", NODE_ORIGIN + "/jobhistory/job/job_1_0001").end();

        Answered response = send(HttpMethod.GET, "/proxy/application_1_0001/", null);

        assertEquals(302, response.statusCode());
        assertEquals(BROWSER_ORIGIN + "/jobhistory/job/job_1_0001", response.getHeader("location"));
    }

    @Test
    void whatIsNotTextGoesBackAsItCameAndARequestsBodyGoesOn() throws Exception {
        routeTo(node.actualPort());
        byte[] image = Buffer.buffer(NODE_ORIGIN).appendByte((byte) 0).appendByte((byte) 0xff).getBytes();
        answer = (response, body) -> response.putHeader("content-type", "image/png").end(Buffer.buffer(image));

        Answered response = send(HttpMethod.POST, "/ws/v1/cluster/apps/new-application", "{\"a\":1}");

        assertArrayEquals(image, response.body().getBytes());
        assertEquals(String.valueOf(image.length), response.getHeader("content-length"));
        assertEquals("{\"a\":1}", interfaceSawBody.get().toString());
    }

    @Test
    void anAnswerStreamedWithNoLengthGoesOnInChunksAsItCame() throws Exception {
        routeTo(node.actualPort());
        answer = (response, body) -> response.putHeader("content-type", "application/octet-stream").setChunked(true)
                .write("first part, ").compose(written -> response.end("then the rest"));

        Answered response = send(HttpMethod.GET, "/node/containerlogs/container_1/hadoop/stderr", null);

        assertEquals(200, response.statusCode());
        assertEquals("first part, then the rest", response.body().toString());
    }

    @Test
    void aLargeUploadGoesOnAsItArrives() throws Exception {
        routeTo(node.actualPort());
        String upload = "u".repeat(9 * 1024 * 1024);

        Answered response = send(HttpMethod.PUT, "/ws/v1/cluster/apps/application_1_0001/state", upload);

        assertEquals(200, response.statusCode());
        assertEquals(upload.length(), interfaceSawBody.get().length());
    }

    @Test
    void anInterfaceThatStopsAnsweringIsGivenUp() throws Exception {
        routeTo(node.actualPort());
        // It takes the request and sends nothing.
        answer = (response, body) -> { };

        Answered response = send(HttpMethod.GET, "/cluster", null);

        assertEquals(502, response.statusCode());
    }

    @Test
    void anAnswerTooLargeToHoldGoesOnAsItCame() throws Exception {
        routeTo(node.actualPort());
        String large = NODE_ORIGIN + "x".repeat(9 * 1024 * 1024);
        answer = (response, body) -> response.putHeader("content-type", "text/plain").setChunked(true).end(large);

        Answered response = send(HttpMethod.GET, "/logs/yarn.log", null);

        assertEquals(large, response.body().toString());
    }

    @Test
    void aWebSocketAPageOpensIsTunnelledToTheInterface() throws Exception {
        routeTo(node.actualPort());

        WebSocket socket = await(webSockets.connect(webSocket("/ws?user=anonymous")), ANSWER_WAIT);
        CompletableFuture<String> echoed = new CompletableFuture<>();
        socket.textMessageHandler(echoed::complete);
        socket.writeTextMessage("{\"op\":\"LIST_NOTES\"}");

        assertEquals("{\"op\":\"LIST_NOTES\"} on /ws?user=anonymous at " + HOST + ":4566",
                echoed.get(10, TimeUnit.SECONDS));
        await(socket.close(), ANSWER_WAIT);
    }

    @Test
    void aPageOfAnInterfaceServingHttpsComesBackWithItsLinksMadeTheBrowsers() throws Exception {
        routeToTls();
        answer = (response, body) -> response.putHeader("content-type", "text/html; charset=utf-8")
                .end("<a href=\"" + NODE_ORIGIN + "/hub/home\">Home</a>");

        Answered response = send(HttpMethod.GET, "/hub/login?next=%2Fhub%2F", null);

        assertEquals(200, response.statusCode());
        assertEquals("<a href=\"" + BROWSER_ORIGIN + "/hub/home\">Home</a>", response.body().toString());
        assertEquals("/hub/login?next=%2Fhub%2F", interfaceSawUri.get());
        assertEquals(HOST + ":4566", interfaceSaw.get().get("host"));
    }

    @Test
    void aWebSocketToAnInterfaceServingHttpsIsTunnelledToIt() throws Exception {
        routeToTls();

        WebSocket socket = await(webSockets.connect(webSocket("/user/jovyan/api/kernels/k1/channels")), ANSWER_WAIT);
        CompletableFuture<String> echoed = new CompletableFuture<>();
        socket.textMessageHandler(echoed::complete);
        socket.writeTextMessage("execute_request");

        assertEquals("execute_request on /user/jovyan/api/kernels/k1/channels at " + HOST + ":4566",
                echoed.get(10, TimeUnit.SECONDS));
        await(socket.close(), ANSWER_WAIT);
    }

    @Test
    void anInterfaceServingHttpsIsNotReachedOverHttp() throws Exception {
        routeTo(tlsNode.actualPort());

        Answered response = send(HttpMethod.GET, "/hub/login", null);

        assertEquals(502, response.statusCode());
    }

    @Test
    void aWebSocketTheInterfaceTurnsDownIsAnsweredAsItWas() {
        routeTo(node.actualPort());

        ExecutionException failed = assertThrows(ExecutionException.class,
                () -> await(webSockets.connect(webSocket("/refused")), ANSWER_WAIT));

        assertEquals(403, assertInstanceOf(UpgradeRejectedException.class, failed.getCause()).getStatus());
    }

    @Test
    void aWebSocketTheInterfaceTurnsDownWithAnAnswerItCutsShortIsABadGateway() throws Exception {
        // An interface that turns the handshake down with a body it says is longer than what it sends, then goes.
        NetServer cutting = await(vertx.createNetServer().connectHandler(socket -> socket.handler(request -> {
            socket.write("HTTP/1.1 403 Forbidden\r\nContent-Type: text/plain\r\nContent-Length: 100\r\n\r\nshort");
            socket.close();
        })).listen(0, "127.0.0.1"), ANSWER_WAIT);
        routeTo(cutting.actualPort());

        ExecutionException failed = assertThrows(ExecutionException.class,
                () -> await(webSockets.connect(webSocket("/refused")), ANSWER_WAIT));

        assertEquals(502, assertInstanceOf(UpgradeRejectedException.class, failed.getCause()).getStatus());
    }

    @Test
    void aWebSocketTheInterfaceNeverAnswersIsABadGatewayOnceItsDeadlinePasses() {
        routeTo(node.actualPort());

        ExecutionException failed = assertThrows(ExecutionException.class,
                () -> await(webSockets.connect(webSocket("/silent")), ANSWER_WAIT));

        assertEquals(502, assertInstanceOf(UpgradeRejectedException.class, failed.getCause()).getStatus());
    }

    @Test
    void aWebSocketsHandshakeIsGivenUpOnceItsRoutesOwnDeadlinePasses() throws Exception {
        // Half a second, on a proxy that would wait a minute, past the half minute the test waits for an answer.
        routeTo(node.actualPort(), Duration.ofMillis(500));

        ExecutionException failed = assertThrows(ExecutionException.class,
                () -> await(webSockets.connect(webSocket("/silent").setPort(patientFloci().actualPort())),
                        ANSWER_WAIT));

        assertEquals(502, assertInstanceOf(UpgradeRejectedException.class, failed.getCause()).getStatus());
    }

    @Test
    void anInterfaceIsWaitedOnAsLongAsItsRouteSaysPastTheProxysOwnBound() throws Exception {
        // Ten seconds, which headers given to the route after keep.
        when(appUis.route(eq(HOST + ":4566"), eq("http"))).thenReturn(new AppUiRoute("127.0.0.1", node.actualPort(),
                REWRITES, () -> { }, 0, null).withIdleTimeout(Duration.ofSeconds(10))
                .withHeaders(Map.of("X-Forwarded-Proto", "http")));
        // It answers after three seconds, past the two the proxy waits on an interface whose route says nothing.
        answer = (response, body) -> vertx.setTimer(3_000, fired -> response.end("late"));

        Answered response = send(HttpMethod.POST, "/notebook/api/create_session", "session={}");

        assertEquals(200, response.statusCode());
        assertEquals("late", response.body().toString());
        assertEquals("http", interfaceSaw.get().get("X-Forwarded-Proto"));
    }

    @Test
    void aWebSocketTheBrowserGivesUpOnIsGivenUpOnTheInterfaceToo() throws Exception {
        routeTo(node.actualPort());
        HttpServer patientFloci = patientFloci();
        NetSocket browser = await(browsers.connect(patientFloci.actualPort(), "127.0.0.1"), ANSWER_WAIT);
        browser.write("GET /silent HTTP/1.1\r\nHost: " + HOST + ":4566\r\nUpgrade: websocket\r\n"
                + "Connection: Upgrade\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n"
                + "Sec-WebSocket-Version: 13\r\n\r\n");
        silentHandshake.get(10, TimeUnit.SECONDS);

        await(browser.close(), ANSWER_WAIT);

        interfaceConnectionClosed.get(10, TimeUnit.SECONDS);
    }

    @Test
    void aRefusedLinkIsAnsweredWithAPageSayingWhy() throws Exception {
        when(appUis.route(eq(HOST + ":4566"), anyString()))
                .thenReturn(AppUiRoute.refused(403, REFUSAL));

        Answered response = send(HttpMethod.GET, "/cluster", null);

        assertEquals(403, response.statusCode());
        assertTrue(response.body().toString().contains(REFUSAL));
    }

    @Test
    void anInterfaceThatDoesNotAnswerIsABadGatewayAndForgotten() throws Exception {
        int closed = node.actualPort();
        await(node.close(), ANSWER_WAIT);
        AtomicBoolean forgotten = new AtomicBoolean();
        when(appUis.route(eq(HOST + ":4566"), anyString())).thenReturn(new AppUiRoute("127.0.0.1",
                closed, REWRITES, () -> forgotten.set(true), 0, null));

        Answered response = send(HttpMethod.GET, "/cluster", null);

        assertEquals(502, response.statusCode());
        assertTrue(forgotten.get());
    }

    @Test
    void aHostThatIsNoLinksGoesOnToTheRestOfFloci() throws Exception {
        when(appUis.route(eq(HOST + ":4566"), anyString())).thenReturn(null);

        Answered response = send(HttpMethod.GET, "/", null);

        assertEquals(404, response.statusCode());
        assertEquals("not a link", response.body().toString());
    }

    @Test
    void aHostUnderAnotherServicesLabelGoesToThatServicesRoutes() throws Exception {
        String host = "s".repeat(26) + "-4040.other-ui.localhost";
        when(otherService.route(eq(host + ":4566"), eq("http"))).thenReturn(AppUiRoute.to("127.0.0.1",
                node.actualPort(), 502, null));
        answer = (response, body) -> response.putHeader("content-type", "text/plain").end("the driver's UI");

        Answered response = send(host, HttpMethod.GET, "/jobs/", null);

        assertEquals(200, response.statusCode());
        assertEquals("the driver's UI", response.body().toString());
        assertEquals(host + ":4566", interfaceSaw.get().get("host"));
    }

    @Test
    void aRoutesOwnHeadersGoOnInPlaceOfTheClientsOfThoseNames() throws Exception {
        when(appUis.route(eq(HOST + ":4566"), eq("http"))).thenReturn(AppUiRoute.to("127.0.0.1",
                node.actualPort(), 503, null).withHeaders(Map.of("X-Forwarded-Proto", "https")));
        answer = (response, body) -> response.putHeader("content-type", "text/plain").end("answered");

        Answered response = send(HOST, HttpMethod.POST, "/v1/statement", "SELECT 1",
                Map.of("x-forwarded-proto", "http", "X-Trino-User", "someone"));

        assertEquals(200, response.statusCode());
        assertEquals(List.of("https"), interfaceSaw.get().getAll("X-Forwarded-Proto"));
        assertEquals("someone", interfaceSaw.get().get("X-Trino-User"));
        assertEquals(HOST + ":4566", interfaceSaw.get().get("host"));
    }

    @Test
    void anInterfaceThatIsNotUpYetIsAnsweredAsItsRouteSays() throws Exception {
        int closed = node.actualPort();
        await(node.close(), ANSWER_WAIT);
        when(appUis.route(eq(HOST + ":4566"), anyString())).thenReturn(AppUiRoute.to("127.0.0.1", closed, 503,
                "Not answering yet."));

        Answered response = send(HttpMethod.GET, "/cluster", null);

        assertEquals(503, response.statusCode());
        assertTrue(response.body().toString().contains("Not answering yet."));
    }

    @Test
    void aHostOfADisabledServiceGoesOnToTheRestOfFloci() throws Exception {
        routeTo(node.actualPort());
        when(services.isEnabled("emr")).thenReturn(false);

        Answered response = send(HttpMethod.GET, "/cluster", null);

        assertEquals(404, response.statusCode());
        assertEquals("not a link", response.body().toString());
    }

    // The stand-in interface, listening as options say: it answers each request as answer does, and of the WebSockets
    // it is asked for turns down one under /refused, never answers one under /silent, and echoes what any other gets,
    // with its path and Host.
    private Future<HttpServer> interfaceServer(HttpServerOptions options) {
        return vertx.createHttpServer(options).requestHandler(request -> request.body().onSuccess(body -> {
            interfaceSaw.set(MultiMap.caseInsensitiveMultiMap().addAll(request.headers()));
            interfaceSawUri.set(request.uri());
            interfaceSawBody.set(body);
            answer.answer(request.response(), body);
        })).connectionHandler(connection -> connection.closeHandler(closed -> interfaceConnectionClosed.complete(null))
        ).webSocketHandshakeHandler(handshake -> {
            if (handshake.path().startsWith("/refused")) {
                handshake.reject(403);
            } else if (handshake.path().startsWith("/silent")) {
                silentHandshake.complete(null);
            } else {
                handshake.accept();
            }
        }).webSocketHandler(socket -> {
            String host = socket.headers().get("host");
            socket.textMessageHandler(text -> socket.writeTextMessage(text + " on " + socket.uri() + " at " + host));
        }).listen(0, "127.0.0.1");
    }

    private void routeTo(int port) {
        routeTo(port, null);
    }

    // A route to the interface at that port, given up once it has sent nothing for idleTimeout, null for the proxy's.
    private void routeTo(int port, Duration idleTimeout) {
        when(appUis.route(eq(HOST + ":4566"), eq("http"))).thenReturn(new AppUiRoute("127.0.0.1", port,
                REWRITES, () -> { }, 0, null).withIdleTimeout(idleTimeout));
    }

    // A route to the interface that serves HTTPS.
    private void routeToTls() {
        when(appUis.route(eq(HOST + ":4566"), eq("http"))).thenReturn(new AppUiRoute("127.0.0.1",
                tlsNode.actualPort(), REWRITES, () -> { }, 0, null).withTls());
    }

    // Floci with a proxy that would wait a minute for an interface whose route says nothing to answer.
    private HttpServer patientFloci() throws Exception {
        Router patient = Router.router(vertx);
        new AppUiProxy(List.of(appUis, otherService), services, vertx, Duration.ofMinutes(1)).register(patient);
        return await(vertx.createHttpServer().requestHandler(patient).listen(0, "127.0.0.1"), ANSWER_WAIT);
    }

    /** An answer through the proxy, its body read as it came. */
    private record Answered(HttpClientResponse response, Buffer body) {

        int statusCode() {
            return response.statusCode();
        }

        String getHeader(String name) {
            return response.getHeader(name);
        }
    }

    private Answered send(HttpMethod method, String uri, String body) throws Exception {
        return send(HOST, method, uri, body);
    }

    private Answered send(String host, HttpMethod method, String uri, String body) throws Exception {
        return send(host, method, uri, body, Map.of());
    }

    private Answered send(String host, HttpMethod method, String uri, String body, Map<String, String> headers)
            throws Exception {
        RequestOptions options = new RequestOptions().setMethod(method)
                .setServer(SocketAddress.inetSocketAddress(floci.actualPort(), "127.0.0.1"))
                .setHost(host).setPort(4566).setURI(uri);
        headers.forEach(options::putHeader);
        return await(client.request(options)
                .compose(request -> ClientAnswers.answer(request, body, response -> response.body()
                        .map(read -> new Answered(response, read)))), ANSWER_WAIT);
    }

    // A WebSocket's handshake to the interface's host, through Floci.
    private WebSocketConnectOptions webSocket(String uri) {
        return new WebSocketConnectOptions().setHost("127.0.0.1").setPort(floci.actualPort()).setURI(uri)
                .addHeader("Host", HOST + ":4566");
    }
}
