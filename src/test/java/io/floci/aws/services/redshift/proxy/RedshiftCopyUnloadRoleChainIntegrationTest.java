package io.floci.aws.services.redshift.proxy;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.S3IamEnforcementProfile;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.ByteArrayOutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end role chaining and cross-account S3 tests for COPY, UNLOAD, and COPY JOB.
 */
@QuarkusTest
@TestProfile(S3IamEnforcementProfile.class)
class RedshiftCopyUnloadRoleChainIntegrationTest {

    private static final String CLUSTER_ACCOUNT = "000000000000";
    private static final String ROLE_ACCOUNT = "000000000972";
    private static final String BUCKET_ACCOUNT = "000000000973";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    S3Service s3;

    @Inject
    IamService iam;

    private String createRole(String accountId, String name, String trustPolicy, String identityPolicy) {
        EnforcementFixtures.createRole(cleanup, endpoint.getPort(), accountId, "/", name, trustPolicy, identityPolicy);
        return "arn:aws:iam::" + accountId + ":role/" + name;
    }

    private void createBucketAs(String accountId, String bucket) {
        RequestScopes.runAs(accountId, () -> {
            s3.createBucket(bucket, "us-east-1");
            cleanup.register(() -> RequestScopes.runAs(accountId, () -> {
                s3.deleteObjectsWithPrefix(bucket, "", key -> { });
                s3.deleteBucket(bucket);
            }));
        });
    }

    private void putBucketPolicyAs(String accountId, String bucket, String effect, String action, String principal) {
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"" + effect
                + "\",\"Principal\":{\"AWS\":\"" + principal + "\"},\"Action\":\"" + action
                + "\",\"Resource\":[\"arn:aws:s3:::" + bucket + "\",\"arn:aws:s3:::" + bucket + "/*\"]}]}";
        RequestScopes.runAs(accountId, () -> s3.putBucketPolicy(bucket, policy));
    }

    private void putObjectAs(String accountId, String bucket, String key, String content) {
        RequestScopes.runAs(accountId, () ->
                s3.putObject(bucket, key, content.getBytes(StandardCharsets.UTF_8), "text/plain", Map.of()));
    }

    @Test
    void copyReadsTwoAccountAndThreeAccountBucketsThroughRoleChainAndCredentials() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String twoAccountBucket = "rs-copy-2a-" + suffix;
        String threeAccountBucket = "rs-copy-3a-" + suffix;

        String firstName = "copy-first-" + suffix;
        String lastName = "copy-last-" + suffix;
        String lastArn = "arn:aws:iam::" + ROLE_ACCOUNT + ":role/" + lastName;
        String firstArn = createRole(CLUSTER_ACCOUNT, firstName,
                EnforcementFixtures.trustPolicy("{\"Service\":\"redshift.amazonaws.com\"}"),
                EnforcementFixtures.policyOf(EnforcementFixtures.statement("Allow", "sts:AssumeRole", lastArn)));
        createRole(ROLE_ACCOUNT, lastName,
                EnforcementFixtures.trustPolicy("{\"AWS\":\"" + firstArn + "\"}"),
                EnforcementFixtures.policyOf(
                        EnforcementFixtures.statement("Allow", List.of("s3:ListBucket", "s3:GetObject"), "*")));

        createBucketAs(ROLE_ACCOUNT, twoAccountBucket);
        putObjectAs(ROLE_ACCOUNT, twoAccountBucket, "data/part1.csv", "1,alpha\n");
        putObjectAs(ROLE_ACCOUNT, twoAccountBucket, "data/manifest",
                "{\"entries\":[{\"url\":\"s3://" + twoAccountBucket + "/data/part1.csv\",\"mandatory\":true}]}");

        createBucketAs(BUCKET_ACCOUNT, threeAccountBucket);
        putObjectAs(BUCKET_ACCOUNT, threeAccountBucket, "data/part1.csv", "2,beta\n");

        String chain = firstArn + "," + lastArn;

        RequestScopes.runAs(CLUSTER_ACCOUNT, () -> {
            RedshiftRoleCaller caller = new RedshiftRoleCaller(CLUSTER_ACCOUNT, List.of(firstArn));
            CopyStatementParser.S3CopyFrom copyManifest = (CopyStatementParser.S3CopyFrom) CopyStatementParser.parse(
                    "COPY t FROM 's3://" + twoAccountBucket + "/data/manifest' CREDENTIALS 'aws_iam_role="
                            + chain + "' MANIFEST CSV");
            assertNotNull(copyManifest);
            S3CopySimulator.CopyInput input = S3CopySimulator.prepareCopy(copyManifest, s3, iam, caller);
            try {
                assertEquals(List.of("data/part1.csv"), input.keys());
            } finally {
                S3CopySimulator.releaseCopySession(input);
            }

            CopyStatementParser.S3CopyFrom spacedCopy = (CopyStatementParser.S3CopyFrom) CopyStatementParser.parse(
                    "COPY t FROM 's3://" + twoAccountBucket + "/data/' CREDENTIALS 'aws_iam_role="
                            + firstArn + ", " + lastArn + "' CSV");
            assertNotNull(spacedCopy);
            S3CopySimulator.S3TransferException malformed = assertThrows(
                    S3CopySimulator.S3TransferException.class,
                    () -> S3CopySimulator.prepareCopy(spacedCopy, s3, iam, caller));
            assertEquals("42501", malformed.sqlState());

            CopyStatementParser.S3CopyFrom copyThree = (CopyStatementParser.S3CopyFrom) CopyStatementParser.parse(
                    "COPY t FROM 's3://" + threeAccountBucket + "/data/' IAM_ROLE '" + chain + "' CSV");
            assertNotNull(copyThree);
            S3CopySimulator.S3TransferException deniedNoPolicy = assertThrows(
                    S3CopySimulator.S3TransferException.class,
                    () -> S3CopySimulator.prepareCopy(copyThree, s3, iam, caller));
            assertEquals("42501", deniedNoPolicy.sqlState());

            putBucketPolicyAs(BUCKET_ACCOUNT, threeAccountBucket, "Allow", "s3:*", lastArn);
            S3CopySimulator.CopyInput threeInput = S3CopySimulator.prepareCopy(copyThree, s3, iam, caller);
            try {
                assertEquals(List.of("data/part1.csv"), threeInput.keys());
            } finally {
                S3CopySimulator.releaseCopySession(threeInput);
            }

            putBucketPolicyAs(BUCKET_ACCOUNT, threeAccountBucket, "Deny", "s3:GetObject", lastArn);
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

        String firstName = "unload-first-" + suffix;
        String lastName = "unload-last-" + suffix;
        String noDeleteName = "unload-nodel-" + suffix;
        String lastArn = "arn:aws:iam::" + ROLE_ACCOUNT + ":role/" + lastName;
        String noDeleteArn = "arn:aws:iam::" + ROLE_ACCOUNT + ":role/" + noDeleteName;
        String firstArn = createRole(CLUSTER_ACCOUNT, firstName,
                EnforcementFixtures.trustPolicy("{\"Service\":\"redshift.amazonaws.com\"}"),
                EnforcementFixtures.policyOf(
                        EnforcementFixtures.statement("Allow", "sts:AssumeRole", lastArn)
                                + ","
                                + EnforcementFixtures.statement("Allow", "sts:AssumeRole", noDeleteArn)));
        createRole(ROLE_ACCOUNT, lastName,
                EnforcementFixtures.trustPolicy("{\"AWS\":\"" + firstArn + "\"}"),
                EnforcementFixtures.policyOf(
                        EnforcementFixtures.statement("Allow",
                                List.of("s3:ListBucket", "s3:PutObject", "s3:DeleteObject"), "*")));
        createRole(ROLE_ACCOUNT, noDeleteName,
                EnforcementFixtures.trustPolicy("{\"AWS\":\"" + firstArn + "\"}"),
                EnforcementFixtures.policyOf(
                        EnforcementFixtures.statement("Allow", List.of("s3:ListBucket", "s3:PutObject"), "*")));

        createBucketAs(BUCKET_ACCOUNT, bucket);
        putObjectAs(BUCKET_ACCOUNT, bucket, "out/stale.txt", "stale");
        putBucketPolicyAs(BUCKET_ACCOUNT, bucket, "Allow", "s3:*", lastArn);

        String noDeleteChain = firstArn + "," + noDeleteArn;
        String fullChain = firstArn + "," + lastArn;

        RequestScopes.runAs(CLUSTER_ACCOUNT, () -> {
            RedshiftRoleCaller caller = new RedshiftRoleCaller(CLUSTER_ACCOUNT, List.of(firstArn));
            CopyStatementParser.S3Unload deniedUnload = (CopyStatementParser.S3Unload) CopyStatementParser.parse(
                    "UNLOAD ('SELECT 1') TO 's3://" + bucket + "/out/' IAM_ROLE '" + noDeleteChain
                            + "' CLEANPATH");
            assertNotNull(deniedUnload);
            S3CopySimulator.S3TransferException deleteDenied = assertThrows(
                    S3CopySimulator.S3TransferException.class,
                    () -> S3CopySimulator.prepareUnload(deniedUnload, s3, iam, caller, null));
            assertEquals("42501", deleteDenied.sqlState());
            assertTrue(RequestScopes.callAs(BUCKET_ACCOUNT, () -> s3.objectExists(bucket, "out/stale.txt")));

            CopyStatementParser.S3Unload unload = (CopyStatementParser.S3Unload) CopyStatementParser.parse(
                    "UNLOAD ('SELECT 1') TO 's3://" + bucket + "/out/' IAM_ROLE '" + fullChain
                            + "' CLEANPATH MANIFEST");
            assertNotNull(unload);
            try (S3CopySimulator.UnloadCollector collector = S3CopySimulator.prepareUnload(unload, s3, iam,
                    caller, null)) {
                collector.accept("1\n".getBytes(StandardCharsets.UTF_8));
                collector.complete();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }

            assertFalse(RequestScopes.callAs(BUCKET_ACCOUNT, () -> s3.objectExists(bucket, "out/stale.txt")));
            assertTrue(RequestScopes.callAs(BUCKET_ACCOUNT, () -> s3.objectExists(bucket, "out/0000_part_00")));
            assertTrue(RequestScopes.callAs(BUCKET_ACCOUNT, () -> s3.objectExists(bucket, "out/manifest")));

            S3Object written = RequestScopes.callAs(BUCKET_ACCOUNT, () -> s3.getObject(bucket, "out/0000_part_00"));
            assertEquals(ROLE_ACCOUNT, written.getUploadingAccountId());
            S3Object manifest = RequestScopes.callAs(BUCKET_ACCOUNT, () -> s3.getObject(bucket, "out/manifest"));
            assertEquals(ROLE_ACCOUNT, manifest.getUploadingAccountId());
        });
    }

    @Test
    void copyJobLoadsCrossAccountBucketThroughRoleChain() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "rs-job-3a-" + suffix;
        String firstName = "job-first-" + suffix;
        String lastName = "job-last-" + suffix;
        String lastArn = "arn:aws:iam::" + ROLE_ACCOUNT + ":role/" + lastName;
        String firstArn = createRole(CLUSTER_ACCOUNT, firstName,
                EnforcementFixtures.trustPolicy("{\"Service\":\"redshift.amazonaws.com\"}"),
                EnforcementFixtures.policyOf(EnforcementFixtures.statement("Allow", "sts:AssumeRole", lastArn)));
        createRole(ROLE_ACCOUNT, lastName,
                EnforcementFixtures.trustPolicy("{\"AWS\":\"" + firstArn + "\"}"),
                EnforcementFixtures.policyOf(
                        EnforcementFixtures.statement("Allow", List.of("s3:ListBucket", "s3:GetObject"), "*")));

        createBucketAs(BUCKET_ACCOUNT, bucket);
        putBucketPolicyAs(BUCKET_ACCOUNT, bucket, "Allow", "s3:*", lastArn);
        putObjectAs(BUCKET_ACCOUNT, bucket, "in/row1.csv", "10\n");

        String chain = firstArn + "," + lastArn;
        String copyText = "COPY t FROM 's3://" + bucket + "/in/' IAM_ROLE '" + chain + "' CSV";
        ByteArrayOutputStream copied = new ByteArrayOutputStream();

        try (ServerSocket listener = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
                Socket socket = new Socket(InetAddress.getLoopbackAddress(), listener.getLocalPort());
                Socket server = listener.accept()) {
            socket.setSoTimeout(3000);
            socket.setTcpNoDelay(true);
            server.setTcpNoDelay(true);
            CompletableFuture<Void> response = CompletableFuture.runAsync(() -> {
                try {
                    new FakeCopyBackend(server).serveUntilSync(copied, sql -> { }, sql -> {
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
                    });
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
            });
            CopyBackendSession backend = new CopyBackendSession(socket, frame -> { });
            backend.execute("BEGIN");
            long rows = RequestScopes.callAsChecked(CLUSTER_ACCOUNT,
                    () -> CopyJobRunner.load(backend, "chain_job", s3, iam,
                            new RedshiftRoleCaller(CLUSTER_ACCOUNT, List.of(firstArn))));
            backend.execute("COMMIT");
            assertEquals(1L, rows);
            backend.synchronize();
            response.get(5, TimeUnit.SECONDS);
        }

        assertEquals("10\n", copied.toString(StandardCharsets.UTF_8));
    }
}
