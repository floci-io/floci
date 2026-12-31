package io.floci.aws.services.apigatewayv2;

import com.sun.net.httpserver.HttpServer;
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
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.executeApiInvokePolicy;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * With IAM enforcement on, an HTTP API route under IAM authorization is invoked only for a caller with
 * {@code execute-api} permission for the route, as the API Gateway developer guide says ("API Gateway invokes your API
 * route only if the client has execute-api permission for the route"): the verified signer's own policies are asked
 * for {@code execute-api:Invoke} on the route's ARN, and a refusal is the HTTP API's {@code 403}
 * {@code {"message":"Forbidden"}}, before the integration runs. A fixture HTTP server behind an HTTP_PROXY integration
 * counts the requests reaching it.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class HttpApiIamEnforcementIntegrationTest {

    private static final String ACCOUNT = "471622226666";
    private static final String REGION = "eu-west-1";
    private static final String STAGE = "test";
    private static final String SESSION = "route-session";
    private static final String NO_EXECUTE_API_GRANT = """
            {"Version":"2012-10-17","Statement":[
              {"Effect":"Allow","Action":"sts:GetCallerIdentity","Resource":"*"}]}""";

    private static HttpServer backend;
    private static final AtomicInteger BACKEND_HITS = new AtomicInteger();

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final Deque<Runnable> deletions = new ArrayDeque<>();

    @BeforeAll
    static void startBackend() throws Exception {
        backend = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        backend.createContext("/", exchange -> {
            BACKEND_HITS.incrementAndGet();
            byte[] body = "reached the integration".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        backend.start();
    }

    @AfterAll
    static void stopBackend() {
        if (backend != null) {
            backend.stop(0);
        }
    }

    @AfterEach
    void deleteApis() {
        while (!deletions.isEmpty()) {
            deletions.pop().run();
        }
    }

    @Test
    void aCallerWhosePoliciesAllowTheRouteReachesTheIntegration() throws Exception {
        String apiId = api();
        String role = role("route-allowed", executeApiInvokePolicy(routeArn(apiId, "iam")));
        BACKEND_HITS.set(0);

        signedGet(apiId, "iam", session(role)).statusCode(200).body(equalTo("reached the integration"));

        assertEquals(1, BACKEND_HITS.get());
    }

    @Test
    void aCallerWhosePoliciesDoNotAllowTheRouteIsRefusedBeforeTheIntegrationRuns() throws Exception {
        String apiId = api();
        String role = role("route-refused", NO_EXECUTE_API_GRANT);
        BACKEND_HITS.set(0);

        signedGet(apiId, "iam", session(role)).statusCode(403).body("message", equalTo("Forbidden"));

        assertEquals(0, BACKEND_HITS.get(), "a refused caller must not reach the integration");
    }

    @Test
    void aCallerAllowedAnotherRouteIsRefusedThisOne() throws Exception {
        String apiId = api();
        String role = role("route-other", executeApiInvokePolicy(routeArn(apiId, "open")));
        BACKEND_HITS.set(0);

        signedGet(apiId, "iam", session(role)).statusCode(403).body("message", equalTo("Forbidden"));

        assertEquals(0, BACKEND_HITS.get());
    }

    /**
     * A signed {@code HEAD} of a {@code HEAD} route is verified and authorized as a {@code HEAD}: a grant on the
     * route's ARN naming {@code HEAD} lets it through, and one on the {@code GET} beside it does not.
     */
    @Test
    void aSignedHeadIsCheckedOnTheArnOfItsOwnRoute() throws Exception {
        String apiId = api();
        String head = role("route-head", executeApiInvokePolicy(routeArn(apiId, "HEAD", "iam")));
        String get = role("route-get", executeApiInvokePolicy(routeArn(apiId, "GET", "iam")));
        BACKEND_HITS.set(0);

        signedHead(apiId, "iam", session(get)).statusCode(403);
        assertEquals(0, BACKEND_HITS.get(), "a grant on the GET route must not let the HEAD through");

        signedHead(apiId, "iam", session(head)).statusCode(200);
        assertEquals(1, BACKEND_HITS.get());
    }

    /**
     * An HTTP API holds no resource policy ("Resource policies aren't currently supported for HTTP APIs"), so a REST
     * API given the same id through Floci's override tag lends the route none: its policy allowing the role does not
     * stand in for the role's own policies, which allow nothing.
     */
    @Test
    void aRestApisPolicyUnderTheSameIdDoesNotAllowTheRoute() throws Exception {
        String apiId = api();
        String role = role("route-rest-twin", NO_EXECUTE_API_GRANT);
        Map<String, Object> twin = new LinkedHashMap<>();
        twin.put("name", "route-rest-twin");
        twin.put("tags", Map.of("floci:override-id", apiId));
        twin.put("policy", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Principal":{"AWS":"%s"},"Action":"execute-api:Invoke",
                   "Resource":"execute-api:/*"}]}""".formatted(role));
        String restApiId = apiGateway().body(twin).post("/restapis").then().statusCode(201).extract().path("id");
        deletions.push(() -> apiGateway().delete("/restapis/" + restApiId).then().statusCode(202));
        assertEquals(apiId, restApiId);
        BACKEND_HITS.set(0);

        hostSignedGet(apiId, "iam", session(role)).statusCode(403).body("message", equalTo("Forbidden"));

        assertEquals(0, BACKEND_HITS.get(), "a REST API's policy must not let the caller reach the route");
    }

    @Test
    void aRouteThatAuthenticatesNobodyChecksNoCaller() {
        String apiId = api();
        BACKEND_HITS.set(0);

        given().when().get(executePath(apiId, "open")).then()
                .statusCode(200).body(equalTo("reached the integration"));

        assertEquals(1, BACKEND_HITS.get());
    }

    /**
     * An HTTP API of the account with {@code GET /iam} and {@code HEAD /iam} under IAM authorization and
     * {@code GET /open} under none.
     */
    private String api() {
        String apiId = apiGateway().body("{\"name\":\"route-iam-" + UUID.randomUUID().toString().substring(0, 8)
                + "\",\"protocolType\":\"HTTP\"}").post("/v2/apis").then().statusCode(201).extract().path("apiId");
        deletions.push(() -> apiGateway().delete("/v2/apis/" + apiId).then().statusCode(204));
        apiGateway().body("{\"stageName\":\"" + STAGE + "\"}").post("/v2/apis/" + apiId + "/stages")
                .then().statusCode(201);
        String backendUrl = "http://127.0.0.1:" + backend.getAddress().getPort();
        String integrationId = apiGateway()
                .body("{\"integrationType\":\"HTTP_PROXY\",\"integrationUri\":\"" + backendUrl
                        + "\",\"payloadFormatVersion\":\"1.0\"}")
                .post("/v2/apis/" + apiId + "/integrations").then().statusCode(201).extract().path("integrationId");
        apiGateway().body("{\"routeKey\":\"GET /iam\",\"authorizationType\":\"AWS_IAM\",\"target\":\"integrations/"
                + integrationId + "\"}").post("/v2/apis/" + apiId + "/routes").then().statusCode(201);
        apiGateway().body("{\"routeKey\":\"HEAD /iam\",\"authorizationType\":\"AWS_IAM\",\"target\":\"integrations/"
                + integrationId + "\"}").post("/v2/apis/" + apiId + "/routes").then().statusCode(201);
        apiGateway().body("{\"routeKey\":\"GET /open\",\"target\":\"integrations/" + integrationId + "\"}")
                .post("/v2/apis/" + apiId + "/routes").then().statusCode(201);
        return apiId;
    }

    /** The ARN of the stage's {@code GET} route to {@code pathPart}. */
    private static String routeArn(String apiId, String pathPart) {
        return routeArn(apiId, "GET", pathPart);
    }

    /** The ARN of the stage's {@code verb} route to {@code pathPart}. */
    private static String routeArn(String apiId, String verb, String pathPart) {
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

    private static ValidatableResponse signedGet(String apiId, String pathPart, SignedSession session)
            throws Exception {
        return EnforcementFixtures.executeApiGet(RestAssured.port, executePath(apiId, pathPart), session, REGION);
    }

    /** A HEAD of the stage's {@code pathPart}, signed as one by {@code session}. */
    private static ValidatableResponse signedHead(String apiId, String pathPart, SignedSession session)
            throws Exception {
        return EnforcementFixtures.executeApiHead(RestAssured.port, executePath(apiId, pathPart), "HEAD", session,
                REGION);
    }

    /**
     * A GET of the stage's {@code pathPart} on the API's own execute-api host, which routes an id an HTTP API holds to
     * that HTTP API, signed for {@code execute-api} by {@code session} with its session token.
     */
    private static ValidatableResponse hostSignedGet(String apiId, String pathPart, SignedSession session)
            throws Exception {
        return EnforcementFixtures.executeApiGetOnHost(apiId + ".execute-api." + REGION + ".localhost.floci.io",
                "/" + STAGE + "/" + pathPart, session, REGION);
    }

    private static String executePath(String apiId, String pathPart) {
        return "/execute-api/" + apiId + "/" + STAGE + "/" + pathPart;
    }

    private static RequestSpecification apiGateway() {
        return given().header("Authorization", auth(ACCOUNT, REGION, "apigateway")).contentType(ContentType.JSON);
    }
}
