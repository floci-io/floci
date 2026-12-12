package io.floci.aws.services.apigatewayv2;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.vertx.core.Vertx;
import io.vertx.core.http.UpgradeRejectedException;
import io.vertx.core.http.WebSocket;
import io.vertx.core.http.WebSocketClient;
import io.vertx.core.http.WebSocketConnectOptions;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigatewayv2.ApiGatewayV2Client;
import software.amazon.awssdk.services.apigatewayv2.model.DomainNameConfiguration;
import software.amazon.awssdk.services.apigatewayv2.model.IntegrationType;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A WebSocket upgrade addressed to a custom domain reaches the WebSocket API stage the domain's API mapping names,
 * as {@code wss://{domain}/{apiMappingKey}} does on AWS, by the domain's name or its regional hostname, with a port
 * or in any letter case. A path no mapping of the domain covers is refused with 403, as AWS refuses it, and an upgrade
 * to a domain mapped to an HTTP API is served by that API as an ordinary request.
 */
@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class WebSocketCustomDomainIntegrationTest {

    private static final String SUFFIX = UUID.randomUUID().toString().substring(0, 8);
    private static final String ROOT_DOMAIN = "ws-root-" + SUFFIX + ".example.test";
    private static final String KEYED_DOMAIN = "ws-keyed-" + SUFFIX + ".example.test";
    private static final String HTTP_DOMAIN = "ws-http-" + SUFFIX + ".example.test";
    private static final String CERTIFICATE = "arn:aws:acm:us-east-1:000000000000:certificate/ws-domain";

    private record ForwardedMessage(String body, String apiId, String stage, String domainName) {
    }

    /** The MESSAGE requests the WebSocket route's HTTP_PROXY integration forwards. */
    private static final LinkedBlockingQueue<ForwardedMessage> EVENTS = new LinkedBlockingQueue<>();
    private static HttpServer backend;
    private static String apiId;
    private static String httpApiId;

    @Inject
    Vertx vertx;

    @TestHTTPResource("/")
    URI baseUri;

    @Test
    @Order(1)
    void setup() throws Exception {
        backend = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        backend.createContext("/events", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String forwardedApiId = exchange.getRequestHeaders().getFirst("X-Api-Id");
            String forwardedStage = exchange.getRequestHeaders().getFirst("X-Stage");
            String forwardedDomainName = exchange.getRequestHeaders().getFirst("X-Domain-Name");
            EVENTS.offer(new ForwardedMessage(body, forwardedApiId, forwardedStage, forwardedDomainName));
            respond(exchange, "pong");
        });
        backend.createContext("/http", exchange -> respond(exchange, "http"));
        backend.start();
        String backendUrl = "http://127.0.0.1:" + backend.getAddress().getPort();

        try (ApiGatewayV2Client apigw = apigw()) {
            apiId = apigw.createApi(b -> b.name("ws-custom-domain").protocolType("WEBSOCKET")
                    .routeSelectionExpression("$request.body.action")).apiId();
            apigw.createStage(b -> b.apiId(apiId).stageName("default"));
            String integrationId = apigw.createIntegration(b -> b.apiId(apiId)
                    .integrationType(IntegrationType.HTTP_PROXY).integrationMethod("POST")
                    .integrationUri(backendUrl + "/events")
                    .requestParameters(Map.of(
                            "integration.request.header.X-Api-Id", "context.apiId",
                            "integration.request.header.X-Stage", "context.stage",
                            "integration.request.header.X-Domain-Name", "context.domainName")))
                    .integrationId();
            apigw.createRoute(b -> b.apiId(apiId).routeKey("$default").routeResponseSelectionExpression("$default")
                    .target("integrations/" + integrationId));

            httpApiId = apigw.createApi(b -> b.name("ws-custom-domain-http").protocolType("HTTP")).apiId();
            apigw.createStage(b -> b.apiId(httpApiId).stageName("default"));
            String httpIntegrationId = apigw.createIntegration(b -> b.apiId(httpApiId)
                    .integrationType(IntegrationType.HTTP_PROXY).integrationMethod("ANY")
                    .integrationUri(backendUrl + "/http").payloadFormatVersion("1.0"))
                    .integrationId();
            apigw.createRoute(b -> b.apiId(httpApiId).routeKey("$default")
                    .target("integrations/" + httpIntegrationId));

            for (String domain : new String[] {ROOT_DOMAIN, KEYED_DOMAIN, HTTP_DOMAIN}) {
                apigw.createDomainName(b -> b.domainName(domain).domainNameConfigurations(
                        DomainNameConfiguration.builder().certificateArn(CERTIFICATE).endpointType("REGIONAL")
                                .build()));
            }
            apigw.createApiMapping(b -> b.domainName(ROOT_DOMAIN).apiId(apiId).stage("default"));
            apigw.createApiMapping(b -> b.domainName(KEYED_DOMAIN).apiId(apiId).stage("default")
                    .apiMappingKey("v1"));
            apigw.createApiMapping(b -> b.domainName(KEYED_DOMAIN).apiId(apiId).stage("default")
                    .apiMappingKey("ws"));
            apigw.createApiMapping(b -> b.domainName(HTTP_DOMAIN).apiId(httpApiId).stage("default"));
        }
    }

    @Test
    @Order(10)
    void anUpgradeToADomainMappedAtItsRootReachesTheMappedStage() throws Exception {
        assertReachesTheMappedStage(ROOT_DOMAIN, "/", ROOT_DOMAIN);
    }

    @Test
    @Order(20)
    void anUpgradeToAMappingKeyReachesTheMappedStage() throws Exception {
        assertReachesTheMappedStage(KEYED_DOMAIN, "/v1", KEYED_DOMAIN);
    }

    @Test
    @Order(25)
    void aMappingKeyNamedWsIsNotReadAsThePathForm() throws Exception {
        assertReachesTheMappedStage(KEYED_DOMAIN, "/ws", KEYED_DOMAIN);
    }

    @Test
    @Order(30)
    void anUpgradeToTheDomainsRegionalHostnameReachesTheMappedStage() throws Exception {
        assertReachesTheMappedStage(ROOT_DOMAIN + ".regional.local", "/", ROOT_DOMAIN);
    }

    @Test
    @Order(35)
    void theHostMayCarryAPortAndAnyLetterCase() throws Exception {
        assertReachesTheMappedStage(ROOT_DOMAIN + ":" + baseUri.getPort(), "/", ROOT_DOMAIN);
        assertReachesTheMappedStage(ROOT_DOMAIN.toUpperCase(Locale.ROOT), "/", ROOT_DOMAIN);
    }

    @Test
    @Order(40)
    void anUpgradeToAPathNoMappingCoversIsForbidden() throws Exception {
        assertEquals(403, rejectedStatus(KEYED_DOMAIN, "/v2"));
    }

    @Test
    @Order(50)
    void anUpgradeToADomainMappedToAnHttpApiIsServedByThatApi() throws Exception {
        assertEquals(200, rejectedStatus(HTTP_DOMAIN, "/"));
    }

    @Test
    @Order(999)
    void cleanup() {
        try (ApiGatewayV2Client apigw = apigw()) {
            for (String domain : new String[] {ROOT_DOMAIN, KEYED_DOMAIN, HTTP_DOMAIN}) {
                apigw.deleteDomainName(b -> b.domainName(domain));
            }
            for (String id : new String[] {apiId, httpApiId}) {
                if (id != null) {
                    apigw.deleteApi(b -> b.apiId(id));
                }
            }
        }
    }

    @AfterAll
    static void stopBackend() {
        if (backend != null) {
            backend.stop(0);
        }
    }

    /**
     * Connects to {@code host} at {@code path} and checks the message reaches the mapped stage, with the domain's
     * name as {@code requestContext.domainName}, as AWS gives an event of a connection made through it.
     */
    private void assertReachesTheMappedStage(String host, String path, String domainName) throws Exception {
        EVENTS.clear();
        WebSocketClient client = vertx.createWebSocketClient();
        try {
            WebSocket socket = connect(client, host, path);
            CompletableFuture<String> reply = new CompletableFuture<>();
            socket.textMessageHandler(reply::complete);
            socket.writeTextMessage("{\"action\":\"ping\"}").toCompletionStage().toCompletableFuture()
                    .get(5, TimeUnit.SECONDS);

            assertEquals("pong", reply.get(15, TimeUnit.SECONDS), host + path);
            ForwardedMessage forwarded = EVENTS.poll(5, TimeUnit.SECONDS);
            assertNotNull(forwarded, "The mapped route's integration should receive the message");
            assertEquals("{\"action\":\"ping\"}", forwarded.body());
            assertEquals(apiId, forwarded.apiId());
            assertEquals("default", forwarded.stage());
            assertEquals(domainName, forwarded.domainName());
            socket.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        } finally {
            client.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    /** The status of the response that refused an upgrade, which must not have succeeded. */
    private int rejectedStatus(String host, String path) throws Exception {
        WebSocketClient client = vertx.createWebSocketClient();
        try {
            ExecutionException failure = assertThrows(ExecutionException.class, () -> connect(client, host, path));
            return assertInstanceOf(UpgradeRejectedException.class, failure.getCause()).getStatus();
        } finally {
            client.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    private WebSocket connect(WebSocketClient client, String host, String path) throws Exception {
        return client.connect(new WebSocketConnectOptions().setHost("127.0.0.1").setPort(baseUri.getPort())
                        .setURI(path).addHeader("Host", host))
                .toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    private static void respond(HttpExchange exchange, String body) throws IOException {
        byte[] response = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(200, response.length);
        exchange.getResponseBody().write(response);
        exchange.close();
    }

    private static ApiGatewayV2Client apigw() {
        return AwsTestClients.create(ApiGatewayV2Client.builder(), "test", Region.US_EAST_1);
    }
}
