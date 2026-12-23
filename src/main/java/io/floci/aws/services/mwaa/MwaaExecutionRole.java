package io.floci.aws.services.mwaa;

import io.floci.aws.services.ecs.container.EcsTaskRoleCredentials;
import io.floci.aws.services.iam.model.SessionCredential;
import io.floci.aws.services.mwaa.model.Environment;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.time.Instant;
import java.util.Optional;

/**
 * The session of its {@code ExecutionRoleArn} that an environment's DAG code runs with, minted and rotated as an ECS
 * task's is and owned by the environment, whose containers can keep it across a restart of Floci. As for a task, the
 * role's trust policy is not evaluated.
 */
@ApplicationScoped
public class MwaaExecutionRole {

    /** The session name Amazon MWAA gives, as CloudTrail shows it (AWS re:Post, "mwaa-secrets-integration-issues"). */
    static final String SESSION_NAME = "AmazonMWAA-airflow";

    private final EcsTaskRoleCredentials sessions;

    @Inject
    public MwaaExecutionRole(EcsTaskRoleCredentials sessions) {
        this.sessions = sessions;
    }

    /**
     * The environment's current session, a new one when there is none or it nears its end. Empty when its account has
     * no such role. One at a time, so a renewal that read the role before an update changed it cannot end the new
     * role's session.
     */
    synchronized Optional<SessionCredential> current(Environment environment) {
        Instant now = Instant.now();
        return sessions.issueAcrossRestarts(environment.getArn(), environment.getExecutionRoleArn(),
                        MwaaEnvironmentManager.environmentAccount(environment), SESSION_NAME, now)
                .flatMap(path -> sessions.resolveByPath(path, now));
    }

    /** How often to ask for the current session, so that a failed attempt is repeated before the last one ends. */
    long renewalIntervalSeconds() {
        return Math.max(1, sessions.rotationWindowSeconds() / 4);
    }

    void revoke(Environment environment) {
        sessions.revokeAcrossRestarts(environment.getArn(), MwaaEnvironmentManager.environmentAccount(environment));
    }
}
