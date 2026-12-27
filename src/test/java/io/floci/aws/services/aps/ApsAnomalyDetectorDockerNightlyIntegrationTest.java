package io.floci.aws.services.aps;

import io.floci.aws.testing.SidecarContainersProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.time.Duration;
import java.util.List;

import static io.floci.aws.services.aps.ApsSignedRequests.APS;
import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;

/**
 * Runs anomaly detection on a real Cortex and the real Random Cut Forest sidecar, each started by its manager exactly as
 * in production. First the user guide's PreviewAnomalyDetector example, whose bands the forest, seeded as the sidecar
 * seeds it, answers as the guide's sample answer does. Then a detector over a query every instant has a value for:
 * its first evaluation reads the query's history from Cortex, scores it, and writes the score, bands and value back
 * to the workspace, where a query reads them under the detector's alias. Last, the detector is deleted, so no later
 * application sharing this profile's storage evaluates it again.
 */
@QuarkusTest
@TestProfile(SidecarContainersProfile.class)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class ApsAnomalyDetectorDockerNightlyIntegrationTest {

    private static final String ALIAS = "floci-nightly-time";
    private static final Duration EVALUATION_TIMEOUT = Duration.ofSeconds(120);

    private static String workspace;
    private static String detectorId;

    @BeforeAll
    static void requireCortexAndTheForest() {
        SidecarContainersProfile.requireDockerAndImage("floci.services.aps.cortex-image");
        SidecarContainersProfile.requireDockerAndImage("floci.services.aps.rcf-image");
    }

    @Test
    @Order(0)
    void createAWorkspace() {
        workspace = ApsSignedRequests.createWorkspace(APS, "{\"alias\":\"anomaly-nightly\"}");
    }

    /** The user guide's example request, answered from the first point the guide's sample answer has bands for. */
    @Test
    @Order(1)
    void theUserGuidesPreviewIsAnsweredWithItsSampleBands() {
        given().header("Authorization", APS)
                .formParam("query", "RCF(avg(vector(time())), 8, 256)")
                .formParam("start", "1735689600")
                .formParam("end", "1735695000")
                .formParam("step", "60")
                .when().post("/workspaces/" + workspace + "/anomalydetectors/preview")
                .then().statusCode(200)
                .body("status", equalTo("success"))
                .body("data.result", hasSize(4))
                .body("data.result[0].values", hasSize(91))
                .body("data.result[1].metric.anomaly_detector_preview", equalTo("upper_band"))
                .body("data.result[1].values[0]", equalTo(List.of(1735693500, "1.7356943E9")))
                .body("data.result[2].metric.anomaly_detector_preview", equalTo("lower_band"))
                .body("data.result[2].values[0]", equalTo(List.of(1735693500, "1.7356928E9")))
                .body("data.result[3].metric.anomaly_detector_preview", equalTo("score"))
                .body("data.result[3].values[0]", equalTo(List.of(1735693500, "0.0")));
    }

    @Test
    @Order(2)
    void aDetectorsFirstEvaluationMakesItActive() {
        detectorId = given().header("Authorization", APS).contentType("application/json")
                .body("{\"alias\":\"" + ALIAS + "\",\"evaluationIntervalInSeconds\":30,"
                        + "\"labels\":{\"team\":\"nightly\"},"
                        + "\"configuration\":{\"randomCutForest\":{\"query\":\"avg(vector(time()))\"}}}")
                .when().post("/workspaces/" + workspace + "/anomalydetectors")
                .then().statusCode(202)
                .body("status.statusCode", equalTo("CREATING"))
                .extract().path("anomalyDetectorId");

        await().atMost(EVALUATION_TIMEOUT).untilAsserted(() -> given().header("Authorization", APS)
                .when().get("/workspaces/" + workspace + "/anomalydetectors/" + detectorId)
                .then().statusCode(200)
                .body("anomalyDetector.status.statusCode", equalTo("ACTIVE"))
                .body("anomalyDetector.status.statusReason", nullValue()));
    }

    /**
     * Each output, awaited as the detector's status is: Cortex's query-frontend evaluates an instant query that names
     * no time at the current whole second, so a query sent within the second the evaluation stamped its samples with
     * is evaluated before them and answers none.
     */
    @Test
    @Order(3)
    void theEvaluationsSeriesAreQueriedUnderTheDetectorsAlias() {
        for (String output : List.of("score", "upper_band", "lower_band", "value")) {
            await().atMost(EVALUATION_TIMEOUT).untilAsserted(() -> given().header("Authorization", APS)
                    .queryParam("query", "anomaly_detector:" + output + "{alias=\"" + ALIAS + "\"}")
                    .when().get("/workspaces/" + workspace + "/api/v1/query")
                    .then().statusCode(200)
                    .body("status", equalTo("success"))
                    .body("data.result", hasSize(1))
                    .body("data.result[0].metric.team", equalTo("nightly")));
        }
    }

    @Test
    @Order(4)
    void theDetectorIsDeleted() {
        given().header("Authorization", APS)
                .when().delete("/workspaces/" + workspace + "/anomalydetectors/" + detectorId)
                .then().statusCode(202);
        given().header("Authorization", APS)
                .when().get("/workspaces/" + workspace + "/anomalydetectors/" + detectorId)
                .then().statusCode(404);
    }
}
