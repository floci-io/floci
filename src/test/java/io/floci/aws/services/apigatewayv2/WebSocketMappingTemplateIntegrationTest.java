package io.floci.aws.services.apigatewayv2;

import com.sun.net.httpserver.HttpServer;
import io.floci.aws.core.common.JacksonConfig;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * What a WebSocket integration's mapping templates see: {@code $input} is the message and
 * {@code $context} the route's request context, never the Lambda proxy event that carries both.
 */
@QuarkusTest
class WebSocketMappingTemplateIntegrationTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String MESSAGE = "{\"action\":\"x\",\"hello\":\"world\"}";

    @TestHTTPResource("/")
    URI baseUri;

    private final BlockingQueue<String> received = new LinkedBlockingQueue<>();
    private HttpServer backend;
    private String apiId;
    private WebSocket socket;

    @BeforeEach
    void setUp() throws IOException {
        backend = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        backend.createContext("/", exchange -> {
            received.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] body = "{\"from\":\"backend\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        backend.start();

        apiId = create("/v2/apis", Map.of("name", "ws-mapping-template", "protocolType", "WEBSOCKET",
                "routeSelectionExpression", "$request.body.action"), "apiId");
        create("/v2/apis/" + apiId + "/stages", Map.of("stageName", "dev"), "stageName");
    }

    @AfterEach
    void tearDown() throws Exception {
        if (socket != null && !socket.isOutputClosed()) {
            socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(5, TimeUnit.SECONDS);
        }
        given().when().delete("/v2/apis/" + apiId);
        backend.stop(0);
    }

    @Test
    void inputBodyIsTheMessageAsSent() throws Exception {
        route("$default", "$util.urlEncode($input.body)", null);

        send(MESSAGE);

        assertEquals("%7B%22action%22%3A%22x%22%2C%22hello%22%3A%22world%22%7D", nextRequest());
    }

    @Test
    void inputPathsResolveAgainstTheMessage() throws Exception {
        route("$default", "$input.json('$.hello') $input.path('$.hello')", null);

        send(MESSAGE);

        assertEquals("\"world\" world", nextRequest());
    }

    @Test
    void inputBodyIsANonJsonMessageAsSent() throws Exception {
        route("$default", "[$input.body]", null);

        send("plain text");

        assertEquals("[plain text]", nextRequest());
    }

    @Test
    void inputBodyIsTheBase64OfABinaryMessage() throws Exception {
        route("$default", "[$input.body]", null);
        byte[] frame = {1, 2, 3, (byte) 0xff};

        connect(new WebSocketTestSupport.MultiMessageCapture()).sendBinary(ByteBuffer.wrap(frame), true).join();

        assertEquals("[" + Base64.getEncoder().encodeToString(frame) + "]", nextRequest());
    }

    @Test
    void contextCarriesTheMessageRequestContext() throws Exception {
        route("$default", """
                {"connectionId":"$context.connectionId","routeKey":"$context.routeKey",\
                "eventType":"$context.eventType","apiId":"$context.apiId","stage":"$context.stage",\
                "requestId":"$context.requestId","extendedRequestId":"$context.extendedRequestId",\
                "messageId":"$context.messageId",\
                "connectedAt":"$context.connectedAt","requestTimeEpoch":"$context.requestTimeEpoch",\
                "requestTime":"$context.requestTime","domainName":"$context.domainName",\
                "sourceIp":"$context.identity.sourceIp","userAgent":"$context.identity.userAgent"}""", null);

        send(MESSAGE);

        JsonNode context = MAPPER.readTree(nextRequest());
        assertEquals("x", context.path("routeKey").asString());
        assertEquals("MESSAGE", context.path("eventType").asString());
        assertEquals(apiId, context.path("apiId").asString());
        assertEquals("dev", context.path("stage").asString());
        assertEquals("127.0.0.1", context.path("sourceIp").asString());
        context.properties().forEach(member -> {
            assertFalse(member.getValue().asString().isEmpty(), member.getKey() + " is empty");
            assertFalse(member.getValue().asString().startsWith("$"), member.getKey() + " was left unresolved");
        });
    }

    @Test
    void responseTemplateSeesTheBackendReplyAndTheSameContext() throws Exception {
        route("$default", "$context.connectionId", """
                {"reply":$input.body,"connectionId":"$context.connectionId","stage":"$context.stage"}""");

        JsonNode reply = MAPPER.readTree(sendAndAwaitReply(MESSAGE));

        assertEquals("backend", reply.path("reply").path("from").asString());
        assertEquals("dev", reply.path("stage").asString());
        assertEquals(nextRequest(), reply.path("connectionId").asString());
    }

    @Test
    void connectRouteHasAnEmptyInputAndItsOwnContext() throws Exception {
        route("$connect", "[$input.body] $context.eventType $context.routeKey $context.stage", null);

        connect(new WebSocketTestSupport.MultiMessageCapture());

        assertEquals("[] CONNECT $connect dev", nextRequest());
    }

    @Test
    void disconnectRouteHasAnEmptyInputAndItsOwnContext() throws Exception {
        route("$disconnect", "[$input.body] $context.eventType $context.routeKey $context.stage", null);

        connect(new WebSocketTestSupport.MultiMessageCapture()).sendClose(WebSocket.NORMAL_CLOSURE, "done").get(5, TimeUnit.SECONDS);

        assertEquals("[] DISCONNECT $disconnect dev", nextRequest());
    }

    private void route(String routeKey, String requestTemplate, String responseTemplate) {
        Map<String, Object> integration = new HashMap<>(Map.of(
                "integrationType", "HTTP", "integrationMethod", "POST",
                "integrationUri", "http://127.0.0.1:" + backend.getAddress().getPort() + "/",
                "templateSelectionExpression", "$default",
                "requestTemplates", Map.of("$default", requestTemplate)));
        if (responseTemplate != null) {
            integration.put("responseTemplates", Map.of("$default", responseTemplate));
        }
        String integrationId = create("/v2/apis/" + apiId + "/integrations", integration, "integrationId");
        Map<String, Object> route = new HashMap<>(
                Map.of("routeKey", routeKey, "target", "integrations/" + integrationId));
        if (responseTemplate != null) {
            route.put("routeResponseSelectionExpression", "$default");
        }
        create("/v2/apis/" + apiId + "/routes", route, "routeId");
    }

    private void send(String message) throws Exception {
        connect(new WebSocketTestSupport.MultiMessageCapture()).sendText(message, true).join();
    }

    private WebSocket connect(WebSocketTestSupport.MultiMessageCapture capture) throws Exception {
        socket = WebSocketTestSupport.connectWebSocket(baseUri, apiId, "dev", capture);
        return socket;
    }

    private String sendAndAwaitReply(String message) throws Exception {
        WebSocketTestSupport.MultiMessageCapture capture = new WebSocketTestSupport.MultiMessageCapture();
        connect(capture).sendText(message, true).join();
        String reply = capture.getNextMessage(10, TimeUnit.SECONDS);
        assertNotNull(reply, "no reply on the connection");
        return reply;
    }

    private String nextRequest() throws InterruptedException {
        String request = received.poll(10, TimeUnit.SECONDS);
        assertNotNull(request, "the backend received no request");
        return request;
    }

    private static String create(String path, Map<String, Object> body, String idMember) {
        return given().contentType(ContentType.JSON).body(body)
                .when().post(path)
                .then().statusCode(201)
                .extract().path(idMember);
    }
}
