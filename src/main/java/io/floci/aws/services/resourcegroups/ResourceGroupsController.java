package io.floci.aws.services.resourcegroups;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.services.resourcegroups.model.ResourceGroup;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Path(ResourceGroupsRouteFilter.INTERNAL_PREFIX)
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
public class ResourceGroupsController {
    private final ResourceGroupsService service;
    private final RegionResolver regions;
    private final RequestContext context;
    private final ObjectMapper mapper;

    @Inject
    public ResourceGroupsController(ResourceGroupsService service, RegionResolver regions,
                                    RequestContext context, ObjectMapper mapper) {
        this.service = service;
        this.regions = regions;
        this.context = context;
        this.mapper = mapper;
    }

    @POST
    @Path("/groups")
    public Response createGroup(@Context HttpHeaders headers, String body) {
        ResourceGroup group = service.create(regions.resolveRegion(headers), context.getAccountId(), parse(body));
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("Group", groupMetadata(group));
        response.put("Tags", group.tags());
        if (group.resourceQuery() != null) {
            response.put("ResourceQuery", group.resourceQuery());
        } else {
            response.put("GroupConfiguration", groupConfiguration(group));
        }
        return Response.ok(response).build();
    }

    @POST
    @Path("/groups-list")
    public Response listGroups(@Context HttpHeaders headers, @QueryParam("maxResults") String maxResults,
                               @QueryParam("nextToken") String nextToken, String body) {
        ResourceGroupsService.GroupPage page = service.groups(regions.resolveRegion(headers), context.getAccountId(),
                parse(body), maxResults, nextToken);
        List<Map<String, Object>> identifiers = page.groups().stream().map(group -> {
            Map<String, Object> identifier = new LinkedHashMap<>();
            identifier.put("GroupName", group.name());
            identifier.put("GroupArn", group.arn());
            if (group.description() != null) {
                identifier.put("Description", group.description());
            }
            return identifier;
        }).toList();
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("GroupIdentifiers", identifiers);
        response.put("Groups", page.groups().stream().map(this::groupMetadata).toList());
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    @POST
    @Path("/get-group-query")
    public Response getGroupQuery(@Context HttpHeaders headers, String body) {
        return groupQuery(service.query(regions.resolveRegion(headers), context.getAccountId(), parse(body)));
    }

    @POST
    @Path("/get-group")
    public Response getGroup(@Context HttpHeaders headers, String body) {
        return Response.ok(Map.of("Group", groupMetadata(
                service.get(regions.resolveRegion(headers), context.getAccountId(), parse(body))))).build();
    }

    @POST
    @Path("/delete-group")
    public Response deleteGroup(@Context HttpHeaders headers, String body) {
        return Response.ok(Map.of("Group", groupMetadata(
                service.delete(regions.resolveRegion(headers), context.getAccountId(), parse(body))))).build();
    }

    @POST
    @Path("/group-resources")
    public Response groupResources(@Context HttpHeaders headers, String body) {
        return Response.ok(service.add(regions.resolveRegion(headers), context.getAccountId(), parse(body))).build();
    }

    @POST
    @Path("/list-group-resources")
    public Response listGroupResources(@Context HttpHeaders headers, String body) {
        return Response.ok(service.list(regions.resolveRegion(headers), context.getAccountId(), parse(body))).build();
    }

    @POST
    @Path("/update-group")
    public Response updateGroup(@Context HttpHeaders headers, String body) {
        return Response.ok(Map.of("Group", groupMetadata(
                service.update(regions.resolveRegion(headers), context.getAccountId(), parse(body))))).build();
    }

    @POST
    @Path("/update-group-query")
    public Response updateGroupQuery(@Context HttpHeaders headers, String body) {
        return groupQuery(service.updateQuery(regions.resolveRegion(headers), context.getAccountId(), parse(body)));
    }

    @POST
    @Path("/get-group-configuration")
    public Response getGroupConfiguration(@Context HttpHeaders headers, String body) {
        ResourceGroup group = service.configured(regions.resolveRegion(headers), context.getAccountId(), parse(body));
        return Response.ok(Map.of("GroupConfiguration", groupConfiguration(group))).build();
    }

    @POST
    @Path("/put-group-configuration")
    public Response putGroupConfiguration(@Context HttpHeaders headers, String body) {
        service.putConfiguration(regions.resolveRegion(headers), context.getAccountId(), parse(body));
        return Response.accepted().build();
    }

    @POST
    @Path("/ungroup-resources")
    public Response ungroupResources(@Context HttpHeaders headers, String body) {
        return Response.ok(service.remove(regions.resolveRegion(headers), context.getAccountId(), parse(body))).build();
    }

    @POST
    @Path("/resources/search")
    public Response searchResources(@Context HttpHeaders headers, String body) {
        return Response.ok(service.search(regions.resolveRegion(headers), context.getAccountId(), parse(body))).build();
    }

    @GET
    @Path("/resources/{groupArn:.+}/tags")
    public Response getTags(@Context HttpHeaders headers, @PathParam("groupArn") String arn) {
        Map<String, String> tags = service.groupTags(regions.resolveRegion(headers), context.getAccountId(),
                withArn(mapper.createObjectNode(), arn));
        return Response.ok(Map.of("Arn", arn, "Tags", tags)).build();
    }

    @PUT
    @Path("/resources/{groupArn:.+}/tags")
    public Response tag(@Context HttpHeaders headers, @PathParam("groupArn") String arn, String body) {
        Map<String, String> tags = service.tag(regions.resolveRegion(headers), context.getAccountId(),
                withArn(parse(body), arn));
        return Response.ok(Map.of("Arn", arn, "Tags", tags)).build();
    }

    @PATCH
    @Path("/resources/{groupArn:.+}/tags")
    public Response untag(@Context HttpHeaders headers, @PathParam("groupArn") String arn, String body) {
        List<String> keys = service.untag(regions.resolveRegion(headers), context.getAccountId(),
                withArn(parse(body), arn));
        return Response.ok(Map.of("Arn", arn, "Keys", keys)).build();
    }

    @POST
    @Path("/get-account-settings")
    public Response getAccountSettings() {
        return accountSettings();
    }

    @POST
    @Path("/update-account-settings")
    public Response updateAccountSettings(String body) {
        service.updateAccountSettings(parse(body));
        return accountSettings();
    }

    private static Response accountSettings() {
        return Response.ok(Map.of("AccountSettings", Map.of("GroupLifecycleEventsDesiredStatus", "INACTIVE",
                "GroupLifecycleEventsStatus", "INACTIVE"))).build();
    }

    private static Response groupQuery(ResourceGroup group) {
        return Response.ok(Map.of("GroupQuery",
                Map.of("GroupName", group.name(), "ResourceQuery", group.resourceQuery()))).build();
    }

    private static Map<String, Object> groupConfiguration(ResourceGroup group) {
        return Map.of("Configuration", group.configuration(), "Status", "UPDATE_COMPLETE");
    }

    /** The request with the ARN its path carries, so that the ARN is checked with the members of the body. */
    private static JsonNode withArn(JsonNode request, String arn) {
        return request instanceof ObjectNode object ? object.put("Arn", arn) : request;
    }

    private Map<String, Object> groupMetadata(ResourceGroup group) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("GroupArn", group.arn());
        result.put("Name", group.name());
        if (group.description() != null) {
            result.put("Description", group.description());
        }
        return result;
    }

    private JsonNode parse(String body) {
        try {
            return mapper.readTree(body == null || body.isBlank() ? "{}" : body);
        } catch (JacksonException error) {
            throw new AwsException("BadRequestException", "The request must contain a JSON object.", 400);
        }
    }
}
