package io.floci.aws.services.rds.telemetry;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.List;

/** A point-in-time count and dimensions for a PostgreSQL backend's active client sessions. */
@RegisterForReflection
public record PostgresLoadSample(Instant sampledAt, long activeSessions, List<Session> sessions, List<Plan> plans) {

    public PostgresLoadSample {
        sessions = List.copyOf(sessions);
        activeSessions = Math.max(activeSessions, sessions.size());
        plans = plans == null ? List.of() : List.copyOf(plans);
    }

    public PostgresLoadSample(Instant sampledAt, long activeSessions, List<Session> sessions) {
        this(sampledAt, activeSessions, sessions, List.of());
    }

    @RegisterForReflection
    public record Session(int pid, String database, String user, String host, String waitEventType, String waitEvent,
                          Long queryId, String sql, boolean normalized, List<Integer> blockers) {
        public Session {
            blockers = blockers == null ? List.of() : List.copyOf(blockers);
        }

        public Session(int pid, String database, String user, String host, String waitEventType, String waitEvent,
                       Long queryId, String sql, boolean normalized) {
            this(pid, database, user, host, waitEventType, waitEvent, queryId, sql, normalized, List.of());
        }
    }

    @RegisterForReflection
    public record Plan(Instant loggedAt, int pid, String database, String user, Long queryId, String sql,
                       String rawPlan) {
        public boolean matches(Session session) {
            return pid == session.pid() && database.equals(session.database()) && user.equals(session.user())
                    && (queryId != null && session.queryId() != null
                            ? queryId.equals(session.queryId()) : sql.strip().equals(session.sql().strip()));
        }
    }
}
