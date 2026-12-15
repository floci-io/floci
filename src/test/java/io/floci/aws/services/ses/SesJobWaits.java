package io.floci.aws.services.ses;

import java.time.Duration;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;

final class SesJobWaits {

    private SesJobWaits() {
    }

    static String awaitImportJob(String auth, String jobId) {
        return awaitTerminal(auth, "/v2/email/import-jobs/" + jobId, Duration.ofSeconds(10));
    }

    static String awaitExportJob(String auth, String jobId) {
        return awaitTerminal(auth, "/v2/email/export-jobs/" + jobId, Duration.ofSeconds(5));
    }

    private static String awaitTerminal(String auth, String path, Duration timeout) {
        return await("terminal JobStatus for " + path)
                .atMost(timeout).pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(50))
                .until(() -> given().header("Authorization", auth)
                                .when().get(path).then().statusCode(200).extract().jsonPath().getString("JobStatus"),
                        status -> "COMPLETED".equals(status) || "FAILED".equals(status) || "CANCELLED".equals(status));
    }
}
