package io.floci.aws.services.amplifybackend.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * What Amplify Backend keeps for an app of Amplify Hosting.
 *
 * @param appCreateTime       when the app was created, as an app made later can have the same ID
 * @param backendManagerAppId the app its config names, else null
 * @param loginAuthConfig     the Cognito settings of its config by their names on the wire, else null
 */
@RegisterForReflection
public record BackendProject(double appCreateTime, String backendManagerAppId, Map<String, String> loginAuthConfig,
                             List<BackendJob> jobs, List<LoginCode> loginCodes) {

    /**
     * A finished or updated job.
     *
     * @param environmentName the environment it worked on, or null for one of the whole app
     * @param createTime      a date-time text, as is {@code updateTime}
     */
    @RegisterForReflection
    public record BackendJob(String jobId, String environmentName, String operation, String status, String createTime,
                             String updateTime) {
    }

    /** A challenge code for Amplify Studio. {@code expiresAt} is in seconds since the epoch. */
    @RegisterForReflection
    public record LoginCode(String sessionId, String challengeCode, long expiresAt) {
    }

    public static BackendProject of(double appCreateTime) {
        return new BackendProject(appCreateTime, null, null, List.of(), List.of());
    }

    public BackendProject withConfig(String managerAppId, Map<String, String> login) {
        return new BackendProject(appCreateTime, managerAppId, login, jobs, loginCodes);
    }

    public BackendProject withJobs(List<BackendJob> changed) {
        return new BackendProject(appCreateTime, backendManagerAppId, loginAuthConfig, changed, loginCodes);
    }

    public BackendProject withLoginCodes(List<LoginCode> changed) {
        return new BackendProject(appCreateTime, backendManagerAppId, loginAuthConfig, jobs, changed);
    }

    public BackendProject withJob(BackendJob job) {
        List<BackendJob> all = new ArrayList<>(jobs);
        all.add(job);
        return withJobs(all);
    }
}
