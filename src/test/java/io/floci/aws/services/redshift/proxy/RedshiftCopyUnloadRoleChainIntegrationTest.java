package io.floci.aws.services.redshift.proxy;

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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static io.floci.aws.services.redshift.proxy.RedshiftRoleChainFixture.CLUSTER_ACCOUNT;
import static io.floci.aws.services.redshift.proxy.RedshiftRoleChainFixture.ROLE_ACCOUNT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end role chaining and cross-account S3 tests for COPY, UNLOAD, and COPY JOB.
 */
@QuarkusTest
@TestProfile(S3IamEnforcementProfile.class)
class RedshiftCopyUnloadRoleChainIntegrationTest {

    private static final String BUCKET_ACCOUNT = "000000000973";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    S3Service s3;

    @Inject
    IamService iam;

    private RedshiftRoleChainFixture chains;

    @BeforeEach
    void setUp() {
        chains = new RedshiftRoleChainFixture(endpoint.getPort(), cleanup, s3, iam);
    }

    private S3RequestSigner bucketOwnerSigner(String name) {
        String iamAuth = EnforcementFixtures.auth(BUCKET_ACCOUNT, "iam");
        EnforcementFixtures.UserCredentials keys = EnforcementFixtures.createUser(
                cleanup, endpoint.getPort(), iamAuth, name);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), iamAuth, name, "s3",
                EnforcementFixtures.policyOf(EnforcementFixtures.statement("Allow", "s3:*", "*")));
        return S3RequestSigner.signedAs(keys.accessKeyId(), keys.secretAccessKey());
    }

    @Test
    void copyReadsTwoAccountAndThreeAccountBucketsThroughRoleChainAndCredentials() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String twoAccountBucket = "rs-copy-2a-" + suffix;
        String threeAccountBucket = "rs-copy-3a-" + suffix;

        RedshiftRoleChainFixture.RoleChain chain = chains.createChain("copy", suffix,
                List.of("s3:ListBucket", "s3:GetObject"));

        chains.createBucketAs(ROLE_ACCOUNT, twoAccountBucket);
        chains.putObjectAs(ROLE_ACCOUNT, twoAccountBucket, "data/part1.csv", "1,alpha\n");
        chains.putObjectAs(ROLE_ACCOUNT, twoAccountBucket, "data/manifest",
                "{\"entries\":[{\"url\":\"s3://" + twoAccountBucket + "/data/part1.csv\",\"mandatory\":true}]}");

        chains.createBucketAs(BUCKET_ACCOUNT, threeAccountBucket);
        chains.putObjectAs(BUCKET_ACCOUNT, threeAccountBucket, "data/part1.csv", "2,beta\n");
        S3RequestSigner bucketOwner = bucketOwnerSigner("bucket-owner-" + suffix);

        RequestScopes.runAs(CLUSTER_ACCOUNT, () -> {
            RedshiftRoleCaller caller = chain.caller();
            CopyStatementParser.S3CopyFrom copyManifest = (CopyStatementParser.S3CopyFrom) CopyStatementParser.parse(
                    "COPY t FROM 's3://" + twoAccountBucket + "/data/manifest' CREDENTIALS 'aws_iam_role="
                            + chain.value() + "' MANIFEST CSV");
            assertNotNull(copyManifest);
            S3CopySimulator.CopyInput input = S3CopySimulator.prepareCopy(copyManifest, s3, iam, caller);
            try {
                assertEquals(List.of("data/part1.csv"), input.keys());
            } finally {
                S3CopySimulator.releaseCopySession(input);
            }

            CopyStatementParser.S3CopyFrom spacedCopy = (CopyStatementParser.S3CopyFrom) CopyStatementParser.parse(
                    "COPY t FROM 's3://" + twoAccountBucket + "/data/' CREDENTIALS 'aws_iam_role="
                            + chain.firstArn() + ", " + chain.lastArn() + "' CSV");
            assertNotNull(spacedCopy);
            S3CopySimulator.S3TransferException malformed = assertThrows(
                    S3CopySimulator.S3TransferException.class,
                    () -> S3CopySimulator.prepareCopy(spacedCopy, s3, iam, caller));
            assertEquals("42501", malformed.sqlState());

            CopyStatementParser.S3CopyFrom copyThree = (CopyStatementParser.S3CopyFrom) CopyStatementParser.parse(
                    "COPY t FROM 's3://" + threeAccountBucket + "/data/' IAM_ROLE '" + chain.value() + "' CSV");
            assertNotNull(copyThree);
            S3CopySimulator.S3TransferException deniedNoPolicy = assertThrows(
                    S3CopySimulator.S3TransferException.class,
                    () -> S3CopySimulator.prepareCopy(copyThree, s3, iam, caller));
            assertEquals("42501", deniedNoPolicy.sqlState());

            EnforcementFixtures.putBucketPolicy(endpoint.getPort(), bucketOwner, threeAccountBucket,
                    "Allow", "s3:*", chain.lastArn());
            S3CopySimulator.CopyInput threeInput = S3CopySimulator.prepareCopy(copyThree, s3, iam, caller);
            try {
                assertEquals(List.of("data/part1.csv"), threeInput.keys());
            } finally {
                S3CopySimulator.releaseCopySession(threeInput);
            }

            EnforcementFixtures.putBucketPolicy(endpoint.getPort(), bucketOwner, threeAccountBucket,
                    "Deny", "s3:GetObject", chain.lastArn());
            S3CopySimulator.S3TransferException deniedExplicit = assertThrows(
                    S3CopySimulator.S3TransferException.class,
                    () -> S3CopySimulator.prepareCopy(copyThree, s3, iam, caller));
            assertEquals("42501", deniedExplicit.sqlState());
        });
    }

    @Test
    void unloadCleanpathAndWritesUseTerminalRoleAccountAcrossAccounts() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "rs-unload-3a-" + suffix;
        RedshiftRoleChainFixture.RoleChain noDeleteChain = chains.createChain("unload-nodel", suffix,
                List.of("s3:ListBucket", "s3:PutObject"));
        RedshiftRoleChainFixture.RoleChain fullChain = chains.createChain("unload", suffix,
                List.of("s3:ListBucket", "s3:PutObject", "s3:DeleteObject"));

        chains.createUnloadBucketAs(BUCKET_ACCOUNT, bucket);
        S3RequestSigner bucketOwner = bucketOwnerSigner("bucket-owner-" + suffix);

        EnforcementFixtures.putBucketPolicy(endpoint.getPort(), bucketOwner, bucket,
                "Allow", "s3:*", noDeleteChain.lastArn());
        S3CopySimulator.S3TransferException deleteDenied = RequestScopes.callAs(CLUSTER_ACCOUNT, () ->
                assertThrows(S3CopySimulator.S3TransferException.class,
                        () -> chains.prepareUnload(bucket, noDeleteChain)));
        assertEquals("42501", deleteDenied.sqlState());
        assertTrue(chains.staleObjectExists(BUCKET_ACCOUNT, bucket));

        chains.assertUnloadWritesAsLastRole(BUCKET_ACCOUNT, bucketOwner, bucket, fullChain);
    }

    @Test
    void copyJobLoadsCrossAccountBucketThroughRoleChain() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "rs-job-3a-" + suffix;
        RedshiftRoleChainFixture.RoleChain chain = chains.createChain("job", suffix,
                List.of("s3:ListBucket", "s3:GetObject"));

        chains.createBucketAs(BUCKET_ACCOUNT, bucket);
        S3RequestSigner bucketOwner = bucketOwnerSigner("bucket-owner-" + suffix);
        EnforcementFixtures.putBucketPolicy(endpoint.getPort(), bucketOwner, bucket,
                "Allow", "s3:*", chain.lastArn());
        chains.putObjectAs(BUCKET_ACCOUNT, bucket, "in/row1.csv", "10\n");

        String copyText = "COPY t FROM 's3://" + bucket + "/in/' IAM_ROLE '" + chain.value() + "' CSV";
        ByteArrayOutputStream copied = new ByteArrayOutputStream();

        CopyJobRunnerTest.withBackend(copied, new ArrayList<>(), sql -> {
            if (sql.contains("copy_job_for_run")) {
                return List.of(List.of("1", copyText, bucket, "in/", "0", "job_owner"));
            }
            if (sql.equals("SELECT current_user")) {
                return List.of(List.of("admin"));
            }
            if (sql.contains("reserve_copy_job_file")) {
                return List.of(List.of("t"));
            }
            return List.of();
        }, backend -> {
            backend.execute("BEGIN");
            long rows = RequestScopes.callAsChecked(CLUSTER_ACCOUNT,
                    () -> CopyJobRunner.load(backend, "chain_job", s3, iam, chain.caller()));
            backend.execute("COMMIT");
            assertEquals(1L, rows);
        });

        assertEquals("10\n", copied.toString(StandardCharsets.UTF_8));
    }
}
