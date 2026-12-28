package io.floci.aws.services.controlcatalog;

import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.JsonErrorResponseUtils;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

@Path("/")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class ControlCatalogController {
    private final ControlCatalogService controlCatalogService;
    private final ObjectMapper objectMapper;
    private final RegionResolver regionResolver;

    @Inject
    public ControlCatalogController(ControlCatalogService controlCatalogService,
                                    ObjectMapper objectMapper,
                                    RegionResolver regionResolver) {
        this.controlCatalogService = controlCatalogService;
        this.objectMapper = objectMapper;
        this.regionResolver = regionResolver;
    }

    @POST
    @Path("/get-control")
    public Response getControl(String body) {
        JsonNode request = readTree(body);
        return Response.ok(controlCatalogService.getControl(request, regionResolver.getRegion())).build();
    }

    @POST
    @Path("/list-controls")
    public Response listControls(@QueryParam("maxResults") String maxResults,
                                 @QueryParam("nextToken") String nextToken,
                                 String body) {
        return Response.ok(controlCatalogService.listControls(readTree(body), maxResults, nextToken, partition())).build();
    }

    @POST
    @Path("/domains")
    public Response listDomains(@QueryParam("maxResults") String maxResults,
                                @QueryParam("nextToken") String nextToken) {
        ObjectNode request = pageRequest(maxResults, nextToken);
        return Response.ok(ControlCatalogOntology.listDomains(request, partition())).build();
    }

    @POST
    @Path("/objectives")
    public Response listObjectives(@QueryParam("maxResults") String maxResults,
                                   @QueryParam("nextToken") String nextToken,
                                   String body) {
        ObjectNode request = pageRequest(maxResults, nextToken);
        request.set("ObjectiveFilter", readTree(body).get("ObjectiveFilter"));
        return Response.ok(ControlCatalogOntology.listObjectives(request, partition())).build();
    }

    @POST
    @Path("/common-controls")
    public Response listCommonControls(@QueryParam("maxResults") String maxResults,
                                       @QueryParam("nextToken") String nextToken,
                                       String body) {
        ObjectNode request = pageRequest(maxResults, nextToken);
        request.set("CommonControlFilter", readTree(body).get("CommonControlFilter"));
        return Response.ok(ControlCatalogOntology.listCommonControls(request, partition())).build();
    }

    /** The members the list operations carry in the query string. */
    private ObjectNode pageRequest(String maxResults, String nextToken) {
        ObjectNode request = objectMapper.createObjectNode();
        request.put("MaxResults", Pagination.parseMaxResults(maxResults, "ValidationException"));
        request.put("NextToken", nextToken);
        return request;
    }

    private String partition() {
        return AwsRegions.partitionFor(regionResolver.getRegion());
    }

    private JsonNode readTree(String body) {
        JsonNode request;
        try {
            request = objectMapper.readTree(body == null || body.isBlank() ? "{}" : body);
        } catch (Exception e) {
            throw new WebApplicationException(JsonErrorResponseUtils.createSerializationErrorResponse());
        }
        if (!request.isObject()) {
            throw new WebApplicationException(JsonErrorResponseUtils.createSerializationErrorResponse());
        }
        return request;
    }
}
