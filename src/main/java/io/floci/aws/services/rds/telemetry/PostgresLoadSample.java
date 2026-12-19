package io.floci.aws.services.rds.telemetry;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.List;

/** A point-in-time count and dimensions for a PostgreSQL backend's active client sessions. */
@RegisterForReflection
public record PostgresLoadSample(Instant sampledAt, long activeSessions, List<Session> sessions) {

    public PostgresLoadSample {
        sessions = List.copyOf(sessions);
        activeSessions = Math.max(activeSessions, sessions.size());
    }

    @RegisterForReflection
    public record Session(int pid, String database, String user, String host, String waitEventType, String waitEvent,
                          Long queryId, String sql, boolean normalized) {}
}
