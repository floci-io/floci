package io.floci.aws.services.apigatewayv2;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.http.ContentType;
import io.restassured.path.xml.XmlPath;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * With IAM enforcement on, a WebSocket SQS integration without {@code credentialsArn} calls SQS only when the
 * queue policy allows apigateway.amazonaws.com to. One with {@code credentialsArn} calls as that role, so the
 * queue policy does not decide it.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class WebSocketSqsPermissionIntegrationTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String SEND = "Action=SendMessage&MessageBody=$context.eventType";

    @TestHTTPResource("/")
    URI baseUri;

    private String apiId;
    private String queue;
    private WebSocket socket;
    private final WebSocketTestSupport.MultiMessageCapture capture = new WebSocketTestSupport.MultiMessageCapture();

    @BeforeEach
    void setUp() {
        queue = "ws-sqs-permission-" + UUID.randomUUID();
        sqs(Map.of("Action", "CreateQueue", "QueueName", queue));
        apiId = create("/v2/apis", Map.of("name", "ws-sqs-permission", "protocolType", "WEBSOCKET",
                "routeSelectionExpression", "$request.body.action"), "apiId");
        create("/v2/apis/" + apiId + "/stages", Map.of("stageName", "dev"), "stageName");
    }

    @AfterEach
    void tearDown() throws Exception {
        if (socket != null && !socket.isOutputClosed()) {
            socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(5, TimeUnit.SECONDS);
        }
        signed("apigateway").when().delete("/v2/apis/" + apiId);
        sqs(Map.of("Action", "DeleteQueue", "QueueUrl", queueUrl(queue)));
    }

    @Test
    void queueWithoutAPolicyRefusesTheSend() throws Exception {
        route("$default", SEND, null);

        assertInternalServerError();
        assertNull(receiveBody());
    }

    @Test
    void grantForTheRouteAllowsTheSend() throws Exception {
        route("$default", SEND, null);
        allow("sqs:SendMessage", sourceArn(apiId, "dev/$default"));

        send();

        assertEquals("MESSAGE", awaitBody());
    }

    @Test
    void grantForAnotherApiDoesNotCoverThisOne() throws Exception {
        route("$default", SEND, null);
        allow("sqs:SendMessage", sourceArn("otherapi", "*"));

        assertInternalServerError();
        assertNull(receiveBody());
    }

    @Test
    void batchSendIsAuthorizedAsSendMessage() throws Exception {
        route("$default", "Action=SendMessageBatch&SendMessageBatchRequestEntry.1.Id=a"
                + "&SendMessageBatchRequestEntry.1.MessageBody=$context.eventType", null);
        allow("sqs:SendMessage", sourceArn(apiId, "*"));

        send();

        assertEquals("MESSAGE", awaitBody());
    }

    @Test
    void sendGrantDoesNotCoverAnotherAction() throws Exception {
        sqs(Map.of("Action", "SendMessage", "QueueUrl", queueUrl(queue), "MessageBody", "kept"));
        route("$default", "Action=PurgeQueue", null);
        allow("sqs:SendMessage", sourceArn(apiId, "*"));

        assertInternalServerError();
        assertEquals("kept", awaitBody());
    }

    @Test
    void explicitQueueUrlIsDecidedByThatQueuesPolicy() throws Exception {
        route("$default", SEND + "&QueueUrl=$util.urlEncode('" + queueUrl("missing-" + queue) + "')", null);
        allow("sqs:SendMessage", sourceArn(apiId, "*"));

        assertInternalServerError();
        assertNull(receiveBody());
    }

    @Test
    void queuePolicyDoesNotGrantActionsOnOtherQueues() throws Exception {
        route("$default", "Action=CreateQueue&QueueName=created-" + queue, null);
        allow("sqs:*", sourceArn(apiId, "*"));

        assertInternalServerError();
    }

    @Test
    void getQueueUrlIsDecidedByThePolicyOfTheQueueItNames() throws Exception {
        route("$default", "Action=GetQueueUrl&QueueName=" + queue, null, "$input.body");
        allow("sqs:GetQueueUrl", sourceArn(apiId, "*"));

        send();

        String reply = capture.getNextMessage(10, TimeUnit.SECONDS);
        assertNotNull(reply, "no reply on the connection");
        assertTrue(reply.contains("<GetQueueUrlResponse"), reply);
        assertTrue(reply.contains(queue), reply);
    }

    @Test
    void getQueueUrlOfAnotherQueueIsNotGrantedByThisQueuesPolicy() throws Exception {
        route("$default", "Action=GetQueueUrl&QueueName=other-" + queue, null);
        allow("sqs:GetQueueUrl", sourceArn(apiId, "*"));

        assertInternalServerError();
    }

    @Test
    void redriveToTheOriginalQueuesIsRefused() throws Exception {
        String source = "redrive-source-" + queue;
        sqs(Map.of("Action", "CreateQueue", "QueueName", source,
                "Attribute.1.Name", "RedrivePolicy", "Attribute.1.Value",
                "{\"deadLetterTargetArn\":\"" + queueArn(queue) + "\",\"maxReceiveCount\":\"1\"}"));
        try {
            route("$default", "Action=StartMessageMoveTask&SourceArn=" + queueArn(queue), null, "$input.body");
            allow("sqs:*", sourceArn(apiId, "*"));

            assertInternalServerError();
        } finally {
            sqs(Map.of("Action", "DeleteQueue", "QueueUrl", queueUrl(source)));
        }
    }

    @Test
    void refusedSendOnConnectRefusesTheUpgrade() {
        route("$connect", SEND, null);

        assertThrows(ExecutionException.class, this::connect);
        assertNull(receiveBody());
    }

    @Test
    void integrationWithCredentialsIsNotDecidedByTheQueuePolicy() throws Exception {
        route("$default", SEND, "arn:aws:iam::" + ACCOUNT + ":role/ws-sqs");

        send();

        assertEquals("MESSAGE", awaitBody());
    }

    private void assertInternalServerError() throws Exception {
        send();
        String reply = capture.getNextMessage(10, TimeUnit.SECONDS);
        assertNotNull(reply, "no error frame on the connection");
        assertEquals("Internal server error", MAPPER.readTree(reply).path("message").asString());
    }

    private void send() throws Exception {
        connect();
        socket.sendText("{\"action\":\"x\"}", true).join();
    }

    private void connect() throws Exception {
        socket = WebSocketTestSupport.connectWebSocket(baseUri, apiId, "dev", capture);
    }

    private void route(String routeKey, String requestTemplate, String credentialsArn) {
        route(routeKey, requestTemplate, credentialsArn, null);
    }

    private void route(String routeKey, String requestTemplate, String credentialsArn, String responseTemplate) {
        Map<String, Object> integration = new HashMap<>(Map.of(
                "integrationType", "AWS", "integrationMethod", "POST",
                "integrationUri", "arn:aws:apigateway:" + REGION + ":sqs:path/" + ACCOUNT + "/" + queue,
                "templateSelectionExpression", "$default",
                "requestTemplates", Map.of("$default", requestTemplate)));
        if (credentialsArn != null) {
            integration.put("credentialsArn", credentialsArn);
        }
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

    private void allow(String action, String sourceArn) {
        String policy = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                "Principal":{"Service":"apigateway.amazonaws.com"},"Action":"%s",
                "Resource":"arn:aws:sqs:%s:%s:%s","Condition":{"ArnLike":{"aws:SourceArn":"%s"}}}]}
                """.formatted(action, REGION, ACCOUNT, queue, sourceArn);
        sqs(Map.of("Action", "SetQueueAttributes", "QueueUrl", queueUrl(queue),
                "Attribute.1.Name", "Policy", "Attribute.1.Value", policy));
    }

    private static String sourceArn(String apiId, String path) {
        return "arn:aws:execute-api:" + REGION + ":" + ACCOUNT + ":" + apiId + "/" + path;
    }

    private static String queueArn(String name) {
        return "arn:aws:sqs:" + REGION + ":" + ACCOUNT + ":" + name;
    }

    private static String queueUrl(String name) {
        return "http://localhost:4566/" + ACCOUNT + "/" + name;
    }

    private String awaitBody() {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            String body = receiveBody();
            if (body != null) {
                return body;
            }
        }
        throw new AssertionError("no message reached " + queue);
    }

    private String receiveBody() {
        return sqs(Map.of("Action", "ReceiveMessage", "WaitTimeSeconds", "1", "QueueUrl", queueUrl(queue)))
                .getString("**.find { it.name() == 'Body' }");
    }

    private static XmlPath sqs(Map<String, String> params) {
        return signed("sqs").contentType("application/x-www-form-urlencoded").formParams(params)
                .when().post("/")
                .then().statusCode(200)
                .extract().xmlPath();
    }

    private static String create(String path, Map<String, Object> body, String idMember) {
        return signed("apigateway").contentType(ContentType.JSON).body(body)
                .when().post(path)
                .then().statusCode(201)
                .extract().path(idMember);
    }

    private static RequestSpecification signed(String service) {
        return given().header("Authorization", "AWS4-HMAC-SHA256 Credential=" + ACCOUNT + "/20260101/" + REGION
                + "/" + service + "/aws4_request, SignedHeaders=host, Signature=test");
    }
}
