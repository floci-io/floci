package io.floci.aws.services.rds.telemetry;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.Resettable;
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
import io.floci.aws.services.rds.telemetry.PostgresLoadSample.Plan;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.ObjectMapper;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

@ApplicationScoped
public class PostgresTelemetryCollector implements StartupHook, ShutdownHook, Resettable {

    private static final Logger LOG = Logger.getLogger(PostgresTelemetryCollector.class);
    private static final Duration SWEEP_INTERVAL = Duration.ofMinutes(1);

    private final RdsService rds;
    private final RdsContainerManager containers;
    private final PostgresLoadHistory history;
    private final ObjectMapper mapper;
    private final boolean enabled;
    private final int intervalSeconds;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("rds-postgres-telemetry").factory());
    private final Set<String> inFlight = new HashSet<>();
    private final Map<String, PlanCursor> planCursors = new HashMap<>();
    private Instant nextSweep = Instant.MIN;
    private boolean suspended;
    private long generation;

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
        }
    }

    private void tickSafely() {
        try {
            tick();
        } catch (RuntimeException failure) {
            LOG.warnv("PostgreSQL telemetry tick failed ({0}); retrying on the next tick",
                    failure.getClass().getSimpleName());
        }
    }

    private synchronized void tick() {
        if (suspended) {
            return;
        }
        Instant now = Instant.now();
        if (!now.isBefore(nextSweep)) {
            history.removeExpired();
            nextSweep = now.plus(SWEEP_INTERVAL);
        }
        List<PostgresTelemetryTarget> targets = rds.postgresTelemetryTargets();
        Set<String> active = new HashSet<>();
        for (PostgresTelemetryTarget target : targets) {
            active.add(target.runtimeId());
            RdsContainerHandle backend = containers.postgresTelemetryBackend(target.runtimeId());
            if (backend != null && inFlight.add(target.runtimeId())) {
                long startedIn = generation;
                PlanCursor cursor = planCursors.get(target.runtimeId());
                Instant after = cursor != null && cursor.backend() == backend && cursor.target().equals(target)
                        ? cursor.timestamp() : now;
                Thread.ofVirtual().name("rds-postgres-sample").start(() -> collect(target, backend, after, startedIn));
            }
        }
        planCursors.keySet().retainAll(active);
    }

    private void collect(PostgresTelemetryTarget target, RdsContainerHandle backend, Instant after, long startedIn) {
        try {
            PostgresLoadSample sample = sample(target, backend, after);
            synchronized (this) {
                if (startedIn == generation && backend == containers.postgresTelemetryBackend(target.runtimeId())) {
                    rds.publishPostgresTelemetrySample(target, current -> {
                        history.record(current.account(), current.region(), current.resourceId(),
                                current.settings().retentionDays(), sample);
                        planCursors.put(target.runtimeId(), new PlanCursor(target, backend, sample.sampledAt()));
                    });
                }
            }
        } catch (SQLException failure) {
            // Exception messages can contain server-supplied text, including SQL or credentials.
            LOG.debugv("PostgreSQL telemetry sample failed for {0} (SQL state {1})", target.resourceId(),
                    failure.getSQLState());
        } catch (RuntimeException failure) {
            LOG.warnv("PostgreSQL telemetry sample failed for {0} ({1})", target.resourceId(),
                    failure.getClass().getSimpleName());
        } finally {
            synchronized (this) {
                inFlight.remove(target.runtimeId());
            }
        }
    }

    private PostgresLoadSample sample(PostgresTelemetryTarget target, RdsContainerHandle backend, Instant after)
            throws SQLException {
        String database = target.database() == null || target.database().isBlank() ? "postgres" : target.database();
        DatabaseEngine engine = DatabaseEngine.POSTGRES;
        String url = RdsBackendConnector.jdbcUrl(engine, backend.getHost(), backend.getPort(), database);
        try (Connection connection = connect(url, target.username(), target.password())) {
            PostgresLoadSample sample = PostgresActivity.sample(connection);
            try {
                return new PostgresLoadSample(sample.sampledAt(), sample.sessions(),
                        plans(connection, backend, url, after, sample.sampledAt()));
            } catch (SQLException failure) {
                LOG.debugv("PostgreSQL plan capture unavailable for {0} (SQL state {1})", target.resourceId(),
                        failure.getSQLState());
                return sample;
            }
        }
    }

    private List<Plan> plans(Connection monitor, RdsContainerHandle backend, String url, Instant after, Instant through)
            throws SQLException {
        if (!PostgresPlans.hasJsonLog(monitor)) {
            return List.of();
        }
        PostgresSuperuser operator = backend.getPostgresSuperuser();
        if (operator == null || operator.password() == null) {
            return PostgresPlans.read(monitor, mapper, after, through);
        }
        // The ordinary master login has pg_monitor. Only the backend operator reads server files.
        try (Connection logs = connect(url, operator.user(), operator.password())) {
            return PostgresPlans.read(logs, mapper, after, through);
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
    public synchronized void beforeReset() {
        suspended = true;
        generation++;
    }

    @Override
    public synchronized void clear() {
        nextSweep = Instant.MIN;
        planCursors.clear();
    }

    @Override
    public synchronized void afterReset() {
        suspended = false;
    }

    private record PlanCursor(PostgresTelemetryTarget target, RdsContainerHandle backend, Instant timestamp) {}
}
