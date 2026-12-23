package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsCanonicalUserId;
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

/**
 * Under {@code enforce-auth}, where S3 decides a signed request itself beside IAM, an ACL grants another account as a
 * bucket policy naming it does: the S3 user guide's ACL overview says an ACL "defines which AWS accounts or groups are
 * granted access and the type of access". A caller of the account an object's ACL grants READ reads that object and no
 * other, and the version the grant is on and no other; a bucket ACL granting the account READ lets it list the bucket,
 * a bucket policy that says nothing of the read leaves the grant standing, and one denying the read refuses it. A grant
 * to the account delegates to the account's own policies, so a user of it whose policies allow nothing is refused. The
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
