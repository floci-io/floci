package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.GitHubSignature;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.storage.AccountAwareStorageBackend.AccountEntry;
import io.floci.aws.services.amplifygen3.model.Gen3GitConnection;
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
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Receives what GitHub and GitLab deliver of the repositories of a connected account. */
@Path(Gen3GitWebhookController.PATH)
@Produces(MediaType.APPLICATION_JSON)
public class Gen3GitWebhookController {

    static final String PATH = "/_floci/amplifygen3/git-webhooks";

    private static final Logger LOG = Logger.getLogger(Gen3GitWebhookController.class);

    private final Gen3GitConnections connections;
    private final Gen3GitDeliveries deliveries;
    private final ObjectMapper objectMapper;

    @Inject
    public Gen3GitWebhookController(Gen3GitConnections connections, Gen3GitDeliveries deliveries,
                                    ObjectMapper objectMapper) {
        this.connections = connections;
        this.deliveries = deliveries;
        this.objectMapper = objectMapper;
    }

    @POST
    public Response receive(@QueryParam("t") String webhook, @HeaderParam("X-GitHub-Event") String gitHubEvent,
                            @HeaderParam("X-Hub-Signature-256") String signature,
                            @HeaderParam("X-Gitlab-Event") String gitLabEvent,
                            @HeaderParam("X-Gitlab-Token") String token, byte[] body) {
        Optional<AccountEntry<Gen3GitConnection>> found = connections.ofWebhook(webhook);
        if (found.isEmpty()) {
            return answer(404, "Webhook not found");
        }
        Gen3GitConnection connection = found.get().value();
        boolean github = Gen3GitConnection.GITHUB.equals(connection.provider());
        String text = new String(body, StandardCharsets.UTF_8);
        if (!(github ? GitHubSignature.verifies(signature, connection.secret(), text)
                : isSecret(token, connection.secret()))) {
            return answer(403, "The delivery does not have the webhook's secret");
        }
        JsonNode payload;
        try {
            payload = objectMapper.readTree(text);
        } catch (JacksonException e) {
            LOG.debugv("A delivery to the webhook of the {0} is not JSON: {1}", connection, e.getMessage());
            return answer(400, "The payload is not JSON: set the webhook's content type to application/json");
        }
        Optional<Gen3GitEvent> event = github ? Gen3GitEvent.ofGitHub(gitHubEvent, payload)
                : Gen3GitEvent.ofGitLab(gitLabEvent, payload);
        List<String> outcome = event.isEmpty() ? List.of() : RequestScopes.callAs(found.get().accountId(),
                connection.region(), () -> deliveries.receive(connection, event.get()));
        return answer(200, outcome.isEmpty() ? "No environment deploys the event" : String.join("; ", outcome));
    }

    private static boolean isSecret(String given, String secret) {
        return given != null && MessageDigest.isEqual(given.getBytes(StandardCharsets.UTF_8),
                secret.getBytes(StandardCharsets.UTF_8));
    }

    private static Response answer(int status, String message) {
        return Response.status(status).entity(Map.of("message", message)).build();
    }
}
