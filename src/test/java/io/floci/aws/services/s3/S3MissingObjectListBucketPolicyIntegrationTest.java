package io.floci.aws.services.s3;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.S3EnforceAuthProfile;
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
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;

/**
 * S3's own check, without IAM enforcement, reads only the bucket policy: a signed caller of the bucket's
 * account whose {@code s3:ListBucket} the policy denies reads an object it may get, and is refused a
 * missing key or a delete marker with {@code 403 AccessDenied} rather than told {@code 404 NoSuchKey},
 * as {@link S3MissingObjectListBucketIamEnforcementIntegrationTest} sets out.
 */
@QuarkusTest
@TestProfile(S3EnforceAuthProfile.class)
class S3MissingObjectListBucketPolicyIntegrationTest {

    private static final S3RequestSigner ROOT = S3RequestSigner.signedAs("test", "test");
    /** Denies the user {@code %1$s} the action {@code %2$s} on the resource {@code %3$s}. */
    private static final String DENY = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Deny",
             "Principal":{"AWS":"arn:aws:iam::000000000000:user/%1$s"},
             "Action":"%2$s","Resource":"%3$s"}]}""";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aBucketPolicyDenyingListBucketTurnsAMissingKeyIntoAccessDenied() {
        String bucket = bucket();
        String name = "missing-list-" + UUID.randomUUID().toString().substring(0, 8);
        S3RequestSigner caller = user(name);
        given().filter(ROOT).contentType("application/json").body(DENY.formatted(name, "s3:ListBucket", "arn:aws:s3:::" + bucket))
                .when().put("/" + bucket + "?policy").then().statusCode(200);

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
        }
    }

    @Test
    void aBucketPolicyDenyingGetObjectRefusesAMissingKeyThatCouldBeListed() {
        // Passes on main too: it pins that the read is checked before listing.
        String bucket = bucket();
        String name = "missing-list-" + UUID.randomUUID().toString().substring(0, 8);
        S3RequestSigner caller = user(name);
        given().filter(ROOT).contentType("application/json")
                .body(DENY.formatted(name, "s3:GetObject", "arn:aws:s3:::" + bucket + "/*"))
                .when().put("/" + bucket + "?policy").then().statusCode(200);

        given().filter(caller).when().get("/" + bucket + "/missing.txt")
        .then()
            .statusCode(403)
            .body("Error.Code", equalTo("AccessDenied"));
    }

    @Test
    void withoutABucketPolicyAMissingKeyIsNoSuchKey() {
        // Passes on main too: a caller of the bucket's account may list it unless a policy says otherwise.
        String bucket = bucket();
        S3RequestSigner caller = user("missing-list-" + UUID.randomUUID().toString().substring(0, 8));

        given().filter(caller).when().get("/" + bucket + "/missing.txt")
        .then()
            .statusCode(404)
            .body("Error.Code", equalTo("NoSuchKey"));
        given().filter(caller).when().get("/" + bucket + "/deleted.txt")
        .then()
            .statusCode(404)
            .header("x-amz-delete-marker", equalTo("true"));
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
            given().filter(ROOT).contentType("text/plain").body("present")
                    .when().put("/" + bucket + "/" + key).then().statusCode(200);
        }
        given().filter(ROOT).when().delete("/" + bucket + "/deleted.txt").then().statusCode(204);
        return bucket;
    }

    private S3RequestSigner user(String name) {
        UserCredentials keys = EnforcementFixtures.createUser(cleanup, RestAssured.port, auth("test", "iam"), name);
        return S3RequestSigner.signedAs(keys.accessKeyId(), keys.secretAccessKey());
    }
}
