package io.floci.aws.services.ses;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.ses.model.MultiRegionEndpoint;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;

import static io.floci.aws.services.ses.SesV2Json.parseTagsArray;
import static io.floci.aws.services.ses.SesV2Json.putTimestamp;
import static io.floci.aws.services.ses.SesV2Json.readOptionBody;

/** SES V2 multi-region endpoints ({@code /v2/email/multi-region-endpoints}). */
@Path("/v2/email/multi-region-endpoints")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class SesMultiRegionEndpointController {

    private final SesMultiRegionEndpointService endpointService;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;

    @Inject
    public SesMultiRegionEndpointController(SesMultiRegionEndpointService endpointService,
                                            RegionResolver regionResolver, ObjectMapper objectMapper) {
        this.endpointService = endpointService;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
    }

    @POST
    public Response createMultiRegionEndpoint(@Context HttpHeaders headers, String body) {
        JsonNode request = readOptionBody(objectMapper, body);
        SesV2RequestShapes.check("CreateMultiRegionEndpoint", request);
        // Tags are left to SesTags, whose messages SES gives on every create that takes them.
        ObjectNode untagged = objectMapper.createObjectNode();
        untagged.set("EndpointName", request.get("EndpointName"));
        untagged.set("Details", request.get("Details"));
        SesMultiRegionEndpointRequestShapes.check("CreateMultiRegionEndpoint", untagged);
        List<String> routeRegions = new ArrayList<>();
        for (JsonNode route : request.path("Details").path("RoutesDetails")) {
            routeRegions.add(JsonNodes.asText(route.path("Region")));
        }
        MultiRegionEndpoint endpoint = endpointService.create(JsonNodes.asText(request.path("EndpointName")),
                routeRegions, parseTagsArray(request.path("Tags")), regionResolver.resolveRegion(headers));
        ObjectNode result = objectMapper.createObjectNode();
        result.put("EndpointId", endpoint.endpointId());
        result.put("Status", "CREATING");
        return Response.ok(result).build();
    }

    @GET
    public Response listMultiRegionEndpoints(@Context HttpHeaders headers, @QueryParam("PageSize") String pageSize,
                                             @QueryParam("NextToken") String nextToken) {
        PaginatedResult<MultiRegionEndpoint> page = endpointService.list(regionResolver.resolveRegion(headers),
                SesListPaging.parseQueryPageSize(pageSize), nextToken);
        ObjectNode result = objectMapper.createObjectNode();
        ArrayNode endpoints = result.putArray("MultiRegionEndpoints");
        for (MultiRegionEndpoint endpoint : page.items()) {
            ObjectNode item = endpointJson(endpoint);
            ArrayNode regions = item.putArray("Regions");
            endpoint.regions().forEach(regions::add);
            endpoints.add(item);
        }
        result.put("NextToken", page.nextToken());
        return Response.ok(result).build();
    }

    @GET
    @Path("/{endpointName}")
    public Response getMultiRegionEndpoint(@Context HttpHeaders headers,
                                           @PathParam("endpointName") String endpointName) {
        checkName("GetMultiRegionEndpoint", endpointName);
        MultiRegionEndpoint endpoint = endpointService.get(endpointName, regionResolver.resolveRegion(headers));
        ObjectNode result = endpointJson(endpoint);
        ArrayNode routes = result.putArray("Routes");
        endpoint.regions().forEach(region -> routes.addObject().put("Region", region));
        return Response.ok(result).build();
    }

    @DELETE
    @Path("/{endpointName}")
    public Response deleteMultiRegionEndpoint(@Context HttpHeaders headers,
                                              @PathParam("endpointName") String endpointName) {
        checkName("DeleteMultiRegionEndpoint", endpointName);
        endpointService.delete(endpointName, regionResolver.resolveRegion(headers));
        // SES declares a status here and answers null.
        return Response.ok(objectMapper.createObjectNode().putNull("Status")).build();
    }

    private void checkName(String operation, String endpointName) {
        SesMultiRegionEndpointRequestShapes.check(operation,
                objectMapper.createObjectNode().put("EndpointName", endpointName));
    }

    /** What the read and the list both tell of an endpoint. Nothing changes one but its tags. */
    private ObjectNode endpointJson(MultiRegionEndpoint endpoint) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("EndpointName", endpoint.endpointName());
        node.put("EndpointId", endpoint.endpointId());
        node.put("Status", "READY");
        putTimestamp(node, "CreatedTimestamp", endpoint.createdTimestamp());
        putTimestamp(node, "LastUpdatedTimestamp", endpoint.createdTimestamp());
        return node;
    }
}
