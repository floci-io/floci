package io.floci.aws.services.codebuild;

import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * An event GitHub or GitHub Enterprise Server delivers, by the type the CodeBuild user guide maps its
 * {@code X-GitHub-Event} header and {@code action} to.
 */
record WebhookEvent(String type, JsonNode payload) {

    static final String PUSH = "PUSH";
    static final String WORKFLOW_JOB_QUEUED = "WORKFLOW_JOB_QUEUED";
    private static final String PULL_REQUEST = "PULL_REQUEST_";
    private static final String HEADS = "refs/heads/";
    private static final String TAGS = "refs/tags/";
    /** A FILE_PATH filter reads this many of the changed files. */
    private static final int FILTERED_FILES = 100;

    /** The event of a delivery; empty for one CodeBuild starts no build on. */
    static Optional<WebhookEvent> of(String header, JsonNode payload) {
        String action = text(payload.path("action"));
        String type = switch (header == null ? "" : header) {
            case "push" -> PUSH;
            case "pull_request" -> switch (action) {
                case "opened" -> PULL_REQUEST + "CREATED";
                case "reopened" -> PULL_REQUEST + "REOPENED";
                case "synchronize" -> PULL_REQUEST + "UPDATED";
                case "closed" -> PULL_REQUEST + (payload.path("pull_request").path("merged").booleanValue(false)
                        ? "MERGED" : "CLOSED");
                default -> null;
            };
            case "release" -> switch (action) {
                case "released" -> "RELEASED";
                case "prereleased" -> "PRERELEASED";
                default -> null;
            };
            case "workflow_job" -> "queued".equals(action) ? WORKFLOW_JOB_QUEUED : null;
            default -> null;
        };
        return Optional.ofNullable(type).map(known -> new WebhookEvent(known, payload));
    }

    boolean isPullRequest() {
        return type.startsWith(PULL_REQUEST);
    }

    /** Whether the event changes the code to build, which is what a webhook without filters starts a build on. */
    boolean changesCode() {
        return PUSH.equals(type) || isPullRequest() && !type.endsWith("MERGED") && !type.endsWith("CLOSED");
    }

    /** Whether a push deletes its branch or tag, so that there is nothing left to build. */
    boolean deletesReference() {
        return PUSH.equals(type) && payload.path("deleted").booleanValue(false);
    }

    /** Whether the pull request comes from another repository than the one it is opened in. */
    boolean comesFromFork() {
        String head = text(pullRequest().path("head").path("repo").path("full_name"));
        return head.isEmpty()
                || !head.equals(text(pullRequest().path("base").path("repo").path("full_name")));
    }

    /** Whether the repository's owner opened the pull request, the one role a delivery tells. */
    boolean isOpenedByOwner() {
        return "OWNER".equals(text(pullRequest().path("author_association")));
    }

    /** The branch the event is about; empty for a tag or a release. */
    Optional<String> branch() {
        String reference = headReference();
        return reference.startsWith(HEADS) ? Optional.of(reference.substring(HEADS.length())) : Optional.empty();
    }

    /** What a filter of {@code filterType} matches its pattern on; nothing where the delivery does not tell. */
    List<String> valuesFor(String filterType) {
        return switch (filterType) {
            case "ACTOR_ACCOUNT_ID" -> value(actor());
            case "HEAD_REF" -> value(headReference());
            case "BASE_REF" -> value(baseReference());
            case "FILE_PATH" -> payload.path("commits").valueStream()
                    .flatMap(commit -> Stream.of("added", "modified", "removed")
                            .flatMap(change -> commit.path(change).valueStream()))
                    .map(WebhookEvent::text)
                    .distinct()
                    .limit(FILTERED_FILES)
                    .toList();
            case "COMMIT_MESSAGE" -> value(text(payload.path("head_commit").path("message")));
            case "TAG_NAME" -> value(text(payload.path("release").path("tag_name")));
            case "RELEASE_NAME" -> value(text(payload.path("release").path("name")));
            case "REPOSITORY_NAME" -> value(text(payload.path("repository").path("name")));
            case "ORGANIZATION_NAME" -> value(text(payload.path("organization").path("login")));
            case "WORKFLOW_NAME" -> value(text(payload.path("workflow_job").path("workflow_name")));
            default -> List.of();
        };
    }

    /** What the build starts from: the commit pushed, {@code pr/<number>} or the release's tag. */
    String sourceVersion() {
        if (isPullRequest()) {
            return "pr/" + text(pullRequest().path("number"));
        }
        return PUSH.equals(type) ? text(payload.path("after"))
                : text(payload.path("release").path("tag_name"));
    }

    /** The commit the build is of; empty for a release, whose delivery names none. */
    Optional<String> commit() {
        return Optional.of(isPullRequest() ? text(pullRequest().path("head").path("sha"))
                : text(payload.path("after"))).filter(Predicate.not(String::isEmpty));
    }

    /** The {@code CODEBUILD_WEBHOOK_} variables of the build the event starts. */
    Map<String, String> buildVariables() {
        Map<String, String> variables = new LinkedHashMap<>();
        variables.put("CODEBUILD_WEBHOOK_ACTOR_ACCOUNT_ID", actor());
        variables.put("CODEBUILD_WEBHOOK_BASE_REF", baseReference());
        variables.put("CODEBUILD_WEBHOOK_EVENT", type);
        variables.put("CODEBUILD_WEBHOOK_HEAD_REF", headReference());
        variables.put("CODEBUILD_WEBHOOK_PREV_COMMIT", text(payload.path("before")));
        variables.put("CODEBUILD_WEBHOOK_TRIGGER", trigger());
        variables.values().removeIf(String::isEmpty);
        return variables;
    }

    private String trigger() {
        if (isPullRequest()) {
            return sourceVersion();
        }
        String reference = headReference();
        return branch().map(name -> "branch/" + name)
                .orElseGet(() -> reference.startsWith(TAGS) ? "tag/" + reference.substring(TAGS.length()) : "");
    }

    private JsonNode pullRequest() {
        return payload.path("pull_request");
    }

    private String actor() {
        return text(payload.path("sender").path("id"));
    }

    private String headReference() {
        return isPullRequest() ? branchReference(pullRequest().path("head")) : text(payload.path("ref"));
    }

    private String baseReference() {
        return isPullRequest() ? branchReference(pullRequest().path("base")) : "";
    }

    private static String branchReference(JsonNode side) {
        String name = text(side.path("ref"));
        return name.isEmpty() ? "" : HEADS + name;
    }

    /** The member's text; empty for one that is missing or null. */
    private static String text(JsonNode member) {
        return JsonNodes.asText(member, "");
    }

    private static List<String> value(String text) {
        return text.isEmpty() ? List.of() : List.of(text);
    }
}
