package io.floci.aws.services.lambda;

import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.lambda.model.LambdaFunction;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Lambda runtime management config endpoints.
 *
 * PutRuntimeManagementConfig: PUT /2021-07-20/functions/{FunctionName}/runtime-management-config
 * GetRuntimeManagementConfig: GET /2021-07-20/functions/{FunctionName}/runtime-management-config
 *
 * The setting is stored per function version and reported back; Floci runs every function on the
 * runtime image its {@code Runtime} names whatever the mode.
 */
@Path("/2021-07-20/functions/{functionName}/runtime-management-config")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class LambdaRuntimeManagementConfigController {

    private final LambdaService lambdaService;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;

    @Inject
    public LambdaRuntimeManagementConfigController(LambdaService lambdaService,
                                                   RegionResolver regionResolver,
                                                   ObjectMapper objectMapper) {
        this.lambdaService = lambdaService;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
    }

    @PUT
    public Response putRuntimeManagementConfig(@Context HttpHeaders headers,
                                               @PathParam("functionName") String functionName,
                                               @QueryParam("Qualifier") String qualifier,
                                               String body) {
        String region = regionResolver.resolveRegion(headers);
        JsonNode request = LambdaRequestBodies.read(objectMapper, body);
        return response(lambdaService.putRuntimeManagementConfig(region, functionName, qualifier,
                LambdaRequestBodies.text(request, "UpdateRuntimeOn"),
                LambdaRequestBodies.text(request, "RuntimeVersionArn")));
    }

    @GET
    public Response getRuntimeManagementConfig(@Context HttpHeaders headers,
                                               @PathParam("functionName") String functionName,
                                               @QueryParam("Qualifier") String qualifier) {
        String region = regionResolver.resolveRegion(headers);
        return response(lambdaService.getRuntimeManagementConfig(region, functionName, qualifier));
    }

    private Response response(LambdaFunction function) {
        String updateRuntimeOn = function.getUpdateRuntimeOn() == null
                ? LambdaService.DEFAULT_UPDATE_RUNTIME_ON
                : function.getUpdateRuntimeOn();
        ObjectNode root = objectMapper.createObjectNode();
        root.put("UpdateRuntimeOn", updateRuntimeOn);
        root.put("FunctionArn", function.getFunctionArn());
        if (function.getRuntimeVersionArn() != null) {
            root.put("RuntimeVersionArn", function.getRuntimeVersionArn());
        }
        return Response.ok(root).build();
    }
}
