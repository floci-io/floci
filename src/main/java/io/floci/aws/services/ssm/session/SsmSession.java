package io.floci.aws.services.ssm.session;

import io.floci.aws.services.ssmmessages.SsmMessageGateway.SessionState;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.Map;

/**
 * A Session Manager session. {@code tags} are those Session Manager applied when it started the session, none for one
 * stored before Floci kept them.
 */
@RegisterForReflection
public record SsmSession(String sessionId, String target, String owner, String documentName,
                         String reason, SessionState state, Instant startDate, Instant endDate,
                         Map<String, String> tags) {
    public SsmSession {
        tags = tags == null ? Map.of() : Map.copyOf(tags);
    }

    public boolean active() {
        return endDate == null;
    }

    public String status() {
        return switch (state) {
            case CONNECTED -> "Connected";
            case DISCONNECTED -> "Disconnected";
            case TERMINATED -> "Terminated";
            case FAILED -> "Failed";
        };
    }

    SsmSession transition(SessionState next, Instant now) {
        Instant end = switch (next) {
            case TERMINATED, FAILED -> now;
            case CONNECTED, DISCONNECTED -> null;
        };
        return new SsmSession(sessionId, target, owner, documentName, reason, next, startDate, end, tags);
    }
}
