package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.apigatewayv2.WebSocketTestSupport;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.StepFunctionsTestClient;
import io.floci.aws.testutil.ExecuteApiRequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static io.floci.aws.testing.StepFunctionsTestClient.STATES_TRUST;
import static io.floci.aws.testing.StepFunctionsTestClient.allow;
import static io.floci.aws.testing.StepFunctionsTestClient.policy;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An API Gateway integration is the caller of the Step Functions operation it names, as the role its credentials name
 * or the request's own signer, so that caller needs what any other does on a customer managed key: "When an IAM role
 * or user calls the Step Functions API, the Step Functions service calls AWS KMS on behalf of the API caller. In this
 * case, you must grant AWS KMS permission to the API caller."
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class StepFunctionsKmsApiGatewayIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String API_GATEWAY = "apigateway.amazonaws.com";
    private static final String PASSTHROUGH = "arn:aws:iam::*:user/*";
    private static final String START_SYNC_URI =
            "arn:aws:apigateway:" + REGION + ":states:action/StartSyncExecution";
    private static final String DEFINITION = """
            {"StartAt":"Done","States":{"Done":{"Type":"Pass","End":true}}}""";

    @TestHTTPResource("/")
    URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private StepFunctionsTestClient states;
    private String key;
    private String machine;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void createEncryptedMachine() {
        states = new StepFunctionsTestClient(baseUri.getPort(), cleanup);
        key = states.customerManagedKey(ACCOUNT);
        String executionRole = states.role(ACCOUNT, "kms-api-", STATES_TRUST,
                allow(key, "kms:Decrypt", "kms:GenerateDataKey"));
        machine = states.createMachine(ACCOUNT, "kms-api-", DEFINITION, "EXPRESS", executionRole);
        states.encrypt(ACCOUNT, machine, DEFINITION, key);
    }

    @Test
    void aRestIntegrationsRoleNeedsTheKey() {
        String refusedRole = callerRole(allow("*", "states:StartSyncExecution"));

        assertKeyRefused(callRest(restApi("NONE", refusedRole), Map.of()), refusedRole);

        Response allowed = callRest(restApi("NONE", callerRole(throughStepFunctions())), Map.of());
        assertEquals(200, allowed.statusCode(), allowed.asString());
        assertEquals("SUCCEEDED", allowed.jsonPath().getString("status"));
    }

    /** The encryption context and {@code kms:ViaService} of a role's call are those of a request signed as it. */
    @Test
    void aGrantForAnotherServiceOrStateMachineDoesNotHold() {
        String anotherService = callerRole(decryptIf(Map.of("kms:ViaService", "sqs.us-east-1.amazonaws.com")));
        assertKeyRefused(callRest(restApi("NONE", anotherService), Map.of()), anotherService);

        String anotherMachine = callerRole(decryptIf(Map.of(
                "kms:EncryptionContext:aws:states:stateMachineArn", machine + "-other")));
        assertKeyRefused(callRest(restApi("NONE", anotherMachine), Map.of()), anotherMachine);
    }

    /** Credentials that pass the caller through make the signer of an {@code AWS_IAM} method the caller. */
    @Test
    void aCallerPassedThroughNeedsTheKeyItself() throws Exception {
        String api = restApi("AWS_IAM", PASSTHROUGH);
        String path = restPath(api);

        Response response = callRest(api, signed(path, user(policy(List.of(
                Map.of("Effect", "Allow", "Action", "execute-api:Invoke", "Resource", "*"),
                Map.of("Effect", "Allow", "Action", "states:StartSyncExecution", "Resource", machine))))));

        assertEquals(400, response.statusCode(), response.asString());
        assertTrue(response.asString().contains("is not authorized to perform: kms:Decrypt on resource: " + key),
                response.asString());

        Response answered = callRest(api, signed(path, user(policy(List.of(
                Map.of("Effect", "Allow", "Action", "execute-api:Invoke", "Resource", "*"),
                Map.of("Effect", "Allow", "Action", "states:StartSyncExecution", "Resource", machine),
                Map.of("Effect", "Allow", "Action", "kms:Decrypt", "Resource", key))))));
        assertEquals(200, answered.statusCode(), answered.asString());
    }

    @Test
    void aWebSocketIntegrationsRoleNeedsTheKey() throws Exception {
        assertEquals("Internal server error", JacksonConfig.jsonMapper().readTree(
                sendFrame(callerRole(allow("*", "states:StartSyncExecution")))).path("message").asString());

        String reply = sendFrame(callerRole(policy(List.of(
                Map.of("Effect", "Allow", "Action", "states:StartSyncExecution", "Resource", "*"),
                Map.of("Effect", "Allow", "Action", "kms:Decrypt", "Resource", key)))));
        assertTrue(reply.startsWith("ok:"), reply);
    }

    private void assertKeyRefused(Response response, String role) {
        assertEquals(400, response.statusCode(), response.asString());
        assertTrue(response.asString().contains("assumed-role/" + role.substring(role.lastIndexOf('/') + 1)
                + " is not authorized to perform: kms:Decrypt on resource: " + key), response.asString());
    }

    /** {@code kms:Decrypt} on the key, for a call Step Functions makes for data of this state machine. */
    private String throughStepFunctions() {
        return decryptIf(Map.of("kms:ViaService", "states.us-east-1.amazonaws.com",
                "kms:EncryptionContext:aws:states:stateMachineArn", machine));
    }

    /**
     * {@code states:StartSyncExecution}, the call the integration makes, and {@code kms:Decrypt} on the key under
     * {@code conditions}.
     */
    private String decryptIf(Map<String, String> conditions) {
        return policy(List.of(Map.of("Effect", "Allow", "Action", "states:StartSyncExecution", "Resource", "*"),
                Map.of("Effect", "Allow", "Action", "kms:Decrypt", "Resource", key,
                        "Condition", Map.of("StringEquals", conditions))));
    }

    private String callerRole(String policy) {
        return WebSocketTestSupport.createRole(cleanup, baseUri.getPort(), ACCOUNT, API_GATEWAY, policy);
    }

    private EnforcementFixtures.UserCredentials user(String policy) {
        String name = "kms-api-" + UUID.randomUUID();
        String authorization = EnforcementFixtures.auth(ACCOUNT, "iam");
        EnforcementFixtures.UserCredentials user = EnforcementFixtures.createUser(cleanup, baseUri.getPort(),
                authorization, name);
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), authorization, name, "p", policy);
        return user;
    }

    /** A REST API whose {@code POST /run} passes its body to StartSyncExecution and its refusals through as 400. */
    private String restApi(String authorizationType, String credentials) {
        String api = create("/restapis", Map.of("name", "kms-api"), "id");
        cleanup.register(() -> management().delete("/restapis/" + api));
        String root = management().get("/restapis/" + api + "/resources").then().statusCode(200)
                .extract().path("item[0].id");
        String resource = create("/restapis/" + api + "/resources/" + root, Map.of("pathPart", "run"), "id");
        String method = "/restapis/" + api + "/resources/" + resource + "/methods/POST";
        put(method, Map.of("authorizationType", authorizationType));
        put(method + "/integration", Map.of("type", "AWS", "httpMethod", "POST", "uri", START_SYNC_URI,
                "credentials", credentials));
        for (String status : List.of("200", "400")) {
            put(method + "/responses/" + status, Map.of());
            put(method + "/integration/responses/" + status,
                    Map.of("selectionPattern", "200".equals(status) ? "" : status));
        }
        String deployment = create("/restapis/" + api + "/deployments", Map.of(), "id");
        create("/restapis/" + api + "/stages", Map.of("stageName", "dev", "deploymentId", deployment), "stageName");
        return api;
    }

    private static String restPath(String api) {
        return "/restapis/" + api + "/dev/_user_request_/run";
    }

    private Response callRest(String api, Map<String, String> headers) {
        return given().port(baseUri.getPort()).headers(headers).contentType("application/json")
                .body(startRequest().getBytes(StandardCharsets.UTF_8)).post(restPath(api));
    }

    private String startRequest() {
        return "{\"stateMachineArn\":\"" + machine + "\",\"input\":\"{}\"}";
    }

    private Map<String, String> signed(String path, EnforcementFixtures.UserCredentials user) throws Exception {
        return ExecuteApiRequestSigner.signedHeaders("POST", path, Map.of(),
                baseUri.getHost() + ":" + baseUri.getPort(), startRequest().getBytes(StandardCharsets.UTF_8),
                user.accessKeyId(), user.secretAccessKey(), REGION, Instant.now());
    }

    private String sendFrame(String credentials) throws Exception {
        String api = create("/v2/apis", Map.of("name", "kms-api", "protocolType", "WEBSOCKET",
                "routeSelectionExpression", "$request.body.action"), "apiId");
        cleanup.register(() -> management().delete("/v2/apis/" + api));
        create("/v2/apis/" + api + "/stages", Map.of("stageName", "dev"), "stageName");
        WebSocketTestSupport.createAwsRoute(ACCOUNT, REGION, api, "$default", START_SYNC_URI, credentials, Map.of(),
                startRequest(), "ok:$input.body");
        WebSocketTestSupport.MultiMessageCapture capture = new WebSocketTestSupport.MultiMessageCapture();
        WebSocket socket = WebSocketTestSupport.connectAndSend(baseUri, api, "dev", capture, "{\"action\":\"x\"}");
        try {
            String reply = capture.getNextMessage(10, TimeUnit.SECONDS);
            assertNotNull(reply, "no reply on the connection");
            return reply;
        } finally {
            socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(5, TimeUnit.SECONDS);
        }
    }

    private RequestSpecification management() {
        return WebSocketTestSupport.signed(ACCOUNT, REGION, "apigateway").port(baseUri.getPort());
    }

    private String create(String path, Map<String, Object> body, String idMember) {
        return management().contentType(ContentType.JSON).body(new HashMap<>(body)).post(path)
                .then().statusCode(201).extract().path(idMember);
    }

    private void put(String path, Map<String, Object> body) {
        management().contentType(ContentType.JSON).body(new HashMap<>(body)).put(path).then().statusCode(201);
    }
}
