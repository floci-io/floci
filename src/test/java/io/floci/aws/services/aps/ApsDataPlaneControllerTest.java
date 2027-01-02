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
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatcher;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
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
    private final ApsWorkspaceKeys keys = mock(ApsWorkspaceKeys.class);
    private final HttpHeaders headers = mock(HttpHeaders.class);
    private ApsDataPlaneController controller;
    private String query;

    @BeforeEach
    void setUp() {
        controller = controller(true);
        when(headers.getHeaderString(HttpHeaders.AUTHORIZATION)).thenReturn(AUTHORIZATION);
        when(headers.getRequestHeader(anyString())).thenReturn(null);
        PrometheusWorkspace workspace = new PrometheusWorkspace();
        workspace.setWorkspaceId(ID);
        workspace.setArn("arn:aws:aps:" + REGION + ":" + ACCOUNT + ":workspace/" + ID);
        when(service.reachedWorkspace(eq(REGION), eq(ID), any())).thenReturn(workspace);
        when(service.reachedWorkspace(eq(REGION), eq("ws-missing"), any())).thenThrow(
                new AwsException("ResourceNotFoundException", "Workspace not found: ws-missing", 404));
        when(keys.access(any())).thenReturn(ApsWorkspaceKeys.Access.USABLE);
        when(keys.readTenant(any(), anyString())).thenAnswer(read -> read.getArgument(1));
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

    // Catches: a workspace whose key AMP cannot use storing writes and giving its samples, where the AMP user guide
    // says its data is no longer accessible and new data sent to it is not either.
    @Test
    void aWorkspaceWhoseKeyAmpCannotUseIsAnsweredAsStoringNothingAndHoldingNoSamples() {
        when(keys.access(any())).thenReturn(ApsWorkspaceKeys.Access.UNUSABLE);
        when(keys.readTenant(any(), anyString())).thenReturn(ApsWorkspaceKeys.UNREADABLE_TENANT);
        when(cortex.forward(any(), anyString(), anyString(), anyString(), any(), any(), any()))
                .thenReturn(new CortexSidecarClient.Reply(200, Map.of(), InputStream.nullInputStream()));

        Response written = controller.post(ID, headers, uri("/api/v1/remote_write", null),
                new ByteArrayInputStream(new byte[] {1}));
        controller.get(ID, headers, uri("/api/v1/query", "query=up"));
        controller.get(ID, headers, uri("/api/v1/rules", null));

        assertEquals(200, written.getStatus());
        verify(cortex, never()).forward(any(), anyString(), eq("POST"), eq("api/v1/remote_write"), any(), any(),
                any());
        verify(cortex).forward(any(), eq(ApsWorkspaceKeys.UNREADABLE_TENANT), eq("GET"), eq("api/v1/query"),
                eq("query=up"), any(), isNull());
        // Its rules are not its samples: they are still read as the workspace's tenant.
        verify(cortex).forward(any(), eq(ACCOUNT + "_" + ID), eq("GET"), eq("api/v1/rules"), isNull(), any(),
                isNull());
    }

    // Catches: another account's workspace, which a request its policy allows reaches by its id alone, forwarded as
    // the caller's tenant, where its metrics are not, or looked up as the control plane does, in the caller's account.
    @Test
    void anotherAccountsWorkspaceIsForwardedAsItsOwnersTenant() {
        String owner = "111122223333";
        String shared = "ws-0f0e0d0c-0000-4000-8000-000000000000";
        PrometheusWorkspace workspace = new PrometheusWorkspace();
        workspace.setWorkspaceId(shared);
        workspace.setArn("arn:aws:aps:" + REGION + ":" + owner + ":workspace/" + shared);
        when(service.reachedWorkspace(eq(REGION), eq(shared), any())).thenReturn(workspace);
        when(cortex.forward(any(), anyString(), anyString(), anyString(), any(), any(), any()))
                .thenReturn(new CortexSidecarClient.Reply(204, Map.of(), InputStream.nullInputStream()));
        InputStream body = new ByteArrayInputStream(new byte[] {1});

        controller.post(shared, headers, uri(shared, "/api/v1/remote_write", null), body);

        verify(cortex).forward(any(), eq(owner + "_" + shared), eq("POST"), eq("api/v1/remote_write"), isNull(),
                any(), eq(body));
        verify(service, never()).describeWorkspace(anyString(), anyString());
    }

    // Catches: another account's workspace reached for a request whose action its policy cannot give, which IAM
    // decides on the caller's own workspace of that id, so no policy of the owner's was asked; or one it can give
    // refused.
    @Test
    void anotherAccountsWorkspaceIsReachedOnlyForAnActionItsPolicyCanGive() {
        PrometheusWorkspace held = new PrometheusWorkspace();
        held.setWorkspaceId(ID);
        held.setArn("arn:aws:aps:" + REGION + ":111122223333:workspace/" + ID);
        ApsPrometheusApis table = ApsPrometheusApis.table();

        assertTrue(ApsDataPlaneController.givenByPolicy(table.route("GET", "/workspaces/" + ID + "/api/v1/query")
                .orElseThrow(), "GET", held));
        assertTrue(ApsDataPlaneController.givenByPolicy(table.route("POST", "/workspaces/" + ID
                + "/api/v1/remote_write").orElseThrow(), "POST", held));
        assertFalse(ApsDataPlaneController.givenByPolicy(table.route("GET", "/workspaces/" + ID
                + "/anomalydetectors/preview").orElseThrow(), "GET", held));
    }

    // Catches: another account's workspace reached without IAM enforcement, where no policy of its owner was decided,
    // so any account knowing its id would read and write its metrics; or not reached under enforcement.
    @Test
    void anotherAccountsWorkspaceIsReachedOnlyUnderIamEnforcement() {
        PrometheusWorkspace held = new PrometheusWorkspace();
        held.setWorkspaceId(ID);
        held.setArn("arn:aws:aps:" + REGION + ":111122223333:workspace/" + ID);

        assertFalse(reachPredicate(controller(false), "GET", "/api/v1/query").test(held));
        assertTrue(reachPredicate(controller(true), "GET", "/api/v1/query").test(held));
    }

    // Catches: a method the table does not list for a path of another account's workspace answered as not found, where
    // the caller's own workspace gets 405 and the path's methods; or a path the workspace's policy gives no action of
    // reaching it.
    @Test
    void aMethodTheApiDoesNotListReachesAnotherAccountsWorkspaceToNameThePathsMethods() {
        PrometheusWorkspace held = new PrometheusWorkspace();
        held.setWorkspaceId(ID);
        held.setArn("arn:aws:aps:" + REGION + ":111122223333:workspace/" + ID);

        assertTrue(reachPredicate(controller(true), "DELETE", "/api/v1/query").test(held));
        assertFalse(reachPredicate(controller(true), "DELETE", "/anomalydetectors/preview").test(held));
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

    private ApsDataPlaneController controller(boolean iamEnforcement) {
        return new ApsDataPlaneController(service, new RegionResolver(REGION, ACCOUNT), cortex, keys,
                ApsPrometheusApis.table(), () -> query, () -> iamEnforcement);
    }

    /** What a request of {@code method} on {@code route} of the workspace accepts another account's workspace by. */
    @SuppressWarnings("unchecked")
    private Predicate<PrometheusWorkspace> reachPredicate(ApsDataPlaneController tested, String method, String route) {
        ArgumentCaptor<Predicate<PrometheusWorkspace>> shared = ArgumentCaptor.forClass(Predicate.class);
        when(cortex.forward(any(), anyString(), anyString(), anyString(), any(), any(), any()))
                .thenReturn(new CortexSidecarClient.Reply(200, Map.of(), InputStream.nullInputStream()));
        switch (method) {
            case "GET" -> tested.get(ID, headers, uri(route, null));
            case "DELETE" -> tested.delete(ID, headers, uri(route, null));
            default -> throw new IllegalArgumentException(method);
        }
        verify(service, atLeastOnce()).reachedWorkspace(eq(REGION), eq(ID), shared.capture());
        return shared.getValue();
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
