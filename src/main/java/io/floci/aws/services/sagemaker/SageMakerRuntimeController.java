package io.floci.aws.services.sagemaker;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.sagemaker.SageMakerRuntimeInvoker.Invocation;
import io.floci.aws.services.sagemaker.SageMakerRuntimeInvoker.Reply;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.util.Map;

@Path("/endpoints")
public class SageMakerRuntimeController {

    private final SageMakerRuntimeInvoker invoker;
    private final RegionResolver regionResolver;

    @Inject
    public SageMakerRuntimeController(SageMakerRuntimeInvoker invoker, RegionResolver regionResolver) {
        this.invoker = invoker;
        this.regionResolver = regionResolver;
    }

    @POST
    @Path("/{endpointName}/invocations")
    @Consumes(MediaType.WILDCARD)
    @Produces(MediaType.WILDCARD)
    public Response invoke(@PathParam("endpointName") String endpointName,
                           @HeaderParam("Content-Type") String contentType,
                           @HeaderParam("Accept") String accept,
                           @HeaderParam(SageMakerRuntimeInvoker.TARGET_MODEL_HEADER) String targetModel,
                           @Context HttpHeaders headers,
                           byte[] body) {
        try {
            Reply reply = invoker.invoke(regionResolver.getAccountId(), regionResolver.resolveRegion(headers),
                    endpointName, new Invocation(contentType, accept, targetModel, body));
            Response.ResponseBuilder out = Response.status(reply.statusCode()).entity(reply.body());
            if (reply.contentType() != null) {
                out.type(reply.contentType());
            }
            return out.build();
        } catch (SageMakerModelErrorException e) {
            return error(424, modelError(e));
        } catch (AwsException e) {
            return error(e.getHttpStatus(), Map.of("__type", e.getErrorCode(), "message", e.getMessage()));
        }
    }

    // SageMaker Runtime maps model-container 5xx responses to ModelError (HTTP 424).
    private static Map<String, Object> modelError(SageMakerModelErrorException e) {
        if (e.originalStatusCode() == null) {
            return Map.of("__type", "ModelError", "message", e.getMessage());
        }
        return Map.of("__type", "ModelError", "Message", e.getMessage(),
                "OriginalStatusCode", e.originalStatusCode(), "OriginalMessage", e.originalMessage());
    }

    private static Response error(int status, Map<String, Object> entity) {
        return Response.status(status).type(MediaType.APPLICATION_JSON).entity(entity).build();
    }
}
