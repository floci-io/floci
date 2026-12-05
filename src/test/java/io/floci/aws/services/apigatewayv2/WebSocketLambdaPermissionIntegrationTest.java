package io.floci.aws.services.apigatewayv2;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.junit.mockito.InjectSpy;
import io.restassured.http.ContentType;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * With IAM enforcement on, a WebSocket route invokes its Lambda function, and its {@code $connect} REQUEST
 * authorizer invokes its own, only when the function policy allows apigateway.amazonaws.com to for the route's
 * execute-api ARN, as a REST Lambda integration does. An integration or authorizer with a credentials ARN invokes
 * as that role, which has to trust API Gateway and be allowed the invocation; without one the function policy alone
 * decides. A refused call answers {@code Internal server error} and never reaches the function.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class WebSocketLambdaPermissionIntegrationTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String ACCOUNT = "000000000000";
    private static final String OTHER_ACCOUNT = "111111111111";
    private static final String REGION = "us-east-1";
    private static final String OTHER_REGION = "us-west-2";
    private static final String PROXY_RESPONSE = "{\"statusCode\":200,\"body\":\"invoked\"}";
    private static final String ALLOW_POLICY = "{\"principalId\":\"user\",\"policyDocument\":"
            + "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
            + "\"Action\":\"execute-api:Invoke\",\"Resource\":\"*\"}]}}";

    @TestHTTPResource("/")
    URI baseUri;

    @InjectSpy
    LambdaService lambdaService;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final Deque<Runnable> deletions = new ArrayDeque<>();
    private final WebSocketTestSupport.MultiMessageCapture capture = new WebSocketTestSupport.MultiMessageCapture();

    private String apiId;
    private WebSocket socket;

    @BeforeEach
    void setUp() {
        clearInvocations(lambdaService);
        doReturn(new InvokeResult(200, null, PROXY_RESPONSE.getBytes(StandardCharsets.UTF_8), null, "req"))
                .when(lambdaService).invokeTarget(any(), any(), any(), eq(InvocationType.RequestResponse));
        apiId = create("/v2/apis", Map.of("name", "ws-lambda-permission-" + suffix(), "protocolType", "WEBSOCKET",
                "routeSelectionExpression", "$request.body.action"), "apiId");
        create("/v2/apis/" + apiId + "/stages", Map.of("stageName", "dev"), "stageName");
    }

    @AfterEach
    void tearDown() throws Exception {
        if (socket != null && !socket.isOutputClosed()) {
            socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(5, TimeUnit.SECONDS);
        }
        while (!deletions.isEmpty()) {
            deletions.pop().run();
        }
        signed("apigateway").when().delete("/v2/apis/" + apiId);
    }

    @Test
    void proxyIntegrationToAFunctionWithoutAPolicyIsRefused() throws Exception {
        String function = createFunction(REGION, "no-policy-" + suffix());
        route("$default", "AWS_PROXY", function, null);

        assertRefused(function);
    }

    @Test
    void nonProxyIntegrationToAFunctionWithoutAPolicyIsRefused() throws Exception {
        String function = createFunction(REGION, "non-proxy-" + suffix());
        route("$default", "AWS", function, null);

        assertRefused(function);
    }

    @Test
    void grantForTheRouteInvokesTheFunction() throws Exception {
        String function = createFunction(REGION, "granted-" + suffix());
        route("$default", "AWS_PROXY", function, null);
        addPermission(function, sourceArn(apiId, "dev/$default"));

        assertInvoked(function);
    }

    @Test
    void grantForAnotherApiDoesNotCoverThisOne() throws Exception {
        String function = createFunction(REGION, "other-api-" + suffix());
        route("$default", "AWS_PROXY", function, null);
        addPermission(function, sourceArn("otherapi", "*"));

        assertRefused(function);
    }

    @Test
    void grantForAnotherRouteDoesNotCoverThisOne() throws Exception {
        String function = createFunction(REGION, "other-route-" + suffix());
        route("$default", "AWS_PROXY", function, null);
        addPermission(function, sourceArn(apiId, "dev/send"));

        assertRefused(function);
    }

    @Test
    void grantForTheStageInvokesTheFunction() throws Exception {
        String function = createFunction(REGION, "stage-wildcard-" + suffix());
        route("$default", "AWS_PROXY", function, null);
        addPermission(function, sourceArn(apiId, "dev/*"));

        assertInvoked(function);
    }

    /**
     * The two functions share a name, so only the account of the target decides: a check that read the API's
     * account instead would find the grant below and invoke, and the refusal pins the account down.
     */
    @Test
    void functionInAnotherAccountIsRefusedWithoutAPolicy() throws Exception {
        String name = "shared-name-" + suffix();
        String local = createFunction(REGION, name);
        String other = createFunction(OTHER_ACCOUNT, REGION, name);
        route("$default", "AWS_PROXY", other, null);
        addPermission(local, sourceArn(apiId, "dev/*"));

        assertRefused(other);
    }

    @Test
    void grantOnAnOtherAccountFunctionInvokesIt() throws Exception {
        String other = createFunction(OTHER_ACCOUNT, REGION, "other-granted-" + suffix());
        route("$default", "AWS_PROXY", other, null);
        addPermission(other, sourceArn(apiId, "dev/$default"));

        assertInvoked(other);
    }

    @Test
    void crossRegionFunctionIsAuthorizedInTheFunctionsRegion() throws Exception {
        String function = createFunction(OTHER_REGION, "cross-region-" + suffix());
        route("$default", "AWS_PROXY", function, null);
        addPermission(function, "arn:aws:execute-api:" + OTHER_REGION + ":" + ACCOUNT + ":" + apiId + "/dev/$default");

        assertInvoked(function);
    }

    @Test
    void refusedInvokeOnConnectRefusesTheUpgrade() throws Exception {
        String function = createFunction(REGION, "connect-" + suffix());
        route("$connect", "AWS_PROXY", function, null);

        assertThrows(ExecutionException.class, this::connect);
        verify(lambdaService, never()).invokeTarget(any(), any(), any(), any());
    }

    @Test
    void connectAuthorizerToAFunctionWithoutAPolicyIsRefused() throws Exception {
        String authorizer = createFunction(REGION, "auth-no-policy-" + suffix());
        stubAllowPolicy(authorizer);
        connectAuthorizer(authorizer, null);

        assertAuthorizerRefused(authorizer);
    }

    /**
     * A victim function in another account, whose own policy grants no one. The local twin of the same name is
     * granted and answers as an authorizer, so a check that read the API's account instead of the target's would
     * find the grant, invoke it and let the upgrade through.
     */
    @Test
    void connectAuthorizerInAnotherAccountIsRefusedWithoutAPolicy() throws Exception {
        String name = "auth-shared-name-" + suffix();
        String local = createFunction(REGION, name);
        String victim = createFunction(OTHER_ACCOUNT, REGION, name);
        stubAllowPolicy(local);
        String authorizerId = connectAuthorizer(victim, null);
        addPermission(local, authorizerSourceArn(apiId, authorizerId));

        assertAuthorizerRefused(victim);
    }

    @Test
    void connectAuthorizerGrantForAnotherRouteDoesNotCoverIt() throws Exception {
        String authorizer = createFunction(REGION, "auth-other-route-" + suffix());
        stubAllowPolicy(authorizer);
        connectAuthorizer(authorizer, null);
        addPermission(authorizer, sourceArn(apiId, "dev/send"));

        assertAuthorizerRefused(authorizer);
    }

    /** A grant for the stage is a grant for the routes of the API, not for the authorizer that guards one. */
    @Test
    void connectAuthorizerGrantForTheStageDoesNotCoverIt() throws Exception {
        String authorizer = createFunction(REGION, "auth-stage-" + suffix());
        stubAllowPolicy(authorizer);
        connectAuthorizer(authorizer, null);
        addPermission(authorizer, sourceArn(apiId, "dev/*"));

        assertAuthorizerRefused(authorizer);
    }

    @Test
    void connectAuthorizerGrantForItsAuthorizerArnInvokesIt() throws Exception {
        String authorizer = createFunction(REGION, "auth-arn-" + suffix());
        stubAllowPolicy(authorizer);
        String authorizerId = connectAuthorizer(authorizer, null);
        addPermission(authorizer, authorizerSourceArn(apiId, authorizerId));

        assertAuthorizerInvoked(authorizer);
    }

    @Test
    void connectAuthorizerRoleAllowedToInvokeNeedsNoFunctionPolicy() throws Exception {
        String authorizer = createFunction(REGION, "auth-role-" + suffix());
        String role = createRole(ACCOUNT, "apigateway.amazonaws.com", rolePolicy("lambda:InvokeFunction", authorizer));
        stubAllowPolicy(authorizer);
        connectAuthorizer(authorizer, role);

        assertAuthorizerInvoked(authorizer);
    }

    @Test
    void connectAuthorizerRoleWithoutTheInvocationIsRefusedWhateverTheFunctionPolicyGrants() throws Exception {
        String authorizer = createFunction(REGION, "auth-role-denied-" + suffix());
        String role = createRole(ACCOUNT, "apigateway.amazonaws.com", rolePolicy("lambda:GetFunction", authorizer));
        stubAllowPolicy(authorizer);
        String authorizerId = connectAuthorizer(authorizer, role);
        addPermission(authorizer, authorizerSourceArn(apiId, authorizerId));

        assertAuthorizerRefused(authorizer);
    }

    /**
     * {@code arn:aws:iam::*:user/*} is the caller's identity, and a {@code $connect} caller has none yet, so an
     * authorizer naming it reaches no function that has not been opened to API Gateway.
     */
    @Test
    void connectAuthorizerCallerPassThroughWithoutAFunctionPolicyIsRefused() throws Exception {
        String authorizer = createFunction(REGION, "auth-passthrough-" + suffix());
        stubAllowPolicy(authorizer);
        connectAuthorizer(authorizer, "arn:aws:iam::*:user/*");

        assertAuthorizerRefused(authorizer);
    }

    /** The same authorizer runs once its function grants API Gateway, as one with no credentials ARN does. */
    @Test
    void connectAuthorizerCallerPassThroughIsDecidedByTheFunctionPolicy() throws Exception {
        String authorizer = createFunction(REGION, "auth-passthrough-granted-" + suffix());
        stubAllowPolicy(authorizer);
        String authorizerId = connectAuthorizer(authorizer, "arn:aws:iam::*:user/*");
        addPermission(authorizer, authorizerSourceArn(apiId, authorizerId));

        assertAuthorizerInvoked(authorizer);
    }

    @Test
    void roleAllowedToInvokeInvokesWithoutAFunctionPolicy() throws Exception {
        String function = createFunction(REGION, "role-" + suffix());
        String role = createRole(ACCOUNT, "apigateway.amazonaws.com", rolePolicy("lambda:InvokeFunction", function));
        route("$default", "AWS_PROXY", function, role);

        assertInvoked(function);
    }

    @Test
    void roleWithoutTheInvocationIsRefusedWhateverTheFunctionPolicyGrants() throws Exception {
        String function = createFunction(REGION, "role-no-grant-" + suffix());
        String role = createRole(ACCOUNT, "apigateway.amazonaws.com", rolePolicy("lambda:GetFunction", function));
        route("$default", "AWS_PROXY", function, role);
        addPermission(function, sourceArn(apiId, "*"));

        assertRefused(function);
    }

    @Test
    void roleThatDoesNotTrustApiGatewayIsRefused() throws Exception {
        String function = createFunction(REGION, "role-no-trust-" + suffix());
        String role = createRole(ACCOUNT, "lambda.amazonaws.com", rolePolicy("lambda:InvokeFunction", function));
        route("$default", "AWS_PROXY", function, role);

        assertRefused(function);
    }

    @Test
    void missingRoleIsRefused() throws Exception {
        String function = createFunction(REGION, "missing-role-" + suffix());
        route("$default", "AWS_PROXY", function, "arn:aws:iam::" + ACCOUNT + ":role/missing");

        assertRefused(function);
    }

    /**
     * {@code arn:aws:iam::*:user/*} is the caller's identity, and no AWS principal signs a WebSocket frame, so a
     * route naming it reaches no function that has not been opened to API Gateway.
     */
    @Test
    void callerPassThroughWithoutAFunctionPolicyIsRefused() throws Exception {
        String function = createFunction(REGION, "caller-no-grant-" + suffix());
        route("$default", "AWS_PROXY", function, "arn:aws:iam::*:user/*");

        assertRefused(function);
    }

    /** The same route invokes once its function grants API Gateway, as one with no credentials ARN does. */
    @Test
    void callerPassThroughIsDecidedByTheFunctionPolicy() throws Exception {
        String function = createFunction(REGION, "caller-" + suffix());
        route("$default", "AWS_PROXY", function, "arn:aws:iam::*:user/*");
        addPermission(function, sourceArn(apiId, "dev/$default"));

        assertInvoked(function);
    }

    @Test
    void stageVariableInTheRoleIsSubstituted() throws Exception {
        String function = createFunction(REGION, "stage-var-" + suffix());
        String role = createRole(ACCOUNT, "apigateway.amazonaws.com", rolePolicy("lambda:InvokeFunction", function));
        signed("apigateway").contentType(ContentType.JSON)
                .body(Map.of("stageVariables", Map.of("role", role.substring(role.lastIndexOf('/') + 1))))
                .when().patch("/v2/apis/" + apiId + "/stages/dev").then().statusCode(200);
        route("$default", "AWS_PROXY", function, "arn:aws:iam::" + ACCOUNT + ":role/${stageVariables.role}");

        assertInvoked(function);
    }

    private void assertRefused(String functionArn) throws Exception {
        send();
        String reply = capture.getNextMessage(10, TimeUnit.SECONDS);
        assertNotNull(reply, "no error frame on the connection");
        assertEquals("Internal server error", MAPPER.readTree(reply).path("message").asString());
        verify(lambdaService, never()).invokeTarget(any(), any(), any(), any());
    }

    private void assertInvoked(String functionArn) throws Exception {
        send();
        assertEquals("invoked", capture.getNextMessage(10, TimeUnit.SECONDS));
        verify(lambdaService).invokeTarget(any(), eq(functionArn), any(), eq(InvocationType.RequestResponse));
    }

    private void send() throws Exception {
        socket = WebSocketTestSupport.connectAndSend(baseUri, apiId, "dev", capture, "{\"action\":\"x\"}");
    }

    /** The {@code $connect} authorizer was refused: the upgrade fails and the function is never invoked. */
    private void assertAuthorizerRefused(String functionArn) {
        assertThrows(ExecutionException.class, this::connect);
        verify(lambdaService, never()).invokeTarget(any(), eq(functionArn), any(), any());
    }

    /** The {@code $connect} authorizer ran, which is what lets the upgrade through. */
    private void assertAuthorizerInvoked(String functionArn) throws Exception {
        connect();
        verify(lambdaService).invokeTarget(any(), eq(functionArn), any(), eq(InvocationType.RequestResponse));
    }

    /** Answers {@code functionArn} as an authorizer with an Allow policy, so only the grant decides the upgrade. */
    private void stubAllowPolicy(String functionArn) {
        doReturn(new InvokeResult(200, null, ALLOW_POLICY.getBytes(StandardCharsets.UTF_8), null, "req"))
                .when(lambdaService).invokeTarget(any(), eq(functionArn), any(), eq(InvocationType.RequestResponse));
    }

    /**
     * A REQUEST authorizer on the {@code $connect} route, which has a MOCK integration besides it, invoking as
     * {@code credentialsArn} when one is given. Returns its id, which a grant has to name.
     */
    private String connectAuthorizer(String functionArn, String credentialsArn) {
        Map<String, Object> authorizer = new LinkedHashMap<>();
        authorizer.put("name", "auth-" + suffix());
        authorizer.put("authorizerType", "REQUEST");
        authorizer.put("authorizerUri", functionArn);
        if (credentialsArn != null) {
            authorizer.put("authorizerCredentialsArn", credentialsArn);
        }
        String authorizerId = create("/v2/apis/" + apiId + "/authorizers", authorizer, "authorizerId");
        String integrationId = create("/v2/apis/" + apiId + "/integrations", Map.of("integrationType", "MOCK"),
                "integrationId");
        create("/v2/apis/" + apiId + "/routes", Map.of("routeKey", "$connect", "authorizationType", "CUSTOM",
                "authorizerId", authorizerId, "target", "integrations/" + integrationId), "routeId");
        return authorizerId;
    }

    private void connect() throws Exception {
        socket = WebSocketTestSupport.connectWebSocket(baseUri, apiId, "dev", capture);
    }

    /** A route of {@code type} to {@code functionArn}, invoking it as {@code credentialsArn} when one is given. */
    private void route(String routeKey, String type, String functionArn, String credentialsArn) {
        Map<String, Object> integration = new HashMap<>(Map.of(
                "integrationType", type, "integrationMethod", "POST",
                "integrationUri", "arn:aws:apigateway:" + REGION + ":lambda:path/2015-03-31/functions/"
                        + functionArn + "/invocations"));
        if (credentialsArn != null) {
            integration.put("credentialsArn", credentialsArn);
        }
        if (!"AWS_PROXY".equals(type)) {
            integration.put("templateSelectionExpression", "$default");
            integration.put("requestTemplates", Map.of("$default", "$input.body"));
            integration.put("responseTemplates", Map.of("$default", "$input.body"));
        }
        String integrationId = create("/v2/apis/" + apiId + "/integrations", integration, "integrationId");
        create("/v2/apis/" + apiId + "/routes", Map.of("routeKey", routeKey, "target", "integrations/" + integrationId,
                "routeResponseSelectionExpression", "$default"), "routeId");
    }

    private String createFunction(String region, String name) {
        return createFunction(ACCOUNT, region, name);
    }

    /** A function owned by {@code account}, deleted after the test. */
    private String createFunction(String account, String region, String name) {
        lambda(account, region).body("""
                {"FunctionName":"%s","Runtime":"nodejs20.x","Handler":"index.handler",
                 "Role":"arn:aws:iam::%s:role/lambda-role"}""".formatted(name, account))
                .when().post("/2015-03-31/functions")
                .then().statusCode(201);
        deletions.push(() -> lambda(account, region)
                .delete("/2015-03-31/functions/{name}", name).then().statusCode(204));
        return "arn:aws:lambda:" + region + ":" + account + ":function:" + name;
    }

    /** Grants API Gateway the invocation, which only the function's own account can attach. */
    private void addPermission(String functionArn, String grantArn) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("StatementId", "s-" + suffix());
        request.put("Action", "lambda:InvokeFunction");
        request.put("Principal", "apigateway.amazonaws.com");
        request.put("SourceArn", grantArn);
        AwsArnUtils.Arn arn = AwsArnUtils.parse(functionArn);
        lambda(arn.accountId(), arn.region()).body(request)
                .post("/2015-03-31/functions/{name}/policy", functionArn).then().statusCode(201);
    }

    /** Creates a role {@code service} may assume, with {@code policy} inline, deleted after the test. */
    private String createRole(String account, String service, String policy) {
        return EnforcementFixtures.createRole(cleanup, baseUri.getPort(), account, "/", "integration-" + suffix(),
                "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                        + "\"Principal\":{\"Service\":\"" + service + "\"},\"Action\":\"sts:AssumeRole\"}]}", policy);
    }

    private static String rolePolicy(String action, String resource) {
        return WebSocketTestSupport.rolePolicy(action, resource);
    }

    private static String sourceArn(String api, String path) {
        return WebSocketTestSupport.executeApiArn(REGION, ACCOUNT, api, path);
    }

    /**
     * The ARN API Gateway invokes {@code authorizerId} as, which is the one a function policy has to name for an
     * authorizer. AWS documents it instead of the route ARN, so a grant for a stage or a route does not cover it.
     */
    private static String authorizerSourceArn(String api, String authorizerId) {
        return sourceArn(api, "authorizers/" + authorizerId);
    }

    private static String suffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private static String create(String path, Map<String, Object> body, String idMember) {
        return WebSocketTestSupport.create(ACCOUNT, REGION, path, body, idMember);
    }

    private static RequestSpecification lambda(String account, String region) {
        return given().header("Authorization", auth(account, region, "lambda")).contentType("application/json");
    }

    private static RequestSpecification signed(String service) {
        return signed(service, REGION);
    }

    private static RequestSpecification signed(String service, String region) {
        return WebSocketTestSupport.signed(ACCOUNT, region, service);
    }
}
