package io.floci.aws.services.lambda;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.RegionResolver;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Lambda recursion config endpoints.
 *
 * PutFunctionRecursionConfig: PUT /2024-08-31/functions/{FunctionName}/recursion-config
 * GetFunctionRecursionConfig: GET /2024-08-31/functions/{FunctionName}/recursion-config
 *
 * {@code Allow} lifts the bound {@link LambdaInvocationChain} puts on a chain of asynchronous
 * invocations; {@code Terminate}, the default, keeps it.
 */
@Path("/2024-08-31/functions/{functionName}/recursion-config")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class LambdaRecursionConfigController {

    private static final String RECURSIVE_LOOP = "RecursiveLoop";

    private final LambdaService lambdaService;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;

    @Inject
    public LambdaRecursionConfigController(LambdaService lambdaService,
                                           RegionResolver regionResolver,
                                           ObjectMapper objectMapper) {
        this.lambdaService = lambdaService;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
    }

    @PUT
    public Response putFunctionRecursionConfig(@Context HttpHeaders headers,
                                               @PathParam("functionName") String functionName,
                                               String body) {
        String region = regionResolver.resolveRegion(headers);
        String recursiveLoop = recursiveLoopOf(body);
        return response(lambdaService.putFunctionRecursionConfig(region, functionName, recursiveLoop));
    }

    @GET
    public Response getFunctionRecursionConfig(@Context HttpHeaders headers,
                                               @PathParam("functionName") String functionName) {
        String region = regionResolver.resolveRegion(headers);
        return response(lambdaService.getFunctionRecursionConfig(region, functionName));
    }

    private String recursiveLoopOf(String body) {
        JsonNode request;
        try {
            request = objectMapper.readTree(body == null ? "" : body);
        } catch (JacksonException e) {
            throw new AwsException("InvalidRequestContentException",
                    "Could not parse request body into json: " + e.getOriginalMessage(), 400);
        }
        JsonNode value = request == null ? null : request.get(RECURSIVE_LOOP);
        return value == null || value.isNull() ? null : JsonNodes.asText(value);
    }

    private Response response(String recursiveLoop) {
        ObjectNode root = objectMapper.createObjectNode();
        root.put(RECURSIVE_LOOP, recursiveLoop);
        return Response.ok(root).build();
    }
}
