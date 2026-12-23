package io.floci.aws.services.rds.telemetry;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.jdbc.JdbcConnections;
import io.floci.aws.lifecycle.ShutdownHook;
import io.floci.aws.lifecycle.ShutdownOrder;
import io.floci.aws.lifecycle.StartupHook;
import io.floci.aws.lifecycle.StartupOrder;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.RdsService.PostgresTelemetryTarget;
import io.floci.aws.services.rds.container.RdsBackendConnector;
import io.floci.aws.services.rds.container.RdsContainerHandle;
import io.floci.aws.services.rds.container.RdsContainerHandle.PostgresSuperuser;
import io.floci.aws.services.rds.container.RdsContainerManager;
import io.floci.aws.services.rds.model.DatabaseEngine;
import io.floci.aws.services.rds.telemetry.PostgresPlans.LogId;
import io.floci.aws.services.rds.telemetry.PostgresPlans.LogTail;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.ObjectMapper;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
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
    private final ObjectMapper mapper;
    private final boolean enabled;
    private final int intervalSeconds;
    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(2,
            Thread.ofPlatform().daemon().name("rds-postgres-telemetry-", 0).factory());
    private final Set<String> inFlight = ConcurrentHashMap.newKeySet();
    private final Map<String, PlanCursor> planCursors = new ConcurrentHashMap<>();
    private final Object commitLock = new Object();
    private volatile boolean suspended;
    private volatile long generation;

    @Inject
    public PostgresTelemetryCollector(RdsService rds, RdsContainerManager containers, PostgresLoadHistory history,
                                      EmulatorConfig config, ObjectMapper mapper) {
        this.rds = rds;
        this.containers = containers;
        this.history = history;
        this.mapper = mapper;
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
        Instant now = Instant.now();
        List<PostgresTelemetryTarget> targets = rds.postgresTelemetryTargets();
        Set<String> active = new HashSet<>();
        for (PostgresTelemetryTarget target : targets) {
            active.add(target.runtimeId());
            RdsContainerHandle backend = containers.postgresTelemetryBackend(target.runtimeId());
            if (backend != null && inFlight.add(target.runtimeId())) {
                Thread.ofVirtual().name("rds-postgres-sample").start(() -> collect(target, backend, now, startedIn));
            }
        }
        planCursors.keySet().retainAll(active);
    }

    void collect(PostgresTelemetryTarget target, RdsContainerHandle backend, Instant now, long startedIn) {
        try {
            PlanCursor previous = planCursors.get(target.runtimeId());
            PlanCursor cursor = previous != null && previous.backend() == backend && previous.target().equals(target)
                    ? previous : new PlanCursor(target, backend, now, Set.of());
            CapturedSample captured = sample(target, backend, cursor.startedAt(), cursor.seen());
            rds.publishPostgresTelemetrySample(target, current -> {
                synchronized (commitLock) {
                    if (startedIn == generation && backend == containers.postgresTelemetryBackend(target.runtimeId())) {
                        history.record(current.account(), current.region(), current.resourceId(),
                                current.settings().retentionDays(), captured.sample());
                        planCursors.put(target.runtimeId(), new PlanCursor(current, backend, cursor.startedAt(),
                                captured.seen()));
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

    private CapturedSample sample(PostgresTelemetryTarget target, RdsContainerHandle backend, Instant after,
                                  Set<LogId> seen) throws SQLException {
        String database = target.database() == null || target.database().isBlank() ? "postgres" : target.database();
        DatabaseEngine engine = DatabaseEngine.POSTGRES;
        String url = RdsBackendConnector.jdbcUrl(engine, backend.getHost(), backend.getPort(), database);
        try (Connection connection = connect(url, target.username(), target.password())) {
            PostgresLoadSample sample = PostgresActivity.sample(connection);
            try {
                Instant through = sample.sampledAt();
                // PostgreSQL can append older records between polls. Remember which records the last tail
                // contributed so an overlapping read can capture newly visible plans.
                LogTail tail = plans(connection, backend, url, after, through, seen);
                return new CapturedSample(new PostgresLoadSample(through, sample.activeSessions(), sample.sessions(),
                        tail.newPlans()), tail.visible().isEmpty() ? seen : tail.visible());
            } catch (SQLException failure) {
                LOG.debugv("PostgreSQL plan capture unavailable for {0} (SQL state {1})", target.resourceId(),
                        failure.getSQLState());
                return new CapturedSample(sample, seen);
            }
        }
    }

    private LogTail plans(Connection monitor, RdsContainerHandle backend, String url, Instant after, Instant through,
                          Set<LogId> seen) throws SQLException {
        if (!PostgresPlans.hasJsonLog(monitor)) {
            return LogTail.EMPTY;
        }
        PostgresSuperuser operator = backend.getPostgresSuperuser();
        if (operator == null || operator.password() == null) {
            return PostgresPlans.read(monitor, mapper, after, through, seen);
        }
        // The ordinary master login has pg_monitor. Only the backend operator reads server files.
        try (Connection logs = connect(url, operator.user(), operator.password())) {
            return PostgresPlans.read(logs, mapper, after, through, seen);
        }
    }

    private static Connection connect(String url, String username, String password) throws SQLException {
        Properties properties = RdsBackendConnector.connectionProperties(DatabaseEngine.POSTGRES, username, password);
        properties.setProperty("socketTimeout", "3");
        properties.setProperty("ApplicationName", "floci-postgres-telemetry");
        properties.setProperty("currentSchema", "pg_catalog");
        return JdbcConnections.open(url, properties);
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
        synchronized (commitLock) {
            planCursors.clear();
        }
    }

    @Override
    public void afterReset() {
        suspended = false;
    }

    private record PlanCursor(PostgresTelemetryTarget target, RdsContainerHandle backend, Instant startedAt,
                              Set<LogId> seen) {}

    private record CapturedSample(PostgresLoadSample sample, Set<LogId> seen) {}
}
