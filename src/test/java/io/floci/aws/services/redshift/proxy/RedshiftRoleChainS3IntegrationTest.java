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
import java.util.Map;
import java.util.UUID;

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
    private static final String OWNER_ACCOUNT = "000000000000";
    private static final String OTHER_ACCOUNT = "000000000972";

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
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "redshift-chain-" + suffix;
        String firstName = "chain-first-" + suffix;
        String lastName = "chain-last-" + suffix;
        String firstArn = "arn:aws:iam::" + OWNER_ACCOUNT + ":role/" + firstName;
        String lastArn = "arn:aws:iam::" + OTHER_ACCOUNT + ":role/" + lastName;
        createRole(OWNER_ACCOUNT, firstName, "\"Service\":\"redshift.amazonaws.com\"", "sts:AssumeRole", lastArn);
        createRole(OTHER_ACCOUNT, lastName, "\"AWS\":\"" + firstArn + "\"", "s3:GetObject", "*");

        given().filter(OWNER).when().put("/" + bucket).then().statusCode(200);
        cleanup.register(() -> EnforcementFixtures.removeBucket(endpoint.getPort(), OWNER, bucket));
        given().filter(OWNER)
                .body("<OwnershipControls><Rule><ObjectOwnership>ObjectWriter</ObjectOwnership></Rule>"
                        + "</OwnershipControls>")
                .when().put("/" + bucket + "?ownershipControls").then().statusCode(200);
        given().filter(OWNER).body("shared").when().put("/" + bucket + "/shared.csv").then().statusCode(200);
        given().filter(OWNER).body("private").when().put("/" + bucket + "/private.csv").then().statusCode(200);
        given().filter(OWNER)
                .header("x-amz-grant-read", "id=\"" + AwsCanonicalUserId.forAccount(OTHER_ACCOUNT) + "\"")
                .when().put("/" + bucket + "/shared.csv?acl").then().statusCode(200);

        String chain = firstArn + "," + lastArn;
        RequestScopes.runAs(OWNER_ACCOUNT, () -> {
            RedshiftRoleAccess.RoleSession session = RedshiftRoleAccess.resolveRoleSession(chain, iam, OWNER_ACCOUNT,
                    List.of(firstArn));
            try {
                read(session, chain, bucket, "shared.csv");
                assertRefused("42501", session, chain, bucket, "private.csv");

                putPolicy(bucket, "Allow", lastArn);
                read(session, chain, bucket, "private.csv");

                putPolicy(bucket, "Deny", lastArn);
                assertRefused("42501", session, chain, bucket, "shared.csv");

                assertRefused("XX000", session, chain, "redshift-chain-missing-" + suffix, "shared.csv");
            } finally {
                RedshiftRoleAccess.releaseRoleSession(session, chain, iam);
            }
        });
    }

    private void createRole(String account, String name, String trusted, String action, String resource) {
        RequestScopes.runAs(account, () -> {
            iam.createRole(name, "/", """
                    {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{%s},\
                    "Action":"sts:AssumeRole"}]}""".formatted(trusted), null, 3600, Map.of());
            iam.putRolePolicy(name, "access", """
                    {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"%s","Resource":"%s"}]}"""
                    .formatted(action, resource));
        });
        cleanup.register(() -> RequestScopes.runAs(account, () -> {
            iam.deleteRolePolicy(name, "access");
            iam.deleteRole(name);
        }));
    }

    private void putPolicy(String bucket, String effect, String roleArn) {
        given().filter(OWNER).body("""
                {"Version":"2012-10-17","Statement":[{"Effect":"%s","Principal":{"AWS":"%s"},\
                "Action":"s3:GetObject","Resource":"arn:aws:s3:::%s/*"}]}""".formatted(effect, roleArn, bucket))
                .when().put("/" + bucket + "?policy").then().statusCode(200);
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
