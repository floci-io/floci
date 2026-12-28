package io.floci.aws.services.appconfig;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.services.appconfig.AppConfigDataService.LegacyConfiguration;
import io.floci.aws.services.appconfig.model.Application;
import io.floci.aws.services.appconfig.model.ConfigurationProfile;
import io.floci.aws.services.appconfig.model.Deployment;
import io.floci.aws.services.appconfig.model.DeploymentStrategy;
import io.floci.aws.services.appconfig.model.Environment;
import io.floci.aws.services.appconfig.model.HostedConfigurationVersion;
import io.floci.aws.services.appconfig.model.HostedConfigurationVersionSummary;
import io.floci.aws.services.appconfig.model.Validator;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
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
import jakarta.ws.rs.core.UriInfo;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.util.List;
import java.util.Map;

@Path("/")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class AppConfigController {
    private static final String STORED_TAGS_MEMBER = "tags";
    private static final String DELETION_PROTECTION_CHECK_HEADER = "x-amzn-deletion-protection-check";

    private final AppConfigService service;
    private final AppConfigDataService dataService;
    private final ConfigurationValidators validators;
    private final ObjectMapper objectMapper;

    @Inject
    public AppConfigController(AppConfigService service, AppConfigDataService dataService,
                               ConfigurationValidators validators, ObjectMapper objectMapper) {
        this.service = service;
        this.dataService = dataService;
        this.validators = validators;
        this.objectMapper = objectMapper;
    }

    // ──────────────────────────── Application ────────────────────────────

    @POST
    @Path("/applications")
    public Response createApplication(String body) throws IOException {
        @SuppressWarnings("unchecked")
        Map<String, Object> request = objectMapper.readValue(body, Map.class);
        Application app = service.createApplication(request);
        return Response.status(201).entity(withoutTags(app)).build();
    }

    @GET
    @Path("/applications/{id}")
    public Response getApplication(@PathParam("id") String id) {
        return Response.ok(withoutTags(service.getApplication(id))).build();
    }

    @PATCH
    @Path("/applications/{id}")
    public Response updateApplication(@PathParam("id") String id, String body) throws IOException {
        @SuppressWarnings("unchecked")
        Map<String, Object> request = objectMapper.readValue(body, Map.class);
        return Response.ok(withoutTags(service.updateApplication(id, request))).build();
    }

    @GET
    @Path("/applications")
    public Response listApplications(@QueryParam("max_results") String maxResults,
                                     @QueryParam("next_token") String nextToken,
                                     @Context UriInfo uriInfo) {
        PaginatedResult<Application> page = service.listApplicationsPage(
                Pagination.parseMaxResults(maxResults, "BadRequestException"), rawNextToken(nextToken, uriInfo));
        return listResponse(page.items().stream().map(this::withoutTags).toList(), page.nextToken());
    }

    @DELETE
    @Path("/applications/{id}")
    public Response deleteApplication(@PathParam("id") String id) {
        service.deleteApplication(id);
        return Response.noContent().build();
    }

    // ──────────────────────────── Environment ────────────────────────────

    @POST
    @Path("/applications/{appId}/environments")
    public Response createEnvironment(@PathParam("appId") String appId, String body) throws IOException {
        @SuppressWarnings("unchecked")
        Map<String, Object> request = objectMapper.readValue(body, Map.class);
        Environment env = service.createEnvironment(appId, request);
        return Response.status(201).entity(withoutTags(env)).build();
    }

    @GET
    @Path("/applications/{appId}/environments/{envId}")
    public Response getEnvironment(@PathParam("appId") String appId, @PathParam("envId") String envId) {
        return Response.ok(withoutTags(service.getEnvironment(appId, envId))).build();
    }

    @DELETE
    @Path("/applications/{appId}/environments/{envId}")
    public Response deleteEnvironment(@PathParam("appId") String appId, @PathParam("envId") String envId,
                                      @HeaderParam(DELETION_PROTECTION_CHECK_HEADER) String protectionCheck) {
        ObjectNode request = objectMapper.createObjectNode();
        request.put("EnvironmentId", envId);
        request.put("ApplicationId", appId);
        checkDelete("DeleteEnvironment", request, protectionCheck);
        service.deleteEnvironment(appId, envId, protectionCheck);
        return Response.noContent().build();
    }

    @GET
    @Path("/applications/{appId}/environments")
    public Response listEnvironments(@PathParam("appId") String appId,
                                     @QueryParam("max_results") String maxResults,
                                     @QueryParam("next_token") String nextToken,
                                     @Context UriInfo uriInfo) {
        PaginatedResult<Environment> page = service.listEnvironmentsPage(appId,
                parseListMaxResults(maxResults, uriInfo), rawNextToken(nextToken, uriInfo));
        return listResponse(page.items().stream().map(this::withoutTags).toList(), page.nextToken());
    }

    @PATCH
    @Path("/applications/{appId}/environments/{envId}")
    public Response updateEnvironment(@PathParam("appId") String appId, @PathParam("envId") String envId,
                                      String body) {
        ObjectNode request = requestObject(body);
        request.put("ApplicationId", appId);
        request.put("EnvironmentId", envId);
        AppConfigRequestShapes.check("UpdateEnvironment", request);
        return Response.ok(withoutTags(service.updateEnvironment(appId, envId, request))).build();
    }

    // ──────────────────────────── Configuration Profile ────────────────────────────

    @POST
    @Path("/applications/{appId}/configurationprofiles")
    public Response createConfigurationProfile(@PathParam("appId") String appId, String body) throws IOException {
        @SuppressWarnings("unchecked")
        Map<String, Object> request = objectMapper.readValue(body, Map.class);
        ObjectNode checked = requestObject(body);
        checked.put("ApplicationId", appId);
        AppConfigRequestShapes.check("CreateConfigurationProfile", checked);
        ConfigurationProfile profile = service.createConfigurationProfile(appId, request);
        return Response.status(201).entity(withoutTags(profile)).build();
    }

    @GET
    @Path("/applications/{appId}/configurationprofiles/{profileId}")
    public Response getConfigurationProfile(@PathParam("appId") String appId, @PathParam("profileId") String profileId) {
        return Response.ok(withoutTags(service.getConfigurationProfile(appId, profileId))).build();
    }

    @GET
    @Path("/applications/{appId}/configurationprofiles")
    public Response listConfigurationProfiles(@PathParam("appId") String appId,
                                              @QueryParam("max_results") String maxResults,
                                              @QueryParam("next_token") String nextToken,
                                              @Context UriInfo uriInfo) {
        PaginatedResult<ConfigurationProfile> page = service.listConfigurationProfilesPage(appId,
                parseListMaxResults(maxResults, uriInfo), rawNextToken(nextToken, uriInfo));
        return listResponse(page.items().stream().map(this::profileSummary).toList(), page.nextToken());
    }

    /** A profile as ListConfigurationProfiles answers it: the types of its validators, and none of its settings. */
    private ObjectNode profileSummary(ConfigurationProfile profile) {
        ObjectNode summary = withoutTags(profile);
        summary.remove(List.of("Validators", "RetrievalRoleArn", "KmsKeyIdentifier", "KmsKeyArn"));
        if (profile.getValidators() != null) {
            ArrayNode types = summary.putArray("ValidatorTypes");
            profile.getValidators().stream().map(Validator::type).distinct().forEach(types::add);
        }
        return summary;
    }

    @PATCH
    @Path("/applications/{appId}/configurationprofiles/{profileId}")
    public Response updateConfigurationProfile(@PathParam("appId") String appId,
                                               @PathParam("profileId") String profileId, String body) {
        ObjectNode request = requestObject(body);
        request.put("ConfigurationProfileId", profileId);
        request.put("ApplicationId", appId);
        AppConfigRequestShapes.check("UpdateConfigurationProfile", request);
        return Response.ok(withoutTags(service.updateConfigurationProfile(appId, profileId, request))).build();
    }

    @POST
    @Path("/applications/{appId}/configurationprofiles/{profileId}/validators")
    @Consumes(MediaType.WILDCARD)
    public Response validateConfiguration(@PathParam("appId") String appId, @PathParam("profileId") String profileId,
                                          @QueryParam("configuration_version") String version) {
        ObjectNode request = objectMapper.createObjectNode();
        request.put("ConfigurationProfileId", profileId);
        request.put("ApplicationId", appId);
        if (version != null) {
            request.put("ConfigurationVersion", version);
        }
        AppConfigRequestShapes.check("ValidateConfiguration", request);
        validators.validateConfiguration(appId, profileId, version);
        return Response.noContent().build();
    }

    @DELETE
    @Path("/applications/{appId}/configurationprofiles/{profileId}")
    public Response deleteConfigurationProfile(@PathParam("appId") String appId,
                                               @PathParam("profileId") String profileId,
                                               @HeaderParam(DELETION_PROTECTION_CHECK_HEADER) String protectionCheck) {
        ObjectNode request = objectMapper.createObjectNode();
        request.put("ApplicationId", appId);
        request.put("ConfigurationProfileId", profileId);
        checkDelete("DeleteConfigurationProfile", request, protectionCheck);
        service.deleteConfigurationProfile(appId, profileId, protectionCheck);
        return Response.noContent().build();
    }

    private static void checkDelete(String operation, ObjectNode request, String protectionCheck) {
        if (protectionCheck != null) {
            request.put("DeletionProtectionCheck", protectionCheck);
        }
        AppConfigRequestShapes.check(operation, request);
    }

    // ──────────────────────────── Account settings ────────────────────────────

    @GET
    @Path("/settings")
    public Response getAccountSettings() {
        return Response.ok(service.getAccountSettings()).build();
    }

    @PATCH
    @Path("/settings")
    public Response updateAccountSettings(String body) {
        ObjectNode request = requestObject(body);
        AppConfigRequestShapes.check("UpdateAccountSettings", request);
        return Response.ok(service.updateAccountSettings(request)).build();
    }

    // ──────────────────────────── Hosted Configuration Version ────────────────────────────

    @GET
    @Path("/applications/{appId}/configurationprofiles/{profileId}/hostedconfigurationversions")
    public Response listHostedConfigurationVersions(@PathParam("appId") String appId,
                                                    @PathParam("profileId") String profileId,
                                                    @QueryParam("max_results") String maxResults,
                                                    @QueryParam("next_token") String nextToken,
                                                    @Context UriInfo uriInfo) {
        PaginatedResult<HostedConfigurationVersionSummary> page = service.listHostedConfigurationVersionsPage(
                appId, profileId, parseListMaxResults(maxResults, uriInfo),
                rawNextToken(nextToken, uriInfo), uriInfo.getQueryParameters().getFirst("version_label"));
        return listResponse(page.items(), page.nextToken());
    }

    @POST
    @Path("/applications/{appId}/configurationprofiles/{profileId}/hostedconfigurationversions")
    @Consumes(MediaType.WILDCARD)
    public Response createHostedConfigurationVersion(@PathParam("appId") String appId,
                                                     @PathParam("profileId") String profileId,
                                                     @HeaderParam("Content-Type") String contentType,
                                                     @HeaderParam("Description") String description,
                                                     @HeaderParam("Latest-Version-Number") String latestVersionNumber,
                                                     @Context HttpHeaders headers,
                                                     byte[] content) {
        HostedConfigurationVersion version = service.createHostedConfigurationVersion(
                appId, profileId, content, contentType, description, parseLatestVersionNumber(latestVersionNumber),
                headers.getHeaderString("VersionLabel"));
        return versionResponse(version, 201);
    }

    @GET
    @Path("/applications/{appId}/configurationprofiles/{profileId}/hostedconfigurationversions/{versionNumber}")
    public Response getHostedConfigurationVersion(@PathParam("appId") String appId,
                                                  @PathParam("profileId") String profileId,
                                                  @PathParam("versionNumber") int versionNumber) {
        HostedConfigurationVersion version = service.getHostedConfigurationVersion(appId, profileId, versionNumber);
        return versionResponse(version, 200);
    }

    @DELETE
    @Path("/applications/{appId}/configurationprofiles/{profileId}/hostedconfigurationversions/{versionNumber}")
    public Response deleteHostedConfigurationVersion(@PathParam("appId") String appId,
                                                     @PathParam("profileId") String profileId,
                                                     @PathParam("versionNumber") int versionNumber) {
        service.deleteHostedConfigurationVersion(appId, profileId, versionNumber);
        return Response.noContent().build();
    }

    private Response versionResponse(HostedConfigurationVersion v, int status) {
        Response.ResponseBuilder rb = Response.status(status).entity(v.getContent());
        rb.header("Application-Id", v.getApplicationId());
        rb.header("Configuration-Profile-Id", v.getConfigurationProfileId());
        rb.header("Version-Number", v.getVersionNumber());
        rb.header("Content-Type", v.getContentType());
        if (v.getDescription() != null) {
            rb.header("Description", v.getDescription());
        }
        if (v.getVersionLabel() != null) {
            rb.header("VersionLabel", v.getVersionLabel());
        }
        return rb.build();
    }

    // ──────────────────────────── Deployment Strategy ────────────────────────────

    @POST
    @Path("/deploymentstrategies")
    public Response createDeploymentStrategy(String body) throws IOException {
        @SuppressWarnings("unchecked")
        Map<String, Object> request = objectMapper.readValue(body, Map.class);
        DeploymentStrategy strategy = service.createDeploymentStrategy(request);
        return Response.status(201).entity(withoutTags(strategy)).build();
    }

    @GET
    @Path("/deploymentstrategies/{id}")
    public Response getDeploymentStrategy(@PathParam("id") String id) {
        return Response.ok(withoutTags(service.getDeploymentStrategy(id))).build();
    }

    @GET
    @Path("/deploymentstrategies")
    public Response listDeploymentStrategies(@QueryParam("max_results") String maxResults,
                                             @QueryParam("next_token") String nextToken,
                                             @Context UriInfo uriInfo) {
        PaginatedResult<DeploymentStrategy> page = service.listDeploymentStrategiesPage(
                parseListMaxResults(maxResults, uriInfo), rawNextToken(nextToken, uriInfo));
        return listResponse(page.items().stream().map(this::withoutTags).toList(), page.nextToken());
    }

    @PATCH
    @Path("/deploymentstrategies/{id}")
    public Response updateDeploymentStrategy(@PathParam("id") String id, String body) {
        ObjectNode request = requestObject(body);
        request.put("DeploymentStrategyId", id);
        AppConfigRequestShapes.check("UpdateDeploymentStrategy", request);
        return Response.ok(withoutTags(service.updateDeploymentStrategy(id, request))).build();
    }

    // AWS's own API model spells this path "deployementstrategies" (extra "e") - every other
    // deployment-strategy operation correctly uses "deploymentstrategies". Confirmed against the
    // real API reference (both the Request Syntax and Sample Request sections agree) and
    // reproduced against the real AWS SDK for Java v2, which sends the misspelled path literally -
    // matching that typo, not "fixing" it, is what real AWS wire-protocol compatibility means here.
    @DELETE
    @Path("/deployementstrategies/{id}")
    public Response deleteDeploymentStrategy(@PathParam("id") String id) {
        service.deleteDeploymentStrategy(id);
        return Response.noContent().build();
    }

    // ──────────────────────────── Deployment ────────────────────────────

    @POST
    @Path("/applications/{appId}/environments/{envId}/deployments")
    public Response startDeployment(@PathParam("appId") String appId, @PathParam("envId") String envId, String body) throws IOException {
        @SuppressWarnings("unchecked")
        Map<String, Object> request = objectMapper.readValue(body, Map.class);
        Deployment deployment = validators.startDeployment(appId, envId, request);
        return Response.status(201).entity(deployment).build();
    }

    @GET
    @Path("/applications/{appId}/environments/{envId}/deployments")
    public Response listDeployments(@PathParam("appId") String appId,
                                     @PathParam("envId") String envId,
                                     @QueryParam("max_results") String maxResults,
                                     @QueryParam("next_token") String nextToken) {
        AppConfigService.DeploymentPage page = service.listDeployments(appId, envId,
                Pagination.parseMaxResults(maxResults, "BadRequestException"), nextToken);
        return listResponse(page.items(), page.nextToken());
    }

    /** The request's JSON object; a request without a body changes nothing. */
    private ObjectNode requestObject(String body) {
        if (body == null || body.isBlank()) {
            return objectMapper.createObjectNode();
        }
        try {
            if (objectMapper.readTree(body) instanceof ObjectNode request) {
                return request;
            }
        } catch (JacksonException e) {
            throw new AwsException("BadRequestException", "The request body is not valid JSON.", 400);
        }
        throw new AwsException("BadRequestException", "The request body must be a JSON object.", 400);
    }

    /**
     * An application or environment as AWS answers it. Their models carry the tags storage keeps, which AWS returns
     * only through ListTagsForResource, so the stored {@code tags} member is left out of the answer.
     */
    private ObjectNode withoutTags(Object model) {
        ObjectNode node = objectMapper.valueToTree(model);
        node.remove(STORED_TAGS_MEMBER);
        return node;
    }

    private Response listResponse(List<?> items, String nextToken) {
        ObjectNode root = objectMapper.createObjectNode();
        ArrayNode itemArray = root.putArray("Items");
        items.forEach(itemArray::addPOJO);
        if (nextToken != null) {
            root.put("NextToken", nextToken);
        }
        return Response.ok(root).build();
    }

    @GET
    @Path("/applications/{appId}/environments/{envId}/deployments/{deploymentNumber}")
    public Response getDeployment(@PathParam("appId") String appId, @PathParam("envId") String envId, @PathParam("deploymentNumber") int deploymentNumber) {
        return Response.ok(service.getDeployment(appId, envId, deploymentNumber)).build();
    }

    @DELETE
    @Path("/applications/{appId}/environments/{envId}/deployments/{deploymentNumber}")
    public Response stopDeployment(@PathParam("appId") String appId, @PathParam("envId") String envId,
                                   @PathParam("deploymentNumber") int deploymentNumber,
                                   @HeaderParam("Allow-Revert") boolean allowRevert) {
        return Response.status(202).entity(service.stopDeployment(appId, envId, deploymentNumber, allowRevert)).build();
    }

    // ──────────────────────────── Configuration ────────────────────────────

    // The deprecated GetConfiguration: superseded by AppConfigData, but still an AppConfig operation.
    // The response type comes from the stored version (Ion for variant flags when Accept asks for it),
    // never from negotiation, so a non-JSON Accept header is not refused.
    @GET
    @Path("/applications/{appId}/environments/{envId}/configurations/{configuration}")
    @Produces(MediaType.WILDCARD)
    public Response getConfiguration(@PathParam("appId") String appId,
                                     @PathParam("envId") String envId,
                                     @PathParam("configuration") String configuration,
                                     @QueryParam("client_id") String clientId,
                                     @HeaderParam("Accept") String accept,
                                     @Context UriInfo uriInfo) {
        // Read raw: @QueryParam turns an empty value into null, but AWS rejects an empty version.
        String clientVersion = uriInfo.getQueryParameters().getFirst("client_configuration_version");
        LegacyConfiguration data = dataService.getConfiguration(
                appId, envId, configuration, clientId, clientVersion, accept);
        if (data.configurationVersion().equals(clientVersion)) {
            return Response.noContent()
                    .header("Configuration-Version", data.configurationVersion())
                    .build();
        }
        // A version stored without a content type would otherwise go out as the */* of @Produces.
        String contentType = data.contentType() != null ? data.contentType() : MediaType.APPLICATION_OCTET_STREAM;
        return Response.ok(data.content())
                .header("Content-Type", contentType)
                .header("Configuration-Version", data.configurationVersion())
                .build();
    }

    private static Integer parseLatestVersionNumber(String header) {
        if (header == null) {
            return null;
        }
        try {
            return Integer.valueOf(header);
        } catch (NumberFormatException e) {
            throw new AwsException("BadRequestException", "LatestVersionNumber must be an integer.", 400);
        }
    }

    private static String rawNextToken(String nextToken, UriInfo uriInfo) {
        return nextToken == null && uriInfo.getQueryParameters().containsKey("next_token")
                ? "" : nextToken;
    }

    private static Integer parseListMaxResults(String maxResults, UriInfo uriInfo) {
        if (uriInfo.getQueryParameters().containsKey("max_results")
                && (maxResults == null || maxResults.isBlank())) {
            throw new AwsException("BadRequestException", "max_results must be an integer.", 400);
        }
        return Pagination.parseMaxResults(maxResults, "BadRequestException");
    }
}
