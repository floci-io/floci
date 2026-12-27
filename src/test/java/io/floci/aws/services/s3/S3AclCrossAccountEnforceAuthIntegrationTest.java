package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsCanonicalUserId;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.XmlParser;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.S3IamEnforcementProfile;
import io.floci.aws.testutil.S3RequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Under {@code enforce-auth}, where S3 decides a signed request itself beside IAM, an ACL grants another account as a
 * bucket policy naming it does: the S3 user guide's ACL overview says an ACL "defines which AWS accounts or groups are
 * granted access and the type of access". A caller of the account an object's ACL grants READ reads that object and no
 * other, and the version the grant is on and no other; a bucket ACL granting the account READ lets it list the bucket,
 * a bucket policy that says nothing of the read leaves the grant standing, and one denying the read refuses it. A grant
 * to the account delegates to the account's own policies, so a user of it whose policies allow nothing is refused. A
 * bucket ACL granting the account WRITE lets it delete only an object it owns, and write over only one it owns, as it
 * stands when the delete or the write runs; a public WRITE grant lets an anonymous caller write only where no object
 * stands when the write runs. The global bucket namespace lets the other account find the bucket.
 */
@QuarkusTest
@TestProfile(S3IamEnforcementProfile.class)
class S3AclCrossAccountEnforceAuthIntegrationTest {

    private static final S3RequestSigner OWNER = S3RequestSigner.signedAs("test", "test");
    private static final String OWNER_ACCOUNT = "000000000000";
    private static final String OTHER_ACCOUNT = "000000000971";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    S3Service s3;

    @Inject
    RequestContext requestContext;

    @Test
    void anAclGrantingAnotherAccountServesItsCallersAsABucketPolicyNamingItDoes() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "enforce-acl-" + suffix;
        String grantee = "id=\"" + AwsCanonicalUserId.forAccount(OTHER_ACCOUNT) + "\"";
        given().filter(OWNER).when().put("/" + bucket).then().statusCode(200);
        cleanup.register(() -> EnforcementFixtures.removeBucket(endpoint.getPort(), OWNER, bucket));
        given().filter(OWNER).when().delete("/" + bucket + "?publicAccessBlock").then().statusCode(204);
        given().filter(OWNER)
                .body("<OwnershipControls><Rule><ObjectOwnership>ObjectWriter</ObjectOwnership></Rule>"
                        + "</OwnershipControls>")
                .when().put("/" + bucket + "?ownershipControls").then().statusCode(200);
        given().filter(OWNER).body("shared").when().put("/" + bucket + "/shared.txt").then().statusCode(200);
        given().filter(OWNER).body("private").when().put("/" + bucket + "/private.txt").then().statusCode(200);
        given().filter(OWNER).header("x-amz-grant-read", grantee)
                .when().put("/" + bucket + "/shared.txt?acl").then().statusCode(200);
        S3RequestSigner other = otherAccountUser("enforce-acl-" + suffix, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",\
                "Action":["s3:GetObject","s3:GetObjectVersion","s3:ListBucket"],"Resource":"*"}]}""");
        S3RequestSigner unpermitted = otherAccountUser("enforce-acl-none-" + suffix, null);

        given().filter(other).when().get("/" + bucket + "/shared.txt").then().statusCode(200);
        given().filter(unpermitted).when().get("/" + bucket + "/shared.txt").then().statusCode(403);
        given().filter(other).when().get("/" + bucket + "/private.txt").then().statusCode(403);
        given().filter(other).when().get("/" + bucket).then().statusCode(403);

        given().filter(OWNER).header("x-amz-grant-read", grantee)
                .when().put("/" + bucket + "?acl").then().statusCode(200);
        given().filter(other).when().get("/" + bucket).then().statusCode(200);

        given().filter(OWNER).body("<VersioningConfiguration><Status>Enabled</Status></VersioningConfiguration>")
                .when().put("/" + bucket + "?versioning").then().statusCode(200);
        String granted = given().filter(OWNER).header("x-amz-grant-read", grantee).body("granted")
                .when().put("/" + bucket + "/versioned.txt").then().statusCode(200)
                .extract().header("x-amz-version-id");
        given().filter(OWNER).body("current").when().put("/" + bucket + "/versioned.txt").then().statusCode(200);
        given().filter(other).queryParam("versionId", granted).when().get("/" + bucket + "/versioned.txt")
                .then().statusCode(200);
        given().filter(other).when().get("/" + bucket + "/versioned.txt").then().statusCode(403);

        given().filter(OWNER).body(policy("Allow", "s3:PutObject", bucket))
                .when().put("/" + bucket + "?policy").then().statusCode(200);
        given().filter(other).when().get("/" + bucket + "/shared.txt").then().statusCode(200);

        given().filter(OWNER).body(policy("Deny", "s3:GetObject", bucket))
                .when().put("/" + bucket + "?policy").then().statusCode(200);
        given().filter(other).when().get("/" + bucket + "/shared.txt").then().statusCode(403);
    }

    /**
     * A bucket ACL granting another account WRITE lets a user of it, whose own policy allows the deletions, delete an
     * object the account wrote, and not the owner's: the ACL overview allows deletions only to "the bucket and object
     * owners of existing objects". The grant maps to no version deletion, so deleting a version of the account's own
     * object is refused while deleting the object itself leaves a delete marker.
     */
    @Test
    void aWriteGrantLetsAnotherAccountDeleteOnlyTheObjectsItOwns() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "enforce-acl-delete-" + suffix;
        String grantee = "id=\"" + AwsCanonicalUserId.forAccount(OTHER_ACCOUNT) + "\"";
        given().filter(OWNER).when().put("/" + bucket).then().statusCode(200);
        cleanup.register(() -> EnforcementFixtures.removeBucket(endpoint.getPort(), OWNER, bucket));
        given().filter(OWNER)
                .body("<OwnershipControls><Rule><ObjectOwnership>ObjectWriter</ObjectOwnership></Rule>"
                        + "</OwnershipControls>")
                .when().put("/" + bucket + "?ownershipControls").then().statusCode(200);
        given().filter(OWNER).body("owners").when().put("/" + bucket + "/owners.txt").then().statusCode(200);
        given().filter(OWNER).header("x-amz-grant-write", grantee)
                .when().put("/" + bucket + "?acl").then().statusCode(200);
        S3RequestSigner other = otherAccountUser("enforce-acl-delete-" + suffix, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",\
                "Action":["s3:PutObject","s3:DeleteObject","s3:DeleteObjectVersion"],"Resource":"*"}]}""");

        given().filter(other).body("writers").when().put("/" + bucket + "/writers.txt").then().statusCode(200);
        given().filter(other).when().delete("/" + bucket + "/owners.txt").then().statusCode(403);
        given().filter(other).when().delete("/" + bucket + "/writers.txt").then().statusCode(204);
        given().filter(OWNER).when().get("/" + bucket + "/owners.txt").then().statusCode(200);
        given().filter(OWNER).when().get("/" + bucket + "/writers.txt").then().statusCode(404);

        given().filter(OWNER).body("<VersioningConfiguration><Status>Enabled</Status></VersioningConfiguration>")
                .when().put("/" + bucket + "?versioning").then().statusCode(200);
        String version = given().filter(other).body("versioned").when().put("/" + bucket + "/versioned.txt")
                .then().statusCode(200).extract().header("x-amz-version-id");
        given().filter(other).queryParam("versionId", version).when().delete("/" + bucket + "/versioned.txt")
                .then().statusCode(403);
        given().filter(other).when().delete("/" + bucket + "/versioned.txt").then().statusCode(204);
        given().filter(OWNER).queryParam("versionId", version).when().get("/" + bucket + "/versioned.txt")
                .then().statusCode(200);
    }

    /**
     * An object another account writes into the bucket, whose ACL it then sets to name only the bucket owner, is still
     * the writer's to read and to grant: where the object's owner "is also the parent account to which the IAM
     * principal belongs, it can configure object permissions in a user policy", so a user of it needs no grant to
     * itself in the object's ACL.
     */
    @Test
    void anObjectAnotherAccountWritesNamingOnlyOthersInItsAclStaysItsToReadAndGrant() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "enforce-acl-writer-" + suffix;
        String writer = "id=\"" + AwsCanonicalUserId.forAccount(OTHER_ACCOUNT) + "\"";
        String bucketOwner = "id=\"" + AwsCanonicalUserId.forAccount(OWNER_ACCOUNT) + "\"";
        given().filter(OWNER).when().put("/" + bucket).then().statusCode(200);
        cleanup.register(() -> EnforcementFixtures.removeBucket(endpoint.getPort(), OWNER, bucket));
        given().filter(OWNER)
                .body("<OwnershipControls><Rule><ObjectOwnership>ObjectWriter</ObjectOwnership></Rule>"
                        + "</OwnershipControls>")
                .when().put("/" + bucket + "?ownershipControls").then().statusCode(200);
        given().filter(OWNER).header("x-amz-grant-write", writer)
                .when().put("/" + bucket + "?acl").then().statusCode(200);
        S3RequestSigner other = otherAccountUser("enforce-acl-writer-" + suffix, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",\
                "Action":["s3:PutObject","s3:GetObject","s3:GetObjectAcl","s3:PutObjectAcl"],"Resource":"*"}]}""");

        given().filter(other).body("written").when().put("/" + bucket + "/written.txt").then().statusCode(200);
        given().filter(other).header("x-amz-grant-read", bucketOwner)
                .when().put("/" + bucket + "/written.txt?acl").then().statusCode(200);
        given().filter(other).when().get("/" + bucket + "/written.txt").then().statusCode(200);
        given().filter(other).when().get("/" + bucket + "/written.txt?acl").then().statusCode(200);
        given().filter(other).header("x-amz-grant-full-control", bucketOwner)
                .when().put("/" + bucket + "/written.txt?acl").then().statusCode(200);
        given().filter(OWNER).when().get("/" + bucket + "/written.txt").then().statusCode(200);
    }

    /**
     * The grant admits the deletion on the account owning the object, so the delete checks it again under the bucket
     * monitor the writes hold: the owner writing over the object after the check, and before the delete runs, keeps
     * what it wrote, through DeleteObject and a DeleteObjects entry alike. Each request here runs as the other
     * account's API request, the check standing for the one the enforcement filter makes.
     */
    @Test
    void aDeletionTheWriteGrantAdmittedLeavesAnObjectTheOwnerWroteOverSinceTheCheck() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "enforce-acl-race-" + suffix;
        String grantee = "id=\"" + AwsCanonicalUserId.forAccount(OTHER_ACCOUNT) + "\"";
        String delete = S3ObjectActions.forOperation("DeleteObject");
        given().filter(OWNER).when().put("/" + bucket).then().statusCode(200);
        cleanup.register(() -> EnforcementFixtures.removeBucket(endpoint.getPort(), OWNER, bucket));
        given().filter(OWNER)
                .body("<OwnershipControls><Rule><ObjectOwnership>ObjectWriter</ObjectOwnership></Rule>"
                        + "</OwnershipControls>")
                .when().put("/" + bucket + "?ownershipControls").then().statusCode(200);
        given().filter(OWNER).header("x-amz-grant-write", grantee)
                .when().put("/" + bucket + "?acl").then().statusCode(200);
        S3RequestSigner other = otherAccountUser("enforce-acl-race-" + suffix, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",\
                "Action":"s3:PutObject","Resource":"*"}]}""");
        for (String key : List.of("raced.txt", "batch.txt", "kept.txt")) {
            given().filter(other).body("writers").when().put("/" + bucket + "/" + key).then().statusCode(200);
        }

        AwsException refused = assertThrows(AwsException.class, () -> asOtherAccountRequest(() -> {
            grantDecides(bucket, "raced.txt", delete);
            given().filter(OWNER).body("owners").when().put("/" + bucket + "/raced.txt").then().statusCode(200);
            return s3.deleteObject(bucket, "raced.txt");
        }));
        assertEquals("AccessDenied", refused.getErrorCode());
        given().filter(OWNER).when().get("/" + bucket + "/raced.txt").then().statusCode(200).body(equalTo("owners"));

        S3Service.DeleteObjectsResult batch = asOtherAccountRequest(() -> {
            grantDecides(bucket, "batch.txt", delete);
            given().filter(OWNER).body("owners").when().put("/" + bucket + "/batch.txt").then().statusCode(200);
            return s3.deleteObjects(bucket, List.of(new XmlParser.KeyVersion("batch.txt", null)));
        });
        assertEquals(List.of("AccessDenied"), batch.errors().stream().map(S3Service.DeleteError::code).toList());
        given().filter(OWNER).when().get("/" + bucket + "/batch.txt").then().statusCode(200).body(equalTo("owners"));

        asOtherAccountRequest(() -> {
            grantDecides(bucket, "kept.txt", delete);
            return s3.deleteObject(bucket, "kept.txt");
        });
        given().filter(OWNER).when().get("/" + bucket + "/kept.txt").then().statusCode(404);
    }

    /**
     * The grant admits a write on a key that holds no object, or one the account owns, so the store checks it again
     * under the bucket monitor: the owner writing the object after the check, and before the store runs, keeps what it
     * wrote, through PutObject, CopyObject and CompleteMultipartUpload alike, a refused completion leaving its upload
     * and parts for a retry or an abort, while an object of the account's own that nothing wrote over since takes the
     * write. Each request here runs as the other account's API request, the check standing for the one the enforcement
     * filter makes.
     */
    @Test
    void aWriteTheWriteGrantAdmittedLeavesAnObjectTheOwnerWroteSinceTheCheck() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "enforce-acl-overwrite-" + suffix;
        String grantee = "id=\"" + AwsCanonicalUserId.forAccount(OTHER_ACCOUNT) + "\"";
        String put = S3ObjectActions.forOperation("PutObject");
        given().filter(OWNER).when().put("/" + bucket).then().statusCode(200);
        cleanup.register(() -> EnforcementFixtures.removeBucket(endpoint.getPort(), OWNER, bucket));
        given().filter(OWNER)
                .body("<OwnershipControls><Rule><ObjectOwnership>ObjectWriter</ObjectOwnership></Rule>"
                        + "</OwnershipControls>")
                .when().put("/" + bucket + "?ownershipControls").then().statusCode(200);
        given().filter(OWNER).header("x-amz-grant-write", grantee)
                .when().put("/" + bucket + "?acl").then().statusCode(200);
        given().filter(OWNER).body("source").when().put("/" + bucket + "/source.txt").then().statusCode(200);
        S3RequestSigner other = otherAccountUser("enforce-acl-overwrite-" + suffix, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",\
                "Action":"s3:PutObject","Resource":"*"}]}""");
        for (String key : List.of("mine.txt", "kept.txt")) {
            given().filter(other).body("writers").when().put("/" + bucket + "/" + key).then().statusCode(200);
        }

        for (String key : List.of("mine.txt", "fresh.txt")) {
            AwsException refused = asOtherAccountRequest(() -> {
                grantDecides(bucket, key, put);
                given().filter(OWNER).body("owners").when().put("/" + bucket + "/" + key).then().statusCode(200);
                return assertThrows(AwsException.class,
                        () -> s3.putObject(bucket, key, bytes("again"), "text/plain", Map.of()));
            });
            assertEquals("AccessDenied", refused.getErrorCode());
            given().filter(OWNER).when().get("/" + bucket + "/" + key).then().statusCode(200).body(equalTo("owners"));
        }

        AwsException copied = asOtherAccountRequest(() -> {
            grantDecides(bucket, "copied.txt", put);
            given().filter(OWNER).body("owners").when().put("/" + bucket + "/copied.txt").then().statusCode(200);
            return assertThrows(AwsException.class,
                    () -> s3.copyObject(bucket, "source.txt", bucket, "copied.txt"));
        });
        assertEquals("AccessDenied", copied.getErrorCode());
        given().filter(OWNER).when().get("/" + bucket + "/copied.txt").then().statusCode(200).body(equalTo("owners"));

        String uploadId = XmlParser.extractFirst(given().filter(other).when().post("/" + bucket + "/parts.txt?uploads")
                .then().statusCode(200).extract().asString(), "UploadId", null);
        given().filter(other).body("part").when().put("/" + bucket + "/parts.txt?partNumber=1&uploadId=" + uploadId)
                .then().statusCode(200);
        AwsException completed = asOtherAccountRequest(() -> {
            grantDecides(bucket, "parts.txt", put);
            given().filter(OWNER).body("owners").when().put("/" + bucket + "/parts.txt").then().statusCode(200);
            return assertThrows(AwsException.class,
                    () -> s3.completeMultipartUpload(bucket, "parts.txt", uploadId, List.of(1), null, null));
        });
        assertEquals("AccessDenied", completed.getErrorCode());
        given().filter(OWNER).when().get("/" + bucket + "/parts.txt").then().statusCode(200).body(equalTo("owners"));
        given().filter(OWNER).when().get("/" + bucket + "/parts.txt?uploadId=" + uploadId).then().statusCode(200)
                .body(containsString("<PartNumber>1</PartNumber>"));
        given().filter(OWNER).when().delete("/" + bucket + "/parts.txt?uploadId=" + uploadId).then().statusCode(204);

        asOtherAccountRequest(() -> {
            grantDecides(bucket, "kept.txt", put);
            return s3.putObject(bucket, "kept.txt", bytes("again"), "text/plain", Map.of());
        });
        given().filter(OWNER).when().get("/" + bucket + "/kept.txt").then().statusCode(200).body(equalTo("again"));
    }

    /**
     * A public WRITE grant admits an anonymous write on a key that holds no object, so the store checks it again: the
     * owner creating the object after the access check, and before the store runs, keeps what it wrote, while a key
     * still empty takes the write. Each write runs as an API request with no credentials, through S3's own check.
     */
    @Test
    void anAnonymousWriteAPublicGrantAdmittedLeavesAnObjectTheOwnerCreatedSinceTheCheck() throws Exception {
        String bucket = "enforce-acl-public-" + UUID.randomUUID().toString().substring(0, 8);
        String put = S3ObjectActions.forOperation("PutObject");
        given().filter(OWNER).when().put("/" + bucket).then().statusCode(200);
        cleanup.register(() -> EnforcementFixtures.removeBucket(endpoint.getPort(), OWNER, bucket));
        given().filter(OWNER).when().delete("/" + bucket + "?publicAccessBlock").then().statusCode(204);
        given().filter(OWNER)
                .body("<OwnershipControls><Rule><ObjectOwnership>ObjectWriter</ObjectOwnership></Rule>"
                        + "</OwnershipControls>")
                .when().put("/" + bucket + "?ownershipControls").then().statusCode(200);
        given().filter(OWNER).header("x-amz-acl", "public-read-write")
                .when().put("/" + bucket + "?acl").then().statusCode(200);

        AwsException refused = asApiRequestOf(OWNER_ACCOUNT, () -> {
            s3.authorizeObjectWrite(bucket, "open.txt", null, put, S3Service.RequestAuthorization.unsigned(),
                    Map.of());
            given().filter(OWNER).body("owners").when().put("/" + bucket + "/open.txt").then().statusCode(200);
            return assertThrows(AwsException.class,
                    () -> s3.putObject(bucket, "open.txt", bytes("anonymous"), "text/plain", Map.of()));
        });
        assertEquals("AccessDenied", refused.getErrorCode());
        given().filter(OWNER).when().get("/" + bucket + "/open.txt").then().statusCode(200).body(equalTo("owners"));

        asApiRequestOf(OWNER_ACCOUNT, () -> {
            s3.authorizeObjectWrite(bucket, "later.txt", null, put, S3Service.RequestAuthorization.unsigned(),
                    Map.of());
            return s3.putObject(bucket, "later.txt", bytes("anonymous"), "text/plain", Map.of());
        });
        given().filter(OWNER).when().get("/" + bucket + "/later.txt").then().statusCode(200)
                .body(equalTo("anonymous"));
    }

    /**
     * Has the bucket's WRITE grant decide {@code action} on {@code key} for the other account, as the access check does
     * where the bucket policy does not allow it ({@code aclGrantsCaller}).
     */
    private void grantDecides(String bucket, String key, String action) {
        assertTrue(s3.aclGrantsAccount(bucket, key, null, action, OTHER_ACCOUNT));
        s3.ownershipGrantDecided(bucket, key, action, OTHER_ACCOUNT);
    }

    private static byte[] bytes(String body) {
        return body.getBytes(StandardCharsets.UTF_8);
    }

    /** Runs {@code body} as an API request of the other account, in a request scope of its own on its own thread. */
    private <T> T asOtherAccountRequest(Callable<T> body) throws Exception {
        return asApiRequestOf(OTHER_ACCOUNT, body);
    }

    /** Runs {@code body} as an API request in {@code account}, in a request scope of its own on its own thread. */
    private <T> T asApiRequestOf(String account, Callable<T> body) throws Exception {
        ExecutorService thread = Executors.newSingleThreadExecutor();
        try {
            return thread.submit(() -> RequestScopes.callAsChecked(account, "us-east-1", () -> {
                requestContext.setApiRequest(true);
                return body.call();
            })).get();
        } catch (ExecutionException e) {
            throw e.getCause() instanceof Exception cause ? cause : e;
        } finally {
            thread.shutdownNow();
        }
    }

    private static String policy(String effect, String action, String bucket) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"%s",\
                "Principal":{"AWS":"arn:aws:iam::%s:root"},"Action":"%s",\
                "Resource":"arn:aws:s3:::%s/*"}]}""".formatted(effect, OTHER_ACCOUNT, action, bucket);
    }

    /** A user of the other account, with {@code policy} inline where it is not null. */
    private S3RequestSigner otherAccountUser(String name, String policy) {
        UserCredentials keys = EnforcementFixtures.createUser(cleanup, RestAssured.port, auth(OTHER_ACCOUNT, "iam"),
                name);
        if (policy != null) {
            EnforcementFixtures.putUserPolicy(RestAssured.port, auth(OTHER_ACCOUNT, "iam"), name, "read", policy);
        }
        return S3RequestSigner.signedAs(keys.accessKeyId(), keys.secretAccessKey());
    }
}
