package io.floci.aws.services.iot;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.iot.model.IotThingGroup;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.PATCH;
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

/**
 * REST-JSON routes for CreateDynamicThingGroup, UpdateDynamicThingGroup and DeleteDynamicThingGroup.
 * The other thing group operations serve dynamic groups too. {@link IotDeviceManagementRouteFilter}
 * moves requests signed for IoT under this controller's internal prefix.
 */
@Path(IotDeviceManagementRouteFilter.INTERNAL_PREFIX + "/dynamic-thing-groups/{thingGroupName}")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class IotDynamicThingGroupController {

    private final IotService iotService;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;

    @Inject
    public IotDynamicThingGroupController(IotService iotService, RegionResolver regionResolver,
                                          ObjectMapper objectMapper) {
        this.iotService = iotService;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
    }

    @POST
    public Response createDynamicThingGroup(@Context HttpHeaders headers,
                                            @PathParam("thingGroupName") String thingGroupName, String body) {
        IotThingGroup group = iotService.createDynamicThingGroup(thingGroupName,
                IotRequestBody.read(objectMapper, body), regionResolver.resolveRegion(headers));
        return Response.ok(objectMapper.createObjectNode()
                .put("thingGroupName", group.getThingGroupName())
                .put("thingGroupArn", group.getThingGroupArn())
                .put("thingGroupId", group.getThingGroupId())
                .put("indexName", group.getIndexName())
                .put("queryString", group.getQueryString())
                .put("queryVersion", group.getQueryVersion())).build();
    }

    @PATCH
    public Response updateDynamicThingGroup(@Context HttpHeaders headers,
                                            @PathParam("thingGroupName") String thingGroupName, String body) {
        JsonNode request = IotRequestBody.read(objectMapper, body);
        Long expectedVersion = request.hasNonNull("expectedVersion")
                ? JsonNodes.asLong(request.path("expectedVersion"), 0L) : null;
        IotThingGroup group = iotService.updateDynamicThingGroup(thingGroupName, request, expectedVersion,
                regionResolver.resolveRegion(headers));
        return Response.ok(objectMapper.createObjectNode().put("version", group.getVersion())).build();
    }

    @DELETE
    @Consumes(MediaType.WILDCARD)
    public Response deleteDynamicThingGroup(@Context HttpHeaders headers,
                                            @PathParam("thingGroupName") String thingGroupName,
                                            @QueryParam("expectedVersion") Long expectedVersion) {
        iotService.deleteDynamicThingGroup(thingGroupName, expectedVersion, regionResolver.resolveRegion(headers));
        return Response.ok(objectMapper.createObjectNode()).build();
    }
}
