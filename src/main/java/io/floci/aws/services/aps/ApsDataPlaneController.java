package io.floci.aws.services.aps;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.aps.model.PrometheusWorkspace;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import jakarta.inject.Inject;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HEAD;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;

import java.io.InputStream;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Serves a workspace's Prometheus-compatible APIs, the ones AWS documents in the AMP user guide and
 * the vendored API table lists, by forwarding each to Cortex as the workspace's tenant.
 *
 * <p>{@link ApsDataPlaneRouteFilter} moves a request signed for {@code aps} onto this controller's
 * internal prefix. The workspace must exist in the caller's account and region, or the request is
 * answered with the control plane's {@code ResourceNotFoundException} (404), as AMP's onboarding
 * guide describes a wrong workspace id in the URL being answered with Not Found. A method the table
 * does not list for the path is answered with 405 and the methods it does list; only the routes the
 * table lists reach Cortex, so none of Cortex's own administration endpoints can be called through
 * Floci.
 *
 * <p>The tenant is {@code <accountId>_<workspaceId>}, the {@code user} AMP's troubleshooting guide
 * shows a workspace's samples being ingested for.
 *
 * <p>The query goes to Cortex as the client sent it, read from the Vert.x request: once the route filter has
 * moved the request, RESTEasy keeps its query decoded, so a {@code %26} or {@code %2B} in a PromQL expression would
 * otherwise reach Cortex as a separator or a space.
 */
@Path(ApsDataPlaneRouteFilter.INTERNAL_PREFIX + "/workspaces/{workspaceId}/{route: .+}")
public class ApsDataPlaneController {

    private static final String WORKSPACES = "/workspaces/";

    private final ApsService service;
    private final RegionResolver regionResolver;
    private final CortexSidecarClient cortex;
    private final ApsPrometheusApis apis;
    private final Supplier<String> rawQuery;

    @Inject
    public ApsDataPlaneController(ApsService service, RegionResolver regionResolver, CortexSidecarClient cortex,
                                  CurrentVertxRequest currentVertxRequest) {
        this(service, regionResolver, cortex, ApsPrometheusApis.table(),
                () -> currentVertxRequest.getCurrent().request().query());
    }

    /** Reads the current request's query string, as the client sent it or null for none, from {@code rawQuery}. */
    ApsDataPlaneController(ApsService service, RegionResolver regionResolver, CortexSidecarClient cortex,
                           ApsPrometheusApis apis, Supplier<String> rawQuery) {
        this.service = service;
        this.regionResolver = regionResolver;
        this.cortex = cortex;
        this.apis = apis;
        this.rawQuery = rawQuery;
    }

    @GET
    public Response get(@PathParam("workspaceId") String workspaceId, @Context HttpHeaders headers,
                        @Context UriInfo uriInfo) {
        return serve("GET", workspaceId, headers, uriInfo, null);
    }

    /** Answered from the table, which lists no HEAD, rather than by JAX-RS running the GET for it. */
    @HEAD
    public Response head(@PathParam("workspaceId") String workspaceId, @Context HttpHeaders headers,
                         @Context UriInfo uriInfo) {
        return serve("HEAD", workspaceId, headers, uriInfo, null);
    }

    @POST
    public Response post(@PathParam("workspaceId") String workspaceId, @Context HttpHeaders headers,
                         @Context UriInfo uriInfo, InputStream body) {
        return serve("POST", workspaceId, headers, uriInfo, body);
    }

    @PUT
    public Response put(@PathParam("workspaceId") String workspaceId, @Context HttpHeaders headers,
                        @Context UriInfo uriInfo, InputStream body) {
        return serve("PUT", workspaceId, headers, uriInfo, body);
    }

    @PATCH
    public Response patch(@PathParam("workspaceId") String workspaceId, @Context HttpHeaders headers,
                          @Context UriInfo uriInfo, InputStream body) {
        return serve("PATCH", workspaceId, headers, uriInfo, body);
    }

    @DELETE
    public Response delete(@PathParam("workspaceId") String workspaceId, @Context HttpHeaders headers,
                           @Context UriInfo uriInfo) {
        return serve("DELETE", workspaceId, headers, uriInfo, null);
    }

    private Response serve(String method, String workspaceId, HttpHeaders headers, UriInfo uriInfo,
                           InputStream body) {
        // The request's own Region, from its signature or, presigned, its X-Amz-Credential.
        String region = regionResolver.getRegion();
        PrometheusWorkspace workspace = service.describeWorkspace(region, workspaceId);
        String routed = uriInfo.getPath().startsWith("/") ? uriInfo.getPath() : "/" + uriInfo.getPath();
        // The path the route filter moved, as the client sent it: /workspaces/<id>/...
        String path = routed.substring(ApsDataPlaneRouteFilter.INTERNAL_PREFIX.length());
        Optional<ApsPrometheusApis.Route> route = apis.route(method, path);
        if (route.isEmpty()) {
            Set<String> allowed = apis.methods(path);
            if (allowed.isEmpty()) {
                // Only a request sent straight to the internal prefix gets here with a path no API is served on.
                return Response.status(Response.Status.NOT_FOUND).build();
            }
            return Response.status(Response.Status.METHOD_NOT_ALLOWED).header("Allow", String.join(", ", allowed))
                    .build();
        }
        String tenant = ApsService.tenant(AwsArnUtils.parse(workspace.getArn()).accountId(),
                workspace.getWorkspaceId());
        String below = path.substring(path.indexOf('/', WORKSPACES.length()) + 1);
        // Only a Cortex that holds every workspace's rules and alert manager is sent the request: one started for it,
        // or replacing one that stopped, is handed them first.
        CortexSidecarClient.Reply reply = cortex.forward(service::syncedCortex, tenant, method, below, rawQuery.get(),
                name -> requestHeader(headers, name), body);
        Response.ResponseBuilder response = Response.status(reply.status()).entity(reply.body());
        for (Map.Entry<String, List<String>> header : reply.headers().entrySet()) {
            for (String value : header.getValue()) {
                response.header(header.getKey(), value);
            }
        }
        return response.build();
    }

    private static List<String> requestHeader(HttpHeaders headers, String name) {
        List<String> values = headers.getRequestHeader(name);
        return values == null ? List.of() : values;
    }
}
