package io.floci.aws.services.redshift;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.redshift.model.Cluster;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.S3IamEnforcementProfile;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.xml.XmlPath;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code IAM_ROLE 'SESSION'} from the sign-in to Amazon S3, with access enforced and no role attached to the cluster:
 * a connection made with {@code GetClusterCredentialsWithIAM} and a Data API statement run as an IAM identity load and
 * unload as that identity, and a connection made as a database user cannot.
 */
@QuarkusTest
@TestProfile(S3IamEnforcementProfile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class RedshiftIamRoleSessionDockerNightlyIntegrationTest {

    private static final String ACCOUNT = "000000000000";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    RedshiftService redshift;

    @Inject
    S3Service s3;

    @Inject
    IamService iam;

    @BeforeAll
    static void requireDocker() throws InterruptedException {
        Assumptions.assumeTrue(DockerAvailability.isAvailable(), "Docker is required for this integration test");
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    @Timeout(240)
    void anIamIdentityLoadsAndUnloadsWithItsOwnPermissions() throws Exception {
        String bucket = EnforcementFixtures.uniqueName("rs-session");
        RequestScopes.runAs(ACCOUNT, () -> {
            s3.createBucket(bucket, "us-east-1");
            cleanup.register(() -> RequestScopes.runAs(ACCOUNT, () -> {
                s3.deleteObjectsWithPrefix(bucket, "", key -> { });
                s3.deleteBucket(bucket);
            }));
            s3.putObject(bucket, "in/part1.csv", "1\n2\n".getBytes(StandardCharsets.UTF_8), "text/csv", Map.of());
        });
        String analystRole = role("analyst", List.of("redshift:GetClusterCredentialsWithIAM",
                "redshift-data:*", "s3:ListBucket", "s3:GetObject", "s3:PutObject"));
        EnforcementFixtures.SignedSession analyst = EnforcementFixtures.assumeRoleForSigning(
                endpoint.getPort(), analystRole, "analyst");

        String clusterId = EnforcementFixtures.uniqueName("it-session");
        cleanup.register(() -> redshift.deleteCluster(clusterId));
        Cluster cluster = redshift.createCluster(clusterId, "dc2.large", "admin", "Secret123");
        String copy = "COPY public.loaded FROM 's3://" + bucket + "/in/' IAM_ROLE 'SESSION' CSV";

        try (Connection admin = RedshiftConnections.waitForConnection(cluster);
             Statement statement = admin.createStatement()) {
            statement.execute("CREATE TABLE public.loaded (id INT)");
            statement.execute("GRANT ALL ON public.loaded TO PUBLIC");
            SQLException refused = assertThrows(SQLException.class, () -> statement.execute(copy));
            assertEquals("42501", refused.getSQLState(), refused.getMessage());
            assertTrue(refused.getMessage().contains("IAM-federated identity"), refused.getMessage());
        }

        XmlPath credentials = EnforcementFixtures.query(endpoint.getPort(),
                        EnforcementFixtures.auth(analyst.accessKeyId(), "redshift"), "GetClusterCredentialsWithIAM",
                        "ClusterIdentifier", clusterId, "DurationSeconds", "900")
                .statusCode(200).extract().xmlPath();
        String result = "GetClusterCredentialsWithIAMResponse.GetClusterCredentialsWithIAMResult.";
        try (Connection connection = RedshiftConnections.waitForConnection(cluster,
                     credentials.getString(result + "DbUser"), credentials.getString(result + "DbPassword"));
             Statement statement = connection.createStatement()) {
            statement.execute(copy);
            assertEquals(2, count(statement));
            statement.execute("UNLOAD ('SELECT id FROM public.loaded') TO 's3://" + bucket
                    + "/out/' IAM_ROLE 'SESSION'");
            assertTrue(RequestScopes.callAs(ACCOUNT, () -> s3.objectExists(bucket, "out/0000_part_00")));

            assertEquals("FINISHED", runWithDataApi(analyst, """
                    {"Sql": "%s", "ClusterIdentifier": "%s", "Database": "dev"}""".formatted(copy, clusterId)));
            assertEquals(4, count(statement));

            String dataSession = dataApi(analyst, "ExecuteStatement", """
                    {"Sql": "SELECT 1", "ClusterIdentifier": "%s", "Database": "dev", "SessionKeepAliveSeconds": 120}
                    """.formatted(clusterId)).statusCode(200).extract().path("SessionId");
            EnforcementFixtures.SignedSession renewed = EnforcementFixtures.assumeRoleForSigning(
                    endpoint.getPort(), analystRole, "analyst");
            iam.unregisterSession(ACCOUNT, analyst.accessKeyId());
            Awaitility.await().atMost(Duration.ofSeconds(30)).until(() -> dataApi(renewed, "ListSessions", "{}")
                    .statusCode(200).extract().asString().contains("AVAILABLE"));
            assertEquals("FINISHED", runWithDataApi(renewed, """
                    {"Sql": "%s", "SessionId": "%s"}""".formatted(copy, dataSession)));
            assertEquals(6, count(statement));
        }
    }

    private String role(String name, List<String> actions) {
        return EnforcementFixtures.createRole(cleanup, endpoint.getPort(), ACCOUNT, "/",
                EnforcementFixtures.uniqueName(name),
                EnforcementFixtures.trustPolicy("{\"AWS\":\"" + ACCOUNT + "\"}"),
                EnforcementFixtures.policyOf(EnforcementFixtures.statement("Allow", actions, "*")));
    }

    private static int count(Statement statement) throws SQLException {
        try (ResultSet rows = statement.executeQuery("SELECT count(*) FROM public.loaded")) {
            assertTrue(rows.next());
            return rows.getInt(1);
        }
    }

    private String runWithDataApi(EnforcementFixtures.SignedSession session, String request) {
        String id = dataApi(session, "ExecuteStatement", request).statusCode(200).extract().path("Id");
        return Awaitility.await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofMillis(250)).until(
                () -> dataApi(session, "DescribeStatement", "{\"Id\":\"" + id + "\"}")
                        .statusCode(200).extract().<String>path("Status"),
                status -> List.of("FINISHED", "FAILED", "ABORTED").contains(status));
    }

    private ValidatableResponse dataApi(EnforcementFixtures.SignedSession session, String action, String body) {
        return given().port(endpoint.getPort())
                .header("Authorization", EnforcementFixtures.auth(session.accessKeyId(), "redshift-data"))
                .header("X-Amz-Security-Token", session.sessionToken())
                .header("X-Amz-Target", "RedshiftData." + action)
                .contentType("application/x-amz-json-1.1")
                .body(body).when().post("/").then();
    }
}
