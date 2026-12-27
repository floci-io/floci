package io.floci.aws.services.aps;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PrometheusForm;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.aps.RcfSidecarClient.Expected;
import io.floci.aws.services.aps.RcfSidecarClient.Point;
import io.floci.aws.services.aps.RcfSidecarClient.ScoredPoint;
import io.floci.aws.services.aps.model.PrometheusWorkspace;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ApsAnomalyDetectorPreviewControllerTest {

    private static final String ACCOUNT = "123456789012";
    private static final String REGION = "eu-west-1";
    private static final String ID = "ws-1a2b3c4d-0000-4000-8000-000000000000";
    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();
    private static final String FORM = "application/x-www-form-urlencoded";
    private static final String MATRIX = "{\"status\":\"success\",\"data\":{\"resultType\":\"matrix\",\"result\":"
            + "[{\"metric\":{},\"values\":[[1735689600,\"1\"],[1735689660,\"2\"],[1735689720,\"3\"]]}]}}";

    private final ApsService workspaces = mock(ApsService.class);
    private final CortexSidecarClient cortex = mock(CortexSidecarClient.class);
    private final RcfSidecarClient rcf = mock(RcfSidecarClient.class);
    private final ApsWorkspaceKeys keys = mock(ApsWorkspaceKeys.class);
    private ApsAnomalyDetectorPreviewController controller;
    private String query;

    @BeforeEach
    void setUp() {
        controller = new ApsAnomalyDetectorPreviewController(workspaces, new RegionResolver(REGION, ACCOUNT),
                new AnomalyDetectorScoring(cortex, rcf, JSON), keys, JSON, () -> query);
        when(keys.readTenant(any(), anyString())).thenAnswer(read -> read.getArgument(1));
        PrometheusWorkspace workspace = new PrometheusWorkspace();
        workspace.setWorkspaceId(ID);
        workspace.setArn("arn:aws:aps:" + REGION + ":" + ACCOUNT + ":workspace/" + ID);
        when(workspaces.describeWorkspace(REGION, ID)).thenReturn(workspace);
        when(workspaces.describeWorkspace(REGION, "ws-missing")).thenThrow(
                new AwsException("ResourceNotFoundException", "Workspace not found: ws-missing", 404));
        when(rcf.detect(anyList(), any())).thenReturn(List.of(List.of(
                new ScoredPoint(1735689660000L, 2.0, 0.0, new Expected(2.0, 2.0, 2.0)),
                new ScoredPoint(1735689720000L, 3.0, 0.5, new Expected(2.5, 2.0, 3.5)))));
    }

    @Test
    void aGetRunsTheWrappedQueryOverTheRangeAsTheWorkspacesTenantAndAddsTheForestsSeries() {
        answer(200, MATRIX);
        query = "query=RCF%28avg%28vector%28time%28%29%29%29%2C%208%2C%20256%29&start=1735689600&end=1735695000"
                + "&step=1m";

        Response response = controller.get(ID);

        assertEquals(200, response.getStatus());
        verify(cortex).forward(any(), eq(ACCOUNT + "_" + ID), eq("GET"), eq("api/v1/query_range"),
                eq("query=avg%28vector%28time%28%29%29%29&start=1735689600&end=1735695000&step=1m"), any(),
                isNull());
        verify(rcf).detect(List.of(List.of(new Point(1735689600000L, 1.0), new Point(1735689660000L, 2.0),
                new Point(1735689720000L, 3.0))), new RcfSidecarClient.Settings(8, 256, null, null, null, null));
        JsonNode result = ((JsonNode) response.getEntity()).path("data").path("result");
        assertEquals(List.of("", "upper_band", "lower_band", "score"), List.of(
                result.path(0).path("metric").path("anomaly_detector_preview").asString(""),
                result.path(1).path("metric").path("anomaly_detector_preview").asString(),
                result.path(2).path("metric").path("anomaly_detector_preview").asString(),
                result.path(3).path("metric").path("anomaly_detector_preview").asString()));
        assertEquals("[[1735689720,\"3.5\"]]", JSON.writeValueAsString(result.path(1).path("values")));
    }

    @Test
    void aWorkspaceWhoseKeyAmpCannotUseIsPreviewedAsHoldingNoSamples() {
        answer(200, MATRIX);
        when(keys.readTenant(any(), anyString())).thenReturn(ApsWorkspaceKeys.UNREADABLE_TENANT);

        controller.post(ID, FORM, body("query=RCF%28max%28y%29%2C4%29&start=1&end=2&step=60"));

        verify(cortex).forward(any(), eq(ApsWorkspaceKeys.UNREADABLE_TENANT), eq("GET"), eq("api/v1/query_range"),
                eq("query=max%28y%29&start=1&end=2&step=60"), any(), isNull());
    }

    @Test
    void aPostsFormBodyWinsOverTheQueryString() {
        answer(200, MATRIX);
        query = "query=RCF%28sum%28x%29%29&step=5m";

        controller.post(ID, FORM, body("query=RCF%28max%28y%29%2C4%29&start=1&end=2&step=60"));

        verify(cortex).forward(any(), eq(ACCOUNT + "_" + ID), eq("GET"), eq("api/v1/query_range"),
                eq("query=max%28y%29&start=1&end=2&step=60"), any(), isNull());
        verify(rcf).detect(anyList(), eq(new RcfSidecarClient.Settings(4, 256, null, null, null, null)));
    }

    @Test
    void aBodyThatIsNoFormIsNotReadAsPrometheusReadsNone() {
        answer(200, MATRIX);
        query = "query=RCF%28sum%28x%29%29&step=5m";

        controller.post(ID, "application/json", body("query=RCF%28max%28y%29%29"));

        verify(cortex).forward(any(), any(), any(), any(), eq("query=sum%28x%29&step=5m"), any(), isNull());
    }

    @Test
    void aFormOverPrometheussLimitIsBadDataAndNothingReachesCortex() {
        String tooLong = "query=RCF%28sum%28x%29%29&pad=" + "a".repeat(PrometheusForm.MAX_FORM_BYTES);

        Response response = controller.post(ID, FORM, body(tooLong));

        assertEquals(400, response.getStatus());
        assertEquals("error parsing form values: http: POST too large",
                ((JsonNode) response.getEntity()).path("error").asString());
        verifyNoInteractions(cortex, rcf);
    }

    @Test
    void aQueryThatIsNoRcfFunctionIsBadDataAndNothingReachesCortex() {
        query = "query=avg%28x%29&start=1&end=2&step=1";

        Response response = controller.get(ID);

        assertEquals(400, response.getStatus());
        JsonNode error = (JsonNode) response.getEntity();
        assertEquals("error", error.path("status").asString());
        assertEquals("bad_data", error.path("errorType").asString());
        verifyNoInteractions(cortex, rcf);
    }

    @Test
    void whatCortexRefusesIsAnsweredAsCortexAnsweredIt() {
        answer(400, "{\"status\":\"error\",\"errorType\":\"bad_data\",\"error\":\"invalid parameter \\\"start\\\"\"}");
        query = "query=RCF%28sum%28x%29%29";

        Response response = controller.get(ID);

        assertEquals(400, response.getStatus());
        assertEquals("invalid parameter \"start\"", ((JsonNode) response.getEntity()).path("error").asString());
        verifyNoInteractions(rcf);
    }

    @Test
    void anUnknownWorkspaceIsNotFound() {
        query = "query=RCF%28sum%28x%29%29";

        assertEquals("ResourceNotFoundException", assertThrows(AwsException.class,
                () -> controller.get("ws-missing")).getErrorCode());
        verifyNoInteractions(cortex);
    }

    @Test
    void thePreviewsRouteIsTheVendoredTablesSoTheRouteFilterMovesIt() {
        ApsPrometheusApis apis = ApsPrometheusApis.table();

        for (String method : List.of("GET", "POST")) {
            ApsPrometheusApis.Route route = apis.route(method, "/workspaces/" + ID + "/anomalydetectors/preview")
                    .orElseThrow();
            assertEquals("PreviewAnomalyDetector", route.api());
            assertEquals(ApsAnomalyDetectorPreviewController.ROUTE, route.path());
        }
        assertFalse(apis.servesPath("/workspaces/" + ID + "/anomalydetectors/ad-1"));
        assertFalse(apis.servesPath("/workspaces/../anomalydetectors/preview"));
    }

    private void answer(int status, String body) {
        when(cortex.forward(any(), any(), any(), any(), any(), any(), any())).thenReturn(new CortexSidecarClient.Reply(
                status, Map.of(), new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8))));
    }

    private static ByteArrayInputStream body(String form) {
        return new ByteArrayInputStream(form.getBytes(StandardCharsets.UTF_8));
    }
}
