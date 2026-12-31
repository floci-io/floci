package io.floci.aws.services.redshift.proxy;

import io.floci.aws.core.common.AwsCanonicalUserId;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.S3IamEnforcementProfile;
import io.floci.aws.testutil.S3RequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import static io.floci.aws.services.redshift.proxy.RedshiftRoleChainFixture.CLUSTER_ACCOUNT;
import static io.floci.aws.services.redshift.proxy.RedshiftRoleChainFixture.ROLE_ACCOUNT;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A role chain that ends in another account reads the cluster account's bucket through S3's own signed check: an
 * object ACL or a bucket policy naming the terminal role's account grants the read, a bucket policy denying it wins,
 * and without either it is refused. The global bucket namespace lets the other account find the bucket.
 */
@QuarkusTest
@TestProfile(S3IamEnforcementProfile.class)
class RedshiftRoleChainS3IntegrationTest {

    private static final S3RequestSigner OWNER = S3RequestSigner.signedAs("test", "test");

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    S3Service s3;

    @Inject
    IamService iam;

    @Test
    void aChainEndingInAnotherAccountReadsWhatTheBucketsAclOrPolicyGrants() {
        RedshiftRoleChainFixture chains = new RedshiftRoleChainFixture(endpoint.getPort(), cleanup, s3, iam);
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "redshift-chain-" + suffix;
        RedshiftRoleChainFixture.RoleChain roleChain = chains.createChain("chain", suffix, List.of("s3:GetObject"));

        given().filter(OWNER).when().put("/" + bucket).then().statusCode(200);
        cleanup.register(() -> EnforcementFixtures.removeBucket(endpoint.getPort(), OWNER, bucket));
        given().filter(OWNER)
                .body("<OwnershipControls><Rule><ObjectOwnership>ObjectWriter</ObjectOwnership></Rule>"
                        + "</OwnershipControls>")
                .when().put("/" + bucket + "?ownershipControls").then().statusCode(200);
        given().filter(OWNER).body("shared").when().put("/" + bucket + "/shared.csv").then().statusCode(200);
        given().filter(OWNER).body("private").when().put("/" + bucket + "/private.csv").then().statusCode(200);
        given().filter(OWNER)
                .header("x-amz-grant-read", "id=\"" + AwsCanonicalUserId.forAccount(ROLE_ACCOUNT) + "\"")
                .when().put("/" + bucket + "/shared.csv?acl").then().statusCode(200);

        String chain = roleChain.value();
        RequestScopes.runAs(CLUSTER_ACCOUNT, () -> {
            RedshiftRoleAccess.RoleSession session = RedshiftRoleAccess.resolveRoleSession(chain, iam, CLUSTER_ACCOUNT,
                    List.of(roleChain.firstArn()));
            try {
                read(session, chain, bucket, "shared.csv");
                assertRefused("42501", session, chain, bucket, "private.csv");

                EnforcementFixtures.putBucketPolicy(endpoint.getPort(), OWNER, bucket, "Allow", "s3:GetObject",
                        roleChain.lastArn());
                read(session, chain, bucket, "private.csv");

                EnforcementFixtures.putBucketPolicy(endpoint.getPort(), OWNER, bucket, "Deny", "s3:GetObject",
                        roleChain.lastArn());
                assertRefused("42501", session, chain, bucket, "shared.csv");

                assertRefused("XX000", session, chain, "redshift-chain-missing-" + suffix, "shared.csv");
            } finally {
                RedshiftRoleAccess.releaseRoleSession(session, chain, iam);
            }
        });
    }

    private void read(RedshiftRoleAccess.RoleSession session, String chain, String bucket, String key) {
        RedshiftRoleAccess.authorizeRoleRead(s3, iam, session, chain, bucket, key);
    }

    private void assertRefused(String sqlState, RedshiftRoleAccess.RoleSession session, String chain, String bucket,
                               String key) {
        S3CopySimulator.S3TransferException refused = assertThrows(S3CopySimulator.S3TransferException.class,
                () -> read(session, chain, bucket, key));
        assertEquals(sqlState, refused.sqlState(), refused.getMessage());
    }
}
