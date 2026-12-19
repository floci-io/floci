package io.floci.aws.services.dms;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.container.RdsBackendConnector;
import io.floci.aws.services.rds.model.DatabaseEngine;
import io.floci.aws.services.rds.model.DbInstance;
import io.floci.aws.services.redshift.RedshiftService;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.services.dms.DmsRedshiftTargetFixture.REGION;
import static io.floci.aws.services.dms.DmsRedshiftTargetFixture.dms;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Full load from an RDS MySQL instance to a Redshift cluster through S3 CSV staging and {@code COPY}, signing in to
 * MySQL over TLS. Needs Docker.
 */
@QuarkusTest
@Tag("docker")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class DmsMySqlToRedshiftDockerNightlyIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String MY_USER = "myadmin";
    private static final String MY_PASSWORD = "MySecret123!";

    @Inject
    RdsService rds;
    @Inject
    RedshiftService redshift;
    @Inject
    S3Service s3;
    @Inject
    IamService iam;

    private final String suffix = UUID.randomUUID().toString().substring(0, 8);
    private final String myId = "dms-my-" + suffix;

    private boolean started;
    private DbInstance source;
    private DmsRedshiftTargetFixture fixture;

    @BeforeEach
    void start() throws Exception {
        Assumptions.assumeTrue(DockerAvailability.isAvailable(), "Docker is required for RDS and Redshift");
        RestAssuredJsonUtils.configureAwsContentTypes();
        if (started) {
            return;
        }
        started = true;

        source = RequestScopes.callAs(ACCOUNT, REGION, () -> {
            rds.createDbInstance(myId, "mysql", "8.0", MY_USER, MY_PASSWORD, "shop", "db.t3.micro", 20, false,
                    null, null, null);
            return rds.ensureInstanceBackend(myId, REGION);
        });
        awaitSourceReady();
        fixture = new DmsRedshiftTargetFixture(redshift, s3, iam, suffix);
        fixture.start(Map.of());
        fixture.createSourceEndpoint(Map.of("EngineName", "mysql", "ServerName", source.getEndpoint().address(),
                "Port", source.getEndpoint().port(), "Username", MY_USER, "Password", MY_PASSWORD));
    }

    @AfterAll
    void stop() {
        if (fixture != null) {
            fixture.stop();
        }
        DmsRedshiftTargetFixture.cleanUp("RDS instance " + myId,
                () -> RequestScopes.runAs(ACCOUNT, REGION, () -> rds.deleteDbInstance(myId, REGION, true)));
    }

    @Test
    void fullLoadCopiesMySqlRowsWithTheirTypesToRedshift() throws Exception {
        executeSource(
                "SET SESSION sql_mode = ''",
                "SET SESSION time_zone = '+07:00'",
                "DROP TABLE IF EXISTS shop.orders",
                "CREATE TABLE shop.orders (id BIGINT UNSIGNED PRIMARY KEY, name VARCHAR(20), token BINARY(2), "
                        + "paid BIT(1), size ENUM('small','medium'), created TIMESTAMP NULL, shipped DATE NOT NULL, "
                        + "price DECIMAL(10,2), qty SMALLINT UNSIGNED, hidden INT INVISIBLE)",
                "INSERT INTO shop.orders (id, name, token, paid, size, created, shipped, price, qty, hidden) VALUES "
                        + "(18446744073709551615, 'big, \"quoted\"', 0x00ff, b'1', 'medium', "
                        + "'2024-01-01 07:00:00', '2024-02-03', 12.50, 65535, 7), "
                        + "(2, '', NULL, b'0', NULL, NULL, '0000-00-00', NULL, 0, 8)");

        String taskArn = fixture.createAndStartTask("dms-task-my-" + suffix, """
                {"rules":[{"rule-type":"selection","rule-id":"1","rule-name":"orders",
                "object-locator":{"schema-name":"shop","table-name":"orders"},"rule-action":"include"}]}""",
                "DROP_AND_CREATE");
        try {
            Response described = fixture.awaitTaskFinished(taskArn);
            assertEquals("stopped", described.path("ReplicationTasks[0].Status"),
                    () -> String.valueOf(described.path("ReplicationTasks[0].LastFailureMessage")));
            assertEquals("Stop Reason FULL_LOAD_ONLY_FINISHED", described.path("ReplicationTasks[0].StopReason"));
            assertEquals(1, (int) described.path("ReplicationTasks[0].ReplicationTaskStats.TablesLoaded"));

            assertEquals(List.of(
                            "2||-|false|-|-|-|-|0",
                            "18446744073709551615|big, \"quoted\"|00ff|true|medium|2024-01-01 00:00:00|2024-02-03"
                                    + "|12.50|65535"),
                    fixture.queryTarget("SELECT id::text || '|' || COALESCE(name, '<null>') || '|' "
                            + "|| COALESCE(token, '-') || '|' || paid || '|' || COALESCE(size, '-') || '|' "
                            + "|| COALESCE(created::text, '-') || '|' "
                            + "|| COALESCE(shipped::text, '-') || '|' || COALESCE(price::text, '-') || '|' || qty "
                            + "FROM shop.orders ORDER BY id"));
            assertEquals(List.of("id", "name", "token", "paid", "size", "created", "shipped", "price", "qty"),
                    fixture.queryTarget("SELECT column_name FROM information_schema.columns "
                            + "WHERE table_schema = 'shop' AND table_name = 'orders' ORDER BY ordinal_position"));

            Response stats = dms("DescribeTableStatistics", "{\"ReplicationTaskArn\":\"" + taskArn + "\"}")
                    .then().statusCode(200).extract().response();
            assertEquals("Table completed", stats.path("TableStatistics[0].TableState"));
            assertEquals(2L, ((Number) stats.path("TableStatistics[0].FullLoadRows")).longValue());
            assertTrue(s3.listObjects(fixture.bucket(), DmsRedshiftTargetFixture.STAGING_FOLDER + "/", null, 100)
                    .isEmpty());
        } finally {
            fixture.deleteTask(taskArn);
        }
    }

    /**
     * Floci reports an instance before its image has initialized the data directory, so a refused connection is
     * tried again until the server answers.
     */
    private void awaitSourceReady() {
        Awaitility.await().atMost(Duration.ofSeconds(120)).pollDelay(Duration.ZERO)
                .pollInterval(Duration.ofSeconds(1))
                .ignoreExceptionsInstanceOf(SQLException.class)
                .until(() -> {
                    try (Connection connection = openSource();
                         Statement statement = connection.createStatement()) {
                        return statement.execute("SELECT 1");
                    }
                });
    }

    private Connection openSource() throws SQLException {
        return RdsBackendConnector.open(DatabaseEngine.MYSQL,
                new EndpointInfo(source.getContainerHost(), source.getContainerPort()), "shop", MY_USER, MY_PASSWORD);
    }

    private void executeSource(String... statements) throws SQLException {
        DmsRedshiftTargetFixture.execute(this::openSource, statements);
    }
}
