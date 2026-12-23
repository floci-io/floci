package io.floci.aws.services.rds.telemetry;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.jdbc.JdbcConnections;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.RdsService.PerformanceInsightsSettings;
import io.floci.aws.services.rds.RdsService.PostgresTelemetryTarget;
import io.floci.aws.services.rds.container.RdsContainerHandle;
import io.floci.aws.services.rds.container.RdsContainerManager;
import io.floci.aws.services.rds.telemetry.PostgresLoadSample.Plan;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockMakers;
import org.mockito.MockSettings;
import org.mockito.MockedStatic;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

class PostgresTelemetryCollectorTest {

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void collectsDelayedPlansOnceAfterAnEmptyOrFailedRead(boolean readFails) throws SQLException {
        RdsService rds = mock(RdsService.class);
        RdsContainerManager containers = mock(RdsContainerManager.class);
        RdsContainerHandle backend = mock(RdsContainerHandle.class);
        PostgresLoadHistory history = mock(PostgresLoadHistory.class);
        ObjectMapper mapper = new ObjectMapper();
        PostgresTelemetryTarget target = new PostgresTelemetryTarget("000000000000", "us-east-1", "db-1", "db",
                "backend", "postgres", "testadmin", "test", new PerformanceInsightsSettings(true, 7, "standard"),
                null, null);
        String host = "postgres.example.test";
        int port = 5432;
        String url = JdbcConnections.postgresUrl(host, port, target.database(), "sslmode=disable");
        when(backend.getHost()).thenReturn(host);
        when(backend.getPort()).thenReturn(port);
        when(containers.postgresTelemetryBackend(target.runtimeId())).thenReturn(backend);
        doAnswer(call -> {
            Consumer<PostgresTelemetryTarget> publish = call.getArgument(1);
            publish.accept(target);
            return null;
        }).when(rds).publishPostgresTelemetrySample(eq(target), any());

        Instant start = Instant.parse("2026-01-01T00:00:00Z");
        PostgresLoadSample first = new PostgresLoadSample(start.plusSeconds(2), 0, List.of());
        PostgresLoadSample second = new PostgresLoadSample(start.plusSeconds(4), 0, List.of());
        PostgresLoadSample third = new PostgresLoadSample(start.plusSeconds(6), 0, List.of());
        String rawPlan = "{\"Plan\":{\"Node Type\":\"Result\"}}";
        Plan delayed = new Plan(start.plusSeconds(1), 42, "postgres", "testadmin", null, "SELECT 1", rawPlan);
        Plan newer = new Plan(start.plusSeconds(5), 42, "postgres", "testadmin", null, "SELECT 1", rawPlan);
        Connection connection = mock(Connection.class);
        DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        Statement statement = mock(Statement.class);
        ResultSet logging = mock(ResultSet.class);
        ResultSet empty = mock(ResultSet.class);
        ResultSet tail = mock(ResultSet.class);
        when(connection.getMetaData()).thenReturn(metadata);
        when(metadata.getDatabaseMajorVersion()).thenReturn(15);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.executeQuery(contains("current_setting('logging_collector')"))).thenReturn(logging);
        when(logging.next()).thenReturn(true);
        when(logging.getBoolean(1)).thenReturn(true);
        String log = logEntry(mapper, "2026-01-01 00:00:00 UTC", 1)
                + logEntry(mapper, "2026-01-01 00:00:01 UTC", 2)
                + logEntry(mapper, "2026-01-01 00:00:01 UTC", 3)
                + logEntry(mapper, "2026-01-01 00:00:05 UTC", 4);
        when(tail.next()).thenReturn(true);
        when(tail.getBytes(1)).thenReturn(log.getBytes(StandardCharsets.UTF_8));
        if (readFails) {
            when(statement.executeQuery(contains("pg_read_binary_file")))
                    .thenThrow(new SQLException("temporary plan read failure", "58030")).thenReturn(tail);
        } else {
            when(statement.executeQuery(contains("pg_read_binary_file"))).thenReturn(empty, tail);
        }
        PostgresTelemetryCollector collector = new PostgresTelemetryCollector(rds, containers, history,
                mock(EmulatorConfig.class, RETURNS_DEEP_STUBS), mapper);
        MockSettings inline = withSettings().mockMaker(MockMakers.INLINE);
        try (MockedStatic<JdbcConnections> jdbc = mockStatic(JdbcConnections.class, inline);
             MockedStatic<PostgresActivity> activity = mockStatic(PostgresActivity.class, inline)) {
            jdbc.when(() -> JdbcConnections.postgresUrl(host, port, target.database(), "sslmode=disable"))
                    .thenReturn(url);
            jdbc.when(() -> JdbcConnections.open(eq(url), any(Properties.class))).thenReturn(connection);
            activity.when(() -> PostgresActivity.sample(connection)).thenReturn(first, second, third);

            collector.collect(target, backend, start, 0);
            collector.collect(target, backend, start.plusSeconds(3), 0);
            collector.collect(target, backend, start.plusSeconds(5), 0);

            verify(history).record(target.account(), target.region(), target.resourceId(), 7, first);
            verify(history).record(target.account(), target.region(), target.resourceId(), 7,
                    new PostgresLoadSample(second.sampledAt(), 0, List.of(), List.of(delayed, delayed)));
            verify(history).record(target.account(), target.region(), target.resourceId(), 7,
                    new PostgresLoadSample(third.sampledAt(), 0, List.of(), List.of(newer)));
        } finally {
            collector.onShutdown();
        }
    }

    private static String logEntry(ObjectMapper mapper, String timestamp, int lineNumber) {
        return mapper.createObjectNode()
                .put("timestamp", timestamp)
                .put("session_id", "6955b900.2a")
                .put("line_num", lineNumber)
                .put("pid", 42)
                .put("dbname", "postgres")
                .put("user", "testadmin")
                .put("backend_type", "client backend")
                .put("func_name", "explain_ExecutorEnd")
                .put("file_name", "auto_explain.c")
                .put("message", "duration: 1 ms plan:\n"
                        + "{\"Query Text\":\"SELECT 1\",\"Plan\":{\"Node Type\":\"Result\"}}")
                + "\n";
    }

    @Test
    void discoversTargetsWhileAnExpiryBatchIsRunning() throws InterruptedException {
        RdsService rds = mock(RdsService.class);
        when(rds.postgresTelemetryTargets()).thenReturn(List.of());
        PostgresLoadHistory history = mock(PostgresLoadHistory.class);
        CountDownLatch sweeping = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        doAnswer(ignored -> {
            sweeping.countDown();
            assertTrue(finish.await(10, TimeUnit.SECONDS));
            return null;
        }).when(history).removeExpired();
        PostgresTelemetryCollector collector = new PostgresTelemetryCollector(rds, mock(RdsContainerManager.class),
                history, mock(EmulatorConfig.class, RETURNS_DEEP_STUBS), new ObjectMapper());
        Thread worker = Thread.ofVirtual().start(collector::sweepSafely);
        try {
            assertTrue(sweeping.await(5, TimeUnit.SECONDS));
            assertTimeoutPreemptively(Duration.ofSeconds(2), collector::tickSafely);
            verify(rds).postgresTelemetryTargets();
        } finally {
            finish.countDown();
            worker.join();
            collector.onShutdown();
        }
    }
}
