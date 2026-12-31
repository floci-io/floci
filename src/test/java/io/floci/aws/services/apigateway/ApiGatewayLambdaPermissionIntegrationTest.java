package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.SignedSession;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.junit.mockito.InjectSpy;
import io.restassured.RestAssured;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.services.apigateway.ApiGatewayLambdaFixtures.ACCOUNT;
import static io.floci.aws.services.apigateway.ApiGatewayLambdaFixtures.REGION;
import static io.floci.aws.services.apigateway.ApiGatewayLambdaFixtures.allow;
import static io.floci.aws.services.apigateway.ApiGatewayLambdaFixtures.apiGateway;
import static io.floci.aws.services.apigateway.ApiGatewayLambdaFixtures.caller;
import static io.floci.aws.services.apigateway.ApiGatewayLambdaFixtures.createLambdaRestApi;
import static io.floci.aws.services.apigateway.ApiGatewayLambdaFixtures.executeAs;
import static io.floci.aws.services.apigateway.ApiGatewayLambdaFixtures.signed;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * With IAM enforcement on, a REST API Lambda integration invokes the function only when the
 * function policy allows apigateway.amazonaws.com to, for the request's execute-api ARN when the
 * grant names one. That ARN carries the concrete request path and the function's Region. A refused
 * call is answered with the gateway's 500 "Internal server error" and never reaches the function.
 * An integration that names {@code credentials} invokes as that role, which has to trust API Gateway
 * and be allowed to invoke the function. The caller-passthrough value, {@code arn:...:iam::*:user/*},
 * names the caller instead, and a request carries a caller only once one was authenticated: on an
 * {@code AWS_IAM} method the caller has to be allowed to invoke the function, and on a method that
 * authenticates none the value decides nothing and the function policy decides alone.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class ApiGatewayLambdaPermissionIntegrationTest {

    private static final String OTHER_REGION = "us-west-2";
    private static final String OTHER_ACCOUNT = "000000000002";
    private static final String PROXY_RESPONSE = "{\"statusCode\":200,\"body\":\"invoked\"}";
    /** A statement on invoking the functions tagged for the orders team. */
    private static final String INVOKE_TAGGED = "{\"Effect\":\"Allow\",\"Action\":\"lambda:InvokeFunction\","
            + "\"Resource\":\"*\",\"Condition\":"
            + EnforcementFixtures.condition("StringEquals", "aws:ResourceTag/team", "orders") + "}";

    @InjectSpy
    LambdaService lambdaService;

    private final Deque<Runnable> cleanup = new ArrayDeque<>();

    @RegisterExtension
    final PartitionCleanup roleCleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void stubInvocation() {
        clearInvocations(lambdaService);
        doReturn(new InvokeResult(200, null, PROXY_RESPONSE.getBytes(StandardCharsets.UTF_8), null, "req"))
                .when(lambdaService).invokeTarget(any(), any(), any(), eq(InvocationType.RequestResponse));
    }

    @AfterEach
    void deleteWhatTheTestCreated() {
        while (!cleanup.isEmpty()) {
            cleanup.pop().run();
        }
    }

    @Test
    void proxyIntegrationToAFunctionWithoutAPolicyAnswersInternalServerError() {
        String functionArn = createFunction("no-policy-" + suffix());
        String apiId = createApi("AWS_PROXY", functionArn, null);

        execute(apiId)
                .statusCode(500)
                .body("message", equalTo("Internal server error"));

        verify(lambdaService, never()).invokeTarget(any(), any(), any(), any());
    }

    @Test
    void proxyIntegrationGrantedForTheMethodInvokesTheFunction() {
        String functionArn = createFunction("granted-" + suffix());
        String apiId = createApi("AWS_PROXY", functionArn, null);
        addPermission(functionArn, "arn:aws:execute-api:" + REGION + ":" + ACCOUNT + ":" + apiId + "/*/GET/items");

        execute(apiId).statusCode(200).body(equalTo("invoked"));

        verify(lambdaService).invokeTarget(any(), eq(functionArn), any(), eq(InvocationType.RequestResponse));
    }

    @Test
    void grantForAnotherApiDoesNotCoverThisOne() {
        String functionArn = createFunction("other-api-" + suffix());
        String apiId = createApi("AWS_PROXY", functionArn, null);
        addPermission(functionArn, "arn:aws:execute-api:" + REGION + ":" + ACCOUNT + ":otherapi/*/GET/items");

        execute(apiId).statusCode(500);

        verify(lambdaService, never()).invokeTarget(any(), any(), any(), any());
    }

    @Test
    void nonProxyIntegrationToAFunctionWithoutAPolicyAnswersInternalServerError() {
        String functionArn = createFunction("non-proxy-" + suffix());
        String apiId = createApi("AWS", functionArn, null);

        execute(apiId)
                .statusCode(500)
                .body("message", equalTo("Internal server error"));

        verify(lambdaService, never()).invokeTarget(any(), any(), any(), any());
    }

    @Test
    void anyMethodIsAuthorizedForTheRequestVerb() {
        String functionArn = createFunction("any-method-" + suffix());
        String apiId = createApi("/items", "ANY", "AWS_PROXY", functionArn, null);
        addPermission(functionArn, "arn:aws:execute-api:" + REGION + ":" + ACCOUNT + ":" + apiId + "/*/GET/items");

        execute(apiId).statusCode(200).body(equalTo("invoked"));
        given().when().delete("/execute-api/" + apiId + "/test/items").then().statusCode(500);

        verify(lambdaService).invokeTarget(any(), eq(functionArn), any(), eq(InvocationType.RequestResponse));
    }

    @Test
    void proxyIntegrationToAMissingFunctionAnswersInternalServerError() {
        String functionArn = "arn:aws:lambda:" + REGION + ":" + ACCOUNT + ":function:missing-" + suffix();
        String apiId = createApi("AWS_PROXY", functionArn, null);

        execute(apiId)
                .statusCode(500)
                .body("message", equalTo("Internal server error"));

        verify(lambdaService, never()).invokeTarget(any(), any(), any(), any());
    }

    @Test
    void roleAllowedToInvokeInvokesWithoutAFunctionPolicy() {
        String functionArn = createFunction("role-" + suffix());
        String role = createRole(ACCOUNT, "apigateway.amazonaws.com", null, rolePolicy("lambda:InvokeFunction", functionArn));
        String apiId = createApi("AWS_PROXY", functionArn, role);

        execute(apiId).statusCode(200);

        verify(lambdaService).invokeTarget(any(), eq(functionArn), any(), eq(InvocationType.RequestResponse));
    }

    @Test
    void aRolesPolicySeesTheFunctionsTags() {
        String functionArn = createFunction("role-" + suffix());
        String role = createRole(ACCOUNT, "apigateway.amazonaws.com", null,
                "{\"Version\":\"2012-10-17\",\"Statement\":[" + INVOKE_TAGGED + "]}");
        String apiId = createApi("AWS_PROXY", functionArn, role);

        execute(apiId).statusCode(500);
        verify(lambdaService, never()).invokeTarget(any(), any(), any(), any());

        tagForOrders(functionArn);
        execute(apiId).statusCode(200);
    }

    @Test
    void stageVariableInTheRoleIsSubstituted() {
        String functionArn = createFunction("role-" + suffix());
        String role = createRole(ACCOUNT, "apigateway.amazonaws.com", null, rolePolicy("lambda:InvokeFunction", functionArn));
        String apiId = createApi("AWS_PROXY", functionArn, "arn:aws:iam::" + ACCOUNT + ":role/${stageVariables.role}");
        apiGateway().body(Map.of("patchOperations", List.of(Map.of("op", "replace", "path", "/variables/role",
                        "value", role.substring(role.lastIndexOf('/') + 1)))))
                .patch("/restapis/" + apiId + "/stages/test").then().statusCode(200);

        execute(apiId).statusCode(200);

        verify(lambdaService).invokeTarget(any(), eq(functionArn), any(), eq(InvocationType.RequestResponse));
    }

    @Test
    void roleOfANonProxyIntegrationIsChecked() {
        String functionArn = createFunction("role-" + suffix());
        String role = createRole(ACCOUNT, "apigateway.amazonaws.com", null, rolePolicy("lambda:GetFunction", functionArn));
        String apiId = createApi("AWS", functionArn, role);

        execute(apiId)
                .statusCode(500)
                .body("message", equalTo("Internal server error"));

        verify(lambdaService, never()).invokeTarget(any(), any(), any(), any());
    }

    @Test
    void missingRoleIsRefused() {
        String functionArn = createFunction("role-" + suffix());
        String apiId = createApi("AWS_PROXY", functionArn, "arn:aws:iam::" + ACCOUNT + ":role/missing");

        execute(apiId)
                .statusCode(500)
                .body("message", equalTo("Internal server error"));

        verify(lambdaService, never()).invokeTarget(any(), any(), any(), any());
    }

    @Test
    void malformedRoleIsRefused() {
        String functionArn = createFunction("role-" + suffix());
        String apiId = createApi("AWS_PROXY", functionArn, "not-a-role");

        execute(apiId)
                .statusCode(500)
                .body("message", equalTo("Internal server error"));

        verify(lambdaService, never()).invokeTarget(any(), any(), any(), any());
    }

    @Test
    void roleOfAnotherAccountIsRefused() {
        String functionArn = createFunction("role-" + suffix());
        String role = createRole("111111111111", "apigateway.amazonaws.com", null, rolePolicy("lambda:InvokeFunction", functionArn));
        String apiId = createApi("AWS_PROXY", functionArn, role);

        execute(apiId)
                .statusCode(500)
                .body("message", equalTo("Internal server error"));

        verify(lambdaService, never()).invokeTarget(any(), any(), any(), any());
    }

    @Test
    void roleThatDoesNotTrustApiGatewayIsRefused() {
        String functionArn = createFunction("role-" + suffix());
        String role = createRole(ACCOUNT, "lambda.amazonaws.com", null, rolePolicy("lambda:InvokeFunction", functionArn));
        String apiId = createApi("AWS_PROXY", functionArn, role);

        execute(apiId)
                .statusCode(500)
                .body("message", equalTo("Internal server error"));

        verify(lambdaService, never()).invokeTarget(any(), any(), any(), any());
    }

    @Test
    void roleThatTrustsAnotherApiOnlyIsRefused() {
        String functionArn = createFunction("role-" + suffix());
        String role = createRole(ACCOUNT, "apigateway.amazonaws.com", "arn:aws:execute-api:*:*:otherapi/*", rolePolicy("lambda:InvokeFunction", functionArn));
        String apiId = createApi("AWS_PROXY", functionArn, role);

        execute(apiId)
                .statusCode(500)
                .body("message", equalTo("Internal server error"));

        verify(lambdaService, never()).invokeTarget(any(), any(), any(), any());
    }

    @Test
    void roleWithoutAPermissionIsRefusedWhateverTheFunctionPolicyGrantsApiGateway() {
        String functionArn = createFunction("role-" + suffix());
        String role = createRole(ACCOUNT, "apigateway.amazonaws.com", null, rolePolicy("lambda:GetFunction", functionArn));
        String apiId = createApi("AWS_PROXY", functionArn, role);

        addPermission(functionArn, "arn:aws:execute-api:" + REGION + ":" + ACCOUNT + ":" + apiId + "/*/GET/items");

        execute(apiId)
                .statusCode(500)
                .body("message", equalTo("Internal server error"));

        verify(lambdaService, never()).invokeTarget(any(), any(), any(), any());
    }

    @Test
    void callerCredentialsOnAMethodThatAuthenticatesNobodyAreDecidedByTheFunctionPolicy() {
        String functionArn = createFunction("role-" + suffix());
        String apiId = createApi("AWS_PROXY", functionArn, "arn:aws:iam::*:user/*");

        execute(apiId)
                .statusCode(500)
                .body("message", equalTo("Internal server error"));

        verify(lambdaService, never()).invokeTarget(any(), any(), any(), any());
    }

    @Test
    void callerCredentialsOfAnotherPartitionOnAMethodThatAuthenticatesNobodyAreDecidedByTheFunctionPolicy() {
        String functionArn = createFunction("role-" + suffix());
        String apiId = createApi("AWS_PROXY", functionArn, "arn:aws-cn:iam::*:user/*");

        execute(apiId)
                .statusCode(500)
                .body("message", equalTo("Internal server error"));

        verify(lambdaService, never()).invokeTarget(any(), any(), any(), any());
    }

    @Test
    void aFunctionPolicyThatGrantsApiGatewayCoversACallerPassthroughIntegration() {
        String functionArn = createFunction("role-" + suffix());
        String apiId = createApi("AWS_PROXY", functionArn, "arn:aws:iam::*:user/*");

        addPermission(functionArn, "arn:aws:execute-api:" + REGION + ":" + ACCOUNT + ":" + apiId + "/*/GET/items");

        execute(apiId).statusCode(200).body(equalTo("invoked"));

        verify(lambdaService).invokeTarget(any(), eq(functionArn), any(), eq(InvocationType.RequestResponse));
    }

    /** API Gateway calls as the caller here, so the function policy's grant to API Gateway is not the caller's. */
    @ParameterizedTest
    @ValueSource(strings = {"AWS_PROXY", "AWS"})
    void onlyAPassedThroughCallerAllowedToInvokeTheFunctionInvokesIt(String type) throws Exception {
        String functionArn = createFunction("caller-" + suffix());
        String apiId = createIamApi(type, functionArn);
        addPermission(functionArn, "arn:aws:execute-api:" + REGION + ":" + ACCOUNT + ":" + apiId + "/*/POST/items");

        executeAs(apiId, "/items", caller(roleCleanup))
                .statusCode(500)
                .header("x-amzn-ErrorType", equalTo("InternalServerErrorException"))
                .body("message", equalTo("Internal server error"));
        verify(lambdaService, never()).invokeTarget(any(), any(), any(), any());

        executeAs(apiId, "/items",
                caller(roleCleanup, allow("lambda:InvokeFunction", functionArn)))
                .statusCode(200).body(containsString("invoked"));
        verify(lambdaService).invokeTarget(any(), eq(functionArn), any(), eq(InvocationType.RequestResponse));
    }

    /** The call is one a service makes for the principal, whose {@code aws:ViaAWSService} is true. */
    @Test
    void aPassedThroughCallersInvokeIsACallThroughAnAwsService() throws Exception {
        String functionArn = createFunction("caller-" + suffix());
        String apiId = createIamApi("AWS_PROXY", functionArn);
        String throughAService = "{\"Effect\":\"Deny\",\"Action\":\"lambda:InvokeFunction\",\"Resource\":\"*\","
                + "\"Condition\":" + EnforcementFixtures.condition("Bool", "aws:ViaAWSService", "true") + "}";

        executeAs(apiId, "/items", caller(roleCleanup, allow("lambda:InvokeFunction", functionArn),
                throughAService)).statusCode(500);

        verify(lambdaService, never()).invokeTarget(any(), any(), any(), any());
    }

    @Test
    void aPassedThroughCallersPolicySeesTheFunctionsTags() throws Exception {
        String functionArn = createFunction("caller-" + suffix());
        String apiId = createIamApi("AWS_PROXY", functionArn);
        SignedSession caller = caller(roleCleanup, INVOKE_TAGGED);

        executeAs(apiId, "/items", caller).statusCode(500);

        tagForOrders(functionArn);
        executeAs(apiId, "/items", caller).statusCode(200);
    }

    /** The integration names an alias, so that is what the caller invokes, not the function it is of. */
    @Test
    void aPassedThroughCallerNeedsThePermissionOnTheAliasTheIntegrationNames() throws Exception {
        String functionArn = createFunction("caller-" + suffix());
        lambda(REGION).body("{\"Name\":\"live\",\"FunctionVersion\":\"$LATEST\"}")
                .post("/2015-03-31/functions/{arn}/aliases", functionArn).then().statusCode(201);
        String aliasArn = functionArn + ":live";
        String apiId = createIamApi("AWS_PROXY", aliasArn);

        executeAs(apiId, "/items", caller(roleCleanup, allow("lambda:InvokeFunction", functionArn))).statusCode(500);
        verify(lambdaService, never()).invokeTarget(any(), any(), any(), any());

        executeAs(apiId, "/items", caller(roleCleanup, allow("lambda:InvokeFunction", aliasArn))).statusCode(200);
        verify(lambdaService).invokeTarget(any(), eq(aliasArn), any(), eq(InvocationType.RequestResponse));
    }

    /** The function runs in its own account, so the caller needs no permission on one of that name in the API's. */
    @Test
    void aPassedThroughCallerInvokesAnotherAccountsFunctionWhenBothSidesAllowIt() throws Exception {
        String name = "caller-" + suffix();
        String functionArn = createFunction(OTHER_ACCOUNT, REGION, name);
        String apiId = createIamApi("AWS_PROXY", functionArn);
        SignedSession caller = caller(roleCleanup, allow("lambda:InvokeFunction", functionArn));

        executeAs(apiId, "/items", caller).statusCode(500);
        verify(lambdaService, never()).invokeTarget(any(), any(), any(), any());

        lambda(OTHER_ACCOUNT, REGION).body(Map.of("StatementId", "caller", "Action", "lambda:InvokeFunction",
                        "Principal", ACCOUNT))
                .post("/2015-03-31/functions/{name}/policy", name).then().statusCode(201);
        executeAs(apiId, "/items", caller(roleCleanup)).statusCode(500);
        executeAs(apiId, "/items", caller).statusCode(200);
        verify(lambdaService).invokeTarget(any(), eq(functionArn), any(), eq(InvocationType.RequestResponse));
    }

    /** The call is made in the function's Region, which the caller's policies see as {@code aws:RequestedRegion}. */
    @Test
    void aPassedThroughCallerAllowedToInvokeInTheFunctionsRegionInvokesACrossRegionFunction() throws Exception {
        String functionArn = createFunction(OTHER_REGION, "caller-" + suffix());
        String apiId = createIamApi("AWS_PROXY", functionArn);

        executeAs(apiId, "/items", caller(roleCleanup, invokeCalledIn("Allow", OTHER_REGION)))
                .statusCode(200);

        verify(lambdaService).invokeTarget(any(), eq(functionArn), any(), eq(InvocationType.RequestResponse));
    }

    @Test
    void aPassedThroughCallerDeniedInTheFunctionsRegionDoesNotInvokeACrossRegionFunction() throws Exception {
        String functionArn = createFunction(OTHER_REGION, "caller-" + suffix());
        String apiId = createIamApi("AWS_PROXY", functionArn);

        executeAs(apiId, "/items", caller(roleCleanup, allow("lambda:InvokeFunction", functionArn),
                invokeCalledIn("Deny", OTHER_REGION))).statusCode(500);

        verify(lambdaService, never()).invokeTarget(any(), any(), any(), any());
    }

    @Test
    void grantForTheConcreteRequestPathCoversAPathParameterResource() {
        String functionArn = createFunction("path-param-" + suffix());
        String apiId = createApi("/items/{id}", "GET", "AWS_PROXY", functionArn, null);
        addPermission(functionArn, "arn:aws:execute-api:" + REGION + ":" + ACCOUNT + ":" + apiId + "/*/GET/items/42");

        execute(apiId, "/items/42").statusCode(200).body(equalTo("invoked"));

        verify(lambdaService).invokeTarget(any(), eq(functionArn), any(), eq(InvocationType.RequestResponse));
    }

    @Test
    void grantForAnotherPathParameterValueDoesNotCoverThisOne() {
        String functionArn = createFunction("other-item-" + suffix());
        String apiId = createApi("/items/{id}", "GET", "AWS_PROXY", functionArn, null);
        addPermission(functionArn, "arn:aws:execute-api:" + REGION + ":" + ACCOUNT + ":" + apiId + "/*/GET/items/7");

        execute(apiId, "/items/42").statusCode(500);

        verify(lambdaService, never()).invokeTarget(any(), any(), any(), any());
    }

    @Test
    void grantForTheConcreteRequestPathCoversAGreedyResource() {
        String functionArn = createFunction("greedy-" + suffix());
        String apiId = createApi("/items/{proxy+}", "GET", "AWS_PROXY", functionArn, null);
        addPermission(functionArn, "arn:aws:execute-api:" + REGION + ":" + ACCOUNT + ":" + apiId + "/*/GET/items/a/b");

        execute(apiId, "/items/a/b").statusCode(200).body(equalTo("invoked"));

        verify(lambdaService).invokeTarget(any(), eq(functionArn), any(), eq(InvocationType.RequestResponse));
    }

    @Test
    void crossRegionFunctionIsAuthorizedInTheFunctionsRegion() {
        String functionArn = createFunction(OTHER_REGION, "cross-region-" + suffix());
        String apiId = createApi("AWS_PROXY", functionArn, null);
        addPermission(functionArn, "arn:aws:execute-api:" + OTHER_REGION + ":" + ACCOUNT + ":" + apiId + "/*/GET/items");

        execute(apiId).statusCode(200).body(equalTo("invoked"));

        verify(lambdaService).invokeTarget(any(), eq(functionArn), any(), eq(InvocationType.RequestResponse));
    }

    @Test
    void crossRegionGrantInTheApisRegionDoesNotCoverTheCall() {
        String functionArn = createFunction(OTHER_REGION, "api-region-" + suffix());
        String apiId = createApi("AWS_PROXY", functionArn, null);
        addPermission(functionArn, "arn:aws:execute-api:" + REGION + ":" + ACCOUNT + ":" + apiId + "/*/GET/items");

        execute(apiId).statusCode(500);

        verify(lambdaService, never()).invokeTarget(any(), any(), any(), any());
    }

    /**
     * Creates a role {@code service} may assume, only for {@code sourceArn} when it is not null, with
     * {@code policy} inline, deleted after the test.
     */
    private String createRole(String account, String service, String sourceArn, String policy) {
        String condition = sourceArn == null ? ""
                : ",\"Condition\":{\"ArnLike\":{\"aws:SourceArn\":\"" + sourceArn + "\"}}";
        return EnforcementFixtures.createRole(roleCleanup, RestAssured.port, account, "/", "integration-" + suffix(),
                "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"Service\":\""
                        + service + "\"},\"Action\":\"sts:AssumeRole\"" + condition + "}]}", policy);
    }

    private static String rolePolicy(String action, String resource) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":["
                + EnforcementFixtures.statement("Allow", action, resource) + "]}";
    }

    private static String suffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    /** A statement on invoking any function, for calls made in {@code region}. */
    private static String invokeCalledIn(String effect, String region) {
        return "{\"Effect\":\"" + effect + "\",\"Action\":\"lambda:InvokeFunction\",\"Resource\":\"*\",\"Condition\":"
                + EnforcementFixtures.condition("StringEquals", "aws:RequestedRegion", region) + "}";
    }

    private static ValidatableResponse execute(String apiId) {
        return execute(apiId, "/items");
    }

    private static ValidatableResponse execute(String apiId, String path) {
        return given().when().get("/execute-api/" + apiId + "/test" + path).then();
    }

    private String createApi(String type, String functionArn, String credentials) {
        return createApi("/items", "GET", type, functionArn, credentials);
    }

    private String createApi(String resourcePath, String httpMethod, String type, String functionArn,
                             String credentials) {
        String apiId = createLambdaRestApi(resourcePath, httpMethod, type, functionArn, credentials);
        cleanup.push(() -> apiGateway().delete("/restapis/" + apiId).then().statusCode(202));
        return apiId;
    }

    /** An API whose {@code AWS_IAM} method passes its caller through to the function. */
    private String createIamApi(String type, String functionArn) {
        String apiId = createLambdaRestApi("/items", "POST", "AWS_IAM", type, functionArn, "arn:aws:iam::*:user/*");
        cleanup.push(() -> apiGateway().delete("/restapis/" + apiId).then().statusCode(202));
        return apiId;
    }

    private String createFunction(String name) {
        return createFunction(REGION, name);
    }

    private String createFunction(String region, String name) {
        return createFunction(ACCOUNT, region, name);
    }

    private String createFunction(String account, String region, String name) {
        lambda(account, region)
                .body("""
                        {"FunctionName":"%s","Runtime":"nodejs20.x","Handler":"index.handler",
                         "Role":"arn:aws:iam::%s:role/lambda-role"}""".formatted(name, account))
        .when()
                .post("/2015-03-31/functions")
        .then()
                .statusCode(201);
        cleanup.push(() -> lambda(account, region).delete("/2015-03-31/functions/{name}", name).then()
                .statusCode(204));
        return "arn:aws:lambda:" + region + ":" + account + ":function:" + name;
    }

    private static void addPermission(String functionArn, String sourceArn) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("StatementId", "s-" + suffix());
        request.put("Action", "lambda:InvokeFunction");
        request.put("Principal", "apigateway.amazonaws.com");
        request.put("SourceArn", sourceArn);
        lambda(AwsArnUtils.parse(functionArn).region()).body(request)
                .post("/2015-03-31/functions/{name}/policy", functionArn).then().statusCode(201);
    }

    private static void tagForOrders(String functionArn) {
        lambda(REGION).body("{\"Tags\":{\"team\":\"orders\"}}").post("/2017-03-31/tags/{arn}", functionArn)
                .then().statusCode(204);
    }

    private static RequestSpecification lambda(String region) {
        return lambda(ACCOUNT, region);
    }

    private static RequestSpecification lambda(String account, String region) {
        return signed(account, "lambda", region).contentType("application/json");
    }
}
