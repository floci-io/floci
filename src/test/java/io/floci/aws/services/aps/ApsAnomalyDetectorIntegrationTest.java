package io.floci.aws.services.aps;

import io.floci.aws.services.aps.RcfSidecarClient.Expected;
import io.floci.aws.services.aps.RcfSidecarClient.ScoredPoint;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static io.floci.aws.services.aps.ApsSignedRequests.APS;
import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/**
 * The anomaly detector operations and PreviewAnomalyDetector through HTTP. Cortex and the Random Cut Forest sidecar are
 * mocked, so a detector's evaluations and the preview run Floci's own scoring without Docker; the Docker-backed
 * nightly class runs them on both.
 */
@QuarkusTest
class ApsAnomalyDetectorIntegrationTest {

    private static final String JSON = "application/json";
    private static final String MATRIX = "{\"status\":\"success\",\"data\":{\"resultType\":\"matrix\",\"result\":"
            + "[{\"metric\":{},\"values\":[[1735689600,\"1\"],[1735689660,\"2\"],[1735689720,\"3\"]]}]}}";

    @InjectMock
    CortexSidecarClient cortex;

    /** No Cortex is started: the one the workspaces are handed answers through the mocked client. */
    @InjectMock
    CortexAdminClient cortexAdmin;

    @InjectMock
    RcfSidecarClient rcf;

    private String workspaceId;

    @AfterEach
    void deleteWorkspace() {
        ApsSignedRequests.deleteWorkspace(APS, workspaceId);
    }

    @BeforeEach
    void setUp() {
        workspaceId = ApsSignedRequests.createWorkspace(APS, "{}");
        when(cortexAdmin.require()).thenReturn(new CortexSidecarManager.Ready("http://cortex.test:9009", 1));
        when(cortexAdmin.writeRuntimeConfig(anyString())).thenReturn(true);
        when(cortex.forward(any(), anyString(), eq("GET"), eq("api/v1/query_range"), any(), any(), any()))
                .thenAnswer(invocation -> reply(200, MATRIX));
        when(cortex.forward(any(), anyString(), eq("POST"), eq("api/v1/remote_write"), any(), any(), any()))
                .thenAnswer(invocation -> reply(200, ""));
        when(rcf.detect(anyList(), any())).thenReturn(List.of(List.of(
                new ScoredPoint(1735689660000L, 2.0, 0.0, new Expected(2.0, 2.0, 2.0)),
                new ScoredPoint(1735689720000L, 3.0, 0.5, new Expected(2.5, 2.0, 3.5)))));
    }

    @Test
    void aDetectorIsCreatedDescribedListedPutAndDeleted() {
        String detectorId = given().header("Authorization", APS).contentType(JSON)
                .body("{\"alias\":\"latency\",\"evaluationIntervalInSeconds\":300,"
                        + "\"missingDataAction\":{\"skip\":true},\"labels\":{\"team\":\"payments\"},"
                        + "\"configuration\":{\"randomCutForest\":{\"query\":\"avg(latency_seconds)\","
                        + "\"ignoreNearExpectedFromAbove\":{\"ratio\":0.1}}},\"tags\":{\"env\":\"test\"}}")
                .when().post("/workspaces/" + workspaceId + "/anomalydetectors")
                .then().statusCode(202)
                .body("anomalyDetectorId", matchesPattern("ad-[0-9a-f-]{36}"))
                .body("arn", containsString(":anomalydetector/" + workspaceId + "/ad-"))
                .body("status.statusCode", equalTo("CREATING"))
                .body("tags.env", equalTo("test"))
                .extract().path("anomalyDetectorId");

        awaitStatus(detectorId, "ACTIVE");
        describe(detectorId)
                .body("anomalyDetector.alias", equalTo("latency"))
                .body("anomalyDetector.evaluationIntervalInSeconds", equalTo(300))
                .body("anomalyDetector.missingDataAction.skip", equalTo(true))
                .body("anomalyDetector.configuration.randomCutForest.query", equalTo("avg(latency_seconds)"))
                .body("anomalyDetector.configuration.randomCutForest.ignoreNearExpectedFromAbove.ratio",
                        equalTo(0.1f))
                .body("anomalyDetector.labels.team", equalTo("payments"))
                .body("anomalyDetector.status.statusReason", nullValue());

        given().header("Authorization", APS)
                .when().get("/workspaces/" + workspaceId + "/anomalydetectors?alias=latency")
                .then().statusCode(200)
                .body("anomalyDetectors", hasSize(1))
                .body("anomalyDetectors[0].anomalyDetectorId", equalTo(detectorId))
                .body("anomalyDetectors[0].configuration", nullValue());

        given().header("Authorization", APS).contentType(JSON)
                .body("{\"configuration\":{\"randomCutForest\":{\"query\":\"max(latency_seconds)\"}}}")
                .when().put("/workspaces/" + workspaceId + "/anomalydetectors/" + detectorId)
                .then().statusCode(202)
                .body("status.statusCode", equalTo("UPDATING"));
        awaitStatus(detectorId, "ACTIVE");
        describe(detectorId).body("anomalyDetector.evaluationIntervalInSeconds", equalTo(60));

        given().header("Authorization", APS)
                .when().delete("/workspaces/" + workspaceId + "/anomalydetectors/" + detectorId)
                .then().statusCode(202);
        given().header("Authorization", APS)
                .when().get("/workspaces/" + workspaceId + "/anomalydetectors/" + detectorId)
                .then().statusCode(404);
    }

    @Test
    void aDetectorIsTaggedAtItsArn() {
        String arn = given().header("Authorization", APS).contentType(JSON)
                .body("{\"alias\":\"tagged\",\"configuration\":{\"randomCutForest\":{\"query\":\"sum(x)\"}}}")
                .when().post("/workspaces/" + workspaceId + "/anomalydetectors")
                .then().statusCode(202)
                .extract().path("arn");

        given().header("Authorization", APS).contentType(JSON).body("{\"tags\":{\"team\":\"payments\"}}")
                .when().post("/tags/{arn}", arn)
                .then().statusCode(200);

        given().header("Authorization", APS)
                .when().get("/tags/{arn}", arn)
                .then().statusCode(200)
                .body("tags.team", equalTo("payments"));
    }

    @Test
    void aRequestOutsideTheModelsConstraintsOrWithAQueryNoAggregationWrapsIsRefused() {
        given().header("Authorization", APS).contentType(JSON)
                .body("{\"alias\":\"small\",\"configuration\":{\"randomCutForest\":{\"query\":\"sum(x)\","
                        + "\"sampleSize\":100}}}")
                .when().post("/workspaces/" + workspaceId + "/anomalydetectors")
                .then().statusCode(400)
                .body("message", containsString("sampleSize"));
        given().header("Authorization", APS).contentType(JSON)
                .body("{\"alias\":\"raw\",\"configuration\":{\"randomCutForest\":{\"query\":\"rate(x[5m])\"}}}")
                .when().post("/workspaces/" + workspaceId + "/anomalydetectors")
                .then().statusCode(400)
                .body("message", containsString("aggregation operator"));
        given().header("Authorization", APS).contentType(JSON)
                .body("{\"configuration\":{\"randomCutForest\":{\"query\":\"sum(x)\"}}}")
                .when().post("/workspaces/" + workspaceId + "/anomalydetectors")
                .then().statusCode(400)
                .body("message", containsString("alias"));
    }

    @Test
    void aSignedPreviewIsServedOnTheWorkspacesEndpointWithTheForestsSeries() {
        given().header("Authorization", APS).urlEncodingEnabled(false)
                .when().get("/workspaces/" + workspaceId + "/anomalydetectors/preview?query="
                        + "RCF%28avg%28vector%28time%28%29%29%29%2C%208%2C%20256%29&start=1735689600&end=1735689720"
                        + "&step=1m")
                .then().statusCode(200)
                .body("status", equalTo("success"))
                .body("data.result", hasSize(4))
                .body("data.result[1].metric.anomaly_detector_preview", equalTo("upper_band"))
                .body("data.result[3].values[0][1]", equalTo("0.5"));
    }

    @Test
    void aPreviewNotSignedForApsIsNotTheDataPlanes() {
        given().header("Authorization", ApsSignedRequests.authorization("s3", "us-east-1"))
                .when().get("/workspaces/" + workspaceId + "/anomalydetectors/preview?query=RCF%28sum%28x%29%29")
                .then().statusCode(not(equalTo(200)));
    }

    private ValidatableResponse describe(String detectorId) {
        return given().header("Authorization", APS)
                .when().get("/workspaces/" + workspaceId + "/anomalydetectors/" + detectorId)
                .then().statusCode(200);
    }

    private void awaitStatus(String detectorId, String status) {
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> describe(detectorId)
                .body("anomalyDetector.status.statusCode", equalTo(status)));
    }

    private static CortexSidecarClient.Reply reply(int status, String body) {
        return new CortexSidecarClient.Reply(status, Map.of(),
                new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
    }
}
