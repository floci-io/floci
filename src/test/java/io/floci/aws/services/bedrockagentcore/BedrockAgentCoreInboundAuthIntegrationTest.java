package io.floci.aws.services.bedrockagentcore;

import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

/**
 * AgentCore's inbound auth under IAM enforcement. The developer guide: "An AgentCore Runtime can support either IAM
 * SigV4 or JWT Bearer Token based inbound auth, but not both simultaneously". A runtime or harness configured with a
 * {@code customJWTAuthorizer} is invoked with a bearer token, which IAM leaves to it; one taking SigV4 is not.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class BedrockAgentCoreInboundAuthIntegrationTest {

    private static final String ADMIN = "test";
    private static final String ROLE = "arn:aws:iam::000000000000:role/agent";
    private static final String JWT_AUTHORIZER = """
            {"customJWTAuthorizer": {"discoveryUrl":
              "https://cognito-idp.us-east-1.amazonaws.com/us-east-1_example/.well-known/openid-configuration",
              "allowedClients": ["client"]}}""";
    private static final String BEARER = "Bearer eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ1c2VyIn0.c2lnbmF0dXJl";

    @Test
    void aRuntimeTakingJwtBearerTokensIsInvokedWithOne() {
        String arn = createRuntime(JWT_AUTHORIZER);

        invokeRuntime(arn, null, BEARER)
                .statusCode(200)
                .body("output", equalTo("yes"));
    }

    @Test
    void aRuntimeTakingSigV4RefusesABearerToken() {
        String arn = createRuntime(null);

        invokeRuntime(arn, null, BEARER)
                .statusCode(400)
                .body("__type", equalTo("IncompleteSignatureException"));
    }

    @Test
    void anUnsignedInvocationIsRefused() {
        String arn = createRuntime(JWT_AUTHORIZER);

        given()
                .contentType("application/json")
                .body("{\"prompt\":\"hi\"}")
        .when()
                .post("/runtimes/" + arn + "/invocations")
        .then()
                .statusCode(403)
                .header("x-amzn-ErrorType", "MissingAuthenticationTokenException");
    }

    @Test
    void theDefaultEndpointServesTheNewestVersionsInboundAuth() {
        // "When you update your AgentCore Runtime, a new version is created but the DEFAULT endpoint automatically
        // updates to reference it", while an endpoint created on version 1 keeps serving version 1.
        String arn = createRuntime(null);
        String id = arn.substring(arn.indexOf("runtime/") + "runtime/".length());
        given().contentType("application/json").header("Authorization", auth(ADMIN, "bedrock-agentcore"))
                .body("{\"name\": \"pinned\", \"agentRuntimeVersion\": \"1\"}")
                .when().put("/runtimes/" + id + "/runtime-endpoints/")
                .then().statusCode(202);
        given().contentType("application/json").header("Authorization", auth(ADMIN, "bedrock-agentcore"))
                .body(runtimeBody(null, JWT_AUTHORIZER))
                .when().put("/runtimes/" + id + "/")
                .then().statusCode(202);

        invokeRuntime(arn, null, BEARER).statusCode(200);
        invokeRuntime(arn, "DEFAULT", BEARER).statusCode(200);
        invokeRuntime(arn, "pinned", BEARER)
                .statusCode(400)
                .body("__type", equalTo("IncompleteSignatureException"));
    }

    @Test
    void aHarnessTakingJwtBearerTokensIsInvokedWithOne() {
        String jwtHarness = createHarness(JWT_AUTHORIZER);
        String sigV4Harness = createHarness(null);

        invokeHarness(jwtHarness, null).statusCode(200);
        invokeHarness(jwtHarness, "DEFAULT").statusCode(200);
        invokeHarness(sigV4Harness, null)
                .statusCode(400)
                .body(containsString("IncompleteSignatureException"));
    }

    @Test
    void aHarnessEndpointThatServesNoVersionTakesNoBearerToken() {
        String jwtHarness = createHarness(JWT_AUTHORIZER);

        invokeHarness(jwtHarness, "other")
                .statusCode(400)
                .body(containsString("IncompleteSignatureException"));
    }

    private static String createRuntime(String authorizer) {
        return given().contentType("application/json").header("Authorization", auth(ADMIN, "bedrock-agentcore"))
                .body(runtimeBody("inbound_" + UUID.randomUUID().toString().substring(0, 8), authorizer))
                .when().put("/runtimes/")
                .then().statusCode(202)
                .extract().path("agentRuntimeArn");
    }

    private static String runtimeBody(String name, String authorizer) {
        return "{" + (name == null ? "" : "\"agentRuntimeName\": \"" + name + "\", ")
                + "\"agentRuntimeArtifact\": {\"containerConfiguration\": {\"containerUri\": \"x:latest\"}},"
                + " \"networkConfiguration\": {\"networkMode\": \"PUBLIC\"}, \"roleArn\": \"" + ROLE + "\""
                + (authorizer == null ? "" : ", \"authorizerConfiguration\": " + authorizer) + "}";
    }

    private static ValidatableResponse invokeRuntime(String arn, String qualifier, String authorization) {
        return given()
                .header("Authorization", authorization)
                .queryParams(qualifier == null ? Map.of() : Map.of("qualifier", qualifier))
                .contentType("application/json")
                .body("{\"prompt\":\"hi\"}")
        .when()
                .post("/runtimes/" + arn + "/invocations")
        .then();
    }

    private static String createHarness(String authorizer) {
        return given().contentType("application/json").header("Authorization", auth(ADMIN, "bedrock-agentcore"))
                .body("{\"harnessName\": \"inbound_" + UUID.randomUUID().toString().substring(0, 8)
                        + "\", \"executionRoleArn\": \"" + ROLE + "\""
                        + (authorizer == null ? "" : ", \"authorizerConfiguration\": " + authorizer) + "}")
                .when().post("/harnesses")
                .then().statusCode(201)
                .extract().path("harness.arn");
    }

    private static ValidatableResponse invokeHarness(String harnessArn, String qualifier) {
        return given()
                .header("Authorization", BEARER)
                .header("X-Amzn-Bedrock-AgentCore-Runtime-Session-Id", "session-0123456789abcdef0123456789abcdef")
                .queryParam("harnessArn", harnessArn)
                .queryParams(qualifier == null ? Map.of() : Map.of("qualifier", qualifier))
                .contentType("application/json")
                .body("{\"messages\": [{\"role\": \"user\", \"content\": [{\"text\": \"Hi\"}]}]}")
        .when()
                .post("/harnesses/invoke")
        .then();
    }
}
