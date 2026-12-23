package io.floci.aws.services.rds.telemetry;

import io.floci.aws.core.common.jdbc.JdbcConnections;
import io.floci.aws.services.dsql.ExternalPostgresServer;
import io.floci.aws.services.dsql.ExternalPostgresServer.DockerUnavailableException;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.RdsService.PostgresTelemetryTarget;
import io.floci.aws.services.rds.container.RdsContainerHandle;
import io.floci.aws.services.rds.container.RdsContainerHandle.PostgresSuperuser;
import io.floci.aws.services.rds.container.RdsContainerManager;
import io.floci.aws.services.rds.telemetry.PostgresLoadSample.Plan;
import io.floci.aws.services.rds.telemetry.PostgresLoadSample.Session;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.opentest4j.TestAbortedException;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.DBInstance;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static io.floci.aws.testing.RdsRequests.assumeDocker;
import static io.floci.aws.testing.RdsRequests.cleanupDockerInstance;
import static io.floci.aws.testing.RdsRequests.rdsDockerClient;
import static io.floci.aws.testing.RdsRequests.waitForAvailableInstance;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

@QuarkusTest
@Tag("docker")
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class RdsPostgresTelemetryDockerNightlyIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String USER = "telemetry_user";
    private static final String PASSWORD = "TelemetryOnly123";
    private static final String DATABASE = "telemetry_db";
    private static final String BLOCKED_SQL = "SELECT pg_advisory_xact_lock(54321)";
    private static final Duration CLEANUP_TIMEOUT = Duration.ofSeconds(90);

    @Inject
    PostgresLoadHistory history;

    @Inject
    RdsService service;

    @Inject
    RdsContainerManager containers;

    @Test
    @Timeout(value = 5, unit = TimeUnit.MINUTES)
    void recordsTheBlockedQueryUnderTheInstanceResourceId() throws Exception {
        assumeDocker();
        String id = "telemetry-" + Long.toString(System.nanoTime(), 36);
        try (RdsClient rds = rdsDockerClient(REGION, ACCOUNT)) {
            RuntimeException createFailure = null;
            try {
                try {
                    rds.createDBInstance(b -> b.dbInstanceIdentifier(id).engine("postgres").engineVersion("16.3")
                            .dbInstanceClass("db.t3.micro").allocatedStorage(20).dbName(DATABASE)
                            .masterUsername(USER).masterUserPassword(PASSWORD)
                            .enablePerformanceInsights(true).performanceInsightsRetentionPeriod(7));
                } catch (RuntimeException failure) {
                    createFailure = failure;
                    throw failure;
                }
                DBInstance instance = waitForAvailableInstance(rds, id);
                assertTrue(instance.performanceInsightsEnabled());
                assertEquals(7, instance.performanceInsightsRetentionPeriod());
                PostgresTelemetryTarget target = service.postgresTelemetryTargets().stream()
                        .filter(candidate -> candidate.resourceId().equals(instance.dbiResourceId()))
                        .findFirst().orElseThrow();
                configurePlanLogging(target.runtimeId());
                rds.rebootDBInstance(b -> b.dbInstanceIdentifier(id));
                DBInstance restarted = waitForAvailableInstance(rds, id);
                verifyLockSample(restarted.endpoint().port(), restarted.dbiResourceId());

                rds.modifyDBInstance(b -> b.dbInstanceIdentifier(id)
                        .enablePerformanceInsights(false).applyImmediately(true));
                assertFalse(rds.describeDBInstances(b -> b.dbInstanceIdentifier(id))
                        .dbInstances().getFirst().performanceInsightsEnabled());
                assertTrue(service.postgresTelemetryTargets().stream()
                        .noneMatch(candidate -> candidate.resourceId().equals(instance.dbiResourceId())));
                service.publishPostgresTelemetrySample(target, ignored -> fail("Disabled target accepted a sample"));
            } finally {
                cleanupDockerInstance(rds, id, createFailure, CLEANUP_TIMEOUT);
            }
        }
    }

    @Test
    @Timeout(value = 3, unit = TimeUnit.MINUTES)
    void readsNormalizedSqlFromAnExtensionOwnedByAnotherRole() throws Exception {
        try (ExternalPostgresServer server = ExternalPostgresServer.start("floci-rds-postgres-telemetry", PASSWORD,
                List.of("-c", "shared_preload_libraries=pg_stat_statements", "-c", "compute_query_id=on"),
                "POSTGRES_PASSWORD=" + PASSWORD)) {
            verifyNormalizedLockWait(server.jdbcUrl("postgres")
                    + "?sslmode=disable&connectTimeout=3&socketTimeout=25&preferQueryMode=simple");
        } catch (DockerUnavailableException unavailable) {
            throw new TestAbortedException(unavailable.getMessage(), unavailable);
        }
    }

    private static void verifyNormalizedLockWait(String url) throws Exception {
        try (Connection blocker = JdbcConnections.open(url, "postgres", PASSWORD);
             Connection blocked = JdbcConnections.open(url, "postgres", PASSWORD);
             Statement blockerStatement = blocker.createStatement();
             Statement blockedStatement = blocked.createStatement()) {
            blockerStatement.execute("CREATE ROLE collector LOGIN PASSWORD '" + PASSWORD + "'");
            blockerStatement.execute("GRANT pg_monitor TO collector");
            blockerStatement.execute("CREATE SCHEMA \"shared stats\"");
            blockerStatement.execute("CREATE EXTENSION pg_stat_statements WITH SCHEMA \"shared stats\"");
            blockerStatement.execute("GRANT USAGE ON SCHEMA \"shared stats\" TO collector");
            blockerStatement.execute(BLOCKED_SQL);
            int waitingPid = backendPid(blockedStatement);
            try (Connection collector = JdbcConnections.open(url, "collector", PASSWORD)) {
                blocker.setAutoCommit(false);
                blockerStatement.execute(BLOCKED_SQL);
                FutureTask<Void> query = blockOnLock(blockedStatement);
                try {
                    PostgresLoadSample sample = await().atMost(Duration.ofSeconds(12)).until(
                            () -> PostgresActivity.sample(collector),
                            observed -> observed.sessions().stream().anyMatch(session -> lockWait(session, waitingPid)));
                    Session waiting = sample.sessions().stream()
                            .filter(session -> lockWait(session, waitingPid)).findFirst().orElseThrow();
                    assertEquals(1, sample.activeSessions());
                    assertEquals("postgres", waiting.user());
                    assertNotNull(waiting.queryId());
                    assertTrue(waiting.normalized());
                    assertEquals("SELECT pg_advisory_xact_lock($1)", waiting.sql());
                } finally {
                    blocker.rollback();
                    query.get(5, TimeUnit.SECONDS);
                }
            }
        }
    }

    private void configurePlanLogging(String runtimeId) throws SQLException {
        RdsContainerHandle backend = containers.postgresTelemetryBackend(runtimeId);
        assertNotNull(backend);
        PostgresSuperuser operator = backend.getPostgresSuperuser();
        assertNotNull(operator);
        String url = "jdbc:postgresql://" + backend.getHost() + ":" + backend.getPort() + "/" + DATABASE
                + "?sslmode=disable&connectTimeout=5&socketTimeout=25";
        try (Connection connection = JdbcConnections.open(url, operator.user(), operator.password());
             Statement statement = connection.createStatement()) {
            statement.execute("LOAD 'auto_explain'");
            for (String setting : List.of("logging_collector = on", "log_destination = 'stderr,jsonlog'",
                    "log_error_verbosity = verbose", "log_timezone = 'UTC'", "compute_query_id = on",
                    "session_preload_libraries = 'auto_explain'", "auto_explain.log_format = 'json'",
                    "auto_explain.log_min_duration = 0")) {
                statement.execute("ALTER SYSTEM SET " + setting);
            }
        }
    }

    private void verifyLockSample(int port, String resourceId) throws Exception {
        try (Connection blocker = connect(port); Connection blocked = connect(port);
             Statement blockerStatement = blocker.createStatement(); Statement blockedStatement = blocked.createStatement()) {
            // Installing the view alone should still let the collector read live activity.
            blockerStatement.execute("CREATE EXTENSION pg_stat_statements");
            int blockerPid = backendPid(blockerStatement);
            int waitingPid = backendPid(blockedStatement);
            blocker.setAutoCommit(false);
            blockerStatement.execute(BLOCKED_SQL);
            Instant started = Instant.now();
            FutureTask<Void> query = blockOnLock(blockedStatement);
            try {
                Session waiting = await().atMost(Duration.ofSeconds(12)).until(
                        () -> findLockWait(resourceId, started, waitingPid), session -> session != null);
                assertEquals(DATABASE, waiting.database());
                assertEquals(USER, waiting.user());
                assertNotNull(waiting.host());
                assertFalse(waiting.normalized());
                assertEquals(BLOCKED_SQL, waiting.sql());
                assertEquals(List.of(blockerPid), waiting.blockers());
                assertTrue(history.read(ACCOUNT, REGION, "db-other", started, Instant.now()).isEmpty());
            } finally {
                blocker.rollback();
                query.get(5, TimeUnit.SECONDS);
            }
            Plan plan = await().atMost(Duration.ofSeconds(12)).until(() -> history
                    .read(ACCOUNT, REGION, resourceId, started, Instant.now()).stream()
                    .flatMap(sample -> sample.plans().stream())
                    .filter(item -> item.pid() == waitingPid && BLOCKED_SQL.equals(item.sql()))
                    .findFirst().orElse(null), item -> item != null);
            assertTrue(plan.rawPlan().contains("Node Type"));
        }
    }

    private Session findLockWait(String resourceId, Instant start, int waitingPid) {
        return history.read(ACCOUNT, REGION, resourceId, start, Instant.now()).stream()
                .flatMap(sample -> sample.sessions().stream())
                .filter(session -> lockWait(session, waitingPid))
                .findFirst().orElse(null);
    }

    private static int backendPid(Statement statement) throws SQLException {
        try (ResultSet rows = statement.executeQuery("SELECT pg_backend_pid()")) {
            assertTrue(rows.next());
            return rows.getInt(1);
        }
    }

    private static FutureTask<Void> blockOnLock(Statement statement) throws SQLException {
        statement.setQueryTimeout(20);
        FutureTask<Void> query = new FutureTask<>(() -> {
            statement.execute(BLOCKED_SQL);
            return null;
        });
        Thread.ofVirtual().start(query);
        return query;
    }

    private static boolean lockWait(Session session, int expectedPid) {
        return session.pid() == expectedPid && "Lock".equals(session.waitEventType())
                && "advisory".equals(session.waitEvent());
    }

    private static Connection connect(int port) throws SQLException {
        return JdbcConnections.open("jdbc:postgresql://127.0.0.1:" + port + "/" + DATABASE
                + "?sslmode=disable&connectTimeout=5&socketTimeout=25", USER, PASSWORD);
    }
}
