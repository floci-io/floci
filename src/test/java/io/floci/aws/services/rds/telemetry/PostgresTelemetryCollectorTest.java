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
import org.mockito.MockMakers;
import org.mockito.MockSettings;
import org.mockito.MockedStatic;
import tools.jackson.databind.ObjectMapper;

import java.sql.Connection;
import java.sql.SQLException;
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
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

class PostgresTelemetryCollectorTest {

    @Test
    void retriesPlansFromTheSamePositionAfterAReadFailure() throws SQLException {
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
        Plan plan = new Plan(start.plusSeconds(1), 42, "postgres", "testadmin", null, "SELECT 1", "{}");
        Connection connection = mock(Connection.class);
        PostgresTelemetryCollector collector = new PostgresTelemetryCollector(rds, containers, history,
                mock(EmulatorConfig.class, RETURNS_DEEP_STUBS), mapper);
        MockSettings inline = withSettings().mockMaker(MockMakers.INLINE);
        try (MockedStatic<JdbcConnections> jdbc = mockStatic(JdbcConnections.class, inline);
             MockedStatic<PostgresActivity> activity = mockStatic(PostgresActivity.class, inline);
             MockedStatic<PostgresPlans> plans = mockStatic(PostgresPlans.class, inline)) {
            jdbc.when(() -> JdbcConnections.postgresUrl(host, port, target.database(), "sslmode=disable"))
                    .thenReturn(url);
            jdbc.when(() -> JdbcConnections.open(eq(url), any(Properties.class))).thenReturn(connection);
            activity.when(() -> PostgresActivity.sample(connection)).thenReturn(first, second, third);
            plans.when(() -> PostgresPlans.hasJsonLog(connection)).thenReturn(true);
            plans.when(() -> PostgresPlans.read(connection, mapper, start, first.sampledAt()))
                    .thenThrow(new SQLException("temporary plan read failure", "58030"));
            plans.when(() -> PostgresPlans.read(connection, mapper, start, second.sampledAt())).thenReturn(List.of(plan));

            collector.collect(target, backend, start, 0);
            collector.collect(target, backend, start.plusSeconds(3), 0);
            collector.collect(target, backend, start.plusSeconds(5), 0);

            verify(history).record(target.account(), target.region(), target.resourceId(), 7, first);
            verify(history).record(target.account(), target.region(), target.resourceId(), 7,
                    new PostgresLoadSample(second.sampledAt(), 0, List.of(), List.of(plan)));
            plans.verify(() -> PostgresPlans.read(connection, mapper, second.sampledAt(), third.sampledAt()));
        } finally {
            collector.onShutdown();
        }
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
