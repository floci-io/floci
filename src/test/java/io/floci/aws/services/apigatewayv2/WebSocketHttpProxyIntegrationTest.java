package io.floci.aws.services.apigatewayv2;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.ParallelLocks;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.UpgradeRejectedException;
import io.vertx.core.http.WebSocket;
import io.vertx.core.http.WebSocketClient;
import io.vertx.core.http.WebSocketConnectOptions;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigatewayv2.ApiGatewayV2Client;
import software.amazon.awssdk.services.apigatewayv2.model.IntegrationType;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies AWS-compatible WebSocket {@code HTTP_PROXY} behavior on {@code $connect}, custom message routes,
 * and {@code $disconnect}: raw HTTP pass-through bodies (text and binary), {@code RequestParameters} header
 * and query mapping, upgrade query/header forwarding (including multi-value {@code Set-Cookie} and
 * {@code Connection}-nominated hop-by-hop filtering), anti-spoofing on unset {@code context.*} mappings,
 * and non-2xx rejection status code propagation.
 */
@QuarkusTest
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class WebSocketHttpProxyIntegrationTest {

    private record BackendCall(String path, String rawQuery, Map<String, List<String>> headers, byte[] rawBody) {
        String header(String name) {
            List<String> values = headers.get(name);
            return values == null || values.isEmpty() ? null : values.getFirst();
        }

        String body() {
            return new String(rawBody, StandardCharsets.UTF_8);
        }
    }

    private final LinkedBlockingQueue<BackendCall> connectCalls = new LinkedBlockingQueue<>();
    private final LinkedBlockingQueue<BackendCall> messageCalls = new LinkedBlockingQueue<>();
    private final LinkedBlockingQueue<BackendCall> disconnectCalls = new LinkedBlockingQueue<>();
    private final List<String> createdApiIds = new ArrayList<>();

    private HttpServer backend;
    private String backendUrl;
    private String apiId;

    @Inject
    Vertx vertx;

    @TestHTTPResource("/")
    URI baseUri;

    @BeforeEach
    void setUp() throws Exception {
        connectCalls.clear();
        messageCalls.clear();
        disconnectCalls.clear();
        createdApiIds.clear();

        backend = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        backend.createContext("/connect", exchange -> {
            BackendCall call = capture(exchange);
            connectCalls.offer(call);
            if (call.rawQuery() != null && call.rawQuery().contains("token=reject")) {
                send(exchange, 401, "{\"detail\":\"Unauthorized\"}", Map.of());
                return;
            }
            if (call.rawQuery() != null && call.rawQuery().contains("token=forbidden")) {
                send(exchange, 403, "{\"detail\":\"Forbidden\"}", Map.of());
                return;
            }
            Map<String, List<String>> responseHeaders = new LinkedHashMap<>();
            String requestedSubprotocol = call.header("Sec-WebSocket-Protocol");
            if (requestedSubprotocol != null) {
                responseHeaders.put("Sec-WebSocket-Protocol", List.of(requestedSubprotocol));
            }
            responseHeaders.put("X-Backend-Handshake", List.of("accepted"));
            responseHeaders.put("Set-Cookie", List.of("session=abc; Path=/", "prefs=dark; Path=/"));
            responseHeaders.put("Connection", List.of("X-Backend-Hop"));
            responseHeaders.put("X-Backend-Hop", List.of("internal-only"));
            responseHeaders.put("Trailer", List.of("X-Backend-Trailer"));
            send(exchange, 204, "", responseHeaders);
        });
        backend.createContext("/callback", exchange -> {
            BackendCall call = capture(exchange);
            messageCalls.offer(call);
            String reply = "{\"action\":\"pong\",\"connectionId\":\"" + call.header("connectionId") + "\"}";
            send(exchange, 200, reply, Map.of("Content-Type", List.of("application/json")));
        });
        backend.createContext("/disconnect", exchange -> {
            disconnectCalls.offer(capture(exchange));
            send(exchange, 200, "", Map.of());
        });
        backend.start();
        backendUrl = "http://127.0.0.1:" + backend.getAddress().getPort();

        try (ApiGatewayV2Client apigw = apigw()) {
            apiId = apigw.createApi(b -> b.name("ws-http-proxy-it").protocolType("WEBSOCKET")
                    .routeSelectionExpression("$request.body.action")).apiId();
            createdApiIds.add(apiId);
            apigw.createStage(b -> b.apiId(apiId).stageName("beta"));

            Map<String, String> connectParams = Map.of(
                    "integration.request.header.connectionId", "context.connectionId",
                    "integration.request.header.ip", "context.identity.sourceIp",
                    "integration.request.header.Content-Type", "'application/json'",
                    "integration.request.header.X-Authorizer-User", "context.authorizer.user",
                    "integration.request.querystring.stage", "context.stage");
            Map<String, String> commonParams = Map.of(
                    "integration.request.header.connectionId", "context.connectionId",
                    "integration.request.header.ip", "context.identity.sourceIp",
                    "integration.request.header.Content-Type", "'application/json'");

            String connectIntegration = apigw.createIntegration(b -> b.apiId(apiId)
                    .integrationType(IntegrationType.HTTP_PROXY)
                    .integrationMethod("POST")
                    .integrationUri(backendUrl + "/connect?fixed=1&sta%67e=old")
                    .requestParameters(connectParams)).integrationId();
            String callbackIntegration = apigw.createIntegration(b -> b.apiId(apiId)
                    .integrationType(IntegrationType.HTTP_PROXY)
                    .integrationMethod("POST")
                    .integrationUri(backendUrl + "/callback")
                    .requestParameters(commonParams)).integrationId();
            String disconnectIntegration = apigw.createIntegration(b -> b.apiId(apiId)
                    .integrationType(IntegrationType.HTTP_PROXY)
                    .integrationMethod("POST")
                    .integrationUri(backendUrl + "/disconnect")
                    .requestParameters(commonParams)).integrationId();

            apigw.createRoute(b -> b.apiId(apiId).routeKey("$connect")
                    .target("integrations/" + connectIntegration));
            apigw.createRoute(b -> b.apiId(apiId).routeKey("ping")
                    .routeResponseSelectionExpression("$default")
                    .target("integrations/" + callbackIntegration));
            apigw.createRoute(b -> b.apiId(apiId).routeKey("$default")
                    .target("integrations/" + callbackIntegration));
            apigw.createRoute(b -> b.apiId(apiId).routeKey("$disconnect")
                    .target("integrations/" + disconnectIntegration));
        }
    }

    @AfterEach
    void tearDown() {
        if (!createdApiIds.isEmpty()) {
            try (ApiGatewayV2Client apigw = apigw()) {
                for (String id : createdApiIds) {
                    apigw.deleteApi(b -> b.apiId(id));
                }
            }
            createdApiIds.clear();
            apiId = null;
        }
        if (backend != null) {
            backend.stop(0);
            backend = null;
        }
    }

    @Test
    void connectMessageAndDisconnectPassRawHttpRequestsAndMappedParameters() throws Exception {
        WebSocketClient client = vertx.createWebSocketClient();
        try {
            WebSocketConnectOptions options = new WebSocketConnectOptions()
                    .setHost("127.0.0.1")
                    .setPort(baseUri.getPort())
                    .setURI("/ws/" + apiId + "/beta?token=valid&source=contract")
                    .addHeader("X-Client-Trace", "trace-123")
                    .addHeader("Trailer", "X-Client-Trailer")
                    .addSubProtocol("chat.v1")
                    .addHeader("connectionId", "spoofed-id")
                    .addHeader("X-Authorizer-User", "spoofed-admin");

            WebSocket socket = client.connect(options)
                    .toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);

            assertEquals("chat.v1", socket.subProtocol());
            assertEquals("accepted", socket.headers().get("X-Backend-Handshake"));
            assertEquals(List.of("session=abc; Path=/", "prefs=dark; Path=/"),
                    socket.headers().getAll("Set-Cookie"),
                    "repeated Set-Cookie headers must remain separate on the 101 response");
            assertNull(socket.headers().get("X-Backend-Hop"),
                    "response headers nominated by Connection must not be forwarded");
            assertNull(socket.headers().get("Trailer"),
                    "hop-by-hop Trailer header must not be forwarded");

            BackendCall connectCall = connectCalls.poll(5, TimeUnit.SECONDS);
            assertNotNull(connectCall, "$connect backend should have been called");
            assertEquals("/connect", connectCall.path());
            assertEquals("", connectCall.body(), "$connect HTTP_PROXY must send an empty body");
            assertNotNull(connectCall.rawQuery());
            assertTrue(connectCall.rawQuery().contains("fixed=1"), connectCall.rawQuery());
            assertTrue(connectCall.rawQuery().contains("token=valid"), connectCall.rawQuery());
            assertTrue(connectCall.rawQuery().contains("source=contract"), connectCall.rawQuery());
            assertTrue(connectCall.rawQuery().contains("stage=beta"), connectCall.rawQuery());
            assertFalse(connectCall.rawQuery().contains("sta%67e=old"),
                    "encoded URI query key matching a mapped parameter must be replaced: " + connectCall.rawQuery());

            String connectionId = connectCall.header("connectionId");
            assertNotNull(connectionId);
            assertFalse(connectionId.isBlank());
            assertFalse("spoofed-id".equals(connectionId), "mapped context.connectionId must overwrite client header");
            assertEquals("127.0.0.1", connectCall.header("ip"));
            assertEquals("application/json", connectCall.header("Content-Type"));
            assertEquals("trace-123", connectCall.header("X-Client-Trace"));
            assertEquals("chat.v1", connectCall.header("Sec-WebSocket-Protocol"));
            assertNull(connectCall.header("X-Authorizer-User"),
                    "unset context.* header mapping must strip spoofed client header");
            assertNull(connectCall.header("Upgrade"), "hop-by-hop headers must not be forwarded");
            assertNull(connectCall.header("Trailer"), "hop-by-hop Trailer header must not be forwarded");
            assertNull(connectCall.header("Sec-WebSocket-Key"), "WebSocket handshake headers must not be forwarded");

            CompletableFuture<String> replyFuture = new CompletableFuture<>();
            socket.textMessageHandler(replyFuture::complete);
            String outboundMessage = "{\"action\":\"ping\",\"seq\":1}";
            socket.writeTextMessage(outboundMessage).toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);

            String reply = replyFuture.get(10, TimeUnit.SECONDS);
            assertEquals("{\"action\":\"pong\",\"connectionId\":\"" + connectionId + "\"}", reply);

            BackendCall messageCall = messageCalls.poll(5, TimeUnit.SECONDS);
            assertNotNull(messageCall, "message backend should have been called");
            assertEquals(outboundMessage, messageCall.body(), "MESSAGE HTTP_PROXY must send raw WebSocket payload");
            assertEquals(connectionId, messageCall.header("connectionId"));
            assertEquals("127.0.0.1", messageCall.header("ip"));
            assertEquals("application/json", messageCall.header("Content-Type"));

            byte[] binaryPayload = new byte[]{0x00, 0x01, (byte) 0xfe, (byte) 0xff, 0x42};
            socket.writeBinaryMessage(Buffer.buffer(binaryPayload))
                    .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);

            BackendCall binaryCall = messageCalls.poll(5, TimeUnit.SECONDS);
            assertNotNull(binaryCall, "binary message backend should have been called");
            assertArrayEquals(binaryPayload, binaryCall.rawBody(),
                    "binary WebSocket frames must be decoded from base64 and sent as raw bytes");

            socket.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);

            BackendCall disconnectCall = disconnectCalls.poll(5, TimeUnit.SECONDS);
            assertNotNull(disconnectCall, "$disconnect backend should have been called");
            assertEquals("", disconnectCall.body(), "$disconnect HTTP_PROXY must send an empty body");
            assertEquals(connectionId, disconnectCall.header("connectionId"));
            assertEquals("127.0.0.1", disconnectCall.header("ip"));
        } finally {
            client.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void connectRequestStripsConnectionNominatedHopByHopHeaders() throws Exception {
        try (Socket socket = new Socket("127.0.0.1", baseUri.getPort())) {
            socket.setSoTimeout(5000);
            String request = "GET /ws/" + apiId + "/beta?token=valid HTTP/1.1\r\n"
                    + "Host: 127.0.0.1:" + baseUri.getPort() + "\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade, X-Client-Hop\r\n"
                    + "X-Client-Hop: client-hop-secret\r\n"
                    + "X-Client-Trace: raw-trace\r\n"
                    + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n"
                    + "Sec-WebSocket-Version: 13\r\n\r\n";
            socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();

            byte[] responseBuf = new byte[4096];
            int read = socket.getInputStream().read(responseBuf);
            assertTrue(read > 0);
            String statusLine = new String(responseBuf, 0, read, StandardCharsets.ISO_8859_1);
            assertTrue(statusLine.startsWith("HTTP/1.1 101"), statusLine);

            BackendCall connectCall = connectCalls.poll(5, TimeUnit.SECONDS);
            assertNotNull(connectCall);
            assertEquals("raw-trace", connectCall.header("X-Client-Trace"));
            assertNull(connectCall.header("X-Client-Hop"),
                    "request headers nominated by Connection must not be forwarded");
        }
    }

    @Test
    void connectRoutePropagatesBackendRejectionStatusCode() throws Exception {
        assertEquals(401, rejectedUpgradeStatus("/ws/" + apiId + "/beta?token=reject"));
        assertEquals(403, rejectedUpgradeStatus("/ws/" + apiId + "/beta?token=forbidden"));
    }

    @Test
    void subdomainConnectDoesNotLeakStagePathParamIntoQueryString() throws Exception {
        String subdomainApiId;
        try (ApiGatewayV2Client apigw = apigw()) {
            subdomainApiId = apigw.createApi(b -> b.name("ws-http-proxy-subdomain-it").protocolType("WEBSOCKET")
                    .routeSelectionExpression("$request.body.action")).apiId();
            createdApiIds.add(subdomainApiId);
            apigw.createStage(b -> b.apiId(subdomainApiId).stageName("beta"));

            String connectIntegration = apigw.createIntegration(b -> b.apiId(subdomainApiId)
                    .integrationType(IntegrationType.HTTP_PROXY)
                    .integrationMethod("POST")
                    .integrationUri(backendUrl + "/connect?fixed=1")).integrationId();
            apigw.createRoute(b -> b.apiId(subdomainApiId).routeKey("$connect")
                    .target("integrations/" + connectIntegration));
        }

        WebSocketClient client = vertx.createWebSocketClient();
        try {
            WebSocketConnectOptions options = new WebSocketConnectOptions()
                    .setHost("127.0.0.1")
                    .setPort(baseUri.getPort())
                    .setURI("/beta?token=sub-ok")
                    .addHeader("Host", subdomainApiId + ".execute-api.us-east-1.localhost:" + baseUri.getPort());

            WebSocket socket = client.connect(options)
                    .toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);

            BackendCall connectCall = connectCalls.poll(5, TimeUnit.SECONDS);
            assertNotNull(connectCall);
            assertEquals("fixed=1&token=sub-ok", connectCall.rawQuery());
            assertFalse(connectCall.rawQuery().contains("stage="),
                    "subdomain :stage path parameter must not leak into backend query string");

            socket.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        } finally {
            client.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void malformedBackendResponseHeaderFailsUpgradeCleanly() throws Exception {
        try (ServerSocket rawBackend = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            Thread serverThread = Thread.ofVirtual().start(() -> {
                try (Socket conn = rawBackend.accept()) {
                    InputStream in = conn.getInputStream();
                    byte[] buf = new byte[4096];
                    in.read(buf);
                    OutputStream out = conn.getOutputStream();
                    out.write(("HTTP/1.1 200 OK\r\n"
                            + "Bad Header: invalid-name\r\n"
                            + "Content-Length: 0\r\n"
                            + "Connection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                    out.flush();
                } catch (IOException ignored) {
                    // Closed on teardown
                }
            });

            String badBackendApiId;
            try (ApiGatewayV2Client apigw = apigw()) {
                badBackendApiId = apigw.createApi(b -> b.name("ws-http-proxy-bad-header-it")
                        .protocolType("WEBSOCKET")
                        .routeSelectionExpression("$request.body.action")).apiId();
                createdApiIds.add(badBackendApiId);
                apigw.createStage(b -> b.apiId(badBackendApiId).stageName("beta"));

                String connectIntegration = apigw.createIntegration(b -> b.apiId(badBackendApiId)
                        .integrationType(IntegrationType.HTTP_PROXY)
                        .integrationMethod("POST")
                        .integrationUri("http://127.0.0.1:" + rawBackend.getLocalPort() + "/connect"))
                        .integrationId();
                apigw.createRoute(b -> b.apiId(badBackendApiId).routeKey("$connect")
                        .target("integrations/" + connectIntegration));
            }

            assertEquals(500, rejectedUpgradeStatus("/ws/" + badBackendApiId + "/beta"));
            serverThread.join(5000);
        }
    }

    private int rejectedUpgradeStatus(String uri) throws Exception {
        WebSocketClient client = vertx.createWebSocketClient();
        try {
            WebSocketConnectOptions options = new WebSocketConnectOptions()
                    .setHost("127.0.0.1")
                    .setPort(baseUri.getPort())
                    .setURI(uri);
            ExecutionException failure = assertThrows(ExecutionException.class, () ->
                    client.connect(options).toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS));
            return assertInstanceOf(UpgradeRejectedException.class, failure.getCause()).getStatus();
        } finally {
            client.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    private static BackendCall capture(HttpExchange exchange) throws IOException {
        byte[] rawBody = exchange.getRequestBody().readAllBytes();
        Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        exchange.getRequestHeaders().forEach((name, values) -> headers.put(name, List.copyOf(values)));
        return new BackendCall(exchange.getRequestURI().getPath(), exchange.getRequestURI().getRawQuery(),
                headers, rawBody);
    }

    private static void send(HttpExchange exchange, int status, String body, Map<String, List<String>> headers)
            throws IOException {
        headers.forEach((name, values) -> values.forEach(value -> exchange.getResponseHeaders().add(name, value)));
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        if (status == 204) {
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
            return;
        }
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static ApiGatewayV2Client apigw() {
        return AwsTestClients.create(ApiGatewayV2Client.builder(), "test", Region.US_EAST_1);
    }
}
