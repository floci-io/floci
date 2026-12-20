package io.floci.aws.services.apigatewayv2.websocket;

import com.sun.net.httpserver.HttpServer;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.apigateway.AwsServiceRouter;
import io.floci.aws.services.apigateway.VtlTemplateEngine;
import io.floci.aws.services.apigatewayv2.model.Integration;
import io.floci.aws.services.apigatewayv2.websocket.WebSocketIntegrationInvoker.IntegrationResult;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class WebSocketIntegrationInvokerHttpTargetTest {

    private WebSocketIntegrationInvoker invoker;
    private HttpServer backend;
    private final AtomicReference<String> receivedHost = new AtomicReference<>();
    private final AtomicReference<String> receivedQuery = new AtomicReference<>();
    private final AtomicReference<String> receivedConnection = new AtomicReference<>();
    private final AtomicReference<String> receivedContentType = new AtomicReference<>();
    private final AtomicReference<String> receivedUpgrade = new AtomicReference<>();

    @BeforeEach
    void setUp() throws IOException {
        invoker = new WebSocketIntegrationInvoker(
                mock(LambdaService.class),
                mock(AwsServiceRouter.class),
                JacksonConfig.jsonMapper(),
                mock(VtlTemplateEngine.class));
        backend = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        backend.createContext("/", exchange -> {
            receivedHost.set(exchange.getRequestHeaders().getFirst("Host"));
            receivedQuery.set(exchange.getRequestURI().getRawQuery());
            receivedConnection.set(exchange.getRequestHeaders().getFirst("X-Connection"));
            receivedContentType.set(exchange.getRequestHeaders().getFirst("Content-Type"));
            receivedUpgrade.set(exchange.getRequestHeaders().getFirst("Upgrade"));
            byte[] body = "ok".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        backend.start();
    }

    @AfterEach
    void tearDown() {
        backend.stop(0);
    }

    private IntegrationResult invoke(String type, String uri) {
        Integration integration = new Integration();
        integration.setIntegrationType(type);
        integration.setIntegrationUri(uri);
        return invoker.invoke("us-east-1", integration, "$default", "{}", Map.of(), Map.of(), Map.of());
    }

    @Test
    void httpProxyRejectsMetadataTarget() {
        IntegrationResult result = invoke("HTTP_PROXY", "http://169.254.169.254/latest/meta-data/");

        assertEquals(500, result.statusCode());
        assertNotNull(result.functionError());
        assertTrue(result.functionError().contains("link-local or metadata address"), result.functionError());
    }

    @Test
    void httpRejectsMetadataTarget() {
        IntegrationResult result = invoke("HTTP", "http://169.254.169.254/latest/meta-data/");

        assertEquals(500, result.statusCode());
        assertNotNull(result.functionError());
        assertTrue(result.functionError().contains("link-local or metadata address"), result.functionError());
    }

    @Test
    void httpProxyStillReachesLoopbackBackend() {
        IntegrationResult result = invoke("HTTP_PROXY", "http://127.0.0.1:" + backend.getAddress().getPort() + "/");

        assertEquals(200, result.statusCode());
        assertEquals("ok", result.body());
    }

    @ParameterizedTest
    @ValueSource(strings = {"HTTP", "HTTP_PROXY"})
    void sendsItsHeaderAndQuerystringMappings(String integrationType) {
        // AWS applies an HTTP integration's request parameters as it does an HTTP_PROXY or AWS integration's
        Integration integration = new Integration();
        integration.setIntegrationType(integrationType);
        integration.setIntegrationUri("http://127.0.0.1:" + backend.getAddress().getPort() + "/events?fixed=1");
        Map<String, String> parameters = new LinkedHashMap<>();
        parameters.put("integration.request.header.X-Connection", "context.connectionId");
        parameters.put("integration.request.header.Content-Type", "'text/plain'");
        parameters.put("integration.request.querystring.item", "route.request.body.id");
        parameters.put("integration.request.querystring.env", "stageVariables.env");
        // A header the JDK client writes itself is dropped for an http backend as for an https one
        parameters.put("integration.request.header.Upgrade", "'h2c'");
        integration.setRequestParameters(parameters);
        String event = "{\"requestContext\":{\"connectionId\":\"conn-1\"},\"body\":\"{\\\"id\\\":\\\"a b\\\"}\"}";

        IntegrationResult result = invoker.invoke("us-east-1", integration, "$default", event, Map.of("env", "dev"),
                Map.of(), Map.of());

        assertEquals(200, result.statusCode());
        assertEquals("fixed=1&item=a%20b&env=dev", receivedQuery.get());
        assertEquals("conn-1", receivedConnection.get());
        assertEquals("text/plain", receivedContentType.get());
        assertNull(receivedUpgrade.get());
    }

    @Test
    void httpProxyConnectsToTheAddressItCheckedInsteadOfResolvingTheNameAgain() throws Exception {
        assertConnectsToTheAddressItCheckedInsteadOfResolvingTheNameAgain("HTTP_PROXY");
    }

    @Test
    void httpConnectsToTheAddressItCheckedInsteadOfResolvingTheNameAgain() throws Exception {
        assertConnectsToTheAddressItCheckedInsteadOfResolvingTheNameAgain("HTTP");
    }

    private void assertConnectsToTheAddressItCheckedInsteadOfResolvingTheNameAgain(String integrationType)
            throws Exception {
        receivedHost.set(null);
        AtomicInteger lookups = new AtomicInteger();
        WebSocketIntegrationInvoker pinnedInvoker = new WebSocketIntegrationInvoker(
                mock(LambdaService.class),
                mock(AwsServiceRouter.class),
                JacksonConfig.jsonMapper(),
                mock(VtlTemplateEngine.class),
                host -> {
                    if (lookups.incrementAndGet() == 1) {
                        return new InetAddress[] {InetAddress.getByName("127.0.0.1")};
                    }
                    return new InetAddress[] {InetAddress.getByName("169.254.169.254")};
                });
        String uri = "http://rebind.example.test:" + backend.getAddress().getPort() + "/";
        Integration integration = new Integration();
        integration.setIntegrationType(integrationType);
        integration.setIntegrationUri(uri);

        IntegrationResult result = pinnedInvoker.invoke("us-east-1", integration, "$default", "{}", Map.of(), Map.of(), Map.of());

        assertEquals(200, result.statusCode());
        assertEquals("ok", result.body());
        assertEquals(1, lookups.get(), "the name must be resolved once, then the checked address used");
        assertEquals("rebind.example.test:" + backend.getAddress().getPort(), receivedHost.get());
    }

    @Test
    void hostHeaderCarriesOnlyTheHostAndPortOfAnIntegrationUriWithCredentials() {
        receivedHost.set(null);
        int port = backend.getAddress().getPort();

        IntegrationResult result = invoke("HTTP_PROXY", "http://user:pass@127.0.0.1:" + port + "/");

        assertEquals(200, result.statusCode());
        assertEquals("127.0.0.1:" + port, receivedHost.get());
    }

    @Test
    void responseOverTheTenMegabytePayloadQuotaIsRejected() throws Exception {
        try (ServerSocket server = serveOversizedContentLength()) {
            IntegrationResult result =
                    invoke("HTTP_PROXY", "http://127.0.0.1:" + server.getLocalPort() + "/");

            assertEquals(500, result.statusCode());
            assertNotNull(result.functionError());
            assertTrue(result.functionError().contains("exceeds"), result.functionError());
        }
    }

    /** A backend announcing a body larger than the integration payload quota. */
    private static ServerSocket serveOversizedContentLength() throws IOException {
        ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        Thread.ofVirtual().start(() -> {
            try (Socket socket = server.accept()) {
                socket.setSoTimeout(10_000);
                BufferedReader input = new BufferedReader(
                        new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1));
                int contentLength = 0;
                String header;
                while ((header = input.readLine()) != null && !header.isEmpty()) {
                    if (header.regionMatches(true, 0, "Content-Length:", 0, "Content-Length:".length())) {
                        contentLength = Integer.parseInt(header.substring("Content-Length:".length()).trim());
                    }
                }
                for (int i = 0; i < contentLength; i++) {
                    if (input.read() == -1) {
                        throw new IOException("Request ended before its body");
                    }
                }
                OutputStream out = socket.getOutputStream();
                out.write(("HTTP/1.1 200 OK\r\nContent-Length: " + (10 * 1024 * 1024 + 1) + "\r\n\r\n")
                        .getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
            } catch (IOException ignored) {
                // The client gives up as soon as it reads the oversized Content-Length.
            }
        });
        return server;
    }
}
