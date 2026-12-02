package io.floci.aws.services.macie2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonErrorResponseUtils;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.ServiceLinkedRoles;
import io.floci.aws.services.macie2.model.MacieMember;
import io.floci.aws.services.macie2.model.MacieState;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.Map;

@Path("/")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class MacieController {
    private final MacieService macieService;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;

    @Inject
    public MacieController(MacieService macieService, RegionResolver regionResolver, ObjectMapper objectMapper) {
        this.macieService = macieService;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
    }

    public Response listAdminInternal(String region) {
        MacieState state = macieService.state(region);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode accounts = response.putArray("adminAccounts");
        if (state.getAdminAccountId() != null) {
            accounts.addObject().put("accountId", state.getAdminAccountId()).put("status", "ENABLED");
        }
        return Response.ok(response).build();
    }

    @POST @Path("/admin")
    public Response enableOrganizationAdminAccount(@Context HttpHeaders headers, String body) {
        macieService.enableOrganizationAdminAccount(
                region(headers), JsonNodes.asText(readTree(body).path("adminAccountId"), null));
        return empty();
    }

    @GET @Path("/macie")
    public Response getMacieSession(@Context HttpHeaders headers) {
        macieService.requireSession(region(headers));
        ObjectNode response = objectMapper.createObjectNode();
        response.put("status", "ENABLED");
        response.put("serviceRole", regionResolver.buildGlobalArn("iam",
                "role/aws-service-role/" + ServicePrincipals.of("macie") + "/"
                        + ServiceLinkedRoles.roleName(ServicePrincipals.of("macie")).orElseThrow()));
        return Response.ok(response).build();
    }

    @POST @Path("/macie")
    public Response enableMacie(@Context HttpHeaders headers, String body) {
        macieService.enableMacie(region(headers));
        return empty();
    }

    /** CreateMember. Security Hub serves POST /members too, so SecurityAdminController routes here by signing scope. */
    public Response createMember(String region, String body) {
        JsonNode request = readTree(body);
        JsonNode account = request.get("account");
        if (account == null || !account.isObject()) {
            throw new AwsException(
                    "ValidationException", "account is required.", 400);
        }
        Map<String, String> tags = new LinkedHashMap<>();
        JsonNode tagsNode = request.get("tags");
        if (tagsNode != null && !tagsNode.isNull()) {
            if (!tagsNode.isObject()) {
                throw new AwsException(
                        "ValidationException", "tags must be an object.", 400);
            }
            tagsNode.properties().iterator().forEachRemaining(entry -> tags.put(
                    entry.getKey(), entry.getValue().isString() ? JsonNodes.asText(entry.getValue()) : null));
        }
        MacieMember member = macieService.createMember(
                region,
                regionResolver.getAccountId(),
                JsonNodes.asText(account.path("accountId"), null),
                JsonNodes.asText(account.path("email"), null),
                tags);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("arn", member.arn());
        return Response.ok(response).build();
    }

    /** ListMembers. Security Hub serves GET /members too, so SecurityAdminController routes here by signing scope. */
    public Response listMembers(String region, String maxResults, String nextToken, String onlyAssociated) {
        MacieService.Page<MacieMember> page = macieService.listMembers(
                region, regionResolver.getAccountId(), maxResults, nextToken, onlyAssociated);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("members", objectMapper.valueToTree(page.items()));
        if (page.nextToken() != null) {
            response.put("nextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    @PATCH @Path("/admin/configuration")
    public Response updateOrganizationConfiguration(@Context HttpHeaders headers, String body) {
        JsonNode request = readTree(body);
        if (!request.has("autoEnable") || !request.get("autoEnable").isBoolean()) {
            throw new AwsException("ValidationException", "autoEnable is required.", 400);
        }
        macieService.updateOrganizationConfiguration(
                region(headers), regionResolver.getAccountId(), JsonNodes.asBoolean(request.path("autoEnable"), false));
        return empty();
    }

    @GET @Path("/admin/configuration")
    public Response describeOrganizationConfiguration(@Context HttpHeaders headers) {
        MacieState state = macieService.requireAdministratorSession(region(headers), regionResolver.getAccountId());
        ObjectNode response = objectMapper.createObjectNode();
        response.put("autoEnable", state.isAutoEnable());
        return Response.ok(response).build();
    }

    private String region(HttpHeaders headers) { return regionResolver.resolveRegion(headers); }
    private Response empty() { return Response.ok(objectMapper.createObjectNode()).build(); }
    private JsonNode readTree(String body) {
        try {
            return objectMapper.readTree(body == null || body.isBlank() ? "{}" : body);
        } catch (Exception e) {
            throw new WebApplicationException(JsonErrorResponseUtils.createSerializationErrorResponse());
        }
    }
}
