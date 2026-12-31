package io.floci.aws.services.s3;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;

/**
 * CopyObject and UploadPartCopy answer {@code x-amz-copy-source-version-id}, "the version of the source
 * object that was copied, if you have enabled versioning on the source bucket" (UploadPartCopy).
 */
@QuarkusTest
class S3CopySourceVersionIdIntegrationTest {

    private static final String VERSIONED = "copy-source-version-id-it";
    private static final String UNVERSIONED = "copy-source-version-id-plain-it";
    private static final String DEST = "copy-source-version-id-dest-it";
    private static final String KEY = "source.txt";

    private static String firstVersionId;
    private static String latestVersionId;

    @BeforeAll
    static void createSources() {
        given().when().put("/" + VERSIONED).then().statusCode(200);
        given().body("<VersioningConfiguration><Status>Enabled</Status></VersioningConfiguration>")
                .when().put("/" + VERSIONED + "?versioning").then().statusCode(200);
        firstVersionId = put(VERSIONED, "first");
        latestVersionId = put(VERSIONED, "latest");

        given().when().put("/" + UNVERSIONED).then().statusCode(200);
        put(UNVERSIONED, "plain");

        given().when().put("/" + DEST).then().statusCode(200);
    }

    @Test
    void copyObjectAnswersTheLatestVersionCopied() {
        given()
                .header("x-amz-copy-source", "/" + VERSIONED + "/" + KEY)
                .when().put("/" + DEST + "/copy-latest")
                .then()
                .statusCode(200)
                .header("x-amz-copy-source-version-id", equalTo(latestVersionId));
    }

    @Test
    void copyObjectAnswersTheVersionNamedInTheCopySource() {
        given()
                .header("x-amz-copy-source", "/" + VERSIONED + "/" + KEY + "?versionId=" + firstVersionId)
                .when().put("/" + DEST + "/copy-first")
                .then()
                .statusCode(200)
                .header("x-amz-copy-source-version-id", equalTo(firstVersionId));
    }

    @Test
    void copyObjectFromAnUnversionedSourceAnswersNoSourceVersion() {
        given()
                .header("x-amz-copy-source", "/" + UNVERSIONED + "/" + KEY)
                .when().put("/" + DEST + "/copy-plain")
                .then()
                .statusCode(200)
                .header("x-amz-copy-source-version-id", nullValue());
    }

    @Test
    void uploadPartCopyAnswersTheLatestVersionCopied() {
        uploadPartCopy("/" + VERSIONED + "/" + KEY, "part-latest")
                .header("x-amz-copy-source-version-id", equalTo(latestVersionId));
    }

    @Test
    void uploadPartCopyAnswersTheVersionNamedInTheCopySource() {
        uploadPartCopy("/" + VERSIONED + "/" + KEY + "?versionId=" + firstVersionId, "part-first")
                .header("x-amz-copy-source-version-id", equalTo(firstVersionId));
    }

    @Test
    void uploadPartCopyFromAnUnversionedSourceAnswersNoSourceVersion() {
        uploadPartCopy("/" + UNVERSIONED + "/" + KEY, "part-plain")
                .header("x-amz-copy-source-version-id", nullValue());
    }

    private static ValidatableResponse uploadPartCopy(String copySource, String destKey) {
        String uploadId = given()
                .when().post("/" + DEST + "/" + destKey + "?uploads")
                .then().statusCode(200)
                .extract().xmlPath().getString("InitiateMultipartUploadResult.UploadId");
        return given()
                .header("x-amz-copy-source", copySource)
                .when().put("/" + DEST + "/" + destKey + "?uploadId=" + uploadId + "&partNumber=1")
                .then()
                .statusCode(200);
    }

    private static String put(String bucket, String body) {
        return given()
                .contentType("text/plain")
                .body(body)
                .when().put("/" + bucket + "/" + KEY)
                .then().statusCode(200)
                .extract().header("x-amz-version-id");
    }
}
