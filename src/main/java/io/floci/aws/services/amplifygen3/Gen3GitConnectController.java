package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.Html;
import io.floci.aws.services.amplifygen3.Gen3GitConnections.Authorization;
import io.floci.aws.services.amplifygen3.Gen3GitProvider.GitProviderException;
import io.floci.aws.services.amplifygen3.model.Gen3GitConnection;
import io.smallrye.common.annotation.RunOnVirtualThread;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.FormParam;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.util.Optional;

/** The page {@code StartAuthorizationFlow} leads to, in the place of the Git provider's own. */
@Path(Gen3GitConnections.PATH)
@RunOnVirtualThread
public class Gen3GitConnectController {

    private final Gen3GitConnections connections;

    @Inject
    public Gen3GitConnectController(Gen3GitConnections connections) {
        this.connections = connections;
    }

    @GET
    public Response ask(@QueryParam("state") String state) {
        return connections.authorization(state).map(authorization -> form(200, authorization, null))
                .orElseGet(Gen3GitConnectController::expired);
    }

    @POST
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    public Response connect(@QueryParam("state") String state, @FormParam("token") String token,
                            @FormParam("organization") String organization) {
        Optional<Authorization> begun = connections.authorization(state);
        if (begun.isEmpty()) {
            return expired();
        }
        // It becomes a header of the requests to the provider.
        if (token == null || !token.strip().matches("[\\x21-\\x7e]+")) {
            return form(400, begun.get(), "Enter an access token.");
        }
        try {
            return connections.connect(state, begun.get(), token.strip(), organization)
                    .map(connection -> connected(connection, begun.get().redirectUrl()))
                    .orElseGet(Gen3GitConnectController::expired);
        } catch (GitProviderException e) {
            return form(403, begun.get(), e.getMessage());
        }
    }

    /** The one place that shows the webhook's secret. */
    private Response connected(Gen3GitConnection connection, String next) {
        boolean github = Gen3GitConnection.GITHUB.equals(connection.provider());
        return Gen3SignIn.page(200, connection.owner() + " is connected",
                "<p>To deploy pushes and " + (github ? "pull" : "merge") + " requests, add a webhook to the repository"
                        + " for these events" + (github ? ", with the content type application/json" : "") + ".</p>\n"
                        + "<p>URL: <code>" + Html.escape(connections.payloadUrl(connection)) + "</code></p>\n"
                        + "<p>" + (github ? "Secret" : "Secret token") + ": <code>" + Html.escape(connection.secret())
                        + "</code></p>\n<p><a href=\"" + Html.escape(next) + "\">Continue</a></p>");
    }

    private static Response expired() {
        return Gen3SignIn.page(400, "The link has expired", "<p>Start to connect the account again.</p>");
    }

    /** It is sent to its own URL, which has the state. */
    private static Response form(int status, Authorization authorization, String problem) {
        boolean github = Gen3GitConnection.GITHUB.equals(authorization.provider());
        return Gen3SignIn.page(status, "Connect a " + (github ? "GitHub" : "GitLab") + " account",
                (problem == null ? "" : "<p>" + Html.escape(problem) + "</p>\n")
                        + "<p>" + (github ? "The access token needs to read the contents and metadata of the"
                        + " repositories."
                        : "The access token needs the scopes read_api and read_repository.") + "</p>\n"
                        + "<form method=\"post\"><p><label>Access token <input type=\"password\" name=\"token\""
                        + " autocomplete=\"off\" autofocus></label></p>\n"
                        + (github ? "<p><label>Organization, unless it is your own account"
                        + " <input name=\"organization\"></label></p>\n" : "")
                        + "<button>Connect</button></form>");
    }
}
