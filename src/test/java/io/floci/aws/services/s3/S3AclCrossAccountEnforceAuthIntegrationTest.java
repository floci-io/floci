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
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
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
 * bucket ACL granting the account WRITE lets it delete only an object it owns, as it stands when the delete runs. The
 * global bucket namespace lets the other account find the bucket.
 */
@QuarkusTest
@TestProfile(S3IamEnforcementProfile.class)
class S3AclCrossAccountEnforceAuthIntegrationTest {

    private static final S3RequestSigner OWNER = S3RequestSigner.signedAs("test", "test");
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
     * Has the bucket's WRITE grant decide {@code action} on {@code key} for the other account, as the access check does
     * where the bucket policy does not allow it ({@code aclGrantsCaller}).
     */
    private void grantDecides(String bucket, String key, String action) {
        assertTrue(s3.aclGrantsAccount(bucket, key, null, action, OTHER_ACCOUNT));
        s3.ownerOnlyGrantDecided(bucket, key, action, OTHER_ACCOUNT);
    }

    /** Runs {@code body} as an API request of the other account, in a request scope of its own on its own thread. */
    private <T> T asOtherAccountRequest(Callable<T> body) throws Exception {
        ExecutorService thread = Executors.newSingleThreadExecutor();
        try {
            return thread.submit(() -> RequestScopes.callAsChecked(OTHER_ACCOUNT, "us-east-1", () -> {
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
