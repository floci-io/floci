package io.floci.aws.services.apigatewayv2;

import io.floci.aws.core.common.JacksonConfig;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * WebSocket {@code AWS} integrations whose URI names a service action, {@code sns:action/Publish} or
 * {@code sqs:action/SendMessage}: a query-protocol request built from the form a template renders and the query
 * string the request parameters map, or the action's JSON request, on a message route and on {@code $connect}.
 */
@QuarkusTest
class WebSocketAwsServiceIntegrationTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String MESSAGE = "{\"action\":\"x\",\"text\":\"hello & welcome\"}";
    private static final String PUBLISH = "arn:aws:apigateway:" + REGION + ":sns:action/Publish";
    private static final String SEND_MESSAGE = "arn:aws:apigateway:" + REGION + ":sqs:action/SendMessage";
    private static final String FORM = "'application/x-www-form-urlencoded'";

    @TestHTTPResource("/")
    URI baseUri;

    private String apiId;
    private String queue;
    private String queueUrl;
    private String topicArn;
    private WebSocket socket;
    private final WebSocketTestSupport.MultiMessageCapture capture = new WebSocketTestSupport.MultiMessageCapture();

    @BeforeEach
    void setUp() {
        queue = "ws-service-" + UUID.randomUUID();
        queueUrl = query("sqs", Map.of("Action", "CreateQueue", "QueueName", queue))
                .getString("**.find { it.name() == 'QueueUrl' }");
        apiId = WebSocketTestSupport.create(ACCOUNT, REGION, "/v2/apis", Map.of("name", "ws-service",
                "protocolType", "WEBSOCKET", "routeSelectionExpression", "$request.body.action"), "apiId");
        WebSocketTestSupport.create(ACCOUNT, REGION, "/v2/apis/" + apiId + "/stages", Map.of("stageName", "dev"),
                "stageName");
    }

    @AfterEach
    void tearDown() throws Exception {
        if (socket != null && !socket.isOutputClosed()) {
            socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(5, TimeUnit.SECONDS);
        }
        given().when().delete("/v2/apis/" + apiId);
        if (topicArn != null) {
            query("sns", Map.of("Action", "DeleteTopic", "TopicArn", topicArn));
        }
        query("sqs", Map.of("Action", "DeleteQueue", "QueueUrl", queueUrl));
    }

    @Test
    void publishTakesItsParametersFromTheQuerystringMappings() throws Exception {
        String topicArn = topicSubscribedByTheQueue();
        Map<String, String> parameters = new LinkedHashMap<>();
        parameters.put("integration.request.querystring.TopicArn", "'" + topicArn + "'");
        parameters.put("integration.request.querystring.Message", "route.request.body.text");
        route("$default", PUBLISH, parameters, null, null);

        connect().sendText(MESSAGE, true).join();

        assertEquals("hello & welcome", MAPPER.readTree(awaitBody()).path("Message").asString());
    }

    @Test
    void publishSendsTheFormATemplateRenders() throws Exception {
        String topicArn = topicSubscribedByTheQueue();
        route("$default", PUBLISH, Map.of("integration.request.header.Content-Type", FORM),
                "TopicArn=$util.urlEncode('" + topicArn + "')&Message=$util.urlEncode($input.body)", null);

        connect().sendText(MESSAGE, true).join();

        assertEquals(MESSAGE, MAPPER.readTree(awaitBody()).path("Message").asString());
    }

    @Test
    void sendMessageSendsTheJsonRequestATemplateRenders() throws Exception {
        route("$default", SEND_MESSAGE, Map.of(),
                "{\"QueueUrl\":\"" + queueUrl + "\",\"MessageBody\":\"$util.escapeJavaScript($input.body)\"}", null);

        connect().sendText(MESSAGE, true).join();

        assertEquals(MESSAGE, awaitBody());
    }

    @Test
    void connectAndMessageRoutesRenderTheConnectionsContext() throws Exception {
        Map<String, String> parameters = new LinkedHashMap<>();
        parameters.put("integration.request.header.Content-Type", FORM);
        parameters.put("integration.request.querystring.QueueUrl", "'" + queueUrl + "'");
        parameters.put("integration.request.querystring.MessageAttribute.1.Name", "'eventType'");
        parameters.put("integration.request.querystring.MessageAttribute.1.Value.DataType", "'String'");
        parameters.put("integration.request.querystring.MessageAttribute.1.Value.StringValue", "context.eventType");
        route("$connect", SEND_MESSAGE, parameters, "MessageBody=connect:$context.connectionId", null);
        route("$default", SEND_MESSAGE, parameters, "MessageBody=message:$context.connectionId", null);

        connect().sendText(MESSAGE, true).join();

        Map<String, String> eventTypes = new HashMap<>();
        Map<String, String> connections = new HashMap<>();
        for (int i = 0; i < 2; i++) {
            XmlPath received = awaitMessage();
            String[] body = received.getString("**.find { it.name() == 'Body' }").split(":", 2);
            connections.put(body[0], body[1]);
            eventTypes.put(body[0],
                    received.getString("**.find { it.name() == 'MessageAttribute' }.Value.StringValue"));
        }
        assertEquals(Map.of("connect", "CONNECT", "message", "MESSAGE"), eventTypes);
        String connectionId = connections.get("connect");
        assertFalse(connectionId.isBlank() || connectionId.contains("$context"), connectionId);
        assertEquals(connectionId, connections.get("message"));
    }

    @Test
    void connectRouteMapsTheHandshakesQueryStringAndHeaders() throws Exception {
        Map<String, String> parameters = new LinkedHashMap<>();
        parameters.put("integration.request.querystring.QueueUrl", "'" + queueUrl + "'");
        parameters.put("integration.request.querystring.MessageBody", "route.request.querystring.token");
        parameters.put("integration.request.querystring.MessageAttribute.1.Name", "'client'");
        parameters.put("integration.request.querystring.MessageAttribute.1.Value.DataType", "'String'");
        parameters.put("integration.request.querystring.MessageAttribute.1.Value.StringValue",
                "route.request.header.x-client");
        route("$connect", SEND_MESSAGE, parameters, null, null);

        socket = HttpClient.newHttpClient().newWebSocketBuilder().header("X-Client", "cli-1")
                .buildAsync(URI.create(WebSocketTestSupport.buildWsUrl(baseUri, apiId, "dev") + "?token=t-42"),
                        capture)
                .get(60, TimeUnit.SECONDS);

        XmlPath received = awaitMessage();
        assertEquals("t-42", received.getString("**.find { it.name() == 'Body' }"));
        assertEquals("cli-1", received.getString("**.find { it.name() == 'MessageAttribute' }.Value.StringValue"));
    }

    @Test
    void disconnectRouteRendersItsContext() throws Exception {
        Map<String, String> parameters = new LinkedHashMap<>();
        parameters.put("integration.request.header.Content-Type", FORM);
        parameters.put("integration.request.querystring.QueueUrl", "'" + queueUrl + "'");
        parameters.put("integration.request.querystring.MessageAttribute.1.Name", "'eventType'");
        parameters.put("integration.request.querystring.MessageAttribute.1.Value.DataType", "'String'");
        parameters.put("integration.request.querystring.MessageAttribute.1.Value.StringValue", "context.eventType");
        route("$disconnect", SEND_MESSAGE, parameters, "MessageBody=$context.routeKey:$context.connectionId", null);

        connect().sendClose(WebSocket.NORMAL_CLOSURE, "done").get(5, TimeUnit.SECONDS);

        XmlPath received = awaitMessage();
        String[] body = received.getString("**.find { it.name() == 'Body' }").split(":", 2);
        assertEquals("$disconnect", body[0]);
        assertFalse(body[1].isBlank() || body[1].contains("$context"), body[1]);
        assertEquals("DISCONNECT", received.getString("**.find { it.name() == 'MessageAttribute' }.Value.StringValue"));
    }

    @Test
    void withoutATemplateTheMessageIsTheRequest() throws Exception {
        route("$default", SEND_MESSAGE, Map.of(), null, null);
        String message = "{\"action\":\"x\",\"QueueUrl\":\"" + queueUrl + "\",\"MessageBody\":\"as sent\"}";

        connect().sendText(message, true).join();

        assertEquals("as sent", awaitBody());
    }

    @Test
    void aFormActionInTheMessageDoesNotReplaceTheUrisAction() throws Exception {
        String topicArn = topicSubscribedByTheQueue();
        route("$default", PUBLISH, Map.of("integration.request.header.Content-Type", FORM), null, null);

        connect().sendText("Action=DeleteTopic&TopicArn=" + topicArn + "&Message=published", true).join();

        assertEquals("published", MAPPER.readTree(awaitBody()).path("Message").asString());
    }

    @Test
    void aJsonReplyReachesTheResponseTemplateAsJson() throws Exception {
        String parameter = "/" + queue;
        route("$default", "arn:aws:apigateway:" + REGION + ":ssm:action/PutParameter", Map.of(),
                "{\"Name\":\"" + parameter + "\",\"Value\":\"v\",\"Type\":\"String\"}", "$input.body");
        try {
            connect().sendText(MESSAGE, true).join();

            String reply = capture.getNextMessage(10, TimeUnit.SECONDS);
            assertNotNull(reply, "no reply on the connection");
            assertEquals(1, MAPPER.readTree(reply).path("Version").asInt(), reply);
        } finally {
            given().header("Authorization", "AWS4-HMAC-SHA256 Credential=" + ACCOUNT + "/20260101/" + REGION
                            + "/ssm/aws4_request, SignedHeaders=host, Signature=test")
                    .contentType("application/x-amz-json-1.1").header("X-Amz-Target", "AmazonSSM.DeleteParameter")
                    .body(("{\"Name\":\"" + parameter + "\"}").getBytes(StandardCharsets.UTF_8))
                    .when().post("/");
        }
    }

    @Test
    void aFailedCallAnswersAOneWayRouteToo() throws Exception {
        route("$default", "arn:aws:apigateway:" + REGION + ":sqs:path/" + ACCOUNT + "/missing-" + queue, Map.of(),
                "Action=SendMessage&MessageBody=$util.urlEncode($input.body)", null);

        connect().sendText(MESSAGE, true).join();

        String reply = capture.getNextMessage(10, TimeUnit.SECONDS);
        assertNotNull(reply, "no error frame on the connection");
        assertEquals("Internal server error", MAPPER.readTree(reply).path("message").asString(), reply);
    }

    @Test
    void aFailedCallAnswersATwoWayRouteWithAnInternalServerError() throws Exception {
        route("$default", "arn:aws:apigateway:" + REGION + ":sqs:path/" + ACCOUNT + "/missing-" + queue, Map.of(),
                "Action=SendMessage&MessageBody=$util.urlEncode($input.body)", "$input.body");

        connect().sendText(MESSAGE, true).join();

        String reply = capture.getNextMessage(10, TimeUnit.SECONDS);
        assertNotNull(reply, "no reply on the connection");
        JsonNode error = MAPPER.readTree(reply);
        assertEquals("Internal server error", error.path("message").asString(), reply);
        assertTrue(error.has("connectionId") && error.has("requestId"), reply);
    }

    @Test
    void aPublishToAMissingTopicAnswersWithAnInternalServerError() throws Exception {
        route("$default", PUBLISH, Map.of("integration.request.querystring.TopicArn",
                "'arn:aws:sns:" + REGION + ":" + ACCOUNT + ":missing-" + queue + "'",
                "integration.request.querystring.Message", "'hi'"), null, "$input.body");

        connect().sendText(MESSAGE, true).join();

        String reply = capture.getNextMessage(10, TimeUnit.SECONDS);
        assertNotNull(reply, "no reply on the connection");
        assertEquals("Internal server error", MAPPER.readTree(reply).path("message").asString(), reply);
        assertTrue(isEmpty());
    }

    /**
     * A topic the test's queue subscribes to, so a message published to it can be read back; deleted after the
     * test.
     */
    private String topicSubscribedByTheQueue() {
        topicArn = query("sns", Map.of("Action", "CreateTopic", "Name", queue))
                .getString("**.find { it.name() == 'TopicArn' }");
        query("sns", Map.of("Action", "Subscribe", "TopicArn", topicArn, "Protocol", "sqs",
                "Endpoint", "arn:aws:sqs:" + REGION + ":" + ACCOUNT + ":" + queue));
        return topicArn;
    }

    private WebSocket connect() throws Exception {
        socket = WebSocketTestSupport.connectWebSocket(baseUri, apiId, "dev", capture);
        return socket;
    }

    private void route(String routeKey, String uri, Map<String, String> requestParameters, String requestTemplate,
                       String responseTemplate) {
        WebSocketTestSupport.createAwsRoute(ACCOUNT, REGION, apiId, routeKey, uri, null, requestParameters,
                requestTemplate, responseTemplate);
    }

    private String awaitBody() {
        return awaitMessage().getString("**.find { it.name() == 'Body' }");
    }

    private XmlPath awaitMessage() {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            XmlPath received = receive();
            if (received.getString("**.find { it.name() == 'Body' }") != null) {
                return received;
            }
        }
        throw new AssertionError("no message reached " + queue);
    }

    private boolean isEmpty() {
        return receive().getString("**.find { it.name() == 'Body' }") == null;
    }

    private XmlPath receive() {
        XmlPath received = query("sqs", Map.of("Action", "ReceiveMessage", "MessageAttributeName.1", "All",
                "WaitTimeSeconds", "1", "QueueUrl", queueUrl));
        String receipt = received.getString("**.find { it.name() == 'ReceiptHandle' }");
        if (receipt != null && !receipt.isEmpty()) {
            query("sqs", Map.of("Action", "DeleteMessage", "QueueUrl", queueUrl, "ReceiptHandle", receipt));
        }
        return received;
    }

    private static XmlPath query(String service, Map<String, String> params) {
        return given()
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=" + ACCOUNT + "/20260101/" + REGION
                        + "/" + service + "/aws4_request, SignedHeaders=host, Signature=test")
                .contentType("application/x-www-form-urlencoded")
                .formParams(params)
                .when().post("/")
                .then().statusCode(200)
                .extract().xmlPath();
    }
}
