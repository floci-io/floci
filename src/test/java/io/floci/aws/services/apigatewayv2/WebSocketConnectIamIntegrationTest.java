package io.floci.aws.services.apigatewayv2;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.SignedSession;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testutil.ExecuteApiRequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.http.ContentType;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;

import java.net.URI;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * With IAM enforcement on, a client connects to a WebSocket API whose {@code $connect} route is under IAM
 * authorization only when it signs the upgrade ("When you use IAM authorization, you must sign requests with Signature
 * Version 4 (SigV4)") and its own policies allow {@code execute-api:Invoke} on the route's ARN, in the developer
 * guide's format for a WebSocket route ({@code arn:aws:execute-api:region:account-id:api-id/stage-name/route-key}).
 * Otherwise the connection is not established: "If authorization fails on $connect, the connection will not be
 * established", and the handshake is answered {@code 403}.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class WebSocketConnectIamIntegrationTest {

    // The upgrade handler reads a WebSocket API in the emulator's default account.
    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String OTHER_REGION = "eu-west-1";
    private static final String STAGE = "dev";
    private static final String SESSION = "connect-session";
    private static final String NO_EXECUTE_API_GRANT = """
            {"Version":"2012-10-17","Statement":[
              {"Effect":"Allow","Action":"sts:GetCallerIdentity","Resource":"*"}]}""";

    @TestHTTPResource("/")
    URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final Deque<Runnable> deletions = new ArrayDeque<>();
    private final WebSocketTestSupport.MultiMessageCapture capture = new WebSocketTestSupport.MultiMessageCapture();

    private String apiId;
    private WebSocket socket;

    @BeforeEach
    void createApi() {
        apiId = api(REGION);
    }

    /**
     * Closes the socket, then runs every deletion whatever the ones before it did, and throws the first failure with
     * the others suppressed in it.
     */
    @AfterEach
    void tearDown() throws Exception {
        Throwable failure = null;
        try {
            if (socket != null && !socket.isOutputClosed()) {
                socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(5, TimeUnit.SECONDS);
            }
        } catch (Exception e) {
            failure = e;
        }
        while (!deletions.isEmpty()) {
            try {
                deletions.pop().run();
            } catch (RuntimeException | AssertionError e) {
                if (failure == null) {
                    failure = e;
                } else {
                    failure.addSuppressed(e);
                }
            }
        }
        if (failure instanceof Exception exception) {
            throw exception;
        }
        if (failure != null) {
            throw (AssertionError) failure;
        }
    }

    @Test
    void aCallerWhosePoliciesAllowTheConnectRouteConnects() throws Exception {
        String role = role("connect-allowed", invoking(connectArn(apiId)));

        socket = connect(signed(session(role), apiId));

        assertNotNull(socket);
    }

    /** A presigned upgrade names its Region in its credential alone: the API is found there and the route allowed. */
    @Test
    void aPresignedUpgradeReachesAnApiOfTheRegionItsCredentialNames() throws Exception {
        String otherApiId = api(OTHER_REGION);
        String role = role("connect-other-region", invoking(
                "arn:aws:execute-api:" + OTHER_REGION + ":" + ACCOUNT + ":" + otherApiId + "/" + STAGE + "/$connect"));

        socket = WebSocketTestSupport.connectWebSocketWithQuery(baseUri, otherApiId, STAGE,
                signed(session(role), otherApiId, OTHER_REGION), capture);

        assertNotNull(socket);
    }

    @Test
    void aCallerWhosePoliciesDoNotAllowTheConnectRouteIsRefused() {
        String role = role("connect-refused", NO_EXECUTE_API_GRANT);

        assertRefused(() -> connect(signed(session(role), apiId)));
    }

    /** The route is named as the guide names a WebSocket route: a grant for another route does not cover it. */
    @Test
    void aCallerAllowedAnotherRouteIsRefusedTheConnectRoute() {
        String role = role("connect-other-route", invoking(
                "arn:aws:execute-api:" + REGION + ":" + ACCOUNT + ":" + apiId + "/" + STAGE + "/$default"));

        assertRefused(() -> connect(signed(session(role), apiId)));
    }

    @Test
    void anUnsignedClientIsRefused() {
        assertRefused(() -> connect(null));
    }

    /** A signature binds the API it was made for: one made for another API's path does not open this one. */
    @Test
    void aSignatureForAnotherApiIsRefused() {
        String role = role("connect-other-api", invoking(connectArn(apiId)));

        assertRefused(() -> connect(signed(session(role), "otherapi")));
    }

    /**
     * A WebSocket API holds no resource policy, so a REST API given the same id through Floci's override tag lends
     * the route none: its policy allowing the role does not stand in for the role's own policies, which allow nothing.
     */
    @Test
    void aRestApisPolicyUnderTheSameIdDoesNotAllowTheConnectRoute() {
        String role = role("connect-rest-twin", NO_EXECUTE_API_GRANT);
        Map<String, Object> twin = new LinkedHashMap<>();
        twin.put("name", "connect-rest-twin");
        twin.put("tags", Map.of("floci:override-id", apiId));
        twin.put("policy", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Principal":{"AWS":"%s"},"Action":"execute-api:Invoke",
                   "Resource":"execute-api:/*"}]}""".formatted(role));
        String restApiId = apiGateway().body(twin).post("/restapis").then().statusCode(201).extract().path("id");
        deletions.push(() -> apiGateway().delete("/restapis/" + restApiId).then().statusCode(202));
        assertEquals(apiId, restApiId);

        assertRefused(() -> connect(signed(session(role), apiId)));
    }

    /** The upgrade is refused with a {@code 403} handshake, not a failure inside Floci. */
    private static void assertRefused(Executable connect) {
        ExecutionException refused = assertThrows(ExecutionException.class, connect);
        WebSocketHandshakeException handshake = assertInstanceOf(WebSocketHandshakeException.class,
                refused.getCause());
        assertEquals(403, handshake.getResponse().statusCode());
    }

    /** A WebSocket API of {@code region} with the stage and an {@code AWS_IAM} {@code $connect} route to a mock. */
    private String api(String region) {
        String created = apiGateway(region).body(Map.of("name", "connect-iam-" + suffix(), "protocolType",
                "WEBSOCKET", "routeSelectionExpression", "$request.body.action")).post("/v2/apis").then()
                .statusCode(201).extract().path("apiId");
        deletions.push(() -> apiGateway(region).delete("/v2/apis/" + created).then().statusCode(204));
        apiGateway(region).body(Map.of("stageName", STAGE)).post("/v2/apis/" + created + "/stages").then()
                .statusCode(201);
        String integrationId = apiGateway(region).body(Map.of("integrationType", "MOCK"))
                .post("/v2/apis/" + created + "/integrations").then().statusCode(201).extract().path("integrationId");
        apiGateway(region).body(Map.of("routeKey", "$connect", "authorizationType", "AWS_IAM",
                "target", "integrations/" + integrationId)).post("/v2/apis/" + created + "/routes")
                .then().statusCode(201);
        return created;
    }

    /** The upgrade to the API's stage, with {@code query} appended where it is given. */
    private WebSocket connect(String query) throws Exception {
        return query == null
                ? WebSocketTestSupport.connectWebSocket(baseUri, apiId, STAGE, capture)
                : WebSocketTestSupport.connectWebSocketWithQuery(baseUri, apiId, STAGE, query, capture);
    }

    /** A query presigning the upgrade to {@code signedApiId}'s stage for {@code execute-api} as {@code session}. */
    private String signed(SignedSession session, String signedApiId) throws Exception {
        return signed(session, signedApiId, REGION);
    }

    /** As {@link #signed(SignedSession, String)}, with a credential scoped to {@code region}. */
    private String signed(SignedSession session, String signedApiId, String region) throws Exception {
        return ExecuteApiRequestSigner.presignedQueryString("GET", "/ws/" + signedApiId + "/" + STAGE,
                baseUri.getHost() + ":" + baseUri.getPort(), session.accessKeyId(), session.secretAccessKey(), region,
                Instant.now(), 300, session.sessionToken());
    }

    /** The ARN of the stage's {@code $connect} route, as the developer guide writes a WebSocket route's. */
    private static String connectArn(String apiId) {
        return "arn:aws:execute-api:" + REGION + ":" + ACCOUNT + ":" + apiId + "/" + STAGE + "/$connect";
    }

    /** A policy allowing {@code execute-api:Invoke} on {@code resource} alone. */
    private static String invoking(String resource) {
        return """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"execute-api:Invoke","Resource":"%s"}]}""".formatted(resource);
    }

    /** A role of the API's account that the account's root may assume, named apart for each test. */
    private String role(String name, String policy) {
        return EnforcementFixtures.createRole(cleanup, RestAssured.port, ACCOUNT, "/", name + "-" + suffix(), policy);
    }

    /** A session of {@code roleArn}, assumed by the root of the role's own account. */
    private static SignedSession session(String roleArn) {
        return EnforcementFixtures.assumeRoleForSigning(RestAssured.port, roleArn, SESSION);
    }

    private static String suffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private static RequestSpecification apiGateway() {
        return apiGateway(REGION);
    }

    private static RequestSpecification apiGateway(String region) {
        return given().header("Authorization", auth(ACCOUNT, region, "apigateway")).contentType(ContentType.JSON);
    }
}
