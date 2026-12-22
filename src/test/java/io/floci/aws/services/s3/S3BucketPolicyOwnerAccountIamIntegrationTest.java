package io.floci.aws.services.s3;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

/**
 * Under IAM enforcement alone, which decides a signed request before S3 sees it, the operations botocore's S3 model
 * says only an identity in the bucket owner's account may call: "the calling identity must both have the
 * GetBucketPolicy permissions on the specified bucket and belong to the bucket owner's account", and "If you have the
 * correct permissions, but you're not using an identity that belongs to the bucket owner's account, Amazon S3 returns
 * a 405 Method Not Allowed error".
 */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class S3BucketPolicyOwnerAccountIamIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String OWNER_ACCOUNT = "333344445555";
    private static final String OTHER_ACCOUNT = "444455556666";
    private static final DateTimeFormatter AMZ_DATE_FMT =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource
    URI endpoint;

    /**
     * A caller from another account is refused the bucket policy with 403 while IAM refuses it, and with 405 Method
     * Not Allowed once the owner's bucket policy grants it what its own policy allows, while the owner's root reads it.
     */
    @Test
    void aCallerFromAnotherAccountThatIamAllowsIsToldMethodNotAllowed() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "policy-owner-iam-" + suffix;
        String userName = "policy-owner-iam-user-" + suffix;
        String actions = "[\"s3:GetBucketPolicy\",\"s3:PutBucketPolicy\",\"s3:DeleteBucketPolicy\"]";
        createBucketAsRoot(bucket, OWNER_ACCOUNT);
        String userAuthorization = EnforcementFixtures.auth(OTHER_ACCOUNT, "iam");
        String accessKeyId = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), userAuthorization, userName)
                .accessKeyId();
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), userAuthorization, userName, "BucketPolicyAccess", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":%s,"Resource":"arn:aws:s3:::%s"}
                ]}""".formatted(actions, bucket));

        given()
                .header("Authorization", auth(accessKeyId, "s3"))
        .when()
                .get("/" + bucket + "?policy")
        .then()
                .statusCode(403)
                .body("Error.Code", equalTo("AccessDenied"));

        String grant = """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%s:user/%s"},"Action":%s,
                   "Resource":"arn:aws:s3:::%s"}
                ]}""".formatted(OTHER_ACCOUNT, userName, actions, bucket);
        putBucketPolicy(bucket, grant, OWNER_ACCOUNT);

        given()
                .header("Authorization", auth(accessKeyId, "s3"))
        .when()
                .get("/" + bucket + "?policy")
        .then()
                .statusCode(405)
                .body("Error.Code", equalTo("MethodNotAllowed"));
        given()
                .header("Authorization", auth(accessKeyId, "s3"))
                .contentType("application/json")
                .body(grant)
        .when()
                .put("/" + bucket + "?policy")
        .then()
                .statusCode(405)
                .body("Error.Code", equalTo("MethodNotAllowed"));
        given()
                .header("Authorization", auth(accessKeyId, "s3"))
        .when()
                .delete("/" + bucket + "?policy")
        .then()
                .statusCode(405)
                .body("Error.Code", equalTo("MethodNotAllowed"));
        given()
                .header("Authorization", auth(OWNER_ACCOUNT, "s3"))
        .when()
                .get("/" + bucket + "?policy")
        .then()
                .statusCode(200)
                .body(containsString("s3:DeleteBucketPolicy"));
    }

    /** Creates the bucket as root in {@code accountId}, removing it as the test ends. */
    private void createBucketAsRoot(String bucket, String accountId) {
        given()
                .header("Authorization", auth(accountId, "s3"))
        .when()
                .put("/" + bucket)
        .then()
                .statusCode(200);
        cleanup.register(() -> given().header("Authorization", auth(accountId, "s3")).delete("/" + bucket));
    }

    private static void putBucketPolicy(String bucket, String policyDocument, String accountId) {
        given()
                .header("Authorization", auth(accountId, "s3"))
                .contentType("application/json")
                .body(policyDocument)
        .when()
                .put("/" + bucket + "?policy")
        .then()
                .statusCode(200);
    }

    private static String auth(String accessKeyId, String service) {
        String amzDate = AMZ_DATE_FMT.format(Instant.now()).substring(0, 8);
        return "AWS4-HMAC-SHA256 Credential=" + accessKeyId + "/" + amzDate + "/" + REGION + "/" + service
                + "/aws4_request, SignedHeaders=host, Signature=abc";
    }
}
