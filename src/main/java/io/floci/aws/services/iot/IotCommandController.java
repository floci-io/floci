package io.floci.aws.services.iot;

import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SigV4CredentialScope;
import io.floci.aws.services.iot.model.IotCommand;
import io.floci.aws.services.iot.model.IotCommandExecution;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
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
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * REST-JSON routes for AWS IoT commands and command executions, on the paths the AWS SDKs use.
 * {@link IotPackageRouteFilter} moves requests signed for IoT under this controller's internal prefix.
 */
@Path(IotPackageRouteFilter.INTERNAL_PREFIX)
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class IotCommandController {

    private static final String JOBS_DATA_SCOPE = "iot-jobs-data";

    private final IotCommandService commandService;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;

    @Inject
    public IotCommandController(IotCommandService commandService, RegionResolver regionResolver,
                                ObjectMapper objectMapper) {
        this.commandService = commandService;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
    }

    @PUT
    @Path("/commands/{commandId}")
    public Response createCommand(@Context HttpHeaders headers, @PathParam("commandId") String commandId,
                                  String body) {
        IotCommand created = commandService.createCommand(commandId, IotRequestBody.read(objectMapper, body),
                regionResolver.resolveRegion(headers));
        return Response.ok(objectMapper.createObjectNode()
                .put("commandId", created.getCommandId())
                .put("commandArn", created.getCommandArn())).build();
    }

    @GET
    @Path("/commands/{commandId}")
    public Response getCommand(@Context HttpHeaders headers, @PathParam("commandId") String commandId) {
        IotCommand command = commandService.getCommand(commandId, regionResolver.resolveRegion(headers));
        ObjectNode response = summary(command).put("namespace", command.getNamespace());
        putIfPresent(response, "description", command.getDescription());
        command.getDefinition().properties().forEach(entry -> response.set(entry.getKey(), entry.getValue()));
        return Response.ok(response).build();
    }

    @GET
    @Path("/commands")
    public Response listCommands(@Context HttpHeaders headers, @QueryParam("namespace") String namespace,
                                 @QueryParam("commandParameterName") String commandParameterName,
                                 @QueryParam("sortOrder") String sortOrder,
                                 @QueryParam("maxResults") String maxResults,
                                 @QueryParam("nextToken") String nextToken) {
        PaginatedResult<IotCommand> page = commandService.listCommands(namespace, commandParameterName, sortOrder,
                pageSize(maxResults), nextToken, regionResolver.resolveRegion(headers));
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode commands = response.putArray("commands");
        page.items().forEach(command -> commands.add(summary(command)));
        putIfPresent(response, "nextToken", page.nextToken());
        return Response.ok(response).build();
    }

    @PATCH
    @Path("/commands/{commandId}")
    public Response updateCommand(@Context HttpHeaders headers, @PathParam("commandId") String commandId,
                                  String body) {
        IotCommand command = commandService.updateCommand(commandId, IotRequestBody.read(objectMapper, body),
                regionResolver.resolveRegion(headers));
        ObjectNode response = objectMapper.createObjectNode()
                .put("commandId", command.getCommandId())
                .put("deprecated", command.isDeprecated())
                .put("lastUpdatedAt", EpochSeconds.fromInstant(command.getLastUpdatedAt()));
        putIfPresent(response, "displayName", command.getDisplayName());
        putIfPresent(response, "description", command.getDescription());
        return Response.ok(response).build();
    }

    @DELETE
    @Path("/commands/{commandId}")
    @Consumes(MediaType.WILDCARD)
    public Response deleteCommand(@Context HttpHeaders headers, @PathParam("commandId") String commandId) {
        return Response.status(commandService.deleteCommand(commandId, regionResolver.resolveRegion(headers)))
                .build();
    }

    /**
     * ListCommandExecutions and the IoT Jobs Data Plane's StartCommandExecution share this method and
     * path: the signing name tells them apart.
     */
    @POST
    @Path("/command-executions")
    public Response commandExecutions(@Context HttpHeaders headers, @Context UriInfo uriInfo,
                                      @QueryParam("maxResults") String maxResults,
                                      @QueryParam("nextToken") String nextToken, String body) {
        // A presigned start has no Authorization header; the request context holds its Region.
        String region = regionResolver.getRegion();
        // Read from either place a signature can be, as the route filter reads it.
        boolean start = SigV4CredentialScope.serviceName(headers.getHeaderString(HttpHeaders.AUTHORIZATION))
                .or(() -> SigV4CredentialScope.serviceNameFromCredential(
                        uriInfo.getQueryParameters().getFirst("X-Amz-Credential")))
                .filter(JOBS_DATA_SCOPE::equals)
                .isPresent();
        if (start) {
            String executionId = commandService.startCommandExecution(IotRequestBody.read(objectMapper, body),
                    regionResolver.getAccountId(), region);
            return Response.ok(objectMapper.createObjectNode().put("executionId", executionId)).build();
        }
        PaginatedResult<IotCommandExecution> page = commandService.listCommandExecutions(
                IotRequestBody.read(objectMapper, body), pageSize(maxResults), nextToken, region);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode executions = response.putArray("commandExecutions");
        page.items().forEach(execution -> executions.add(executionSummary(execution)));
        putIfPresent(response, "nextToken", page.nextToken());
        return Response.ok(response).build();
    }

    @GET
    @Path("/command-executions/{executionId}")
    public Response getCommandExecution(@Context HttpHeaders headers, @PathParam("executionId") String executionId,
                                        @QueryParam("targetArn") String targetArn) {
        IotCommandExecution execution = commandService.getCommandExecution(executionId, targetArn,
                regionResolver.resolveRegion(headers));
        ObjectNode response = executionSummary(execution)
                .put("executionTimeoutSeconds", execution.executionTimeoutSeconds())
                .put("lastUpdatedAt", EpochSeconds.fromInstant(
                        commandService.timedOutAt(execution).orElse(execution.createdAt())));
        if (commandService.timedOutAt(execution).isPresent()) {
            response.putObject("statusReason").put("reasonCode", "$NO_RESPONSE_FROM_DEVICE");
        }
        if (!execution.parameters().isEmpty()) {
            response.set("parameters", execution.parameters());
        }
        return Response.ok(response).build();
    }

    @DELETE
    @Path("/command-executions/{executionId}")
    @Consumes(MediaType.WILDCARD)
    public Response deleteCommandExecution(@Context HttpHeaders headers,
                                           @PathParam("executionId") String executionId,
                                           @QueryParam("targetArn") String targetArn) {
        commandService.deleteCommandExecution(executionId, targetArn, regionResolver.resolveRegion(headers));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private static Integer pageSize(String maxResults) {
        return Pagination.parseMaxResults(maxResults, "ValidationException");
    }

    private ObjectNode summary(IotCommand command) {
        ObjectNode node = objectMapper.createObjectNode()
                .put("commandId", command.getCommandId())
                .put("commandArn", command.getCommandArn())
                .put("deprecated", command.isDeprecated())
                .put("pendingDeletion", command.getDeletesAt() != null)
                .put("createdAt", EpochSeconds.fromInstant(command.getCreatedAt()))
                .put("lastUpdatedAt", EpochSeconds.fromInstant(command.getLastUpdatedAt()));
        putIfPresent(node, "displayName", command.getDisplayName());
        return node;
    }

    private ObjectNode executionSummary(IotCommandExecution execution) {
        return objectMapper.createObjectNode()
                .put("executionId", execution.executionId())
                .put("commandArn", execution.commandArn())
                .put("targetArn", execution.targetArn())
                .put("status", commandService.status(execution))
                .put("createdAt", EpochSeconds.fromInstant(execution.createdAt()));
    }

    private static void putIfPresent(ObjectNode node, String member, String value) {
        if (value != null) {
            node.put(member, value);
        }
    }
}
