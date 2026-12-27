package io.floci.aws.services.appintegrations;

import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.appintegrations.model.Application;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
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
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;

/** The AppIntegrations application routes, which {@link AppIntegrationsRouteFilter} moves off AppConfig's path. */
@Path("/_appintegrations/applications")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class AppIntegrationsApplicationsController {

    private final AppIntegrationsService appIntegrationsService;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;

    @Inject
    public AppIntegrationsApplicationsController(AppIntegrationsService appIntegrationsService,
                                                 RegionResolver regionResolver, ObjectMapper objectMapper) {
        this.appIntegrationsService = appIntegrationsService;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
    }

    @POST
    public Response createApplication(@Context HttpHeaders headers, String body) {
        Application application = appIntegrationsService.createApplication(
                AppIntegrationsRequests.body(objectMapper, body), regionResolver.resolveRegion(headers));
        ObjectNode response = objectMapper.createObjectNode();
        response.put("Arn", application.getArn());
        response.put("Id", application.getId());
        return Response.ok(response).build();
    }

    @GET
    public Response listApplications(@Context HttpHeaders headers, @QueryParam("nextToken") String nextToken,
                                     @QueryParam("maxResults") String maxResults,
                                     @QueryParam("applicationType") String applicationType) {
        ObjectNode request = AppIntegrationsRequests.page(objectMapper, nextToken, maxResults);
        if (applicationType != null) {
            request.put("ApplicationType", applicationType);
        }
        PaginatedResult<Application> page = appIntegrationsService.listApplications(request,
                regionResolver.resolveRegion(headers));
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode applications = response.putArray("Applications");
        page.items().forEach(application -> putSummary(applications.addObject(), application));
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    @GET
    @Path("/{ApplicationIdentifier}")
    public Response getApplication(@PathParam("ApplicationIdentifier") String identifier,
                                   @Context HttpHeaders headers) {
        Application application = appIntegrationsService.getApplication(identifier,
                regionResolver.resolveRegion(headers));
        ObjectNode response = objectMapper.createObjectNode();
        putSummary(response, application);
        response.setAll((ObjectNode) application.getSettings());
        response.set("Tags", objectMapper.valueToTree(application.getTags()));
        return Response.ok(response).build();
    }

    @PATCH
    @Path("/{ApplicationIdentifier}")
    public Response updateApplication(@PathParam("ApplicationIdentifier") String identifier,
                                      @Context HttpHeaders headers, String body) {
        appIntegrationsService.updateApplication(identifier, AppIntegrationsRequests.body(objectMapper, body),
                regionResolver.resolveRegion(headers));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    /** {@code force} deletes an application with associations, of which Floci has none, so it changes nothing. */
    @DELETE
    @Path("/{ApplicationIdentifier}")
    public Response deleteApplication(@PathParam("ApplicationIdentifier") String identifier,
                                      @QueryParam("force") String force, @Context HttpHeaders headers) {
        appIntegrationsService.deleteApplication(identifier, AppIntegrationsRequests.force(objectMapper, force),
                regionResolver.resolveRegion(headers));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    /** Amazon Connect creates these with {@code CreateIntegrationAssociation}, which Floci does not serve. */
    @GET
    @Path("/{ApplicationIdentifier}/associations")
    public Response listApplicationAssociations(@PathParam("ApplicationIdentifier") String identifier,
                                                @Context HttpHeaders headers,
                                                @QueryParam("nextToken") String nextToken,
                                                @QueryParam("maxResults") String maxResults) {
        appIntegrationsService.requireApplicationForAssociations(identifier,
                AppIntegrationsRequests.page(objectMapper, nextToken, maxResults),
                regionResolver.resolveRegion(headers));
        ObjectNode response = objectMapper.createObjectNode();
        response.putArray("ApplicationAssociations");
        return Response.ok(response).build();
    }

    private static void putSummary(ObjectNode node, Application application) {
        node.put("Arn", application.getArn());
        node.put("Id", application.getId());
        node.put("Name", application.getName());
        node.put("Namespace", application.getNamespace());
        node.put("CreatedTime", epochSeconds(application.getCreatedTime()));
        node.put("LastModifiedTime", epochSeconds(application.getLastModifiedTime()));
        node.put("LastModifiedRegion", application.getLastModifiedRegion());
        node.put("IsService", AppIntegrationsService.SERVICE_APPLICATION.equals(application.getApplicationType()));
        node.put("ApplicationType", application.getApplicationType());
    }

    private static double epochSeconds(Instant instant) {
        return instant.toEpochMilli() / 1000.0;
    }
}
