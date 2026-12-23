package io.floci.aws.services.aps;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ApsPrometheusApisTest {

    private static final String WORKSPACE = "/workspaces/ws-1a2b3c4d-0000-4000-8000-000000000000";

    @Test
    void theVendoredTableServesEveryApiTheUserGuideLists() {
        ApsPrometheusApis apis = ApsPrometheusApis.table();

        assertEquals(Set.of("RemoteWrite", "QueryMetrics", "GetSeries", "GetLabels", "GetMetricMetadata", "ListRules",
                        "ListAlerts", "CreateAlertManagerAlerts", "ListAlertManagerAlerts", "ListAlertManagerAlertGroups",
                        "ListAlertManagerReceivers", "GetAlertManagerStatus", "ListAlertManagerSilences",
                        "PutAlertManagerSilences", "GetAlertManagerSilence", "DeleteAlertManagerSilence",
                        "PreviewAnomalyDetector"),
                Set.copyOf(apis.routes().stream().map(ApsPrometheusApis.Route::api).toList()));
        assertEquals("RemoteWrite", apis.route("POST", WORKSPACE + "/api/v1/remote_write").orElseThrow().api());
        assertEquals("QueryMetrics", apis.route("POST", WORKSPACE + "/api/v1/query_range").orElseThrow().api());
        assertEquals("GetLabels", apis.route("GET", WORKSPACE + "/api/v1/label/job/values").orElseThrow().api());
        assertEquals("DeleteAlertManagerSilence",
                apis.route("DELETE", WORKSPACE + "/alertmanager/api/v2/silence/abc").orElseThrow().api());
    }

    @Test
    void aMethodThePageDoesNotListIsNoRouteThoughThePathIsServed() {
        ApsPrometheusApis apis = ApsPrometheusApis.table();
        String values = WORKSPACE + "/api/v1/label/job/values";

        // GetLabels' page: "This URI supports only GET requests."
        assertTrue(apis.route("POST", values).isEmpty());
        assertTrue(apis.servesPath(values));
        assertEquals(Set.of("GET"), apis.methods(values));
        assertEquals(List.of("POST", "GET"),
                List.copyOf(apis.methods(WORKSPACE + "/alertmanager/api/v2/alerts")));
    }

    @Test
    void aPlaceholderMatchesOneSegmentAndNothingElseIsServed() {
        ApsPrometheusApis apis = ApsPrometheusApis.table();

        assertFalse(apis.servesPath(WORKSPACE + "/api/v1/label/a/b/values"));
        assertFalse(apis.servesPath(WORKSPACE + "/api/v1/label//values"));
        assertFalse(apis.servesPath("/workspaces//api/v1/query"));
        assertFalse(apis.servesPath(WORKSPACE + "/api/v1/query/"));
        assertFalse(apis.servesPath(WORKSPACE + "/api/v1/push"));
        assertFalse(apis.servesPath(WORKSPACE + "/api/v1/read"));
        assertFalse(apis.servesPath(WORKSPACE + "/rulegroupsnamespaces"));
        assertFalse(apis.servesPath(WORKSPACE));
        assertFalse(apis.servesPath("/api/v1/query"));
    }

    @Test
    void aPlaceholderTakesNoEncodedSlashOrDotSegmentThatCouldLeaveTheApisPath() {
        ApsPrometheusApis apis = ApsPrometheusApis.table();

        assertTrue(apis.servesPath(WORKSPACE + "/api/v1/label/U__http_2e_status/values"));
        assertTrue(apis.servesPath(WORKSPACE + "/alertmanager/api/v2/silence/0b3e1c2a-5d6f-4a7b-8c9d-0e1f2a3b4c5d"));
        assertFalse(apis.servesPath(WORKSPACE + "/api/v1/label/..%2F..%2F..%2Fingester%2Fshutdown/values"));
        assertFalse(apis.servesPath(WORKSPACE + "/api/v1/label/../values"));
        assertFalse(apis.servesPath(WORKSPACE + "/api/v1/label/./values"));
        assertFalse(apis.servesPath(WORKSPACE + "/alertmanager/api/v2/silence/.."));
        assertFalse(apis.servesPath("/workspaces/../api/v1/query"));
        assertTrue(apis.servesPath(WORKSPACE + "/api/v1/label/..job/values"));
    }

    @Test
    void literalSegmentsAreMatchedLiterally() throws Exception {
        String json = """
                {"apis": [{"name": "Dotted", "page": "p", "routes": [
                  {"method": "GET", "path": "/workspaces/{workspaceId}/a.b/{name}"}]}]}""";
        ApsPrometheusApis apis = ApsPrometheusApis.parse(
                new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)));

        assertTrue(apis.servesPath("/workspaces/ws-1/a.b/x"));
        assertFalse(apis.servesPath("/workspaces/ws-1/aXb/x"));
    }

    @Test
    void aTableWithoutApisOrWithARouteOutsideAWorkspaceIsRefused() {
        assertThrows(IllegalStateException.class, () -> ApsPrometheusApis.parse(
                new ByteArrayInputStream("{\"apis\": []}".getBytes(StandardCharsets.UTF_8))));
        String outside = """
                {"apis": [{"name": "Push", "page": "p", "routes": [{"method": "POST", "path": "/api/v1/push"}]}]}""";
        assertThrows(IllegalStateException.class, () -> ApsPrometheusApis.parse(
                new ByteArrayInputStream(outside.getBytes(StandardCharsets.UTF_8))));
    }

    @Test
    void cortexServesEveryRouteOfTheTableButThePreviewWhichFlociAnswers() {
        for (ApsPrometheusApis.Route route : ApsPrometheusApis.table().routes()) {
            if (route.path().equals(ApsAnomalyDetectorPreviewController.ROUTE)) {
                continue;
            }
            String below = route.path().substring("/workspaces/{workspaceId}/".length());
            String cortexPath = CortexSidecarClient.cortexPath(below);
            assertTrue(cortexPath.startsWith("/api/v1/push") || cortexPath.startsWith("/prometheus/api/v1/")
                            || cortexPath.startsWith("/alertmanager/api/v2/"),
                    route.api() + " maps to " + cortexPath + ", which is not a Cortex Prometheus API");
        }
    }
}
