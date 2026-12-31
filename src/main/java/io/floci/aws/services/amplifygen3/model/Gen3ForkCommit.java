package io.floci.aws.services.amplifygen3.model;

import io.floci.aws.services.amplifygen3.model.Gen3Deployment.GitSource;
import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * A commit of a pull request from a fork, which an environment deploys once it is accepted.
 *
 * @param waiting whether it has not been deployed since it was last delivered
 */
@RegisterForReflection
public record Gen3ForkCommit(String region, String appName, String environmentName, GitSource git, boolean accepted,
                             boolean waiting) {

    public Gen3ForkCommit as(boolean isAccepted, boolean isWaiting) {
        return new Gen3ForkCommit(region, appName, environmentName, git, isAccepted, isWaiting);
    }
}
