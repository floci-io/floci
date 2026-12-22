package io.floci.aws.services.apigatewayv2;

import io.floci.aws.services.apigatewayv2.websocket.ConnectionInfo;
import io.floci.aws.services.apigatewayv2.websocket.WebSocketConnectionManager;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.SignedSession;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testutil.ExecuteApiRequestSigner;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.http.ContentType;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;

/**
 * With IAM enforcement on, a call to a WebSocket API's {@code @connections} API runs only when it is signed ("These
 * requests use IAM authorization, so you must sign them with Signature Version 4 (SigV4)") and the signing caller's
 * own policies allow {@code execute-api:ManageConnections} ("ManageConnections controls access to the @connections
 * API") on the call's ARN, which uses "the same ARN format as REST APIs": the API, the stage, the request's verb and
 * its path. Otherwise the call is answered {@code 403} {@code ForbiddenException}. A connection is managed through
 * the API and stage it connected to: another's is answered as an unknown one, {@code 410}.
 *
 * <p>The connections are registered with the connection manager as an upgrade registers one, without a socket, so a
 * call that reaches a socket is a GET, which reads the connection's record alone.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class WebSocketConnectionsIamIntegrationTest {

    // The data plane reads a WebSocket API in the emulator's default account.
    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String STAGE = "dev";
    private static final String OTHER_STAGE = "prod";
    private static final String SESSION = "connections-session";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    WebSocketConnectionManager connections;

    private final Deque<Runnable> deletions = new ArrayDeque<>();

    private String apiId;
    private String connectionId;

    @BeforeEach
    void createApiAndConnection() {
        apiId = apiGateway().body(Map.of("name", "connections-iam-" + suffix(), "protocolType", "WEBSOCKET",
                "routeSelectionExpression", "$request.body.action")).post("/v2/apis").then().statusCode(201)
                .extract().path("apiId");
        deletions.push(() -> apiGateway().delete("/v2/apis/" + apiId).then().statusCode(204));
        for (String stage : new String[]{STAGE, OTHER_STAGE}) {
            apiGateway().body(Map.of("stageName", stage)).post("/v2/apis/" + apiId + "/stages").then()
                    .statusCode(201);
        }
        connectionId = register(apiId, STAGE);
    }

    @AfterEach
    void tearDown() {
        while (!deletions.isEmpty()) {
            deletions.pop().run();
        }
    }

    @Test
    void aCallerWhosePoliciesAllowManageConnectionsOnTheCallReadsTheConnection() throws Exception {
        String role = role("connections-allowed", managing("Allow", callArn(STAGE, "GET", connectionId)));

        signed("GET", STAGE, connectionId, session(role)).statusCode(200).body("connectedAt", notNullValue());
    }

    /**
     * A call as an SDK sends it: {@code @} and the connection id's {@code =} escaped on the wire, and the canonical URI
     * encoding each segment again, as a SigV4 signer of a service other than S3 does.
     */
    @Test
    void aCallSentAndSignedAsAnSdkDoesIsVerified() throws Exception {
        String role = role("connections-sdk", managing("Allow", callArn(STAGE, "GET", connectionId)));

        readAsAnSdk(connectionId.replace("=", "%3D"), session(role)).statusCode(200)
                .body("connectedAt", notNullValue());
    }

    /**
     * A connection id is unescaped once, as it was escaped on the wire: a call for the id with its first character
     * escaped once more ({@code %2552...} for {@code R...}) is checked on {@code %52...}, an unknown connection, and
     * answered as one, so a deny of the connection it spells cannot be stepped around.
     */
    @Test
    void anIdEscapedTwiceIsCheckedAndAnsweredAsTheIdItNames() throws Exception {
        String role = role("connections-escaped", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"execute-api:ManageConnections","Resource":"%s/*"},
                  {"Effect":"Deny","Action":"execute-api:ManageConnections","Resource":"%s"}]}"""
                .formatted(apiArn(), callArn(STAGE, "GET", connectionId)));
        SignedSession session = session(role);
        String escapedTwice = "%25" + "%02X".formatted((int) connectionId.charAt(0)) + connectionId.substring(1);

        assertForbidden(readAsAnSdk(connectionId.replace("=", "%3D"), session));
        readAsAnSdk(escapedTwice.replace("=", "%3D"), session).statusCode(410)
                .body("__type", equalTo("GoneException"));
    }

    /** {@code execute-api:Invoke} is no grant of {@code execute-api:ManageConnections}. */
    @Test
    void aCallerWhosePoliciesAllowOnlyInvokeIsRefused() throws Exception {
        String role = role("connections-invoke", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"execute-api:Invoke","Resource":"%s"}]}"""
                .formatted(apiArn() + "/*"));

        assertForbidden(signed("GET", STAGE, connectionId, session(role)));
    }

    @Test
    void anUnsignedCallIsRefused() {
        assertForbidden(given().urlEncodingEnabled(false).when().get(connectionPath(STAGE, connectionId)).then());
    }

    /** The call's verb is in its ARN: a grant of GET is none of DELETE or POST, and the connection stays. */
    @Test
    void aGrantOfOneVerbIsNoneOfAnother() throws Exception {
        String role = role("connections-get-only", managing("Allow", apiArn() + "/" + STAGE + "/GET/@connections/*"));
        SignedSession session = session(role);

        assertForbidden(signed("DELETE", STAGE, connectionId, session));
        assertForbidden(signed("POST", STAGE, connectionId, session));
        signed("GET", STAGE, connectionId, session).statusCode(200);
    }

    /** The developer guide's example: a deny of ManageConnections on every stage outweighs an allow. */
    @Test
    void anExplicitDenyOutweighsAnAllow() throws Exception {
        String role = role("connections-denied", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"execute-api:ManageConnections","Resource":"%1$s/*"},
                  {"Effect":"Deny","Action":"execute-api:ManageConnections","Resource":"%1$s/*"}]}"""
                .formatted(apiArn()));

        assertForbidden(signed("GET", STAGE, connectionId, session(role)));
    }

    /** A caller allowed on this API cannot reach another API's connection through it: it is gone here. */
    @Test
    void anotherApisConnectionIsGoneThroughThisApi() throws Exception {
        String elsewhere = register("otherapi1", STAGE);
        String role = role("connections-other-api", managing("Allow", apiArn() + "/*"));

        signed("GET", STAGE, elsewhere, session(role)).statusCode(410)
                .body("__type", equalTo("GoneException"));
    }

    /** A caller allowed on one stage cannot reach another stage's connection through it: it is gone there. */
    @Test
    void anotherStagesConnectionIsGoneThroughThisStage() throws Exception {
        String role = role("connections-other-stage", managing("Allow", apiArn() + "/" + OTHER_STAGE + "/*"));

        signed("GET", OTHER_STAGE, connectionId, session(role)).statusCode(410);
    }

    private static void assertForbidden(ValidatableResponse response) {
        response.statusCode(403).body("__type", equalTo("ForbiddenException")).body("message", equalTo("Forbidden"));
    }

    /** A connection of {@code connectedApiId}'s {@code stage}, as an upgrade registers one, until the test ends. */
    private String register(String connectedApiId, String stage) {
        String id = "Rc" + suffix() + "w=";
        long now = System.currentTimeMillis();
        connections.register(id, new ConnectionInfo(id, connectedApiId, stage, REGION, now, now, "203.0.113.7",
                "connections-iam-test"));
        deletions.push(() -> connections.unregister(id));
        return id;
    }

    /**
     * The call to {@code id} through {@code stage}, signed for {@code execute-api} by {@code session}: its path is
     * sent as it is signed, {@code @} and {@code =} unescaped, which a signer's canonical URI keeps as they are sent.
     */
    private ValidatableResponse signed(String method, String stage, String id, SignedSession session)
            throws Exception {
        String path = connectionPath(stage, id);
        byte[] body = "POST".equals(method) ? "hello".getBytes(StandardCharsets.UTF_8) : null;
        Map<String, String> headers = new LinkedHashMap<>(ExecuteApiRequestSigner.signedHeaders(method, path,
                Map.of(), "localhost:" + RestAssured.port, body, session.accessKeyId(), session.secretAccessKey(),
                REGION, Instant.now()));
        headers.put("X-Amz-Security-Token", session.sessionToken());
        RequestSpecification request = given().urlEncodingEnabled(false).headers(headers);
        if (body != null) {
            request = request.body(body);
        }
        return request.when().request(method, path).then();
    }

    /**
     * A GET of the connection {@code wireId} names through {@link #STAGE}, sent as an SDK sends it, {@code @} escaped
     * and the id as given, and signed with the canonical URI escaping each segment again, as a SigV4 signer of a
     * service other than S3 does.
     */
    private ValidatableResponse readAsAnSdk(String wireId, SignedSession session) throws Exception {
        String wire = "/execute-api/" + apiId + "/" + STAGE + "/%40connections/" + wireId;
        String canonical = Arrays.stream(wire.split("/", -1)).map(ExecuteApiRequestSigner::uriEncode)
                .collect(Collectors.joining("/"));
        Map<String, String> headers = new LinkedHashMap<>(ExecuteApiRequestSigner.signedHeaders("GET", canonical,
                Map.of(), "localhost:" + RestAssured.port, null, session.accessKeyId(), session.secretAccessKey(),
                REGION, Instant.now()));
        headers.put("X-Amz-Security-Token", session.sessionToken());
        return given().urlEncodingEnabled(false).headers(headers).when().get(wire).then();
    }

    private String connectionPath(String stage, String id) {
        return "/execute-api/" + apiId + "/" + stage + "/@connections/" + id;
    }

    /** The ARN of a call to the {@code @connections} API, in the format of REST APIs. */
    private String callArn(String stage, String method, String id) {
        return apiArn() + "/" + stage + "/" + method + "/@connections/" + id;
    }

    private String apiArn() {
        return "arn:aws:execute-api:" + REGION + ":" + ACCOUNT + ":" + apiId;
    }

    /** A policy with one statement of {@code effect} on {@code execute-api:ManageConnections} and {@code resource}. */
    private static String managing(String effect, String resource) {
        return """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"%s","Action":"execute-api:ManageConnections","Resource":"%s"}]}"""
                .formatted(effect, resource);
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
        return given().header("Authorization", auth(ACCOUNT, REGION, "apigateway")).contentType(ContentType.JSON);
    }
}
