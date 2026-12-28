package io.floci.aws.services.amplifybackend;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.RegionResolver;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.EntityTag;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.function.Supplier;

/**
 * Amplify Backend's REST JSON routes, mounted under {@link AmplifyBackendRouteFilter#INTERNAL_PREFIX}. AWS refuses
 * some of the operations to every caller of its API, before it looks at the request, and so does Floci.
 */
@Path(AmplifyBackendRouteFilter.INTERNAL_PREFIX)
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
public class AmplifyBackendController {

    private static final String REFUSAL = "An error occurred while processing your request: ";
    private static final String USE_STUDIO = "Please use Amplify Studio";

    private final AmplifyBackendService service;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;

    @Inject
    public AmplifyBackendController(AmplifyBackendService service, RegionResolver regionResolver,
                                    ObjectMapper objectMapper) {
        this.service = service;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
    }

    @POST
    @Path("/backend")
    public Response createBackend(@Context HttpHeaders headers, String body) {
        return answer(() -> service.createBackend(members(body), region(headers)));
    }

    @POST
    @Path("/backend/{appId}/details")
    public Response getBackend(@Context HttpHeaders headers, @PathParam("appId") String appId, String body) {
        return answer(() -> service.getBackend(appId, members(body), region(headers)));
    }

    @POST
    @Path("/backend/{appId}/remove")
    public Response removeAllBackends(@Context HttpHeaders headers, @PathParam("appId") String appId, String body) {
        return answer(() -> service.removeAllBackends(appId, members(body), region(headers)));
    }

    @POST
    @Path("/backend/{appId}/environments/{backendEnvironmentName}/remove")
    public Response deleteBackend(@Context HttpHeaders headers, @PathParam("appId") String appId,
                                  @PathParam("backendEnvironmentName") String name) {
        return answer(() -> service.deleteBackend(appId, name, region(headers)));
    }

    @POST
    @Path("/backend/{appId}/environments/{backendEnvironmentName}/clone")
    public Response cloneBackend() {
        return refused("Please use \"amplify pull --appId <appId> --envName staging && amplify add env "
                + "&& amplify push\" from Amplify CLI");
    }

    @POST
    @Path("/backend/{appId}/config")
    public Response createBackendConfig(@Context HttpHeaders headers, @PathParam("appId") String appId, String body) {
        return answer(() -> service.createConfig(appId, members(body), region(headers)));
    }

    @POST
    @Path("/backend/{appId}/config/update")
    public Response updateBackendConfig(@Context HttpHeaders headers, @PathParam("appId") String appId, String body) {
        return answer(() -> service.updateConfig(appId, members(body), region(headers)));
    }

    @POST
    @Path("/backend/{appId}/config/remove")
    public Response removeBackendConfig(@Context HttpHeaders headers, @PathParam("appId") String appId) {
        return answer(() -> service.removeConfig(appId, region(headers)));
    }

    @POST
    @Path("/backend/{appId}/challenge")
    public Response createToken(@Context HttpHeaders headers, @PathParam("appId") String appId) {
        return answer(() -> service.createToken(appId, region(headers)));
    }

    @GET
    @Path("/backend/{appId}/challenge/{sessionId}")
    public Response getToken(@Context HttpHeaders headers, @PathParam("appId") String appId,
                             @PathParam("sessionId") String sessionId) {
        return answer(() -> service.getToken(appId, sessionId, region(headers)));
    }

    @POST
    @Path("/backend/{appId}/challenge/{sessionId}/remove")
    public Response deleteToken(@Context HttpHeaders headers, @PathParam("appId") String appId,
                                @PathParam("sessionId") String sessionId) {
        return answer(() -> service.deleteToken(appId, sessionId, region(headers)));
    }

    @POST
    @Path("/backend/{appId}/job/{backendEnvironmentName}")
    public Response listBackendJobs(@Context HttpHeaders headers, @PathParam("appId") String appId,
                                    @PathParam("backendEnvironmentName") String name, String body) {
        return answer(() -> service.listJobs(appId, name, members(body), region(headers)));
    }

    @GET
    @Path("/backend/{appId}/job/{backendEnvironmentName}/{jobId}")
    public Response getBackendJob(@Context HttpHeaders headers, @PathParam("appId") String appId,
                                  @PathParam("backendEnvironmentName") String name, @PathParam("jobId") String jobId) {
        return answer(() -> service.getJob(appId, name, jobId, region(headers)));
    }

    @POST
    @Path("/backend/{appId}/job/{backendEnvironmentName}/{jobId}")
    public Response updateBackendJob(@Context HttpHeaders headers, @PathParam("appId") String appId,
                                     @PathParam("backendEnvironmentName") String name,
                                     @PathParam("jobId") String jobId, String body) {
        return answer(() -> service.updateJob(appId, name, jobId, members(body), region(headers)));
    }

    @POST
    @Path("/backend/{appId}/auth")
    public Response createBackendAuth() {
        return refused(USE_STUDIO);
    }

    @POST
    @Path("/backend/{appId}/auth/{backendEnvironmentName}")
    public Response updateBackendAuth() {
        return refused(USE_STUDIO);
    }

    @POST
    @Path("/backend/{appId}/auth/{backendEnvironmentName}/remove")
    public Response deleteBackendAuth() {
        return refused(USE_STUDIO);
    }

    @POST
    @Path("/backend/{appId}/auth/{backendEnvironmentName}/import")
    public Response importBackendAuth() {
        return refused(USE_STUDIO);
    }

    @POST
    @Path("/backend/{appId}/auth/{backendEnvironmentName}/details")
    public Response getBackendAuth(@Context HttpHeaders headers, @PathParam("appId") String appId,
                                   @PathParam("backendEnvironmentName") String name, String body) {
        return answer(() -> service.getResource("GetBackendAuth", appId, name, members(body), region(headers)));
    }

    @POST
    @Path("/backend/{appId}/storage")
    public Response createBackendStorage() {
        return refused(USE_STUDIO);
    }

    @POST
    @Path("/backend/{appId}/storage/{backendEnvironmentName}")
    public Response updateBackendStorage() {
        return refused(USE_STUDIO);
    }

    @POST
    @Path("/backend/{appId}/storage/{backendEnvironmentName}/remove")
    public Response deleteBackendStorage() {
        return refused(USE_STUDIO);
    }

    @POST
    @Path("/backend/{appId}/storage/{backendEnvironmentName}/import")
    public Response importBackendStorage() {
        return refused(USE_STUDIO);
    }

    @POST
    @Path("/backend/{appId}/storage/{backendEnvironmentName}/details")
    public Response getBackendStorage(@Context HttpHeaders headers, @PathParam("appId") String appId,
                                      @PathParam("backendEnvironmentName") String name, String body) {
        return answer(() -> service.getResource("GetBackendStorage", appId, name, members(body), region(headers)));
    }

    @POST
    @Path("/backend/{appId}/api")
    public Response createBackendAPI() {
        return refused(USE_STUDIO);
    }

    @POST
    @Path("/backend/{appId}/api/{backendEnvironmentName}")
    public Response updateBackendAPI() {
        return refused(USE_STUDIO);
    }

    @POST
    @Path("/backend/{appId}/api/{backendEnvironmentName}/remove")
    public Response deleteBackendAPI() {
        return refused(USE_STUDIO);
    }

    @POST
    @Path("/backend/{appId}/api/{backendEnvironmentName}/details")
    public Response getBackendAPI(@Context HttpHeaders headers, @PathParam("appId") String appId,
                                  @PathParam("backendEnvironmentName") String name, String body) {
        return answer(() -> service.getResource("GetBackendAPI", appId, name, members(body), region(headers)));
    }

    @POST
    @Path("/backend/{appId}/api/{backendEnvironmentName}/getModels")
    public Response getBackendAPIModels(@Context HttpHeaders headers, @PathParam("appId") String appId,
                                        @PathParam("backendEnvironmentName") String name, String body) {
        return answer(() -> service.getResource("GetBackendAPIModels", appId, name, members(body), region(headers)));
    }

    @POST
    @Path("/backend/{appId}/api/{backendEnvironmentName}/generateModels")
    public Response generateBackendAPIModels() {
        return refused("Please use \"amplify codegen models\" from Amplify CLI");
    }

    @POST
    @Path("/s3Buckets")
    public Response listS3Buckets(String body) {
        return answer(() -> service.listS3Buckets(members(body)));
    }

    private Response refused(String instead) {
        return answer(() -> {
            throw AmplifyBackendService.invalid("Operation not supported through SDK/AWS CLI. " + instead);
        });
    }

    private Response answer(Supplier<ObjectNode> call) {
        try {
            return tagged(200, call.get());
        } catch (AwsException e) {
            return tagged(e.getHttpStatus(), objectMapper.createObjectNode()
                    .put("message", REFUSAL + e.getMessage()).put("code", e.getErrorCode()));
        }
    }

    private static Response tagged(int status, ObjectNode answer) {
        String body = answer.toString();
        return Response.status(status).entity(body).tag(new EntityTag(Digests.sha256Hex(body), true)).build();
    }

    private String region(HttpHeaders headers) {
        return regionResolver.resolveRegion(headers);
    }

    private ObjectNode members(String body) {
        try {
            JsonNode members = objectMapper.readTree(body == null || body.isBlank() ? "{}" : body);
            if (members instanceof ObjectNode object) {
                return object;
            }
        } catch (JacksonException e) {
            throw AmplifyBackendService.invalid("The request body is not valid JSON.");
        }
        throw AmplifyBackendService.invalid("The request body must be a JSON object.");
    }
}
