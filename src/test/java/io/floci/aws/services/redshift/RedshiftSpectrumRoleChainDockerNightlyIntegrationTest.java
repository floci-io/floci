package io.floci.aws.services.redshift;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.glue.GlueService;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.redshift.model.Cluster;
import io.floci.aws.services.redshift.proxy.RedshiftRoleChainFixture;
import io.floci.aws.services.redshift.proxy.RedshiftRoleChainFixture.RoleChain;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.SidecarContainersProfile;
import io.floci.aws.testing.SidecarGlobalBucketNamespaceProfile;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import static io.floci.aws.services.redshift.RedshiftConnections.waitForConnection;
import static io.floci.aws.services.redshift.SpectrumEventsTable.sumAmount;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A query on an external table whose {@code IAM_ROLE} chain ends in one account and whose bucket another account owns:
 * floci-duck reads the bucket as the last role and writes the scratch bucket of the cluster's account, and the bucket's
 * owner taking the role out of its policy stops the next query.
 */
@QuarkusTest
@TestProfile(SidecarGlobalBucketNamespaceProfile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class RedshiftSpectrumRoleChainDockerNightlyIntegrationTest {

    private static final String ROLE_ACCOUNT = "000000000977";
    private static final String BUCKET_ACCOUNT = "000000000978";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    RedshiftService redshiftService;

    @Inject
    S3Service s3Service;

    @Inject
    IamService iamService;

    @Inject
    GlueService glueService;

    @BeforeAll
    static void requireDocker() throws ClassNotFoundException {
        SidecarContainersProfile.requireDocker();
        Class.forName("org.postgresql.Driver");
    }

    @Test
    @Timeout(180)
    void aChainReadsAnotherAccountsBucketUntilItsPolicyIsRemoved() throws Exception {
        String suffix = EnforcementFixtures.uniqueName("chain");
        RoleChain chain = RedshiftRoleChainFixture.createChain(cleanup, endpoint.getPort(), ROLE_ACCOUNT, "spectrum",
                suffix, List.of("s3:GetObject", "s3:ListBucket"));
        String bucket = "spectrum-" + suffix;
        RedshiftRoleChainFixture chains = new RedshiftRoleChainFixture(endpoint.getPort(), cleanup, s3Service, iamService);
        chains.createBucketAs(BUCKET_ACCOUNT, bucket);
        chains.putObjectAs(BUCKET_ACCOUNT, bucket, "events/part-1.csv", "1,10\n2,7\n");
        chains.allowReadAs(BUCKET_ACCOUNT, bucket, chain.lastArn());
        String database = ("spectrum_" + suffix).replace('-', '_');
        cleanup.register(() -> glueService.deleteDatabase(database));
        SpectrumEventsTable.create(glueService, database, bucket);

        String clusterId = "it-" + suffix;
        cleanup.register(() -> redshiftService.deleteCluster(clusterId));
        Cluster cluster = redshiftService.createCluster(clusterId, "dc2.large", "admin", "Secret123",
                null, List.of(), List.of(chain.firstArn()));
        try (Connection connection = waitForConnection(cluster);
             Statement statement = connection.createStatement()) {
            // the first role reads the cluster account's catalog, and the whole chain the other account's data
            statement.execute("CREATE EXTERNAL SCHEMA lake FROM DATA CATALOG DATABASE '" + database
                    + "' IAM_ROLE '" + chain.value() + "' CATALOG_ROLE '" + chain.firstArn() + "'");
            assertEquals(17L, sumAmount(statement));
            assertEquals(17L, sumAmount(statement));

            RequestScopes.runAs(BUCKET_ACCOUNT, () -> s3Service.deleteBucketPolicy(bucket));
            SQLException refused = assertThrows(SQLException.class, () -> sumAmount(statement));
            assertEquals("42501", refused.getSQLState(), refused.getMessage());
        }
    }
}
