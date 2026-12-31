package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * What a delivery of GitHub or GitLab tells of a repository.
 *
 * @param repository  the path of the repository, which for a pull request is the one it is opened in
 * @param branch      the branch pushed to, or the one a pull request merges from
 * @param message     the message of the commit, or null when the delivery does not have it
 * @param pullRequest the number of the pull request, or null for a push
 * @param fork        whether the pull request comes from another repository
 */
record Gen3GitEvent(Kind kind, String repository, String branch, String commit, String message, String author,
                    String pullRequest, boolean fork) {

    enum Kind { PUSH, PULL_REQUEST, PULL_REQUEST_CLOSED }

    private static final String HEADS = "refs/heads/";
    private static final Pattern COMMIT = Pattern.compile("(?!0{40})[0-9a-f]{40}");

    /** Empty for a delivery that changes no branch and no pull request, such as of a tag or a deleted branch. */
    static Optional<Gen3GitEvent> ofGitHub(String event, JsonNode payload) {
        String repository = text(payload.path("repository").path("full_name"));
        if ("push".equals(event)) {
            return push(repository, payload, payload.path("head_commit"));
        }
        JsonNode pull = payload.path("pull_request");
        Kind kind = !"pull_request".equals(event) ? null : switch (text(payload.path("action"))) {
            case "opened", "reopened", "synchronize" -> Kind.PULL_REQUEST;
            case "closed" -> Kind.PULL_REQUEST_CLOSED;
            default -> null;
        };
        JsonNode head = pull.path("head");
        // The repository of the head is null once the fork is deleted.
        boolean fork = !repository.equals(text(head.path("repo").path("full_name")));
        return known(new Gen3GitEvent(kind, repository, text(head.path("ref")), text(head.path("sha")), null,
                JsonNodes.asText(pull.path("user").path("login"), null), text(pull.path("number")), fork));
    }

    static Optional<Gen3GitEvent> ofGitLab(String event, JsonNode payload) {
        String repository = text(payload.path("project").path("path_with_namespace"));
        if ("Push Hook".equals(event)) {
            String after = text(payload.path("after"));
            JsonNode last = payload.path("commits").valueStream()
                    .filter(commit -> after.equals(text(commit.path("id")))).findFirst()
                    .orElse(payload.path("head_commit"));
            return push(repository, payload, last);
        }
        JsonNode merge = payload.path("object_attributes");
        Kind kind = !"Merge Request Hook".equals(event) ? null : switch (text(merge.path("action"))) {
            case "open", "reopen" -> Kind.PULL_REQUEST;
            // An update without the commit before it changed the title or the like.
            case "update" -> merge.hasNonNull("oldrev") ? Kind.PULL_REQUEST : null;
            case "close", "merge" -> Kind.PULL_REQUEST_CLOSED;
            default -> null;
        };
        JsonNode commit = merge.path("last_commit");
        boolean fork = !text(merge.path("source_project_id")).equals(text(merge.path("target_project_id")));
        return known(new Gen3GitEvent(kind, repository, text(merge.path("source_branch")), text(commit.path("id")),
                JsonNodes.asText(commit.path("message"), null),
                JsonNodes.asText(commit.path("author").path("name"), null), text(merge.path("iid")), fork));
    }

    private static Optional<Gen3GitEvent> push(String repository, JsonNode payload, JsonNode commit) {
        String ref = text(payload.path("ref"));
        return ref.startsWith(HEADS) ? known(new Gen3GitEvent(Kind.PUSH, repository, ref.substring(HEADS.length()),
                text(payload.path("after")), JsonNodes.asText(commit.path("message"), null),
                JsonNodes.asText(commit.path("author").path("name"), null), null, false)) : Optional.empty();
    }

    /** Its texts become arguments of Git, and those of a deleted branch name no commit. */
    private static Optional<Gen3GitEvent> known(Gen3GitEvent event) {
        return Optional.of(event).filter(found -> found.kind != null && !found.repository.isEmpty()
                && !found.branch.isEmpty() && COMMIT.matcher(found.commit).matches()
                && (found.pullRequest == null || found.pullRequest.matches("[0-9]{1,16}")));
    }

    /** Whether an environment that tracks the branches of these patterns tracks {@code branch}. */
    static boolean tracks(List<String> patterns, String branch) {
        return patterns.stream().anyMatch(pattern -> !pattern.startsWith("!") && matches(pattern, branch))
                && patterns.stream().noneMatch(pattern -> pattern.startsWith("!")
                && matches(pattern.substring(1), branch));
    }

    private static boolean matches(String pattern, String branch) {
        return Pattern.matches("\\Q" + pattern.replace("*", "\\E.*\\Q") + "\\E", branch);
    }

    private static String text(JsonNode value) {
        return JsonNodes.asText(value, "");
    }
}
