package io.floci.aws.services.s3;

import io.floci.aws.core.common.XmlParser;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.S3IamEnforcementProfile;
import io.floci.aws.testutil.S3RequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectsResponse;
import software.amazon.awssdk.services.s3.model.ObjectLockLegalHoldStatus;
import software.amazon.awssdk.services.s3.model.S3Error;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A request made through an access point is checked on the access point and on the bucket under it, and both must allow
 * it: "For an application or user to be able to access objects through an access point, both the access point and the
 * underlying bucket or Amazon FSx file system must permit the request." The access point's own condition keys and tags
 * are read on it, its policy decides it as a resource policy, and a bucket policy delegates to the access points of its
 * account through {@code s3:DataAccessPointAccount}. Each read goes through the access point's alias, which an SDK
 * sends in place of a bucket name.
 */
@QuarkusTest
@TestProfile(S3IamEnforcementProfile.class)
class S3AccessPointIamEnforcementIntegrationTest {

    static final String ACCOUNT = "111122223333";
    private static final String OTHER_ACCOUNT = "222233334444";
    static final String ALLOW_S3 = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"s3:*","Resource":"*"}]}
            """;
    private static final String ALLOW_ACTIONS = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":[%s],"Resource":"*"}]}
            """;
    private static final String GET_OBJECT_ON = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"s3:GetObject","Resource":[%s]}]}
            """;
    private static final String GET_OBJECT_WHERE = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"s3:GetObject","Resource":"*",
             "Condition":{"StringEquals":{"%s":"%s"}}}]}
            """;
    private static final String BLUE_ACCESS_POINTS = """
            {"Version":"2012-10-17","Statement":[
             {"Effect":"Allow","Action":"s3:GetObject","Resource":"arn:aws:s3:us-east-1:%s:accesspoint/*/object/*",
              "Condition":{"StringEquals":{"%s":"blue"}}},
             {"Effect":"Allow","Action":"s3:GetObject","Resource":"arn:aws:s3:::%s/*"}]}
            """;
    static final String DENY_READS = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Principal":"*","Action":"s3:GetObject",
             "Resource":"%s/object/*"}]}
            """;
    private static final String GRANT_READS = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%s:root"},
             "Action":"s3:GetObject","Resource":"%s/object/*"}]}
            """;
    private static final String GRANT_USER_READS = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"%s"},
             "Action":"s3:GetObject","Resource":"%s/object/*"}]}
            """;
    private static final String GRANT_BLUE_READS = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%s:root"},
             "Action":"s3:GetObject","Resource":"%s/object/*",
             "Condition":{"StringEquals":{"aws:ResourceTag/team":"blue"}}}]}
            """;
    private static final String DENY_DELETES = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Principal":"*","Action":"s3:DeleteObject",
             "Resource":"%s/object/*"}]}
            """;
    static final String DENY_WRITES = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Principal":"*","Action":"s3:PutObject",
             "Resource":"%s/object/*"}]}
            """;
    private static final String DENY_INTERNET_ACCESS_POINTS = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"s3:*","Resource":"*"},
             {"Effect":"Deny","Action":"s3:CreateAccessPoint","Resource":"*",
              "Condition":{"StringEquals":{"s3:AccessPointNetworkOrigin":"Internet"}}}]}
            """;
    private static final String DENY_TAGGING = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Principal":"*","Action":"s3:PutObjectTagging",
             "Resource":"%s/object/*"}]}
            """;
    private static final String DENY_CONFIDENTIAL_READS = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Principal":"*","Action":"s3:GetObject",
             "Resource":"%s/object/*","Condition":{"StringEquals":{"s3:ExistingObjectTag/confidential":"true"}}}]}
            """;
    private static final String COPY_BLUE = """
            {"Version":"2012-10-17","Statement":[
             {"Effect":"Allow","Action":"s3:GetObject","Resource":"*",
              "Condition":{"StringEquals":{"s3:ExistingObjectTag/team":"blue"}}},
             {"Effect":"Allow","Action":["s3:PutObject","s3:GetObjectTagging","s3:PutObjectTagging"],
              "Resource":"*"}]}
            """;
    private static final String DELEGATE_TO_ACCESS_POINTS = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"*"},"Action":"*",
             "Resource":["arn:aws:s3:::%1$s","arn:aws:s3:::%1$s/*"],
             "Condition":{"StringEquals":{"s3:DataAccessPointAccount":"%2$s"}}}]}
            """;
    static final String TAGS = "<Tags><Tag><Key>team</Key><Value>%s</Value></Tag></Tags>";
    private static final String DENY_LISTING = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Principal":"*","Action":"s3:ListBucket",
             "Resource":"%s"}]}
            """;
    private static final String DENY_LEGAL_HOLD_READS = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Principal":"*","Action":"s3:GetObjectLegalHold",
             "Resource":"%s/object/*"}]}
            """;

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aReadThroughAnAccessPointNeedsTheAccessPointAndTheBucketToAllowIt() {
        UserCredentials ownerKeys = user(ACCOUNT, ALLOW_S3);
        try (S3Client owner = client(ownerKeys)) {
            String bucket = bucket(owner, ownerKeys);
            AccessPoint point = accessPoint(ownerKeys, bucket, "");
            String objects = "\"arn:aws:s3:::" + bucket + "/*\"";
            String pointObjects = "\"" + point.arn() + "/object/*\"";
            try (S3Client bucketOnly = client(user(ACCOUNT, GET_OBJECT_ON.formatted(objects)));
                 S3Client pointOnly = client(user(ACCOUNT, GET_OBJECT_ON.formatted(pointObjects)));
                 S3Client both = client(user(ACCOUNT, GET_OBJECT_ON.formatted(objects + "," + pointObjects)))) {
                assertEquals("hello", read(bucketOnly, bucket));
                assertAwsError("AccessDenied", 403, () -> read(bucketOnly, point.alias()));
                assertAwsError("AccessDenied", 403, () -> read(pointOnly, point.alias()));
                assertEquals("hello", read(both, point.alias()));
            }
        }
    }

    /**
     * The access point's keys are on a request made through it and on no other: a policy allowing a read only where
     * one holds the access point's value reads through it and is refused the bucket itself.
     */
    @Test
    void aConditionOnAnAccessPointKeyAllowsOnlyAReadThroughIt() {
        UserCredentials ownerKeys = user(ACCOUNT, ALLOW_S3);
        try (S3Client owner = client(ownerKeys)) {
            String bucket = bucket(owner, ownerKeys);
            AccessPoint point = accessPoint(ownerKeys, bucket, "");
            Map<String, String> keys = Map.of("s3:DataAccessPointArn", point.arn(),
                    "s3:DataAccessPointAccount", ACCOUNT, "s3:AccessPointNetworkOrigin", "Internet");
            for (Map.Entry<String, String> key : keys.entrySet()) {
                try (S3Client caller = client(user(ACCOUNT, GET_OBJECT_WHERE.formatted(key.getKey(),
                        key.getValue())))) {
                    assertEquals("hello", read(caller, point.alias()), key.getKey());
                    assertAwsError("AccessDenied", 403, () -> read(caller, bucket));
                }
            }
            try (S3Client vpcOnly = client(user(ACCOUNT, GET_OBJECT_WHERE.formatted("s3:AccessPointNetworkOrigin",
                    "VPC")))) {
                assertAwsError("AccessDenied", 403, () -> read(vpcOnly, point.alias()));
            }
        }
    }

    @Test
    void anAccessPointPolicyDenyRefusesWhatTheCallersPolicyAllows() {
        UserCredentials ownerKeys = user(ACCOUNT, ALLOW_S3);
        try (S3Client owner = client(ownerKeys)) {
            String bucket = bucket(owner, ownerKeys);
            AccessPoint point = accessPoint(ownerKeys, bucket, "");
            putAccessPointPolicy(ownerKeys, point.name(), DENY_READS.formatted(point.arn()));

            assertAwsError("AccessDenied", 403, () -> read(owner, point.alias()));
            assertEquals("hello", read(owner, bucket));
        }
    }

    /**
     * Another account needs both resource policies: the access point's granting it, and the bucket's allowing the
     * request too, here by delegating to the access points its own account owns. The delegation allows nothing made
     * directly to the bucket.
     */
    @Test
    void anotherAccountReadsThroughAnAccessPointOnlyWhenItsPolicyGrantsItAndTheBucketDelegates() {
        UserCredentials ownerKeys = user(ACCOUNT, ALLOW_S3);
        UserCredentials readerKeys = user(OTHER_ACCOUNT, ALLOW_S3);
        try (S3Client owner = client(ownerKeys); S3Client reader = client(readerKeys)) {
            String bucket = bucket(owner, ownerKeys);
            AccessPoint point = accessPoint(ownerKeys, bucket, "");
            assertAwsError("AccessDenied", 403, () -> read(reader, point.alias()));

            putAccessPointPolicy(ownerKeys, point.name(), GRANT_READS.formatted(OTHER_ACCOUNT, point.arn()));
            assertAwsError("AccessDenied", 403, () -> read(reader, point.alias()));

            owner.putBucketPolicy(request -> request.bucket(bucket)
                    .policy(DELEGATE_TO_ACCESS_POINTS.formatted(bucket, ACCOUNT)));
            assertEquals("hello", read(reader, point.alias()));
            assertAwsError("AccessDenied", 403, () -> read(reader, bucket));
        }
    }

    /**
     * An access point policy keeps the user it names by its unique id, as a bucket policy does: the IAM User Guide says
     * "the principal ID appears in resource-based policies because AWS can no longer map it back to a valid ARN", and
     * the S3 User Guide names "S3 resource-based policies (bucket policies and access point policies)". A user deleted
     * and created again under the same name is not granted what the policy granted the one deleted ("The policy no
     * longer applies, even if you recreate the user"), and {@code GetAccessPointPolicy} shows the deleted one's id.
     */
    @Test
    void aUserCreatedAgainUnderADeletedOnesNameIsNotGrantedWhatTheAccessPointPolicyGrantedIt() {
        UserCredentials ownerKeys = user(ACCOUNT, ALLOW_S3);
        String readerName = "access-points-reader-" + UUID.randomUUID();
        String readerArn = "arn:aws:iam::" + OTHER_ACCOUNT + ":user/" + readerName;
        UserCredentials readerKeys = user(OTHER_ACCOUNT, readerName, ALLOW_S3);
        try (S3Client owner = client(ownerKeys); S3Client reader = client(readerKeys)) {
            String bucket = bucket(owner, ownerKeys);
            AccessPoint point = accessPoint(ownerKeys, bucket, "");
            owner.putBucketPolicy(request -> request.bucket(bucket)
                    .policy(DELEGATE_TO_ACCESS_POINTS.formatted(bucket, ACCOUNT)));
            putAccessPointPolicy(ownerKeys, point.name(), GRANT_USER_READS.formatted(readerArn, point.arn()));
            assertEquals("hello", read(reader, point.alias()));

            EnforcementFixtures.removeUser(endpoint.getPort(), auth(OTHER_ACCOUNT, "iam"), readerName);
            UserCredentials againKeys = user(OTHER_ACCOUNT, readerName, ALLOW_S3);
            try (S3Client again = client(againKeys)) {
                assertAwsError("AccessDenied", 403, () -> read(again, point.alias()));
            }
            String shown = XmlParser.extractFirst(given().filter(signer(ownerKeys))
                    .header("x-amz-account-id", ACCOUNT).when().get("/v20180820/accesspoint/" + point.name()
                            + "/policy").then().statusCode(200).extract().asString(), "Policy", null);
            assertTrue(shown.matches("(?s).*\"Principal\":\\{\"AWS\":\"AIDA[A-Z0-9]+\"}.*"), shown);
        }
    }

    /**
     * "To create an access point to a bucket that's owned by another account, you must first create the access point by
     * specifying the bucket name and account owner ID. Then, the bucket owner must update the bucket policy to
     * authorize requests from the access point": a caller of the access point's account reads through it once the
     * bucket's owner delegates to that account's access points, and not before.
     */
    @Test
    void anAccessPointOverAnotherAccountsBucketReadsOnceTheBucketDelegatesToItsAccount() {
        UserCredentials ownerKeys = user(ACCOUNT, ALLOW_S3);
        UserCredentials pointKeys = user(OTHER_ACCOUNT, ALLOW_S3);
        try (S3Client owner = client(ownerKeys); S3Client reader = client(pointKeys)) {
            String bucket = bucket(owner, ownerKeys);
            AccessPoint point = accessPoint(pointKeys, OTHER_ACCOUNT, bucket,
                    "<BucketAccountId>" + ACCOUNT + "</BucketAccountId>");
            assertAwsError("AccessDenied", 403, () -> read(reader, point.alias()));

            owner.putBucketPolicy(request -> request.bucket(bucket)
                    .policy(DELEGATE_TO_ACCESS_POINTS.formatted(bucket, OTHER_ACCOUNT)));
            assertEquals("hello", read(reader, point.alias()));
        }
    }

    /**
     * HeadObject's {@code x-amz-object-lock-legal-hold} "is only returned if the requester has the
     * s3:GetObjectLegalHold permission", which through an access point its policy decides too: the access point's
     * policy denying it withholds the header through the access point, while the bucket returns it.
     */
    /**
     * A read of a missing key is answered NoSuchKey only to a caller allowed s3:ListBucket, which through an access
     * point is a listing through it: the read is refused through an access point whose policy denies listing, and the
     * bucket itself still answers NoSuchKey.
     */
    @Test
    void aMissingKeyThroughAnAccessPointWhosePolicyDeniesListingIsRefused() {
        UserCredentials ownerKeys = user(ACCOUNT, ALLOW_S3);
        try (S3Client owner = client(ownerKeys)) {
            String bucket = bucket(owner, ownerKeys);
            AccessPoint point = accessPoint(ownerKeys, bucket, "");
            assertAwsError("NoSuchKey", 404, () -> read(owner, point.alias(), "missing.txt"));
            putAccessPointPolicy(ownerKeys, point.name(), DENY_LISTING.formatted(point.arn()));

            assertAwsError("AccessDenied", 403, () -> read(owner, point.alias(), "missing.txt"));
            assertAwsError("NoSuchKey", 404, () -> read(owner, bucket, "missing.txt"));
            assertEquals("hello", read(owner, point.alias()));
        }
    }

    @Test
    void anObjectsLegalHoldIsWithheldThroughAnAccessPointWhosePolicyDeniesIt() {
        UserCredentials ownerKeys = user(ACCOUNT, ALLOW_S3);
        try (S3Client owner = client(ownerKeys)) {
            String bucket = "ap-lock-" + UUID.randomUUID().toString().substring(0, 8);
            cleanup.register(() -> EnforcementFixtures.removeBucket(endpoint.getPort(), signer(ownerKeys), bucket));
            owner.createBucket(request -> request.bucket(bucket).objectLockEnabledForBucket(true));
            owner.putObject(request -> request.bucket(bucket).key("held.txt")
                    .objectLockLegalHoldStatus(ObjectLockLegalHoldStatus.OFF), RequestBody.fromString("held"));
            AccessPoint point = accessPoint(ownerKeys, bucket, "");
            putAccessPointPolicy(ownerKeys, point.name(), DENY_LEGAL_HOLD_READS.formatted(point.arn()));

            assertNull(owner.headObject(request -> request.bucket(point.alias()).key("held.txt"))
                    .objectLockLegalHoldStatus());
            assertEquals(ObjectLockLegalHoldStatus.OFF, owner.headObject(request -> request.bucket(bucket)
                    .key("held.txt")).objectLockLegalHoldStatus());
        }
    }

    /**
     * "The aws:ResourceTag condition key can only be used for S3 actions performed via an access point ARN for general
     * purpose buckets and covers the underlying access point tags only": a caller allowed reads through the access
     * points tagged {@code team=blue} reads through the blue one and is refused the red one over the same bucket.
     */
    @ParameterizedTest
    @ValueSource(strings = {"aws:ResourceTag/team", "s3:AccessPointTag/team"})
    void anAccessPointsTagsAreReadOnARequestThroughIt(String key) {
        UserCredentials ownerKeys = user(ACCOUNT, ALLOW_S3);
        try (S3Client owner = client(ownerKeys)) {
            String bucket = bucket(owner, ownerKeys);
            AccessPoint blue = accessPoint(ownerKeys, bucket, TAGS.formatted("blue"));
            AccessPoint red = accessPoint(ownerKeys, bucket, TAGS.formatted("red"));
            try (S3Client caller = client(user(ACCOUNT, BLUE_ACCESS_POINTS.formatted(ACCOUNT, key, bucket)))) {
                assertEquals("hello", read(caller, blue.alias()));
                assertAwsError("AccessDenied", 403, () -> read(caller, red.alias()));
            }
        }
    }

    /**
     * "To allow tagging during the CreateAccessPoint API operation, you must create a policy that includes both the
     * s3:TagResource and s3:CreateAccessPoint actions."
     */
    @Test
    void creatingAnAccessPointWithTagsNeedsTagResource() {
        UserCredentials ownerKeys = user(ACCOUNT, ALLOW_S3);
        try (S3Client owner = client(ownerKeys)) {
            String bucket = bucket(owner, ownerKeys);
            UserCredentials creator = user(ACCOUNT, ALLOW_ACTIONS.formatted(
                    "\"s3:CreateAccessPoint\",\"s3:DeleteAccessPoint\""));
            UserCredentials tagger = user(ACCOUNT, ALLOW_ACTIONS.formatted(
                    "\"s3:CreateAccessPoint\",\"s3:TagResource\",\"s3:DeleteAccessPoint\""));

            String refused = "ap-" + UUID.randomUUID().toString().substring(0, 8);
            createAccessPoint(creator, ACCOUNT, refused, bucket, TAGS.formatted("blue"))
                    .statusCode(403).body(containsString("AccessDenied"));
            accessPoint(creator, bucket, "");
            accessPoint(tagger, bucket, TAGS.formatted("blue"));
        }
    }

    /**
     * The access point's policy is offered the access point's tags on the resource through it, not the bucket's:
     * another account it grants reads through the access points tagged {@code team=blue} reads through the blue one
     * and is refused the red one over the same bucket.
     */
    @Test
    void anAccessPointPolicyReadsTheAccessPointsTags() {
        UserCredentials ownerKeys = user(ACCOUNT, ALLOW_S3);
        UserCredentials readerKeys = user(OTHER_ACCOUNT, ALLOW_S3);
        try (S3Client owner = client(ownerKeys); S3Client reader = client(readerKeys)) {
            String bucket = bucket(owner, ownerKeys);
            AccessPoint blue = accessPoint(ownerKeys, bucket, TAGS.formatted("blue"));
            AccessPoint red = accessPoint(ownerKeys, bucket, TAGS.formatted("red"));
            putAccessPointPolicy(ownerKeys, blue.name(), GRANT_BLUE_READS.formatted(OTHER_ACCOUNT, blue.arn()));
            putAccessPointPolicy(ownerKeys, red.name(), GRANT_BLUE_READS.formatted(OTHER_ACCOUNT, red.arn()));
            owner.putBucketPolicy(request -> request.bucket(bucket)
                    .policy(DELEGATE_TO_ACCESS_POINTS.formatted(bucket, ACCOUNT)));

            assertEquals("hello", read(reader, blue.alias()));
            assertAwsError("AccessDenied", 403, () -> read(reader, red.alias()));
        }
    }

    /**
     * A batch delete through an access point is checked on each key through it, as a single delete is: the access
     * point's policy denying deletes refuses the key, which the bucket keeps.
     */
    @Test
    void aBatchDeleteThroughAnAccessPointIsRefusedWhatItsPolicyDenies() {
        UserCredentials ownerKeys = user(ACCOUNT, ALLOW_S3);
        try (S3Client owner = client(ownerKeys)) {
            String bucket = bucket(owner, ownerKeys);
            AccessPoint point = accessPoint(ownerKeys, bucket, "");
            putAccessPointPolicy(ownerKeys, point.name(), DENY_DELETES.formatted(point.arn()));

            DeleteObjectsResponse deleted = owner.deleteObjects(request -> request.bucket(point.alias())
                    .delete(delete -> delete.objects(object -> object.key("key.txt"))));
            assertEquals(List.of("AccessDenied"), deleted.errors().stream().map(S3Error::code).toList());
            assertEquals("hello", read(owner, bucket));
        }
    }

    /**
     * A copy reading its source through an access point offers the access point's policy the source's tags, as a read
     * of it does: a deny of reads of confidential objects refuses copying one and lets another be copied.
     */
    @Test
    void aCopyThroughAnAccessPointIsRefusedWhatItsPolicyDeniesForTheSourcesTags() {
        UserCredentials ownerKeys = user(ACCOUNT, ALLOW_S3);
        try (S3Client owner = client(ownerKeys)) {
            String bucket = bucket(owner, ownerKeys);
            owner.putObject(request -> request.bucket(bucket).key("secret.txt").tagging("confidential=true"),
                    RequestBody.fromString("secret"));
            AccessPoint point = accessPoint(ownerKeys, bucket, "");
            putAccessPointPolicy(ownerKeys, point.name(), DENY_CONFIDENTIAL_READS.formatted(point.arn()));

            assertAwsError("AccessDenied", 403, () -> copy(owner, point.alias(), "secret.txt", bucket));
            copy(owner, point.alias(), "key.txt", bucket);
            assertEquals("hello", read(owner, bucket, "copy.txt"));
        }
    }

    /**
     * A copy reading its source through an access point is checked with the source's own tags on both resources: a
     * caller allowed reads of the objects tagged {@code team=blue} copies one through the access point, and is refused
     * an untagged one.
     */
    @Test
    void aCopyThroughAnAccessPointReadsTheSourcesTags() {
        UserCredentials ownerKeys = user(ACCOUNT, ALLOW_S3);
        try (S3Client owner = client(ownerKeys)) {
            String bucket = bucket(owner, ownerKeys);
            owner.putObject(request -> request.bucket(bucket).key("blue.txt").tagging("team=blue"),
                    RequestBody.fromString("blue"));
            AccessPoint point = accessPoint(ownerKeys, bucket, "");
            try (S3Client caller = client(user(ACCOUNT, COPY_BLUE))) {
                copy(caller, point.alias(), "blue.txt", bucket);
                assertEquals("blue", read(owner, bucket, "copy.txt"));
                assertAwsError("AccessDenied", 403, () -> copy(caller, point.alias(), "key.txt", bucket));
            }
        }
    }

    /**
     * Creating an access point is offered the network origin its request gives it, its VpcConfiguration read whole:
     * a policy refusing Internet access points lets one in a VPC be created and refuses one without it.
     */
    @Test
    void anAccessPointsCreationIsOfferedTheNetworkOriginItsRequestGives() {
        UserCredentials ownerKeys = user(ACCOUNT, ALLOW_S3);
        UserCredentials creatorKeys = user(ACCOUNT, DENY_INTERNET_ACCESS_POINTS);
        try (S3Client owner = client(ownerKeys)) {
            String bucket = bucket(owner, ownerKeys);

            accessPoint(creatorKeys, bucket, "<VpcConfiguration><VpcId>vpc-0a1b2c3d</VpcId></VpcConfiguration>");
            createAccessPoint(creatorKeys, ACCOUNT, "ap-" + UUID.randomUUID().toString().substring(0, 8), bucket, "")
                    .statusCode(403).body(containsString("AccessDenied"));
        }
    }

    /**
     * A copy written through an access point is checked on the object through it for the tags it copies from its
     * source, as for the object it writes: the access point's policy denying tagging refuses a copy of a tagged
     * source, while the bucket takes the same copy.
     */
    @Test
    void aCopyThroughAnAccessPointIsRefusedTheTagsItsPolicyDenies() {
        UserCredentials ownerKeys = user(ACCOUNT, ALLOW_S3);
        try (S3Client owner = client(ownerKeys)) {
            String bucket = bucket(owner, ownerKeys);
            owner.putObject(request -> request.bucket(bucket).key("blue.txt").tagging("team=blue"),
                    RequestBody.fromString("blue"));
            AccessPoint point = accessPoint(ownerKeys, bucket, "");
            putAccessPointPolicy(ownerKeys, point.name(), DENY_TAGGING.formatted(point.arn()));

            assertAwsError("AccessDenied", 403, () -> copy(owner, bucket, "blue.txt", point.alias()));
            copy(owner, bucket, "blue.txt", bucket);
            assertEquals("blue", read(owner, bucket, "copy.txt"));
        }
    }

    /**
     * Another account copies through an access point what it reads through it: the bucket's policy delegating to the
     * access points of its account is offered their keys on the copy's source, as on a read.
     */
    @Test
    void anotherAccountCopiesThroughAnAccessPointTheBucketDelegatesTo() {
        UserCredentials ownerKeys = user(ACCOUNT, ALLOW_S3);
        UserCredentials readerKeys = user(OTHER_ACCOUNT, ALLOW_S3);
        try (S3Client owner = client(ownerKeys); S3Client reader = client(readerKeys)) {
            String bucket = bucket(owner, ownerKeys);
            String readerBucket = bucket(reader, readerKeys);
            AccessPoint point = accessPoint(ownerKeys, bucket, "");
            putAccessPointPolicy(ownerKeys, point.name(), GRANT_READS.formatted(OTHER_ACCOUNT, point.arn()));
            owner.putBucketPolicy(request -> request.bucket(bucket)
                    .policy(DELEGATE_TO_ACCESS_POINTS.formatted(bucket, ACCOUNT)));

            copy(reader, point.alias(), "key.txt", readerBucket);
            assertEquals("hello", read(reader, readerBucket, "copy.txt"));
        }
    }

    record AccessPoint(String name, String arn, String alias) {
    }

    AccessPoint accessPoint(UserCredentials keys, String bucket, String tags) {
        return accessPoint(keys, ACCOUNT, bucket, tags);
    }

    private AccessPoint accessPoint(UserCredentials keys, String account, String bucket, String members) {
        String name = "ap-" + UUID.randomUUID().toString().substring(0, 8);
        cleanup.register(() -> given().filter(signer(keys)).header("x-amz-account-id", account)
                .delete("/v20180820/accesspoint/" + name));
        String created = createAccessPoint(keys, account, name, bucket, members).statusCode(200).extract()
                .asString();
        return new AccessPoint(name, XmlParser.extractFirst(created, "AccessPointArn", null),
                XmlParser.extractFirst(created, "Alias", null));
    }

    private ValidatableResponse createAccessPoint(UserCredentials keys, String account, String name, String bucket,
                                                  String members) {
        String body = """
                <CreateAccessPointRequest xmlns="http://awss3control.amazonaws.com/doc/2018-08-20/">
                  <Bucket>%s</Bucket>%s
                </CreateAccessPointRequest>
                """.formatted(bucket, members);
        return given().filter(signer(keys)).header("x-amz-account-id", account).contentType("application/xml")
                .body(body).when().put("/v20180820/accesspoint/" + name).then();
    }

    void putAccessPointPolicy(UserCredentials keys, String name, String policy) {
        String body = """
                <PutAccessPointPolicyRequest xmlns="http://awss3control.amazonaws.com/doc/2018-08-20/">
                  <Policy>%s</Policy>
                </PutAccessPointPolicyRequest>
                """.formatted(policy);
        given().filter(signer(keys)).header("x-amz-account-id", ACCOUNT).contentType("application/xml").body(body)
                .when().put("/v20180820/accesspoint/" + name + "/policy").then().statusCode(200);
    }

    String bucket(S3Client owner, UserCredentials ownerKeys) {
        String bucket = "ap-iam-" + UUID.randomUUID().toString().substring(0, 8);
        cleanup.register(() -> EnforcementFixtures.removeBucket(endpoint.getPort(), signer(ownerKeys), bucket));
        owner.createBucket(request -> request.bucket(bucket));
        owner.putObject(request -> request.bucket(bucket).key("key.txt"), RequestBody.fromString("hello"));
        return bucket;
    }

    private static String read(S3Client client, String bucket) {
        return read(client, bucket, "key.txt");
    }

    private static String read(S3Client client, String bucket, String key) {
        return client.getObjectAsBytes(request -> request.bucket(bucket).key(key)).asUtf8String();
    }

    /** Copies {@code key} of {@code source}, a bucket or an access point's alias, to {@code bucket}'s copy.txt. */
    private static void copy(S3Client client, String source, String key, String bucket) {
        client.copyObject(request -> request.sourceBucket(source).sourceKey(key).destinationBucket(bucket)
                .destinationKey("copy.txt"));
    }

    UserCredentials user(String account, String policy) {
        return user(account, "access-points-" + UUID.randomUUID(), policy);
    }

    private UserCredentials user(String account, String name, String policy) {
        UserCredentials credentials = EnforcementFixtures.createUser(
                cleanup, endpoint.getPort(), auth(account, "iam"), name);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), auth(account, "iam"), name, "s3", policy);
        return credentials;
    }

    private static S3RequestSigner signer(UserCredentials keys) {
        return S3RequestSigner.signedAs(keys.accessKeyId(), keys.secretAccessKey());
    }

    S3Client client(UserCredentials credentials) {
        return S3Client.builder().endpointOverride(endpoint).region(Region.US_EAST_1).forcePathStyle(true)
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(credentials.accessKeyId(), credentials.secretAccessKey())))
                .build();
    }
}
