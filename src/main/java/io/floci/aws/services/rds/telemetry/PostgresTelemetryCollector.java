package io.floci.aws.services.rds.telemetry;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.jdbc.JdbcConnections;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.RdsService.PostgresTelemetryTarget;
import io.floci.aws.services.rds.container.RdsBackendConnector;
import io.floci.aws.services.rds.container.RdsContainerHandle;
import io.floci.aws.services.rds.container.RdsContainerManager;
import io.floci.aws.services.rds.model.DatabaseEngine;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.lifecycle.ShutdownHook;
import io.floci.core.lifecycle.ShutdownOrder;
import io.floci.core.lifecycle.StartupHook;
import io.floci.core.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

@ApplicationScoped
public class PostgresTelemetryCollector implements StartupHook, ShutdownHook, Resettable {

    private static final Logger LOG = Logger.getLogger(PostgresTelemetryCollector.class);
    private static final int SWEEP_INTERVAL_SECONDS = 1;

    private final RdsService rds;
    private final RdsContainerManager containers;
    private final PostgresLoadHistory history;
    private final boolean enabled;
    private final int intervalSeconds;
    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(2,
            Thread.ofPlatform().daemon().name("rds-postgres-telemetry-", 0).factory());
    private final Set<String> inFlight = ConcurrentHashMap.newKeySet();
    private final Object commitLock = new Object();
    private volatile boolean suspended;
    private volatile long generation;

    @Inject
    public PostgresTelemetryCollector(RdsService rds, RdsContainerManager containers, PostgresLoadHistory history,
                                      EmulatorConfig config) {
        this.rds = rds;
        this.containers = containers;
        this.history = history;
        EmulatorConfig.RdsServiceConfig settings = config.services().rds();
        enabled = settings.enabled() && !settings.mock();
        intervalSeconds = Math.max(1, settings.postgresTelemetryIntervalSeconds());
    }

    @Override
    public String startupHookName() {
        return "PostgreSQL load sampling";
    }

    @Override
    public int startupOrder() {
        return StartupOrder.RUNTIME_RESTORE + 15;
    }

    @Override
    public void onStartup() {
        if (enabled) {
            scheduler.scheduleWithFixedDelay(this::tickSafely, intervalSeconds, intervalSeconds, TimeUnit.SECONDS);
            scheduler.scheduleWithFixedDelay(this::sweepSafely, SWEEP_INTERVAL_SECONDS, SWEEP_INTERVAL_SECONDS,
                    TimeUnit.SECONDS);
        }
    }

    void tickSafely() {
        try {
            tick();
        } catch (RuntimeException failure) {
            LOG.warnv(sanitizedTrace(failure), "Could not discover PostgreSQL telemetry targets or schedule samples");
        }
    }

    void sweepSafely() {
        synchronized (commitLock) {
            if (!suspended) {
                try {
                    history.removeExpired();
                } catch (RuntimeException failure) {
                    LOG.warnv(sanitizedTrace(failure), "Could not remove expired PostgreSQL telemetry samples");
                }
            }
        }
    }

    private void tick() {
        long startedIn = generation;
        if (suspended) {
            return;
        }
        for (PostgresTelemetryTarget target : rds.postgresTelemetryTargets()) {
            RdsContainerHandle backend = containers.postgresTelemetryBackend(target.runtimeId());
            if (backend != null && inFlight.add(target.runtimeId())) {
                Thread.ofVirtual().name("rds-postgres-sample").start(() -> collect(target, backend, startedIn));
            }
        }
    }

    private void collect(PostgresTelemetryTarget target, RdsContainerHandle backend, long startedIn) {
        try {
            PostgresLoadSample sample = sample(target, backend);
            rds.publishPostgresTelemetrySample(target, current -> {
                synchronized (commitLock) {
                    if (startedIn == generation && backend == containers.postgresTelemetryBackend(target.runtimeId())) {
                        history.record(current.account(), current.region(), current.resourceId(),
                                current.settings().retentionDays(), sample);
                    }
                }
            });
        } catch (SQLException failure) {
            // Exception messages can contain server-supplied text, including SQL or credentials.
            LOG.debugv("PostgreSQL telemetry sample failed for {0} (SQL state {1})", target.resourceId(),
                    failure.getSQLState());
        } catch (RuntimeException failure) {
            LOG.warnv(sanitizedTrace(failure), "Could not collect or store a PostgreSQL telemetry sample for {0}",
                    target.resourceId());
        } finally {
            inFlight.remove(target.runtimeId());
        }
    }

    private static RuntimeException sanitizedTrace(RuntimeException failure) {
        // The type and frames identify the failing operation. Messages and nested causes may contain SQL.
        RuntimeException trace = new RuntimeException(failure.getClass().getName());
        trace.setStackTrace(failure.getStackTrace());
        return trace;
    }

    private PostgresLoadSample sample(PostgresTelemetryTarget target, RdsContainerHandle backend) throws SQLException {
        String database = target.database() == null || target.database().isBlank() ? "postgres" : target.database();
        DatabaseEngine engine = DatabaseEngine.POSTGRES;
        Properties properties = RdsBackendConnector.connectionProperties(engine, target.username(), target.password());
        properties.setProperty("socketTimeout", "3");
        properties.setProperty("ApplicationName", "floci-postgres-telemetry");
        properties.setProperty("currentSchema", "pg_catalog");
        String url = RdsBackendConnector.jdbcUrl(engine, backend.getHost(), backend.getPort(), database);
        try (Connection connection = JdbcConnections.open(url, properties)) {
            return PostgresActivity.sample(connection);
        }
    }

    @Override
    public String shutdownHookName() {
        return "PostgreSQL load sampling";
    }

    @Override
    public int shutdownOrder() {
        return ShutdownOrder.STREAM_CONSUMERS + 60;
    }

    @Override
    public void onShutdown() {
        beforeReset();
        scheduler.shutdownNow();
    }

    @Override
    public void beforeReset() {
        synchronized (commitLock) {
            suspended = true;
            generation++;
        }
    }

    @Override
    public void clear() {
        history.clearIndex();
    }

    @Override
    public void afterReset() {
        suspended = false;
    }
}
