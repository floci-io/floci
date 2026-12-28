package io.floci.aws.services.redshift.proxy;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.S3EnforceAuthProfile;
import io.floci.aws.testutil.S3RequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies UNLOAD with a cross-account role chain targeting the cluster account's bucket when
 * {@code floci.services.s3.global-bucket-namespace} is left off (per-account buckets).
 */
@QuarkusTest
@TestProfile(S3EnforceAuthProfile.class)
class RedshiftUnloadPerAccountBucketIntegrationTest {

    private static final String CLUSTER_ACCOUNT = "000000000000";
    private static final String ROLE_ACCOUNT = "000000000972";
    private static final S3RequestSigner CLUSTER_OWNER = S3RequestSigner.signedAs("test", "test");

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    S3Service s3;

    @Inject
    IamService iam;

    @Test
    void unloadWithCrossAccountRoleChainWritesClusterBucketWithoutGlobalNamespace() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "rs-unload-local-" + suffix;
        String firstName = "unload-local-first-" + suffix;
        String lastName = "unload-local-last-" + suffix;
        String lastArn = "arn:aws:iam::" + ROLE_ACCOUNT + ":role/" + lastName;
        String firstArn = EnforcementFixtures.createRole(cleanup, endpoint.getPort(), CLUSTER_ACCOUNT, "/", firstName,
                EnforcementFixtures.trustPolicy("{\"Service\":\"redshift.amazonaws.com\"}"),
                EnforcementFixtures.policyOf(EnforcementFixtures.statement("Allow", "sts:AssumeRole", lastArn)));
        EnforcementFixtures.createRole(cleanup, endpoint.getPort(), ROLE_ACCOUNT, "/", lastName,
                EnforcementFixtures.trustPolicy("{\"AWS\":\"" + firstArn + "\"}"),
                EnforcementFixtures.policyOf(
                        EnforcementFixtures.statement("Allow",
                                List.of("s3:ListBucket", "s3:PutObject", "s3:DeleteObject"), "*")));

        RequestScopes.runAs(CLUSTER_ACCOUNT, () -> {
            s3.createBucket(bucket, "us-east-1");
            cleanup.register(() -> EnforcementFixtures.removeBucket(endpoint.getPort(), CLUSTER_OWNER, bucket));
            s3.putObject(bucket, "out/stale.txt", "stale".getBytes(StandardCharsets.UTF_8), "text/plain", Map.of());
            EnforcementFixtures.putBucketPolicy(endpoint.getPort(), CLUSTER_OWNER, bucket,
                    "Allow", "s3:*", lastArn);

            String chain = firstArn + "," + lastArn;
            CopyStatementParser.S3Unload unload = (CopyStatementParser.S3Unload) CopyStatementParser.parse(
                    "UNLOAD ('SELECT 1') TO 's3://" + bucket + "/out/' IAM_ROLE '" + chain
                            + "' CLEANPATH MANIFEST");
            assertNotNull(unload);
            RedshiftRoleCaller caller = new RedshiftRoleCaller(CLUSTER_ACCOUNT, List.of(firstArn));
            try (S3CopySimulator.UnloadCollector collector = S3CopySimulator.prepareUnload(
                    unload, s3, iam, caller, null)) {
                collector.accept("1\n".getBytes(StandardCharsets.UTF_8));
                collector.complete();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }

            assertFalse(s3.objectExists(bucket, "out/stale.txt"));
            assertTrue(s3.objectExists(bucket, "out/0000_part_00"));
            assertTrue(s3.objectExists(bucket, "out/manifest"));

            S3Object written = s3.getObject(bucket, "out/0000_part_00");
            assertEquals(ROLE_ACCOUNT, written.getUploadingAccountId());
            S3Object manifest = s3.getObject(bucket, "out/manifest");
            assertEquals(ROLE_ACCOUNT, manifest.getUploadingAccountId());
        });
    }
}
