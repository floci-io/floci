package io.floci.aws.services.ram;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.organizations.OrganizationsService;
import io.floci.aws.services.ram.model.PrincipalAssociation;
import io.floci.aws.services.ram.model.ResourceShare;
import io.floci.aws.services.ram.model.ResourceShareAssociation;
import io.floci.aws.services.ram.model.ResourceShareInvitation;
import io.floci.aws.services.ram.model.SharePermission;
import io.floci.aws.services.ram.model.SharedResource;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * AWS Resource Access Manager (Smithy restJson1).
 *
 * <p>Serves the RAM calls AWS Landing Zone Accelerator makes: the organization-sharing opt-in
 * plus the share reads of the Custom::GetResourceShare / Custom::GetResourceShareItem Lambdas.
 * The literal paths take JAX-RS precedence over S3's {@code /{bucket}} template route, so no
 * extra routing wiring is needed, but any RAM path missing here falls through to S3 and
 * produces an XML error a restJson1 client cannot parse.
 */
@Path("/")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class RamController {

    private final RamService service;
    private final ObjectMapper objectMapper;
    private final ObjectReader requestReader;
    private final RegionResolver regionResolver;
    private final OrganizationsService organizationsService;
    private final IamService iamService;

    @Inject
    public RamController(RamService service, ObjectMapper objectMapper, RegionResolver regionResolver,
                         OrganizationsService organizationsService, IamService iamService) {
        this.service = service;
        this.objectMapper = objectMapper;
        this.requestReader = objectMapper.reader()
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        this.regionResolver = regionResolver;
        this.organizationsService = organizationsService;
        this.iamService = iamService;
    }

    @POST
    @Path("/enablesharingwithawsorganization")
    @Consumes(MediaType.WILDCARD)
    public Response enableSharingWithAwsOrganization() {
        String callerAccountId = regionResolver.getAccountId();
        organizationsService.enableAWSServiceAccess(callerAccountId, ServicePrincipals.of("ram"));
        iamService.ensureServiceLinkedRole(ServicePrincipals.of("ram"), null,
                "Allows AWS Resource Access Manager to access AWS Organizations on your behalf.");
        ObjectNode response = objectMapper.createObjectNode();
        response.put("returnValue", service.enableSharingWithAwsOrganization(regionResolver.getAccountId()));
        return Response.ok(response).build();
    }

    @POST
    @Path("/createresourceshare")
    @Consumes(MediaType.WILDCARD)
    public Response createResourceShare(@Context HttpHeaders headers, String body) {
        JsonNode request = readTree(body);
        String name = JsonNodes.asText(request.path("name"));
        boolean allowExternalPrincipals = JsonNodes.asBoolean(request.path("allowExternalPrincipals"), false);
        ResourceShare share = service.createResourceShare(
                name,
                stringList(request.path("principals")),
                stringList(request.path("resourceArns")),
                allowExternalPrincipals,
                regionResolver.resolveRegion(headers),
                regionResolver.getAccountId(),
                tagMap(request.path("tags")));

        ObjectNode response = objectMapper.createObjectNode();
        response.set("resourceShare", shareNode(share));
        return Response.ok(response).build();
    }

    @POST
    @Path("/getresourceshares")
    @Consumes(MediaType.WILDCARD)
    public Response getResourceShares(String body) {
        JsonNode request = readTree(body);
        String resourceOwner = request.hasNonNull("resourceOwner")
                ? JsonNodes.asText(request.path("resourceOwner")) : null;
        PaginatedResult<ResourceShare> page = service.getResourceSharesPage(
                regionResolver.getAccountId(),
                resourceOwner,
                request.hasNonNull("name") ? JsonNodes.asText(request.path("name")) : null,
                stringList(request.path("resourceShareArns")),
                request.hasNonNull("resourceShareStatus")
                        ? JsonNodes.asText(request.path("resourceShareStatus")) : null,
                regionResolver.getRegion(),
                Pagination.parseMaxResults(request, "maxResults", "InvalidParameterException"),
                Pagination.parseNextToken(request, "nextToken", "InvalidNextTokenException"));

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode array = objectMapper.createArrayNode();
        page.items().forEach(share -> array.add(shareNode(share)));
        response.set("resourceShares", array);
        if (page.nextToken() != null) {
            response.put("nextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    @DELETE
    @Path("/deleteresourceshare")
    @Consumes(MediaType.WILDCARD)
    public Response deleteResourceShare(@QueryParam("resourceShareArn") String resourceShareArn,
                                        @QueryParam("clientToken") String clientToken) {
        service.deleteResourceShare(resourceShareArn, regionResolver.getAccountId(), regionResolver.getRegion());

        ObjectNode response = objectMapper.createObjectNode();
        response.put("returnValue", true);
        // The response models clientToken; AWS echoes what the caller sent so a retry can be
        // correlated with the original request.
        if (clientToken != null) {
            response.put("clientToken", clientToken);
        }
        return Response.ok(response).build();
    }

    @POST
    @Path("/updateresourceshare")
    @Consumes(MediaType.WILDCARD)
    public Response updateResourceShare(String body) {
        JsonNode request = readTree(body);
        ResourceShare updated = service.updateResourceShare(
                JsonNodes.asText(request.path("resourceShareArn")),
                request.hasNonNull("name") ? JsonNodes.asText(request.path("name")) : null,
                request.hasNonNull("allowExternalPrincipals")
                        ? JsonNodes.asBoolean(request.path("allowExternalPrincipals"), false) : null,
                regionResolver.getAccountId(), regionResolver.getRegion());

        ObjectNode response = objectMapper.createObjectNode();
        response.set("resourceShare", shareNode(updated));
        return Response.ok(response).build();
    }

    @POST
    @Path("/associateresourceshare")
    @Consumes(MediaType.WILDCARD)
    public Response associateResourceShare(String body) {
        JsonNode request = readTree(body);
        String resourceShareArn = JsonNodes.asText(request.path("resourceShareArn"));
        List<String> resourceArns = stringList(request.path("resourceArns"));
        List<String> principals = stringList(request.path("principals"));
        ResourceShare updated = service.associateResourceShare(
                resourceShareArn, resourceArns, principals, regionResolver.getAccountId(),
                regionResolver.getRegion());

        ObjectNode response = objectMapper.createObjectNode();
        response.set("resourceShareAssociations",
                associationArray(updated, resourceArns, principals, "ASSOCIATED"));
        return Response.ok(response).build();
    }

    @POST
    @Path("/disassociateresourceshare")
    @Consumes(MediaType.WILDCARD)
    public Response disassociateResourceShare(String body) {
        JsonNode request = readTree(body);
        String resourceShareArn = JsonNodes.asText(request.path("resourceShareArn"));
        List<String> resourceArns = stringList(request.path("resourceArns"));
        List<String> principals = stringList(request.path("principals"));
        ResourceShare updated = service.disassociateResourceShare(
                resourceShareArn, resourceArns, principals, regionResolver.getAccountId(),
                regionResolver.getRegion());

        ObjectNode response = objectMapper.createObjectNode();
        response.set("resourceShareAssociations",
                associationArray(updated, resourceArns, principals, "DISASSOCIATED"));
        return Response.ok(response).build();
    }

    @POST
    @Path("/getresourceshareassociations")
    @Consumes(MediaType.WILDCARD)
    public Response getResourceShareAssociations(String body) {
        JsonNode request = readTree(body);
        JsonNode maxResultsNode = request.get("maxResults");
        Integer maxResults = null;
        if (maxResultsNode != null && !maxResultsNode.isNull()) {
            if (!maxResultsNode.isIntegralNumber() || !JsonNodes.canConvertToInt(maxResultsNode)) {
                throw new AwsException("InvalidParameterException", "maxResults must be an integer.", 400);
            }
            maxResults = JsonNodes.intValue(maxResultsNode);
        }
        PaginatedResult<ResourceShareAssociation> page = service.getResourceShareAssociations(
                regionResolver.getAccountId(), regionResolver.getRegion(),
                JsonNodes.asText(request.path("associationType")),
                request.hasNonNull("associationStatus") ? JsonNodes.asText(request.path("associationStatus")) : null,
                stringList(request.path("resourceShareArns")),
                request.hasNonNull("resourceArn") ? JsonNodes.asText(request.path("resourceArn")) : null,
                request.hasNonNull("principal") ? JsonNodes.asText(request.path("principal")) : null,
                maxResults, request.hasNonNull("nextToken") ? JsonNodes.asText(request.path("nextToken")) : null);

        ArrayNode associations = objectMapper.createArrayNode();
        for (ResourceShareAssociation association : page.items()) {
            ObjectNode node = objectMapper.createObjectNode();
            node.put("resourceShareArn", association.resourceShareArn());
            node.put("resourceShareName", association.resourceShareName());
            node.put("associatedEntity", association.associatedEntity());
            node.put("associationType", association.associationType());
            node.put("status", "ASSOCIATED");
            node.put("creationTime", EpochSeconds.fromInstant(association.creationTime()));
            node.put("lastUpdatedTime", EpochSeconds.fromInstant(association.lastUpdatedTime()));
            node.put("external", false);
            associations.add(node);
        }
        ObjectNode response = objectMapper.createObjectNode();
        response.set("resourceShareAssociations", associations);
        if (page.nextToken() != null) {
            response.put("nextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    @POST
    @Path("/listprincipals")
    @Consumes(MediaType.WILDCARD)
    public Response listPrincipals(String body) {
        JsonNode request = readTree(body);
        String resourceOwner = request.hasNonNull("resourceOwner")
                ? JsonNodes.asText(request.path("resourceOwner")) : null;
        List<PrincipalAssociation> principals = service.listPrincipals(
                regionResolver.getAccountId(), resourceOwner, stringList(request.path("resourceShareArns")),
                regionResolver.getRegion());

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode array = objectMapper.createArrayNode();
        for (PrincipalAssociation principal : principals) {
            ObjectNode node = objectMapper.createObjectNode();
            node.put("id", principal.id());
            node.put("resourceShareArn", principal.resourceShareArn());
            node.put("creationTime", EpochSeconds.fromInstant(principal.creationTime()));
            node.put("lastUpdatedTime", EpochSeconds.fromInstant(principal.lastUpdatedTime()));
            node.put("external", principal.external());
            array.add(node);
        }
        response.set("principals", array);
        return Response.ok(response).build();
    }

    @POST
    @Path("/listresourcesharepermissions")
    @Consumes(MediaType.WILDCARD)
    public Response listResourceSharePermissions(String body) {
        JsonNode request = readTree(body);
        List<SharePermission> permissions = service.listResourceSharePermissions(
                request.hasNonNull("resourceShareArn") ? JsonNodes.asText(request.path("resourceShareArn")) : null,
                regionResolver.getAccountId(), regionResolver.getRegion());

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode array = objectMapper.createArrayNode();
        for (SharePermission permission : permissions) {
            ObjectNode node = objectMapper.createObjectNode();
            node.put("arn", permission.arn());
            node.put("version", "1");
            node.put("defaultVersion", true);
            node.put("name", permission.name());
            node.put("resourceType", permission.resourceType());
            node.put("status", "ATTACHABLE");
            node.put("creationTime", EpochSeconds.fromInstant(permission.creationTime()));
            node.put("lastUpdatedTime", EpochSeconds.fromInstant(permission.lastUpdatedTime()));
            node.put("isResourceTypeDefault", true);
            node.put("permissionType", "AWS_MANAGED");
            node.put("featureSet", "STANDARD");
            node.set("tags", objectMapper.createArrayNode());
            array.add(node);
        }
        response.set("permissions", array);
        return Response.ok(response).build();
    }

    @POST
    @Path("/tagresource")
    @Consumes(MediaType.WILDCARD)
    public Response tagResource(String body) {
        JsonNode request = readTree(body);
        service.tagResource(JsonNodes.asText(request.path("resourceShareArn")), tagMap(request.path("tags")),
                regionResolver.getAccountId(), regionResolver.getRegion());
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    @POST
    @Path("/untagresource")
    @Consumes(MediaType.WILDCARD)
    public Response untagResource(String body) {
        JsonNode request = readTree(body);
        service.untagResource(JsonNodes.asText(request.path("resourceShareArn")),
                stringList(request.path("tagKeys")), regionResolver.getAccountId(), regionResolver.getRegion());
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    @POST
    @Path("/getresourceshareinvitations")
    @Consumes(MediaType.WILDCARD)
    public Response getResourceShareInvitations(String body) {
        JsonNode request = readTree(body);
        List<ResourceShareInvitation> invitations = service.getResourceShareInvitations(
                regionResolver.getAccountId(),
                stringList(request.path("resourceShareArns")),
                stringList(request.path("resourceShareInvitationArns")),
                regionResolver.getRegion());

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode array = objectMapper.createArrayNode();
        invitations.forEach(invitation -> array.add(invitationNode(invitation)));
        response.set("resourceShareInvitations", array);
        return Response.ok(response).build();
    }

    @POST
    @Path("/acceptresourceshareinvitation")
    @Consumes(MediaType.WILDCARD)
    public Response acceptResourceShareInvitation(String body) {
        JsonNode request = readTree(body);
        String clientToken = request.hasNonNull("clientToken") ? JsonNodes.asText(request.path("clientToken")) : null;
        ResourceShareInvitation invitation = service.acceptResourceShareInvitation(
                JsonNodes.asText(request.path("resourceShareInvitationArn")), regionResolver.getAccountId(),
                regionResolver.getRegion());
        return invitationResponse(invitation, clientToken);
    }

    @POST
    @Path("/rejectresourceshareinvitation")
    @Consumes(MediaType.WILDCARD)
    public Response rejectResourceShareInvitation(String body) {
        JsonNode request = readTree(body);
        String clientToken = request.hasNonNull("clientToken") ? JsonNodes.asText(request.path("clientToken")) : null;
        ResourceShareInvitation invitation = service.rejectResourceShareInvitation(
                JsonNodes.asText(request.path("resourceShareInvitationArn")), regionResolver.getAccountId(),
                regionResolver.getRegion());
        return invitationResponse(invitation, clientToken);
    }

    private Response invitationResponse(ResourceShareInvitation invitation, String clientToken) {
        ObjectNode response = objectMapper.createObjectNode();
        response.set("resourceShareInvitation", invitationNode(invitation));
        // Echoes what the caller sent (or, per AWS, a generated one if it sent none); floci
        // has no need to invent one when absent since nothing here retries on it.
        if (clientToken != null) {
            response.put("clientToken", clientToken);
        }
        return Response.ok(response).build();
    }

    private ObjectNode invitationNode(ResourceShareInvitation invitation) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("resourceShareInvitationArn", invitation.resourceShareInvitationArn());
        node.put("resourceShareArn", invitation.resourceShareArn());
        node.put("resourceShareName", invitation.resourceShareName());
        node.put("senderAccountId", invitation.senderAccountId());
        node.put("receiverAccountId", invitation.receiverAccountId());
        node.put("invitationTimestamp", EpochSeconds.fromInstant(invitation.invitationTimestamp()));
        node.put("status", invitation.status());
        return node;
    }

    @POST
    @Path("/listresources")
    @Consumes(MediaType.WILDCARD)
    public Response listResources(String body) {
        JsonNode request = readTree(body);
        String resourceOwner = request.hasNonNull("resourceOwner")
                ? JsonNodes.asText(request.path("resourceOwner")) : null;
        List<SharedResource> resources = service.listResources(
                regionResolver.getAccountId(), resourceOwner, stringList(request.path("resourceShareArns")),
                regionResolver.getRegion());

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode array = objectMapper.createArrayNode();
        for (SharedResource resource : resources) {
            ObjectNode node = objectMapper.createObjectNode();
            node.put("arn", resource.arn());
            node.put("type", resource.type());
            node.put("resourceShareArn", resource.resourceShareArn());
            node.put("status", resource.status());
            array.add(node);
        }
        response.set("resources", array);
        return Response.ok(response).build();
    }

    private ObjectNode shareNode(ResourceShare share) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("resourceShareArn", share.getResourceShareArn());
        node.put("name", share.getName());
        node.put("owningAccountId", share.getOwningAccountId());
        node.put("allowExternalPrincipals", share.isAllowExternalPrincipals());
        node.put("status", share.getStatus());
        // Shares created through the API are STANDARD; CREATED_FROM_POLICY covers shares RAM
        // derives from a resource policy, which floci has no path to produce.
        node.put("featureSet", "STANDARD");
        node.put("creationTime", EpochSeconds.fromInstant(share.getCreationTime()));
        node.put("lastUpdatedTime", EpochSeconds.fromInstant(share.getLastUpdatedTime()));
        ArrayNode tags = objectMapper.createArrayNode();
        share.getTags().forEach((key, value) -> {
            ObjectNode tag = objectMapper.createObjectNode();
            tag.put("key", key);
            tag.put("value", value);
            tags.add(tag);
        });
        node.set("tags", tags);
        return node;
    }

    /** One row per associated/disassociated resourceArn and principal, per the real RAM shape. */
    private ArrayNode associationArray(ResourceShare share, List<String> resourceArns,
                                       List<String> principals, String status) {
        ArrayNode array = objectMapper.createArrayNode();
        double now = EpochSeconds.fromInstant(share.getLastUpdatedTime());
        for (String resourceArn : resourceArns) {
            array.add(associationNode(share, resourceArn, "RESOURCE", status, now));
        }
        for (String principal : principals) {
            array.add(associationNode(share, principal, "PRINCIPAL", status, now));
        }
        return array;
    }

    private ObjectNode associationNode(ResourceShare share, String associatedEntity,
                                       String associationType, String status, double time) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("resourceShareArn", share.getResourceShareArn());
        node.put("resourceShareName", share.getName());
        node.put("associatedEntity", associatedEntity);
        node.put("associationType", associationType);
        node.put("status", status);
        node.put("creationTime", time);
        node.put("lastUpdatedTime", time);
        node.put("external", false);
        return node;
    }

    /**
     * A body that is not valid JSON is a client error: restJson1 rejects it with 400
     * SerializationException. Left as an UncheckedIOException it escapes to Quarkus'
     * generic handler and the SDK sees a 500 InternalFailure instead.
     */
    private JsonNode readTree(String body) {
        try {
            return (body == null || body.isBlank())
                    ? objectMapper.createObjectNode()
                    // Strict: Jackson's default stops at the first complete value, so
                    // "{} not-json" would parse as an empty object and the request would run.
                    : requestReader.readTree(body);
        } catch (JacksonException e) {
            throw new AwsException("SerializationException",
                    "The request could not be parsed as valid JSON.", 400);
        }
    }

    /**
     * The {@code [{"key": ..., "value": ...}]} tag list of a RAM request. Every tag must have a key; the
     * value may be empty, and a missing or null value is empty.
     */
    private static Map<String, String> tagMap(JsonNode node) {
        Map<String, String> tags = new LinkedHashMap<>();
        for (JsonNode tag : node) {
            String key = JsonNodes.asText(tag.path("key"), "");
            if (key.isEmpty()) {
                throw new AwsException("InvalidParameterException", "Every tag must have a key.", 400);
            }
            tags.put(key, JsonNodes.asText(tag.path("value"), ""));
        }
        return tags;
    }

    private static List<String> stringList(JsonNode node) {
        List<String> values = new ArrayList<>();
        node.forEach(n -> values.add(JsonNodes.asText(n)));
        return values;
    }
}
