package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.amplifygen3.model.Gen3App;
import io.floci.aws.services.amplifygen3.model.Gen3Environment;
import io.floci.aws.services.amplifygen3.model.Gen3Environment.Variable;
import jakarta.inject.Inject;
import jakarta.ws.rs.DELETE;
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
import jakarta.ws.rs.core.Response;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** Amplify Gen 3's REST JSON routes, mounted under {@link AmplifyGen3RouteFilter#INTERNAL_PREFIX}. */
@Path(AmplifyGen3RouteFilter.INTERNAL_PREFIX)
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
public class AmplifyGen3Controller {

    private static final String ENVIRONMENT = "/apps/{appName}/environments/{environmentName}";

    private final AmplifyGen3Service service;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;

    @Inject
    public AmplifyGen3Controller(AmplifyGen3Service service, RegionResolver regionResolver,
                                 ObjectMapper objectMapper) {
        this.service = service;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
    }

    @POST
    @Path("/apps")
    public Response createApp(@Context HttpHeaders headers, String body) {
        return ok(object().put("AppArn", service.createApp(members(body), region(headers)).arn()));
    }

    @GET
    @Path("/apps")
    public Response listApps(@Context HttpHeaders headers, @QueryParam("maxResults") String maxResults,
                             @QueryParam("nextToken") String nextToken) {
        return page("Apps", service.listApps(size(maxResults), nextToken, region(headers)),
                app -> appNode(app).without(List.of("Web", "Backend")));
    }

    @GET
    @Path("/apps/{appName}")
    public Response getApp(@Context HttpHeaders headers, @PathParam("appName") String appName) {
        return ok(appNode(service.getApp(appName, region(headers))));
    }

    @PATCH
    @Path("/apps/{appName}")
    public Response updateApp(@Context HttpHeaders headers, @PathParam("appName") String appName, String body) {
        service.updateApp(appName, members(body), region(headers));
        return ok(object());
    }

    @DELETE
    @Path("/apps/{appName}")
    public Response deleteApp(@Context HttpHeaders headers, @PathParam("appName") String appName) {
        service.deleteApp(appName, region(headers));
        return ok(object());
    }

    @POST
    @Path("/apps/{appName}/environments")
    public Response createEnvironment(@Context HttpHeaders headers, @PathParam("appName") String appName,
                                      String body) {
        return ok(object().put("EnvironmentArn",
                service.createEnvironment(appName, members(body), region(headers)).arn()));
    }

    @GET
    @Path("/apps/{appName}/environments")
    public Response listEnvironments(@Context HttpHeaders headers, @PathParam("appName") String appName,
                                     @QueryParam("maxResults") String maxResults,
                                     @QueryParam("nextToken") String nextToken) {
        return page("Environments", service.listEnvironments(appName, size(maxResults), nextToken, region(headers)),
                environment -> summaryNode(appName, environment));
    }

    @GET
    @Path(ENVIRONMENT)
    public Response getEnvironment(@Context HttpHeaders headers, @PathParam("appName") String appName,
                                   @PathParam("environmentName") String name) {
        return ok(environmentNode(appName, service.getEnvironment(appName, name, region(headers))));
    }

    /** AWS answers the environment, though its model gives this answer no members. */
    @PATCH
    @Path(ENVIRONMENT)
    public Response updateEnvironment(@Context HttpHeaders headers, @PathParam("appName") String appName,
                                      @PathParam("environmentName") String name, String body) {
        return ok(environmentNode(appName, service.updateEnvironment(appName, name, members(body), region(headers))));
    }

    @DELETE
    @Path(ENVIRONMENT)
    public Response deleteEnvironment(@Context HttpHeaders headers, @PathParam("appName") String appName,
                                      @PathParam("environmentName") String name) {
        service.deleteEnvironment(appName, name, region(headers));
        return ok(object());
    }

    @PUT
    @Path(ENVIRONMENT + "/environment-variables")
    public Response putEnvironmentVariables(@Context HttpHeaders headers, @PathParam("appName") String appName,
                                            @PathParam("environmentName") String name, String body) {
        service.putVariables(appName, name, members(body), region(headers));
        return ok(object());
    }

    @GET
    @Path(ENVIRONMENT + "/environment-variables")
    public Response listEnvironmentVariables(@Context HttpHeaders headers, @PathParam("appName") String appName,
                                             @PathParam("environmentName") String name,
                                             @QueryParam("maxResults") String maxResults,
                                             @QueryParam("nextToken") String nextToken) {
        return page("EnvironmentVariables",
                service.listVariables(appName, name, size(maxResults), nextToken, region(headers)),
                this::variableNode);
    }

    @DELETE
    @Path(ENVIRONMENT + "/environment-variables")
    public Response deleteEnvironmentVariables(@Context HttpHeaders headers, @PathParam("appName") String appName,
                                               @PathParam("environmentName") String name,
                                               @QueryParam("keys") List<String> keys) {
        service.deleteVariables(appName, name, keys, region(headers));
        return ok(object());
    }

    @GET
    @Path("/violations")
    public Response listPlanViolations(@QueryParam("targetPlan") String targetPlan,
                                       @QueryParam("maxResults") String maxResults,
                                       @QueryParam("nextToken") String nextToken) {
        return page("Violations", service.listPlanViolations(targetPlan, size(maxResults), nextToken),
                this::violationNode);
    }

    private ObjectNode appNode(Gen3App app) {
        ObjectNode node = object().put("AppName", app.name()).put("AppArn", app.arn());
        node.setAll(app.settings());
        return node.put("CreatedAt", app.createdAt()).put("UpdatedAt", app.updatedAt());
    }

    private ObjectNode environmentNode(String appName, Gen3Environment environment) {
        ObjectNode node = object().put("AppName", appName).put("EnvironmentName", environment.name())
                .put("EnvironmentArn", environment.arn()).put("Type", environment.type());
        node.setAll(environment.settings());
        return node.put("CreatedAt", environment.createdAt()).put("UpdatedAt", environment.updatedAt());
    }

    private ObjectNode summaryNode(String appName, Gen3Environment environment) {
        ObjectNode node = environmentNode(appName, environment);
        node.remove(List.of("EnvironmentRoleArn", "EnvironmentRolePermissionMode", "GradualRolloutConfig",
                "NetworkConfig", "Web", "Backend"));
        node.putObject("Web").set("AccessLogConfig", environment.settings().path("Web").path("AccessLogConfig"));
        JsonNode databaseLogs = environment.settings().path("Backend").path("DatabaseLogConfig");
        if (databaseLogs.isObject()) {
            node.putObject("Backend").set("DatabaseLogConfig", databaseLogs);
        }
        return node;
    }

    private ObjectNode variableNode(Map.Entry<String, Variable> entry) {
        Variable variable = entry.getValue();
        ObjectNode node = object().put("Key", entry.getKey());
        if (!"SENSITIVE".equals(variable.type())) {
            node.put("Value", variable.value());
        }
        node.put("Type", variable.type());
        if (variable.comment() != null) {
            node.put("Comment", variable.comment());
        }
        return node.put("Scope", variable.scope());
    }

    private ObjectNode violationNode(Gen3PlanViolations.Violation violation) {
        ObjectNode node = object().put("Code", violation.code()).put("Message", violation.message());
        limits(node, "RegionLimits", violation.regions());
        limits(node, "AppLimits", violation.apps());
        if (!violation.resources().isEmpty()) {
            ArrayNode resources = node.putArray("Resources");
            violation.resources().forEach(arn -> resources.addObject().put("Arn", arn));
        }
        return node;
    }

    private static void limits(ObjectNode node, String member, List<Gen3PlanViolations.Limit> limits) {
        if (limits.isEmpty()) {
            return;
        }
        ArrayNode list = node.putArray(member);
        for (Gen3PlanViolations.Limit limit : limits) {
            ObjectNode entry = list.addObject();
            if (limit.arn() != null) {
                entry.put("Arn", limit.arn());
            }
            entry.put("Region", limit.region()).put("Current", limit.current()).put("TargetLimit", limit.target());
        }
    }

    private <T> Response page(String member, PaginatedResult<T> page, Function<T, ObjectNode> toNode) {
        ObjectNode answer = object();
        ArrayNode list = answer.putArray(member);
        page.items().forEach(item -> list.add(toNode.apply(item)));
        if (page.nextToken() != null) {
            answer.put("NextToken", page.nextToken());
        }
        return ok(answer);
    }

    private static Response ok(ObjectNode answer) {
        return Response.ok(answer).build();
    }

    private ObjectNode object() {
        return objectMapper.createObjectNode();
    }

    private static Integer size(String maxResults) {
        return Pagination.parseMaxResults(maxResults, AmplifyGen3RequestShapes.INVALID);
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
            throw Gen3Settings.invalid("The request body is not valid JSON.");
        }
        throw Gen3Settings.invalid("The request body must be a JSON object.");
    }
}
