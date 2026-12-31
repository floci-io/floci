package io.floci.aws.services.s3;

import io.floci.aws.testing.AccessKeyUploads;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.S3IamEnforcementProfile;
import io.floci.aws.testutil.S3RequestSigner;
import io.floci.aws.testutil.S3SigV4aRequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.filter.Filter;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * S3's keys of how a request was signed, as AWS's pages give them: {@code s3:authType} is REST-HEADER for
 * "header-based authentication", REST-QUERY-STRING "for query strings" and POST "for POST"; {@code s3:signatureAge}
 * "limits the maximum age of X-Amz-Date in a signature only for presigned requests"; {@code s3:x-amz-content-sha256}
 * holds the {@code x-amz-content-sha256} header of a request signed in its Authorization header; and
 * {@code s3:signatureversion} is {@code AWS4-HMAC-SHA256} for Signature Version 4.
 */
@QuarkusTest
@TestProfile(S3IamEnforcementProfile.class)
class S3SigningConditionKeysIntegrationTest {
    private static final String OWNER = "111122223333";
    /** The default account's root stand-in: a POST names its credential in its form only. */
    private static final String DEFAULT_ACCOUNT = "test";
    private static final String ALLOW_S3 = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"s3:*","Resource":"*"}]}
            """;
    private static final String KEY = "report.txt";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aPresignedReadIsCheckedAsQueryStringAuthenticationAndAHeaderSignedOneAsHeaderAuthentication()
            throws Exception {
        Owner owner = owner("auth-type");
        owner.denyRead("StringEquals", "s3:authType", "REST-QUERY-STRING");
        assertEquals(200, owner.headerSignedRead(owner.signer()).statusCode());
        assertEquals(403, owner.presignedRead(owner.signer()).statusCode());

        owner.denyRead("StringNotEquals", "s3:authType", "REST-HEADER");
        assertEquals(200, owner.headerSignedRead(owner.signer()).statusCode());
        assertEquals(403, owner.presignedRead(owner.signer()).statusCode());
    }

    @Test
    void aPresignedReadOlderThanThePolicyAllowsIsRefusedAndAHeaderSignedOneHasNoAge() throws Exception {
        Owner owner = owner("signature-age");
        owner.denyRead("NumericGreaterThan", "s3:signatureAge", "60000");
        S3RequestSigner minutesAgo = owner.signer().signedAt(Instant.now().minus(Duration.ofMinutes(5)));
        assertEquals(403, owner.presignedRead(minutesAgo).statusCode());
        assertEquals(200, owner.presignedRead(owner.signer()).statusCode());
        assertEquals(200, owner.headerSignedRead(minutesAgo).statusCode());
    }

    /** The names a presigned URL is signed under count, and one in another case that is sent with them is ignored. */
    @Test
    void aPresignedReadIsCheckedByTheExactNamesOfItsSigningParameters() throws Exception {
        Owner owner = owner("signing-names");
        S3RequestSigner minutesAgo = owner.signer().signedAt(Instant.now().minus(Duration.ofMinutes(5)));
        String otherDate = "x-amz-date=" + DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'")
                .withZone(ZoneOffset.UTC).format(Instant.now());
        String otherAlgorithm = "x-amz-algorithm=other";

        owner.denyRead("NumericGreaterThan", "s3:signatureAge", "60000");
        assertEquals(403, owner.presignedRead(minutesAgo, otherDate).statusCode());
        assertEquals(403, owner.presignedRead(minutesAgo, otherAlgorithm).statusCode());
        assertEquals(200, owner.presignedRead(owner.signer(), otherDate).statusCode());

        owner.denyRead("StringEquals", "s3:authType", "REST-QUERY-STRING");
        assertEquals(403, owner.presignedRead(owner.signer(), otherAlgorithm).statusCode());

        owner.denyRead("StringEquals", "s3:signatureversion", "AWS4-HMAC-SHA256");
        assertEquals(403, owner.presignedRead(owner.signer(), otherAlgorithm).statusCode());
    }

    /** Signed with Signature Version 4 or 4A: "When signing your requests, you can use either". */
    @Test
    void anUploadSignedInItsHeaderIsCheckedWithItsContentHashHeader() {
        Owner owner = owner("content-sha256");
        owner.putBucketPolicy("""
                {"Effect":"Deny","Principal":"*","Action":"s3:PutObject","Resource":"arn:aws:s3:::%s/*",
                  "Condition":{"StringEquals":{"s3:x-amz-content-sha256":"UNSIGNED-PAYLOAD"}}}
                """.formatted(owner.bucket()));
        assertEquals(403, owner.headerSignedPut(owner.signer().withContentSha256("UNSIGNED-PAYLOAD")).statusCode());
        assertEquals(200, owner.headerSignedPut(owner.signer()).statusCode());

        S3SigV4aRequestSigner asymmetric = S3SigV4aRequestSigner.signedAs(owner.keys().accessKeyId(),
                owner.keys().secretAccessKey());
        assertEquals(403, owner.headerSignedPut(asymmetric.withContentSha256("UNSIGNED-PAYLOAD")).statusCode());
        assertEquals(200, owner.headerSignedPut(asymmetric).statusCode());
    }

    @Test
    void aSignatureVersionFourRequestIsCheckedWithItsAlgorithm() throws Exception {
        Owner owner = owner("signature-version");
        owner.denyRead("StringNotEquals", "s3:signatureversion", "AWS4-HMAC-SHA256");
        assertEquals(200, owner.headerSignedRead(owner.signer()).statusCode());
        assertEquals(200, owner.presignedRead(owner.signer()).statusCode());

        owner.denyRead("StringEquals", "s3:signatureversion", "AWS4-HMAC-SHA256");
        assertEquals(403, owner.headerSignedRead(owner.signer()).statusCode());
        assertEquals(403, owner.presignedRead(owner.signer()).statusCode());
    }

    @Test
    void aPresignedPostIsCheckedAsPostAuthentication() {
        Owner owner = owner("post", DEFAULT_ACCOUNT);
        Response allowed = AccessKeyUploads.postUpload(owner.bucket(), "first.txt", owner.keys().accessKeyId(),
                owner.keys().secretAccessKey());
        assertEquals(204, allowed.statusCode(), allowed.asString());
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), auth(DEFAULT_ACCOUNT, "iam"), owner.user(), "no-post", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Action":"s3:PutObject","Resource":"*",
                  "Condition":{"StringEquals":{"s3:authType":"POST"}}}]}
                """);
        Response denied = AccessKeyUploads.postUpload(owner.bucket(), "posted.txt", owner.keys().accessKeyId(),
                owner.keys().secretAccessKey());
        assertEquals(403, denied.statusCode(), denied.asString());
        assertEquals(200, owner.headerSignedPut(owner.signer()).statusCode());
    }

    private Owner owner(String name) {
        return owner(name, OWNER);
    }

    /** A user of {@code account} allowed every S3 action, owning a bucket holding {@link #KEY}. */
    private Owner owner(String name, String account) {
        String suffix = UUID.randomUUID().toString();
        String user = "signing-" + name + "-" + suffix;
        UserCredentials keys = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), auth(account, "iam"), user);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), auth(account, "iam"), user, "s3", ALLOW_S3);
        String bucket = "signing-" + name + "-" + suffix.substring(0, 8);
        S3RequestSigner signer = S3RequestSigner.signedAs(keys.accessKeyId(), keys.secretAccessKey());
        cleanup.register(() -> EnforcementFixtures.removeBucket(endpoint.getPort(), signer, bucket));
        try (S3Client s3 = client(keys)) {
            s3.createBucket(request -> request.bucket(bucket));
            s3.putObject(request -> request.bucket(bucket).key(KEY), RequestBody.fromString("quarterly"));
        }
        return new Owner(user, keys, bucket);
    }

    private S3Client client(UserCredentials keys) {
        return AwsTestClients.create(S3Client.builder().forcePathStyle(true), keys.accessKeyId(),
                keys.secretAccessKey(), Region.US_EAST_1, endpoint);
    }

    private final class Owner {
        private final String user;
        private final UserCredentials keys;
        private final String bucket;

        Owner(String user, UserCredentials keys, String bucket) {
            this.user = user;
            this.keys = keys;
            this.bucket = bucket;
        }

        String user() {
            return user;
        }

        UserCredentials keys() {
            return keys;
        }

        String bucket() {
            return bucket;
        }

        S3RequestSigner signer() {
            return S3RequestSigner.signedAs(keys.accessKeyId(), keys.secretAccessKey());
        }

        /** Replaces the bucket's policy with one statement denying {@code s3:GetObject} where the condition holds. */
        void denyRead(String operator, String key, String value) {
            putBucketPolicy("""
                    {"Effect":"Deny","Principal":"*","Action":"s3:GetObject","Resource":"arn:aws:s3:::%s/*",
                      "Condition":{"%s":{"%s":"%s"}}}
                    """.formatted(bucket, operator, key, value));
        }

        void putBucketPolicy(String statement) {
            try (S3Client s3 = client(keys)) {
                s3.putBucketPolicy(request -> request.bucket(bucket)
                        .policy("{\"Version\":\"2012-10-17\",\"Statement\":[" + statement + "]}"));
            }
        }

        Response headerSignedRead(S3RequestSigner signer) {
            return given().filter(signer).get("/" + bucket + "/" + KEY);
        }

        Response presignedRead(S3RequestSigner signer) throws Exception {
            String query = signer.presignedQuery("GET", endpoint.resolve(bucket + "/" + KEY), 3600);
            return given().urlEncodingEnabled(false).get("/" + bucket + "/" + KEY + "?" + query);
        }

        /** A presigned read that signs {@code parameter} too and sends it ahead of the signing parameters. */
        Response presignedRead(S3RequestSigner signer, String parameter) throws Exception {
            String query = signer.presignedQuery("GET", endpoint.resolve(bucket + "/" + KEY + "?" + parameter), 3600);
            return given().urlEncodingEnabled(false).get("/" + bucket + "/" + KEY + "?" + query);
        }

        Response headerSignedPut(Filter signer) {
            return given().filter(signer).body("uploaded".getBytes(StandardCharsets.UTF_8))
                    .put("/" + bucket + "/uploaded.txt");
        }
    }
}
