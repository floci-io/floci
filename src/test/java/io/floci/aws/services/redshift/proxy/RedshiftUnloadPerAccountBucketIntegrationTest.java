package io.floci.aws.services.redshift.proxy;

import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.s3.S3Service;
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
import java.util.List;
import java.util.UUID;

import static io.floci.aws.services.redshift.proxy.RedshiftRoleChainFixture.CLUSTER_ACCOUNT;

/**
 * Verifies UNLOAD with a cross-account role chain targeting the cluster account's bucket when
 * {@code floci.services.s3.global-bucket-namespace} is left off (per-account buckets).
 */
@QuarkusTest
@TestProfile(S3EnforceAuthProfile.class)
class RedshiftUnloadPerAccountBucketIntegrationTest {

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
    void unloadWithCrossAccountRoleChainWritesClusterBucketWithoutGlobalNamespace() throws Exception {
        RedshiftRoleChainFixture chains = new RedshiftRoleChainFixture(endpoint.getPort(), cleanup, s3, iam);
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "rs-unload-local-" + suffix;
        RedshiftRoleChainFixture.RoleChain chain = chains.createChain("unload-local", suffix,
                List.of("s3:ListBucket", "s3:PutObject", "s3:DeleteObject"));

        chains.createUnloadBucketAs(CLUSTER_ACCOUNT, bucket);

        chains.assertUnloadWritesAsLastRole(CLUSTER_ACCOUNT, CLUSTER_OWNER, bucket, chain);
    }
}
