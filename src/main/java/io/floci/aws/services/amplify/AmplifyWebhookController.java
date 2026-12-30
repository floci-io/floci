package io.floci.aws.services.amplify;

import io.floci.aws.core.common.AwsException;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.util.Map;

/**
 * Starts the build of a webhook whose URL is called, which {@link AmplifySiteFilter} routes here. The caller signs
 * nothing: the token of the URL is what authorizes it. AWS documents no answer, so its form is Floci's own.
 */
@Path(AmplifySiteFilter.WEBHOOK_PATH)
@Produces(MediaType.APPLICATION_JSON)
public class AmplifyWebhookController {

    private static final String START_BUILD = "startbuild";

    private final AmplifyDeploymentService deployments;

    @Inject
    public AmplifyWebhookController(AmplifyDeploymentService deployments) {
        this.deployments = deployments;
    }

    @POST
    @Consumes(MediaType.WILDCARD)
    public Response call(@QueryParam("id") String id, @QueryParam("token") String token,
                         @QueryParam("operation") String operation) {
        if (id == null || token == null || !START_BUILD.equals(operation)) {
            throw new AwsException(AmplifyRequestShapes.BAD_REQUEST,
                    "The URL must have the id, the token and the operation startbuild.", 400);
        }
        String jobId = String.valueOf(deployments.startByWebhook(id, token).number());
        return Response.accepted(Map.of("jobId", jobId)).build();
    }
}
