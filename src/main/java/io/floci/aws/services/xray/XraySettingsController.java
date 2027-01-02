package io.floci.aws.services.xray;

import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.iam.IamActionRegistry;
import io.floci.aws.services.xray.model.XrayEncryption;
import io.floci.aws.services.xray.model.XrayGroup;
import io.floci.aws.services.xray.model.XrayResourcePolicy;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** The routes of what an account sets up in X-Ray: its groups, its encryption and its resource policies. */
@Path(XrayRouteFilter.INTERNAL_PREFIX)
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class XraySettingsController {

    private final XrayGroupService groups;
    private final XrayEncryptionService encryption;
    private final XrayResourcePolicyService policies;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;

    @Inject
    public XraySettingsController(XrayGroupService groups, XrayEncryptionService encryption,
                                  XrayResourcePolicyService policies, RegionResolver regionResolver,
                                  ObjectMapper objectMapper) {
        this.groups = groups;
        this.encryption = encryption;
        this.policies = policies;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
    }

    @POST
    @Path("/Groups")
    public Response getGroups(@Context HttpHeaders headers, String body) {
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode entries = response.putArray("Groups");
        groups.list(regionResolver.resolveRegion(headers)).forEach(group -> entries.add(groupNode(group)));
        return Response.ok(response).build();
    }

    @POST
    @Path("/CreateGroup")
    public Response createGroup(@Context HttpHeaders headers, String body) {
        return groupResponse(groups.create(read(body), regionResolver.resolveRegion(headers)));
    }

    @POST
    @Path("/GetGroup")
    public Response getGroup(@Context HttpHeaders headers, String body) {
        return groupResponse(groups.get(read(body), regionResolver.resolveRegion(headers)));
    }

    @POST
    @Path("/UpdateGroup")
    public Response updateGroup(@Context HttpHeaders headers, String body) {
        return groupResponse(groups.update(read(body), regionResolver.resolveRegion(headers)));
    }

    @POST
    @Path("/DeleteGroup")
    public Response deleteGroup(@Context HttpHeaders headers, String body) {
        groups.delete(read(body), regionResolver.resolveRegion(headers));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    @POST
    @Path("/EncryptionConfig")
    public Response getEncryptionConfig(@Context HttpHeaders headers, String body) {
        return encryptionResponse(encryption.get(regionResolver.resolveRegion(headers)), "ACTIVE");
    }

    @POST
    @Path("/PutEncryptionConfig")
    public Response putEncryptionConfig(@Context HttpHeaders headers, String body) {
        // The change is in effect at once; AWS's answer to the call that makes it says UPDATING.
        return encryptionResponse(encryption.put(read(body), regionResolver.resolveRegion(headers)), "UPDATING");
    }

    @POST
    @Path("/PutResourcePolicy")
    public Response putResourcePolicy(@Context HttpHeaders headers, @Context ContainerRequestContext request,
                                      String body) {
        // The operation the generated route table resolves the request to, whose action the new policy must still
        // allow.
        String operation = IamActionRegistry.routeOperation(XrayService.SERVICE, request)
                .orElseThrow(() -> new IllegalStateException("The generated route table routes no X-Ray operation to "
                        + request.getUriInfo().getPath()));
        ObjectNode response = objectMapper.createObjectNode();
        response.set("ResourcePolicy", policyNode(policies.put(operation, read(body),
                regionResolver.resolveRegion(headers))));
        return Response.ok(response).build();
    }

    @POST
    @Path("/ListResourcePolicies")
    public Response listResourcePolicies(@Context HttpHeaders headers, String body) {
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode entries = response.putArray("ResourcePolicies");
        policies.list(read(body), regionResolver.resolveRegion(headers))
                .forEach(policy -> entries.add(policyNode(policy)));
        return Response.ok(response).build();
    }

    @POST
    @Path("/DeleteResourcePolicy")
    public Response deleteResourcePolicy(@Context HttpHeaders headers, String body) {
        policies.delete(read(body), regionResolver.resolveRegion(headers));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response groupResponse(XrayGroup group) {
        ObjectNode response = objectMapper.createObjectNode();
        response.set("Group", groupNode(group));
        return Response.ok(response).build();
    }

    private ObjectNode groupNode(XrayGroup group) {
        ObjectNode node = objectMapper.createObjectNode().put("GroupName", group.name()).put("GroupARN", group.arn());
        if (group.filterExpression() != null) {
            node.put("FilterExpression", group.filterExpression());
        }
        node.putObject("InsightsConfiguration").put("InsightsEnabled", group.insightsEnabled())
                .put("NotificationsEnabled", group.notificationsEnabled());
        return node;
    }

    private Response encryptionResponse(XrayEncryption setting, String status) {
        ObjectNode response = objectMapper.createObjectNode();
        ObjectNode node = response.putObject("EncryptionConfig");
        if (setting.keyArn() != null) {
            node.put("KeyId", setting.keyArn());
        }
        node.put("Status", status).put("Type", setting.type());
        return Response.ok(response).build();
    }

    private ObjectNode policyNode(XrayResourcePolicy policy) {
        return objectMapper.createObjectNode().put("PolicyName", policy.name())
                .put("PolicyDocument", policy.document())
                .put("PolicyRevisionId", String.valueOf(policy.revision()))
                .put("LastUpdatedTime", EpochSeconds.fromInstant(policy.lastUpdated()));
    }

    private JsonNode read(String body) {
        return XrayRequests.read(objectMapper, body);
    }
}
