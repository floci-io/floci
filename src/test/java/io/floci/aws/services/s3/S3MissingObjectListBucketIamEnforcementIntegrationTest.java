package io.floci.aws.services.s3;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.S3IamEnforcementProfile;
import io.floci.aws.testutil.S3RequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;

/**
 * A signed read of a key that does not exist, or whose current version is a delete marker, answers
 * {@code 404 NoSuchKey} only when the caller may also {@code s3:ListBucket} the bucket, and
 * {@code 403 AccessDenied} otherwise, without the {@code x-amz-delete-marker} header. AWS answered so on
 * 2026-12-09 for GetObject, HeadObject, GetObjectAttributes and SelectObjectContent, header-signed and
 * presigned, for a role whose identity policy granted the reads with and without {@code s3:ListBucket}.
 * A PutObject or DeleteObject conditional on an ETag answered {@code 404 NoSuchKey} for a missing key
 * either way.
 */
@QuarkusTest
@TestProfile(S3IamEnforcementProfile.class)
class S3MissingObjectListBucketIamEnforcementIntegrationTest {

    private static final S3RequestSigner ROOT = S3RequestSigner.signedAs("test", "test");
    private static final String READS = """
            {"Effect":"Allow","Action":["s3:GetObject","s3:GetObjectAttributes","s3:PutObject","s3:DeleteObject"],
             "Resource":"arn:aws:s3:::%1$s/*"}""";
    private static final String LIST = """
            {"Effect":"Allow","Action":"s3:ListBucket","Resource":"arn:aws:s3:::%1$s"}""";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aCallerWhoCannotListTheBucketIsDeniedAMissingKeyAndADeleteMarker() throws Exception {
        String bucket = bucket();
        S3RequestSigner caller = user(bucket, false);

        given().filter(caller).when().get("/" + bucket + "/present.txt").then().statusCode(200);
        for (String key : new String[] {"missing.txt", "deleted.txt"}) {
            given().filter(caller).when().get("/" + bucket + "/" + key)
            .then()
                .statusCode(403)
                .header("x-amz-delete-marker", nullValue())
                .body("Error.Code", equalTo("AccessDenied"));
            given().filter(caller).when().head("/" + bucket + "/" + key)
            .then()
                .statusCode(403)
                .header("x-amz-delete-marker", nullValue());
            given().filter(caller).header("x-amz-object-attributes", "ETag")
            .when()
                .get("/" + bucket + "/" + key + "?attributes")
            .then()
                .statusCode(403)
                .body("Error.Code", equalTo("AccessDenied"));
            given().filter(caller).contentType("application/xml").body(SELECT)
            .when()
                .post("/" + bucket + "/" + key + "?select&select-type=2")
            .then()
                .statusCode(403)
                .body("Error.Code", equalTo("AccessDenied"));
        }

        String query = caller.presignedQuery("GET", URI.create(endpoint + bucket + "/missing.txt"), 300);
        given().urlEncodingEnabled(false).when().get("/" + bucket + "/missing.txt?" + query)
        .then()
            .statusCode(403)
            .body("Error.Code", equalTo("AccessDenied"));
    }

    @Test
    void aCallerWhoCanListTheBucketGetsNoSuchKey() throws Exception {
        // Passes on main too: listing was never needed for a 404.
        String bucket = bucket();
        S3RequestSigner caller = user(bucket, true);

        for (String key : new String[] {"missing.txt", "deleted.txt"}) {
            String deleteMarker = key.equals("deleted.txt") ? "true" : null;
            given().filter(caller).when().get("/" + bucket + "/" + key)
            .then()
                .statusCode(404)
                .header("x-amz-delete-marker", equalTo(deleteMarker))
                .body("Error.Code", equalTo("NoSuchKey"));
            given().filter(caller).when().head("/" + bucket + "/" + key)
            .then()
                .statusCode(404)
                .header("x-amz-delete-marker", equalTo(deleteMarker));
            given().filter(caller).header("x-amz-object-attributes", "ETag")
            .when()
                .get("/" + bucket + "/" + key + "?attributes")
            .then()
                .statusCode(404)
                .body("Error.Code", equalTo("NoSuchKey"));
        }

        String query = caller.presignedQuery("GET", URI.create(endpoint + bucket + "/missing.txt"), 300);
        given().urlEncodingEnabled(false).when().get("/" + bucket + "/missing.txt?" + query)
        .then()
            .statusCode(404)
            .body("Error.Code", equalTo("NoSuchKey"));
    }

    @Test
    void aConditionalWriteOrDeleteOfAMissingKeyIsNoSuchKeyWithoutListBucket() {
        // Passes on main too: it pins that the rule stays on the reads.
        String bucket = bucket();
        S3RequestSigner caller = user(bucket, false);
        String etag = given().filter(ROOT).when().head("/" + bucket + "/present.txt")
                .then().statusCode(200).extract().header("ETag");

        given().filter(caller).header("If-Match", etag).contentType("text/plain").body("x")
        .when()
            .put("/" + bucket + "/missing.txt")
        .then()
            .statusCode(404)
            .body(containsString("<Code>NoSuchKey</Code>"));
        given().filter(caller).header("If-Match", etag)
        .when()
            .delete("/" + bucket + "/missing.txt")
        .then()
            .statusCode(404)
            .body(containsString("<Code>NoSuchKey</Code>"));
    }

    /** A versioned bucket holding {@code present.txt}, and {@code deleted.txt} under a delete marker. */
    private String bucket() {
        String bucket = "missing-list-" + UUID.randomUUID().toString().substring(0, 8);
        given().filter(ROOT).when().put("/" + bucket).then().statusCode(200);
        cleanup.register(() -> EnforcementFixtures.removeBucket(endpoint.getPort(), ROOT, bucket));
        given().filter(ROOT).contentType("application/xml")
                .body("<VersioningConfiguration><Status>Enabled</Status></VersioningConfiguration>")
                .when().put("/" + bucket + "?versioning").then().statusCode(200);
        for (String key : new String[] {"present.txt", "deleted.txt"}) {
            given().filter(ROOT).contentType("text/plain").body("a,b\n1,2\n")
                    .when().put("/" + bucket + "/" + key).then().statusCode(200);
        }
        given().filter(ROOT).when().delete("/" + bucket + "/deleted.txt").then().statusCode(204);
        return bucket;
    }

    /** A user of the default account allowed the object reads and writes, and listing when {@code list}. */
    private S3RequestSigner user(String bucket, boolean list) {
        String name = "missing-list-" + UUID.randomUUID().toString().substring(0, 8);
        UserCredentials keys = EnforcementFixtures.createUser(cleanup, RestAssured.port, auth("test", "iam"), name);
        String statements = READS.formatted(bucket) + (list ? "," + LIST.formatted(bucket) : "");
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth("test", "iam"), name, "reads",
                "{\"Version\":\"2012-10-17\",\"Statement\":[" + statements + "]}");
        return S3RequestSigner.signedAs(keys.accessKeyId(), keys.secretAccessKey());
    }

    private static final String SELECT = """
            <SelectObjectContentRequest>
              <Expression>SELECT * FROM S3Object</Expression>
              <InputSerialization><CSV><FileHeaderInfo>NONE</FileHeaderInfo></CSV></InputSerialization>
              <OutputSerialization><CSV /></OutputSerialization>
            </SelectObjectContentRequest>
            """;
}
