package io.floci.aws.services.s3;

import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.s3.S3Client;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;

/**
 * {@link S3AccessPointIamEnforcementIntegrationTest} under IAM enforcement alone, which decides a signed request before
 * S3 sees it, and so decides the access point's policy and the bucket's itself: on each key of a batch delete, on a
 * copy's source, on a browser upload, whose credential is only in its form, and for an account's root.
 */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class S3AccessPointIamOnlyIntegrationTest extends S3AccessPointIamEnforcementIntegrationTest {

    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC);
    private static final String DENY_RESTRICTED_WRITES = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Principal":"*","Action":"s3:PutObject",
             "Resource":"%s/object/*","Condition":{"StringEquals":{"aws:ResourceTag/team":"restricted"}}}]}
            """;

    /**
     * A browser upload through an access point is checked on the object through it, as a PutObject is: the access
     * point's policy denying writes refuses it, while the bucket takes the same upload.
     */
    @Test
    void aBrowserUploadThroughAnAccessPointIsRefusedWhatItsPolicyDenies() {
        UserCredentials ownerKeys = user(ACCOUNT, ALLOW_S3);
        try (S3Client owner = client(ownerKeys)) {
            String bucket = bucket(owner, ownerKeys);
            AccessPoint point = accessPoint(ownerKeys, bucket, "");
            putAccessPointPolicy(ownerKeys, point.name(), DENY_WRITES.formatted(point.arn()));

            upload(ownerKeys, point.alias()).statusCode(403).body(containsString("AccessDenied"));
            upload(ownerKeys, bucket).statusCode(204);
        }
    }

    /**
     * An object key may hold a line break, and a browser upload of one through an access point is checked on the
     * object through it as any other: the access point's policy denying writes refuses it.
     */
    @Test
    void aBrowserUploadOfAKeyHoldingALineBreakIsRefusedWhatTheAccessPointsPolicyDenies() {
        UserCredentials ownerKeys = user(ACCOUNT, ALLOW_S3);
        try (S3Client owner = client(ownerKeys)) {
            String bucket = bucket(owner, ownerKeys);
            AccessPoint point = accessPoint(ownerKeys, bucket, "");
            putAccessPointPolicy(ownerKeys, point.name(), DENY_WRITES.formatted(point.arn()));

            upload(ownerKeys, point.alias(), "line\nbreak.txt").statusCode(403).body(containsString("AccessDenied"));
            upload(ownerKeys, bucket, "line\nbreak.txt").statusCode(204);
            owner.deleteObject(request -> request.bucket(bucket).key("line\nbreak.txt"));
        }
    }

    /**
     * A browser upload through an access point is offered the access point's tags, as a PutObject through it is: a
     * policy refusing writes through an access point tagged {@code team=restricted} refuses the upload through the
     * tagged one and takes it through one tagged otherwise.
     */
    @Test
    void aBrowserUploadThroughAnAccessPointIsOfferedItsTags() {
        UserCredentials ownerKeys = user(ACCOUNT, ALLOW_S3);
        try (S3Client owner = client(ownerKeys)) {
            String bucket = bucket(owner, ownerKeys);
            AccessPoint restricted = accessPoint(ownerKeys, bucket, TAGS.formatted("restricted"));
            AccessPoint open = accessPoint(ownerKeys, bucket, TAGS.formatted("open"));
            putAccessPointPolicy(ownerKeys, restricted.name(), DENY_RESTRICTED_WRITES.formatted(restricted.arn()));
            putAccessPointPolicy(ownerKeys, open.name(), DENY_RESTRICTED_WRITES.formatted(open.arn()));

            upload(ownerKeys, restricted.alias()).statusCode(403).body(containsString("AccessDenied"));
            upload(ownerKeys, open.alias()).statusCode(204);
        }
    }

    /**
     * An account's root, which no policy of its own limits, is refused through an access point what the access
     * point's policy denies it, as a bucket policy refuses it, while it reads the bucket itself.
     */
    @Test
    void anAccountsRootIsRefusedThroughAnAccessPointWhatItsPolicyDenies() {
        UserCredentials ownerKeys = user(ACCOUNT, ALLOW_S3);
        try (S3Client owner = client(ownerKeys)) {
            String bucket = bucket(owner, ownerKeys);
            AccessPoint point = accessPoint(ownerKeys, bucket, "");
            putAccessPointPolicy(ownerKeys, point.name(), DENY_READS.formatted(point.arn()));

            String root = auth(ACCOUNT, "s3");
            given().header("Authorization", root).get("/" + point.alias() + "/key.txt").then().statusCode(403)
                    .body(containsString("AccessDenied"));
            given().header("Authorization", root).get("/" + bucket + "/key.txt").then().statusCode(200)
                    .body(containsString("hello"));
        }
    }

    private static ValidatableResponse upload(UserCredentials keys, String bucket) {
        return upload(keys, bucket, "posted.txt");
    }

    private static ValidatableResponse upload(UserCredentials keys, String bucket, String key) {
        String credential = keys.accessKeyId() + "/" + DATE.format(Instant.now()) + "/us-east-1/s3/aws4_request";
        return given()
                .multiPart("key", key)
                .multiPart("x-amz-credential", credential)
                .multiPart("file", "posted.txt", "posted".getBytes(StandardCharsets.UTF_8), "text/plain")
                .when().post("/" + bucket).then();
    }
}
