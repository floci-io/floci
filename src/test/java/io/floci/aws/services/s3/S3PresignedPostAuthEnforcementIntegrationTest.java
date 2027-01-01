package io.floci.aws.services.s3;

import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.S3IamEnforcementProfile;
import io.floci.aws.testutil.S3RequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.specification.RequestSpecification;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Base64;

import static io.floci.aws.core.common.auth.SigV4RequestValidator.LEGACY_ACCESS_KEY_ID;
import static io.floci.aws.core.common.auth.SigV4RequestValidator.LEGACY_SECRET_KEY;
import static io.floci.aws.testing.EnforcementFixtures.createKmsKeyNamed;
import static io.floci.aws.testing.EnforcementFixtures.createUser;
import static io.floci.aws.testing.EnforcementFixtures.removeBucket;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;

/**
 * Regression coverage for presigned POST (browser-form multipart upload) rejecting fabricated
 * or absent credentials once {@code floci.services.s3.enforce-auth} is enabled: see the fix in
 * {@code S3Controller#validatePresignedPostAuth}.
 *
 * <p>It runs on {@link S3IamEnforcementProfile}, whose global bucket namespace is inert here: every
 * bucket the class creates is reached only from the account that owns it.
 */
@QuarkusTest
@TestProfile(S3IamEnforcementProfile.class)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class S3PresignedPostAuthEnforcementIntegrationTest {

    private static final String BUCKET = "presigned-post-auth-bucket";
    // Matches the "20260101" date embedded in every credential scope built by this test class.
    private static final String AMZ_DATE = "20260101T000000Z";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource
    URI endpoint;

    @Test
    @Order(1)
    void createBucket() {
        given()
        .filter(S3RequestSigner.signedAs(LEGACY_ACCESS_KEY_ID, LEGACY_SECRET_KEY))
        .when()
            .put("/" + BUCKET)
        .then()
            .statusCode(200);
    }

    @Test
    @Order(10)
    void rejectsUploadWithNoPolicyAndFabricatedCredentials() {
        given()
            .multiPart("key", "anon-upload.txt")
            .multiPart("x-amz-credential", "totally-fake/20260101/us-east-1/s3/aws4_request")
            .multiPart("x-amz-signature", "0000000000000000000000000000000000000000000000000000000000dead")
            .multiPart("file", "anon-upload.txt",
                    "uploaded with no real credentials".getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
            .post("/" + BUCKET)
        .then()
            .statusCode(403)
            .body("Error.Code", Matchers.equalTo("AccessDenied"));
    }

    @Test
    @Order(11)
    void rejectsUploadWithValidPolicyButFabricatedSignature() {
        String key = "fabricated-signature.txt";
        String policyBase64 = buildPolicyBase64(BUCKET, key);

        given()
            .multiPart("key", key)
            .multiPart("policy", policyBase64)
            .multiPart("x-amz-algorithm", "AWS4-HMAC-SHA256")
            .multiPart("x-amz-credential", LEGACY_ACCESS_KEY_ID + "/20260101/us-east-1/s3/aws4_request")
            .multiPart("x-amz-date", AMZ_DATE)
            .multiPart("x-amz-signature",
                    "0000000000000000000000000000000000000000000000000000000000dead")
            .multiPart("file", "fabricated-signature.txt",
                    "should not be stored".getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
            .post("/" + BUCKET)
        .then()
            .statusCode(403)
            .body("Error.Code", Matchers.equalTo("SignatureDoesNotMatch"));

        given()
            .filter(S3RequestSigner.signedAs(LEGACY_ACCESS_KEY_ID, LEGACY_SECRET_KEY))
        .when()
            .get("/" + BUCKET + "/" + key)
        .then()
            .statusCode(404);
    }

    @Test
    @Order(12)
    void rejectsUploadWithUnknownAccessKeyId() {
        String key = "unknown-key.txt";
        String policyBase64 = buildPolicyBase64(BUCKET, key);
        String credential = "AKIAUNKNOWNACCESSKEY/20260101/us-east-1/s3/aws4_request";
        String signature = signPolicy(policyBase64, credential, "some-random-secret");

        given()
            .multiPart("key", key)
            .multiPart("policy", policyBase64)
            .multiPart("x-amz-algorithm", "AWS4-HMAC-SHA256")
            .multiPart("x-amz-credential", credential)
            .multiPart("x-amz-date", AMZ_DATE)
            .multiPart("x-amz-signature", signature)
            .multiPart("file", "unknown-key.txt",
                    "should not be stored".getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
            .post("/" + BUCKET)
        .then()
            .statusCode(403)
            .body("Error.Code", Matchers.equalTo("SignatureDoesNotMatch"));
    }

    @Test
    @Order(13)
    void rejectsUploadMissingRequiredFormFields() {
        String key = "missing-date.txt";
        String policyBase64 = buildPolicyBase64(BUCKET, key);
        String credential = LEGACY_ACCESS_KEY_ID + "/20260101/us-east-1/s3/aws4_request";
        String signature = signPolicy(policyBase64, credential, LEGACY_SECRET_KEY);

        // Missing x-amz-date entirely, even though the policy and signature are otherwise genuine.
        given()
            .multiPart("key", key)
            .multiPart("policy", policyBase64)
            .multiPart("x-amz-algorithm", "AWS4-HMAC-SHA256")
            .multiPart("x-amz-credential", credential)
            .multiPart("x-amz-signature", signature)
            .multiPart("file", "missing-date.txt",
                    "should not be stored".getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
            .post("/" + BUCKET)
        .then()
            .statusCode(403)
            .body("Error.Code", Matchers.equalTo("AccessDenied"));
    }

    @Test
    @Order(14)
    void rejectsUploadWithMalformedCredentialScope() {
        String key = "malformed-scope.txt";
        String policyBase64 = buildPolicyBase64(BUCKET, key);
        // Wrong service ("ec2" instead of "s3") in an otherwise well-formed credential scope.
        String credential = LEGACY_ACCESS_KEY_ID + "/20260101/us-east-1/ec2/aws4_request";
        String signature = signPolicy(policyBase64, credential, LEGACY_SECRET_KEY);

        given()
            .multiPart("key", key)
            .multiPart("policy", policyBase64)
            .multiPart("x-amz-algorithm", "AWS4-HMAC-SHA256")
            .multiPart("x-amz-credential", credential)
            .multiPart("x-amz-date", AMZ_DATE)
            .multiPart("x-amz-signature", signature)
            .multiPart("file", "malformed-scope.txt",
                    "should not be stored".getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
            .post("/" + BUCKET)
        .then()
            .statusCode(403)
            .body("Error.Code", Matchers.equalTo("AccessDenied"));
    }

    @Test
    @Order(15)
    void rejectsUploadWhereFormDateDisagreesWithCredentialScope() {
        String key = "date-mismatch.txt";
        String policyBase64 = buildPolicyBase64(BUCKET, key);
        String credential = LEGACY_ACCESS_KEY_ID + "/20260101/us-east-1/s3/aws4_request";
        String signature = signPolicy(policyBase64, credential, LEGACY_SECRET_KEY);

        // x-amz-date's date (20260102) disagrees with the credential scope's date (20260101).
        given()
            .multiPart("key", key)
            .multiPart("policy", policyBase64)
            .multiPart("x-amz-algorithm", "AWS4-HMAC-SHA256")
            .multiPart("x-amz-credential", credential)
            .multiPart("x-amz-date", "20260102T000000Z")
            .multiPart("x-amz-signature", signature)
            .multiPart("file", "date-mismatch.txt",
                    "should not be stored".getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
            .post("/" + BUCKET)
        .then()
            .statusCode(403)
            .body("Error.Code", Matchers.equalTo("AccessDenied"));
    }

    @Test
    @Order(16)
    void rejectsUploadWithImpossibleFormDate() {
        String key = "impossible-date.txt";
        String policyBase64 = buildPolicyBase64(BUCKET, key);
        // "20261332" has the right digit shape but month 13 / day 32 don't exist; same for the
        // 99:99:99 time. The credential scope's date is made to match digit-for-digit so only
        // strict calendar parsing (not a same-date-string comparison) can catch this.
        String credential = LEGACY_ACCESS_KEY_ID + "/20261332/us-east-1/s3/aws4_request";
        String signature = signPolicy(policyBase64, credential, LEGACY_SECRET_KEY);

        given()
            .multiPart("key", key)
            .multiPart("policy", policyBase64)
            .multiPart("x-amz-algorithm", "AWS4-HMAC-SHA256")
            .multiPart("x-amz-credential", credential)
            .multiPart("x-amz-date", "20261332T999999Z")
            .multiPart("x-amz-signature", signature)
            .multiPart("file", "impossible-date.txt",
                    "should not be stored".getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
            .post("/" + BUCKET)
        .then()
            .statusCode(403)
            .body("Error.Code", Matchers.equalTo("AccessDenied"));
    }

    @Test
    @Order(20)
    void acceptsUploadWithGenuineSignature() {
        String key = "uploads/genuine.txt";
        String fileContent = "uploaded with a real signature";
        String policyBase64 = buildPolicyBase64(BUCKET, key);
        String credential = LEGACY_ACCESS_KEY_ID + "/20260101/us-east-1/s3/aws4_request";
        String signature = signPolicy(policyBase64, credential, LEGACY_SECRET_KEY);

        given()
            .multiPart("key", key)
            .multiPart("policy", policyBase64)
            .multiPart("x-amz-algorithm", "AWS4-HMAC-SHA256")
            .multiPart("x-amz-credential", credential)
            .multiPart("x-amz-date", AMZ_DATE)
            .multiPart("x-amz-signature", signature)
            .multiPart("file", "genuine.txt", fileContent.getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
            .post("/" + BUCKET)
        .then()
            .statusCode(204)
            .header("ETag", notNullValue());

        given()
            .filter(S3RequestSigner.signedAs(LEGACY_ACCESS_KEY_ID, LEGACY_SECRET_KEY))
        .when()
            .get("/" + BUCKET + "/" + key)
        .then()
            .statusCode(200)
            .body(Matchers.equalTo(fileContent));
    }

    @Test
    @Order(21)
    void rejectsExpiredPolicyEvenWithGenuineSignature() {
        String key = "uploads/expired.txt";
        String expiration = Instant.now().minusSeconds(3600)
                .atZone(ZoneOffset.UTC)
                .format(DateTimeFormatter.ISO_INSTANT);
        String policy = """
                {
                  "expiration": "%s",
                  "conditions": [
                    {"bucket": "%s"},
                    {"key": "%s"}
                  ]
                }
                """.formatted(expiration, BUCKET, key);
        String policyBase64 = Base64.getEncoder().encodeToString(policy.getBytes(StandardCharsets.UTF_8));
        String credential = LEGACY_ACCESS_KEY_ID + "/20260101/us-east-1/s3/aws4_request";
        String signature = signPolicy(policyBase64, credential, LEGACY_SECRET_KEY);

        given()
            .multiPart("key", key)
            .multiPart("policy", policyBase64)
            .multiPart("x-amz-algorithm", "AWS4-HMAC-SHA256")
            .multiPart("x-amz-credential", credential)
            .multiPart("x-amz-date", AMZ_DATE)
            .multiPart("x-amz-signature", signature)
            .multiPart("file", "expired.txt",
                    "should not be stored".getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
            .post("/" + BUCKET)
        .then()
            .statusCode(403)
            .body("Error.Code", Matchers.equalTo("AccessDenied"));
    }

    @Test
    @Order(22)
    void rejectsPolicyWithNoExpirationEvenWithGenuineSignature() {
        String key = "uploads/no-expiration.txt";
        String policy = """
                {
                  "conditions": [
                    {"bucket": "%s"},
                    {"key": "%s"}
                  ]
                }
                """.formatted(BUCKET, key);
        String policyBase64 = Base64.getEncoder().encodeToString(policy.getBytes(StandardCharsets.UTF_8));
        String credential = LEGACY_ACCESS_KEY_ID + "/20260101/us-east-1/s3/aws4_request";
        String signature = signPolicy(policyBase64, credential, LEGACY_SECRET_KEY);

        given()
            .multiPart("key", key)
            .multiPart("policy", policyBase64)
            .multiPart("x-amz-algorithm", "AWS4-HMAC-SHA256")
            .multiPart("x-amz-credential", credential)
            .multiPart("x-amz-date", AMZ_DATE)
            .multiPart("x-amz-signature", signature)
            .multiPart("file", "no-expiration.txt",
                    "should not be stored".getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
            .post("/" + BUCKET)
        .then()
            .statusCode(403)
            .body("Error.Code", Matchers.equalTo("AccessDenied"));
    }

    // --- IAM identity-policy enforcement (#3195): a genuinely-signed presigned POST from a
    // real IAM user must still be evaluated against that user's identity policy, the same way
    // a header-signed request is. Before the fix, IamEnforcementFilter never saw this credential
    // at all (it arrives only in the multipart form body), so an explicit Deny had no effect.

    @Test
    @Order(30)
    void rejectsGenuineSignatureWhenIdentityPolicyDeniesPutObject() {
        String key = "uploads/iam-denied.txt";
        String userName = "presigned-post-denied-user";
        UserCredentials credentials = createUser(cleanup, endpoint.getPort(), IAM_ROOT_AUTH, userName);
        String accessKeyId = credentials.accessKeyId();
        String secretKey = credentials.secretAccessKey();
        putUserPolicy(userName, "DenyPutObject", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Deny","Action":"s3:PutObject","Resource":"*"}
                ]}""");

        String policyBase64 = buildPolicyBase64(BUCKET, key);
        String credential = accessKeyId + "/20260101/us-east-1/s3/aws4_request";
        String signature = signPolicy(policyBase64, credential, secretKey);

        given()
            .multiPart("key", key)
            .multiPart("policy", policyBase64)
            .multiPart("x-amz-algorithm", "AWS4-HMAC-SHA256")
            .multiPart("x-amz-credential", credential)
            .multiPart("x-amz-date", AMZ_DATE)
            .multiPart("x-amz-signature", signature)
            .multiPart("file", "iam-denied.txt",
                    "should not be stored".getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
            .post("/" + BUCKET)
        .then()
            .statusCode(403)
            .body("Error.Code", Matchers.equalTo("AccessDenied"));
    }

    @Test
    @Order(31)
    void acceptsGenuineSignatureWhenIdentityPolicyAllowsPutObject() {
        String key = "uploads/iam-allowed.txt";
        String fileContent = "uploaded by a permitted IAM user";
        String userName = "presigned-post-allowed-user";
        UserCredentials credentials = createUser(cleanup, endpoint.getPort(), IAM_ROOT_AUTH, userName);
        String accessKeyId = credentials.accessKeyId();
        String secretKey = credentials.secretAccessKey();
        putUserPolicy(userName, "AllowPutObject", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"s3:PutObject","Resource":"arn:aws:s3:::%1$s/*"}
                ]}""".formatted(BUCKET));

        String policyBase64 = buildPolicyBase64(BUCKET, key);
        String credential = accessKeyId + "/20260101/us-east-1/s3/aws4_request";
        String signature = signPolicy(policyBase64, credential, secretKey);

        given()
            .multiPart("key", key)
            .multiPart("policy", policyBase64)
            .multiPart("x-amz-algorithm", "AWS4-HMAC-SHA256")
            .multiPart("x-amz-credential", credential)
            .multiPart("x-amz-date", AMZ_DATE)
            .multiPart("x-amz-signature", signature)
            .multiPart("file", "iam-allowed.txt", fileContent.getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
            .post("/" + BUCKET)
        .then()
            .statusCode(204)
            .header("ETag", notNullValue());
    }

    @Test
    @Order(32)
    void acceptsGenuineSignatureWhenOnlyBucketPolicyAllowsPutObject() {
        String bucket = "presigned-post-bucket-policy-bucket";
        String key = "uploads/bucket-policy-only.txt";
        String fileContent = "uploaded under a bucket-policy-only grant";
        String userName = "presigned-post-bucket-policy-user";
        UserCredentials credentials = createUser(cleanup, endpoint.getPort(), IAM_ROOT_AUTH, userName);
        String accessKeyId = credentials.accessKeyId();
        String secretKey = credentials.secretAccessKey();

        createBucket(bucket);
        putBucketPolicy(bucket, """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow",
                   "Principal":{"AWS":"arn:aws:iam::000000000000:user/%1$s"},
                   "Action":"s3:PutObject",
                   "Resource":"arn:aws:s3:::%2$s/*"}
                ]}""".formatted(userName, bucket));

        String policyBase64 = buildPolicyBase64(bucket, key);
        String credential = accessKeyId + "/20260101/us-east-1/s3/aws4_request";
        String signature = signPolicy(policyBase64, credential, secretKey);

        given()
            .multiPart("key", key)
            .multiPart("policy", policyBase64)
            .multiPart("x-amz-algorithm", "AWS4-HMAC-SHA256")
            .multiPart("x-amz-credential", credential)
            .multiPart("x-amz-date", AMZ_DATE)
            .multiPart("x-amz-signature", signature)
            .multiPart("file", "bucket-policy-only.txt",
                    fileContent.getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
            .post("/" + bucket)
        .then()
            .statusCode(204)
            .header("ETag", notNullValue());
    }

    @Test
    @Order(33)
    void rejectsGenuineSignatureWhenBucketPolicyDeniesPutObject() {
        String bucket = "presigned-post-bucket-policy-deny-bucket";
        String key = "uploads/bucket-policy-denied.txt";
        String userName = "presigned-post-bucket-policy-denied-user";
        UserCredentials credentials = createUser(cleanup, endpoint.getPort(), IAM_ROOT_AUTH, userName);
        String accessKeyId = credentials.accessKeyId();
        String secretKey = credentials.secretAccessKey();
        putUserPolicy(userName, "AllowPutObject", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"s3:PutObject","Resource":"*"}
                ]}""");

        createBucket(bucket);
        putBucketPolicy(bucket, """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Deny",
                   "Principal":{"AWS":"arn:aws:iam::000000000000:user/%1$s"},
                   "Action":"s3:PutObject",
                   "Resource":"arn:aws:s3:::%2$s/*"}
                ]}""".formatted(userName, bucket));

        String policyBase64 = buildPolicyBase64(bucket, key);
        String credential = accessKeyId + "/20260101/us-east-1/s3/aws4_request";
        String signature = signPolicy(policyBase64, credential, secretKey);

        given()
            .multiPart("key", key)
            .multiPart("policy", policyBase64)
            .multiPart("x-amz-algorithm", "AWS4-HMAC-SHA256")
            .multiPart("x-amz-credential", credential)
            .multiPart("x-amz-date", AMZ_DATE)
            .multiPart("x-amz-signature", signature)
            .multiPart("file", "bucket-policy-denied.txt",
                    "should not be stored".getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
            .post("/" + bucket)
        .then()
            .statusCode(403)
            .body("Error.Code", equalTo("AccessDenied"));
    }

    /**
     * Regression for a tag-condition spoofing gap: a presigned POST's signed policy document
     * covers the multipart fields, never the request's outer HTTP headers, and {@code
     * S3Controller} does not apply any tag to the uploaded object on this path at all. A
     * bucket-policy grant conditioned on {@code s3:RequestObjectTag/*} must not be satisfiable by
     * setting an unsigned {@code x-amz-tagging} header, since a caller could then obtain a grant
     * meant only for tagged uploads without the object ever carrying that tag.
     */
    @Test
    @Order(34)
    void rejectsGenuineSignatureWhenBucketPolicyGrantRequiresATagTheHeaderCannotSupply() {
        String bucket = "presigned-post-tag-condition-bucket";
        String key = "uploads/tag-condition.txt";
        String userName = "presigned-post-tag-condition-user";
        UserCredentials credentials = createUser(cleanup, endpoint.getPort(), IAM_ROOT_AUTH, userName);
        String accessKeyId = credentials.accessKeyId();
        String secretKey = credentials.secretAccessKey();

        createBucket(bucket);
        putBucketPolicy(bucket, """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow",
                   "Principal":{"AWS":"arn:aws:iam::000000000000:user/%1$s"},
                   "Action":"s3:PutObject",
                   "Resource":"arn:aws:s3:::%2$s/*",
                   "Condition":{"StringEquals":{"s3:RequestObjectTag/team":"eng"}}}
                ]}""".formatted(userName, bucket));

        String policyBase64 = buildPolicyBase64(bucket, key);
        String credential = accessKeyId + "/20260101/us-east-1/s3/aws4_request";
        String signature = signPolicy(policyBase64, credential, secretKey);

        given()
            .header("x-amz-tagging", "team=eng")
            .multiPart("key", key)
            .multiPart("policy", policyBase64)
            .multiPart("x-amz-algorithm", "AWS4-HMAC-SHA256")
            .multiPart("x-amz-credential", credential)
            .multiPart("x-amz-date", AMZ_DATE)
            .multiPart("x-amz-signature", signature)
            .multiPart("file", "tag-condition.txt",
                    "should not be stored".getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
            .post("/" + bucket)
        .then()
            .statusCode(403)
            .body("Error.Code", equalTo("AccessDenied"));
    }

    /**
     * The bucket policy reads the encryption keys from the form's fields, not the request's headers: the KMS key field
     * names the key by an alias, which the key holds as the ARN of the key it names.
     */
    @ParameterizedTest
    @CsvSource({
            "x-amz-server-side-encryption,StringNotEquals,204",
            "x-amz-server-side-encryption,StringEquals,403",
            "x-amz-server-side-encryption-aws-kms-key-id,StringNotEquals,204",
            "x-amz-server-side-encryption-aws-kms-key-id,StringEquals,403"
    })
    @Order(35)
    void presignedPostUsesBucketEncryptionConditionsFromForm(String field, String operator, int expectedStatus) {
        String bucket = "presigned-post-encryption-" + expectedStatus + "-"
                + (field.endsWith("key-id") ? "key" : "method");
        String key = "uploads/encrypted.txt";
        String alias = "alias/" + bucket;
        String keyArn = createKmsKeyNamed(endpoint.getPort(),
                authorizationHeader(LEGACY_ACCESS_KEY_ID).replace("/s3/", "/kms/"), alias);
        String value = field.endsWith("key-id") ? keyArn : "aws:kms";
        createBucket(bucket);
        putBucketPolicy(bucket, """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Deny","Principal":"*","Action":"s3:PutObject",
                   "Resource":"arn:aws:s3:::%s/*","Condition":{"%s":{"s3:%s":"%s"}}}
                ]}""".formatted(bucket, operator, field, value));
        String policy = """
                {"expiration":"%s","conditions":[
                  {"bucket":"%s"},{"key":"%s"},
                  {"x-amz-server-side-encryption":"aws:kms"},
                  {"x-amz-server-side-encryption-aws-kms-key-id":"%s"}
                ]}""".formatted(Instant.now().plusSeconds(3600), bucket, key, alias);
        String policyBase64 = Base64.getEncoder().encodeToString(policy.getBytes(StandardCharsets.UTF_8));
        String credential = LEGACY_ACCESS_KEY_ID + "/20260101/us-east-1/s3/aws4_request";

        given()
            .header(field, "header-only-value")
            .multiPart("key", key)
            .multiPart("policy", policyBase64)
            .multiPart("x-amz-algorithm", "AWS4-HMAC-SHA256")
            .multiPart("x-amz-credential", credential)
            .multiPart("x-amz-date", AMZ_DATE)
            .multiPart("x-amz-signature", signPolicy(policyBase64, credential, LEGACY_SECRET_KEY))
            .multiPart("X-Amz-Server-Side-Encryption", "aws:kms")
            .multiPart("X-Amz-Server-Side-Encryption-Aws-Kms-Key-Id", alias)
            .multiPart("file", "encrypted.txt", "encrypted".getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
            .post("/" + bucket)
        .then()
            .statusCode(expectedStatus);

        given()
            .filter(S3RequestSigner.signedAs(LEGACY_ACCESS_KEY_ID, LEGACY_SECRET_KEY))
        .when()
            .get("/" + bucket + "/" + key)
        .then()
            .statusCode(expectedStatus == 403 ? 404 : 200);
    }

        @ParameterizedTest
        @NullSource
        @ValueSource(strings = "AES256")
        @Order(36)
        void presignedPostRejectsKmsKeyWithoutKmsEncryption(String encryption) {
        String bucket = "presigned-post-invalid-kms-" + (encryption == null ? "missing" : "aes256");
        String key = "uploads/invalid.txt";
        createBucket(bucket);
        putBucketPolicy(bucket, """
            {"Version":"2012-10-17","Statement":[
              {"Effect":"Deny","Principal":"*","Action":"s3:PutObject",
               "Resource":"arn:aws:s3:::%s/*",
               "Condition":{"StringNotEquals":{"s3:x-amz-server-side-encryption-aws-kms-key-id":"approved-key"}}}
            ]}""".formatted(bucket));
        String encryptionCondition = encryption == null ? ""
            : "{\"x-amz-server-side-encryption\":\"%s\"},".formatted(encryption);
        String policy = """
            {"expiration":"%s","conditions":[
              {"bucket":"%s"},{"key":"%s"},%s
              {"x-amz-server-side-encryption-aws-kms-key-id":"approved-key"}
            ]}""".formatted(Instant.now().plusSeconds(3600), bucket, key, encryptionCondition);
        String policyBase64 = Base64.getEncoder().encodeToString(policy.getBytes(StandardCharsets.UTF_8));
        String credential = LEGACY_ACCESS_KEY_ID + "/20260101/us-east-1/s3/aws4_request";

        RequestSpecification upload = given()
            .header("x-amz-server-side-encryption", "aws:kms")
            .multiPart("key", key)
            .multiPart("policy", policyBase64)
            .multiPart("x-amz-algorithm", "AWS4-HMAC-SHA256")
            .multiPart("x-amz-credential", credential)
            .multiPart("x-amz-date", AMZ_DATE)
            .multiPart("x-amz-signature", signPolicy(policyBase64, credential, LEGACY_SECRET_KEY))
            .multiPart("X-Amz-Server-Side-Encryption-Aws-Kms-Key-Id", "approved-key");
        if (encryption != null) {
            upload.multiPart("X-Amz-Server-Side-Encryption", encryption);
        }
        upload.multiPart("file", "invalid.txt", "invalid".getBytes(StandardCharsets.UTF_8), "text/plain");
        upload.when()
            .post("/" + bucket)
        .then()
            .statusCode(400)
            .body("Error.Code", equalTo("InvalidArgument"));

        given()
            .filter(S3RequestSigner.signedAs(LEGACY_ACCESS_KEY_ID, LEGACY_SECRET_KEY))
        .when()
            .get("/" + bucket + "/" + key)
        .then()
            .statusCode(404);
        }

        /** Removes {@link #BUCKET}, which the tests from {@code createBucket} on share, with the objects they uploaded. */
    /**
     * A caller from another account, outside the bucket owner's organization, is refused with "Access Denied" alone:
     * "Cross-account requests outside of the same organization return a generic Access Denied message". IAM refuses
     * the POST before its signature is read, on the bucket's owner as the decision resolves it.
     */
    @Test
    @Order(37)
    void anotherAccountsCallerIsToldAccessDeniedAlone() {
        UserCredentials credentials = createUser(cleanup, endpoint.getPort(), OTHER_ACCOUNT_IAM_AUTH,
                "presigned-post-other-account");

        given()
            .multiPart("key", "uploads/other-account.txt")
            .multiPart("x-amz-credential", credentials.accessKeyId() + "/20260101/us-east-1/s3/aws4_request")
            .multiPart("file", "other-account.txt",
                    "should not be stored".getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
            .post("/" + BUCKET)
        .then()
            .statusCode(403)
            .body("Error.Code", Matchers.equalTo("AccessDenied"))
            .body("Error.Message", Matchers.equalTo("Access Denied"));
    }

    @Test
    @Order(99)
    void cleanup_removeTheSharedBucket() {
        removeBucket(endpoint.getPort(), S3RequestSigner.signedAs(LEGACY_ACCESS_KEY_ID, LEGACY_SECRET_KEY),
                BUCKET);
    }

    /** Creates {@code bucket} as the account root, having first registered its removal. */
    private void createBucket(String bucket) {
        cleanup.register(() -> removeBucket(endpoint.getPort(),
                S3RequestSigner.signedAs(LEGACY_ACCESS_KEY_ID, LEGACY_SECRET_KEY), bucket));
        given()
            .filter(S3RequestSigner.signedAs(LEGACY_ACCESS_KEY_ID, LEGACY_SECRET_KEY))
        .when()
            .put("/" + bucket)
        .then()
            .statusCode(200);
    }

    private static void putBucketPolicy(String bucket, String policyDocument) {
        given()
            .filter(S3RequestSigner.signedAs(LEGACY_ACCESS_KEY_ID, LEGACY_SECRET_KEY))
            .contentType("application/json")
            .body(policyDocument)
        .when()
            .put("/" + bucket + "?policy")
        .then()
            .statusCode(200);
    }

    private static final String IAM_ROOT_AUTH =
            "AWS4-HMAC-SHA256 Credential=" + LEGACY_ACCESS_KEY_ID + "/20260101/us-east-1/iam/aws4_request"
                    + ", SignedHeaders=host, Signature=abc";

    private static final String OTHER_ACCOUNT_IAM_AUTH =
            "AWS4-HMAC-SHA256 Credential=222233334444/20260101/us-east-1/iam/aws4_request"
                    + ", SignedHeaders=host, Signature=abc";

    private static void putUserPolicy(String userName, String policyName, String policyDocument) {
        given()
            .formParam("Action", "PutUserPolicy")
            .formParam("UserName", userName)
            .formParam("PolicyName", policyName)
            .formParam("PolicyDocument", policyDocument)
            .header("Authorization", authorizationHeader(LEGACY_ACCESS_KEY_ID).replace("/s3/", "/iam/"))
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    private static String authorizationHeader(String accessKeyId) {
        return "AWS4-HMAC-SHA256 Credential=" + accessKeyId + "/20260101/us-east-1/s3/aws4_request"
                + ", SignedHeaders=host;x-amz-date, Signature=test";
    }

    private static String buildPolicyBase64(String bucket, String key) {
        String expiration = Instant.now().plusSeconds(3600)
                .atZone(ZoneOffset.UTC)
                .format(DateTimeFormatter.ISO_INSTANT);
        String policy = """
                {
                  "expiration": "%s",
                  "conditions": [
                    {"bucket": "%s"},
                    {"key": "%s"}
                  ]
                }
                """.formatted(expiration, bucket, key);
        return Base64.getEncoder().encodeToString(policy.getBytes(StandardCharsets.UTF_8));
    }

    private static String signPolicy(String policyBase64, String credential, String secretKey) {
        try {
            String[] parts = credential.split("/");
            String date = parts[1];
            String region = parts[2];
            String service = parts[3];
            byte[] signingKey = deriveSigningKey(secretKey, date, region, service);
            return hexEncode(hmacSha256(signingKey, policyBase64));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static byte[] deriveSigningKey(String secretKey, String date, String region,
                                           String service) throws Exception {
        byte[] kSecret = ("AWS4" + secretKey).getBytes(StandardCharsets.UTF_8);
        byte[] kDate = hmacSha256(kSecret, date);
        byte[] kRegion = hmacSha256(kDate, region);
        byte[] kService = hmacSha256(kRegion, service);
        return hmacSha256(kService, "aws4_request");
    }

    private static byte[] hmacSha256(byte[] key, String data) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
    }

    private static String hexEncode(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }
}
