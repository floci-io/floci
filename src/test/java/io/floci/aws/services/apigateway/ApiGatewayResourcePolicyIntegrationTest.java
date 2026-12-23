package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.SignedSession;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testutil.ExecuteApiRequestSigner;
import io.floci.aws.testutil.LogCapture;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.http.ContentType;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;

import static io.floci.aws.services.apigateway.ApiGatewayMockMethodFixtures.createMockMethod;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * With IAM enforcement on, a REST API's resource policy decides who may call its methods, as measured on AWS
 * (floci-io/floci#4898, matrix S3, eu-west-1, 2026-10-02): on an {@code AWS_IAM} method the signing role session is
 * checked for {@code execute-api:Invoke} on the method's ARN once its signature holds, on a {@code NONE} method the
 * caller is anonymous, and a refusal is a 403 {@code AccessDeniedException} whose {@code Message} names the caller
 * and the method's ARN with its account masked. An API without a policy leaves the signing caller to its own policies
 * and lets the anonymous one through. A MOCK integration stands in for the backend, so a 200 says the call got past
 * the policy.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class ApiGatewayResourcePolicyIntegrationTest {

    private static final String ACCOUNT = "471622223333";
    private static final String MASKED_ACCOUNT = "********3333";
    private static final String OTHER_ACCOUNT = "582944445555";
    private static final String REGION = "eu-west-1";
    private static final String STAGE = "v1";
    private static final String SESSION = "policy-session";
    private static final String CALLER_ADDRESS = "127.0.0.1/32";
    private static final String ANOTHER_ADDRESS_RANGE = "10.0.0.0/8";
    private static final String NO_EXECUTE_API_GRANT = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"sts:GetCallerIdentity","Resource":"*"}]}""";
    private static final String INVOKE_ANYTHING = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"execute-api:Invoke","Resource":"*"}]}""";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final Deque<Runnable> deletions = new ArrayDeque<>();

    @AfterEach
    void deleteApis() {
        while (!deletions.isEmpty()) {
            deletions.pop().run();
        }
    }

    @Test
    void theRoleThePolicyAllowsReachesTheIamMethod() throws Exception {
        String roleA = role("policy-role-a", NO_EXECUTE_API_GRANT);
        String apiId = measuredApi(roleA, CALLER_ADDRESS);

        signedGet(apiId, "x", session(roleA)).statusCode(200).body("reached", equalTo("integration"));
    }

    @Test
    void anotherRoleIsRefusedByThePolicysExplicitDeny() throws Exception {
        String roleA = role("policy-role-a", NO_EXECUTE_API_GRANT);
        String roleB = role("policy-role-b", NO_EXECUTE_API_GRANT);
        String apiId = measuredApi(roleA, CALLER_ADDRESS);

        signedGet(apiId, "x", session(roleB))
                .statusCode(403)
                .header("x-amzn-ErrorType", "AccessDeniedException")
                .contentType(ContentType.JSON)
                .body("Message", equalTo(explicitDenyOf(roleB, apiId)));
    }

    @Test
    void anExplicitDenyWinsOverTheCallersOwnAllow() throws Exception {
        String roleA = role("policy-role-a", NO_EXECUTE_API_GRANT);
        String roleC = role("policy-role-c", INVOKE_ANYTHING);
        String apiId = measuredApi(roleA, CALLER_ADDRESS);

        signedGet(apiId, "x", session(roleC))
                .statusCode(403)
                .body("Message", endsWith(" with an explicit deny in a resource-based policy"));
    }

    @Test
    void eitherThePolicyOrTheCallersOwnPoliciesMayAllowACallerOfTheApisAccount() throws Exception {
        String roleA = role("policy-role-a", NO_EXECUTE_API_GRANT);
        String roleB = role("policy-role-b", NO_EXECUTE_API_GRANT);
        String roleC = role("policy-role-c", INVOKE_ANYTHING);
        String apiId = api("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Principal":{"AWS":["%s"]},"Action":"execute-api:Invoke",
                   "Resource":"execute-api:/*/GET/x"}]}""".formatted(roleA));

        signedGet(apiId, "x", session(roleA)).statusCode(200);
        signedGet(apiId, "x", session(roleC)).statusCode(200);
        signedGet(apiId, "x", session(roleB))
                .statusCode(403)
                .header("x-amzn-ErrorType", "AccessDeniedException")
                .body("Message", startsWith("User: arn:aws:sts::" + ACCOUNT + ":assumed-role/" + roleName(roleB)
                        + "/" + SESSION + " is not authorized to perform: execute-api:Invoke on resource: "
                        + maskedMethodArn(apiId, "GET", "x")));
    }

    /**
     * A caller of another account than the API's needs both allows, as for any resource of another account: its own
     * policies' and the API's policy's.
     */
    @Test
    void aCallerOfAnotherAccountBothPoliciesAllowReachesTheIamMethod() throws Exception {
        String caller = role(OTHER_ACCOUNT, "policy-role-x", INVOKE_ANYTHING);
        String apiId = api(allowing(caller, "x"));

        signedGet(apiId, "x", session(caller)).statusCode(200).body("reached", equalTo("integration"));
    }

    @Test
    void aCallerOfAnotherAccountOnlyTheApisPolicyAllowsIsRefused() throws Exception {
        String caller = role(OTHER_ACCOUNT, "policy-role-x", NO_EXECUTE_API_GRANT);
        String apiId = api(allowing(caller, "x"));

        signedGet(apiId, "x", session(caller))
                .statusCode(403)
                .header("x-amzn-ErrorType", "AccessDeniedException")
                .contentType(ContentType.JSON)
                .body("Message", startsWith(refusalOfTheOtherAccounts(caller, apiId)));
    }

    @Test
    void aCallerOfAnotherAccountOnlyItsOwnPoliciesAllowIsRefused() throws Exception {
        String caller = role(OTHER_ACCOUNT, "policy-role-x", INVOKE_ANYTHING);
        String apiId = api(allowing(caller, "open"));

        signedGet(apiId, "x", session(caller))
                .statusCode(403)
                .header("x-amzn-ErrorType", "AccessDeniedException")
                .contentType(ContentType.JSON)
                .body("Message", startsWith(refusalOfTheOtherAccounts(caller, apiId)));
    }

    @Test
    void aPresignedCallerIsTheOneItsQueryCredentialNames() throws Exception {
        String roleA = role("policy-role-a", NO_EXECUTE_API_GRANT);
        String roleB = role("policy-role-b", NO_EXECUTE_API_GRANT);
        String apiId = measuredApi(roleA, CALLER_ADDRESS);

        presignedGet(apiId, "x", session(roleA), null).statusCode(200).body("reached", equalTo("integration"));
        presignedGet(apiId, "x", session(roleB), null)
                .statusCode(403)
                .header("x-amzn-ErrorType", "AccessDeniedException")
                .body("Message", equalTo(explicitDenyOf(roleB, apiId)));
    }

    /**
     * A presigned call is verified by its query credential alone, so the header beside it is nobody's signature: the
     * local-dev key it names, which no policy is checked for, does not stand in for the caller who signed.
     */
    @Test
    void aPresignedCallerIsNotExemptedByAnAuthorizationHeaderNamingTheLocalDevKey() throws Exception {
        String roleA = role("policy-role-a", NO_EXECUTE_API_GRANT);
        String roleB = role("policy-role-b", NO_EXECUTE_API_GRANT);
        String apiId = measuredApi(roleA, CALLER_ADDRESS);

        presignedGet(apiId, "x", session(roleB), unverifiedAuthorization("test"))
                .statusCode(403)
                .header("x-amzn-ErrorType", "AccessDeniedException")
                .body("Message", equalTo(explicitDenyOf(roleB, apiId)));
    }

    @Test
    void aPresignedCallerIsNotTakenForTheAllowedRoleAnAuthorizationHeaderNames() throws Exception {
        String roleA = role("policy-role-a", NO_EXECUTE_API_GRANT);
        String roleB = role("policy-role-b", NO_EXECUTE_API_GRANT);
        String apiId = measuredApi(roleA, CALLER_ADDRESS);

        presignedGet(apiId, "x", session(roleB), unverifiedAuthorization(session(roleA).accessKeyId()))
                .statusCode(403)
                .header("x-amzn-ErrorType", "AccessDeniedException")
                .body("Message", equalTo(explicitDenyOf(roleB, apiId)));
    }

    @Test
    void anUnsignedCallToTheIamMethodIsStillMissingItsToken() {
        String roleA = role("policy-role-a", NO_EXECUTE_API_GRANT);
        String apiId = measuredApi(roleA, CALLER_ADDRESS);

        given().when().get(executePath(apiId, "x")).then()
                .statusCode(403)
                .header("x-amzn-ErrorType", "MissingAuthenticationTokenException")
                .body("message", equalTo("Missing Authentication Token"));
    }

    @Test
    void anAnonymousCallerFromADeniedAddressIsRefused() {
        String roleA = role("policy-role-a", NO_EXECUTE_API_GRANT);
        String apiId = measuredApi(roleA, CALLER_ADDRESS);

        given().when().get(executePath(apiId, "open")).then()
                .statusCode(403)
                .header("x-amzn-ErrorType", "AccessDeniedException")
                .contentType(ContentType.JSON)
                .body("Message", equalTo("User: anonymous is not authorized to perform: execute-api:Invoke"
                        + " on resource: " + maskedMethodArn(apiId, "GET", "open")
                        + " with an explicit deny in a resource-based policy"));
        given().when().get(userRequestPath(apiId, "open")).then()
                .statusCode(403)
                .header("x-amzn-ErrorType", "AccessDeniedException");
    }

    @Test
    void anAnonymousCallerThePolicyRefusesIsLogged() {
        String roleA = role("policy-role-a", NO_EXECUTE_API_GRANT);
        String apiId = measuredApi(roleA, CALLER_ADDRESS);

        List<String> logged = refusalsLogged(apiId,
                () -> given().when().get(executePath(apiId, "open")).then().statusCode(403));

        assertEquals(List.of("IAM enforcement DENY: anonymous action=execute-api:Invoke resource="
                + methodArn(apiId, "GET", "open")), logged);
    }

    @Test
    void aSignedCallerThePolicyRefusesIsLoggedByItsSession() throws Exception {
        String roleA = role("policy-role-a", NO_EXECUTE_API_GRANT);
        String roleB = role("policy-role-b", NO_EXECUTE_API_GRANT);
        String apiId = measuredApi(roleA, CALLER_ADDRESS);
        SignedSession session = session(roleB);

        List<String> logged = refusalsLogged(apiId, () -> signedGet(apiId, "x", session).statusCode(403));

        assertEquals(List.of("IAM enforcement DENY: akid=" + session.accessKeyId() + " caller=arn:aws:sts::" + ACCOUNT
                + ":assumed-role/" + roleName(roleB) + "/" + SESSION + " action=execute-api:Invoke resource="
                + methodArn(apiId, "GET", "x")), logged);
    }

    @Test
    void anAnonymousCallerFromAnotherAddressReachesTheOpenMethod() {
        String roleA = role("policy-role-a", NO_EXECUTE_API_GRANT);
        String apiId = measuredApi(roleA, ANOTHER_ADDRESS_RANGE);

        given().when().get(executePath(apiId, "open")).then()
                .statusCode(200).body("reached", equalTo("integration"));
    }

    @Test
    void aMethodThatAuthenticatesNobodyIsCalledAnonymouslyEvenWhenSigned() throws Exception {
        String roleA = role("policy-role-a", NO_EXECUTE_API_GRANT);
        String apiId = api("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Principal":{"AWS":["%s"]},"Action":"execute-api:Invoke",
                   "Resource":"execute-api:/*/GET/*"}]}""".formatted(roleA));
        String refused = "User: anonymous is not authorized to perform: execute-api:Invoke on resource: "
                + maskedMethodArn(apiId, "GET", "open")
                + " because no resource-based policy allows the execute-api:Invoke action";

        given().when().get(executePath(apiId, "open")).then()
                .statusCode(403)
                .header("x-amzn-ErrorType", "AccessDeniedException")
                .body("Message", equalTo(refused));
        signedGet(apiId, "open", session(roleA)).statusCode(403).body("Message", equalTo(refused));
        signedGet(apiId, "x", session(roleA)).statusCode(200);
    }

    /**
     * An API without a policy is one whose policy neither allows nor denies: the developer guide's Table A leaves a
     * caller of the API's account to its own policies, which must allow the call. A method that authenticates nobody
     * still lets the anonymous caller through.
     */
    @Test
    void anApiWithoutAPolicyLeavesTheSigningCallerToItsOwnPolicies() throws Exception {
        String roleB = role("policy-role-b", NO_EXECUTE_API_GRANT);
        String roleC = role("policy-role-c", INVOKE_ANYTHING);
        String apiId = api(null);

        signedGet(apiId, "x", session(roleC)).statusCode(200).body("reached", equalTo("integration"));
        signedGet(apiId, "x", session(roleB))
                .statusCode(403)
                .header("x-amzn-ErrorType", "AccessDeniedException")
                .contentType(ContentType.JSON)
                .body("Message", startsWith("User: arn:aws:sts::" + ACCOUNT + ":assumed-role/" + roleName(roleB)
                        + "/" + SESSION + " is not authorized to perform: execute-api:Invoke on resource: "
                        + maskedMethodArn(apiId, "GET", "x")));
        given().when().get(executePath(apiId, "open")).then()
                .statusCode(200).body("reached", equalTo("integration"));
        given().when().get(executePath(apiId, "x")).then()
                .statusCode(403)
                .header("x-amzn-ErrorType", "MissingAuthenticationTokenException");
    }

    /**
     * A caller of another account needs the API's policy to allow it as well as its own, the guide's Table B, so an
     * API without a policy refuses it whatever its own policies allow.
     */
    @Test
    void anApiWithoutAPolicyRefusesACallerOfAnotherAccount() throws Exception {
        String caller = role(OTHER_ACCOUNT, "policy-role-x", INVOKE_ANYTHING);
        String apiId = api(null);

        signedGet(apiId, "x", session(caller))
                .statusCode(403)
                .header("x-amzn-ErrorType", "AccessDeniedException")
                .contentType(ContentType.JSON)
                .body("Message", startsWith(refusalOfTheOtherAccounts(caller, apiId)));
    }

    @Test
    void anAnyMethodIsCheckedByTheVerbOfTheRequest() {
        String apiId = api("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Principal":"*","Action":"execute-api:Invoke",
                   "Resource":"execute-api:/*/POST/any"}]}""");

        given().when().post(executePath(apiId, "any")).then()
                .statusCode(200).body("reached", equalTo("integration"));
        given().when().get(executePath(apiId, "any")).then()
                .statusCode(403)
                .body("Message", equalTo("User: anonymous is not authorized to perform: execute-api:Invoke"
                        + " on resource: " + maskedMethodArn(apiId, "GET", "any")
                        + " because no resource-based policy allows the execute-api:Invoke action"));
    }

    @Test
    void aCustomisedAccessDeniedGatewayResponseShapesTheRefusal() {
        String roleA = role("policy-role-a", NO_EXECUTE_API_GRANT);
        String apiId = measuredApi(roleA, CALLER_ADDRESS);
        apiGateway().body("{\"statusCode\":\"418\","
                        + "\"responseParameters\":{\"gatewayresponse.header.x-refused-by\":\"'policy'\"},"
                        + "\"responseTemplates\":{\"application/json\":"
                        + "\"{\\\"refused\\\":$context.error.messageString}\"}}")
                .put("/restapis/" + apiId + "/gatewayresponses/ACCESS_DENIED").then().statusCode(201);

        given().when().get(executePath(apiId, "open")).then()
                .statusCode(418)
                .header("x-refused-by", "policy")
                .header("x-amzn-ErrorType", "AccessDeniedException")
                .body("refused", equalTo("User: anonymous is not authorized to perform: execute-api:Invoke"
                        + " on resource: " + maskedMethodArn(apiId, "GET", "open")
                        + " with an explicit deny in a resource-based policy"));
    }

    /**
     * The API of the measured fixture: {@code GET /x} under AWS_IAM, which the policy allows {@code allowedRole} and
     * denies every other principal, and {@code GET /open} under NONE, which it allows everyone and denies callers
     * from {@code deniedAddresses}.
     */
    private String measuredApi(String allowedRole, String deniedAddresses) {
        return api("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Principal":{"AWS":["%1$s"]},"Action":"execute-api:Invoke",
                   "Resource":"execute-api:/*/GET/x"},
                  {"Effect":"Deny","Principal":"*","Action":"execute-api:Invoke",
                   "Resource":"execute-api:/*/GET/x",
                   "Condition":{"ForAllValues:ArnNotEquals":{"aws:PrincipalArn":["%1$s"]}}},
                  {"Effect":"Allow","Principal":"*","Action":"execute-api:Invoke",
                   "Resource":"execute-api:/*/GET/open"},
                  {"Effect":"Deny","Principal":"*","Action":"execute-api:Invoke",
                   "Resource":"execute-api:/*/GET/open",
                   "Condition":{"IpAddress":{"aws:SourceIp":"%2$s"}}}]}""".formatted(allowedRole, deniedAddresses));
    }

    /** A policy whose one statement allows {@code roleArn} to call {@code GET /pathPart}, and names no other path. */
    private static String allowing(String roleArn, String pathPart) {
        return """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Principal":{"AWS":["%s"]},"Action":"execute-api:Invoke",
                   "Resource":"execute-api:/*/GET/%s"}]}""".formatted(roleArn, pathPart);
    }

    /** A deployed REST API with {@code policy}, or none for null: GET /x AWS_IAM, GET /open NONE, ANY /any NONE. */
    private String api(String policy) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("name", "resource-policy-" + UUID.randomUUID().toString().substring(0, 8));
        if (policy != null) {
            request.put("policy", policy);
        }
        String apiId = apiGateway().body(request).post("/restapis").then().statusCode(201).extract().path("id");
        deletions.push(() -> apiGateway().delete("/restapis/" + apiId).then().statusCode(202));
        String rootId = apiGateway().get("/restapis/" + apiId + "/resources")
                .then().statusCode(200).extract().path("item[0].id");
        createMockMethod(ApiGatewayResourcePolicyIntegrationTest::apiGateway, apiId, rootId, "x", "GET", "AWS_IAM");
        createMockMethod(ApiGatewayResourcePolicyIntegrationTest::apiGateway, apiId, rootId, "open", "GET", "NONE");
        createMockMethod(ApiGatewayResourcePolicyIntegrationTest::apiGateway, apiId, rootId, "any", "ANY", "NONE");
        String deploymentId = apiGateway().body("{}").post("/restapis/" + apiId + "/deployments")
                .then().statusCode(201).extract().path("id");
        apiGateway().body("{\"stageName\":\"" + STAGE + "\",\"deploymentId\":\"" + deploymentId + "\"}")
                .post("/restapis/" + apiId + "/stages").then().statusCode(201);
        return apiId;
    }

    /** A role of the API's account that the account's root may assume, named apart for each test. */
    private String role(String name, String policy) {
        return role(ACCOUNT, name, policy);
    }

    /** As above, in {@code account}. */
    private String role(String account, String name, String policy) {
        return EnforcementFixtures.createRole(cleanup, RestAssured.port, account, "/",
                name + "-" + UUID.randomUUID().toString().substring(0, 8), policy);
    }

    private static String roleName(String roleArn) {
        return roleArn.substring(roleArn.lastIndexOf('/') + 1);
    }

    /** A session of {@code roleArn}, assumed by the root of the role's own account. */
    private static SignedSession session(String roleArn) {
        return EnforcementFixtures.assumeRoleForSigning(RestAssured.port, roleArn, SESSION);
    }

    private static ValidatableResponse signedGet(String apiId, String pathPart, SignedSession session)
            throws Exception {
        return EnforcementFixtures.executeApiGet(RestAssured.port, userRequestPath(apiId, pathPart), session, REGION);
    }

    /** A presigned GET by {@code session}, with {@code authorization} as its Authorization header unless null. */
    private static ValidatableResponse presignedGet(String apiId, String pathPart, SignedSession session,
                                                    String authorization) throws Exception {
        String path = userRequestPath(apiId, pathPart);
        String query = ExecuteApiRequestSigner.presignedQueryString("GET", path, "localhost:" + RestAssured.port,
                session.accessKeyId(), session.secretAccessKey(), REGION, Instant.now(), 300,
                session.sessionToken());
        RequestSpecification request = given().urlEncodingEnabled(false);
        if (authorization != null) {
            request = request.header("Authorization", authorization);
        }
        return request.when().get(path + "?" + query).then();
    }

    /** An Authorization header naming {@code accessKeyId} in a well-formed credential, with a signature nobody made. */
    private static String unverifiedAuthorization(String accessKeyId) {
        return "AWS4-HMAC-SHA256 Credential=" + accessKeyId + "/20261002/" + REGION
                + "/execute-api/aws4_request, SignedHeaders=host, Signature=x";
    }

    /** The refusal of the measured API's {@code GET /x} to a session of {@code roleArn}, which its policy denies. */
    private static String explicitDenyOf(String roleArn, String apiId) {
        return "User: arn:aws:sts::" + ACCOUNT + ":assumed-role/" + roleName(roleArn) + "/" + SESSION
                + " is not authorized to perform: execute-api:Invoke on resource: "
                + maskedMethodArn(apiId, "GET", "x")
                + " with an explicit deny in a resource-based policy";
    }

    /**
     * How the refusal of {@code GET /x} to a session of {@code roleArn}, a role of the other account, starts: the
     * caller is named in its own account, and the method's ARN keeps the API's account, masked.
     */
    private static String refusalOfTheOtherAccounts(String roleArn, String apiId) {
        return "User: arn:aws:sts::" + OTHER_ACCOUNT + ":assumed-role/" + roleName(roleArn) + "/" + SESSION
                + " is not authorized to perform: execute-api:Invoke on resource: "
                + maskedMethodArn(apiId, "GET", "x");
    }

    private static String executePath(String apiId, String pathPart) {
        return "/execute-api/" + apiId + "/" + STAGE + "/" + pathPart;
    }

    private static String userRequestPath(String apiId, String pathPart) {
        return "/restapis/" + apiId + "/" + STAGE + "/_user_request_/" + pathPart;
    }

    /** The refusals the enforcement filter logs naming {@code apiId} while {@code call} runs. */
    private static List<String> refusalsLogged(String apiId, Callable<?> call) {
        return LogCapture.capture(IamEnforcementFilter.class, () -> {
            try {
                call.call();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }).stream().map(LogCapture::formatted)
                .filter(line -> line.startsWith("IAM enforcement DENY") && line.contains(apiId)).toList();
    }

    private static String methodArn(String apiId, String verb, String pathPart) {
        return methodArn(ACCOUNT, apiId, verb, pathPart);
    }

    private static String maskedMethodArn(String apiId, String verb, String pathPart) {
        return methodArn(MASKED_ACCOUNT, apiId, verb, pathPart);
    }

    private static String methodArn(String account, String apiId, String verb, String pathPart) {
        return "arn:aws:execute-api:" + REGION + ":" + account + ":" + apiId + "/" + STAGE + "/" + verb + "/"
                + pathPart;
    }

    private static RequestSpecification apiGateway() {
        return given().header("Authorization", auth(ACCOUNT, REGION, "apigateway")).contentType(ContentType.JSON);
    }
}
