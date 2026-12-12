package io.floci.aws.services.apigatewayv2;

import com.sun.net.httpserver.HttpServer;
import io.floci.aws.config.ProxyPeerAddresses;
import io.floci.aws.config.ProxyPeerRegistrations;
import io.floci.aws.core.common.JacksonConfig;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.vertx.core.net.SocketAddress;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * The address a WebSocket connection was made from, as its {@code $connect} event, its {@code @connections} identity
 * and its authorizer's {@code aws:SourceIp} see it. With TLS on, Floci's TLS proxy relays every connection to
 * Quarkus from loopback and records the client it accepted; a test registers that record as the proxy does, for the
 * connection it opens, and a connection with no record is a direct one.
 */
@QuarkusTest
class WebSocketRequestSourceAddressIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    // Documentation addresses (RFC 5737): no real connection of the test has them.
    private static final String CLIENT = "198.51.100.7";
    private static final String OTHER_CLIENT = "198.51.100.8";
    // What every upgrade claims to be forwarded for, which no address the tests expect matches.
    private static final String FORWARDED_FOR = "203.0.113.9";

    @TestHTTPResource("/")
    URI baseUri;

    @Inject
    ProxyPeerAddresses peers;

    private final BlockingQueue<String> received = new LinkedBlockingQueue<>();
    private final List<Socket> sockets = new ArrayList<>();
    private HttpServer backend;
    private String apiId;
    private String functionName;

    @BeforeEach
    void setUp() throws IOException {
        backend = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        backend.createContext("/", exchange -> {
            received.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        backend.start();
        apiId = WebSocketTestSupport.create(ACCOUNT, REGION, "/v2/apis", Map.of("name", "ws-source-address",
                "protocolType", "WEBSOCKET", "routeSelectionExpression", "$request.body.action"), "apiId");
        WebSocketTestSupport.create(ACCOUNT, REGION, "/v2/apis/" + apiId + "/stages", Map.of("stageName", "dev"),
                "stageName");
    }

    @AfterEach
    void tearDown() throws Exception {
        for (Socket socket : sockets) {
            socket.close();
        }
        given().when().delete("/v2/apis/" + apiId);
        if (functionName != null) {
            WebSocketTestSupport.deleteFunctions(functionName);
        }
        backend.stop(0);
    }

    @Test
    void aClientThroughTheTlsProxyHasItsAddressInTheConnectEventAndTheConnection() throws Exception {
        connectRoute(null);

        assertEquals("HTTP/1.1 101 Switching Protocols", upgradeAs(CLIENT));

        JsonNode event = connectEvent();
        assertEquals(CLIENT, event.path("sourceIp").asString());
        assertEquals(CLIENT, connectionSourceIp(event.path("connectionId").asString()));
    }

    @Test
    void aDirectConnectionHasItsOwnAddress() throws Exception {
        connectRoute(null);

        assertEquals("HTTP/1.1 101 Switching Protocols", upgradeAs(null));

        JsonNode event = connectEvent();
        assertEquals("127.0.0.1", event.path("sourceIp").asString());
        assertEquals("127.0.0.1", connectionSourceIp(event.path("connectionId").asString()));
    }

    /**
     * The authorizer allows only {@link #CLIENT}'s address and hands back the address its own event carried: the
     * client the proxy accepted connects, another client through the proxy and a direct connection are refused.
     */
    @Test
    void theAuthorizerPolicyDecidesOnTheAddressOfTheClientTheProxyAccepted() throws Exception {
        functionName = "ws-source-address-auth-" + UUID.randomUUID().toString().substring(0, 8);
        given().contentType(ContentType.JSON)
                .body(Map.of("FunctionName", functionName, "Runtime", "nodejs20.x",
                        "Role", "arn:aws:iam::" + ACCOUNT + ":role/lambda-role", "Handler", "index.handler",
                        "Timeout", 30, "Code", Map.of("ZipFile", WebSocketTestSupport.createLambdaZip("""
                                exports.handler = async (event) => ({
                                    principalId: "user",
                                    policyDocument: {
                                        Version: "2012-10-17",
                                        Statement: [{ Action: "execute-api:Invoke", Effect: "Allow",
                                            Resource: event.methodArn,
                                            Condition: { IpAddress: { "aws:SourceIp": "%s/32" } } }]
                                    },
                                    context: { sourceIp: event.requestContext.identity.sourceIp }
                                });
                                """.formatted(CLIENT)))))
                .when().post("/2015-03-31/functions")
                .then().statusCode(201);
        String authorizerId = WebSocketTestSupport.create(ACCOUNT, REGION, "/v2/apis/" + apiId + "/authorizers",
                Map.of("name", "source-address", "authorizerType", "REQUEST", "authorizerUri",
                        "arn:aws:lambda:" + REGION + ":" + ACCOUNT + ":function:" + functionName + "/invocations"),
                "authorizerId");
        connectRoute(authorizerId);

        assertEquals("HTTP/1.1 101 Switching Protocols", upgradeAs(CLIENT));
        JsonNode event = connectEvent();
        assertEquals(CLIENT, event.path("authorizerSourceIp").asString());
        assertEquals(CLIENT, event.path("sourceIp").asString());

        assertEquals("HTTP/1.1 403 Forbidden", upgradeAs(OTHER_CLIENT));
        assertEquals("HTTP/1.1 403 Forbidden", upgradeAs(null));
        assertNull(received.poll(1, TimeUnit.SECONDS), "a refused connection reached the $connect integration");
    }

    /**
     * Routes {@code $connect} to an HTTP integration that posts what its event carries to the backend, behind the
     * {@code REQUEST} authorizer {@code authorizerId} when it is not null.
     */
    private void connectRoute(String authorizerId) {
        String integrationId = WebSocketTestSupport.create(ACCOUNT, REGION, "/v2/apis/" + apiId + "/integrations",
                Map.of("integrationType", "HTTP", "integrationMethod", "POST",
                        "integrationUri", "http://127.0.0.1:" + backend.getAddress().getPort() + "/",
                        "templateSelectionExpression", "$default",
                        "requestTemplates", Map.of("$default", """
                                {"connectionId":"$context.connectionId","sourceIp":"$context.identity.sourceIp",\
                                "authorizerSourceIp":"$context.authorizer.sourceIp"}""")),
                "integrationId");
        Map<String, Object> route = authorizerId == null
                ? Map.of("routeKey", "$connect", "target", "integrations/" + integrationId)
                : Map.of("routeKey", "$connect", "target", "integrations/" + integrationId,
                        "authorizationType", "CUSTOM", "authorizerId", authorizerId);
        WebSocketTestSupport.create(ACCOUNT, REGION, "/v2/apis/" + apiId + "/routes", route, "routeId");
    }

    /**
     * Opens a connection to the stage and sends the upgrade, as Floci's TLS proxy would carry it for {@code client},
     * or directly when {@code client} is null, claiming in {@code X-Forwarded-For} to be {@link #FORWARDED_FOR}, and
     * returns the response's status line. The connection stays open
     * until the test ends.
     */
    private String upgradeAs(String client) throws IOException {
        Socket socket = new Socket();
        sockets.add(socket);
        socket.bind(new InetSocketAddress("127.0.0.1", 0));
        SocketAddress proxyEnd = SocketAddress.inetSocketAddress(socket.getLocalPort(), "127.0.0.1");
        SocketAddress quarkus = SocketAddress.inetSocketAddress(baseUri.getPort(), "127.0.0.1");
        Runnable unregister = client == null ? () -> { }
                : ProxyPeerRegistrations.register(peers, proxyEnd, quarkus,
                        SocketAddress.inetSocketAddress(40000, client));
        try {
            socket.connect(new InetSocketAddress("127.0.0.1", baseUri.getPort()), 5000);
            socket.setSoTimeout(60000);
            String upgrade = "GET /ws/" + apiId + "/dev HTTP/1.1\r\nHost: 127.0.0.1:" + baseUri.getPort() + "\r\n"
                    + "Upgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Version: 13\r\n"
                    + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nX-Forwarded-For: " + FORWARDED_FOR + "\r\n\r\n";
            socket.getOutputStream().write(upgrade.getBytes(StandardCharsets.US_ASCII));
            return new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII))
                    .readLine();
        } finally {
            unregister.run();
        }
    }

    private JsonNode connectEvent() throws Exception {
        String event = received.poll(10, TimeUnit.SECONDS);
        assertNotNull(event, "the $connect integration received no request");
        return MAPPER.readTree(event);
    }

    private String connectionSourceIp(String connectionId) {
        return given().when().get("/execute-api/" + apiId + "/dev/@connections/" + connectionId)
                .then().statusCode(200)
                .extract().path("identity.sourceIp");
    }
}
