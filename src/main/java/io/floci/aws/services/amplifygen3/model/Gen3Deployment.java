package io.floci.aws.services.amplifygen3.model;

import io.floci.aws.services.amplifygen3.model.Gen3Environment.Variable;
import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * A deployment of an uploaded zip or of a Git repository to an environment, with the environment's variables as they
 * were when it was made. Of a zip {@code git} is null, and of a repository {@code sourceUploadId} is.
 * {@code role} is null for one that was made before Floci kept it. {@code reason} and {@code reasonCode} are null
 * unless it failed or was cancelled, and the times until they come.
 */
@RegisterForReflection
public record Gen3Deployment(String accountId, String region, String appName, String environmentName, String id,
                             String arn, String sourceUploadId, String sourceType, String description,
                             Map<String, String> tags, Map<String, Variable> variables, String status, String reason,
                             String reasonCode, double createdAt, Double startedAt, Double endedAt,
                             Double expiredAt, Double builtAt, GitSource git, Backend backend,
                             Role role) {

    /**
     * The branch or tag to build, and its commit, whose members are null until the repository is cloned.
     *
     * @param owner       the connected account a GitLab repository is read with, or null
     * @param pullRequest the number of the pull request it is of, or null
     * @param preview     whether a push or an open pull request started it, which gets a URL of its own
     */
    @RegisterForReflection
    public record GitSource(String ref, String repositoryUrl, String owner, String commitId, String commitMessage,
                            String author, String pullRequest, boolean preview) {

        public GitSource(String ref, String repositoryUrl, String owner) {
            this(ref, repositoryUrl, owner, null, null, null, null, false);
        }

        public GitSource at(String commit, String message, String by) {
            return new GitSource(ref, repositoryUrl, owner, commit, message, by, pullRequest, preview);
        }

        public GitSource withoutPreview() {
            return new GitSource(ref, repositoryUrl, owner, commitId, commitMessage, author, pullRequest, false);
        }
    }

    /**
     * What it was made with of the app's backend. An app without one has none.
     *
     * @param branchName the branch it runs against, or null until that is chosen
     * @param auth       the sign-in settings as a JSON document, or null when it sends none. They are those stored on
     *                   the environment until the source is read.
     * @param database   the database settings, or null when the environment has none of its own
     * @param migration  the step that changes the database, or null until it starts
     * @param newKey     whether it makes a new publishable key for the branch
     * @param keyId      the ID of the publishable key it is built with, or null until that is chosen
     * @param emailTemplates the templates of the emails of the sign-in by their names, or null when it sends none
     */
    @RegisterForReflection
    public record Backend(String branchName, String migrationsDirectory, JsonNode auth, JsonNode database,
                          Migration migration, boolean newKey, String keyId, Map<String, String> emailTemplates) {
    }

    /** The step that applies the migrations. {@code endedAt} is null while it runs. */
    @RegisterForReflection
    public record Migration(String status, double startedAt, Double endedAt, List<String> applied,
                            List<String> skipped) {
    }

    /**
     * What it runs as.
     *
     * @param arn           the role of the environment
     * @param sourceArn     the environment, which Amplify assumes the role for
     * @param sessionPolicy what its servers are limited to, or null when only the role limits them
     */
    @RegisterForReflection
    public record Role(String arn, String sourceArn, String sessionPolicy) {
    }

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
                description, tags, variables, IN_PROGRESS, null, null, createdAt, now, null, null, null, git, backend,
                role);
    }

    /** A build is done, and its files are deployed from {@code now} on. */
    public Gen3Deployment built(double now) {
        return new Gen3Deployment(accountId, region, appName, environmentName, id, arn, sourceUploadId, sourceType,
                description, tags, variables, status, reason, reasonCode, createdAt, startedAt, endedAt, expiredAt,
                now, git, backend, role);
    }

    /** The repository is cloned, at {@code commit}, or the pull request of it is closed. */
    public Gen3Deployment withGit(GitSource commit) {
        return new Gen3Deployment(accountId, region, appName, environmentName, id, arn, sourceUploadId, sourceType,
                description, tags, variables, status, reason, reasonCode, createdAt, startedAt, endedAt, expiredAt,
                builtAt, commit, backend, role);
    }

    /** The deployment runs against the branch {@code branchName}. */
    public Gen3Deployment onBranch(String branchName) {
        return new Gen3Deployment(accountId, region, appName, environmentName, id, arn, sourceUploadId, sourceType,
                description, tags, variables, status, reason, reasonCode, createdAt, startedAt, endedAt, expiredAt,
                builtAt, git, new Backend(branchName, backend.migrationsDirectory(), backend.auth(),
                        backend.database(), backend.migration(), backend.newKey(), backend.keyId(),
                        backend.emailTemplates()), role);
    }

    /** The app gets {@code all} as its variables, with the publishable key {@code keyId} of the branch. */
    public Gen3Deployment withKey(String keyId, Map<String, Variable> all) {
        return new Gen3Deployment(accountId, region, appName, environmentName, id, arn, sourceUploadId, sourceType,
                description, tags, all, status, reason, reasonCode, createdAt, startedAt, endedAt, expiredAt,
                builtAt, git, new Backend(backend.branchName(), backend.migrationsDirectory(), backend.auth(),
                        backend.database(), backend.migration(), backend.newKey(), keyId, backend.emailTemplates()),
                role);
    }

    /**
     * It sends the settings {@code document} and the templates {@code emails} to the sign-in of its branch. Null is for
     * none.
     */
    public Gen3Deployment withAuth(JsonNode document, Map<String, String> emails) {
        return new Gen3Deployment(accountId, region, appName, environmentName, id, arn, sourceUploadId, sourceType,
                description, tags, variables, status, reason, reasonCode, createdAt, startedAt, endedAt, expiredAt,
                builtAt, git, new Backend(backend.branchName(), backend.migrationsDirectory(), document,
                        backend.database(), backend.migration(), backend.newKey(), backend.keyId(), emails), role);
    }

    public Gen3Deployment withMigration(Migration step) {
        return new Gen3Deployment(accountId, region, appName, environmentName, id, arn, sourceUploadId, sourceType,
                description, tags, variables, status, reason, reasonCode, createdAt, startedAt, endedAt, expiredAt,
                builtAt, git, new Backend(backend.branchName(), backend.migrationsDirectory(), backend.auth(),
                        backend.database(), step, backend.newKey(), backend.keyId(),
                        backend.emailTemplates()), role);
    }

    /**
     * Whether both wait for each other: all uploads are one source, and each branch and each pull request of a
     * repository is another.
     */
    public boolean sameSource(Gen3Deployment other) {
        return git == null ? other.git == null : other.git != null && git.ref().equals(other.git.ref())
                && git.repositoryUrl().equals(other.git.repositoryUrl())
                && Objects.equals(git.pullRequest(), other.git.pullRequest());
    }

    public boolean fromSource() {
        return SOURCE_CODE.equals(sourceType);
    }

    public Gen3Deployment ended(String endStatus, String endReason, String endReasonCode, double now) {
        return new Gen3Deployment(accountId, region, appName, environmentName, id, arn, sourceUploadId, sourceType,
                description, tags, variables, endStatus, endReason, endReasonCode, createdAt, startedAt, now, null,
                builtAt, git, backend, role);
    }

    public Gen3Deployment expired(double now) {
        return new Gen3Deployment(accountId, region, appName, environmentName, id, arn, sourceUploadId, sourceType,
                description, tags, variables, EXPIRED, reason, reasonCode, createdAt, startedAt, endedAt, now,
                builtAt, git, backend, role);
    }

    public Gen3Deployment withTags(Map<String, String> changed) {
        return new Gen3Deployment(accountId, region, appName, environmentName, id, arn, sourceUploadId, sourceType,
                description, changed, variables, status, reason, reasonCode, createdAt, startedAt, endedAt, expiredAt,
                builtAt, git, backend, role);
    }
}
