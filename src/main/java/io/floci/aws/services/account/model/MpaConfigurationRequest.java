package io.floci.aws.services.account.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;

/**
 * A request that changed a multi-party approval configuration. {@code currentTeamSessionArn} is the approval session
 * of the team that was in effect, null when there was none. {@code newTeamSessionArn}, {@code requestedTeamArn} and
 * {@code requestedVersion} are null for a {@code DeleteMpaConfiguration}.
 */
@RegisterForReflection
public record MpaConfigurationRequest(String operation, String clientToken, String requesterComment,
                                      String currentTeamSessionArn, String newTeamSessionArn, String requestedTeamArn,
                                      String requestedVersion, Instant startedAt, Instant completedAt) {
}
