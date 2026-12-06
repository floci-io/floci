package io.floci.aws.services.apigatewayv2;

import io.floci.aws.core.common.JacksonConfig;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.path.xml.XmlPath;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.WebSocket;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** WebSocket {@code AWS} integrations whose URI is {@code arn:aws:apigateway:<region>:sqs:path/<account>/<queue>}. */
@QuarkusTest
class WebSocketSqsIntegrationTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String ACCOUNT = "000000000000";
    private static final String OTHER_ACCOUNT = "111111111111";
    private static final String REGION = "us-east-1";
    private static final String MESSAGE = "{\"action\":\"x\",\"hello\":\"a&b=c d+e\"}";
    private static final String SEND = "Action=SendMessage&MessageBody=$util.urlEncode($input.body)";

    @TestHTTPResource("/")
    URI baseUri;

    private String apiId;
    private String queue;
    private WebSocket socket;
    private final WebSocketTestSupport.MultiMessageCapture capture = new WebSocketTestSupport.MultiMessageCapture();

    @BeforeEach
    void setUp() {
        queue = "ws-sqs-" + UUID.randomUUID();
        apiId = create("/v2/apis", Map.of("name", "ws-sqs", "protocolType", "WEBSOCKET",
                "routeSelectionExpression", "$request.body.action"), "apiId");
        create("/v2/apis/" + apiId + "/stages", Map.of("stageName", "dev"), "stageName");
    }

    @AfterEach
    void tearDown() throws Exception {
        if (socket != null && !socket.isOutputClosed()) {
            socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(5, TimeUnit.SECONDS);
        }
        given().when().delete("/v2/apis/" + apiId);
    }

    @Test
    void messageReachesTheQueueExactlyAsSent() throws Exception {
        createQueue(ACCOUNT, REGION, queue);
        route("$default", sqsUri(REGION, ACCOUNT), SEND, null);

        connect().sendText(MESSAGE, true).join();

        assertEquals(MESSAGE, awaitMessage(ACCOUNT, REGION, queue).getString("**.find { it.name() == 'Body' }"));
    }

    @Test
    void messageAttributesCarryTheRequestContext() throws Exception {
        createQueue(ACCOUNT, REGION, queue);
        route("$default", sqsUri(REGION, ACCOUNT), SEND + "&MessageAttribute.1.Name=routeKey"
                + "&MessageAttribute.1.Value.StringValue=$context.routeKey"
                + "&MessageAttribute.1.Value.DataType=String", null);

        connect().sendText(MESSAGE, true).join();

        XmlPath received = awaitMessage(ACCOUNT, REGION, queue);
        assertEquals("routeKey", received.getString("**.find { it.name() == 'MessageAttribute' }.Name"));
        assertEquals("x", received.getString("**.find { it.name() == 'MessageAttribute' }.Value.StringValue"));
    }

    @Test
    void uriRegionSelectsTheQueue() throws Exception {
        createQueue(ACCOUNT, REGION, queue);
        createQueue(ACCOUNT, "us-west-2", queue);
        route("$default", sqsUri("us-west-2", ACCOUNT), SEND, null);

        connect().sendText(MESSAGE, true).join();

        awaitMessage(ACCOUNT, "us-west-2", queue);
        assertTrue(isEmpty(ACCOUNT, REGION, queue));
    }

    @Test
    void uriAccountSelectsTheQueue() throws Exception {
        createQueue(ACCOUNT, REGION, queue);
        createQueue(OTHER_ACCOUNT, REGION, queue);
        route("$default", sqsUri(REGION, OTHER_ACCOUNT), SEND, null);

        connect().sendText(MESSAGE, true).join();

        awaitMessage(OTHER_ACCOUNT, REGION, queue);
        assertTrue(isEmpty(ACCOUNT, REGION, queue));
    }

    @Test
    void queueUrlInTheTemplateWinsOverTheUri() throws Exception {
        String explicit = queue + "-explicit";
        createQueue(ACCOUNT, REGION, queue);
        String explicitUrl = createQueue(ACCOUNT, REGION, explicit);
        route("$default", sqsUri(REGION, ACCOUNT), SEND + "&QueueUrl=$util.urlEncode('" + explicitUrl + "')", null);

        connect().sendText(MESSAGE, true).join();

        awaitMessage(ACCOUNT, REGION, explicit);
        assertTrue(isEmpty(ACCOUNT, REGION, queue));
    }

    @Test
    void responseTemplateSeesTheSqsReply() throws Exception {
        createQueue(ACCOUNT, REGION, queue);
        route("$default", sqsUri(REGION, ACCOUNT), SEND, "connection $context.connectionId: $input.body");

        connect().sendText(MESSAGE, true).join();

        String reply = capture.getNextMessage(10, TimeUnit.SECONDS);
        assertNotNull(reply, "no reply on the connection");
        assertTrue(reply.contains("<SendMessageResponse"), reply);
        assertFalse(reply.contains("$context"), reply);
    }

    @Test
    void connectRouteSendsToTheQueueAndCompletesTheUpgrade() throws Exception {
        createQueue(ACCOUNT, REGION, queue);
        route("$connect", sqsUri(REGION, ACCOUNT), "Action=SendMessage&MessageBody=$context.eventType", null);

        connect();

        assertEquals("CONNECT", awaitMessage(ACCOUNT, REGION, queue).getString("**.find { it.name() == 'Body' }"));
    }

    @Test
    void connectRouteToAMissingQueueRefusesTheUpgrade() {
        route("$connect", sqsUri(REGION, ACCOUNT), "Action=SendMessage&MessageBody=$context.eventType", null);

        assertThrows(ExecutionException.class, this::connect);
    }

    @Test
    void templateWithoutAnActionAnswersWithAnError() throws Exception {
        createQueue(ACCOUNT, REGION, queue);
        route("$default", sqsUri(REGION, ACCOUNT), "MessageBody=hi", null);

        assertInternalServerError();
        assertTrue(isEmpty(ACCOUNT, REGION, queue));
    }

    @Test
    void unsupportedServiceAnswersWithAnError() throws Exception {
        route("$default", "arn:aws:apigateway:us-east-1:dynamodb:action/PutItem", "{}", null);

        assertInternalServerError();
    }

    private void assertInternalServerError() throws Exception {
        connect().sendText(MESSAGE, true).join();
        String reply = capture.getNextMessage(10, TimeUnit.SECONDS);
        assertNotNull(reply, "no error frame on the connection");
        JsonNode error = MAPPER.readTree(reply);
        assertEquals("Internal server error", error.path("message").asString());
    }

    private WebSocket connect() throws Exception {
        socket = WebSocketTestSupport.connectWebSocket(baseUri, apiId, "dev", capture);
        return socket;
    }

    private String sqsUri(String region, String account) {
        return "arn:aws:apigateway:" + region + ":sqs:path/" + account + "/" + queue;
    }

    private void route(String routeKey, String uri, String requestTemplate, String responseTemplate) {
        Map<String, Object> integration = new HashMap<>(Map.of(
                "integrationType", "AWS", "integrationMethod", "POST", "integrationUri", uri,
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

    private static XmlPath awaitMessage(String account, String region, String queueName) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            XmlPath received = receive(account, region, queueName);
            if (received.getString("**.find { it.name() == 'Body' }") != null) {
                return received;
            }
        }
        throw new AssertionError("no message reached " + queueName + " in " + account + " " + region);
    }

    private static boolean isEmpty(String account, String region, String queueName) {
        return receive(account, region, queueName).getString("**.find { it.name() == 'Body' }") == null;
    }

    private static XmlPath receive(String account, String region, String queueName) {
        return sqs(account, region, Map.of("Action", "ReceiveMessage", "MessageAttributeName.1", "All",
                "WaitTimeSeconds", "1", "QueueUrl", "http://localhost:4566/" + account + "/" + queueName));
    }

    private static String createQueue(String account, String region, String queueName) {
        return sqs(account, region, Map.of("Action", "CreateQueue", "QueueName", queueName))
                .getString("**.find { it.name() == 'QueueUrl' }");
    }

    private static XmlPath sqs(String account, String region, Map<String, String> params) {
        return given()
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=" + account + "/20260101/" + region
                        + "/sqs/aws4_request, SignedHeaders=host, Signature=test")
                .contentType("application/x-www-form-urlencoded")
                .formParams(params)
                .when().post("/")
                .then().statusCode(200)
                .extract().xmlPath();
    }

    private static String create(String path, Map<String, Object> body, String idMember) {
        return given().contentType(ContentType.JSON).body(body)
                .when().post(path)
                .then().statusCode(201)
                .extract().path(idMember);
    }
}
