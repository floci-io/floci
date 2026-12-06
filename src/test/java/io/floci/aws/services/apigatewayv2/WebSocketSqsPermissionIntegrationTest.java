package io.floci.aws.services.apigatewayv2;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.http.ContentType;
import io.restassured.path.xml.XmlPath;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.WebSocket;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * With IAM enforcement on, a WebSocket SQS integration without {@code credentialsArn} calls SQS only when the
 * queue policy allows apigateway.amazonaws.com to. One with {@code credentialsArn} calls as that role, which
 * has to trust API Gateway and be allowed the call.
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

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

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
    void refusedSendOnConnectRefusesTheUpgrade() {
        route("$connect", SEND, null);

        assertThrows(ExecutionException.class, this::connect);
        assertNull(receiveBody());
    }

    @Test
    void roleAllowedToSendSendsWithoutAQueuePolicy() throws Exception {
        String role = createRole("apigateway.amazonaws.com", rolePolicy("sqs:SendMessage", queueArn()));
        route("$default", SEND, role);

        send();

        assertEquals("MESSAGE", awaitBody());
    }

    @Test
    void missingRoleIsRefused() throws Exception {
        route("$default", SEND, "arn:aws:iam::" + ACCOUNT + ":role/missing");

        assertInternalServerError();
        assertNull(receiveBody());
    }

    @Test
    void roleThatDoesNotTrustApiGatewayIsRefused() throws Exception {
        String role = createRole("lambda.amazonaws.com", rolePolicy("sqs:SendMessage", queueArn()));
        route("$default", SEND, role);

        assertInternalServerError();
        assertNull(receiveBody());
    }

    @Test
    void roleWithoutAPermissionIsRefusedWhateverTheQueuePolicyGrantsApiGateway() throws Exception {
        String role = createRole("apigateway.amazonaws.com", rolePolicy("sqs:GetQueueAttributes", queueArn()));
        route("$default", SEND, role);
        allow("sqs:SendMessage", sourceArn(apiId, "*"));

        assertInternalServerError();
        assertNull(receiveBody());
    }

    /**
     * {@code arn:aws:iam::*:user/*} is the caller's identity, and no AWS principal signs a WebSocket frame, so a
     * route naming it sends to no queue that has not been opened to API Gateway.
     */
    @Test
    void callerPassThroughWithoutAQueuePolicyRefusesTheSend() throws Exception {
        route("$default", SEND, "arn:aws:iam::*:user/*");

        assertInternalServerError();
        assertNull(receiveBody());
    }

    /** The same route sends once the queue grants API Gateway, as one with no credentials ARN does. */
    @Test
    void callerPassThroughIsDecidedByTheQueuePolicy() throws Exception {
        route("$default", SEND, "arn:aws:iam::*:user/*");
        allow("sqs:SendMessage", sourceArn(apiId, "dev/$default"));

        send();

        assertEquals("MESSAGE", awaitBody());
    }

    @Test
    void explicitDenyInTheQueuePolicyRefusesAnAllowedRole() throws Exception {
        String role = createRole("apigateway.amazonaws.com", rolePolicy("sqs:SendMessage", queueArn()));
        route("$default", SEND, role);
        setPolicy("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Principal":"*","Action":"sqs:SendMessage",
                "Resource":"%s"}]}
                """.formatted(queueArn()));

        assertInternalServerError();
        assertNull(receiveBody());
    }

    @Test
    void queuePolicyGrantToTheRoleAllowsTheSend() throws Exception {
        String role = createRole("apigateway.amazonaws.com", rolePolicy("sqs:GetQueueAttributes", queueArn()));
        route("$default", SEND, role);
        setPolicy("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"%s"},
                "Action":"sqs:SendMessage","Resource":"%s"}]}
                """.formatted(role, queueArn()));

        send();

        assertEquals("MESSAGE", awaitBody());
    }

    @Test
    void stageVariableInTheRoleIsSubstituted() throws Exception {
        String role = createRole("apigateway.amazonaws.com", rolePolicy("sqs:SendMessage", queueArn()));
        signed("apigateway").contentType(ContentType.JSON)
                .body(Map.of("stageVariables", Map.of("role", role.substring(role.lastIndexOf('/') + 1))))
                .when().patch("/v2/apis/" + apiId + "/stages/dev").then().statusCode(200);
        route("$default", SEND, "arn:aws:iam::" + ACCOUNT + ":role/${stageVariables.role}");

        send();

        assertEquals("MESSAGE", awaitBody());
    }

    @Test
    void roleAllowedOnlyInTheQueuesRegionMayListQueues() throws Exception {
        String role = createRole("apigateway.amazonaws.com", rolePolicy("sqs:ListQueues", "*",
                "{\"StringEquals\":{\"aws:RequestedRegion\":\"" + REGION + "\"}}"));
        route("$default", "Action=ListQueues", role, "$input.body");

        send();

        String reply = capture.getNextMessage(10, TimeUnit.SECONDS);
        assertNotNull(reply, "no reply on the connection");
        assertTrue(reply.contains("<ListQueuesResponse"), reply);
    }

    @Test
    void roleAllowedOnlyInAnotherRegionMayNotListQueues() throws Exception {
        String role = createRole("apigateway.amazonaws.com", rolePolicy("sqs:ListQueues", "*",
                "{\"StringEquals\":{\"aws:RequestedRegion\":\"eu-west-1\"}}"));
        route("$default", "Action=ListQueues", role);

        assertInternalServerError();
    }

    private void assertInternalServerError() throws Exception {
        send();
        String reply = capture.getNextMessage(10, TimeUnit.SECONDS);
        assertNotNull(reply, "no error frame on the connection");
        assertEquals("Internal server error", MAPPER.readTree(reply).path("message").asString());
    }

    private void send() throws Exception {
        socket = WebSocketTestSupport.connectAndSend(baseUri, apiId, "dev", capture, "{\"action\":\"x\"}");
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
        setPolicy(policy);
    }

    private void setPolicy(String policy) {
        sqs(Map.of("Action", "SetQueueAttributes", "QueueUrl", queueUrl(queue),
                "Attribute.1.Name", "Policy", "Attribute.1.Value", policy));
    }

    /** Creates a role {@code service} may assume, with {@code policy} inline, deleted after the test. */
    private String createRole(String service, String policy) {
        return EnforcementFixtures.createRole(cleanup, baseUri.getPort(), ACCOUNT, "/",
                "integration-" + UUID.randomUUID().toString().substring(0, 8), """
                        {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                          "Principal":{"Service":"%s"},"Action":"sts:AssumeRole"}]}""".formatted(service), policy);
    }

    private static String rolePolicy(String action, String resource) {
        return WebSocketTestSupport.rolePolicy(action, resource);
    }

    /** A policy allowing {@code action} on {@code resource} under {@code condition}, a policy Condition as JSON. */
    private static String rolePolicy(String action, String resource, String condition) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"" + action
                + "\",\"Resource\":\"" + resource + "\",\"Condition\":" + condition + "}]}";
    }

    private String queueArn() {
        return "arn:aws:sqs:" + REGION + ":" + ACCOUNT + ":" + queue;
    }

    private static String sourceArn(String apiId, String path) {
        return WebSocketTestSupport.executeApiArn(REGION, ACCOUNT, apiId, path);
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
        return WebSocketTestSupport.create(ACCOUNT, REGION, path, body, idMember);
    }

    private static RequestSpecification signed(String service) {
        return WebSocketTestSupport.signed(ACCOUNT, REGION, service);
    }
}
