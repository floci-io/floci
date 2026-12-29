package io.floci.aws.services.amplifygen3.model;

import io.floci.aws.services.amplifygen3.model.Gen3Environment.Variable;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Map;

/**
 * A deployment of an uploaded zip to an environment, with the environment's variables as they were when it was made.
 * {@code reason} and {@code reasonCode} are null unless it failed or was cancelled, and the times until they come.
 */
@RegisterForReflection
public record Gen3Deployment(String accountId, String region, String appName, String environmentName, String id,
                             String arn, String sourceUploadId, String sourceType, String description,
                             Map<String, String> tags, Map<String, Variable> variables, String status, String reason,
                             String reasonCode, double createdAt, Double startedAt, Double endedAt,
                             Double expiredAt, Double builtAt) {

    /** The type of a source that Amplify builds. */
    public static final String SOURCE_CODE = "SOURCE_CODE";

    public static final String QUEUED = "QUEUED";
    public static final String IN_PROGRESS = "IN_PROGRESS";
    public static final String SUCCEEDED = "SUCCEEDED";
    public static final String FAILED = "FAILED";
    public static final String CANCELLED = "CANCELLED";
    public static final String EXPIRED = "EXPIRED";

    public boolean unfinished() {
        return QUEUED.equals(status) || IN_PROGRESS.equals(status);
    }

    public Gen3Deployment started(double now) {
        return new Gen3Deployment(accountId, region, appName, environmentName, id, arn, sourceUploadId, sourceType,
                description, tags, variables, IN_PROGRESS, null, null, createdAt, now, null, null, null);
    }

    /** A build is done, and its files are deployed from {@code now} on. */
    public Gen3Deployment built(double now) {
        return new Gen3Deployment(accountId, region, appName, environmentName, id, arn, sourceUploadId, sourceType,
                description, tags, variables, status, reason, reasonCode, createdAt, startedAt, endedAt, expiredAt,
                now);
    }

    public boolean fromSource() {
        return SOURCE_CODE.equals(sourceType);
    }

    public Gen3Deployment ended(String endStatus, String endReason, String endReasonCode, double now) {
        return new Gen3Deployment(accountId, region, appName, environmentName, id, arn, sourceUploadId, sourceType,
                description, tags, variables, endStatus, endReason, endReasonCode, createdAt, startedAt, now, null,
                builtAt);
    }

    public Gen3Deployment expired(double now) {
        return new Gen3Deployment(accountId, region, appName, environmentName, id, arn, sourceUploadId, sourceType,
                description, tags, variables, EXPIRED, reason, reasonCode, createdAt, startedAt, endedAt, now,
                builtAt);
    }

    public Gen3Deployment withTags(Map<String, String> changed) {
        return new Gen3Deployment(accountId, region, appName, environmentName, id, arn, sourceUploadId, sourceType,
                description, changed, variables, status, reason, reasonCode, createdAt, startedAt, endedAt, expiredAt,
                builtAt);
    }
}
