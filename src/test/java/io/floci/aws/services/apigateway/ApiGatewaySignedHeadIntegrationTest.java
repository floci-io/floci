package io.floci.aws.services.apigateway;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.SignedSession;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.http.ContentType;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.UUID;

import static io.floci.aws.services.apigateway.ApiGatewayMockMethodFixtures.createMockMethod;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.executeApiInvokePolicy;
import static io.restassured.RestAssured.given;

/**
 * With IAM enforcement on, a SigV4-signed {@code HEAD} of a REST API's {@code AWS_IAM} method is verified as a
 * {@code HEAD} and authorized as one: the signing session is asked for {@code execute-api:Invoke} on the method ARN
 * whose verb is {@code HEAD}, the verb the guide's {@code METHOD_HTTP_VERB} stands for, one "supported by the specified
 * resources", which may be any of "DELETE, GET, HEAD, OPTIONS, PATCH, POST, and PUT". Each of the three execute entry
 * points does so, on the resource's {@code HEAD} method and on its {@code ANY} one. A MOCK integration stands in for
 * the backend, so a 200 says the call got past the check; a {@code HEAD} answer carries no body, so a refusal is told
 * by its status and its {@code x-amzn-ErrorType}.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class ApiGatewaySignedHeadIntegrationTest {

    private static final String ACCOUNT = "471622224444";
    private static final String REGION = "eu-west-1";
    private static final String STAGE = "v1";
    private static final String SESSION = "head-session";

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
    void aGrantOnTheMethodArnNamingHeadLetsTheSignedHeadThroughOnEachEntryPoint() throws Exception {
        String apiId = api();
        SignedSession session = session(role("head-allowed", executeApiInvokePolicy(methodArn(apiId, "HEAD", "head"))));

        for (String path : entryPoints(apiId, "head")) {
            signedHead(path, "HEAD", session).statusCode(200);
        }
    }

    @Test
    void aGrantOnTheGetOfThePathDoesNotAllowItsHead() throws Exception {
        String apiId = api();
        SignedSession session = session(role("head-get-only", executeApiInvokePolicy(methodArn(apiId, "GET", "head"))));

        for (String path : entryPoints(apiId, "head")) {
            signedHead(path, "HEAD", session).statusCode(403).header("x-amzn-ErrorType", "AccessDeniedException");
        }
    }

    @Test
    void anAnyMethodChecksAHeadAsAHead() throws Exception {
        String apiId = api();
        SignedSession head = session(role("any-head", executeApiInvokePolicy(methodArn(apiId, "HEAD", "any"))));
        SignedSession get = session(role("any-get", executeApiInvokePolicy(methodArn(apiId, "GET", "any"))));

        for (String path : entryPoints(apiId, "any")) {
            signedHead(path, "HEAD", head).statusCode(200);
            signedHead(path, "HEAD", get).statusCode(403).header("x-amzn-ErrorType", "AccessDeniedException");
        }
    }

    @Test
    void aHeadSignedAsAGetIsRefusedItsSignature() throws Exception {
        String apiId = api();
        SignedSession session = session(role("head-signed-get", executeApiInvokePolicy(methodArn(apiId, "*", "head"))));

        for (String path : entryPoints(apiId, "head")) {
            signedHead(path, "GET", session).statusCode(403).header("x-amzn-ErrorType", "InvalidSignatureException");
        }
    }

    /** A deployed REST API of the account with {@code HEAD /head} and {@code ANY /any}, both under {@code AWS_IAM}. */
    private String api() {
        String apiId = apiGateway().body("{\"name\":\"signed-head-" + UUID.randomUUID().toString().substring(0, 8)
                + "\"}").post("/restapis").then().statusCode(201).extract().path("id");
        deletions.push(() -> apiGateway().delete("/restapis/" + apiId).then().statusCode(202));
        String rootId = apiGateway().get("/restapis/" + apiId + "/resources")
                .then().statusCode(200).extract().path("item[0].id");
        createMockMethod(ApiGatewaySignedHeadIntegrationTest::apiGateway, apiId, rootId, "head", "HEAD", "AWS_IAM");
        createMockMethod(ApiGatewaySignedHeadIntegrationTest::apiGateway, apiId, rootId, "any", "ANY", "AWS_IAM");
        String deploymentId = apiGateway().body("{}").post("/restapis/" + apiId + "/deployments")
                .then().statusCode(201).extract().path("id");
        apiGateway().body("{\"stageName\":\"" + STAGE + "\",\"deploymentId\":\"" + deploymentId + "\"}")
                .post("/restapis/" + apiId + "/stages").then().statusCode(201);
        return apiId;
    }

    /** The stage's {@code pathPart} on each execute entry point: the path form, the {@code _aws} one, the user one. */
    private static List<String> entryPoints(String apiId, String pathPart) {
        return List.of("/execute-api/" + apiId + "/" + STAGE + "/" + pathPart,
                "/_aws/execute-api/" + apiId + "/" + STAGE + "/" + pathPart,
                "/restapis/" + apiId + "/" + STAGE + "/_user_request_/" + pathPart);
    }

    private static String methodArn(String apiId, String verb, String pathPart) {
        return EnforcementFixtures.executeApiArn(REGION, ACCOUNT, apiId, STAGE + "/" + verb + "/" + pathPart);
    }

    /** A role of the API's account that the account's root may assume, named apart for each test. */
    private String role(String name, String policy) {
        return EnforcementFixtures.createRole(cleanup, RestAssured.port, ACCOUNT, "/",
                name + "-" + UUID.randomUUID().toString().substring(0, 8), policy);
    }

    /** A session of {@code roleArn}, assumed by the root of the role's own account. */
    private static SignedSession session(String roleArn) {
        return EnforcementFixtures.assumeRoleForSigning(RestAssured.port, roleArn, SESSION);
    }

    private static ValidatableResponse signedHead(String path, String signedVerb, SignedSession session)
            throws Exception {
        return EnforcementFixtures.executeApiHead(RestAssured.port, path, signedVerb, session, REGION);
    }

    private static RequestSpecification apiGateway() {
        return given().header("Authorization", auth(ACCOUNT, REGION, "apigateway")).contentType(ContentType.JSON);
    }
}
