package io.floci.aws.services.amplifygen3.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;

/**
 * The stable address of an environment. {@code deploymentId} is what it routes to, which during a rollout is still the
 * deployment before it. {@code rollout} is the last gradual one, or null, and {@code preset} the schedule it had.
 */
@RegisterForReflection
public record Gen3Alias(String accountId, String region, String appName, String environmentName, String name,
                        String arn, String host, String deploymentId, String preset, Rollout rollout,
                        double createdAt, double updatedAt) {

    /** {@code endedAt} is null while it is in progress. */
    @RegisterForReflection
    public record Rollout(String status, String sourceId, String targetId, List<Stage> stages, double startedAt,
                          Double endedAt) {

        public static final String IN_PROGRESS = "IN_PROGRESS";
        public static final String COMPLETED = "COMPLETED";
        public static final String CANCELLED = "CANCELLED";

        public Rollout ended(String endStatus, double now) {
            return new Rollout(endStatus, sourceId, targetId, stages, startedAt, now);
        }

        /** The index of the stage that is in effect, which for an ended rollout is the one it ended in. */
        public int stageAt(double now) {
            double at = endedAt == null ? now : endedAt;
            int current = 0;
            for (int index = 0; index < stages.size(); index++) {
                if (stages.get(index).effectiveAt() <= at) {
                    current = index;
                }
            }
            return current;
        }
    }

    /** From {@code effectiveAt} on, {@code weight} percent of the traffic goes to the new deployment. */
    @RegisterForReflection
    public record Stage(int weight, double effectiveAt) {
    }

    /** Whether a rollout is in progress. */
    public boolean rolling() {
        return rollout != null && Rollout.IN_PROGRESS.equals(rollout.status());
    }

    /** Whether {@code id} gets traffic, all or some of it. */
    public boolean serves(String id) {
        return id.equals(deploymentId) || rolling() && id.equals(rollout.targetId());
    }

    public Gen3Alias routedTo(String id, double now) {
        return new Gen3Alias(accountId, region, appName, environmentName, name, arn, host, id, preset, rollout,
                createdAt, now);
    }

    public Gen3Alias withRollout(String schedule, Rollout changed, double now) {
        return new Gen3Alias(accountId, region, appName, environmentName, name, arn, host, deploymentId, schedule,
                changed, createdAt, now);
    }
}
