package io.floci.aws.services.ses;

import io.floci.aws.testing.S3EnforceAuthProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;

import static io.floci.aws.services.ses.SesJobWaits.awaitExportJob;
import static io.floci.aws.services.ses.SesV2Requests.v2;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestProfile(S3EnforceAuthProfile.class)
class SesExportJobS3AuthEnforcementIntegrationTest {

    private static final String AUTH =
            "AWS4-HMAC-SHA256 Credential=111122223333/20260101/eu-west-2/ses/aws4_request";

    @Test
    void completedExportUrlCanBeFetchedWhenS3AuthIsEnforced() {
        v2(AUTH)
            .body("{\"VdmAttributes\":{\"VdmEnabled\":\"ENABLED\"}}")
        .when()
            .put("/v2/email/account/vdm")
        .then()
            .statusCode(200);

        String jobId = v2(AUTH)
            .body("""
                {"ExportDataSource": {"MessageInsightsDataSource":
                    {"StartDate": %d, "EndDate": %d}},
                 "ExportDestination": {"DataFormat": "CSV"}}
                """.formatted(Instant.now().minus(Duration.ofDays(1)).getEpochSecond(),
                    Instant.now().plus(Duration.ofDays(1)).getEpochSecond()))
        .when()
            .post("/v2/email/export-jobs")
        .then()
            .statusCode(200)
            .extract().path("JobId");

        assertEquals("COMPLETED", awaitExportJob(AUTH, jobId));

        String url = given()
            .header("Authorization", AUTH)
        .when()
            .get("/v2/email/export-jobs/" + jobId)
        .then()
            .statusCode(200)
            .extract().path("ExportDestination.S3Url");
        URI uri = URI.create(url);
        String encodedCredential = Arrays.stream(uri.getRawQuery().split("&"))
                .filter(parameter -> parameter.startsWith("X-Amz-Credential="))
                .findFirst().orElseThrow().substring("X-Amz-Credential=".length());
        String credential = URLDecoder.decode(encodedCredential, StandardCharsets.UTF_8);
        assertTrue(credential.endsWith("/eu-west-2/s3/aws4_request"));

        given()
            .urlEncodingEnabled(false)
            .header("Host", uri.getRawAuthority())
        .when()
            .get(uri.getRawPath() + "?" + uri.getRawQuery())
        .then()
            .statusCode(200)
            .body(startsWith("\"messageid\",\"sendtimestamp\""));
    }
}
