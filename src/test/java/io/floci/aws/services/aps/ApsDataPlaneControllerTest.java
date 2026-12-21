package io.floci.aws.services.aps;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.aps.model.PrometheusWorkspace;
import io.floci.aws.testing.ParallelLocks;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.ArgumentMatcher;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class ApsDataPlaneControllerTest {

    private static final String ACCOUNT = "123456789012";
    private static final String REGION = "eu-west-1";
    private static final String ID = "ws-1a2b3c4d-0000-4000-8000-000000000000";
    private static final String AUTHORIZATION =
            "AWS4-HMAC-SHA256 Credential=AKID/20261219/" + REGION + "/aps/aws4_request, SignedHeaders=host, Signature=x";

    private final ApsService service = mock(ApsService.class);
    private final CortexSidecarClient cortex = mock(CortexSidecarClient.class);
    private final HttpHeaders headers = mock(HttpHeaders.class);
    private ApsDataPlaneController controller;
    private String query;

    @BeforeEach
    void setUp() {
        controller = new ApsDataPlaneController(service, new RegionResolver(REGION, ACCOUNT), cortex,
                ApsPrometheusApis.table(), () -> query);
        when(headers.getHeaderString(HttpHeaders.AUTHORIZATION)).thenReturn(AUTHORIZATION);
        when(headers.getRequestHeader(anyString())).thenReturn(null);
        PrometheusWorkspace workspace = new PrometheusWorkspace();
        workspace.setWorkspaceId(ID);
        workspace.setArn("arn:aws:aps:" + REGION + ":" + ACCOUNT + ":workspace/" + ID);
        when(service.describeWorkspace(REGION, ID)).thenReturn(workspace);
        when(service.describeWorkspace(REGION, "ws-missing")).thenThrow(
                new AwsException("ResourceNotFoundException", "Workspace not found: ws-missing", 404));
    }

    @Test
    void aRouteIsForwardedAsTheWorkspacesTenantAndCortexsAnswerReturned() {
        InputStream answer = new ByteArrayInputStream("{\"status\":\"success\"}".getBytes(StandardCharsets.UTF_8));
        // Sent to the Cortex the service has handed every workspace's contents, never to one it has not.
        when(service.syncedCortex()).thenReturn("http://cortex.test:9009");
        ArgumentMatcher<Supplier<String>> theSyncedCortex = url -> "http://cortex.test:9009".equals(url.get());
        when(cortex.forward(argThat(theSyncedCortex), eq(ACCOUNT + "_" + ID), eq("GET"), eq("api/v1/label/job/values"),
                eq("start=1"), any(), isNull())).thenReturn(new CortexSidecarClient.Reply(200,
                        Map.of("Content-Type", List.of("application/json")), answer));

        Response response = controller.get(ID, headers, uri("/api/v1/label/job/values", "start=1"));

        assertEquals(200, response.getStatus());
        assertEquals("application/json", response.getHeaderString("Content-Type"));
        assertSame(answer, response.getEntity());
    }

    @Test
    void theRequestsHeadersAreOfferedToTheClientByName() {
        when(headers.getRequestHeader("Content-Encoding")).thenReturn(List.of("snappy"));
        InputStream body = new ByteArrayInputStream(new byte[] {1});
        when(cortex.forward(any(), anyString(), anyString(), anyString(), any(), any(), any()))
                .thenReturn(new CortexSidecarClient.Reply(204, Map.of(), InputStream.nullInputStream()));

        controller.post(ID, headers, uri("/api/v1/remote_write", null), body);

        ArgumentMatcher<Function<String, List<String>>> offersTheRequestsHeaders = header ->
                header.apply("Content-Encoding").equals(List.of("snappy")) && header.apply("X-Scope-OrgID").isEmpty();
        verify(cortex).forward(any(), eq(ACCOUNT + "_" + ID), eq("POST"), eq("api/v1/remote_write"), isNull(),
                argThat(offersTheRequestsHeaders), eq(body));
    }

    @Test
    void anUnknownWorkspaceIsNotFoundAndNothingReachesCortex() {
        AwsException e = assertThrows(AwsException.class,
                () -> controller.get("ws-missing", headers, uri("ws-missing", "/api/v1/query", null)));

        assertEquals("ResourceNotFoundException", e.getErrorCode());
        assertEquals(404, e.getHttpStatus());
        verifyNoInteractions(cortex);
    }

    @Test
    void aMethodTheApiDoesNotListIsNotAllowedAndNamesTheOnesItDoes() {
        Response response = controller.post(ID, headers, uri("/api/v1/label/job/values", null),
                InputStream.nullInputStream());

        assertEquals(405, response.getStatus());
        assertEquals("GET", response.getHeaderString("Allow"));
        verifyNoInteractions(cortex);
    }

    @Test
    void aHeadIsNotAllowedSinceNoApiListsIt() {
        Response response = controller.head(ID, headers, uri("/api/v1/label/job/values", null));

        assertEquals(405, response.getStatus());
        assertEquals("GET", response.getHeaderString("Allow"));
        verifyNoInteractions(cortex);
    }

    @Test
    void aPathNoApiIsServedOnIsNotFound() {
        Response response = controller.get(ID, headers, uri("/api/v1/status/config", null));

        assertEquals(404, response.getStatus());
        verifyNoInteractions(cortex);
    }

    private UriInfo uri(String route, String rawQuery) {
        return uri(ID, route, rawQuery);
    }

    /** The request's path as the route filter leaves it; its query is the one the client sent. */
    private UriInfo uri(String workspaceId, String route, String rawQuery) {
        query = rawQuery;
        UriInfo uriInfo = mock(UriInfo.class);
        when(uriInfo.getPath()).thenReturn(ApsDataPlaneRouteFilter.INTERNAL_PREFIX + "/workspaces/" + workspaceId
                + route);
        return uriInfo;
    }
}
