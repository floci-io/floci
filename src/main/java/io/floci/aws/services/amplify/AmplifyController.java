package io.floci.aws.services.amplify;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.amplify.AmplifyService.DeletedApp;
import io.floci.aws.services.amplify.model.App;
import io.floci.aws.services.amplify.model.BackendEnvironment;
import io.floci.aws.services.amplify.model.Branch;
import io.floci.aws.services.amplify.model.Webhook;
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
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Optional;
import java.util.function.Function;

/** Amplify's REST JSON routes, mounted under {@link AmplifyRouteFilter#INTERNAL_PREFIX}. */
@Path(AmplifyRouteFilter.INTERNAL_PREFIX)
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
public class AmplifyController {

    /** Members AWS answers as null that no supported request sets. */
    private static final List<String> NOT_KEPT_OF_AN_APP = List.of("buildConfiguration", "connectionArn",
            "productionBranch", "wafConfiguration", "webhookCreateTime");
    private static final List<String> NOT_KEPT_OF_A_BRANCH = List.of("associatedResources", "destinationBranch",
            "sourceBranch", "thumbnailUrl");

    private final AmplifyService service;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;

    @Inject
    public AmplifyController(AmplifyService service, RegionResolver regionResolver, ObjectMapper objectMapper) {
        this.service = service;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
    }

    @POST
    @Path("/apps")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response createApp(@Context HttpHeaders headers, String body) {
        return one("app", created(appNode(service.createApp(readTree(body), region(headers)))));
    }

    @GET
    @Path("/apps")
    public Response listApps(@Context HttpHeaders headers, @QueryParam("maxResults") String maxResults,
                             @QueryParam("nextToken") String nextToken) {
        return page("apps", service.listApps(pageSize(maxResults), nextToken, region(headers)), this::appNode);
    }

    @GET
    @Path("/apps/{appId}")
    public Response getApp(@Context HttpHeaders headers, @PathParam("appId") String appId) {
        return one("app", appNode(service.getApp(appId, region(headers))));
    }

    @POST
    @Path("/apps/{appId}")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response updateApp(@Context HttpHeaders headers, @PathParam("appId") String appId, String body) {
        return one("app", appNode(service.updateApp(appId, readTree(body), region(headers))));
    }

    @DELETE
    @Path("/apps/{appId}")
    public Response deleteApp(@Context HttpHeaders headers, @PathParam("appId") String appId) {
        DeletedApp deleted = service.deleteApp(appId, region(headers));
        return one("app", deleted(appNode(deleted.app(), deleted.productionBranch())));
    }

    @POST
    @Path("/apps/{appId}/branches")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response createBranch(@Context HttpHeaders headers, @PathParam("appId") String appId, String body) {
        return one("branch",
                created(branchNode(service.createBranch(appId, readTree(body), region(headers)))));
    }

    @GET
    @Path("/apps/{appId}/branches")
    public Response listBranches(@Context HttpHeaders headers, @PathParam("appId") String appId,
                                 @QueryParam("maxResults") String maxResults,
                                 @QueryParam("nextToken") String nextToken) {
        return page("branches", service.listBranches(appId, pageSize(maxResults), nextToken, region(headers)),
                this::branchNode);
    }

    @GET
    @Path("/apps/{appId}/branches/{branchName}")
    public Response getBranch(@Context HttpHeaders headers, @PathParam("appId") String appId,
                              @PathParam("branchName") String branchName) {
        return one("branch", branchNode(service.getBranch(appId, branchName, region(headers))));
    }

    @POST
    @Path("/apps/{appId}/branches/{branchName}")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response updateBranch(@Context HttpHeaders headers, @PathParam("appId") String appId,
                                 @PathParam("branchName") String branchName, String body) {
        return one("branch",
                branchNode(service.updateBranch(appId, branchName, readTree(body), region(headers))));
    }

    @DELETE
    @Path("/apps/{appId}/branches/{branchName}")
    public Response deleteBranch(@Context HttpHeaders headers, @PathParam("appId") String appId,
                                 @PathParam("branchName") String branchName) {
        return one("branch", deleted(branchNode(service.deleteBranch(appId, branchName, region(headers)))));
    }

    @POST
    @Path("/apps/{appId}/webhooks")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response createWebhook(@Context HttpHeaders headers, @PathParam("appId") String appId, String body) {
        return one("webhook", webhookNode(service.createWebhook(appId, readTree(body), region(headers))));
    }

    @GET
    @Path("/apps/{appId}/webhooks")
    public Response listWebhooks(@Context HttpHeaders headers, @PathParam("appId") String appId,
                                 @QueryParam("maxResults") String maxResults,
                                 @QueryParam("nextToken") String nextToken) {
        return page("webhooks", service.listWebhooks(appId, pageSize(maxResults), nextToken, region(headers)),
                this::webhookNode);
    }

    @GET
    @Path("/webhooks/{webhookId}")
    public Response getWebhook(@Context HttpHeaders headers, @PathParam("webhookId") String webhookId) {
        return one("webhook", webhookNode(service.getWebhook(webhookId, region(headers))));
    }

    @POST
    @Path("/webhooks/{webhookId}")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response updateWebhook(@Context HttpHeaders headers, @PathParam("webhookId") String webhookId,
                                  String body) {
        return one("webhook", webhookNode(service.updateWebhook(webhookId, readTree(body), region(headers))));
    }

    @DELETE
    @Path("/webhooks/{webhookId}")
    public Response deleteWebhook(@Context HttpHeaders headers, @PathParam("webhookId") String webhookId) {
        return one("webhook", webhookNode(service.deleteWebhook(webhookId, region(headers))));
    }

    @POST
    @Path("/apps/{appId}/backendenvironments")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response createBackendEnvironment(@Context HttpHeaders headers, @PathParam("appId") String appId,
                                             String body) {
        return one("backendEnvironment",
                environmentNode(service.createBackendEnvironment(appId, readTree(body), region(headers))));
    }

    @GET
    @Path("/apps/{appId}/backendenvironments")
    public Response listBackendEnvironments(@Context HttpHeaders headers, @PathParam("appId") String appId,
                                            @QueryParam("environmentName") String environmentName,
                                            @QueryParam("maxResults") String maxResults,
                                            @QueryParam("nextToken") String nextToken) {
        return page("backendEnvironments", service.listBackendEnvironments(appId, environmentName,
                pageSize(maxResults), nextToken, region(headers)), this::environmentNode);
    }

    @GET
    @Path("/apps/{appId}/backendenvironments/{environmentName}")
    public Response getBackendEnvironment(@Context HttpHeaders headers, @PathParam("appId") String appId,
                                          @PathParam("environmentName") String environmentName) {
        return one("backendEnvironment",
                environmentNode(service.getBackendEnvironment(appId, environmentName, region(headers))));
    }

    @DELETE
    @Path("/apps/{appId}/backendenvironments/{environmentName}")
    public Response deleteBackendEnvironment(@Context HttpHeaders headers, @PathParam("appId") String appId,
                                             @PathParam("environmentName") String environmentName) {
        return one("backendEnvironment",
                environmentNode(service.deleteBackendEnvironment(appId, environmentName, region(headers))));
    }

    private ObjectNode webhookNode(Webhook webhook) {
        ObjectNode node = objectMapper.valueToTree(webhook);
        node.remove("tags");
        return node;
    }

    private ObjectNode environmentNode(BackendEnvironment environment) {
        return objectMapper.valueToTree(environment);
    }

    private ObjectNode appNode(App app) {
        return appNode(app, service.productionBranch(app));
    }

    private ObjectNode appNode(App app, Optional<String> productionBranch) {
        ObjectNode node = objectMapper.valueToTree(app);
        NOT_KEPT_OF_AN_APP.forEach(node::putNull);
        productionBranch.ifPresent(name -> node.putObject("productionBranch").put("branchName", name));
        return node;
    }

    private ObjectNode branchNode(Branch branch) {
        ObjectNode node = objectMapper.valueToTree(branch);
        NOT_KEPT_OF_A_BRANCH.forEach(node::putNull);
        return node;
    }

    /** A new resource, which reports its tags only when the request set some. */
    private static ObjectNode created(ObjectNode resource) {
        return resource.path("tags").isEmpty() ? resource.putNull("tags") : resource;
    }

    /** A deleted resource, whose tags AWS no longer reports. */
    private static ObjectNode deleted(ObjectNode resource) {
        return resource.putNull("tags");
    }

    private Response one(String member, ObjectNode value) {
        ObjectNode response = objectMapper.createObjectNode();
        response.set(member, value);
        return Response.ok(response).build();
    }

    private <T> Response page(String member, PaginatedResult<T> page, Function<T, ObjectNode> node) {
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode items = response.putArray(member);
        page.items().forEach(item -> items.add(node.apply(item)));
        response.put("nextToken", page.nextToken());
        return Response.ok(response).build();
    }

    private String region(HttpHeaders headers) {
        return regionResolver.resolveRegion(headers);
    }

    private static Integer pageSize(String maxResults) {
        return Pagination.parseMaxResults(maxResults, AmplifyRequestShapes.BAD_REQUEST);
    }

    private JsonNode readTree(String body) {
        try {
            return objectMapper.readTree(body == null || body.isBlank() ? "{}" : body);
        } catch (JacksonException e) {
            throw new AwsException(AmplifyRequestShapes.BAD_REQUEST, "The request body is not valid JSON.", 400);
        }
    }
}
