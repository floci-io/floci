package io.floci.aws.services.apigateway;

import jakarta.inject.Inject;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HEAD;
import jakarta.ws.rs.OPTIONS;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;

/**
 * LocalStack-compatible execute endpoint for deployed REST APIs.
 *
 * <p>Supports the alternative URL format used by LocalStack and compatible tooling:
 * {@code /restapis/{apiId}/{stageName}/_user_request_/{proxy+}}
 *
 * <p>This is equivalent to the standard execute-api path:
 * {@code /execute-api/{apiId}/{stageName}/{proxy+}}
 */
@Path("/restapis/{apiId}/{stageName}/_user_request_")
@Produces(MediaType.WILDCARD)
public class ApiGatewayUserRequestController {

    private final ApiGatewayExecuteController executeController;

    @Inject
    public ApiGatewayUserRequestController(ApiGatewayExecuteController executeController) {
        this.executeController = executeController;
    }

    @GET
    @Path("/{proxy: .*}")
    public Response handleGet(@Context HttpHeaders headers, @Context UriInfo uriInfo,
                              @PathParam("apiId") String apiId,
                              @PathParam("stageName") String stageName,
                              @PathParam("proxy") String proxy) {
        return executeController.dispatch("GET", apiId, stageName, proxy, headers, uriInfo, null);
    }

    /**
     * Dispatched as {@code HEAD}, which is how the REST API's own method lookup then matches a
     * {@code HEAD} method on the resource. Without a handler of its own JAX-RS answers it through
     * {@code @GET}, which reports it as {@code GET}.
     */
    @HEAD
    @Path("/{proxy: .*}")
    public Response handleHead(@Context HttpHeaders headers, @Context UriInfo uriInfo,
                               @PathParam("apiId") String apiId,
                               @PathParam("stageName") String stageName,
                               @PathParam("proxy") String proxy) {
        return executeController.dispatch("HEAD", apiId, stageName, proxy, headers, uriInfo, null);
    }

    @POST
    @Path("/{proxy: .*}")
    public Response handlePost(@Context HttpHeaders headers, @Context UriInfo uriInfo,
                               @PathParam("apiId") String apiId,
                               @PathParam("stageName") String stageName,
                               @PathParam("proxy") String proxy,
                               byte[] body) {
        return executeController.dispatch("POST", apiId, stageName, proxy, headers, uriInfo, body);
    }

    @PUT
    @Path("/{proxy: .*}")
    public Response handlePut(@Context HttpHeaders headers, @Context UriInfo uriInfo,
                              @PathParam("apiId") String apiId,
                              @PathParam("stageName") String stageName,
                              @PathParam("proxy") String proxy,
                              byte[] body) {
        return executeController.dispatch("PUT", apiId, stageName, proxy, headers, uriInfo, body);
    }

    @DELETE
    @Path("/{proxy: .*}")
    public Response handleDelete(@Context HttpHeaders headers, @Context UriInfo uriInfo,
                                 @PathParam("apiId") String apiId,
                                 @PathParam("stageName") String stageName,
                                 @PathParam("proxy") String proxy,
                                 byte[] body) {
        return executeController.dispatch("DELETE", apiId, stageName, proxy, headers, uriInfo, body);
    }

    @PATCH
    @Path("/{proxy: .*}")
    public Response handlePatch(@Context HttpHeaders headers, @Context UriInfo uriInfo,
                                @PathParam("apiId") String apiId,
                                @PathParam("stageName") String stageName,
                                @PathParam("proxy") String proxy,
                                byte[] body) {
        return executeController.dispatch("PATCH", apiId, stageName, proxy, headers, uriInfo, body);
    }

    @OPTIONS
    @Path("/{proxy: .*}")
    public Response handleOptions(@Context HttpHeaders headers, @Context UriInfo uriInfo,
                                  @PathParam("apiId") String apiId,
                                  @PathParam("stageName") String stageName,
                                  @PathParam("proxy") String proxy,
                                  byte[] body) {
        return executeController.dispatch("OPTIONS", apiId, stageName, proxy, headers, uriInfo, body);
    }
}
