package io.floci.aws.services.redshift;

import io.floci.aws.services.glue.GlueService;
import io.floci.aws.services.glue.model.Database;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.redshift.model.Cluster;
import io.floci.aws.services.redshift.spectrum.ExternalStatement;
import io.floci.aws.services.redshift.spectrum.ExternalStatementParser;
import io.floci.aws.services.redshift.spectrum.GlueTableBuilder;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.SidecarContainersProfile;
import io.floci.aws.testing.SidecarServiceSettingsProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import static io.floci.aws.services.redshift.RedshiftConnections.waitForConnection;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Cold load, cached read and reload of a Spectrum external table with {@code s3.enforce-auth} on:
 * the floci-duck transfer runs under the role's signed session, and a bucket policy that denies the
 * role stops the next query with SQLSTATE 42501 even though the table is already cached. The role trusts one database
 * user of the cluster, through the proxy and the Data API alike, and no other.
 */
@QuarkusTest
@TestProfile(SidecarServiceSettingsProfile.class)
class RedshiftSpectrumS3AuthEnforcedIntegrationTest {

    private static final String ROLE_NAME = "SpectrumAuthItRole";
    private static final String ROLE_ARN = "arn:aws:iam::000000000000:role/" + ROLE_NAME;
    /** The Management Guide's policy for named database users, with its principal for one Region. */
    private static final String TRUST_POLICY = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
            "Principal":{"Service":"redshift.us-east-1.amazonaws.com"},"Action":"sts:AssumeRole",
            "Condition":{"StringEquals":{"sts:ExternalId":"arn:aws:redshift:us-east-1:000000000000:dbuser:%s/%s"}}}]}""";

    @Inject
    RedshiftService redshiftService;

    @Inject
    S3Service s3Service;

    @Inject
    IamService iamService;

    @Inject
    GlueService glueService;

    private String clusterId;
    private String bucket;
    private String glueDatabase;

    @BeforeAll
    static void requireDocker() throws ClassNotFoundException {
        SidecarContainersProfile.requireDocker();
        Class.forName("org.postgresql.Driver");
    }

    @AfterEach
    void cleanUp() {
        if (clusterId != null) {
            redshiftService.deleteCluster(clusterId);
        }
        if (bucket != null) {
            s3Service.deleteBucketPolicy(bucket);
            s3Service.deleteObject(bucket, "events/part-1.csv");
            s3Service.deleteBucket(bucket);
        }
        if (glueDatabase != null) {
            glueService.deleteDatabase(glueDatabase);
        }
        iamService.deleteRolePolicy(ROLE_NAME, "AllowS3");
        iamService.deleteRole(ROLE_NAME);
    }

    @Test
    @Timeout(180)
    void coldLoadReloadAndCachedReadUseTheRoleSessionAndHonorABucketPolicyDeny() throws Exception {
        clusterId = "it-auth-" + System.nanoTime();
        iamService.createRole(ROLE_NAME, "/", TRUST_POLICY.formatted(clusterId, "admin"), null, 0, null);
        iamService.putRolePolicy(ROLE_NAME, "AllowS3", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                "Action":["s3:GetObject","s3:ListBucket"],"Resource":"*"}]}""");
        bucket = "spectrum-auth-" + System.nanoTime();
        s3Service.createBucket(bucket, "us-east-1");
        s3Service.putObject(bucket, "events/part-1.csv", "1,10\n2,7\n".getBytes(StandardCharsets.UTF_8),
                "text/csv", null);
        glueDatabase = "spectrum_auth_" + System.nanoTime();
        Database database = new Database();
        database.setName(glueDatabase);
        glueService.createDatabase(database);
        Cluster cluster = redshiftService.createCluster(clusterId, "dc2.large", "admin", "Secret123",
                null, List.of(), List.of(ROLE_ARN));
        try (Connection connection = waitForConnection(cluster);
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE EXTERNAL SCHEMA lake FROM DATA CATALOG DATABASE '" + glueDatabase
                    + "' IAM_ROLE '" + ROLE_ARN + "'");
            String externalDdl = "CREATE EXTERNAL TABLE lake.events (id INTEGER, amount INTEGER) "
                    + "ROW FORMAT DELIMITED FIELDS TERMINATED BY ',' STORED AS TEXTFILE LOCATION 's3://"
                    + bucket + "/events/'";
            ExternalStatement.CreateTable external = (ExternalStatement.CreateTable)
                    new ExternalStatementParser().parse(externalDdl).orElseThrow();
            glueService.createTable(glueDatabase, GlueTableBuilder.toGlueTable(external));

            assertEquals(17L, sumAmount(statement));
            assertEquals(17L, sumAmount(statement));

            s3Service.putObject(bucket, "events/part-1.csv", "1,10\n2,30\n".getBytes(StandardCharsets.UTF_8),
                    "text/csv", null);
            assertEquals(40L, sumAmount(statement));

            RestAssuredJsonUtils.configureAwsContentTypes();
            s3Service.putObject(bucket, "events/part-1.csv", "1,10\n2,50\n".getBytes(StandardCharsets.UTF_8),
                    "text/csv", null);
            String queryId = RestAssuredJsonUtils.awsAction("RedshiftData", "ExecuteStatement", """
                    {"ClusterIdentifier":"%s","DbUser":"admin","Database":"dev",
                     "Sql":"SELECT SUM(amount) AS total FROM lake.events","WaitTimeSeconds":30}
                    """.formatted(clusterId)).then().statusCode(200).extract().path("Id");
            assertEquals("FINISHED", RestAssuredJsonUtils.awsAction("RedshiftData", "DescribeStatement",
                    "{\"Id\":\"" + queryId + "\"}").then().statusCode(200).extract().path("Status"));
            Number total = RestAssuredJsonUtils.awsAction("RedshiftData", "GetStatementResult",
                    "{\"Id\":\"" + queryId + "\"}").then().statusCode(200).extract().path("Records[0][0].longValue");
            assertEquals(60L, total.longValue());

            iamService.updateAssumeRolePolicy(ROLE_NAME, TRUST_POLICY.formatted(clusterId, "analyst"));
            SQLException untrusted = assertThrows(SQLException.class, () -> sumAmount(statement));
            assertEquals("42501", untrusted.getSQLState());
            iamService.updateAssumeRolePolicy(ROLE_NAME, TRUST_POLICY.formatted(clusterId, "admin"));

            s3Service.putBucketPolicy(bucket, """
                    {"Version":"2012-10-17","Statement":[{"Effect":"Deny",
                    "Principal":{"AWS":"%s"},"Action":["s3:GetObject","s3:ListBucket"],
                    "Resource":["arn:aws:s3:::%s","arn:aws:s3:::%s/*"]}]}""".formatted(ROLE_ARN, bucket, bucket));
            SQLException denied = assertThrows(SQLException.class, () -> sumAmount(statement));
            assertEquals("42501", denied.getSQLState());
        }
    }

    private static long sumAmount(Statement statement) throws SQLException {
        try (ResultSet rows = statement.executeQuery("SELECT SUM(amount) FROM lake.events")) {
            assertTrue(rows.next());
            return rows.getLong(1);
        }
    }

}
