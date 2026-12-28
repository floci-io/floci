package io.floci.aws.services.codebuild;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.LinkSigner;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.codebuild.CodeBuildService.WebhookProject;
import io.floci.aws.services.codebuild.model.Build;
import io.floci.aws.services.codebuild.model.Project;
import io.floci.aws.services.codebuild.model.Webhook;
import jakarta.inject.Inject;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Receives what GitHub and GitHub Enterprise Server deliver to a webhook's payload URL and starts the build its filters
 * ask for. It stands in for CodeBuild's {@code /webhooks} endpoint under {@code /_floci}, which no S3 bucket can be
 * named, so it shadows no path-style object key.
 */
@Path(CodeBuildWebhookController.PATH)
@Produces(MediaType.APPLICATION_JSON)
public class CodeBuildWebhookController {

    static final String PATH = "/_floci/codebuild/webhooks";

    private static final Logger LOG = Logger.getLogger(CodeBuildWebhookController.class);
    private static final String SIGNATURE_PREFIX = "sha256=";
    private static final Set<String> GITHUB_SOURCES = Set.of("GITHUB", "GITHUB_ENTERPRISE");
    private static final List<String> DEFAULT_APPROVERS = List.of("GITHUB_ADMIN", "GITHUB_MAINTAIN", "GITHUB_WRITE");

    private final CodeBuildService codeBuild;
    private final ObjectMapper objectMapper;

    @Inject
    public CodeBuildWebhookController(CodeBuildService codeBuild, ObjectMapper objectMapper) {
        this.codeBuild = codeBuild;
        this.objectMapper = objectMapper;
    }

    @POST
    public Response receive(@QueryParam("t") String token, @HeaderParam("X-GitHub-Event") String eventName,
                            @HeaderParam("X-Hub-Signature-256") String signature,
                            @HeaderParam("User-Agent") String sender, byte[] body) {
        Optional<WebhookProject> found = codeBuild.webhookProject(token);
        if (found.isEmpty()) {
            return answer(404, "Webhook not found");
        }
        WebhookProject target = found.get();
        if (!GITHUB_SOURCES.contains(target.project().getSource().getType())) {
            return answer(400, "Only deliveries of GitHub and GitHub Enterprise Server are received");
        }
        String text = new String(body, StandardCharsets.UTF_8);
        if (!isSigned(signature, target.secret(), text)) {
            return answer(403, "The X-Hub-Signature-256 header does not match the webhook's secret");
        }
        JsonNode payload;
        try {
            payload = objectMapper.readTree(text);
        } catch (JacksonException e) {
            LOG.debugv("A delivery to the webhook of {0} is not JSON: {1}", target.project().getName(),
                    e.getMessage());
            return answer(400, "The payload is not JSON: set the webhook's content type to application/json");
        }
        Optional<WebhookEvent> event = WebhookEvent.of(eventName, payload);
        String refusal = event.isEmpty() ? "the event starts none"
                : refusal(target.project().getWebhook(), event.get());
        return refusal == null ? start(target, event.get(), sender) : answer(200, "No build started: " + refusal);
    }

    private static boolean isSigned(String signature, String secret, String body) {
        return signature != null && signature.startsWith(SIGNATURE_PREFIX)
                && new LinkSigner(secret.getBytes(StandardCharsets.UTF_8))
                        .verifies(signature.substring(SIGNATURE_PREFIX.length()), body);
    }

    /** Why the webhook starts no build on the event; null when it starts one. */
    private static String refusal(Webhook webhook, WebhookEvent event) {
        if (!WebhookFilters.pass(webhook, event)) {
            return "no filter group matches the event";
        }
        if (event.deletesReference()) {
            return "the push deletes the reference";
        }
        if (WebhookEvent.WORKFLOW_JOB_QUEUED.equals(event.type())) {
            return "Floci runs no GitHub Actions runner";
        }
        if ("BUILD_BATCH".equals(webhook.buildType())) {
            return "Floci runs no batch builds";
        }
        return event.isPullRequest() && needsApproval(webhook.pullRequestBuildPolicy(), event)
                ? "the pull request needs approval; set requiresCommentApproval to DISABLED to build it" : null;
    }

    /**
     * Whether the webhook's policy, by default the one for all pull requests, holds the build back. A delivery tells
     * no role of the contributor but the owner's, who administers the repository.
     */
    private static boolean needsApproval(Webhook.PullRequestBuildPolicy policy, WebhookEvent event) {
        String required = policy == null ? "ALL_PULL_REQUESTS" : policy.requiresCommentApproval();
        List<String> approvers = policy == null || policy.approverRoles() == null || policy.approverRoles().isEmpty()
                ? DEFAULT_APPROVERS : policy.approverRoles();
        return switch (required) {
            case "DISABLED" -> false;
            case "FORK_PULL_REQUESTS" -> event.comesFromFork()
                    && !(event.isOpenedByOwner() && approvers.contains("GITHUB_ADMIN"));
            default -> !(event.isOpenedByOwner() && approvers.contains("GITHUB_ADMIN"));
        };
    }

    private Response start(WebhookProject target, WebhookEvent event, String sender) {
        Project project = target.project();
        BuildTrigger trigger = new BuildTrigger(sender, event.commit().orElse(null), event.buildVariables());
        try {
            Build build = RequestScopes.callAs(target.account(), target.region(), () -> codeBuild.startWebhookBuild(
                    target.region(), target.account(), project.getName(), event.sourceVersion(), trigger));
            return Response.ok(Map.of("message", "Build started", "buildId", build.getId())).build();
        } catch (AwsException e) {
            LOG.warnv("The webhook of {0} could not start a build: {1}", project.getName(), e.getMessage());
            return answer(e.getHttpStatus(), e.getMessage());
        }
    }

    private static Response answer(int status, String message) {
        return Response.status(status).entity(Map.of("message", message)).build();
    }
}
