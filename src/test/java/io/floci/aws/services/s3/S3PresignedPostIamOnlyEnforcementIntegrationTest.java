package io.floci.aws.services.s3;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudtrail.CloudTrailLogWriter;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

import static io.floci.aws.testing.EnforcementFixtures.createKmsKeyNamed;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression coverage for the presigned POST gap in #3195/#3504: {@code S3Controller} only ran
 * {@code IamEnforcementFilter#authorizeAdditionalResource} inside {@code validatePresignedPostAuth},
 * which itself only runs when {@code floci.services.s3.enforce-auth} is enabled. With that flag
 * left off (its default) and only {@code floci.services.iam.enforcement-enabled} turned on, a
 * presigned POST never reached the signing principal's identity policy at all, so an explicit
 * {@code Deny} had no effect even though the equivalent header-signed and presigned-URL requests
 * were already correctly denied. This mirrors {@code S3PresignedUrlIamEnforcementIntegrationTest}'s
 * IAM-only profile, which the combined-flags profile in
 * {@code S3PresignedPostAuthEnforcementIntegrationTest} cannot exercise.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class S3PresignedPostIamOnlyEnforcementIntegrationTest {

    private static final String REGION = "us-east-1";
    /** A non-default account, distinct from the configured {@code 000000000000} default. */
    private static final String NON_DEFAULT_ACCOUNT = "222233334444";
    private static final DateTimeFormatter AMZ_DATE_FMT =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);

    @Inject
    CloudTrailLogWriter trailWriter;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void presignedPostIsDeniedWhenIdentityPolicyDeniesPutObject() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "presigned-post-iam-deny-" + suffix;
        String userName = "presigned-post-denied-user-" + suffix;

        createBucketAsRoot(bucket);
        String accessKeyId = createUser(userName);
        putUserPolicy(userName, "DenyPutObject", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Deny","Action":"s3:PutObject","Resource":"*"}
                ]}""");

        given()
                .multiPart("key", "denied.txt")
                .multiPart("x-amz-credential", presignedCredential(accessKeyId))
                .multiPart("file", "denied.txt",
                        "should not be stored".getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
                .post("/" + bucket)
        .then()
                .statusCode(403)
                .body("Error.Code", equalTo("AccessDenied"))
                .body("Error.Message", equalTo("User: arn:aws:iam::000000000000:user/" + userName
                        + " is not authorized to perform: s3:PutObject on resource: \"arn:aws:s3:::" + bucket
                        + "/denied.txt\" with an explicit deny in an identity-based policy"));
    }

    @Test
    void presignedPostSucceedsWhenIdentityPolicyAllowsPutObject() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "presigned-post-iam-allow-" + suffix;
        String userName = "presigned-post-allowed-user-" + suffix;

        createBucketAsRoot(bucket);
        String accessKeyId = createUser(userName);
        putUserPolicy(userName, "AllowPutObject", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"s3:PutObject","Resource":"arn:aws:s3:::%1$s/*"}
                ]}""".formatted(bucket));

        given()
                .multiPart("key", "allowed.txt")
                .multiPart("x-amz-credential", presignedCredential(accessKeyId))
                .multiPart("file", "allowed.txt",
                        "uploaded via presigned POST".getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
                .post("/" + bucket)
        .then()
                .statusCode(204);
    }

    @Test
    void presignedPostSettingTagsNeedsPutObjectTagging() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "presigned-post-iam-tags-" + suffix;
        String userName = "presigned-post-tags-user-" + suffix;
        String tagging = "<Tagging><TagSet><Tag><Key>k</Key><Value>v</Value></Tag></TagSet></Tagging>";

        createBucketAsRoot(bucket);
        String accessKeyId = createUser(userName);
        putUserPolicy(userName, "PutObjectOnly", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"s3:PutObject","Resource":"arn:aws:s3:::%1$s/*"}
                ]}""".formatted(bucket));

        given()
                .multiPart("key", "tagged.txt")
                .multiPart("tagging", tagging)
                .multiPart("x-amz-credential", presignedCredential(accessKeyId))
                .multiPart("file", "tagged.txt", "x".getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
                .post("/" + bucket)
        .then()
                .statusCode(403)
                .body("Error.Code", equalTo("AccessDenied"));

        putUserPolicy(userName, "PutObjectOnly", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":["s3:PutObject","s3:PutObjectTagging"],
                   "Resource":"arn:aws:s3:::%1$s/*"}
                ]}""".formatted(bucket));

        given()
                .multiPart("key", "tagged.txt")
                .multiPart("tagging", tagging)
                .multiPart("x-amz-credential", presignedCredential(accessKeyId))
                .multiPart("file", "tagged.txt", "x".getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
                .post("/" + bucket)
        .then()
                .statusCode(204);
    }

    @Test
    void presignedPostIsDeniedWhenIdentityPolicyDeniesPutObjectForItsTags() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "presigned-post-iam-tagkey-" + suffix;
        String userName = "presigned-post-tagkey-user-" + suffix;

        createBucketAsRoot(bucket);
        String accessKeyId = createUser(userName);
        putUserPolicy(userName, "NoBlueTeam", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":["s3:PutObject","s3:PutObjectTagging"],
                   "Resource":"arn:aws:s3:::%1$s/*"},
                  {"Effect":"Deny","Action":"s3:PutObject","Resource":"arn:aws:s3:::%1$s/*",
                   "Condition":{"StringEquals":{"s3:RequestObjectTag/team":"blue"}}}
                ]}""".formatted(bucket));

        given()
                .multiPart("key", "blue.txt")
                .multiPart("tagging",
                        "<Tagging><TagSet><Tag><Key>team</Key><Value>blue</Value></Tag></TagSet></Tagging>")
                .multiPart("x-amz-credential", presignedCredential(accessKeyId))
                .multiPart("file", "blue.txt", "x".getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
                .post("/" + bucket)
        .then()
                .statusCode(403)
                .body("Error.Code", equalTo("AccessDenied"));

        given()
                .multiPart("key", "red.txt")
                .multiPart("tagging",
                        "<Tagging><TagSet><Tag><Key>team</Key><Value>red</Value></Tag></TagSet></Tagging>")
                .multiPart("x-amz-credential", presignedCredential(accessKeyId))
                .multiPart("file", "red.txt", "x".getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
                .post("/" + bucket)
        .then()
                .statusCode(204);
    }

    @Test
    void presignedPostIsAllowedWhenIdentityPolicyAllowsPutObjectOnlyForItsTags() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "presigned-post-iam-tagallow-" + suffix;
        String userName = "presigned-post-tagallow-user-" + suffix;

        createBucketAsRoot(bucket);
        String accessKeyId = createUser(userName);
        putUserPolicy(userName, "BlueTeamOnly", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"s3:PutObject","Resource":"arn:aws:s3:::%1$s/*",
                   "Condition":{"StringEquals":{"s3:RequestObjectTag/team":"blue"}}},
                  {"Effect":"Allow","Action":"s3:PutObjectTagging","Resource":"arn:aws:s3:::%1$s/*"}
                ]}""".formatted(bucket));

        given()
                .multiPart("key", "blue.txt")
                .multiPart("tagging",
                        "<Tagging><TagSet><Tag><Key>team</Key><Value>blue</Value></Tag></TagSet></Tagging>")
                .multiPart("x-amz-credential", presignedCredential(accessKeyId))
                .multiPart("file", "blue.txt", "x".getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
                .post("/" + bucket)
        .then()
                .statusCode(204);

        given()
                .multiPart("key", "red.txt")
                .multiPart("tagging",
                        "<Tagging><TagSet><Tag><Key>team</Key><Value>red</Value></Tag></TagSet></Tagging>")
                .multiPart("x-amz-credential", presignedCredential(accessKeyId))
                .multiPart("file", "red.txt", "x".getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
                .post("/" + bucket)
        .then()
                .statusCode(403)
                .body("Error.Code", equalTo("AccessDenied"));
    }

    @Test
    void presignedPostTagsAreCheckedWithTheAuthTypeOfTheForm() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "presigned-post-iam-authtype-" + suffix;
        String userName = "presigned-post-authtype-user-" + suffix;
        String tagging = "<Tagging><TagSet><Tag><Key>k</Key><Value>v</Value></Tag></TagSet></Tagging>";

        createBucketAsRoot(bucket);
        String accessKeyId = createUser(userName);
        putUserPolicy(userName, "TagsOnlyByPost", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"s3:PutObject","Resource":"arn:aws:s3:::%1$s/*"},
                  {"Effect":"Allow","Action":"s3:PutObjectTagging","Resource":"arn:aws:s3:::%1$s/*",
                   "Condition":{"StringEquals":{"s3:authType":"POST"}}}
                ]}""".formatted(bucket));

        given()
                .multiPart("key", "tagged.txt")
                .multiPart("tagging", tagging)
                .multiPart("x-amz-algorithm", "AWS4-HMAC-SHA256")
                .multiPart("x-amz-credential", presignedCredential(accessKeyId))
                .multiPart("file", "tagged.txt", "x".getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
                .post("/" + bucket)
        .then()
                .statusCode(204);
    }

    /**
     * Regression for the multi-account gap found in review on #3504: {@code AccountContextFilter}
     * runs before the multipart body is parsed, so for a presigned POST it sets the ambient
     * request account to the configured default. An IAM user (and access key) created in a
     * non-default account must still be resolved from the parsed credential rather than looked
     * up in that ambient default account, or its identity policy is silently skipped via the
     * unknown-key bypass instead of being evaluated.
     */
    @Test
    void presignedPostIsDeniedForNonDefaultAccountKeyWhenIdentityPolicyDenies() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "presigned-post-iam-deny-xacct-" + suffix;
        String userName = "presigned-post-denied-xacct-user-" + suffix;

        createBucketAsRoot(bucket);
        String accessKeyId = createUser(userName, NON_DEFAULT_ACCOUNT);
        putUserPolicy(userName, "DenyPutObject", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Deny","Action":"s3:PutObject","Resource":"*"}
                ]}""", NON_DEFAULT_ACCOUNT);

        given()
                .multiPart("key", "denied-xacct.txt")
                .multiPart("x-amz-credential", presignedCredential(accessKeyId))
                .multiPart("file", "denied-xacct.txt",
                        "should not be stored".getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
                .post("/" + bucket)
        .then()
                .statusCode(403)
                .body("Error.Code", equalTo("AccessDenied"));
    }

    /** Allow counterpart of {@link #presignedPostIsDeniedForNonDefaultAccountKeyWhenIdentityPolicyDenies}. */
    @Test
    void presignedPostSucceedsForNonDefaultAccountKeyWhenIdentityPolicyAllows() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "presigned-post-iam-allow-xacct-" + suffix;
        String userName = "presigned-post-allowed-xacct-user-" + suffix;

        createBucketAsRoot(bucket);
        String accessKeyId = createUser(userName, NON_DEFAULT_ACCOUNT);
        putUserPolicy(userName, "AllowPutObject", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"s3:PutObject","Resource":"arn:aws:s3:::%1$s/*"}
                ]}""".formatted(bucket), NON_DEFAULT_ACCOUNT);

        given()
                .multiPart("key", "allowed-xacct.txt")
                .multiPart("x-amz-credential", presignedCredential(accessKeyId))
                .multiPart("file", "allowed-xacct.txt",
                        "uploaded via presigned POST".getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
                .post("/" + bucket)
        .then()
                .statusCode(204);
    }

    /**
     * Regression for {@code IamEnforcementFilter#authorizeAdditionalResource} resolving the
     * bucket policy without the global condition keys ({@code aws:PrincipalAccount} in
     * particular) that {@code filter()} always supplies for the header-signed and presigned-URL
     * paths. A bucket-policy {@code Deny} conditioned on the account key being absent must not
     * fire for a genuine signed principal, whose account this filter always knows. Exercised in
     * this IAM-only profile (rather than {@code S3PresignedPostAuthEnforcementIntegrationTest})
     * so only {@code authorizeAdditionalResource} gates the request: with
     * {@code s3.enforce-auth} on, {@code S3Service#authorizeSignedBucketPolicy} independently
     * re-evaluates the same bucket policy through its own, narrower condition context.
     */
    @Test
    void presignedPostSucceedsWhenBucketPolicyDeniesOnlyForMissingPrincipalAccount() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "presigned-post-null-condition-" + suffix;
        String userName = "presigned-post-null-condition-user-" + suffix;

        createBucketAsRoot(bucket);
        String accessKeyId = createUser(userName);
        putUserPolicy(userName, "AllowPutObject", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"s3:PutObject","Resource":"*"}
                ]}""");
        putBucketPolicy(bucket, """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Deny",
                   "Principal":{"AWS":"arn:aws:iam::000000000000:user/%1$s"},
                   "Action":"s3:PutObject",
                   "Resource":"arn:aws:s3:::%2$s/*",
                   "Condition":{"Null":{"aws:PrincipalAccount":"true"}}}
                ]}""".formatted(userName, bucket));

        given()
                .multiPart("key", "principal-account-present.txt")
                .multiPart("x-amz-credential", presignedCredential(accessKeyId))
                .multiPart("file", "principal-account-present.txt",
                        "uploaded with aws:PrincipalAccount populated".getBytes(StandardCharsets.UTF_8),
                        "text/plain")
        .when()
                .post("/" + bucket)
        .then()
                .statusCode(204);
    }

    /**
     * A browser POST is refused outside the filter that records IAM denials, since its credential is
     * only in the form, so it left no CloudTrail record at all. It is now recorded as PostObject, the
     * name AWS's S3 developer guide gives it among the object-level actions CloudTrail logs, in the
     * Region its credential names: a trail that logs only that Region, not the default one, gets it.
     */
    @Test
    void aDeniedPresignedPostIsRecordedInCloudTrailAsPostObject() throws IOException {
        String region = "eu-west-1";
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "presigned-post-trail-" + suffix;
        String logBucket = "presigned-post-trail-logs-" + suffix;
        String trail = "presigned-post-trail-" + suffix;
        String userName = "presigned-post-trail-user-" + suffix;
        createBucketAsRoot(bucket, region);
        createBucketAsRoot(logBucket, region);
        cloudTrail(region, "CreateTrail", "{\"Name\":\"" + trail + "\",\"S3BucketName\":\"" + logBucket + "\"}");
        cloudTrail(region, "PutEventSelectors", """
                {"TrailName":"%s","EventSelectors":[{"ReadWriteType":"All","IncludeManagementEvents":false,
                 "DataResources":[{"Type":"AWS::S3::Object","Values":["arn:aws:s3:::%s/"]}]}]}"""
                .formatted(trail, bucket));
        cloudTrail(region, "StartLogging", "{\"Name\":\"" + trail + "\"}");
        String accessKeyId = createUser(userName);
        putUserPolicy(userName, "DenyPutObject", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Deny","Action":"s3:PutObject","Resource":"*"}
                ]}""");

        try {
            given()
                    .multiPart("key", "trailed.txt")
                    .multiPart("x-amz-credential", presignedCredential(accessKeyId, region))
                    .multiPart("file", "trailed.txt",
                            "should not be stored".getBytes(StandardCharsets.UTF_8), "text/plain")
            .when()
                    .post("/" + bucket)
            .then()
                    .statusCode(403)
                    .body("Error.Code", equalTo("AccessDenied"));
            trailWriter.flushNow();

            List<JsonNode> records = trailRecords(logBucket, region);
            assertTrue(records.stream().anyMatch(record -> "PostObject".equals(record.path("eventName").asString())
                            && "AccessDenied".equals(record.path("errorCode").asString())
                            && bucket.equals(record.path("requestParameters").path("bucketName").asString())
                            && "trailed.txt".equals(record.path("requestParameters").path("key").asString())),
                    "Expected a PostObject AccessDenied record for " + bucket + "/trailed.txt: " + records);
        } finally {
            cloudTrail(region, "DeleteTrail", "{\"Name\":\"" + trail + "\"}");
        }
    }

    /**
     * The encryption keys come from the form's fields, not the request's headers: the KMS key field names the key by
     * an alias, which the key holds as the ARN of the key it names.
     */
    @ParameterizedTest
    @CsvSource({
            "x-amz-server-side-encryption,Allow,aws:kms",
            "x-amz-server-side-encryption,Deny,aws:kms",
            "x-amz-server-side-encryption-aws-kms-key-id,Allow,aws:kms",
            "x-amz-server-side-encryption-aws-kms-key-id,Deny,aws:kms",
            "x-amz-server-side-encryption,Allow,' aws:kms '",
            "x-amz-server-side-encryption,Deny,' aws:kms '"
    })
    void presignedPostUsesEncryptionConditionsFromForm(String field, String effect, String encryption) {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "presigned-post-encryption-" + suffix;
        String userName = "presigned-post-encryption-user-" + suffix;
        String alias = "alias/approved-" + suffix;
        String keyArn = createKmsKeyNamed(RestAssured.port, auth("test", "kms"), alias);
        String value = field.endsWith("key-id") ? keyArn : "aws:kms";
        boolean isDenied = "Deny".equals(effect);
        createBucketAsRoot(bucket);
        String accessKeyId = createUser(userName);
        if (isDenied) {
            putUserPolicy(userName, "AllowPutObject", """
                    {"Version":"2012-10-17","Statement":[
                      {"Effect":"Allow","Action":"s3:PutObject","Resource":"*"}
                    ]}""");
        }
        putUserPolicy(userName, "EncryptionCondition", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"%s","Action":"s3:PutObject","Resource":"arn:aws:s3:::%s/*",
                   "Condition":{"StringEquals":{"s3:%s":"%s"}}},
                  {"Effect":"Allow","Action":"kms:GenerateDataKey","Resource":"%s"}
                ]}""".formatted(effect, bucket, field, value, keyArn));

        given()
                .header(field, "header-only-value")
                .multiPart("key", "encrypted.txt")
                .multiPart("x-amz-credential", presignedCredential(accessKeyId))
                .multiPart("X-Amz-Server-Side-Encryption", encryption)
                .multiPart("X-Amz-Server-Side-Encryption-Aws-Kms-Key-Id", alias)
                .multiPart("file", "encrypted.txt", "encrypted".getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
                .post("/" + bucket)
        .then()
                .statusCode(isDenied ? 403 : 204);

        given()
                .header("Authorization", auth("test", "s3"))
        .when()
                .get("/" + bucket + "/encrypted.txt")
        .then()
                .statusCode(isDenied ? 404 : 200);
    }

    /**
     * A form's fields are the headers of PutObject, as the S3 POST Object page has it ("Parameters that are passed to
     * PUT through HTTP headers are instead passed as form fields to POST"), so each key the request condition key table
     * reads from one of those headers comes from the field of the same name, not only the encryption keys: a website
     * redirect field gives s3:x-amz-website-redirect-location, trimmed as a header is, and the object keeps the value
     * the key was checked with.
     */
    @ParameterizedTest
    @CsvSource({"Allow,204", "Deny,403"})
    void presignedPostOffersTheKeyOfEachHeaderItsFieldsAre(String effect, int status) {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "presigned-post-redirect-" + suffix;
        String userName = "presigned-post-redirect-user-" + suffix;
        createBucketAsRoot(bucket);
        String accessKeyId = createUser(userName);
        if ("Deny".equals(effect)) {
            putUserPolicy(userName, "AllowPutObject", """
                    {"Version":"2012-10-17","Statement":[
                      {"Effect":"Allow","Action":"s3:PutObject","Resource":"*"}
                    ]}""");
        }
        putUserPolicy(userName, "RedirectCondition", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"%s","Action":"s3:PutObject","Resource":"arn:aws:s3:::%s/*",
                   "Condition":{"StringEquals":{"s3:x-amz-website-redirect-location":"/moved.html"}}}
                ]}""".formatted(effect, bucket));

        given()
                .multiPart("key", "redirected.txt")
                .multiPart("x-amz-credential", presignedCredential(accessKeyId))
                .multiPart("X-Amz-Website-Redirect-Location", "/moved.html ")
                .multiPart("file", "redirected.txt", "redirected".getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
                .post("/" + bucket)
        .then()
                .statusCode(status);

        if (status == 204) {
            given()
                    .header("Authorization", auth("test", "s3"))
            .when()
                    .head("/" + bucket + "/redirected.txt")
            .then()
                    .statusCode(200)
                    .header("x-amz-website-redirect-location", "/moved.html");
        }
    }

    /**
     * A header no field the POST Object page's Form Fields section names stands for gives its key no value from the
     * form: a form sending an If-None-Match field, which a POST does not apply, does not meet a policy allowing only
     * conditional writes.
     */
    @Test
    void presignedPostReadsNoKeyFromAFieldThePageNamesNoFormField() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "presigned-post-unlisted-" + suffix;
        String userName = "presigned-post-unlisted-user-" + suffix;
        createBucketAsRoot(bucket);
        String accessKeyId = createUser(userName);
        putUserPolicy(userName, "ConditionalWritesOnly", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"s3:PutObject","Resource":"arn:aws:s3:::%s/*",
                   "Condition":{"StringEquals":{"s3:if-none-match":"*"}}}
                ]}""".formatted(bucket));

        given()
                .multiPart("key", "unconditional.txt")
                .multiPart("x-amz-credential", presignedCredential(accessKeyId))
                .multiPart("If-None-Match", "*")
                .multiPart("file", "unconditional.txt", "unconditional".getBytes(StandardCharsets.UTF_8),
                        "text/plain")
        .when()
                .post("/" + bucket)
        .then()
                .statusCode(403);
    }

    /**
     * A storage class field, which the POST Object page names, offers s3:x-amz-storage-class and is applied: the object
     * is stored in the class its key was checked with.
     */
    @Test
    void presignedPostStoresTheStorageClassItsKeyWasCheckedWith() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "presigned-post-storage-class-" + suffix;
        String userName = "presigned-post-storage-class-user-" + suffix;
        createBucketAsRoot(bucket);
        String accessKeyId = createUser(userName);
        putUserPolicy(userName, "StorageClassOnly", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"s3:PutObject","Resource":"arn:aws:s3:::%s/*",
                   "Condition":{"StringEquals":{"s3:x-amz-storage-class":"STANDARD_IA"}}}
                ]}""".formatted(bucket));

        given()
                .multiPart("key", "infrequent.txt")
                .multiPart("x-amz-credential", presignedCredential(accessKeyId))
                .multiPart("x-amz-storage-class", "STANDARD_IA")
                .multiPart("file", "infrequent.txt", "infrequent".getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
                .post("/" + bucket)
        .then()
                .statusCode(204);

        given()
                .header("Authorization", auth("test", "s3"))
        .when()
                .head("/" + bucket + "/infrequent.txt")
        .then()
                .statusCode(200)
                .header("x-amz-storage-class", "STANDARD_IA");
    }

    /**
     * A form's KMS key is read where S3 reads it, in the account of the form's credential and the bucket's Region: an
     * alias of the same name naming another key in the Region the form is signed for, or in the default account, does
     * not stand in for it.
     */
    @Test
    void presignedPostReadsItsKmsKeyInTheCredentialsAccountAndTheBucketsRegion() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "presigned-post-key-place-" + suffix;
        String userName = "presigned-post-key-place-user-" + suffix;
        String alias = "alias/post-" + suffix;
        String keyArn = createKmsKeyNamed(RestAssured.port, auth(NON_DEFAULT_ACCOUNT, "kms", "eu-west-1"), alias);
        createKmsKeyNamed(RestAssured.port, auth(NON_DEFAULT_ACCOUNT, "kms"), alias);
        createKmsKeyNamed(RestAssured.port, auth("test", "kms", "eu-west-1"), alias);
        createBucketAsRoot(bucket, "eu-west-1");
        String accessKeyId = createUser(userName, NON_DEFAULT_ACCOUNT);
        putUserPolicy(userName, "AllowTheKey", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"s3:PutObject","Resource":"arn:aws:s3:::%s/*",
                   "Condition":{"StringEquals":{"s3:x-amz-server-side-encryption-aws-kms-key-id":"%s"}}},
                  {"Effect":"Allow","Action":"kms:GenerateDataKey","Resource":"%s"}
                ]}""".formatted(bucket, keyArn, keyArn), NON_DEFAULT_ACCOUNT);

        given()
                .multiPart("key", "placed.txt")
                .multiPart("x-amz-credential", presignedCredential(accessKeyId))
                .multiPart("x-amz-server-side-encryption", "aws:kms")
                .multiPart("x-amz-server-side-encryption-aws-kms-key-id", alias)
                .multiPart("file", "placed.txt", "placed".getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
                .post("/" + bucket)
        .then()
                .statusCode(204);
    }

    /**
     * A form encrypting under a customer managed key asks KMS for it as a PutObject does, as the actions the IAM table
     * gives PostObject: the caller needs {@code kms:GenerateDataKey} on the key, with the object's ARN as the
     * encryption context, so a grant for one object's context does not cover another, and nothing is stored when it
     * is refused.
     */
    @Test
    void presignedPostUnderACustomerManagedKeyNeedsGenerateDataKeyOnIt() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "presigned-post-key-use-" + suffix;
        String userName = "presigned-post-key-use-user-" + suffix;
        String keyArn = createKmsKeyNamed(RestAssured.port, auth("test", "kms"), "alias/post-use-" + suffix);
        createBucketAsRoot(bucket);
        String accessKeyId = createUser(userName);
        putUserPolicy(userName, "AllowOneObjectsKeyUse", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"s3:PutObject","Resource":"arn:aws:s3:::%s/*"},
                  {"Effect":"Allow","Action":"kms:GenerateDataKey","Resource":"%s",
                   "Condition":{"StringEquals":{"kms:EncryptionContext:aws:s3:arn":"arn:aws:s3:::%s/granted.txt"}}}
                ]}""".formatted(bucket, keyArn, bucket));

        postUnderKey(bucket, "granted.txt", accessKeyId, keyArn).statusCode(204);
        postUnderKey(bucket, "other.txt", accessKeyId, keyArn).statusCode(403)
                .body("Error.Code", equalTo("AccessDenied"))
                .body("Error.Message", containsString("kms:GenerateDataKey"));
        given()
                .header("Authorization", auth("test", "s3"))
        .when()
                .get("/" + bucket + "/other.txt")
        .then()
                .statusCode(404);
    }

    /**
     * A form signed by another account than the one whose bucket it writes to asks KMS for the key it names as any
     * form does: the bucket is read where the write reads it, not in the form's account, where no such bucket is.
     */
    @Test
    void presignedPostSignedInAnotherAccountNeedsGenerateDataKeyOnTheKeyItNames() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "presigned-post-other-account-" + suffix;
        String userName = "presigned-post-other-account-user-" + suffix;
        String account = Long.toString(ThreadLocalRandom.current().nextLong(300_000_000_000L, 1_000_000_000_000L));
        String keyArn = createKmsKeyNamed(RestAssured.port, auth("test", "kms"), "alias/post-other-account-" + suffix);
        createBucketAsRoot(bucket);
        String accessKeyId = createUser(userName, account);
        putUserPolicy(userName, "AllowPutObjectOnly", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"s3:PutObject","Resource":"arn:aws:s3:::%s/*"}
                ]}""".formatted(bucket), account);

        postUnderKey(bucket, "keyed.txt", accessKeyId, keyArn).statusCode(403)
                .body("Error.Code", equalTo("AccessDenied"))
                .body("Error.Message", containsString("kms:GenerateDataKey"));
    }

    /**
     * A form choosing an S3 Bucket Key asks KMS with its bucket's ARN as the encryption context, as a PutObject
     * choosing one does, so a grant for the bucket's context covers it and not a form choosing none.
     */
    @Test
    void presignedPostChoosingABucketKeyAsksKmsWithItsBucketsContext() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "presigned-post-bucket-key-" + suffix;
        String userName = "presigned-post-bucket-key-user-" + suffix;
        String keyArn = createKmsKeyNamed(RestAssured.port, auth("test", "kms"), "alias/post-bucket-key-" + suffix);
        createBucketAsRoot(bucket);
        String accessKeyId = createUser(userName);
        putUserPolicy(userName, "AllowTheBucketsKeyUse", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"s3:PutObject","Resource":"arn:aws:s3:::%s/*"},
                  {"Effect":"Allow","Action":"kms:GenerateDataKey","Resource":"%s",
                   "Condition":{"StringEquals":{"kms:EncryptionContext:aws:s3:arn":"arn:aws:s3:::%s"}}}
                ]}""".formatted(bucket, keyArn, bucket));

        postUnderKey(bucket, "keyed.txt", accessKeyId, keyArn, REGION, true).statusCode(204);
        postUnderKey(bucket, "unkeyed.txt", accessKeyId, keyArn, REGION, false).statusCode(403)
                .body("Error.Code", equalTo("AccessDenied"))
                .body("Error.Message", containsString("kms:GenerateDataKey"));
    }

    /**
     * A form whose KMS key use IAM refuses is recorded in CloudTrail as PostObject, in the Region its credential names,
     * as a form whose upload IAM refuses is.
     */
    @Test
    void aPresignedPostRefusedItsKeyIsRecordedInCloudTrailAsPostObject() throws IOException {
        String region = "eu-west-1";
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "presigned-post-key-trail-" + suffix;
        String logBucket = "presigned-post-key-trail-logs-" + suffix;
        String trail = "presigned-post-key-trail-" + suffix;
        String userName = "presigned-post-key-trail-user-" + suffix;
        String keyArn = createKmsKeyNamed(RestAssured.port, auth("test", "kms", region),
                "alias/post-key-trail-" + suffix);
        createBucketAsRoot(bucket, region);
        createBucketAsRoot(logBucket, region);
        cloudTrail(region, "CreateTrail", "{\"Name\":\"" + trail + "\",\"S3BucketName\":\"" + logBucket + "\"}");
        cloudTrail(region, "PutEventSelectors", """
                {"TrailName":"%s","EventSelectors":[{"ReadWriteType":"All","IncludeManagementEvents":false,
                 "DataResources":[{"Type":"AWS::S3::Object","Values":["arn:aws:s3:::%s/"]}]}]}"""
                .formatted(trail, bucket));
        cloudTrail(region, "StartLogging", "{\"Name\":\"" + trail + "\"}");
        String accessKeyId = createUser(userName);
        putUserPolicy(userName, "AllowPutObjectOnly", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"s3:PutObject","Resource":"arn:aws:s3:::%s/*"}
                ]}""".formatted(bucket));

        try {
            postUnderKey(bucket, "keyless.txt", accessKeyId, keyArn, region, false).statusCode(403)
                    .body("Error.Code", equalTo("AccessDenied"))
                    .body("Error.Message", containsString("kms:GenerateDataKey"));
            trailWriter.flushNow();

            List<JsonNode> records = trailRecords(logBucket, region);
            assertTrue(records.stream().anyMatch(record -> "PostObject".equals(record.path("eventName").asString())
                            && "AccessDenied".equals(record.path("errorCode").asString())
                            && bucket.equals(record.path("requestParameters").path("bucketName").asString())
                            && "keyless.txt".equals(record.path("requestParameters").path("key").asString())),
                    "Expected a PostObject AccessDenied record for " + bucket + "/keyless.txt: " + records);
        } finally {
            cloudTrail(region, "DeleteTrail", "{\"Name\":\"" + trail + "\"}");
        }
    }

    private static ValidatableResponse postUnderKey(String bucket, String key, String accessKeyId, String keyArn) {
        return postUnderKey(bucket, key, accessKeyId, keyArn, REGION, null);
    }

    /** A form encrypting under {@code keyArn}, signed for {@code region}, choosing a Bucket Key or not (null: none). */
    private static ValidatableResponse postUnderKey(String bucket, String key, String accessKeyId, String keyArn,
                                                    String region, Boolean bucketKey) {
        RequestSpecification form = given()
                .multiPart("key", key)
                .multiPart("x-amz-credential", presignedCredential(accessKeyId, region))
                .multiPart("x-amz-server-side-encryption", "aws:kms")
                .multiPart("x-amz-server-side-encryption-aws-kms-key-id", keyArn);
        if (bucketKey != null) {
            form = form.multiPart("x-amz-server-side-encryption-bucket-key-enabled", bucketKey.toString());
        }
        return form
                .multiPart("file", key, "under a key".getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
                .post("/" + bucket)
        .then();
    }

    /**
     * A form naming the AWS managed key's alias finds the key AWS keeps under it in every account, though no request of
     * the form's account has read it before: the form's key is read as a request of that account.
     */
    @Test
    void presignedPostNamingTheAwsManagedKeyFindsItInAnAccountThatNeverReadIt() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "presigned-post-managed-key-" + suffix;
        String userName = "presigned-post-managed-key-user-" + suffix;
        String account = Long.toString(ThreadLocalRandom.current().nextLong(300_000_000_000L, 1_000_000_000_000L));
        createBucketAsRoot(bucket);
        String accessKeyId = createUser(userName, account);
        putUserPolicy(userName, "AllowItsManagedKey", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"s3:PutObject","Resource":"arn:aws:s3:::%s/*",
                   "Condition":{"ArnLike":{"s3:x-amz-server-side-encryption-aws-kms-key-id":
                     "arn:aws:kms:%s:%s:key/*"}}}
                ]}""".formatted(bucket, REGION, account), account);

        given()
                .multiPart("key", "managed.txt")
                .multiPart("x-amz-credential", presignedCredential(accessKeyId))
                .multiPart("x-amz-server-side-encryption", "aws:kms")
                .multiPart("x-amz-server-side-encryption-aws-kms-key-id", "alias/aws/s3")
                .multiPart("file", "managed.txt", "managed".getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
                .post("/" + bucket)
        .then()
                .statusCode(204);
    }

    /**
     * A form asking for SSE-KMS and naming no key is encrypted under the AWS managed key of the form credential's
     * account, which S3 asks KMS for as the caller though no request of that account has read KMS before: a user whose
     * policy denies {@code kms:GenerateDataKey} is refused, and one with no KMS permission of its own writes, as that
     * key's policy lets its account's principals have S3 use it.
     */
    @Test
    void presignedPostNamingNoKeyIsCheckedOnTheAwsManagedKeyOfAnAccountThatNeverReadIt() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "presigned-post-default-key-" + suffix;
        String account = Long.toString(ThreadLocalRandom.current().nextLong(300_000_000_000L, 1_000_000_000_000L));
        cleanup.register(() -> EnforcementFixtures.removeBucket(RestAssured.port, auth("test", "s3"), bucket));
        createBucketAsRoot(bucket);
        String deniedName = "presigned-post-default-key-deny-" + suffix;
        cleanup.register(() -> EnforcementFixtures.removeUser(RestAssured.port, auth(account, "iam"), deniedName));
        String denied = createUser(deniedName, account);
        putUserPolicy(deniedName, "DenyGenerateDataKey", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"s3:PutObject","Resource":"arn:aws:s3:::%s/*"},
                  {"Effect":"Deny","Action":"kms:GenerateDataKey","Resource":"*"}
                ]}""".formatted(bucket), account);
        String allowedName = "presigned-post-default-key-user-" + suffix;
        cleanup.register(() -> EnforcementFixtures.removeUser(RestAssured.port, auth(account, "iam"), allowedName));
        String allowed = createUser(allowedName, account);
        putUserPolicy(allowedName, "AllowPutObject", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"s3:PutObject","Resource":"arn:aws:s3:::%s/*"}
                ]}""".formatted(bucket), account);

        postNamingNoKey(bucket, "refused.txt", denied).statusCode(403);
        postNamingNoKey(bucket, "written.txt", allowed).statusCode(204);
        given()
                .header("Authorization", auth("test", "s3"))
        .when()
                .get("/" + bucket + "/refused.txt")
        .then()
                .statusCode(404);
    }

    /** A form signed with {@code accessKeyId} asking for SSE-KMS and naming no key, writing {@code key}. */
    private static ValidatableResponse postNamingNoKey(String bucket, String key, String accessKeyId) {
        return given()
                .multiPart("key", key)
                .multiPart("x-amz-credential", presignedCredential(accessKeyId))
                .multiPart("x-amz-server-side-encryption", "aws:kms")
                .multiPart("file", key, "no key named".getBytes(StandardCharsets.UTF_8), "text/plain")
        .when()
                .post("/" + bucket)
        .then();
    }

    @ParameterizedTest
    @CsvSource({
            ",Allow,StringEquals",
            "AES256,Allow,StringEquals",
            ",Deny,StringNotEquals",
            "AES256,Deny,StringNotEquals"
    })
    void presignedPostRejectsKmsKeyWithoutKmsEncryption(String encryption, String effect, String operator) {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "presigned-post-invalid-kms-" + suffix;
        String userName = "presigned-post-invalid-kms-user-" + suffix;
        createBucketAsRoot(bucket);
        String accessKeyId = createUser(userName);
        if ("Deny".equals(effect)) {
            putUserPolicy(userName, "AllowPutObject", """
                    {"Version":"2012-10-17","Statement":[
                      {"Effect":"Allow","Action":"s3:PutObject","Resource":"*"}
                    ]}""");
        }
        putUserPolicy(userName, "EncryptionCondition", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"%s","Action":"s3:PutObject","Resource":"arn:aws:s3:::%s/*",
                   "Condition":{"%s":{"s3:x-amz-server-side-encryption-aws-kms-key-id":"approved-key"}}}
                ]}""".formatted(effect, bucket, operator));

        RequestSpecification upload = given()
                .header("x-amz-server-side-encryption", "aws:kms")
                .multiPart("key", "invalid.txt")
                .multiPart("x-amz-credential", presignedCredential(accessKeyId))
                .multiPart("X-Amz-Server-Side-Encryption-Aws-Kms-Key-Id", "approved-key")
                .multiPart("file", "invalid.txt", "invalid".getBytes(StandardCharsets.UTF_8), "text/plain");
        if (encryption != null) {
            upload.multiPart("X-Amz-Server-Side-Encryption", encryption);
        }
        upload.when()
                .post("/" + bucket)
        .then()
                .statusCode(400)
                .body("Error.Code", equalTo("InvalidArgument"));

        given()
                .header("Authorization", auth("test", "s3"))
        .when()
                .get("/" + bucket + "/invalid.txt")
        .then()
                .statusCode(404);
    }

    private static void cloudTrail(String region, String operation, String body) {
        given()
                .header("Authorization", auth("test", "cloudtrail", region))
                .header("X-Amz-Target", "CloudTrail_20131101." + operation)
                .contentType("application/x-amz-json-1.1")
                .body(body)
        .when()
                .post("/")
        .then()
                .statusCode(200);
    }

    /**
     * Every record in the log files the trail delivered to {@code logBucket}, read with requests signed for the
     * bucket's {@code region}: S3 redirects a request signed for any other.
     */
    private static List<JsonNode> trailRecords(String logBucket, String region) throws IOException {
        String listing = given()
                .header("Authorization", auth("test", "s3", region))
        .when()
                .get("/" + logBucket + "?list-type=2")
        .then()
                .statusCode(200)
                .extract().asString();
        List<JsonNode> records = new ArrayList<>();
        Matcher key = Pattern.compile("<Key>([^<]+\\.json\\.gz)</Key>").matcher(listing);
        while (key.find()) {
            byte[] compressed = given()
                    .header("Authorization", auth("test", "s3", region))
            .when()
                    .get("/" + logBucket + "/" + key.group(1))
            .then()
                    .statusCode(200)
                    .extract().asByteArray();
            try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
                JacksonConfig.jsonMapper().readTree(in.readAllBytes()).path("Records").forEach(records::add);
            }
        }
        return records;
    }

    private static void putBucketPolicy(String bucket, String policyDocument) {
        given()
                .header("Authorization", auth("test", "s3"))
                .contentType("application/json")
                .body(policyDocument)
        .when()
                .put("/" + bucket + "?policy")
        .then()
                .statusCode(200);
    }

    private static String presignedCredential(String accessKeyId) {
        return presignedCredential(accessKeyId, REGION);
    }

    private static String presignedCredential(String accessKeyId, String region) {
        String amzDate = AMZ_DATE_FMT.format(Instant.now());
        String dateStamp = amzDate.substring(0, 8);
        return accessKeyId + "/" + dateStamp + "/" + region + "/s3/aws4_request";
    }

    private static void createBucketAsRoot(String bucket) {
        given()
                .header("Authorization", auth("test", "s3"))
        .when()
                .put("/" + bucket)
        .then()
                .statusCode(200);
    }

    private static void createBucketAsRoot(String bucket, String region) {
        given()
                .header("Authorization", auth("test", "s3", region))
                .body("<CreateBucketConfiguration><LocationConstraint>" + region
                        + "</LocationConstraint></CreateBucketConfiguration>")
        .when()
                .put("/" + bucket)
        .then()
                .statusCode(200);
    }

    private static String createUser(String userName) {
        return createUser(userName, null);
    }

    /** Creates the user (and its access key) as root in {@code accountId}, or the default account when null. */
    private static String createUser(String userName, String accountId) {
        String authHeader = auth(accountId == null ? "test" : accountId, "iam");
        given()
                .formParam("Action", "CreateUser")
                .formParam("UserName", userName)
                .header("Authorization", authHeader)
        .when()
                .post("/")
        .then()
                .statusCode(200);

        return given()
                .formParam("Action", "CreateAccessKey")
                .formParam("UserName", userName)
                .header("Authorization", authHeader)
        .when()
                .post("/")
        .then()
                .statusCode(200)
                .extract()
                .path("CreateAccessKeyResponse.CreateAccessKeyResult.AccessKey.AccessKeyId");
    }

    private static void putUserPolicy(String userName, String policyName, String policyDocument) {
        putUserPolicy(userName, policyName, policyDocument, null);
    }

    /** Attaches the policy as root in {@code accountId}, or the default account when null. */
    private static void putUserPolicy(String userName, String policyName, String policyDocument, String accountId) {
        given()
                .formParam("Action", "PutUserPolicy")
                .formParam("UserName", userName)
                .formParam("PolicyName", policyName)
                .formParam("PolicyDocument", policyDocument)
                .header("Authorization", auth(accountId == null ? "test" : accountId, "iam"))
        .when()
                .post("/")
        .then()
                .statusCode(200);
    }

    private static String auth(String accessKeyId, String service) {
        return auth(accessKeyId, service, REGION);
    }

    private static String auth(String accessKeyId, String service, String region) {
        String amzDate = AMZ_DATE_FMT.format(Instant.now()).substring(0, 8);
        return "AWS4-HMAC-SHA256 Credential=" + accessKeyId + "/" + amzDate + "/" + region + "/" + service
                + "/aws4_request, SignedHeaders=host, Signature=abc";
    }
}
