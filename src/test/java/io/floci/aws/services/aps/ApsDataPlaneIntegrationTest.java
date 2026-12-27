package io.floci.aws.services.aps;

import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static io.floci.aws.services.aps.ApsSignedRequests.APS;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The route from a client's signed request to the Cortex client: which requests reach the data
 * plane, as which tenant, and what a request for the wrong workspace or method is answered with.
 * The Cortex client is mocked; the Docker-backed nightly class runs the same requests on Cortex.
 */
@QuarkusTest
class ApsDataPlaneIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String S3 = ApsSignedRequests.authorization("s3", "us-east-1");
    private static final String ENCODED_QUERY = "query=sum%28up%7Bjob%3D%22a%26b%22%7D%29%20%2B%201&time=1700000000";

    @InjectMock
    CortexSidecarClient cortex;

    /** No Cortex is started to hand workspaces' contents to: the data plane goes on to the mocked client. */
    @InjectMock
    CortexAdminClient cortexAdmin;

    private String workspaceId;

    @BeforeEach
    void createWorkspace() {
        workspaceId = ApsSignedRequests.createWorkspace(APS, "{}");
    }

    @AfterEach
    void deleteWorkspace() {
        ApsSignedRequests.deleteWorkspace(APS, workspaceId);
    }

    @Test
    void aSignedQueryReachesCortexAsTheWorkspacesTenantAndCortexsAnswerComesBack() {
        when(cortex.forward(any(), anyString(), anyString(), anyString(), any(), any(), any())).thenReturn(reply(200,
                "{\"status\":\"success\",\"data\":{\"resultType\":\"vector\",\"result\":[]}}"));

        given().header("Authorization", APS).urlEncodingEnabled(false)
                .when().get("/workspaces/" + workspaceId + "/api/v1/query?" + ENCODED_QUERY)
                .then().statusCode(200)
                .header("Content-Type", equalTo("application/json"))
                .body("status", equalTo("success"));

        // As sent: decoded, the %2B would reach Cortex as a space and the %26 as a second parameter.
        verify(cortex).forward(any(), eq(ACCOUNT + "_" + workspaceId), eq("GET"), eq("api/v1/query"), eq(ENCODED_QUERY),
                any(), isNull());
    }

    @Test
    void aRequestToTheWorkspacesOwnEndpointHostIsServed() {
        String endpoint = given().header("Authorization", APS)
                .when().get("/workspaces/" + workspaceId)
                .then().statusCode(200)
                .extract().path("workspace.prometheusEndpoint");
        when(cortex.forward(any(), anyString(), anyString(), anyString(), any(), any(), any())).thenReturn(reply(200,
                "{\"status\":\"success\",\"data\":[]}"));

        given().header("Authorization", APS).header("Host", URI.create(endpoint).getHost())
                .when().get(URI.create(endpoint).getPath() + "api/v1/labels")
                .then().statusCode(200)
                .body("status", equalTo("success"));

        verify(cortex).forward(any(), eq(ACCOUNT + "_" + workspaceId), eq("GET"), eq("api/v1/labels"), isNull(), any(),
                isNull());
    }

    @Test
    void aPresignedRequestReachesTheWorkspaceInTheRegionItsCredentialNames() {
        String euWorkspace = ApsSignedRequests.createWorkspace(ApsSignedRequests.authorization("aps", "eu-west-1"),
                "{}");
        try {
            when(cortex.forward(any(), anyString(), anyString(), anyString(), any(), any(), any())).thenReturn(
                    reply(200, "{\"status\":\"success\",\"data\":[]}"));

            given().urlEncodingEnabled(false)
                    .when().get("/workspaces/" + euWorkspace + "/api/v1/labels?X-Amz-Algorithm=AWS4-HMAC-SHA256"
                            + "&X-Amz-Credential=test%2F20261219%2Feu-west-1%2Faps%2Faws4_request"
                            + "&X-Amz-Date=20261219T000000Z&X-Amz-SignedHeaders=host&X-Amz-Signature=0000")
                    .then().statusCode(200);

            verify(cortex).forward(any(), eq(ACCOUNT + "_" + euWorkspace), eq("GET"), eq("api/v1/labels"),
                    anyString(), any(), isNull());
        } finally {
            // Deleted whatever the checks find, as the Region's workspaces are counted against AMP's quota.
            ApsSignedRequests.deleteWorkspace(ApsSignedRequests.authorization("aps", "eu-west-1"), euWorkspace);
        }
    }

    @Test
    void aRemoteWritesBodyReachesCortexUnchanged() {
        byte[] payload = {(byte) 0xff, 0x00, 0x01, 0x0a, 0x7f};
        AtomicReference<byte[]> forwarded = new AtomicReference<>();
        when(cortex.forward(any(), anyString(), eq("POST"), eq("api/v1/remote_write"), isNull(), any(), any()))
                .thenAnswer(invocation -> {
                    forwarded.set(readAll(invocation.getArgument(6)));
                    return reply(200, "");
                });

        given().header("Authorization", APS)
                .header("Content-Encoding", "snappy")
                .header("X-Prometheus-Remote-Write-Version", "0.1.0")
                .contentType("application/x-protobuf")
                .body(payload)
                .when().post("/workspaces/" + workspaceId + "/api/v1/remote_write")
                .then().statusCode(200);

        assertArrayEquals(payload, forwarded.get());
    }

    @Test
    void aFormEncodedQueryKeepsItsBody() {
        AtomicReference<String> forwarded = new AtomicReference<>();
        when(cortex.forward(any(), anyString(), eq("POST"), eq("api/v1/series"), isNull(), any(), any()))
                .thenAnswer(invocation -> {
                    forwarded.set(new String(readAll(invocation.getArgument(6)), StandardCharsets.UTF_8));
                    return reply(200, "{\"status\":\"success\",\"data\":[]}");
                });

        given().header("Authorization", APS)
                .contentType("application/x-www-form-urlencoded")
                .body("match[]=up&start=1700000000")
                .when().post("/workspaces/" + workspaceId + "/api/v1/series")
                .then().statusCode(200);

        assertEquals("match[]=up&start=1700000000", forwarded.get());
    }

    @Test
    void anUnknownWorkspaceIsNotFound() {
        given().header("Authorization", APS)
                .when().get("/workspaces/ws-00000000-0000-4000-8000-000000000000/api/v1/labels")
                .then().statusCode(404)
                .header("X-Amzn-Errortype", equalTo("ResourceNotFoundException"));

        verify(cortex, never()).forward(any(), anyString(), anyString(), anyString(), any(), any(), any());
    }

    @Test
    void aMethodTheApiDoesNotListIsNotAllowed() {
        given().header("Authorization", APS).contentType("application/x-www-form-urlencoded").body("start=1")
                .when().post("/workspaces/" + workspaceId + "/api/v1/label/job/values")
                .then().statusCode(405)
                .header("Allow", equalTo("GET"));

        verify(cortex, never()).forward(any(), anyString(), anyString(), anyString(), any(), any(), any());
    }

    @Test
    void aHeadIsNotForwardedAsAGet() {
        given().header("Authorization", APS)
                .when().head("/workspaces/" + workspaceId + "/api/v1/label/job/values")
                .then().statusCode(405)
                .header("Allow", equalTo("GET"));

        verify(cortex, never()).forward(any(), anyString(), anyString(), anyString(), any(), any(), any());
    }

    @Test
    void aRequestNotSignedForApsIsNotRoutedToTheDataPlane() {
        given().header("Authorization", S3)
                .when().get("/workspaces/" + workspaceId + "/api/v1/labels")
                .then().statusCode(not(equalTo(200)));
        given()
                .when().get("/workspaces/" + workspaceId + "/api/v1/labels")
                .then().statusCode(not(equalTo(200)));

        verify(cortex, never()).forward(any(), anyString(), anyString(), anyString(), any(), any(), any());
    }

    @Test
    void theControlPlaneStillAnswersItsOwnRoutes() {
        given().header("Authorization", APS)
                .when().get("/workspaces/" + workspaceId)
                .then().statusCode(200)
                .body("workspace.workspaceId", equalTo(workspaceId));
        given().header("Authorization", APS)
                .when().get("/workspaces/" + workspaceId + "/rulegroupsnamespaces")
                .then().statusCode(200);

        verify(cortex, never()).forward(any(), anyString(), anyString(), anyString(), any(), any(), any());
    }

    private static CortexSidecarClient.Reply reply(int status, String body) {
        return new CortexSidecarClient.Reply(status, Map.of("Content-Type", List.of("application/json")),
                new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
    }

    private static byte[] readAll(InputStream in) {
        try (InputStream body = in) {
            return body.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
